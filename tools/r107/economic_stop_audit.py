"""Archived campaign and Adaptive STOP diagnostic, no new trading filter.
Use Decimal for recorded cash flows, closed H1 phase only. Post-outcome groupings
are descriptive, never an authorization or independent OOS.
"""
import collections, gzip, hashlib, json, zipfile, sys
from decimal import Decimal as D
from pathlib import Path
from bisect import bisect_right
from tools.r107.reanchor_counterfactual import VARIANTS,sha
from tools.r106.alligator_economics import geometry
from tools.r103.corpus import H,START,END
from research.run_williams_portfolio_backtest import archive_file_for,_load_klines
from tools.r103.corpus import records

def main(root,orig,out):
 reclassified={}
 with gzip.open(root/'parent/reclassified_campaigns.jsonl.gz','rt') as f:
  for line in f:
   x=json.loads(line);key=(x['variant'],x['campaign_id']);assert key not in reclassified;reclassified[key]=x
 campaigns=collections.defaultdict(list);p=orig/'Williams_R105_Rev2_evidence.zip';assert sha(p)=='79318b9840f0202429f0a69f4db8d35260fbb5404445778c3d008fb9f6e2eb2a'
 with zipfile.ZipFile(p) as z:
  mm={n.lstrip('./'):h for h,n in (s.split(maxsplit=1) for s in z.read('MANIFEST.sha256').decode().splitlines())}
  for v in VARIANTS:
   n=v+'_campaign_diagnostics.jsonl.gz';blob=z.read(n);assert hashlib.sha256(blob).hexdigest()==mm[n]
   for line in gzip.decompress(blob).splitlines():
    row=json.loads(line)['original'];k=(v,row['campaign_id']);phase=reclassified.pop(k);assert D(row['net_pnl'])==D(phase['net']);campaigns[row['symbol']].append((v,row,phase))
 assert not reclassified
 m,w,d=records(root/'corpus');groups={};counts=collections.Counter();stopgroups={};review_index={};earlier={};details=[]
 def agg(target,key,row):
  a=target.setdefault('|'.join(key),{'n':0,'losses':0,'gross':D(0),'net':D(0),'fees':D(0),'funding':D(0),'holding_hours':D(0),'additions':0,'MFE_ge_1_lower_losses':0});a['n']+=1;net=D(row['net_pnl']);a['losses']+=net<0;a['net']+=net;a['gross']+=D(row['gross_pnl']);a['fees']+=D(row['fees']);a['funding']+=D(row['funding']);a['holding_hours']+=D(row['exit_time_ms']-row['entry_time_ms'])/H;a['additions']+=row['additions'];a['MFE_ge_1_lower_losses']+=net<0 and D(row['MFE_R_lower'])>=1
 for sym,rows in campaigns.items():
  paths=[]
  for r in sorted([r for r in w if r['symbol']==sym]+[r for r in m['archives'] if r['symbol']==sym and r['kind']=='klines' and r['frame']=='1h'],key=lambda x:x['month']):
   p=root/'corpus'/'warmup'/sym/Path(r['path']).name if 'kind' not in r else archive_file_for(root/'corpus',r);assert sha(p)==r['sha256'];paths.append(p)
  frame=_load_klines(paths);times,_,phases,_=geometry(frame);available=[int(t)+H for t in times];assert all(b-a==H for a,b in zip(available,available[1:]));
  for v,r,x in sorted(rows,key=lambda y:(y[0],y[1]['entry_time_ms'])):
   entry=int(r['entry_time_ms']);signal=int(r['signal_time_ms'])+H;ctx=int(x['context_as_of']);assert signal<=entry and ctx<=entry
   f=lambda t:phases[bisect_right(available,t)-1];sp=f(signal);ep=f(entry);cp=x['computed_alligator'];assert f(ctx)==cp
   wm=r['initial_wise_man'];side=r['direction'];net=D(r['net_pnl']);age=(entry-signal)/H;lag=(entry-ctx)/H;key=(v,sym);prior=earlier.get(key);earlier[key]=r
   ab='0-1h' if age<1 else '1-6h' if age<6 else '6-24h' if age<24 else '24h+';rep=bool(prior and prior['direction']==side and 0<=entry-int(prior['exit_time_ms'])<=24*H)
   counts['campaigns']+=1;counts['context_vs_fill_phase_changed']+=cp!=ep;counts['signal_vs_fill_phase_changed']+=sp!=ep;counts['reentry_same_side_within24h']+=rep
   agg(groups,('phase_context',v,wm,side,cp),r);agg(groups,('phase_fill',v,wm,side,ep),r);agg(groups,('phase_transition',v,wm,side,sp,ep),r);agg(groups,('age',v,wm,side,ab),r);agg(groups,('reentry',v,wm,side,'YES' if rep else 'NO'),r);agg(groups,('instrument',v,wm,side,sym),r);agg(groups,('pyramid',v,wm,side,str(r['additions'])),r);agg(groups,('exit',v,wm,side,r['strategic_exit_reason']),r)
   hist=json.loads(r['stop_history']);assert hist;counts['stop_histories']+=1;counts['stop_tightenings']+=len(hist)-1
   sign=1 if side=='LONG' else -1
   for a,b in zip(hist,hist[1:]):
    if sign*(D(str(b['stop']))-D(str(a['stop'])))<=0 or int(b['time_ms'])<int(a['time_ms']):counts['nonmonotonic_stop']+=1
   if net<0 and D(r['MFE_R_lower'])>=1:
    counts['MFE_ge_1_lower_losses']+=1
    if r['strategic_exit_reason']=='TRAILING_STOP':
     counts['MFE_ge_1_trailing_losses']+=1;kind='NO_TIGHTENING' if len(hist)==1 else 'EARLY_FIRST_TIGHTENING' if int(hist[1]['time_ms'])//H-entry//H<5 else 'LATER_FIRST_TIGHTENING';avg=D(r['average_entry_price']);loss_stop=sign*(D(r['final_stop'])-avg)<0
     agg(stopgroups,(v,wm,side,kind,'LOSS_SIDE' if loss_stop else 'NONLOSS_SIDE'),r)
   if v.startswith('Adaptive'):review_index[(v,r['campaign_id'])]=r
   details.append({'variant':v,'campaign':r['campaign_id'],'wm':wm,'side':side,'phase_source':sp,'phase_context':cp,'phase_entry':ep,'age_hours':age,'context_lag_hours':lag,'net':str(net),'same_side_reentry_within24h':rep})
  print('CAMPAIGNS',sym,len(rows),flush=True)
 assert counts['campaigns']==25797
 with gzip.open(out/'economic_phase_entry_rows.jsonl.gz','wt') as f:
  for row in details:f.write(json.dumps(row,separators=(',',':'))+'\n')
 result={'scope':'frozen campaign post-outcome description; no OOS or causal veto','counts':dict(counts),'groups':groups,'stop_groups':stopgroups}
 (out/'economic_stop_audit.json').write_text(json.dumps(result,default=str,indent=2));print('TOTAL',dict(counts),flush=True)
if __name__=='__main__':main(*map(Path,sys.argv[1:]))
