"""Historical decimal-string oracle; no replay, no exchange calls."""
import csv, io, json, math, sys, zipfile, hashlib
from pathlib import Path
from collections import Counter
from decimal import Decimal as D
from fractions import Fraction as F
from tools.r103.corpus import records,START,END,H
from research.run_williams_portfolio_backtest import archive_file_for
from williams_exact_oscillators import source_oscillators

def sign(x):return (x>0)-(x<0)
def run(root,output):
 m,w,d=records(root);result=[];changes=[]
 with (output/'oscillator_oracle.tsv').open('w') as stream:
  for sym in m['symbols']:
   rows=[]
   for r in sorted([x for x in w if x['symbol']==sym]+[x for x in m['archives'] if x['symbol']==sym and x['kind']=='klines' and x['frame']=='1h'],key=lambda x:x['month']):
    p=root/'warmup'/sym/Path(r['path']).name if 'kind' not in r else archive_file_for(root,r)
    raw=p.read_bytes();assert hashlib.sha256(raw).hexdigest()==r['sha256']
    with zipfile.ZipFile(io.BytesIO(raw)) as z:
     for line in csv.reader(io.StringIO(z.read(z.namelist()[0]).decode())):
      if not line[0].isdigit():continue
      t=int(line[0]);t=t//1000 if t>10**14 else t
      rows.append((t,D(line[2]),D(line[3])))
   assert all(b[0]-a[0]==H for a,b in zip(rows,rows[1:]))
   for size in (1,4,24):
    groups=[rows[i:i+size] for i in range(0,len(rows),size)];assert all(len(g)==size and g[0][0]%(H*size)==0 for g in groups)
    bars=[(g[0][0],max(r[1] for r in g),min(r[2] for r in g)) for g in groups]
    scale=10**max(0,max(-v.as_tuple().exponent for b in bars for v in b[1:]));s=[int((h+l)*scale) for _,h,l in bars];prefix=[0]
    for x in s:prefix.append(prefix[-1]+x)
    num=[None]*33+[34*(prefix[i+1]-prefix[i-4])-5*(prefix[i+1]-prefix[i-33]) for i in range(33,len(s))]
    h=[float(b[1]) for b in bars];l=[float(b[2]) for b in bars];got=source_oscillators(h,l);med=[(a+b)/2 for a,b in zip(h,l)];old=[math.nan]*33+[sum(med[i-4:i+1])/5-sum(med[i-33:i+1])/34 for i in range(33,len(med))];c=Counter();prev=None
    for i,(t,hi,lo) in enumerate(bars):
     n=num[i];ao=float(F(n,340*scale)) if n is not None else math.nan
     ac=float(F(5*n-sum(num[i-4:i+1]),1700*scale)) if i>=37 else math.nan
     signal=float(F(sum(num[i-4:i+1]),1700*scale)) if i>=37 else math.nan
     stream.write(f'{sym}:{size}\t{t}\t{hi}\t{lo}\t{ao}\t{signal}\t{ac}\n')
     if t<START:continue
     c['bars']+=1
     for k,a,b in [('ao',got.ao[i],ao),('ac',got.ac[i],ac),('signal',got.signal[i],signal)]:
      if a!=b:c[k+'_numeric_diff']+=1
     legacy_ac=got.ao[i]-sum(got.ao[i-4:i+1])/5
     comparisons={'old_wave_ao_color':(sign(old[i]-old[i-1]),sign(ao-prev[0])),'old_wave_ao_zero':(sign(old[i]),sign(ao)),'old_ac_zero':(sign(legacy_ac),sign(ac)),'old_ac_color':(sign(legacy_ac-prev[2]),sign(ac-prev[1]))} if prev else {}
     for k,(a,b) in comparisons.items():
      if a!=b:
       c[k]+=1;changes.append(dict(symbol=sym,frame_hours=size,t=t,kind=k,old=a,new=b))
     prev=(ao,ac,legacy_ac)
    result.append(dict(symbol=sym,frame_hours=size,**c));print(sym,size,dict(c),flush=True)
 (output/'oscillator_audit.json').write_text(json.dumps({'manifest':d,'rows':result,'changes':changes,'totals':dict(sum((Counter({k:v for k,v in x.items() if k not in ('symbol','frame_hours')}) for x in result),Counter()))},indent=2))
if __name__=='__main__':run(Path(sys.argv[1]),Path(sys.argv[2]))
