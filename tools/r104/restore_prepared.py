"""Rehydrate immutable arrays using the full-cutoff, verified signal-only artifact.
No indicator recomputation: no new signals are requested. The replay still checks
all per-symbol semantic digests against the frozen input contract before advance.
"""
import argparse, collections, json, os, pickle, time
from concurrent.futures import ProcessPoolExecutor
from pathlib import Path
import numpy as np
import pandas as pd
from tools.r103 import corpus
from research import run_williams_portfolio_backtest as original
from tools.r103.run_prefix import sha

def restore(job):
    root,sym,rows,warm,prior,record,out,end=job
    p=prior/(sym+'.pkl')
    if sha(p)!=record['prepared_sha256']:raise ValueError('signal archive digest mismatch: '+sym)
    with p.open('rb') as f:old=pickle.load(f)
    if old['signal_end']!=end:raise ValueError('not full-cutoff frozen signal archive')
    def load(kind,frame):return [original.archive_file_for(root,r) for r in rows if r['kind']==kind and r['frame']==frame]
    h1=original._load_klines([root/'warmup'/sym/Path(r['path']).name for r in warm]+load('klines','1h'))
    c=original._load_klines(load('klines','5m'));m=original._load_klines(load('markPriceKlines','5m'));fund=original._load_funding(load('fundingRate',''))
    timeline=np.arange(corpus.START,corpus.END,corpus.M,dtype=np.int64);ms=h1.index.as_unit('ms').asi8
    assert np.array_equal(ms,np.arange(int(pd.Timestamp('2024-03-01T00:00:00Z').timestamp()*1000),corpus.END,corpus.H,dtype=np.int64))
    assert all(np.array_equal(df.index.as_unit('ms').asi8,timeline) for df in (c,m))
    fm=collections.defaultdict(list)
    for r in fund.itertuples(index=False):
        t=int(r.time_ms);assert corpus.START<=t<corpus.END;fm[(t-corpus.START)//corpus.M].append({'time_ms':t,'rate':float(r.rate),'interval_hours':int(r.interval_hours)})
    agg=c.resample('1h').agg({'open':'first','high':'max','low':'min','close':'last','volume':'sum','trades':'sum'});hourly=h1.loc[agg.index]
    diff={k:int(np.count_nonzero(~np.isclose(hourly[k],agg[k],rtol=0,atol=1e-10))) for k in agg.columns}
    data={'contract':{k:c[k].to_numpy(dtype=np.float64) for k in ('open','high','low','close')},'mark':{'mark_'+k:m[k].to_numpy(dtype=np.float64) for k in ('open','high','low','close')},'h1':h1,'h1_close_rows':(np.searchsorted(ms+corpus.H,timeline,side='right')-1).astype(np.int32)}
    dest=out/(sym+'.pkl');tmp=out/(sym+'.tmp')
    with tmp.open('wb') as f:pickle.dump(dict(data=data,signals=old['signals'],funding=dict(fm),signal_end=end),f,protocol=5)
    os.replace(tmp,dest)
    result=dict(symbol=sym,h1=len(h1),m5=len(c),funding=len(fund),signals=sum(map(len,old['signals'].values())),h1_vs_m5_differences=diff,prepared_sha256=sha(dest),signal_end=end)
    print('PREPARED',json.dumps(result),flush=True);return result

def main():
    p=argparse.ArgumentParser();p.add_argument('--root',type=Path,required=True);p.add_argument('--previous',type=Path,required=True);p.add_argument('--output',type=Path,required=True);p.add_argument('--workers',type=int,default=2);a=p.parse_args();a.output.mkdir(exist_ok=True,parents=True)
    m,w,d=corpus.records(a.root);prior=json.loads((a.previous/'prepare.json').read_text());assert prior['manifest_sha256']==d;rows={r['symbol']:r for r in prior['symbols']};assert set(rows)==set(m['symbols']);jobs=[]
    for s in m['symbols']:
        rr=[r for r in m['archives'] if r['symbol']==s];ww=[r for r in w if r['symbol']==s];assert len(rr)==96 and len(ww)==8
        jobs.append((a.root,s,rr,ww,a.previous,rows[s],a.output,corpus.END))
    t=time.monotonic()
    with ProcessPoolExecutor(max_workers=a.workers) as pool:result=list(pool.map(restore,jobs))
    (a.output/'prepare.json').write_text(json.dumps({'manifest_sha256':d,'seconds':time.monotonic()-t,'symbols':result},indent=2))
if __name__=='__main__':main()
