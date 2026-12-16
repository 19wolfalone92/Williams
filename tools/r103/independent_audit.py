"""Independent arithmetic over serialized journals, no simulator imports."""
import argparse, csv, json, collections, hashlib
from decimal import Decimal as D, localcontext
from pathlib import Path

def dec(x):return D(str(x))
def lines(p):
 if p.suffix=='.csv':
  with p.open() as f:yield from csv.DictReader(f)
 else:
  with p.open() as f:
   for l in f:yield json.loads(l,parse_float=D)
def emit(x):return json.dumps(x,default=str,sort_keys=True,indent=2)

def financial(p):
 c=list(lines(p/'campaigns.jsonl'));fills=list(lines(p/'fills.jsonl'));events=list(lines(p/'events.jsonl'));equity=list(lines(p/'equity_curve.jsonl'));s=json.loads((p/'summary.json').read_text(),parse_float=D)
 byid={r['campaign_id']:r for r in c};gross=fees=funding=slip=D(0);ledger=collections.defaultdict(lambda:[D(0)]*3);fundkeys=set();bad=[];fee_delta=D(0);gross_delta=D(0);fund_delta=D(0);quantity_delta=D(0);positions={};eventtimes=collections.defaultdict(list)
 for r in fills:
  k=r['campaign_id'];q=dec(r['quantity']);price=dec(r['price']);fee=dec(r['fee']);g=dec(r['gross_pnl']);sign=1 if r['side']=='BUY' else -1;t=int(r['time_ms']);purpose=r['purpose'];eventtimes[k].append(t)
  fee_delta=max(fee_delta,abs(fee-q*price*D('.0005')));fees+=fee;gross+=g;slip+=dec(r['slippage_quote']);ledger[k][0]+=g;ledger[k][1]+=fee
  if purpose=='EXIT':
   if k not in positions:bad.append([k,'exit without position']);continue
   oldq,cost,side=positions.pop(k);gross_delta=max(gross_delta,abs(g-side*(q*price-cost)))
   quantity_delta=max(quantity_delta,abs(q-oldq))
   # Journal floats may represent the same integer lot with a one-ULP difference.
   # 1e-10 quantity absolute is far below the smallest pinned lot step (.001).
   if abs(q-oldq)>D('1e-10') or side==sign:bad.append([k,'exit quantity/direction',q,oldq])
  else:
   oldq,cost,side=positions.get(k,(D(0),D(0),sign))
   if sign!=side or q<=0:bad.append([k,'entry direction or quantity'])
   positions[k]=(oldq+q,cost+q*price,side)
 for r in events:
  if r['event']!='FUNDING':continue
  k=r['campaign_id'];t=int(r['source_event_time_ms']);key=(r['symbol'],t);v=dec(r['payment']);funding+=v;ledger[k][2]+=v
  if key in fundkeys:bad.append([k,'duplicate funding',t])
  fundkeys.add(key);cc=byid.get(k);expected=dec(r['quantity'])*dec(r['mark_price'])*dec(r['rate'])*(-1 if ':BUY:' in k else 1);fund_delta=max(fund_delta,abs(v-expected))
  if int(r['modeled_processing_time_ms'])!=t or int(r['source_mark_time_ms'])>t or t<min(eventtimes[k]) or (cc and t>int(cc['exit_time_ms'])):bad.append([k,'funding chronology',t])
 wallet=D(5000)+gross-fees+funding;max_campaign=D(0)
 for k,r in byid.items():
  g,f,u=ledger[k];max_campaign=max(max_campaign,abs(g-f+u-dec(r['net_pnl'])))
 peak=D(5000);mdd=D(0);max_equity=D(0)
 for r in equity:
  e=dec(r['equity']);peak=max(peak,e);mdd=min(mdd,(e/peak-1)*100);max_equity=max(max_equity,abs(e-dec(r['wallet_balance'])-dec(r['unrealized_pnl'])))
 pnl=[dec(r['net_pnl']) for r in c];win=sum((x for x in pnl if x>0),D(0));loss=-sum((x for x in pnl if x<0),D(0));pf=win/loss if loss else None
 discrepancies={'wallet':abs(wallet-dec(s['wallet'])),'fee_total':abs(fees-dec(s['fees'])),'funding_total':abs(funding-dec(s['funding'])),'slippage_total':abs(slip-dec(s['slippage'])),'campaign_max':max_campaign,'max_fee':fee_delta,'max_gross':gross_delta,'max_funding':fund_delta,'max_quantity_representation_delta':quantity_delta,'equity_identity':max_equity,'drawdown_pct':abs(mdd-dec(s['drawdown_pct'])),'pf':abs(pf-dec(s['pf'])) if pf else D(0)}
 return dict(scope='independent arithmetic over modeled journals, not signed exchange reconciliation; slippage already in prices',status='PASS' if not bad and all(x<D('0.0000001') for x in discrepancies.values()) else 'FAIL',fill_count=len(fills),funding_count=len(fundkeys),closed_count=len(c),open_from_fills=len(positions),wallet=wallet,fee=fees,funding=funding,slippage=slip,gross=gross,pf=pf,drawdown_pct=mdd,discrepancies=discrepancies,errors=bad)

