"""One preselected STOP action intervention on original October A path.
This tests a single known model/typed-core divergence, not alternate methodology,
real execution, or preventability of all losses. No outcome-based selection.
"""
import argparse, json, hashlib, pickle, collections, time
from pathlib import Path
from concurrent.futures import ProcessPoolExecutor
from research.williams_portfolio_engine import PortfolioSimulator
from tools.r102_stop.replay import py_fields,equal
from research.run_williams_portfolio_backtest import _aggregate_higher
from williams_wave_hierarchy import wave_bars_from_dataframe
from williams_exit_policy import review_tc2_stop_research
import bisect

def sha(p):
 with p.open('rb') as f:return hashlib.file_digest(f,'sha256').hexdigest()
def read(p):return [json.loads(l) for l in p.open()]
def run(job):
 policy,cid,selected=job;old=selected['fixed_proposal'];typed=selected['kotlin'];t=selected['time_ms'];actual=[];counter={'before':0}
 def intervention(*,symbol,campaign,timestamp_ms,mark,tick,h1,fixed_proposal):
  if campaign['campaign_id']!=cid or timestamp_ms!=t:return fixed_proposal
  assert not actual and fixed_proposal==old
  expected=[selected[x] for x in ('old_stop','entry_price','initial_stop','mark','tick','entry_time_ms','quantity')]
  got=[campaign['stop'],campaign['avg_entry'],campaign['initial_stop'],mark,tick,campaign['entry_time_ms'],campaign['qty']]
  assert all(float(a)==float(b) for a,b in zip(expected,got)),(cid,t,expected,got)
  bars,times=H4[symbol];end=bisect.bisect_right(times,t-4*3600000);p=review_tc2_stop_research(selected['direction'],got[0],got[1],got[2],mark,tick,got[5],t,h1[-500:],bars[max(0,end-500):end],campaign_qty=got[6]);ans=list(typed[k] for k in ('window','choice','price','basis','fractal_at','decision','blocker','known_at','earliest'));assert equal(ans,py_fields(p))
  new=None if typed['decision']=='DEFER' else {'stop':float(typed['price']),'reason':typed['basis']};actual.append(dict(time_ms=t,old=old,new=new,blocker=typed['blocker'],state_exact=True));return new
 sim=PortfolioSimulator(**COMMON,opposite_policy=policy,intrabar_policy='ENTRY_FIRST',collect=True,stop_reviewer=intervention);result=sim.run();assert len(actual)==1
 baseline=BASE[policy];base=baseline['byid'][cid];c={x['campaign_id']:x for x in result['campaigns']}.get(cid);changed=[x for x in result['events'] if x.get('campaign_id')==cid and x['time_ms']>=t];prior=[x for x in result['events'] if x['time_ms']<t];assert prior==baseline['prefix_events'][t],('pre-intervention path mismatch',policy,cid,t)
 new_net=c['net_pnl'] if c else None;return dict(policy=policy,campaign_id=cid,status='ISOLATED_MODEL_ACTION_TESTED',intervention=actual[0],base_campaign_net=base['net_pnl'],new_campaign_net=new_net,campaign_delta=new_net-base['net_pnl'] if c else None,base_exit_time=base['exit_time_ms'],new_exit_time=c['exit_time_ms'] if c else None,base_exit_reason=base['exit_reason'],new_exit_reason=c['exit_reason'] if c else None,portfolio_net=result['metrics']['total_net_pnl_usdt'],portfolio_delta=result['metrics']['total_net_pnl_usdt']-baseline['metrics']['total_net_pnl_usdt'],digest=result['digest'],post_intervention_events=changed,actual_scope='single reviewer decision; original A on all other calls, including later same campaign; causal simulated effect, not real prevention proof')

def main():
 global COMMON,BASE,H4
 a=argparse.ArgumentParser();a.add_argument('--parent',type=Path,required=True);a.add_argument('--out',type=Path,required=True);a.add_argument('--workers',type=int,default=1);v=a.parse_args();ev=v.parent/'evidence';p=v.parent/'prepared/prepared.pkl';manifest={l.split(maxsplit=1)[1].strip().lstrip('*'):l.split()[0] for l in (v.parent/'SHA256SUMS.txt').read_text().splitlines()};name=str(p.relative_to(v.parent));expected=next(h for k,h in manifest.items() if k.lstrip('./')==name);assert sha(p)==expected
 COMMON=pickle.loads(p.read_bytes());H4={};BASE={};rec=json.loads((ev/'R102_121_loss_causality.json').read_text())['records'];jobs=[];index=[];seen=set()
 for r in rec:
  policy=r['policy'];cid=r['campaign_id'];assert (policy,cid) not in seen;seen.add((policy,cid));rows=sorted(r['frozen_reviews'],key=lambda x:x['time_ms']);different=[x for x in rows if any(y!='EXACT_MATCH' for y in x['classification'])]
  if different:
   selected=different[0];jobs.append((policy,cid,selected));index.append(dict(policy=policy,campaign_id=cid,first_frozen_difference=selected['time_ms'],classification=selected['classification'],prior_frozen_reviews=len([x for x in rows if x['time_ms']<selected['time_ms']]),status='SELECTED_BEFORE_OUTCOME'))
  else:index.append(dict(policy=policy,campaign_id=cid,status='NO_FROZEN_A_ACTION_DIVERGENCE_OBSERVED_NOT_FULL_ABSENCE_PROOF',frozen_reviews=len(rows)))
 for s in COMMON['symbols']:
  h4,_=_aggregate_higher(COMMON['data'][s]['h1'],'4h',4*3600000);bars=wave_bars_from_dataframe(h4);H4[s]=(bars,[b.t for b in bars])
 # Re-execute A once per policy to verify exact reconstruction before interventions.
 old_summary=json.loads((ev/'replays/A_summary.json').read_text());baseline_info={}
 for policy in ('U','T'):
  sim=PortfolioSimulator(**COMMON,opposite_policy=policy,intrabar_policy='ENTRY_FIRST',collect=True);result=sim.run();old=next(x for x in old_summary if x['case']==f'PORTFOLIO_{policy}_ENTRY_FIRST');assert result['digest']==old['digest'];path=ev/'replays/A'/f'PORTFOLIO_{policy}_ENTRY_FIRST';old_ev=read(path/'events.jsonl');assert result['events']==old_ev
  baseline_info[policy]=dict(digest=result['digest'],events=len(old_ev),net=result['metrics']['total_net_pnl_usdt']);byid={x['campaign_id']:x for x in result['campaigns']};times={x[2]['time_ms'] for x in jobs if x[0]==policy};BASE[policy]=dict(byid=byid,metrics=result['metrics'],prefix_events={t:[x for x in old_ev if x['time_ms']<t] for t in times})
 print('BASELINES',json.dumps(baseline_info),flush=True);v.out.mkdir(parents=True,exist_ok=False);(v.out/'predeclared.json').write_text(json.dumps(dict(baselines=baseline_info,records=index,selected=len(jobs)),indent=2));start=time.monotonic()
 with (v.out/'interventions.jsonl').open('w') as f,ProcessPoolExecutor(max_workers=v.workers) as pool:
  for i,r in enumerate(pool.map(run,jobs),1):
   f.write(json.dumps(r,sort_keys=True,allow_nan=False)+'\n');f.flush();print('CASE',i,len(jobs),r['policy'],r['campaign_id'],r['campaign_delta'],r['portfolio_delta'],round(time.monotonic()-start,1),flush=True)
if __name__=='__main__':main()
