"""Single-load, checkpointed R103 continuation; exact SHA256 contract, no orders.
All prior semantic digests are checked before any advancement. Retain the same
PortfolioSimulator and original typed Kotlin reviewer. Research only.
"""
import argparse, dataclasses, hashlib, json, os, pickle, time, gc, zipfile, shutil
from pathlib import Path
import numpy as np
import pandas as pd
from research.williams_portfolio_engine import PortfolioSimulator
from research.run_williams_portfolio_backtest import START_MS, END_MS, fetch_exchange_specs, _aggregate_higher
from williams_wave_hierarchy import wave_bars_from_dataframe
from tools.r102_stop import replay
from tools.r103.checkpoint import attach_journal,IMMUTABLE
from tools.r104.checkpoint_io import restore_stream as restore
from tools.r103.run_prefix import sha,canonical,output

def load_both(root,barroot,oldcut,cut):
 manifest=json.loads((root/'prepare.json').read_text());data={};signals={};funding={};syms=[];oldsemantic={};semantic={};replay.HIST={}
 for row in manifest['symbols']:
  s=row['symbol'];p=root/(s+'.pkl');assert sha(p)==row['prepared_sha256'];
  with p.open('rb') as f:x=pickle.load(f)
  assert x['signal_end']>=cut
  syms.append(s);data[s]=x['data'];signals[s]=x['signals'];funding[s]=x['funding'];h=hashlib.sha256()
  for k,arr in sorted(x['data']['contract'].items()):h.update(k.encode());h.update(arr.tobytes())
  for k,arr in sorted(x['data']['mark'].items()):h.update(k.encode());h.update(arr.tobytes())
  h.update(pd.util.hash_pandas_object(x['data']['h1'],index=True).values.tobytes());h.update(x['data']['h1_close_rows'].tobytes())
  h_old=h.copy()
  for i,rs in sorted(signals[s].items()):
   if START_MS+i*300000>=cut:continue
   for r in rs:
    r['signal']=dataclasses.replace(r['signal'],created_at_ms=r['known_at_ms'])
    payload=canonical([i,r['signal'].to_dict(),r['known_at_ms'],r['context']]).encode();h.update(payload)
    if START_MS+i*300000<oldcut:h_old.update(payload)
  f=canonical(funding[s]).encode();h.update(f);h_old.update(f);semantic[s]=h.hexdigest();oldsemantic[s]=h_old.hexdigest()
  h1=data[s]['h1'];h4,_=_aggregate_higher(h1,'4h',4*3600000);replay.HIST[s]={}
  for frame,df in [('H1',h1),('H4',h4)]:
   bars=wave_bars_from_dataframe(df);replay.HIST[s][frame]=(bars,[b.t for b in bars]);p=barroot/f'{s}_{frame}.tsv';p.write_text(''.join('\t'.join(map(str,(b.t,b.o,b.h,b.l,b.c,b.v)))+'\n' for b in bars))
  data[s].pop('h1_indicators',None);del x
 specs,specsha,_=fetch_exchange_specs();common=dict(symbols=syms,data=data,timeline=np.arange(START_MS,END_MS,300000,dtype=np.int64),signals_by_index=signals,funding_by_index=funding,specs=specs,initial_capital=5000,fee_rate=.0005,slippage_rate=.0005,trail_bars=5,collect=True)
 base=dict(corpus_manifest=manifest['manifest_sha256'],spec_sha256=specsha,fee=.0005,slip=.0005,capital=5000,terminal=END_MS)
 return common,dict(base,semantic=oldsemantic,signal_cutoff=oldcut),dict(base,semantic=semantic,signal_cutoff=cut)

