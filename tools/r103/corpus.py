"""Read-only verified R85 corpus; causal signal preparation for a continuous replay.
Only already-saved original archive files, no exchange/API writes.
"""
import argparse, collections, hashlib, json, math, os, pickle, time
from pathlib import Path
from concurrent.futures import ProcessPoolExecutor
import numpy as np
import pandas as pd
from research import run_williams_portfolio_backtest as original
from research.fetch_portfolio_archives import validate,month_bounds
from research.autonomous_r91.replay import sigs_at
from run_williams_h1_paper_replay import _market_regime_frame
from strategy import calculate_indicators,canonical_indicator_config_from_env

H=3600000; M=300000; DAY=86400000
START=original.START_MS; END=original.END_MS

def sha(path):return hashlib.sha256(path.read_bytes()).hexdigest()
def records(root):
 manifest,digest=original.load_manifest(root)
 warm=json.loads((root/'historical_results/warmup_manifest.json').read_text())
 assert len(warm)==120
 return manifest,warm,digest

def audit_symbol(job):
 root,sym,rows,warm=job;root=Path(root);n=0;counts=collections.Counter();errors=[];fund=[]
 for r in rows+warm:
  iswarm='kind' not in r;kind=r.get('kind','klines');step=0 if kind=='fundingRate' else H if r.get('frame','1h')=='1h' else M
  path=root/'warmup'/sym/Path(r['path']).name if iswarm else original.archive_file_for(root,r)
  try:
   raw=path.read_bytes();assert len(raw)==r['bytes'] and hashlib.sha256(raw).hexdigest()==r['sha256'],'archive hash/size'
   facts=validate(raw,kind,step,*month_bounds(*map(int,r['month'].split('-'))))
   assert facts['complete'] and all(facts[k]==r[k] for k in ('rows','first_ms','last_ms')),'archive coverage'
   counts['warmup' if iswarm else kind+':'+r.get('frame','')]+=facts['rows'];n+=1
   if kind=='fundingRate':fund.append(path)
  except Exception as e:errors.append({'path':str(path),'error':repr(e)})
 if len(fund)==24:
  f=original._load_funding(fund);ts=f.time_ms.to_numpy();iv=f.interval_hours.to_numpy()*H
  gaps=int(np.count_nonzero(np.diff(ts)>np.maximum(iv[1:],iv[:-1])+1000))
 else:gaps=None
 return dict(symbol=sym,archives=n,rows=dict(counts),errors=errors,funding_cross_month_gaps=gaps)

