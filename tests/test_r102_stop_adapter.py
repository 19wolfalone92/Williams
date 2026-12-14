"""Research simulator integration, no exchange or Android claims."""
import pytest
from williams_wave_hierarchy import WaveBar
from test_r101_exact_funding import simulator, START, M5_MS, SYMBOL

@pytest.mark.parametrize('side',['BUY','SELL'])
def test_reviewer_defer_retains_existing_stop(side):
    s=simulator(side=side,signal=True)
    s._new_day(0,START);s._handle_signals(SYMBOL,s.signals_by_index[SYMBOL][0],0,START)
    c=s.active[SYMBOL];s._process_pending(SYMBOL,c,0,START+M5_MS)
    assert c['status']=='OPEN'
    sign=1 if side=='BUY' else -1
    old=c['stop'];t=START+M5_MS
    p=c['avg_entry']+sign*10
    s.data[SYMBOL]['contract']['open'][1]=p
    s.data[SYMBOL]['mark']['mark_open'][1]=p
    # An otherwise usable fixed-window proposal with insufficient post-entry H1.
    bars=[WaveBar(START-(5-i)*3600000,100.,102.,99.,101.,1.) for i in range(5)]
    if side=='SELL': bars=[WaveBar(b.t,200-b.o,200-b.l,200-b.h,200-b.c,b.v) for b in bars]
    # Last completed bar must close after entry for legacy planner. Use an H1
    # decision two hours after fill, with only one full post-entry bar.
    t=START+2*3600000;bars=[WaveBar(b.t+2*3600000,b.o,b.h,b.l,b.c,b.v) for b in bars]
    s.data[SYMBOL]['h1_close_rows']={1:0};s._closed_wave_window=lambda *args:bars
    calls=[]
    def defer(**kw):
        calls.append(kw);assert kw['fixed_proposal'] is not None;return None
    s.stop_reviewer=defer;s._trail(SYMBOL,1,t)
    assert len(calls)==1 and c['stop']==old
    assert not [e for e in s.events if e['event']=='PROTECTIVE_STOP_TIGHTENED']

@pytest.mark.parametrize('side',['BUY','SELL'])
def test_reviewer_transport_error_fails_replay(side):
    s=simulator(side=side,signal=True)
    s._new_day(0,START);s._handle_signals(SYMBOL,s.signals_by_index[SYMBOL][0],0,START)
    c=s.active[SYMBOL];s._process_pending(SYMBOL,c,0,START+M5_MS)
    assert c['status']=='OPEN'
    p=c['avg_entry']+(10 if side=='BUY' else -10)
    s.data[SYMBOL]['contract']['open'][1]=p;s.data[SYMBOL]['mark']['mark_open'][1]=p
    s.data[SYMBOL]['h1_close_rows']={1:0};s._closed_wave_window=lambda *a:[]
    def fail(**kw):raise RuntimeError('reviewer transport failure')
    s.stop_reviewer=fail
    with pytest.raises(RuntimeError,match='reviewer transport failure'):s._trail(SYMBOL,1,START+2*3600000)
