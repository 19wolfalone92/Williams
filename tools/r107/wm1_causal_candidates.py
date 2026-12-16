"""Reconstruct all H1 WM1 choices on the frozen 180-bar decision horizon.

Old binary half proof is independently evaluated; a changed output must agree
with the actual fixed source extractor before it is admitted to this research
intervention. Other signal families and existing numerical context stay frozen.
No optimization based on economic outcomes.
"""
import collections,dataclasses,hashlib,json,math,pickle,sys
from bisect import bisect_right
from pathlib import Path
import numpy as np
import pandas as pd
from tools.r103.corpus import records,H,START,END,M
from research.run_williams_portfolio_backtest import archive_file_for,_load_klines,_aggregate_higher,_feature_at,fetch_exchange_specs
from strategy import calculate_indicators,canonical_indicator_config_from_env,smma
from williams_exact_oscillators import source_oscillators
from williams_market_geometry import alligator_phases
from williams_market_geometry import angulation_evidence,wm1_source_close_half
from williams_wave_hierarchy import WaveBar
from williams_signals import _tc2_exact_price_bar_levels,extract_long_signal_specs,extract_short_signal_specs
from run_williams_h1_paper_replay import _adjust_local_indicator_indices,_market_regime_frame
from tools.r103.run_prefix import sha,canonical


def candidates(ind,side,tick):
    arr=ind[['open','high','low','close','volume']].to_numpy(dtype=float);ts=ind.index.as_unit('ms').asi8
    bars=[WaveBar(int(t),*r) for t,r in zip(ts,arr)];lines=[ind[x+'_current'].to_numpy() for x in ('jaw','teeth','lips')];ao=ind.ao.to_numpy();long=side=='LONG'
    old=[];new=[];facts={};h=arr[:,1];l=arr[:,2];c=arr[:,3]
    for i in range(34,len(arr)):
        if not (l[i]<l[i-1] if long else h[i]>h[i-1]) or not (ao[i]<ao[i-1] if long else ao[i]>ao[i-1]):continue
        if not all(math.isfinite(x[i]) for x in lines):continue
        if not (h[i]<min(x[i] for x in lines) if long else l[i]>max(x[i] for x in lines)):continue
        if h[i]<=l[i]:continue
        loc=(c[i]-l[i])/(h[i]-l[i]);oldok=(2*c[i]>h[i]+l[i] and loc>=.5) if long else (2*c[i]<h[i]+l[i] and loc<=.5)
        half=wm1_source_close_half(h[i],l[i],c[i]);newok=half>0 if long else half<0
        if not (oldok or newok):continue
        start=max(0,i-179);g=angulation_evidence(side,bars[start:i+1],*[x[start:i+1] for x in lines]);
        if not g['valid']:continue
        lev=_tc2_exact_price_bar_levels(side,h[i] if long else l[i],l[i] if long else h[i],tick)
        # A latest geometry-valid source with unusable tick levels masks old
        # candidates in the actual extractor; record it, don't skip it.
        last=i
        if lev is not None:
            tr,st=lev
            for j in range(i+1,min(i+180,len(arr))):
                if (h[j]>=tr or l[j]<=st) if long else (l[j]<=tr or h[j]>=st):break
                last=j
        facts[i]=(start+g['anchor_index'],lev,last)
        if oldok:old.append(i)
        if newok:new.append(i)
    def chosen(xs,i):
        j=bisect_right(xs,i)-1;start=max(0,i-179)
        while j>=0:
            t=xs[j];anchor,lev,last=facts[t]
            if t<=start:return None
            if anchor>=start:
                if lev is not None and i<=last:return t
                return None
            j-=1
        return None
    return old,new,facts,chosen


