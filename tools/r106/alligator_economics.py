"""Reclassify archived entry context without selecting or filtering any trade.
Alligator phase != Gator histogram state. No historical replay, no OOS claim.
"""
import collections, gzip, hashlib, json, math, sys
from decimal import Decimal as D
from pathlib import Path
import numpy as np
import pandas as pd
from tools.r103.corpus import records,H,START,END
from research.run_williams_portfolio_backtest import archive_file_for,_load_klines,_aggregate_higher
from williams_market_geometry import alligator_phases
from williams_wave_hierarchy import WaveBar

VARIANTS=('Fixed_T','Fixed_U','Adaptive_T','Adaptive_U')
DAY=24*H

def shifted_smma(median,n,k):
    a=np.full(len(median),np.nan);a[n-1]=median[:n].mean()
    for i in range(n,len(a)):a[i]=(a[i-1]*(n-1)+median[i])/n
    return np.r_[np.full(k,np.nan),a[:-k]]

def geometry(h1):
    med=(h1.high.values+h1.low.values)/2
    lines=[shifted_smma(med,n,k) for n,k in [(13,8),(8,5),(5,3)]]
    ts=h1.index.as_unit('ms').asi8
    bars=[WaveBar(int(t),o,h,l,c,v) for t,o,h,l,c,v in zip(ts,h1.open,h1.high,h1.low,h1.close,h1.volume)]
    phase=alligator_phases(bars,*lines)
    gap1=np.abs(lines[0]-lines[1]);gap2=np.abs(lines[1]-lines[2]);gator=['UNKNOWN']
    for i in range(1,len(ts)):
        a,b,c,d=gap1[i-1],gap1[i],gap2[i-1],gap2[i]
        if not all(math.isfinite(x) for x in (a,b,c,d)):s='UNKNOWN'
        elif b<=a and d<=c:s='SLEEPING'
        elif b>a and d>c:s='EATING'
        elif gator[-1] in ('EATING','SATIATED'):s='SATIATED'
        else:s='AWAKENING'
        gator.append(s)
    return ts,lines,phase,gator

def aggregate_group(target,key,gross,net,fee,funding):
    a=target.setdefault(key,{'n':0,'losses':0,'gross':D(0),'net':D(0),'fees':D(0),'funding':D(0)})
    a['n']+=1;a['losses']+=net<0;a['gross']+=gross;a['net']+=net;a['fees']+=fee;a['funding']+=funding

