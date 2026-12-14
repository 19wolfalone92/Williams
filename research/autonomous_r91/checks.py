"""Independent checks of archived funding, portfolio observations and evidence identity.
No trading client, no simulator imports. Timing comparisons are on model logs only.
"""
from collections import defaultdict, Counter
from decimal import Decimal as D
from pathlib import Path
from datetime import datetime
import hashlib, json
from .review import read_rows, read_json, dec, close
from .source_audit import rows, file_sha, write_json


def funding_index(audit,root):
    found={}
    for f in audit['files']:
        if f['kind']!='fundingRate': continue
        p=root/f['path']
        if file_sha(p)!=f['sha256']:raise ValueError('funding bytes changed')
        for r in rows(p.read_bytes()):
            k=(f['symbol'],int(r[0]))
            if k in found:raise ValueError('duplicate archived funding event')
            found[k]=D(r[2])
    return found


def examine(root,audit_path,plan):
    root=Path(root);audit_path=Path(audit_path);audit=json.loads(audit_path.read_text())
    for f in audit['files']:
        if file_sha(audit_path.parent/f['path'])!=f['sha256']:raise ValueError('audited archive changed: '+f['path'])
    f_index=funding_index(audit,audit_path.parent)
    results={}
    start=int(datetime.fromisoformat(plan['start_utc']).timestamp()*1000);end=int(datetime.fromisoformat(plan['end_exclusive_utc']).timestamp()*1000)
    for exp in plan['experiments']:
        p=root/exp['id'];ev=read_rows(p/'events.jsonl');rr=read_rows(p/'risk_events.jsonl');eq=read_rows(p/'equity_curve.jsonl');d=read_rows(p/'daily.jsonl');campaigns=read_rows(p/'campaigns.jsonl')
        fund=[x for x in ev if x['event']=='FUNDING'];missing=[];dups=[];seen=set()
        for x in fund:
            k=(x['symbol'],x['source_event_time_ms']);u=(x['campaign_id'],*k)
            if k not in f_index or not close(x['rate'],f_index[k],D('1e-12')):missing.append(x)
            if u in seen:dups.append(x)
            seen.add(u)
        timestamps=[int(x['time_ms']) for x in eq]
        if timestamps!=list(range(start+300000,end+1,300000)):raise ValueError('equity timeline mismatch')
        negative_equity=[x for x in eq if dec(x['equity'])<=0]
        daily_bad=[x for x in eq if (dec(x['daily_loss_pct'])>=3 and not x['daily_entry_blocked']) or (dec(x['daily_loss_pct'])>=5 and not x['emergency_latched'])]
        transitions=[];invalid_fill_risk=[]
        for r in rr:
            if r['reason']!='FILL_RISK_TRANSITION':continue
            b=dec(r['reserved_before'])-dec(r['equity_before'])*D('.006');a=dec(r['reserved_after'])-dec(r['equity_after'])*D('.006')
            if a>0:transitions.append(r)
            if not (close(a,r['excess_after']) and close(b,r['excess_before']) and (b<=0<a)==r['crossed']):invalid_fill_risk.append(r)
        latch={r['utc_day']:r['time_ms'] for r in rr if r['reason']=='THREE_CONSECUTIVE_LOSSES_UTC_DAY'}
        # Strictly later than the logged latch; same timestamp ordering unknown across streams.
        late_arms=[e for e in ev if e['event'] in ('INITIAL_STOP_ORDER_ARMED','TC2_ADD_ON_STOP_ORDER_ARMED','RESEARCH_REVERSAL_ADMITTED') and e['time_ms']//86400000 in latch and e['time_ms']>latch[e['time_ms']//86400000]]
        same_time=[e for e in ev if e['event'] in ('INITIAL_STOP_ORDER_ARMED','TC2_ADD_ON_STOP_ORDER_ARMED','RESEARCH_REVERSAL_ADMITTED') and e['time_ms']//86400000 in latch and e['time_ms']==latch[e['time_ms']//86400000]]
        bysym=defaultdict(list)
        for r in campaigns:bysym[r['symbol']].append(r)
        overlap=[]
        for sym,rs in bysym.items():
            rs.sort(key=lambda x:x['entry_time_ms']); prior=None
            for r in rs:
                if prior and (prior['exit_time_ms'] is None or prior['exit_time_ms']>r['entry_time_ms']):overlap.append({'symbol':sym,'a':prior['campaign_id'],'b':r['campaign_id']})
                prior=r
        results[exp['id']]={'archive_funding_matches':len(fund)-len(missing),'archive_funding_errors':missing,'duplicate_funding':dups,'observed_fill_reserve_excess':transitions,'fill_transition_arithmetic_errors':invalid_fill_risk,'nonpositive_equity':negative_equity,'daily_latch_m5_errors':daily_bad,'late_arms_after_streak_latch':late_arms,'same_timestamp_arms_unresolved':same_time,'overlap_filled_campaigns':overlap,'daily_records':len(d),'scope':'Logged modeled fills and M5 observations; not signed exchange receipts; same-time cross-stream ordering unresolved.'}
    return results
