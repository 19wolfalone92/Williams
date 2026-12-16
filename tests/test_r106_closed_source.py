"""RED/GREEN: native Binance exclusive close and UTC grid; no exchange I/O."""
from dataclasses import replace
from types import SimpleNamespace
import pandas as pd
import pytest
from futures_williams_runtime import closed_strategy_frame, FuturesWilliamsScanner
from williams_execution_policy import closed_h1_history_blocker
from williams_wave_hierarchy import WaveBar, closed_wave_bars, FRAME_MS
from wave_engine import MultiTimeframeWaveEngine

START=1_728_000_000_000 # UTC midnight
@pytest.mark.parametrize('frame',['1h','4h','1d'])
def test_native_close_time_is_inclusive_last_millisecond_not_availability(frame):
    step=FRAME_MS[frame]
    start=START//step*step
    index=pd.to_datetime([start,start+step],unit='ms',utc=True)
    df=pd.DataFrame({'close_time':index+pd.to_timedelta(step-1,unit='ms'),'close':[1.,2.]},index=index)
    assert len(closed_strategy_frame(df,frame,start+step-1))==0
    assert len(closed_strategy_frame(df,frame,start+step))==1
    assert len(closed_strategy_frame(df,frame,start+2*step))==2

@pytest.mark.parametrize('frame',['1h','4h','1d','15m'])
def test_contiguous_off_grid_wave_is_not_native_history(frame):
    step=FRAME_MS[frame];start=START//step*step
    bars=[WaveBar(start+i*step,100,101,99,100,1) for i in range(50)]
    assert len(closed_wave_bars(bars,frame,start+50*step))==50
    shifted=[replace(b,t=b.t+1000) for b in bars]
    with pytest.raises(ValueError,match='OFF_UTC_INTERVAL_GRID'):
        closed_wave_bars(shifted,frame,start+50*step+1000)


def test_h1_entry_gate_rejects_shifted_contiguous_history():
    step=FRAME_MS['1h'];start=START//step*step
    bars=[WaveBar(start+i*step+1000,100,101,99,100,1) for i in range(50)]
    assert closed_h1_history_blocker(bars,start+50*step+1000)=='H1_OFF_UTC_INTERVAL_GRID'


@pytest.mark.parametrize('defect',['STALE','GAP','OFFGRID'])
def test_higher_context_invalid_source_never_adjusts_rank(monkeypatch,defect):
    import futures_williams_runtime as m
    now=START//FRAME_MS['1d']*FRAME_MS['1d']
    monkeypatch.setattr(m.time,'time',lambda:now/1000)
    monkeypatch.setenv('REQUIRE_HTF_CONFIRMATION','true')
    scanner=FuturesWilliamsScanner(SimpleNamespace(time_offset_ms=0))
    def fetch(client,symbol,frame,limit):
        step=FRAME_MS[frame];end=now
        idx=pd.to_datetime([end-(501-i)*step for i in range(501)],unit='ms',utc=True)
        if frame=='4h':
            if defect=='STALE':idx-=pd.to_timedelta(step,unit='ms')
            if defect=='OFFGRID':idx-=pd.to_timedelta(1000,unit='ms')
            if defect=='GAP':idx=idx.delete(200)
        return pd.DataFrame({'open':100.,'high':101.,'low':99.,'close':100.,'volume':1.},index=idx)
    monkeypatch.setattr(m,'fetch_klines',fetch)
    monkeypatch.setattr(m,'calculate_indicators',lambda df,cfg:df.assign(bullish_alligator=True,bearish_alligator=False,ao=1.))
    assert scanner._htf('BTCUSDT')==(False,False)


def test_wave_filter_rejects_future_rows_not_just_last_and_nat():
    now=pd.Timestamp.now(tz='UTC')
    df=pd.DataFrame({'close_time':[now-pd.Timedelta(hours=2),now+pd.Timedelta(hours=1),pd.NaT,now-pd.Timedelta(hours=1)],'close':[1,2,3,4]})
    assert list(MultiTimeframeWaveEngine._drop_unfinished(df).close)==[1,4]
