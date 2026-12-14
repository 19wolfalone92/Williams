"""Frozen-transcript proposal counterfactual, not a financial replay.

Every archived M5 boundary and terminal signal update is processed in original
sequence. The old selector is calibrated against actual recorded requests or
opening-trigger deferrals. Only matched windows count as qualified proposal
comparisons. No later historical event is used to admit a new order.
"""
import collections, hashlib, io, json, pickle, sys, zipfile
from pathlib import Path
from research.williams_portfolio_engine import reanchor_candidate_key, H1_MS, M5_MS
from research.run_williams_portfolio_backtest import START_MS, END_MS, fetch_exchange_specs
from williams_edition_rules import TC2

VARIANTS={
 'Fixed_T':('r105_inputs/Williams_R104_Rev16_Fixed_T_AO_evidence.zip','89777813bd297b5b0ba4b1b7042f7aa0b70b32de6df13596f0e839f54a848d3b','fc114fb30fc2b99a1a69fb274844dcb0b22b1a6ef80b656744abeb9cc7540bd7'),
 'Fixed_U':('r105_inputs/Williams_R104_fixed_U_730day_evidence.zip','1f85567ec512d138bd8a1a149939440410869c2cfc8c72bc17af6a638e7d22a0','77f9efe487e704b6f4961e313f098001d997db931e530e345d85cad37df14261'),
 'Adaptive_T':('r105_inputs/Williams_R104_Adaptive_T_730day_evidence.zip','12f4dad1bd5a8ddc7af6ba14ffb2670b0379db1c718c2c3c4921fdc61dfb50cf','da3d9ea92f3798a6ff3a2c2d2187aa79fd634b8861f35987505c3b8a1f537f85'),
 'Adaptive_U':('r104/Williams_R104_resume_730day.zip','cbed550c89bc2f2acf59e33336f8eb4e8c8df0db0b4a9dc7ec198b3ddb4651bb','38423f48db74ea0ec1b07d2f6009bed304d07afcf2e304fa40847b5e38683a6d'),
}
TERMINAL={'FILLED_INITIAL','FILLED_ADD_ON','INVALIDATED','EXPIRED','REPLACED'}
REQUEST={'PENDING_INITIAL_REPLACEMENT_REQUESTED','PENDING_INITIAL_REPLACEMENT_DEFERRED_OLD_TRIGGER_AT_OPEN'}

def sha(path):
    with open(path,'rb') as f:return hashlib.file_digest(f,'sha256').hexdigest()

def frozen_candidates(root):
    groups={};signals={};counts=collections.Counter();inconsistent=set()
    name,pin,_=VARIANTS['Adaptive_U'];p=root/name;assert sha(p)==pin
    with zipfile.ZipFile(p) as z:
        m={n.lstrip('./'):h for h,n in (r.split(maxsplit=1) for r in z.read('MANIFEST.sha256').decode().splitlines())}
        for n in sorted(x for x in z.namelist() if x.startswith('compact_signals/') and x.endswith('.pkl')):
            blob=z.read(n);assert hashlib.sha256(blob).hexdigest()==m[n]
            d=pickle.loads(blob);del blob
            symbol=Path(n).stem;groups[symbol]={}
            for i,rs in d['signals'].items():
                out=[]
                for r in rs:
                    s=r['signal'];assert s.symbol==symbol and r['known_at_ms']==START_MS+i*M5_MS
                    counts['observations']+=1
                    old=signals.setdefault(s.signal_id,s)
                    # The old selector consumes old trigger/time/pivot, not its protective
                    # reference. A same-ID re-observation may tighten the planned
                    # new STOP; keep the exact observation for new eligibility.
                    if old.protective_reference!=s.protective_reference:counts['reobserved_changed_stop']+=1
                    if (old.signal_bar_time_ms,old.trigger_price,old.setup_context.get('fractal_center_time_ms'))!=(s.signal_bar_time_ms,s.trigger_price,s.setup_context.get('fractal_center_time_ms')):inconsistent.add(s.signal_id)
                    if s.signal_type.value=='FRACTAL' and s.role.value=='ENTRY' and s.strategy_profile==TC2:out.append(s)
                if out:groups[symbol][i]=tuple(sorted(out,key=lambda s:(s.signal_bar_time_ms,s.signal_id)))
            del d
            print('input',symbol,len(groups[symbol]),flush=True)
    counts['ids']=len(signals);counts['inconsistent_ids']=len(inconsistent)
    return groups,signals,inconsistent,dict(counts)

def evaluate(symbol,old_id,i,terminal,groups,signals,inconsistent,tick):
    old=signals.get(old_id); now=START_MS+i*M5_MS
    if old is None or old_id in inconsistent:return None
    eligible=[s for s in groups[symbol].get(i,()) if s.side==old.side and (symbol,s.signal_id) not in terminal]
    if any(s.signal_id in inconsistent for s in eligible):return None
    old_request=None
    if eligible:
        new=eligible[-1];a=old.signal_bar_time_ms;b=new.signal_bar_time_ms
        p=a-2*H1_MS if old.signal_type.value=='FRACTAL' else a
        closer=new.trigger_price<old.trigger_price-tick/2 if old.side=='BUY' else new.trigger_price>old.trigger_price+tick/2
        if b>a and b-2*H1_MS>p and b+H1_MS<=now and closer:old_request=new.signal_id
    ranked=[(k,s.signal_id) for s in eligible if (k:=reanchor_candidate_key(old,s,now,now,tick)) is not None]
    candidate=max(ranked,key=lambda p:p[0])[1] if ranked else None
    return {'old_id':old_id,'old_request':old_request,'candidate':candidate,'eligible_count':len(eligible),'rankable_count':len(ranked),'latest_id':eligible[-1].signal_id if eligible else None}

