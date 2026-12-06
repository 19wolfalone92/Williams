"""Independent arithmetic and safety diagnostics: reads immutable evidence only.
No simulator imports. A separate process/implementation, not a second human or LLM.
"""
from __future__ import annotations
from collections import defaultdict, Counter
from decimal import Decimal as D
from pathlib import Path
import hashlib, json

H1=3600000
TOL=D('0.0000001')

def read_json(path):return json.loads(Path(path).read_text(),parse_float=D)
def read_rows(path):
    with Path(path).open() as f:return [json.loads(x,parse_float=D) for x in f if x.strip()]
def dec(x):return D(str(x))
def close(a,b,tol=TOL):return abs(dec(a)-dec(b))<=tol

def economics(campaigns):
    c=[r for r in campaigns if r['status']=='CLOSED'];nets=[dec(r['net_pnl']) for r in c]
    gains=sum((n for n in nets if n>D('1e-12')),D(0));loss=-sum((n for n in nets if n< -D('1e-12')),D(0));n=len(nets)
    return {'campaigns':n,'net_pnl':sum(nets,D(0)),'profit_factor':gains/loss if loss else ('UNBOUNDED' if gains else None),'win_rate_pct':100*sum(x>D('1e-12') for x in nets)/D(n) if n else None,'expectancy':sum(nets,D(0))/n if n else None,'fees':sum((dec(x['fees']) for x in c),D(0)),'funding':sum((dec(x['funding']) for x in c),D(0))}