def main(root,compact,out):
    m,w,d=records(root);specs,_,_=fetch_exchange_specs();cfg=canonical_indicator_config_from_env({});base=json.loads((compact/'prepare.json').read_text());result={'scope':'WM1 source half proof only; frozen other signals and existing decision context; no PnL-based selection','manifest_sha256':d,'symbols':{},'changes':[]};out.mkdir(parents=True,exist_ok=True)
    saved=out/'wm1_causal_candidates.json'
    if saved.exists():
        prev=json.loads(saved.read_text());assert prev['manifest_sha256']==d and prev['scope']==result['scope'];result=prev
    selected=set(__import__('os').environ.get('R107_SYMBOLS',','.join(m['symbols'])).split(','))
    for sym in m['symbols']:
        if sym in result['symbols'] or sym not in selected:continue
        row=next(x for x in base['symbols'] if x['symbol']==sym);path=compact/(sym+'.pkl');assert sha(path)==row['prepared_sha256'];old=pickle.loads(path.read_bytes());assert old['signal_end']==END
        paths=[]
        for r in sorted([r for r in w if r['symbol']==sym]+[r for r in m['archives'] if r['symbol']==sym and r['kind']=='klines' and r['frame']=='1h'],key=lambda x:x['month']):
            p=root/'warmup'/sym/Path(r['path']).name if 'kind' not in r else archive_file_for(root,r);assert sha(p)==r['sha256'];paths.append(p)
        frame=_load_klines(paths);ind=frame.copy();median=(frame.high+frame.low)/2
        for key in ('jaw','teeth','lips'):ind[key+'_current']=smma(median,cfg[key]).shift(cfg[key+'_shift'])
        osc=source_oscillators(frame.high,frame.low,cfg['ao_fast'],cfg['ao_slow'],cfg['ac_period']);ind['ao']=osc.ao;ind['ac']=osc.ac
        bars=[WaveBar(int(t),o,h,l,c,v) for t,o,h,l,c,v in zip(frame.index.as_unit('ms').asi8,frame.open,frame.high,frame.low,frame.close,frame.volume)]
        j,t,l=(ind[k+'_current'] for k in ('jaw','teeth','lips'));ind['alligator_awake']=pd.Series(alligator_phases(bars,j.tolist(),t.tolist(),l.tolist()),index=ind.index).isin({'AWAKENING','EATING'});ind['bullish_alligator']=(l>t)&(t>j)&(frame.close>l);ind['bearish_alligator']=(l<t)&(t<j)&(frame.close<l)
        half=np.fromiter((wm1_source_close_half(h,l,c) for h,l,c in zip(frame.high,frame.low,frame.close)),dtype=np.int8,count=len(frame));ind['bullish_reversal_bar']=(frame.low<frame.low.shift(1))&(half>0)&(frame.high<ind[['jaw_current','teeth_current','lips_current']].min(axis=1));ind['bearish_reversal_bar']=(frame.high>frame.high.shift(1))&(half<0)&(frame.low>ind[['jaw_current','teeth_current','lips_current']].max(axis=1));ts=ind.index.as_unit('ms').asi8;tick=float(specs[sym]['tick']);cnt=collections.Counter();h4d=d1d=reg=None
        # Current exact AO is used only for the WM1 source proof. All original
        # WM1 outputs must match the reconstructed OLD price proof before a
        # price-only intervention is permitted.
        for side in ('LONG','SHORT'):
            long=side=='LONG';order='BUY' if long else 'SELL';a,b,facts,chosen=candidates(ind,side,tick);cnt[side+'_old_source_candidates']=len(a);cnt[side+'_new_source_candidates']=len(b)
            for i0 in np.flatnonzero((ts+H>=START)&(ts+H<END)):
                i=int(i0);known=int(ts[i]+H);idx=(known-START)//M;rows=old['signals'].get(idx,[]);prior=[r['signal'] for r in rows if r['signal'].signal_type.value=='REVERSAL' and r['signal'].side==order];assert len(prior)<=1
                j=chosen(a,i);k=chosen(b,i);oldid=f'{sym}:1h:{order}:REVERSAL:{int(ts[j])}' if j is not None else None;newid=f'{sym}:1h:{order}:REVERSAL:{int(ts[k])}' if k is not None else None;frozenid=prior[0].signal_id if prior else None;cnt['windows']+=1
                if oldid!=frozenid:
                    cnt['baseline_mismatch']+=1;result.setdefault('baseline_mismatches',[]).append({'symbol':sym,'side':side,'index':idx,'reconstructed':oldid,'frozen':frozenid,'candidate':newid})
                    continue
                if oldid==newid:continue
                start=max(0,i-179);win=_adjust_local_indicator_indices(ind.iloc[start:i+1],start);extract=extract_long_signal_specs if long else extract_short_signal_specs;found=[s for s in extract(sym,win,timeframe='1h',tick_size=tick) if s.signal_type.value=='REVERSAL'];assert len(found)<=1 and (found[0].signal_id if found else None)==newid,(sym,known,side,oldid,newid,[s.signal_id for s in found]);cnt['changed_windows']+=1
                ctx=rows[0]['context'] if rows else None
                if found and ctx is None:
                    # No archived signal existed at this timestamp; build the
                    # context from the same historical data and causal helpers.
                    if h4d is None:
                        h4,h4t=_aggregate_higher(frame,'4h',4*H);d1,d1t=_aggregate_higher(frame,'1D',24*H);h4d=(calculate_indicators(h4,cfg),h4t);d1d=(calculate_indicators(d1,cfg),d1t);reg=_market_regime_frame(frame)
                    x=calculate_indicators(frame,cfg).iloc[i];r=reg.iloc[i];ctx={'h1_ao':float(x.ao),'h1_ac':float(x.ac),'h1_jaw':float(x.jaw_current),'h1_teeth':float(x.teeth_current),'h1_lips':float(x.lips_current),'h1_gator_state':str(x.gator_state),'h4':_feature_at(*h4d,known),'d1':_feature_at(*d1d,known),'market_regime':f"{r.get('trend_regime','UNKNOWN')}|{r.get('volatility_regime','UNKNOWN')}",'wave_phase':'NOT_INDEPENDENTLY_CLASSIFIED'};cnt['new_context_reconstructed']+=1
                new=dataclasses.replace(found[0],created_at_ms=known).to_dict() if found else None
                result['changes'].append({'symbol':sym,'side':order,'index':idx,'known_at_ms':known,'before':prior[0].signal_id if prior else None,'after':new,'context':ctx,'actual_extractor_match':True})
        result['symbols'][sym]=dict(cnt);(out/'wm1_causal_candidates.json').write_text(json.dumps(result,indent=2,allow_nan=False));print(sym,dict(cnt),flush=True)
    print('TOTAL',dict(sum((collections.Counter(x) for x in result['symbols'].values()),collections.Counter())),flush=True)
if __name__=='__main__':main(*map(Path,sys.argv[1:]))