def compare(root,variant,groups,signals,inconsistent):
    path,pin,cp_pin=VARIANTS[variant];path=root/path;assert sha(path)==pin
    specs,_,_=fetch_exchange_specs();ticks={s:float(specs[s]['tick']) for s in specs}
    pending={};terminal=set();counts=collections.Counter();mismatches=[];changes=[];requests={};predictions={};i=0
    def opening():
        if i%12==0:
            for sym,oid in pending.items():
                predictions[sym]=evaluate(sym,oid,i,terminal,groups,signals,inconsistent,ticks[sym])
    def finish_segment():
        for sym in sorted(set(predictions)|set(requests)):
            predicted=predictions.get(sym);actual=requests.get(sym,[]);counts['pending_or_request_windows']+=1
            actual_new=actual[0]['new_signal_id'] if len(actual)==1 else None
            match=predicted is not None and len(actual)<=1 and (not actual or predicted['old_id']==actual[0]['old_signal_id']) and predicted['old_request']==actual_new
            if not match:
                counts['baseline_unreconciled']+=1
                if len(mismatches)<100:mismatches.append(dict(index=i,time_ms=START_MS+i*M5_MS,symbol=sym,predicted=predicted,actual=actual))
                continue
            counts['baseline_reconciled']+=1;counts['observed_requests_reconciled']+=bool(actual)
            if predicted['candidate']!=predicted['old_request']:
                counts['changed_proposals']+=1
                label='NEW_PROPOSAL' if predicted['old_request'] is None else 'SUPPRESSED_PROPOSAL' if predicted['candidate'] is None else 'DIFFERENT_TARGET'
                counts[label]+=1;changes.append(dict(index=i,time_ms=START_MS+i*M5_MS,symbol=sym,kind=label,**predicted,actual=actual))
    h=hashlib.sha256();dec=json.JSONDecoder()
    with zipfile.ZipFile(path) as outer:
        blob=outer.read('checkpoint.zip');assert hashlib.sha256(blob).hexdigest()==cp_pin
    with zipfile.ZipFile(io.BytesIO(blob)) as z:
        meta=json.loads(z.read('metadata.json'));assert meta['cursor']==meta['terminal']==210240
        with z.open('digest.bin') as f:
            for line in f:
                h.update(line);remaining=line.decode().strip()
                while remaining:
                    if remaining[0]!='{':
                        t=int(remaining.split('|',1)[0]);assert t==START_MS+(i+1)*M5_MS,(i,t)
                        if i%12==0:finish_segment()
                        i+=1;requests={};predictions={};opening();break
                    r,end=dec.raw_decode(remaining);remaining=remaining[end:].strip()
                    if remaining.startswith('\\n'):remaining=remaining[2:].lstrip()
                    if 'signal' in r and r.get('status') in TERMINAL:
                        terminal.add(tuple(r['signal']));continue
                    k=r.get('event');sym=r.get('symbol');cid=r.get('campaign_id','')
                    if k in REQUEST:
                        assert r['time_ms']==START_MS+i*M5_MS and i%12==0
                        requests.setdefault(sym,[]).append(r);counts['observed_requests']+=1
                    if k in ('INITIAL_STOP_ORDER_ARMED','REVERSAL_OPEN_EXECUTION_RESERVED'):
                        oid=cid.split(':',1)[1];pending[sym]=oid
                        if k=='REVERSAL_OPEN_EXECUTION_RESERVED' and i%12==0:
                            predictions[sym]=evaluate(sym,oid,i,terminal,groups,signals,inconsistent,ticks[sym])
                    elif (k=='ORDER_FILLED' and r.get('purpose')=='INITIAL') or k in ('PENDING_ENTRY_INVALIDATED','PENDING_ORDER_EXPIRED','CAMPAIGN_CLOSED') or (k=='PENDING_EXPOSURE_CANCELLED' and r.get('kind')=='INITIAL'):
                        if sym in pending and cid==sym+':'+pending[sym]:pending.pop(sym)
                    elif k=='PENDING_INITIAL_REPLACEMENT_OLD_RETIRED' and pending.get(sym)==r['old_signal_id']:
                        pending.pop(sym)
        assert h.hexdigest()==meta['digest'];assert i==210240
    return {'scope':'proposal comparison on frozen historical state; not counterfactual portfolio PnL','transcript_sha256':h.hexdigest(),'counts':dict(counts),'mismatches_sample':mismatches,'changes':changes,'last_pending_count':len(pending)}

def main(root,out):
    groups,signals,inconsistent,counts=frozen_candidates(root);r={'inputs':counts,'variants':{}}
    for variant in VARIANTS:
        r['variants'][variant]=compare(root,variant,groups,signals,inconsistent)
        print(variant,r['variants'][variant]['counts'],flush=True)
        out.write_text(json.dumps(r,indent=2))
if __name__=='__main__':main(*map(Path,sys.argv[1:]))
