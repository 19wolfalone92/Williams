"""Exercise the existing simulator; no alternative trading implementation."""
import pytest
from campaign_model import SignalSpec, SignalRole, SignalType
from test_r101_exact_funding import simulator, START, M5_MS, SYMBOL

@pytest.mark.parametrize('side',['BUY','SELL'])
@pytest.mark.parametrize('end_open',[False,True])
def test_pending_addon_fate(side,end_open):
    s=simulator(side=side,signal=True)
    s._new_day(0,START)
    s._handle_signals(SYMBOL,s.signals_by_index[SYMBOL][0],0,START)
    c=s.active[SYMBOL]
    s._process_pending(SYMBOL,c,0,START+M5_MS)
    assert c['status']=='OPEN'
    sign=1 if side=='BUY' else -1
    px=c['avg_entry']+sign*2
    # Already-confirmed tighter protective STOP in the synthetic state.
    c["stop"]=c["avg_entry"]+sign*.2
    for k in ('contract','mark'):
        s.data[SYMBOL][k]['open' if k=='contract' else 'mark_open'][1]=px
    sig=SignalSpec.new(symbol=SYMBOL,side=side,signal_type=SignalType.FRACTAL,role=SignalRole.ENTRY,timeframe='1h',signal_bar_time_ms=START,trigger_price=px+sign*1,protective_reference=c['stop'])
    # Synthetic admission test, not a naturally arising closed-bar signal.
    s._arm_addon(c,{'signal':sig,'known_at_ms':START+M5_MS,'context':{}},1)
    assert c['pending'] is not None, s.signal_records
    assert c['pending']['kind']=='ADD_ON'
    before=s.balance
    if end_open:
        s._finalize_open(1,START+2*M5_MS)
        assert s.signal_records[(SYMBOL,sig.signal_id)]['decision_status']=='PENDING_AT_END'
        assert s.balance==before and c['pending'] is not None
    else:
        s._close_campaign(SYMBOL,c,px,1,START+2*M5_MS,'STOP','INITIAL_STRUCTURAL_STOP')
        assert SYMBOL not in s.active
        assert s.signal_records[(SYMBOL,sig.signal_id)]['decision_status']=='CANCELLED'
        assert [x['signal_id'] for x in s.events if x['event']=='PENDING_EXPOSURE_CANCELLED_ON_CLOSE']==[sig.signal_id]
        assert len(s.fills)==2
