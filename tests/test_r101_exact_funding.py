"""Scoped actual Python simulator tests; not Android or Binance settlement."""
from decimal import Decimal
from types import SimpleNamespace
import numpy as np
import pytest
from research.williams_portfolio_engine import PortfolioSimulator, M5_MS
from campaign_model import SignalSpec, SignalRole, SignalType

START=1730419200000
SYMBOL='BTCUSDT'
def simulator(rows=(), *, policy='BEFORE_OPEN_ACTIONS', side='BUY', signal=False):
    p={'open':np.array([100.,101.,101.]),'high':np.array([102.,102.,102.]),'low':np.array([100.,100.,100.]),'close':np.array([101.,101.,101.])}
    if side=='SELL': p={k:200-v for k,v in p.items()};p['high'],p['low']=p['low'],p['high']
    events={}
    if signal:
        sig=SignalSpec.new(symbol=SYMBOL,side=side,signal_type=SignalType.REVERSAL,role=SignalRole.ENTRY,timeframe='1h',signal_bar_time_ms=START-3600000,trigger_price=101. if side=='BUY' else 99.,protective_reference=97. if side=='BUY' else 103.,expires_at_ms=START+M5_MS)
        events={0:[{'signal':sig,'known_at_ms':START,'context':{}}]}
    buckets={}
    for t,rate in rows:buckets.setdefault((t-START)//M5_MS,[]).append({'time_ms':t,'rate':rate})
    return PortfolioSimulator(symbols=[SYMBOL],data={SYMBOL:{'contract':p,'mark':{'mark_'+k:v for k,v in p.items()},'h1_close_rows':{}}},timeline=np.array([START,START+M5_MS,START+2*M5_MS]),signals_by_index={SYMBOL:events},funding_by_index={SYMBOL:buckets},specs={SYMBOL:{'tick':Decimal('.1'),'step':Decimal('.001'),'min_qty':Decimal('.001'),'max_qty':Decimal('1000'),'min_notional':Decimal('5'),'leverage':2}},initial_capital=5000.,**({'funding_boundary_policy':policy} if policy is not None else {}))
def fund(sim):return [e for e in sim.events if e['event']=='FUNDING']

def open_state(sim,side='BUY',time=START,qty=2):
    sim.active[SYMBOL]={'status':'OPEN','campaign_id':'c','side':side,'qty':qty,'entry_time_ms':time,'funding':0.}

@pytest.mark.parametrize('side,sign',[('BUY',-1),('SELL',1)])
def test_exact_sorted_deduplicated_interior(side,sign):
    sim=simulator([(START+9,.01),(START+1,.02),(START+9,.01)],side=side)
    open_state(sim,side)
    sim._apply_funding(0,START,boundary=True)
    assert not fund(sim)
    sim._apply_funding(0,START,boundary=False)
    sim._apply_funding(0,START,boundary=False)
    assert [r['time_ms'] for r in fund(sim)]==[START+1,START+9]
    assert all(r['time_ms']==r['source_event_time_ms'] for r in fund(sim))
    assert sim.balance==pytest.approx(5000+sign*6)

@pytest.mark.parametrize('at,held,expected',[(0,False,0),(1,False,0),(1,True,1),(M5_MS-1,True,1)])
def test_membership_at_model_phase(at,held,expected):
    sim=simulator([(START+at,.01)])
    if held:open_state(sim)
    sim._apply_funding(0,START,boundary=at==0)
    assert len(fund(sim))==expected

@pytest.mark.parametrize('side',['BUY','SELL'])
@pytest.mark.parametrize('policy,expected',[('BEFORE_OPEN_ACTIONS',True),('AFTER_OPEN_ACTIONS',True),('BEFORE_PREVIOUS_BAR_END',False)])
def test_actual_entry_at_boundary_order(side,policy,expected):
    t=START+M5_MS
    sim=simulator([(t-1,.001),(t,.001),(t+1,.001)],policy=policy,side=side,signal=True)
    result=sim.run()
    assert result['metrics']['entry_fills']==1
    assert [e['time_ms'] for e in fund(sim)]==([t,t+1] if expected else [t+1])
    assert all(e['alignment_offset_ms']==0 for e in fund(sim))

def test_conflicting_duplicates_fail_before_replay():
    with pytest.raises(ValueError,match='conflicting duplicate'):
        simulator([(START+1,.01),(START+1,.02)])

def test_repeated_run_fails_closed_fresh_replay_deterministic():
    rows=[(START+M5_MS+1,.001)]
    sim=simulator(rows,signal=True);a=sim.run()
    with pytest.raises(RuntimeError,match='already used'):sim.run()
    b=simulator(rows,signal=True).run()
    assert a['digest']==b['digest']

@pytest.mark.parametrize('policy,expected',[('BEFORE_OPEN_ACTIONS',1),('AFTER_OPEN_ACTIONS',0)])
def test_opening_exit_tie_and_plus_minus_one_ms(policy,expected):
    # Use the actual run scheduler and real posting code. Model an opening
    # exit at t by a minimal test state transition; no actual exchange fill.
    t=START+M5_MS;sim=simulator([(t-1,.01),(t,.01),(t+1,.01)],policy=policy)
    open_state(sim)
    # Isolate scheduling from portfolio valuation and unrelated signals.
    sim._new_day=lambda *a:None;sim._observe_daily_risk=lambda *a,**k:None
    sim._equity=lambda *a:5000.;sim._trail=lambda *a:None
    sim._process_open_position=lambda *a:None;sim._record_equity=lambda *a:None
    sim._execute_emergency_exits=lambda i,ts:sim.active.pop(SYMBOL,None) if ts==t else None
    sim._finalize_open=lambda *a:None
    sim._execute_reversal_admissions=lambda *a:None
    sim.run()
    assert [e['time_ms'] for e in fund(sim)]==([t-1,t] if expected else [t-1])

@pytest.mark.parametrize('side',['BUY','SELL'])
def test_r101_legacy_default_reproduces_early_funding(side):
    # Same legacy constructor: the baseline must fail the event-time assertion,
    # not merely fail to accept the newer policy keyword.
    t=START+M5_MS+3
    sim=simulator([(t,.001)],policy=None,side=side,signal=True)
    result=sim.run()
    assert result['metrics']['entry_fills']==1
    assert [x['time_ms'] for x in fund(sim)]==[t]
    assert fund(sim)[0]['source_event_time_ms']==t
