"""RESEARCH ONLY: real saved historical corpus, no exchange execution.
A resumable prefix with a fixed two-year terminal, not a closed monthly replay.
"""
import argparse, hashlib, json, os, pickle, time, collections, dataclasses, gc
from pathlib import Path
import numpy as np
import pandas as pd
from research.williams_portfolio_engine import PortfolioSimulator
from research.run_williams_portfolio_backtest import START_MS, END_MS, fetch_exchange_specs, _aggregate_higher
from williams_wave_hierarchy import wave_bars_from_dataframe
from tools.r102_stop import replay
from tools.r103.checkpoint import attach_journal,save,restore

def canonical(x):return json.dumps(x,sort_keys=True,default=str,allow_nan=False)
def sha(p):
 with p.open('rb') as f:return hashlib.file_digest(f,'sha256').hexdigest()
def load(root,barroot,cut):
 manifest=json.loads((root/'prepare.json').read_text());data={};signals={};funding={};syms=[];semantic={};replay.HIST={}
 for row in manifest['symbols']:
  s=row['symbol'];p=root/(s+'.pkl');assert sha(p)==row['prepared_sha256'];x=pickle.loads(p.read_bytes());assert x['signal_end']>=cut
  syms.append(s);data[s]=x['data'];signals[s]=x['signals'];funding[s]=x['funding'];h=hashlib.sha256()
  for k,arr in sorted(x['data']['contract'].items()):h.update(k.encode());h.update(arr.tobytes())
  for k,arr in sorted(x['data']['mark'].items()):h.update(k.encode());h.update(arr.tobytes())
  h.update(pd.util.hash_pandas_object(x['data']['h1'],index=True).values.tobytes());h.update(x['data']['h1_close_rows'].tobytes())
  for i,rs in sorted(signals[s].items()):
   if START_MS+i*300000>=cut:continue
   for r in rs:
    # Wall-clock metadata from legacy factory has no trading effect; normalize
    # to actual causal availability before state hashing and checkpointing.
    r['signal']=dataclasses.replace(r['signal'],created_at_ms=r['known_at_ms'])
    h.update(canonical([i,r['signal'].to_dict(),r['known_at_ms'],r['context']]).encode())
  h.update(canonical(funding[s]).encode());semantic[s]=h.hexdigest()
  h1=data[s]['h1'];h4,_=_aggregate_higher(h1,'4h',4*3600000);replay.HIST[s]={}
  for frame,df in [('H1',h1),('H4',h4)]:
   bars=wave_bars_from_dataframe(df);replay.HIST[s][frame]=(bars,[b.t for b in bars]);p=barroot/f'{s}_{frame}.tsv';payload=''.join('\t'.join(map(str,(b.t,b.o,b.h,b.l,b.c,b.v)))+'\n' for b in bars);p.write_text(payload)
  # The simulator does not consume indicator frames after signal preparation.
  data[s].pop('h1_indicators',None)
 specs,specsha,_=fetch_exchange_specs();common=dict(symbols=syms,data=data,timeline=np.arange(START_MS,END_MS,300000,dtype=np.int64),signals_by_index=signals,funding_by_index=funding,specs=specs,initial_capital=5000,fee_rate=.0005,slippage_rate=.0005,trail_bars=5,collect=True)
 return common,dict(corpus_manifest=manifest['manifest_sha256'],semantic=semantic,signal_cutoff=cut,spec_sha256=specsha,fee=.0005,slip=.0005,capital=5000,terminal=END_MS)
