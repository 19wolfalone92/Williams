"""Independent exact-decimal AO colour audit of frozen archived OHLC prices.
Uses source strings, integer-weight numerator, no future information.
Does not alter ongoing replay or trading policy.
"""
import argparse,csv,io,zipfile,hashlib,json,pickle,collections
from pathlib import Path
from decimal import Decimal as D
import numpy as np
from tools.r103.corpus import records,START,H
from research.run_williams_portfolio_backtest import archive_file_for
from tools.r103.run_prefix import sha

def audit(root,prepared):
 manifest,warm,d=records(root);mp=json.loads((prepared/'prepare.json').read_text());result=[]
 for sym in manifest['symbols']:
  rows=[]
  for r in sorted([r for r in warm if r['symbol']==sym]+[r for r in manifest['archives'] if r['symbol']==sym and r['kind']=='klines' and r['frame']=='1h'],key=lambda x:x['month']):
   p=root/'warmup'/sym/Path(r['path']).name if 'kind' not in r else archive_file_for(root,r);assert sha(p)==r['sha256']
   with zipfile.ZipFile(p) as z:
    for line in csv.reader(io.StringIO(z.read(next(n for n in z.namelist() if n.endswith('.csv'))).decode('utf-8-sig'))):
     if not line[0].isdigit():continue
     t=int(line[0]);t=t//1000 if t>10**14 else t;rows.append((t,D(line[2])+D(line[3])))
  rows.sort();p=prepared/(sym+'.pkl');assert sha(p)==next(x['prepared_sha256'] for x in mp['symbols'] if x['symbol']==sym)
  with p.open('rb') as f:x=pickle.load(f)
  ind=x['data']['h1_indicators'];assert len(rows)==len(ind) and all(t==ms for (t,_),ms in zip(rows,ind.index.as_unit('ms').asi8));ao=ind['ao'].to_numpy();assert len(rows)==23400
  q=collections.deque();fast=slow=D(0);prev=None;errors=[];count=0
  for i,(t,v) in enumerate(rows):
   q.append(v);fast+=v;slow+=v
   if len(q)>5:fast-=q[-6]
   if len(q)>34:slow-=q.popleft()
   if len(q)<34:continue
   num=34*fast-5*slow
   if prev is not None and t>=START:
    count+=1;exact=(num>prev)-(num<prev);observed=int(ao[i]>ao[i-1])-int(ao[i]<ao[i-1]);
    if exact!=observed:errors.append(dict(symbol=sym,time_ms=t,exact_direction=exact,observed_direction=observed,exact_num=str(num),prev_exact_num=str(prev),float_ao=float(ao[i]),prior_float_ao=float(ao[i-1]),exact_ao=str(num/D(340)),prior_exact_ao=str(prev/D(340))))
   prev=num
  result.append(dict(symbol=sym,windows=count,errors=errors));print(sym,count,len(errors),flush=True);del x,ind
 return {'scope':'source Decimal H+L rational AO colour, no trading decision qualification','results':result,'total':sum(x['windows'] for x in result),'mismatches':sum(len(x['errors']) for x in result)}
if __name__=='__main__':
 p=argparse.ArgumentParser();p.add_argument('--root',type=Path,required=True);p.add_argument('--prepared',type=Path,required=True);p.add_argument('--out',type=Path,required=True);a=p.parse_args();r=audit(a.root,a.prepared);a.out.write_text(json.dumps(r,indent=2));print('total',r['total'],'mismatch',r['mismatches'])
