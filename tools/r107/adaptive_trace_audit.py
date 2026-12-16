"""Read exact archived adaptive decisions; count review observations, not trades.
Adaptive T prefix and continuation; U only physically archived intervals.
No claim that any alternative STOP would have changed realized result.
"""
import collections, gzip, hashlib, json, zipfile, sys
from decimal import Decimal as D
from pathlib import Path
from tools.r107.reanchor_counterfactual import sha

def main(root,out):
 diag=root/'Williams_R105_Rev2_evidence.zip';assert sha(diag)=='79318b9840f0202429f0a69f4db8d35260fbb5404445778c3d008fb9f6e2eb2a'
 closed={}
 with zipfile.ZipFile(diag) as z:
  m={n.lstrip('./'):h for h,n in (s.split(maxsplit=1) for s in z.read('MANIFEST.sha256').decode().splitlines())}
  for v in ('Adaptive_T','Adaptive_U'):
   n=v+'_campaign_diagnostics.jsonl.gz';b=z.read(n);assert hashlib.sha256(b).hexdigest()==m[n]
   for line in gzip.decompress(b).splitlines():
    c=json.loads(line)['original'];closed[(v,c['campaign_id'])]=(D(c['net_pnl']),{(int(s['time_ms']),D(str(s['stop']))) for s in json.loads(c['stop_history'])[1:]})
 prefix='r105_inputs/Williams_R103_local_research_evidence.zip';sources=[('Adaptive_T',prefix,'prefix_B_T/stop_review.jsonl'),('Adaptive_T','r105_inputs/Williams_R104_Adaptive_T_730day_evidence.zip','stop_review.jsonl'),('Adaptive_U',prefix,'prefix_B_U/stop_review.jsonl'),('Adaptive_U','r104/Williams_R104_resume_120day.zip','stop_review.jsonl'),('Adaptive_U','r104/Williams_R104_resume_730day.zip','stop_review.jsonl')];results=[];by_reason=collections.defaultdict(set)
 for v,path,n in sources:
  p=root/path;c=collections.Counter();reason=collections.Counter();first=last=None;h=hashlib.sha256();mismatches=[]
  with zipfile.ZipFile(p) as z:
   m={s.lstrip('./'):h for h,s in (s.split(maxsplit=1) for s in z.read('MANIFEST.sha256').decode().splitlines())}
   if n not in m:print('MISSING',v,path,n,flush=True);continue
   with z.open(n) as f:
    for line in f:
     h.update(line);r=json.loads(line);t=r['time_ms'];first=t if first is None else min(first,t);last=t if last is None else max(last,t);k=r['kotlin'];py=r['python'];decision=k['decision'];block=k['blocker'];choice=k['choice'];c['rows']+=1;c['parity_mismatch']+=not r['parity'] or k!=py;c[decision]+=1;reason[decision+'|'+block+'|'+choice]+=1;sign=1 if r['direction']=='LONG' else -1;fixed=r.get('fixed_proposal');action=r.get('model_action');key=(v,r['campaign_id']);c['closed_campaign_rows']+=key in closed
     if decision=='DEFER' and fixed:c['fixed_would_propose_adaptive_defer']+=1
     if decision=='PROPOSE':
      c['propose_window_'+k['window']]+=1;c['proposal_before_5_full_H1']+=r['post_entry_full_h1']<5
      if action:
       c['action']+=1;price=D(str(action['stop']));old=D(str(r['old_stop']));c['non_tighter_action']+=sign*(price-old)<=0
       if key in closed:
        net,hist=closed[key];c['closed_action']+=1;c['closed_action_matched_stop_history']+=(t,price) in hist;c['closed_action_on_losing_campaign']+=net<0
        if (t,price) not in hist and len(mismatches)<20:mismatches.append({'id':key[1],'time':t,'stop':str(price)})
       if fixed:
        diff=sign*(price-D(str(fixed['stop'])));c['action_vs_fixed_'+('TIGHTER' if diff>0 else 'WIDER' if diff<0 else 'SAME')]+=1
       else:c['adaptive_only_action']+=1
  assert h.hexdigest()==m[n];result={'variant':v,'archive':path,'entry':n,'sha256':h.hexdigest(),'first':first,'last':last,'counts':dict(c),'reason_counts':dict(reason),'mismatches_sample':mismatches};results.append(result);print(v,path,dict(c),flush=True);out.write_text(json.dumps({'scope':'exact archived review intervals only; proposal effects conditional on frozen state; closed outcome joins descriptive, not isolated causal PnL','sources':results},indent=2))
if __name__=='__main__':main(*map(Path,sys.argv[1:]))