def prep_symbol(job):
 root,sym,rows,warm,end,out,previous=job;root=Path(root);out=Path(out)
 def load(kind,frame):return [original.archive_file_for(root,r) for r in rows if r['kind']==kind and r['frame']==frame]
 # Full immutable input arrays, causal indicators and funding; signals evaluated
 # only until the declared prefix boundary, to be extended before advancing.
 h1=original._load_klines([root/'warmup'/sym/Path(r['path']).name for r in warm]+load('klines','1h'))
 contract=original._load_klines(load('klines','5m'));mark=original._load_klines(load('markPriceKlines','5m'));fund=original._load_funding(load('fundingRate',''))
 timeline=np.arange(START,END,M,dtype=np.int64);ms=h1.index.as_unit('ms').asi8
 assert np.array_equal(ms,np.arange(int(pd.Timestamp('2024-03-01T00:00:00Z').timestamp()*1000),END,H,dtype=np.int64))
 assert all(np.array_equal(df.index.as_unit('ms').asi8,timeline) for df in (contract,mark))
 cfg=canonical_indicator_config_from_env({});specs,_,_=original.fetch_exchange_specs();tick=float(specs[sym]['tick'])
 ind=calculate_indicators(h1,cfg);h4,h4close=original._aggregate_higher(h1,'4h',4*H);d1,d1close=original._aggregate_higher(h1,'1D',DAY);h4ind=calculate_indicators(h4,cfg);d1ind=calculate_indicators(d1,cfg);regime=_market_regime_frame(h1)
 def feature(row,k):
  try:
   x=float(row.get(k));return x if math.isfinite(x) else None
  except (ValueError,TypeError):return None
 events=collections.defaultdict(list);signal_start=START
 if previous:
  previous=Path(previous);prior=json.loads((previous/'prepare.json').read_text());prev_row=next(r for r in prior['symbols'] if r['symbol']==sym);path=previous/(sym+'.pkl');assert sha(path)==prev_row['prepared_sha256'];old=pickle.loads(path.read_bytes());signal_start=old['signal_end'];assert START<=signal_start<=end;events.update(old['signals']);del old
 for i in np.flatnonzero((ms+H>=signal_start)&(ms+H<end)):
  i=int(i);known=int(ms[i]+H);found=sigs_at(ind,i,sym,tick)
  if not found:continue
  row=ind.iloc[i];reg=regime.iloc[i]
  ctx={'h1_ao':feature(row,'ao'),'h1_ac':feature(row,'ac'),'h1_jaw':feature(row,'jaw_current'),'h1_teeth':feature(row,'teeth_current'),'h1_lips':feature(row,'lips_current'),'h1_gator_state':str(row.get('gator_state','UNKNOWN')),'h4':original._feature_at(h4ind,h4close,known),'d1':original._feature_at(d1ind,d1close,known),'market_regime':f"{reg.get('trend_regime','UNKNOWN')}|{reg.get('volatility_regime','UNKNOWN')}",'wave_phase':'NOT_INDEPENDENTLY_CLASSIFIED'}
  for sig in found:events[(known-START)//M].append({'signal':sig,'known_at_ms':known,'context':ctx})
 fm=collections.defaultdict(list)
 for r in fund.itertuples(index=False):
  t=int(r.time_ms);assert START<=t<END;fm[(t-START)//M].append({'time_ms':t,'rate':float(r.rate),'interval_hours':int(r.interval_hours)})
 # Compare contract H1 to aggregation of 12 M5 rows across full evaluated period.
 agg=contract.resample('1h').agg({'open':'first','high':'max','low':'min','close':'last','volume':'sum','trades':'sum'})
 hourly=h1.loc[agg.index];diff={k:int(np.count_nonzero(~np.isclose(hourly[k],agg[k],rtol=0,atol=1e-10))) for k in agg.columns}
 data={'contract':{k:contract[k].to_numpy(dtype=np.float64) for k in ('open','high','low','close')},'mark':{'mark_'+k:mark[k].to_numpy(dtype=np.float64) for k in ('open','high','low','close')},'h1':h1,'h1_close_rows':(np.searchsorted(ms+H,timeline,side='right')-1).astype(np.int32),'h1_indicators':ind}
 # Data pkl is locally generated from hash-verified immutable corpus only.
 tmp=out/(sym+'.tmp');dest=out/(sym+'.pkl')
 with tmp.open('wb') as f:pickle.dump(dict(data=data,signals=dict(events),funding=dict(fm),signal_end=end),f,protocol=5)
 os.replace(tmp,dest)
 result=dict(symbol=sym,h1=len(h1),m5=len(contract),funding=len(fund),signals=sum(map(len,events.values())),h1_vs_m5_differences=diff,prepared_sha256=sha(dest),signal_end=end)
 print('PREPARED',json.dumps(result),flush=True);return result

def main():
 p=argparse.ArgumentParser();p.add_argument('mode',choices=['audit','prepare']);p.add_argument('--root',type=Path,required=True);p.add_argument('--output',type=Path,required=True);p.add_argument('--end',default='2024-12-01T00:00:00Z');p.add_argument('--workers',type=int,default=3);p.add_argument('--previous',type=Path);a=p.parse_args();a.output.mkdir(exist_ok=True,parents=True)
 m,w,d=records(a.root);end=int(pd.Timestamp(a.end).timestamp()*1000)
 jobs=[]
 for s in m['symbols']:
  rr=[r for r in m['archives'] if r['symbol']==s];ww=[r for r in w if r['symbol']==s];assert len(rr)==96 and len(ww)==8
  jobs.append((a.root,s,rr,ww) if a.mode=='audit' else (a.root,s,rr,ww,end,a.output,a.previous))
 t=time.monotonic();result=[]
 with ProcessPoolExecutor(max_workers=a.workers) as pool:
  for x in pool.map(audit_symbol if a.mode=='audit' else prep_symbol,jobs):
   print(json.dumps(x),flush=True);result.append(x)
 (a.output/(a.mode+'.json')).write_text(json.dumps({'manifest_sha256':d,'seconds':time.monotonic()-t,'symbols':result},indent=2))
if __name__=='__main__':main()