def main(root,parent,out):
    m,w,d=records(root);records_by_symbol=collections.defaultdict(list);report={};daily={v:np.zeros((END-START)//DAY) for v in VARIANTS}
    for v in VARIANTS:
        report[v]={'counts':collections.Counter(),'phase':{},'gator':{},'transitions':{},'instrument':{},'direction':{},'finance_max_residual':D(0),'finance_signed_residual':D(0),'max_line_error':0.,'daily_net':None}
        with gzip.open(parent/f'{v}_campaign_diagnostics.jsonl.gz','rt') as f:
            for row in f:
                x=json.loads(row)['original'];records_by_symbol[x['symbol']].append((v,x))
    with gzip.open(out/'reclassified_campaigns.jsonl.gz','wt') as rows:
        for sym in sorted(records_by_symbol):
            rr=[r for r in m['archives'] if r['symbol']==sym and r['kind']=='klines' and r['frame']=='1h'];ww=[r for r in w if r['symbol']==sym]
            paths=[]
            for r in ww+rr:
                p=root/'warmup'/sym/Path(r['path']).name if 'kind' not in r else archive_file_for(root,r)
                assert hashlib.sha256(p.read_bytes()).hexdigest()==r['sha256'];paths.append(p)
            h1=_load_klines(paths);ts,lines,phase,gator=geometry(h1);assert (np.diff(ts)==H).all()
            for v,x in records_by_symbol[sym]:
                r=report[v];ct=r['counts'];ct['campaigns']+=1
                t=int(json.loads(x['initial_setup_context'])['h1_closed_at_ms']);i=int(np.searchsorted(ts,t-H));assert i<len(ts) and ts[i]==t-H and t<=x['entry_time_ms']
                observed=json.loads(x['entry_h1_alligator']);old=observed['state'];delta=max(abs(float(observed[k])-a[i]) for k,a in zip(('jaw','teeth','lips'),lines));r['max_line_error']=max(r['max_line_error'],delta)
                # Absolute floating tolerance only labels the diagnostic join;
                # it is NOT used to modify any entry, price, or risk decision.
                if delta>1e-8:
                    # T reversal watchers retain their original signal but refresh context.
                    # Recover the unique closed context from the complete line triple,
                    # bounded by original setup and actual entry; never search future bars.
                    hits=np.flatnonzero(np.logical_and.reduce([np.abs(a-float(observed[k]))<=1e-8 for k,a in zip(('jaw','teeth','lips'),lines)]) & (ts+H>=t) & (ts+H<=int(x['entry_time_ms'])))
                    if len(hits)==1:
                        i=int(hits[0]);ct['refreshed_context_join']+=1
                        ct['max_context_lag_ms']=max(ct['max_context_lag_ms'],int(ts[i]+H-t))
                        delta=max(abs(float(observed[k])-a[i]) for k,a in zip(('jaw','teeth','lips'),lines))
                if delta>1e-8:
                    ct['line_join_unverified']+=1;actual='UNVERIFIED'
                else:
                    ct['line_join_verified']+=1;actual=phase[i];ct['stored_gator_match']+=old==gator[i];ct['stored_alligator_match']+=old==actual
                gross,net,fee,funding=(D(x[k]) for k in ('gross_pnl','net_pnl','fees','funding'))
                residual=net-(gross-fee+funding);r['finance_signed_residual']+=residual;r['finance_max_residual']=max(r['finance_max_residual'],abs(residual));ct['finance_residual_gt_1e-9']+=abs(residual)>D('1e-9')
                method=x['initial_wise_man'];aggregate_group(r['phase'],method+'|'+actual,gross,net,fee,funding);aggregate_group(r['gator'],method+'|'+old,gross,net,fee,funding);aggregate_group(r['transitions'],old+'|'+actual,gross,net,fee,funding);aggregate_group(r['instrument'],sym,gross,net,fee,funding);aggregate_group(r['direction'],x['direction'],gross,net,fee,funding)
                day=(int(x['exit_time_ms'])-START)//DAY
                if day==len(daily[v]) and int(x['exit_time_ms'])==END:day-=1
                assert 0<=day<len(daily[v]);daily[v][day]+=float(net)
                rows.write(json.dumps(dict(variant=v,campaign_id=x['campaign_id'],setup_as_of=t,context_as_of=int(ts[i]+H) if actual!='UNVERIFIED' else None,stored=old,computed_gator=gator[i],computed_alligator=actual,line_delta=delta,net=str(net),financial_residual=str(residual)),separators=(',',':'))+'\n')
            print(sym,len(records_by_symbol[sym]),flush=True)
    rng=np.random.default_rng(106)
    for v,r in report.items():
        a=daily[v];n=len(a);r['daily_net']=a.tolist();r['block_bootstrap']={}
        for length in (14,30,60):
            starts=rng.integers(0,n,size=(3000,math.ceil(n/length)));indices=(starts[:,:,None]+np.arange(length))%n
            sim=a[indices.reshape(3000,-1)[:,:n]].sum(axis=1);r['block_bootstrap'][length]={'total_realized_net_q025_q50_q975':np.quantile(sim,[.025,.5,.975]).tolist(),'nonnegative_fraction':float(np.mean(sim>=0))}
        print(v,r['counts'],r['max_line_error'],r['finance_max_residual'],flush=True)
    (out/'alligator_economics.json').write_text(json.dumps({'manifest':d,'scope':'archived closed campaigns only; dependent block-bootstrap of daily realized net; no independent OOS; no strategy filter','report':report},default=str,indent=2))
if __name__=='__main__':main(*map(Path,sys.argv[1:]))
