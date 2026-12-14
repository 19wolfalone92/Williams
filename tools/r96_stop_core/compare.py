import csv,json,sys,collections,bisect
from pathlib import Path
from types import SimpleNamespace
from decimal import Decimal
from williams_exit_policy import review_tc2_stop_research
root=Path(sys.argv[1]); prior=Path(sys.argv[2]); output=Path(sys.argv[3]); H=3600000
cols=json.loads((prior/'results_columns.json').read_text()); ref={(x['policy'],x['fixture_id']):x for x in map(lambda r:dict(zip(cols,r)),csv.reader((prior/'results.tsv').open(),delimiter='\t'))}
kt={(r[0],r[1]):r[2:] for r in csv.reader((output/'r96_adaptive_kotlin.tsv').open(),delimiter='\t')}
cache={}; counts=collections.Counter(); mismatches=[]; results=[]
def load(s,f):
    return [SimpleNamespace(t=int(t),o=float(o),h=float(h),l=float(l),c=float(c),v=float(v)) for t,o,h,l,c,v in csv.reader((root/(s+'_'+f+'.tsv')).open(),delimiter='\t')]
def val(v):return 'NONE' if v is None or v=='' else str(v)
def number_equal(a,b):
    if a=='NONE' or b=='NONE':return a==b
    return Decimal(a)==Decimal(b)
fields=['window','choice','candidate_price','basis','fractal_at','decision','blocker','known_at','earliest_post_entry_window_close']
for f in csv.reader((root/'fixtures.tsv').open(),delimiter='\t'):
    policy,i,symbol,asof,direction,old,entry,initial,mark,tick,opened,start,end,expected_price,expected_basis,*rest=f
    if symbol not in cache:
        h1=load(symbol,'H1');h4=load(symbol,'H4');cache[symbol]=(h1,h4,[b.t for b in h4])
    h1,h4,t4=cache[symbol];asof=int(asof);end=int(end);opened=int(opened)
    h1=h1[max(int(start),end-179):end];e4=bisect.bisect_right(t4,asof-4*H);h4=h4[max(0,e4-49):e4]
    r=ref[policy,i];k=kt[policy,i]
    for variant,offset,priority,prefix in [('A',0,'FRACTAL_FIRST','adaptive_original'),('B',9,'BAR_FIRST','adaptive_bar_first')]:
        p=review_tc2_stop_research(direction,*map(float,(old,entry,initial,mark,tick)),opened,asof,h1,h4,basis_priority=priority); c=p['candidate'] or {}
        values=[val(p['window'] or 0),val(p['choice']),val(c.get('stop')),val(c.get('reason')),val(c.get('fractal_at_ms')),'DEFER' if p['blocker'] else 'PROPOSE',val(p['blocker']),val(p['known_at']),val(p['earliest'])];expected=k[offset:offset+9]
        wrong=[fields[j] for j,(a,b) in enumerate(zip(values,expected)) if not (number_equal(a,b) if j==2 else a==b)]
        # Original R94 records final proposal price (not candidate price on defer),
        # and basis/fractal when the planner found a candidate.
        original=[r[prefix+'_window'],r[prefix+'_proposal_stop'],r[prefix+'_basis'],r[prefix+'_fractal_ms'],r[prefix+'_decision'],r[prefix+'_blocker']]
        # JSONObject optString(NULL) in R94 diagnostic adapter may report NONE or null.
        original=[('NONE' if x in ('null','NULL','') else x) for x in original]
        obs=[expected[0],expected[2] if expected[5]=='PROPOSE' else 'NONE',expected[3],expected[4],expected[5],expected[6]]
        wrong0=[j for j,(a,b) in enumerate(zip(obs,original)) if not (number_equal(a,b) if j==1 else a==b)]
        counts[variant+'_total']+=1;counts[variant+'_python_match']+=not wrong;counts[variant+'_r94_match']+=not wrong0;counts[variant+'_'+expected[5]]+=1;counts[variant+'_window_'+expected[0]]+=1
        for x in wrong:counts[variant+'_wrong_'+x]+=1
        for j in wrong0:counts[variant+'_r94_wrong_'+str(j)]+=1
        if wrong or wrong0:mismatches.append(dict(policy=policy,id=i,symbol=symbol,variant=variant,python=values,kotlin=expected,r94=original,python_fields=wrong,r94_fields=wrong0))
        results.append([policy,i,symbol,variant,*expected,*values,str(not wrong),str(not wrong0)])
with (output/'r96_adaptive_comparison.tsv').open('w') as f:csv.writer(f,delimiter='\t').writerows([['policy','id','symbol','variant',*['kt_'+x for x in fields],*['py_'+x for x in fields],'python_match','r94_match'],*results])
(output/'r96_adaptive_mismatches.json').write_text(json.dumps(mismatches,indent=2));(output/'r96_adaptive_summary.json').write_text(json.dumps(counts,indent=2));print(json.dumps(counts,indent=2));print('mismatches',len(mismatches))
