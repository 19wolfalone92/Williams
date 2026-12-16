"""Research-only adapter using the frozen Python simulator, not a trading client."""
from __future__ import annotations
from collections import defaultdict
from concurrent.futures import ProcessPoolExecutor
from pathlib import Path
import hashlib, json, math
import numpy as np
import pandas as pd
from research import run_williams_portfolio_backtest as original
from research.williams_portfolio_engine import PortfolioSimulator, _signal_record
from strategy import calculate_indicators, canonical_indicator_config_from_env
from run_williams_h1_paper_replay import _adjust_local_indicator_indices, _market_regime_frame
from williams_signals import extract_long_signal_specs, extract_short_signal_specs
from research.autonomous_r91.source_audit import write_json, file_sha

H1=3600000; M5=300000; DAY=86400000

def millis(t):return int(pd.Timestamp(t).timestamp()*1000)

def sigs_at(ind, i, symbol, tick):
    # Exact same closed 180-row window as extract_causal_h1_signals;
    # do not execute unused warmup decisions. No change to signal extractors.
    start=max(0,i+1-180)
    w=_adjust_local_indicator_indices(ind.iloc[start:i+1],start)
    return list(extract_long_signal_specs(symbol,w,timeframe='1h',tick_size=tick))+list(extract_short_signal_specs(symbol,w,timeframe='1h',tick_size=tick))