def risk(equity_file,risk_file,events_file):
 rows=list(lines(equity_file));ev=list(lines(events_file));riskrows=list(lines(risk_file));by_time=collections.defaultdict(list);fill_by_time=collections.defaultdict(list)
 for r in ev:by_time[int(r['time_ms'])].append(r)
 for r in riskrows:
  if r['reason']=='FILL_RISK_TRANSITION':fill_by_time[int(r['time_ms'])].append(r)
 prev=None;all_crossings=[];all_over=[];active=False;counts=collections.Counter();max_ex=D(0);cap=D('.006')
 for r in rows:
  e=dec(r['equity']);q=dec(r['reserved_risk']);ex=q-cap*e;isover=ex>0;t=int(r['time_ms']);max_ex=max(max_ex,ex)
  if isover:
   all_over.append(dict(time_ms=t,excess=ex,equity=e,reserve=q))
   if not active and prev:
    dr=q-dec(prev['reserved_risk']);de=e-dec(prev['equity']);dw=dec(r['wallet_balance'])-dec(prev['wallet_balance']);du=dec(r['unrealized_pnl'])-dec(prev['unrealized_pnl']);prior_ex=dec(prev['reserved_risk'])-cap*dec(prev['equity'])
    # Classify observed net changes, not unverifiable causal sub-bar order.
    category='RESERVE_INCREASE_AND_EQUITY_DECLINE' if dr>0 and de<0 else 'RESERVE_INCREASE' if dr>0 else 'EQUITY_DECLINE_WITHOUT_RESERVE_INCREASE' if de<0 else 'UNRESOLVED'
    if dr==0 and de<0 and dw==0:category='PURE_UNREALIZED_EQUITY_DECLINE_OBSERVED'
    exact_fills=fill_by_time[t];filled_cross=[x for x in exact_fills if str(x.get('crossed')).lower()=='true'];counts[category]+=1
    all_crossings.append(dict(time_ms=t,category=category,prior_excess=prior_ex,excess=ex,delta_reserve=dr,delta_equity=de,delta_wallet=dw,delta_unrealized=du,identity_error=abs(ex-prior_ex-dr+cap*de),events_at_boundary=[x['event'] for x in by_time[t]],fill_transitions=exact_fills,fill_crosses=len(filled_cross)))
  active=isover;prev=r
 logged=[r for r in riskrows if r['reason']=='PORTFOLIO_RISK_CAP_BREACH_AFTER_FILL_OR_MARK'];raw_crosses=[r for r in riskrows if r['reason']=='FILL_RISK_TRANSITION' and str(r.get('crossed')).lower()=='true']
 return dict(scope='observed M5 endpoints; exact fill diagnostics if available, not signed continuous market',rows=len(rows),observed_over_count=len(all_over),crossing_count=len(all_crossings),logged_count=len(logged),crossing_timestamps_match=sorted(x['time_ms'] for x in all_crossings)==sorted(int(x['time_ms']) for x in logged),max_excess=max_ex,classification=dict(counts),crossings=all_crossings,fill_crosses=raw_crosses,exceedances=all_over)

def main():
 a=argparse.ArgumentParser();a.add_argument('--root',type=Path,required=True);a.add_argument('--history',type=Path,required=True);a.add_argument('--out',type=Path,required=True);v=a.parse_args();result={}
 for name in ['prefix_A_U','prefix_A_T','prefix_B_U','prefix_B_T']:
  p=v.root/name
  if (p/'summary.json').exists():result[name]={'financial':financial(p),'risk':risk(p/'equity_curve.jsonl',p/'risk_events.jsonl',p/'events.jsonl')}
 for name in ['policy_U','policy_T']:
  p=v.history/name;result['historical_'+name]={'risk':risk(p/'equity_curve.csv',p/'risk_events.csv',p/'events.jsonl')}
 v.out.write_text(emit(result));print(emit({k:{'financial':v.get('financial',{}).get('status'),'risk':{n:v['risk'][n] for n in ('observed_over_count','crossing_count','logged_count','crossing_timestamps_match','max_excess','classification')}} for k,v in result.items()}))
if __name__=='__main__':main()