def output(sim,dest,contract,checkpoint_sha,reviews,seconds):
 groups={s:{'closed':0,'closed_net':0.,'wins':0,'open':False,'pending':False} for s in sim.symbols}
 for c in sim.completed_summaries:
  g=groups[c['symbol']];g['closed']+=1;g['closed_net']+=c['net_pnl'];g['wins']+=c['net_pnl']>0
 for s,c in sim.active.items():groups[s]['open']=c['status']=='OPEN';groups[s]['pending']=bool(c.get('pending'))
 for name,rows in [('campaigns',sim.completed_summaries),('signals',sim.signal_records.values()),('fills',sim.fills),('risk_events',sim.risk_events),('events',sim.events),('equity_curve',sim.equity_rows),('daily',sim.daily_rows)]:
  with (dest/(name+'.jsonl')).open('w') as f:
   for r in rows:f.write(canonical(r)+'\n')
 nets=[c['net_pnl'] for c in sim.completed_summaries];wins=sum(x for x in nets if x>0);loss=-sum(x for x in nets if x<0);equity=sim.equity_rows[-1]['equity'];summary=dict(status='RESEARCH_ONLY_PREFIX_NOT_C3',cursor=sim._cursor,end_exclusive=int(sim.timeline[sim._cursor-1])+300000,terminal=END_MS,wallet=sim.balance,equity=equity,net=equity-5000,closed_net=sum(nets),closed=len(nets),open=sum(g['open'] for g in groups.values()),pending=sum(g['pending'] for g in groups.values()),pf=wins/loss if loss else None,win_rate=sum(x>0 for x in nets)/len(nets) if nets else None,drawdown_pct=sim.max_drawdown*100,fees=sim.total_fees,funding=sim.total_funding,slippage=sim.total_slippage,risk_breaches=sim.risk_cap_breach_count,max_risk_pct=sim.max_risk_pct*100,margin_breaches=sim.margin_cap_breach_count,digest=sim.digest.hexdigest(),reviews=reviews,seconds=seconds,contract=contract,checkpoint_sha256=checkpoint_sha,symbols=groups)
 (dest/'summary.json').write_text(json.dumps(summary,indent=2,allow_nan=False));print('RESULT',canonical(summary),flush=True);return summary

def main():
 p=argparse.ArgumentParser();p.add_argument('--prepared',type=Path,required=True);p.add_argument('--out',type=Path,required=True);p.add_argument('--jar',type=Path,required=True);p.add_argument('--policy',choices=['U','T'],required=True);p.add_argument('--variant',choices=['A','B'],required=True);p.add_argument('--end',default='2024-12-01T00:00:00Z');p.add_argument('--scenario',default='ENTRY_FIRST',choices=['ENTRY_FIRST','INVALIDATION_FIRST']);p.add_argument('--resume',type=Path);p.add_argument('--resume-sha');p.add_argument('--resume-contract-cut');p.add_argument('--continuous',action='store_true');a=p.parse_args();d=a.out;d.mkdir(parents=True,exist_ok=False);bars=d/'bars';bars.mkdir();cut=int(pd.Timestamp(a.end).timestamp()*1000);assert START_MS<cut<=END_MS and (cut-START_MS)%300000==0
 # If continuing with extended signal input, verify original prefix first.
 prior_cut=int(pd.Timestamp(a.resume_contract_cut).timestamp()*1000) if a.resume else cut
 common,contract=load(a.prepared,bars,prior_cut);contract.update(policy=a.policy,variant=a.variant,intrabar=a.scenario,funding_boundary='BEFORE_OPEN_ACTIONS',jar_sha=sha(a.jar) if a.variant=='B' else None)
 old_contract=contract.copy()
 if prior_cut!=cut:
  common,contract=load(a.prepared,bars,cut);contract.update({k:v for k,v in old_contract.items() if k not in ('semantic','signal_cutoff')})
 print('INPUT_VERIFIED',canonical(contract),flush=True);gc.collect();t=time.monotonic();reviews=0
 with (d/'stop_review.jsonl').open('w') as trace:
  def make():
   host=replay.Host('B',a.jar,bars,trace) if a.variant=='B' else None
   return PortfolioSimulator(**common,opposite_policy=a.policy,intrabar_policy=a.scenario,stop_reviewer=host),host
  sim,host=make()
  if a.resume:
   restore(sim,a.resume,a.resume_sha,old_contract,d/'digest.bin')
  else:attach_journal(sim,d/'digest.bin')
  end=(cut-START_MS)//300000
  try:
   for stop in ([end] if a.continuous else list(range(getattr(sim,'_cursor',0)+288*7,end,288*7))+[end]):
    sim.advance(stop);ch=save(sim,d/'checkpoint.zip',contract);print('CHECKPOINT',stop,ch,sim.balance,sim.digest.hexdigest(),flush=True)
    if stop<end:
     if host:reviews+=host.count;host.close()
     sim.digest.close();del sim;gc.collect();sim,host=make();restore(sim,d/'checkpoint.zip',ch,contract,d/'digest.bin')
   if host:reviews+=host.count
   output(sim,d,contract,ch,reviews,time.monotonic()-t)
  finally:
   if host:host.close()
   sim.digest.close()
if __name__=='__main__':main()
