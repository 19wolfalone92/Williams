"""Read-only scanner causal audit on frozen historical frames, no broker/client I/O.
Runs actual FuturesWilliamsScanner.analyse and per-symbol TC2 arbitration.
This is not a portfolio/order replay: no historical bid/ask or exchange account
snapshot is manufactured. Higher frames are complete aggregates of H1/M5.
"""
import argparse, hashlib, json, os
from pathlib import Path
from unittest.mock import patch
import pandas as pd
from tools.r103.corpus import records,H
from research.run_williams_portfolio_backtest import archive_file_for,_load_klines,_aggregate_higher,fetch_exchange_specs
from futures_williams_runtime import FuturesWilliamsScanner,_select_tc2_initial_candidate
from williams_wave_hierarchy import FRAME_MS
from williams_edition_rules import TC2

class HistoricalReadOnly:
    time_offset_ms=0
    def __init__(self,metadata):self.metadata=metadata
    def exchange_info(self,symbol):return {'symbols':[self.metadata[symbol]]}
    def book_ticker(self,symbol):return {} # no source for historical quote
    def klines(self,*args,**kwargs):raise AssertionError('No network fallback')

def sha(path):return hashlib.sha256(path.read_bytes()).hexdigest()
def load(root,manifest,warm,sym,rank_only=False):
    rr=[r for r in manifest['archives'] if r['symbol']==sym and r['kind']=='klines']
    paths={}
    for r in rr:
        if rank_only and r['frame']!='1h':continue
        p=archive_file_for(root,r);assert sha(p)==r['sha256'];paths.setdefault(r['frame'],[]).append(p)
    ww=[]
    for r in warm:
        if r['symbol']!=sym:continue
        p=root/'warmup'/sym/Path(r['path']).name;assert sha(p)==r['sha256'];ww.append(p)
    h1=_load_klines(ww+paths['1h']);m5=None if rank_only else _load_klines(paths['5m'])
    assert (h1.index.as_unit('ms').asi8[1:]-h1.index.as_unit('ms').asi8[:-1]==H).all()
    if m5 is not None:assert (m5.index.as_unit('ms').asi8[1:]-m5.index.as_unit('ms').asi8[:-1]==300000).all()
    return h1,m5

def clean_signal(s):
    return [s.signal_id,s.strategy_profile,s.role.value,s.signal_type.value,s.side,s.signal_bar_time_ms,s.trigger_price,s.protective_reference,s.expires_at_ms]

def run(root,changes,out,rank_only=False):
    m,w,d=records(root);_,_,meta=fetch_exchange_specs();client=HistoricalReadOnly({s['symbol']:s for s in meta['symbols']})
    results=[]
    for sym in sorted({c['symbol'] for c in changes}):
        h1,m5=load(root,m,w,sym,rank_only);frames={'1h':h1,'5m':m5}
        def fetch(_client,symbol,frame,limit):
            assert symbol==sym
            if frame not in FRAME_MS or FRAME_MS[frame]<300000:
                raise ValueError('Historical frame unavailable')
            step=FRAME_MS[frame]
            if frame not in frames:
                source=h1 if step%H==0 else m5;source_step=H if step%H==0 else 300000
                rule=frame.replace('m','min') if frame.endswith('m') else frame
                agg,_=_aggregate_higher(source,rule,step)
                counts=source.resample(rule,label='left',closed='left',origin='start_day').size()
                frames[frame]=agg.loc[counts.reindex(agg.index)==step//source_step]
            df=frames[frame];available=df.loc[df.index.as_unit('ms').asi8+step<=now].tail(limit).copy()
            available['close_time']=available.index+pd.to_timedelta(step-1,unit='ms')
            return available
        for x in [c for c in changes if c['symbol']==sym]:
            for k in range(6):
                now=x['t']+x['frame_hours']*H+k*H
                with patch('futures_williams_runtime.fetch_klines',fetch),patch('time.time',lambda:now/1000):
                    scanner=FuturesWilliamsScanner(client)
                    if rank_only:
                        # TC2 correction_context is observation_only; no rank
                        # input is read from the optional hierarchy report.
                        def unavailable(*a,**k):raise ValueError('HIERARCHY_OBSERVER_EXCLUDED_IN_RANK_AUDIT')
                        scanner.wave_hierarchy=unavailable
                    cs=scanner.analyse(sym);winner,reason=_select_tc2_initial_candidate(cs)
                results.append(dict(case=x,as_of=now,history=scanner.history_readiness.get(sym),
                    contexts=scanner.latest_directional_view.get(sym),
                    candidates=[dict(signal=clean_signal(c.signal),all_signals=sorted(clean_signal(s) for s in c.all_signals),score=c.score,htf=c.htf_confirmed,mode=c.trade_mode) for c in cs],
                    winner=clean_signal(winner.signal) if winner else None,reason=reason))
                out.write_text(json.dumps({'manifest':d,'rank_only':rank_only,'results':results},indent=2,allow_nan=False))
                print(sym,now,len(cs),reason,flush=True)
        del h1,m5,frames
        out.write_text(json.dumps({'manifest':d,'rank_only':rank_only,'results':results},indent=2,allow_nan=False))
    return results
if __name__=='__main__':
    p=argparse.ArgumentParser();p.add_argument('root',type=Path);p.add_argument('changes',type=Path);p.add_argument('out',type=Path);p.add_argument('--symbol');p.add_argument('--case-index',type=int);p.add_argument('--rank-only',action='store_true');a=p.parse_args()
    import futures_williams_runtime as runtime
    print('runtime_source',runtime.__file__,flush=True)
    os.environ['WILLIAMS_SIGNAL_PROFILE']=TC2
    changes=json.loads(a.changes.read_text())['changes']
    if a.case_index is not None:changes=[changes[a.case_index]]
    if a.symbol:changes=[c for c in changes if c['symbol']==a.symbol]
    run(a.root,changes,a.out,a.rank_only)