def stop_violations(row):
    hist=json.loads(row['stop_history'],parse_float=D); initial=dec(row['initial_stop']);entry=dec(row['entry_price']);side=row['direction'];prior=initial; errors=[];early=[]
    if not ((D(0)<initial<entry and side=='LONG') or (initial>entry>0 and side=='SHORT')):errors.append('invalid_initial_geometry')
    if not hist or dec(hist[0]['stop'])!=initial:errors.append('initial_history_mismatch')
    for h in hist[1:]:
        value=dec(h['stop']);old=dec(h['old_stop'])
        if old!=prior:errors.append('stop_chain_mismatch')
        if not (value>old>0 if side=='LONG' else 0<value<old):errors.append('stop_not_strictly_tighter')
        if h['time_ms']<row['entry_time_ms']:errors.append('replacement_before_modeled_entry')
        if h['reason'].startswith('TC2_LAST_'):
            count=int(h['reason'].split('_')[2]);first_full=(int(row['entry_time_ms'])+H1-1)//H1*H1
            full=max(0,(int(h['time_ms'])//H1*H1-first_full)//H1)
            if full<count:early.append({'campaign_id':row['campaign_id'],'symbol':row['symbol'],'direction':side,'time_ms':h['time_ms'],'entry_time_ms':row['entry_time_ms'],'observed_full_h1':full,'fixed_window':count,'old_stop':old,'new_stop':value,'reason':h['reason']})
        prior=value
    if prior!=dec(row['final_stop']):errors.append('final_stop_mismatch')
    return errors,early


def review_one(path,plan):
    p=Path(path); m=read_json(p/'metrics.json'); campaigns=read_rows(p/'campaigns.jsonl'); events=read_rows(p/'events.jsonl'); fills=read_rows(p/'fills.jsonl'); eq=read_rows(p/'equity_curve.jsonl');risk=read_rows(p/'risk_events.jsonl');signals=read_rows(p/'signals.jsonl');daily=read_rows(p/'daily.jsonl')
    c={x['campaign_id']:x for x in campaigns}; closed=[x for x in campaigns if x['status']=='CLOSED']; errors=[]
    if len(c)!=len(campaigns):errors.append('duplicate_campaign_id')
    for r in campaigns:
        if not close(dec(r['gross_pnl'])+dec(r['funding'])-dec(r['fees']),r['net_pnl']):errors.append('campaign_ledger:'+r['campaign_id'])
    funding=[e for e in events if e['event']=='FUNDING']; fees=sum((dec(f['fee']) for f in fills),D(0));gross=sum((dec(f['gross_pnl']) for f in fills),D(0));fund=sum((dec(f['payment']) for f in funding),D(0));cap=dec(plan['wallet_usdt']);wallet=cap+gross-fees+fund
    e=economics(campaigns)
    comparisons={'wallet':close(wallet,m['final_wallet_balance_usdt']),'fees':close(fees,m['commission_usdt']),'funding':close(fund,m['funding_usdt']),'closed_net':close(e['net_pnl'],m['closed_campaign_net_pnl_usdt']),'closed_count':e['campaigns']==m['closed_campaigns'],'fill_count':len(fills)==m['entry_fills']+m['add_on_fills']+m['closed_campaigns'],'net_equity':close(dec(eq[-1]['equity'])-cap,m['total_net_pnl_usdt'])}
    for a,b in [('profit_factor','profit_factor_net'),('win_rate_pct','win_rate_pct'),('expectancy','expectancy_usdt')]:comparisons[a]=e[a]==m[b] if e[a] is None or isinstance(e[a],str) else close(e[a],m[b])
    high=cap;max_dd=D(0)
    for r in eq:
        value=dec(r['equity']); high=max(high,value); max_dd=max(max_dd,(high-value)/high*100)
    comparisons['drawdown_magnitude']=close(max_dd,abs(dec(m['maximum_drawdown_pct'])))
    # Grouping is exclusively closed campaigns. Total equity includes open PnL.
    grouping={}
    for k in ('symbol','direction','initial_wise_man','exit_reason','market_regime'):
        buckets=defaultdict(list)
        for r in closed:buckets[r[k]].append(r)
        grouping[k]={name:economics(group) for name,group in sorted(buckets.items())}
    # Separate sequential monthly equity returns, without resetting or optimizing.
    monthly=[];opening=cap
    groups=defaultdict(list)
    from datetime import datetime,timezone
    for r in eq:
        # bar end exactly midnight belongs to the preceding M5 bar/month.
        month=datetime.fromtimestamp((int(r['time_ms'])-1)/1000,timezone.utc).strftime('%Y-%m');groups[month].append(r)
    for month,g in sorted(groups.items()):
        end=dec(g[-1]['equity']);peak=opening;dd=D(0)
        for r in g:
            v=dec(r['equity']);peak=max(peak,v);dd=max(dd,(peak-v)/peak*100)
        cl=[r for r in closed if datetime.fromtimestamp(int(r['exit_time_ms'])/1000,timezone.utc).strftime('%Y-%m')==month]
        monthly.append({'month':month,'start_equity':opening,'end_equity':end,'net_equity_change':end-opening,'drawdown_pct':dd,'closed_campaigns_by_logged_exit':economics(cl),'m5_snapshots':len(g)});opening=end
    early_funding=[];outside_funding=[];fund_payment_errors=[]
    for f in funding:
        campaign=c.get(f['campaign_id']);source=int(f['source_event_time_ms']);observed=int(f['time_ms'])
        if observed<source:early_funding.append(f)
        if not campaign or source<campaign['entry_time_ms'] or (campaign['exit_time_ms'] is not None and source>campaign['exit_time_ms']):outside_funding.append(f)
        if campaign:
            sign=1 if campaign['direction']=='LONG' else -1
            expected=-sign*dec(f['quantity'])*dec(f['mark_price'])*dec(f['rate'])
            if not close(expected,f['payment']):fund_payment_errors.append(f)
    stop_errors=[];early_stop=[];n_repl=0;giveback=[]
    for r in campaigns:
        bad,early=stop_violations(r);early_stop.extend(early);n_repl+=max(0,len(json.loads(r['stop_history']))-1)
        if bad:stop_errors.append({'campaign_id':r['campaign_id'],'errors':bad})
        if r['status']=='CLOSED' and dec(r['net_pnl'])<0 and r['MFE_R_lower'] is not None and dec(r['MFE_R_lower'])>=1:giveback.append({'campaign_id':r['campaign_id'],'symbol':r['symbol'],'direction':r['direction'],'exit_reason':r['exit_reason'],'net_pnl':r['net_pnl'],'MFE_R_lower':r['MFE_R_lower'],'MFE_R_upper':r['MFE_R_upper'],'stop_history':json.loads(r['stop_history'])})
    risk_rows=[r for r in eq if dec(r['equity'])>0 and dec(r['reserved_risk'])>dec(r['equity'])*D('.006')];margin_rows=[r for r in eq if dec(r['equity'])>0 and dec(r['margin_used'])>dec(r['equity'])*D('.5')];slots=[r for r in eq if r['active_campaigns']>10]
    risk_counts=dict(Counter(r.get('reason','UNKNOWN') for r in risk))
    bad_context=[];sig_counts=Counter()
    for r in signals:
        sig_counts[(r['signal_type'],r['decision_status'])]+=1
        for k in ('h4_context','d1_context'):
            ctx=json.loads(r[k]);asof=ctx.get('as_of_ms')
            if asof is None or asof>r['known_at_ms']:bad_context.append({'signal_id':r['signal_id'],'field':k,'asof':asof,'known_at_ms':r['known_at_ms']})
        if r['signal_bar_time_ms']+H1>r['known_at_ms']:bad_context.append({'signal_id':r['signal_id'],'field':'signal_close'})
    max_excess=max((dec(r['reserved_risk'])-dec(r['equity'])*D('.006') for r in risk_rows),default=D(0))
    return {'id':p.name,'arithmetic_status':'PASS' if all(comparisons.values()) and not errors and not fund_payment_errors else 'FAIL','arithmetic_checks':comparisons,'ledger_errors':errors,'recomputed_wallet':wallet,'recomputed_fees':fees,'recomputed_funding':fund,'net_equity_change':dec(eq[-1]['equity'])-cap,'max_drawdown_pct_positive':max_dd,'closed_metrics':e,'breakdowns':grouping,'monthly':monthly,'funding':{'events':len(funding),'early_count':len(early_funding),'max_early_ms':max((int(f['source_event_time_ms'])-int(f['time_ms']) for f in early_funding),default=0),'outside_source_interval_count':len(outside_funding),'payment_errors':fund_payment_errors,'early_rows':early_funding,'outside_rows':outside_funding},'stops':{'campaigns':len(campaigns),'replacements':n_repl,'errors':stop_errors,'fixed_window_before_full_post_entry_bars':len(early_stop),'early_stop_rows':early_stop,'loss_after_mfe_at_least_1R':len(giveback),'loss_after_mfe_rows':giveback,'scope':'Python fixed-window diagnostic. Android uses adaptive 3/4/5 and additional filters. No assertion of exact Android decision or signed STOP.'},'risk':{'reserve_excess_m5_count':len(risk_rows),'max_excess_usdt':max_excess,'reserve_excess_rows':risk_rows,'margin_excess_m5_count':len(margin_rows),'campaign_slots_excess_count':len(slots),'engine_breach_transitions':m['risk_cap_breach_transitions'],'engine_margin_breach_transitions':m['margin_cap_breach_transitions'],'risk_event_counts':risk_counts,'max_margin_pct':m['max_margin_usage_pct'],'max_reserve_pct':m['max_reserved_risk_pct'],'daily_3pct_days':m['daily_3pct_block_days'],'emergency_5pct_days':m['daily_5pct_emergency_days'],'three_loss_days':m['three_consecutive_loss_days'],'intrabar_ambiguity_cases':m['ambiguous_initial_cases'],'source':'M5 observations and engine risk events; not continuous exchange risk.'},'causality':{'signals':len(signals),'bad_context':bad_context,'signal_counts':[{'type':k[0],'decision':k[1],'count':v} for k,v in sorted(sig_counts.items())]},'engine_digest':m['simulation_digest_sha256'],'open_at_end':m['open_campaigns_at_end'],'pending_at_end':m['pending_initial_at_end']}


def review_all(root,plan,out):
    root=Path(root);out=Path(out);out.mkdir(exist_ok=True,parents=True)
    results={e['id']:review_one(root/e['id'],plan) for e in plan['experiments']}
    # compare raw files, not only simulator's own digest
    def sha(p):return hashlib.sha256(p.read_bytes()).hexdigest()
    expected={'campaigns.jsonl','daily.jsonl','equity_curve.jsonl','events.jsonl','fills.jsonl','metrics.json','risk_events.jsonl','signals.jsonl'}
    for variant in results:
        if {p.name for p in (root/variant).iterdir()}!=expected:raise ValueError('raw evidence set mismatch '+variant)
    raw_match={name:sha(root/'U'/name)==sha(root/'U_REPEAT'/name) for name in sorted(expected)}
    repeat=results['U']['engine_digest']==results['U_REPEAT']['engine_digest'] and all(raw_match.values())
    for k,r in results.items():
        (out/(k+'_independent_review.json')).write_text(json.dumps(r,sort_keys=True,indent=2,default=str,allow_nan=False)+'\n')
    summary={'repeat_exact':repeat,'raw_file_matches':raw_match,'results':{k:{'arithmetic':r['arithmetic_status'],'net_equity':r['net_equity_change'],'closed_metrics':r['closed_metrics'],'max_drawdown_pct':r['max_drawdown_pct_positive'],'early_funding':r['funding']['early_count'],'outside_funding':r['funding']['outside_source_interval_count'],'stop_errors':len(r['stops']['errors']),'early_stop':r['stops']['fixed_window_before_full_post_entry_bars'],'reserve_excess_m5':r['risk']['reserve_excess_m5_count'],'reserve_transitions':r['risk']['engine_breach_transitions'],'margin_excess_m5':r['risk']['margin_excess_m5_count'],'bad_context':len(r['causality']['bad_context']),'scope':'diagnostic Python replay, not Android or exchange'} for k,r in results.items()}}
    (out/'summary.json').write_text(json.dumps(summary,indent=2,sort_keys=True,default=str)+'\n')
    return summary


if __name__=='__main__':
    import argparse
    p=argparse.ArgumentParser();p.add_argument('--run',type=Path,required=True);p.add_argument('--plan',type=Path,required=True);p.add_argument('--out',type=Path,required=True);a=p.parse_args()
    print(json.dumps(review_all(a.run,json.loads(a.plan.read_text()),a.out),indent=2,default=str))
