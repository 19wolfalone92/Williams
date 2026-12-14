"""Independent read-only reconciliation of actual A/B journals."""
import json,sys,collections,csv,hashlib
from decimal import Decimal as D
from pathlib import Path
from research.autonomous_r91.review import review_one, read_rows, read_json
E=Path(sys.argv[1]);R=E/'replays';P=Path(sys.argv[2]);plan=json.loads((P/'month_plan.json').read_text());H=3600000

def load(p):return [json.loads(x) for x in p.open() if x.strip()]
def dump(name,body):(E/name).write_text(json.dumps(body,sort_keys=True,indent=2,default=str,allow_nan=False)+'\n')
def categories(x):
 k=x['kotlin'];f=x['fixed_proposal'];cats=[]
 if k['decision']=='DEFER':cats.append('ACCEPT_REJECT_MISMATCH')
 elif D(k['price'])!=D(str(f['stop'])):cats.append('PRICE_MISMATCH')
 if k['basis']!='NONE' and k['basis']!=f['reason']:cats.append('BASIS_MISMATCH')
 return cats or ['EXACT_MATCH']

summary=[];ind={};allreviews=0;maps={};losses=[];wm3=[];matched=[];mfe=[];mode_ids={};counts=collections.Counter();early=collections.Counter();old_probes=[]
for p in sorted((R/'A').iterdir()):
 q=R/'B'/p.name;a=read_json(p/'metrics.json');b=read_json(q/'metrics.json');ar=load(p/'stop_review.jsonl');br=load(q/'stop_review.jsonl');allreviews+=len(ar)+len(br)
 assert all(x['parity'] for x in ar+br)
 # Actual simulator action equality; reviewer proposal is not an exchange ack.
 for path,rr in [(p,ar),(q,br)]:
  actual=[(x['campaign_id'],x['time_ms'],x['new_stop'],x['reason']) for x in load(path/'events.jsonl') if x['event']=='PROTECTIVE_STOP_TIGHTENED']
  proposed=[(x['campaign_id'],x['time_ms'],x['model_action']['stop'],x['model_action']['reason']) for x in rr if x['model_action'] is not None]
  assert actual==proposed,(path,len(actual),len(proposed))
  ind[str(path.relative_to(R))]=review_one(path,plan)
  assert ind[str(path.relative_to(R))]['arithmetic_status']=='PASS'
  assert not ind[str(path.relative_to(R))]['stops']['errors']
  assert not ind[str(path.relative_to(R))]['funding']['early_count']
  assert not ind[str(path.relative_to(R))]['funding']['outside_source_interval_count']
  assert not ind[str(path.relative_to(R))]['causality']['bad_context']
 # Mark-to-market equity delta decomposed by ID into closed campaign amounts,
 # unmatched campaign amounts and open end difference. Shared ID != fixed-path counterfactual.
 ac={x['campaign_id']:x for x in read_rows(p/'campaigns.jsonl')};bc={x['campaign_id']:x for x in read_rows(q/'campaigns.jsonl')}
 closed_a={k:v for k,v in ac.items() if v['status']=='CLOSED'};closed_b={k:v for k,v in bc.items() if v['status']=='CLOSED'}
 both=closed_a.keys()&closed_b.keys();only_a=closed_a.keys()-closed_b.keys();only_b=closed_b.keys()-closed_a.keys()
 def net(d,ks):return sum((d[k]['net_pnl'] for k in ks),D(0))
 d_common=net(closed_b,both)-net(closed_a,both);d_only=net(closed_b,only_b)-net(closed_a,only_a);d_open=(b['total_net_pnl_usdt']-b['closed_campaign_net_pnl_usdt'])-(a['total_net_pnl_usdt']-a['closed_campaign_net_pnl_usdt']);delta=b['total_net_pnl_usdt']-a['total_net_pnl_usdt']
 assert abs(delta-d_common-d_only-d_open)<D('.0000001')
 row=dict(case=p.name,A=a,B=b,delta=delta,common_closed=len(both),only_A_closed=len(only_a),only_B_closed=len(only_b),common_closed_delta=d_common,unmatched_closed_delta=d_only,open_end_delta=d_open,scope='Identity accounting decomposition only; common IDs can have changed size, time, state; not isolated causal PnL attribution.',A_reviews=len(ar),B_reviews=len(br),B_proposals=sum(x['model_action'] is not None for x in br),A_blockers=dict(collections.Counter(x['kotlin']['blocker'] for x in ar)),B_blockers=dict(collections.Counter(x['kotlin']['blocker'] for x in br)))
 summary.append(row)
 if p.name.startswith('PORTFOLIO') and p.name.endswith('ENTRY_FIRST'):
  policy=p.name.split('_')[1];refs=collections.defaultdict(list);brefs=collections.defaultdict(list)
  for x in ar:
   x['classification']=categories(x);x['early']=x['post_entry_full_h1']<5;refs[x['campaign_id']].append(x);old_probes.append(dict(policy=policy,**x));counts.update(x['classification']);
   if x['early']:early.update(x['classification'])
  for x in br:brefs[x['campaign_id']].append(x)
  for x in closed_a.values():
   cid=x['campaign_id'];y=bc.get(cid);rr=refs[cid];rbr=brefs[cid];factors=[]
   if any(z['kotlin']['decision']=='DEFER' for z in rr):factors.append('STOP_REVIEW_DEFECT_CANDIDATE')
   if any(z['early'] and z['kotlin']['decision']=='DEFER' for z in rr):factors.append('STOP_TIMING_DEFECT_CANDIDATE')
   if any('PRICE_MISMATCH' in z['classification'] for z in rr):factors.append('STOP_CALCULATION_CONTRACT_DIFFERENCE')
   if x.get('excursion_ambiguous_intervals',0):factors.append('INTRABAR_AMBIGUITY')
   factors+=['HISTORICAL_DATA_LIMITATION','UNRESOLVED']
   if x['net_pnl']<0:
    l=dict(policy=policy,campaign_id=cid,A=x,B=y,reason_factors=factors,causal_status='UNRESOLVED',frozen_reviews=rr,B_actual_reviews=rbr,scope='Different portfolio paths; no proof of preventability. Model entry-time proxy, historical filters proxy and no signed stop lifecycle.')
    losses.append(l)
    if x.get('MFE_R_lower') is not None and x['MFE_R_lower']>=1:mfe.append(l)
   if x['initial_wise_man']=='FRACTAL':wm3.append(dict(policy=policy,A=x,B=y,A_review_count=len(rr),A_defer_count=sum(z['kotlin']['decision']=='DEFER' for z in rr),B_review_count=len(rbr),causal_status='UNRESOLVED'))
  mode_ids[policy]={k for k,v in closed_a.items() if v['net_pnl']<0}
  for k in sorted(both):matched.append(dict(policy=policy,id=k,A=closed_a[k]['net_pnl'],B=closed_b[k]['net_pnl'],delta=closed_b[k]['net_pnl']-closed_a[k]['net_pnl'],same_entry_time=closed_a[k]['entry_time_ms']==closed_b[k]['entry_time_ms'],same_entry_price=closed_a[k]['entry_price']==closed_b[k]['entry_price'],same_final_quantity=closed_a[k]['quantity']==closed_b[k]['quantity']))
  maps[policy]=dict(total=len(ar),early=sum(z['early'] for z in ar),exact=sum(z['classification']==['EXACT_MATCH'] for z in ar),approved=sum(z['kotlin']['decision']=='PROPOSE' for z in ar),defer=sum(z['kotlin']['decision']=='DEFER' for z in ar),early_approved=sum(z['early'] and z['kotlin']['decision']=='PROPOSE' for z in ar),early_deferred=sum(z['early'] and z['kotlin']['decision']=='DEFER' for z in ar),blockers=dict(collections.Counter(z['kotlin']['blocker'] for z in ar)),categories=dict(collections.Counter(y for z in ar for y in z['classification'])),early_categories=dict(collections.Counter(y for z in ar if z['early'] for y in z['classification'])))
