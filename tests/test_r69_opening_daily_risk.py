"""Synthetic causal regression; not exchange or Android qualification."""
from decimal import Decimal
import numpy as np
import pytest
from campaign_model import SignalSpec, SignalRole, SignalType
from research.williams_portfolio_engine import PortfolioSimulator, H1_MS, M5_MS

@pytest.mark.parametrize('opening,expected_block,expected_breaker', [(90.,False,False),(60.,True,False),(35.,True,True)])
def test_opening_gap_daily_gate_precedes_new_signal(opening,expected_block,expected_breaker):
    start = 1730419200000 + H1_MS - M5_MS
    btc,eth = 'BTCUSDT','ETHUSDT'
    def data(rows):
        c={k:np.array(v) for k,v in zip(('open','high','low','close'),zip(*rows))}
        return {'contract':c,'mark':{'mark_'+k:v for k,v in c.items()},'h1_close_rows':{}}
    def item(sym,when,trigger,stop):
        return {'signal':SignalSpec.new(symbol=sym,side='BUY',signal_type=SignalType.REVERSAL,
            role=SignalRole.ENTRY,timeframe='1h',signal_bar_time_ms=when-H1_MS,
            trigger_price=trigger,protective_reference=stop),'known_at_ms':when,'context':{}}
    spec={'tick':Decimal('.01'),'step':Decimal('.001'),'min_qty':Decimal('.001'),
          'max_qty':Decimal('1000'),'min_notional':Decimal('5'),'leverage':2}
    sim=PortfolioSimulator(symbols=[btc,eth],data={btc:data([(100.05,100.3,100.05,100.2),
              (opening,100.2,opening,100.2)]),eth:data([(100.,100.,100.,100.),(100.,102.,99.5,101.5)])},
        timeline=np.array([start,start+M5_MS]),signals_by_index={btc:{},eth:{1:[item(eth,start+M5_MS,101.,95.)]}},
        funding_by_index={btc:{},eth:{}},specs={btc:spec.copy(),eth:spec.copy()},initial_capital=5000.)
    sim._new_day(0,start)
    sim._arm_initial(btc,item(btc,start,100.1,100.),0)
    assert btc in sim.active
    result=sim.run()
    assert any(f['symbol']==btc and f['purpose']=='INITIAL' for f in result['fills'])
    assert any(f['symbol']==eth and f['purpose']=='INITIAL' for f in result['fills']) is not expected_block
    assert sim.emergency_latched is expected_breaker
    if expected_block:
        # The assertion above is the causal acceptance criterion; the daily latch must persist.
        assert sim.daily_entry_blocked

@pytest.mark.parametrize('equity,blocked,breaker', [(4850.01,False,False),(4850.,True,False),
    (4750.01,True,False),(4750.,True,True)])
def test_opening_model_b_exact_boundaries_and_recovery(equity,blocked,breaker):
    start=1730419200000+H1_MS
    sim=PortfolioSimulator(symbols=[],data={},timeline=np.array([start]),signals_by_index={},
        funding_by_index={},specs={},initial_capital=5000.)
    sim._new_day(0,start)
    sim._observe_daily_risk(equity,start,opening=True)
    assert sim.daily_entry_blocked is blocked
    assert sim.emergency_latched is breaker
    sim._observe_daily_risk(5000.,start+M5_MS)
    assert sim.daily_entry_blocked is blocked
    assert sim.emergency_latched is breaker

@pytest.mark.parametrize('second_high,expected_fill',[(102.,True),(100.5,False)])
def test_opening_latch_does_not_assume_resting_cancel_ack(second_high,expected_fill):
    start=1730419200000+H1_MS-M5_MS
    symbol='BTCUSDT'
    prices={k:np.array(v) for k,v in {'open':[100.,100.], 'high':[100.5,second_high],
        'low':[99.5,99.5], 'close':[100.,100.]}.items()}
    signal=SignalSpec.new(symbol=symbol,side='BUY',signal_type=SignalType.REVERSAL,
        role=SignalRole.ENTRY,timeframe='1h',signal_bar_time_ms=start-H1_MS,
        trigger_price=101.,protective_reference=95.)
    sim=PortfolioSimulator(symbols=[symbol],data={symbol:{'contract':prices,
        'mark':{'mark_'+k:v for k,v in prices.items()},'h1_close_rows':{}}},
        timeline=np.array([start,start+M5_MS]),signals_by_index={symbol:{}},funding_by_index={symbol:{}},
        specs={symbol:{'tick':Decimal('.1'),'step':Decimal('.001'),'min_qty':Decimal('.001'),
           'max_qty':Decimal('1000'),'min_notional':Decimal('5'),'leverage':2}},initial_capital=5000.)
    sim._new_day(0,start)
    sim._arm_initial(symbol,{'signal':signal,'known_at_ms':start,'context':{}},0)
    assert symbol in sim.active
    # Synthetic known wallet loss at opening, not a real exchange event.
    sim.balance=4850.
    sim._observe_daily_risk(sim._equity(1,'mark_open'),start+M5_MS,opening=True)
    assert sim.daily_entry_blocked and symbol in sim.active
    sim._process_pending(symbol,sim.active[symbol],1,start+2*M5_MS)
    sim._record_equity(1,start+2*M5_MS)
    assert any(f['purpose']=='INITIAL' for f in sim.fills) is expected_fill
    assert (symbol in sim.active) is expected_fill
