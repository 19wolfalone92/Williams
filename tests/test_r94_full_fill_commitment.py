"""R94 isolated research diagnostics; never exercises exchange transport."""
from decimal import Decimal as D
import numpy as np
import pytest
from campaign_model import SignalSpec, SignalRole, SignalType
from research.williams_portfolio_engine import PortfolioSimulator, H1_MS, M5_MS

def make_fixture(side,gap):
    start=1730419200000; symbol='BTCUSDT'; long=side=='BUY'
    trigger,stop=(101.,90.) if long else (99.,110.)
    opening=trigger+(gap if long else -gap)
    contract={k:np.array([100.,v]) for k,v in dict(open=opening,high=opening+1,low=opening-1,close=opening).items()}
    signal=SignalSpec.new(symbol=symbol,side=side,signal_type=SignalType.REVERSAL,role=SignalRole.ENTRY,timeframe='1h',signal_bar_time_ms=start-H1_MS,trigger_price=trigger,protective_reference=stop)
    sim=PortfolioSimulator(symbols=[symbol],data={symbol:{'contract':contract,'mark':{'mark_'+k:v for k,v in contract.items()},'h1_close_rows':{}}},timeline=np.array([start,start+M5_MS]),signals_by_index={symbol:{}},funding_by_index={symbol:{}},specs={symbol:{'tick':D('.1'),'step':D('.001'),'min_qty':D('.001'),'max_qty':D('1000'),'min_notional':D('5'),'leverage':2}},initial_capital=5000.)
    sim._new_day(0,start)
    sim._arm_initial(symbol,{'signal':signal,'known_at_ms':start,'context':{}},0)
    return sim,symbol,start,stop,long

@pytest.mark.parametrize('side', ['BUY','SELL'])
@pytest.mark.parametrize('gap', [0.,3.])
def test_full_fill_keeps_obligation_and_records_actual_risk(side,gap):
    sim,symbol,start,stop,long=make_fixture(side,gap)
    c=sim.active[symbol]; p=c['pending']; budget=D(str(p['risk_quote'])); q=D(str(p['qty'])); original_stop=D(str(p['stop']))
    sim._process_pending(symbol,c,1,start+2*M5_MS)
    assert c['status']=='OPEN' and c['pending'] is None
    assert c['stop']==stop
    filled=D(str(c['avg_entry'])); actual=q*(abs(filled-original_stop)+filled*D('.0035'))
    expected=max(budget,actual)
    assert sim._quote_risk_money()==expected
    assert sim.fills[-1]['purpose']=='INITIAL'
    # Duplicate processing when there is no pending order cannot add a second liability.
    sim._process_pending(symbol,c,1,start+2*M5_MS)
    assert sim._quote_risk_money()==expected and len(sim.fills)==1
    # A tighter STOP does not release the original/reconciled commitment.
    c['stop']=float(original_stop+(D('1') if long else -D('1')))
    assert sim._quote_risk_money()==expected
    # Even a sufficiently small new exposure must fail if current equity is
    # too low to cover existing obligations; neither actual fill nor STOP removed.
    assert sim._quote_risk_admission_blocker(1.,.0001)
    assert c['status']=='OPEN'

@pytest.mark.parametrize('side', ['BUY','SELL'])
def test_observed_modeled_fill_is_recorded_even_when_cap_exceeded(side):
    sim,symbol,start,stop,long=make_fixture(side,3.)
    c=sim.active[symbol]; budget=D(str(c['pending']['risk_quote']))
    # Diagnostic account equity shock after a valid prior arm, not a policy change.
    sim.balance=100.
    sim._process_pending(symbol,c,1,start+2*M5_MS)
    assert c['status']=='OPEN' and c['pending'] is None
    assert len(sim.fills)==1 and c['stop']==stop
    assert sim._quote_risk_money()>budget
    assert sim._quote_risk_money()>D(str(sim._equity(1,'mark_close')))*D('.006')
    assert sim._quote_risk_admission_blocker(sim._equity(1,'mark_close'),.0001)

@pytest.mark.parametrize('side', ['BUY','SELL'])
def test_impossible_simulated_fill_geometry_fails_before_financial_mutation(side,monkeypatch):
    import research.williams_portfolio_engine as engine
    sim,symbol,start,stop,long=make_fixture(side,3.)
    c=sim.active[symbol]; p=c['pending']; before=(sim.balance,sim.total_fees,sim.total_slippage,len(sim.fills),c['status'],len(c['fills']),list(c['filled_risk_commitments']),sim._quote_risk_money())
    monkeypatch.setattr(engine,'entry_fill_price',lambda *a,**kw:stop)
    with pytest.raises(ValueError,match='C3_INVALID_MODELED_FULL_FILL_RISK_INPUT'):
        sim._process_pending(symbol,c,1,start+2*M5_MS)
    after=(sim.balance,sim.total_fees,sim.total_slippage,len(sim.fills),c['status'],len(c['fills']),list(c['filled_risk_commitments']),sim._quote_risk_money())
    assert after==before and c['pending'] is p