# independent net/gross definitions
for row in summary:
 for mode in ('A','B'):
  path=R/mode/row['case'];c=[x for x in read_rows(path/'campaigns.jsonl') if x['status']=='CLOSED'];m=row[mode];g=sum((max(D(0),x['gross_pnl']) for x in c),D(0));l=sum((max(D(0),-x['gross_pnl']) for x in c),D(0));netg=sum((max(D(0),x['net_pnl']) for x in c),D(0));netl=sum((max(D(0),-x['net_pnl']) for x in c),D(0));assert abs(g-m['gross_profit_usdt'])<D('.0000001') and abs(l-m['gross_loss_usdt'])<D('.0000001');assert abs(netg/netl-m['profit_factor_net'])<D('.0000001')
  row[mode+'_definition_check']={'gross_profit':g,'gross_loss':l,'net_winners':netg,'net_losers':netl,'gross_pf':g/l,'net_pf':netg/netl,'slippage_already_in_fill':True}
assert len(old_probes)==478 and sum(x['early'] for x in old_probes)==276 and len(losses)==121 and len(mfe)==20
print('reviews',allreviews,'monthly',maps,'loss unique',len(mode_ids['U']|mode_ids['T']),'overlap',len(mode_ids['U']&mode_ids['T']),'mfe',len(mfe),flush=True)
dump('R102_monthly_comparison.json',summary);dump('R102_independent_review.json',ind);dump('R102_478_STOP_decisions.json',old_probes);dump('R102_STOP_summary.json',{'joint':maps,'all_reviews':allreviews,'counts_nonexclusive':dict(counts),'early_nonexclusive':dict(early),'scope':'Actual Kotlin typed core vs independent existing Python port on identical closed windows; model action only, not exchange ack.'});dump('R102_121_loss_causality.json',{'observations':len(losses),'unique_ids':len(mode_ids['U']|mode_ids['T']),'overlap':len(mode_ids['U']&mode_ids['T']),'records':losses});dump('R102_monthly_MFE20.json',mfe);dump('R102_WM3_loss.json',wm3);dump('R102_matched_campaigns.json',matched)