def prepare_symbol(args):
    symbol, root, records, plan, spec=args
    root=Path(root); start,end=map(millis,(plan['start_utc'],plan['end_exclusive_utc']))
    timeline=np.arange(start,end,M5,dtype=np.int64)
    def files(kind,step):return [root/r['path'] for r in records if r['kind']==kind and r['step_ms']==step]
    for r in records:
        if file_sha(root/r['path'])!=r['sha256']:raise ValueError('data tampered after audit')
    h1=original._load_klines(files('klines',H1));contract=original._load_klines(files('klines',M5));mark=original._load_klines(files('markPriceKlines',M5));fund=original._load_funding(files('fundingRate',0))
    ms=h1.index.as_unit('ms').asi8
    if not np.array_equal(ms,np.arange(millis(plan['warmup_start_utc']),end,H1,dtype=np.int64)):raise ValueError('H1 grid')
    if any(not np.array_equal(f.index.as_unit('ms').asi8,timeline) for f in (contract,mark)):raise ValueError('M5 grid')
    cfg=canonical_indicator_config_from_env({});tick=float(spec['tick'])
    ind=calculate_indicators(h1,cfg); h4,h4close=original._aggregate_higher(h1,'4h',4*H1);d1,d1close=original._aggregate_higher(h1,'1D',DAY)
    h4ind=calculate_indicators(h4,cfg);d1ind=calculate_indicators(d1,cfg);regime=_market_regime_frame(h1)
    events=defaultdict(list); close_rows=(np.searchsorted(ms+H1,timeline,side='right')-1).astype(np.int32)
    def feature(row,k):
        try:
            x=float(row.get(k));return x if math.isfinite(x) else None
        except (ValueError,TypeError):return None
    eligible=np.flatnonzero((ms+H1>=start)&(ms+H1<end))
    for i in eligible:
        i=int(i);known=int(ms[i]+H1); found=sigs_at(ind,i,symbol,tick)
        if not found:continue
        row=ind.iloc[i];reg=regime.iloc[i]
        ctx={'h1_ao':feature(row,'ao'),'h1_ac':feature(row,'ac'),'h1_jaw':feature(row,'jaw_current'),'h1_teeth':feature(row,'teeth_current'),'h1_lips':feature(row,'lips_current'),'h1_gator_state':str(row.get('gator_state','UNKNOWN')),'h4':original._feature_at(h4ind,h4close,known),'d1':original._feature_at(d1ind,d1close,known),'market_regime':f"{reg.get('trend_regime','UNKNOWN')}|{reg.get('volatility_regime','UNKNOWN')}",'wave_phase':'NOT_INDEPENDENTLY_CLASSIFIED'}
        for sig in found:events[(known-start)//M5].append({'signal':sig,'known_at_ms':known,'context':ctx})
    # Fresh indicator recomputation at fixed cutoffs, independent of full frame.
    prefix=[]
    for cutoff in (start,millis(plan['split_utc'])):
        i=int(np.searchsorted(ms+H1,cutoff,side='right')-1)
        cut=calculate_indicators(h1.iloc[:i+1],cfg)
        a=sigs_at(ind,i,symbol,tick);b=sigs_at(cut,i,symbol,tick)
        def sig_digest(s):return json.dumps([_signal_record(symbol,x,cutoff,{}) for x in s],sort_keys=True,default=str)
        vals=['ao','ac','jaw_current','teeth_current','lips_current']
        maxdiff=max(abs(float(ind.iloc[i][k])-float(cut.iloc[-1][k])) for k in vals)
        prefix.append({'symbol':symbol,'cutoff_ms':cutoff,'signal_count':len(a),'signals_equal':sig_digest(a)==sig_digest(b),'max_indicator_difference':maxdiff})
    future=[(int(idx),key,int(item['known_at_ms'])) for idx,items in events.items() for item in items for key in ('h4','d1') if item['context'][key].get('as_of_ms',item['known_at_ms']+1)>item['known_at_ms']]
    f_map=defaultdict(list)
    for r in fund.itertuples(index=False):
        t=int(r.time_ms); idx=int(np.searchsorted(timeline,t,side='right')-1)
        if not 0<=idx<len(timeline):raise ValueError('funding outside plan')
        f_map[idx].append({'time_ms':t,'rate':float(r.rate),'interval_hours':int(r.interval_hours)})
    data={'contract':{k:contract[k].to_numpy(dtype=np.float64) for k in ('open','high','low','close')},'mark':{'mark_'+k:mark[k].to_numpy(dtype=np.float64) for k in ('open','high','low','close')},'h1':h1,'h1_close_rows':close_rows,'h1_indicators':ind}
    # 500 closed D1 bars before first evaluation, no special tuning.
    coverage={'symbol':symbol,'h1_total':len(h1),'h1_pre_evaluation':int((ms<start).sum()),'d1_pre_evaluation':int((d1close<=start).sum()),'m5_rows':len(contract),'signals':sum(map(len,events.values())),'funding_rows':len(fund),'prefix_checks':prefix,'future_context':future}
    if coverage['d1_pre_evaluation']<500:raise ValueError('D1 warmup below 500')
    return symbol,data,dict(events),dict(f_map),coverage


def run_one(args):
    common,exp,output=args
    out=Path(output)/exp['id'];out.mkdir(exist_ok=False)
    result=PortfolioSimulator(**common,opposite_policy=exp['opposite_policy'],intrabar_policy=exp['intrabar_policy'],collect=True).run()
    for k in ('campaigns','signals','fills','risk_events','events','equity_curve','daily'):
        # JSONL preserves raw timestamps, full scalar precision and optional fields.
        with (out/(k+'.jsonl')).open('w') as f:
            for row in result[k]:f.write(json.dumps(row,sort_keys=True,default=str,allow_nan=False)+'\n')
    write_json(out/'metrics.json',result['metrics'])
    print('REPLAY',exp['id'],result['metrics']['total_net_pnl_usdt'],result['digest'],flush=True)
    return {'id':exp['id'],'digest':result['digest'],'net':result['metrics']['total_net_pnl_usdt']}


def run(plan, audit, data_root:Path, output:Path):
    if audit['status']!='PASS':raise ValueError('strict source audit failed, no replay')
    specs,spec_sha,payload=original.fetch_exchange_specs()
    write_json(output/'exchange_info_proxy.json',payload)
    cfg=canonical_indicator_config_from_env({});write_json(output/'indicator_config.json',cfg)
    jobs=[(s,str(data_root),[r for r in audit['files'] if r['symbol']==s],plan,specs[s]) for s in plan['symbols']]
    data={};signals={};funding={};coverage=[]
    with ProcessPoolExecutor(max_workers=plan['max_workers']) as p:
        for s,d,e,f,c in p.map(prepare_symbol,jobs):
            data[s]=d;signals[s]=e;funding[s]=f;coverage.append(c);print('PREPARED',s,c,flush=True)
    write_json(output/'coverage.json',{'exchange_info_sha256':spec_sha,'symbols':coverage,'scope':'Same original closed 180 H1 window; full indicator prehistory; no production edits.'})
    timeline=np.arange(millis(plan['start_utc']),millis(plan['end_exclusive_utc']),M5,dtype=np.int64)
    common=dict(symbols=plan['symbols'],data=data,timeline=timeline,signals_by_index=signals,funding_by_index=funding,specs=specs,initial_capital=plan['wallet_usdt'],fee_rate=plan['fee_per_side'],slippage_rate=plan['slippage_per_side'],trail_bars=plan['trail_bars'])
    with ProcessPoolExecutor(max_workers=plan['max_workers']) as p:
        results=list(p.map(run_one,[(common,e,str(output)) for e in plan['experiments']]))
    write_json(output/'replay_summary.json',results)
