import sys,json,collections
from pathlib import Path
from decimal import Decimal as D
from datetime import datetime,timezone
import matplotlib
matplotlib.use('Agg')
import matplotlib.pyplot as plt
from research.autonomous_r91.review import read_rows
E=Path(sys.argv[1]);R=E/'replays';P=Path(sys.argv[2]);H=3600000

def dump(name,body):(E/name).write_text(json.dumps(body,sort_keys=True,indent=2,default=str)+'\n')
def aggregate(rows,keys):
 buckets=collections.defaultdict(list)
 for r in rows:buckets[tuple(r[k] for k in keys)].append(r)
 return [dict(zip(keys,k),n=len(v),net=sum((r['net_pnl'] for r in v),D(0)),gross=sum((r['gross_pnl'] for r in v),D(0)),fees=sum((r['fees'] for r in v),D(0)),funding=sum((r['funding'] for r in v),D(0)),MFE_ge_1=sum(r['MFE_R_lower'] is not None and r['MFE_R_lower']>=1 for r in v)) for k,v in sorted(buckets.items(),key=lambda z:str(z[0]))]
wm={};cross={};all_ids=None
for m in ('U','T'):
 for mode in ('A','B'):
  path=R/mode/f'PORTFOLIO_{m}_ENTRY_FIRST';signals=[x for x in read_rows(path/'signals.jsonl') if x['signal_type']=='FRACTAL'];ids={x['signal_id'] for x in signals};assert len(ids)==393
  if all_ids is None:all_ids=ids
  else:assert ids==all_ids
  fills=collections.defaultdict(list)
  for x in read_rows(path/'fills.jsonl'):
   if x.get('signal_id'):fills[x['signal_id']].append(x)
  campaigns={x['campaign_id']:x for x in read_rows(path/'campaigns.jsonl')};reviews=collections.defaultdict(list)
  for x in read_rows(path/'stop_review.jsonl'):reviews[x['campaign_id']].append(x)
  rec=[]
  for x in signals:
   ff=fills[x['signal_id']];rr=[]
   for f in ff:
    if f['campaign_id'] in campaigns:
     c=campaigns[f['campaign_id']];rr.append({'fill':f,'campaign':c,'review_counts':dict(collections.Counter(r['kotlin']['decision'] for r in reviews[c['campaign_id']]))})
   rec.append(dict(signal=x,model_fills=ff,linked_campaigns=rr))
  wm[f'{mode}_{m}']=rec
  closed=[x for x in campaigns.values() if x['initial_wise_man']=='FRACTAL' and x['status']=='CLOSED'];cross[f'{mode}_{m}']={k:aggregate(closed,v) for k,v in [('exit_direction',['exit_reason','direction']),('context',['market_regime']),('additions',['additions']),('exit',['exit_reason']),('direction',['direction'])]};cross[f'{mode}_{m}']['signal_fates']=dict(collections.Counter(x['decision_status'] for x in signals));cross[f'{mode}_{m}']['initial_closed_count']=len(closed);cross[f'{mode}_{m}']['initial_closed_net']=sum((x['net_pnl'] for x in closed),D(0))
dump('R102_WM3_393_fates.json',wm);dump('R102_WM3_cross_tabs.json',cross)
# Preserve 98 original records with updated 500/500 frozen decision linkage.
old=json.loads((P/'MFE_review_linkage.json').read_text());rr=json.loads((E/'R102_historical_3746.json').read_text())['rows'];byid={(x['policy'],x['id']):x for x in rr};matches=0
for r in old['records']:
 linked=[]
 for id_ in r['matched_reviewer_fixture_ids']:
  q=byid.get((r['policy'],str(id_)))
  if q is not None:linked.append(q)
 r['R102_current_window_reviews']=linked;r['R102_causal_status']='UNRESOLVED';matches+=len(linked)
dump('R102_historical_MFE98.json',{'scope':'Original frozen path linkage; no changed chronological replay or signed execution.', 'records':old['records'],'linked':matches})
# Actual replay curves; no reconstructed interpolations of individual executions.
for metric,title,file in [('equity','Equity curve — shared wallet (USDT)','R102_equity.png'),('drawdown_pct','Drawdown — shared wallet (%)','R102_drawdown.png')]:
 fig,ax=plt.subplots(figsize=(12,5))
 for mode in ('A','B'):
  for m in ('U','T'):
   a=read_rows(R/mode/f'PORTFOLIO_{m}_ENTRY_FIRST'/'equity_curve.jsonl');ax.plot([datetime.fromtimestamp(x['time_ms']/1000,timezone.utc) for x in a],[float(x[metric]) for x in a],label=f'{mode} {m}')
 ax.set_title(title);ax.set_xlabel('UTC, October 2026');ax.legend();ax.grid(alpha=.2);fig.autofmt_xdate();fig.tight_layout();fig.savefig(E/file,dpi=150);plt.close(fig)
for sym in ('BTCUSDT','ETHUSDT'):
 fig,ax=plt.subplots(figsize=(13,5));raw=[x.split('\t') for x in (R/'bars'/f'{sym}_H1.tsv').read_text().splitlines()];h1=[x for x in raw if 1790812800000<=int(x[0])<1793491200000];ax.plot([datetime.fromtimestamp(int(x[0])/1000,timezone.utc) for x in h1],[float(x[4]) for x in h1],label='H1 contract close',alpha=.6)
 for m in ('A','B'):
  p=R/m/f'PORTFOLIO_U_ENTRY_FIRST';rows=[x for x in read_rows(p/'fills.jsonl') if x['symbol']==sym and x['purpose']=='INITIAL'];ax.scatter([datetime.fromtimestamp(x['time_ms']/1000,timezone.utc) for x in rows],[float(x['price']) for x in rows],marker='^',s=14,label=m+' initial model fills');c=[x for x in read_rows(p/'campaigns.jsonl') if x['symbol']==sym and x['status']=='CLOSED'];ax.scatter([datetime.fromtimestamp(x['exit_time_ms']/1000,timezone.utc) for x in c],[float(x['exit_price']) for x in c],marker='x',s=18,label=m+' model exits')
 ax.set_title(sym+' joint U — A vs B modeled fills (historical close)');ax.legend();ax.grid(alpha=.2);fig.autofmt_xdate();fig.tight_layout();fig.savefig(E/f'R102_{sym}_model_fills.png',dpi=150);plt.close(fig)
print('WM3 results:',{k:{'closed':v['initial_closed_count'],'net':str(v['initial_closed_net'])} for k,v in cross.items()},'historical linked',matches)
