"""R104 research adapter; only use with independently hash-verified corpus.
Retain original extractor and context calculation; compact the extractor input and
reuse immutable WaveBars. Preparation resumes only on verified per-symbol files.
"""
import argparse, dataclasses, hashlib, json, os, pickle, time, collections
from pathlib import Path
from concurrent.futures import ProcessPoolExecutor
import numpy as np
import pandas as pd
from williams_wave_hierarchy import WaveBar
import williams_wave_hierarchy as wave
from tools.r103 import corpus
from research.autonomous_r91.replay import sigs_at as original_sigs
from run_williams_h1_paper_replay import _adjust_local_indicator_indices
from williams_signals import extract_long_signal_specs, extract_short_signal_specs
from tools.r103.run_prefix import sha, canonical

old_wave=wave.wave_bars_from_dataframe
columns=('open','high','low','close','volume','jaw_current','jaw_shifted','teeth_current','teeth_shifted','lips_current','lips_shifted','bullish_reversal_bar','bearish_reversal_bar','ao','ao_green_streak','ao_red_streak','ao_green','ao_red','confirmed_up_level','confirmed_down_level','fractal_up','fractal_down','confirmed_up_center_index','confirmed_down_center_index','confirmed_up_group_start_index','confirmed_down_group_start_index','bullish_alligator','bearish_alligator','alligator_awake','open_time_ms','time_ms','timestamp','time','open_time')
_cache={}

def fast_wave(frame):
    if not isinstance(frame.index,pd.DatetimeIndex) or 'open_time_ms' in frame or 'open_time' in frame:
        return old_wave(frame)
    ind=_cache.get('ind');bars=_cache.get('bars')
    if ind is not None and len(frame) and bars is not None:
        start=ind.index.get_indexer([frame.index[0]])[0];end=start+len(frame)
        if start>=0 and end<=len(ind) and frame.index.equals(ind.index[start:end]):
            # Called only by the unchanged extractors on slices of this immutable frame.
            return bars[start:end]
    return [WaveBar(int(t.timestamp()*1000),*map(float,values)) for t,values in zip(frame.index,frame[['open','high','low','close','volume']].itertuples(index=False,name=None))]

def fast_sigs(ind,i,symbol,tick):
    if _cache.get('ind') is not ind:
        _cache.clear();_cache['ind']=ind
        _cache['compact']=ind.loc[:,[k for k in columns if k in ind]].copy()
        _cache['bars']=[WaveBar(int(t.timestamp()*1000),*map(float,values)) for t,values in zip(ind.index,ind[['open','high','low','close','volume']].itertuples(index=False,name=None))]
    start=max(0,i+1-180)
    w=_adjust_local_indicator_indices(_cache['compact'].iloc[start:i+1],start)
    return list(extract_long_signal_specs(symbol,w,timeframe='1h',tick_size=tick))+list(extract_short_signal_specs(symbol,w,timeframe='1h',tick_size=tick))

def run_job(job):
    _cache.clear();wave.wave_bars_from_dataframe=fast_wave;corpus.sigs_at=fast_sigs
    try:return corpus.prep_symbol(job)
    finally:_cache.clear();wave.wave_bars_from_dataframe=old_wave;corpus.sigs_at=original_sigs

def main():
    p=argparse.ArgumentParser();p.add_argument('--root',type=Path,required=True);p.add_argument('--output',type=Path,required=True);p.add_argument('--end',required=True);p.add_argument('--workers',type=int,default=3);p.add_argument('--previous',type=Path);p.add_argument('--reuse-log',type=Path);a=p.parse_args();a.output.mkdir(exist_ok=True,parents=True)
    m,w,d=corpus.records(a.root);end=int(pd.Timestamp(a.end).timestamp()*1000);rows={}
    if a.reuse_log:
        for l in a.reuse_log.read_text().splitlines():
            if not l.startswith('PREPARED '):continue
            r=json.loads(l[9:]);path=a.output/(r['symbol']+'.pkl')
            if r['signal_end']==end and path.exists() and sha(path)==r['prepared_sha256']:rows[r['symbol']]=r
    jobs=[]
    for s in m['symbols']:
        if s in rows:continue
        rr=[r for r in m['archives'] if r['symbol']==s];ww=[r for r in w if r['symbol']==s];assert len(rr)==96 and len(ww)==8
        jobs.append((a.root,s,rr,ww,end,a.output,a.previous))
    t=time.monotonic()
    with ProcessPoolExecutor(max_workers=a.workers) as pool:
        for x in pool.map(run_job,jobs):rows[x['symbol']]=x
    assert set(rows)==set(m['symbols'])
    (a.output/'prepare.json').write_text(json.dumps({'manifest_sha256':d,'seconds':time.monotonic()-t,'symbols':[rows[s] for s in m['symbols']]},indent=2))
if __name__=='__main__':main()
