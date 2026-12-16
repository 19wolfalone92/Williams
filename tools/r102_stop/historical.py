"""Current 500/500 reviewer window on unchanged archived R96 frozen-state inputs."""
import sys,json,csv,subprocess,bisect,collections
from pathlib import Path
from types import SimpleNamespace
from decimal import Decimal as D
from williams_exit_policy import review_tc2_stop_research
from replay import py_fields,equal
R=Path(sys.argv[1]);E=Path(sys.argv[2]);jar=Path(sys.argv[3]);out=E/'historical_bars';out.mkdir(exist_ok=True)
H=3600000;hists={};source=R/'original_refs/stop_inputs'
for f in source.glob('*_H1.tsv'):
 sym=f.name.split('_')[0];h1=[SimpleNamespace(t=int(t),o=float(o),h=float(h),l=float(l),c=float(c),v=float(v)) for t,o,h,l,c,v in csv.reader(f.open(),delimiter='\t')];h4=[];groups=collections.defaultdict(list)
 for b in h1:groups[b.t//(4*H)*4*H].append(b)
 for t,bs in groups.items():
  assert len(bs)==4 and all(b.t==t+i*H for i,b in enumerate(bs));h4.append(SimpleNamespace(t=t,o=bs[0].o,h=max(b.h for b in bs),l=min(b.l for b in bs),c=bs[-1].c,v=sum(b.v for b in bs)))
 for frame,bars in [('H1',h1),('H4',h4)]:
  (out/f'{sym}_{frame}.tsv').write_text(''.join('\t'.join(map(str,(b.t,b.o,b.h,b.l,b.c,b.v)))+'\n' for b in bars))
 hists[sym]=(h1,[b.t for b in h1],h4,[b.t for b in h4])
prior={}
for row in csv.DictReader((R/'r96_adaptive_comparison.tsv').open(),delimiter='\t'):
 if row['variant']=='A':prior[row['policy'],row['id']]=[row['kt_'+k] for k in ['window','choice','candidate_price','basis','fractal_at','decision','blocker','known_at','earliest_post_entry_window_close']]
p=subprocess.Popen(['java','-Xmx192m','-XX:ActiveProcessorCount=1','-XX:+UseSerialGC','-jar',str(jar),str(out)],stdin=subprocess.PIPE,stdout=subprocess.PIPE,text=True,bufsize=1);res=[];c=collections.Counter()
try:
 for f in csv.reader((source/'fixtures.tsv').open(),delimiter='\t'):
  policy,i,symbol,asof,direction,old,entry,initial,mark,tick,opened,start,end,*rest=f;t=int(asof);a,ta,b,tb=hists[symbol];ea=bisect.bisect_right(ta,t-H);eb=bisect.bisect_right(tb,t-4*H);assert ea==int(end)
  args=[symbol,direction,old,entry,initial,mark,tick,asof,opened,'1.0'];p.stdin.write('\t'.join(args)+'\n');p.stdin.flush();kt=p.stdout.readline().strip().split('\t');assert len(kt)==9
  py=py_fields(review_tc2_stop_research(direction,*map(float,(old,entry,initial,mark,tick)),int(opened),t,a[max(0,ea-500):ea],b[max(0,eb-500):eb],campaign_qty=1.0));assert equal(kt,py),(f,kt,py)
  prev=prior[policy,i];diff=[j for j in range(9) if (D(kt[j])!=D(prev[j]) if j==2 and kt[j]!='NONE' and prev[j]!='NONE' else kt[j]!=prev[j])]
  c['count']+=1;c['parity']+=1;c['same_prior']+=not diff;c['different_prior']+=bool(diff);c['decision_changed']+=5 in diff;c['proposal']+=kt[5]=='PROPOSE'
  res.append(dict(policy=policy,id=i,symbol=symbol,campaign_id=rest[-1],previous_179_49=prev,current_500_500=kt,diff_fields=diff,asof=t))
finally:p.stdin.close();assert p.wait(timeout=10)==0
(E/'R102_historical_3746.json').write_text(json.dumps({'scope':'Original R96 frozen inputs, current 500/500, H4 derived from H1, quantity proxy 1.0 positive, current Kotlin core vs Python oracle. No Android execution.', 'counts':dict(c),'rows':res},indent=2));print(c)