def save_stream(sim,path,contract):
 if not sim._run_started or getattr(sim,'_advance_failed',False) or getattr(sim,'_finished',False):raise RuntimeError('not clean')
 path=Path(path);temp=path.with_suffix('.tmp');statefile=path.with_suffix('.pkl.tmp');sim.digest.flush()
 state={k:v for k,v in vars(sim).items() if k not in IMMUTABLE}
 try:
  with statefile.open('wb') as f:pickle.dump(state,f,protocol=5)
  meta={'schema':1,'input_contract':contract,'cursor':sim._cursor,'terminal':sim._terminal_index,'state_sha256':sha(statefile),'digest':sim.digest.hexdigest()}
  with zipfile.ZipFile(temp,'w',zipfile.ZIP_DEFLATED) as z:
   z.writestr('metadata.json',json.dumps(meta,sort_keys=True));z.write(statefile,'state.pkl');z.write(sim.digest.path,'digest.bin')
  with temp.open('rb') as f:os.fsync(f.fileno())
  os.replace(temp,path);fd=os.open(path.parent,os.O_DIRECTORY)
  try:os.fsync(fd)
  finally:os.close(fd)
  return sha(path)
 finally:statefile.unlink(missing_ok=True)

def main():
 p=argparse.ArgumentParser();p.add_argument('--prepared',type=Path,required=True);p.add_argument('--out',type=Path,required=True);p.add_argument('--jar',type=Path,required=True);p.add_argument('--policy',choices=['U','T'],default='U');p.add_argument('--variant',choices=['A','B'],default='B');p.add_argument('--end',required=True);p.add_argument('--resume',type=Path);p.add_argument('--resume-sha');p.add_argument('--resume-contract-cut');p.add_argument('--days',type=int,default=14);p.add_argument('--cache',action='store_true');a=p.parse_args();d=a.out;d.mkdir(parents=True,exist_ok=False);bars=d/'bars';bars.mkdir();cut=int(pd.Timestamp(a.end).timestamp()*1000);oldcut=int(pd.Timestamp(a.resume_contract_cut).timestamp()*1000) if a.resume else cut;assert START_MS<cut<=END_MS and 0<a.days<=30
 common,old,contract=load_both(a.prepared,bars,oldcut,cut);extra=dict(policy=a.policy,variant=a.variant,intrabar='ENTRY_FIRST',funding_boundary='BEFORE_OPEN_ACTIONS',jar_sha=sha(a.jar) if a.variant=='B' else None);old.update(extra);contract.update(extra)
 if a.resume:
  assert sha(a.resume)==a.resume_sha
  with zipfile.ZipFile(a.resume) as z:meta=json.loads(z.read('metadata.json'))
  assert old==meta['input_contract'],('prior contract mismatch',[(k,old[k],meta['input_contract'].get(k)) for k in old if old[k]!=meta['input_contract'].get(k)])
  print('PRIOR_CONTRACT_MATCH',meta['cursor'],meta['digest'],flush=True)
 print('INPUT_VERIFIED',canonical(contract),flush=True);gc.collect();t=time.monotonic()
 cache=None
 if a.cache:
  from tools.r104.reviewer_cache import ClosedWindowCache
  cache=ClosedWindowCache();cache.install()
 with (d/'stop_review.jsonl').open('w') as trace:
  host=replay.Host('B',a.jar,bars,trace) if a.variant=='B' else None
  sim=PortfolioSimulator(**common,opposite_policy=a.policy,intrabar_policy='ENTRY_FIRST',stop_reviewer=host)
  if a.resume:restore(sim,a.resume,a.resume_sha,old,d/'digest.bin')
  else:attach_journal(sim,d/'digest.bin')
  end=(cut-START_MS)//300000
  try:
   for stop in list(range(getattr(sim,'_cursor',0)+288*a.days,end,288*a.days))+[end]:
    sim.advance(stop);ch=save_stream(sim,d/'checkpoint.zip',contract);trace.flush();os.fsync(trace.fileno());print('CHECKPOINT',stop,ch,sim.balance,sim.digest.hexdigest(),flush=True)
    (d/'latest.json').write_text(json.dumps({'cursor':stop,'checkpoint_sha256':ch,'event_sha256':sim.digest.hexdigest(),'equity':sim.equity_rows[-1]['equity'],'reviews':host.count if host else 0,'contract':contract}))
   output(sim,d,contract,ch,host.count if host else 0,time.monotonic()-t)
  finally:
   if host:host.close()
   sim.digest.close()
   if cache:cache.uninstall();print('CACHE',cache.hits,cache.misses,flush=True)
if __name__=='__main__':main()
