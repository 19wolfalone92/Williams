"""Exact decimal cross-timeframe check of original contract candles."""
import argparse, csv, io, json, zipfile, collections
from decimal import Decimal as D
from pathlib import Path
from research.run_williams_portfolio_backtest import load_manifest,archive_file_for
from research.fetch_portfolio_archives import ms

def rows(p):
 with zipfile.ZipFile(p) as z,z.open(z.namelist()[0]) as f:
  for i,r in enumerate(csv.reader(io.TextIOWrapper(f,encoding='utf-8-sig'))):
   if i==0 and not r[0].strip().isdigit():continue
   yield r

def check(root):
 m,h=load_manifest(root);out={}
 for s in m['symbols']:
  d={(r['month'],r['frame']):r for r in m['archives'] if r['symbol']==s and r['kind']=='klines'};diffs=[];cnt=0
  for month in sorted({k[0] for k in d}):
   h1=rows(archive_file_for(root,d[month,'1h']));m5=iter(rows(archive_file_for(root,d[month,'5m'])))
   for hrow in h1:
    r=[next(m5) for _ in range(12)];t=ms(hrow[0],opening=True);assert [ms(x[0],opening=True) for x in r]==[t+300000*i for i in range(12)]
    p=[D(hrow[i]) for i in range(1,6)]+[D(hrow[8])];q=[D(r[0][1]),max(D(x[2]) for x in r),min(D(x[3]) for x in r),D(r[-1][4]),sum((D(x[5]) for x in r),D(0)),sum((D(x[8]) for x in r),D(0))];cnt+=1
    delta={k:str(b-a) for k,a,b in zip(('open','high','low','close','volume','trades'),p,q) if a!=b}
    if delta:diffs.append(dict(time_ms=t,month=month,delta_m5_minus_h1=delta,h1=list(map(str,p)),m5=list(map(str,q))))
   assert next(m5,None) is None
  out[s]=dict(hourly_rows=cnt,difference_hours=len(diffs),counts=dict(collections.Counter(k for d in diffs for k in d['delta_m5_minus_h1'])),details=diffs);print(s,cnt,len(diffs),out[s]['counts'],flush=True)
 return dict(manifest_sha256=h,scope='Decimal exact source H1 vs aggregated contract M5; no primary trades; warmup H1-only excluded',symbols=out)
if __name__=='__main__':
 p=argparse.ArgumentParser();p.add_argument('--root',type=Path,required=True);p.add_argument('--out',type=Path,required=True);a=p.parse_args();a.out.write_text(json.dumps(check(a.root),indent=2))
