"""R7: admit original market inputs only, no research intent fields."""
from pathlib import Path
from argparse import ArgumentParser
from concurrent.futures import ThreadPoolExecutor
from decimal import Decimal as D
from r70_extended_fixture import BASE, SYMBOLS, bars, interval, aggregate, csv_rows, fetch_public, digest, encoded
DAY=1762732800000; H=3600000; M=300000; END=DAY+24*H; CUT=DAY+2*H; EPOCH=CUT+30000
ROOT_SHA='68b7b280d0d334f6a15e15287a7ec84f2b71dbf5c6bf5a344303a8f7114f8bca'
# Original public funding-history responses, UTC time, rate and markPrice.
FUNDING='''BTC 0.00008870 104670.70000000 0.00007355 106421.67538406 0.00004979 105018.03477536
ETH 0.00003686 3581.40451938 0.00009099 3608.31591473 0.00007806 3518.59824806
BNB 0.00000000 996.12000000 -0.00000006 1005.38000000 -0.00021863 979.17000000
SOL 0.00010000 164.46000000 -0.00011243 167.30646491 -0.00007960 166.17000000
XRP -0.00000349 2.36490000 0.00008600 2.47969833 0.00010000 2.52900000
DOGE 0.00007881 0.17922000 0.00005265 0.18123223 -0.00001329 0.17915000
ADA 0.00005159 0.57860000 -0.00004036 0.58904130 -0.00000498 0.58464825
LINK 0.00006779 15.91953619 0.00003362 16.35401343 0.00010000 16.08117276
AVAX 0.00006986 17.76400000 -0.00005556 17.99295828 -0.00011515 17.93100000
LTC 0.00005449 110.24211765 0.00003721 107.20000000 0.00002546 107.37041176
SUI -0.00003062 2.14370000 -0.00000898 2.17503087 -0.00001567 2.14820000
NEAR 0.00000068 3.07400000 -0.00002818 2.98000000 0.00000507 2.84144470
DOT -0.00007576 3.22900000 -0.00034032 3.25600000 -0.00007540 3.17000000
TRX -0.00005628 0.29050000 0.00006107 0.29366000 0.00004261 0.29373206
BCH -0.00008375 503.21000000 -0.00014045 509.51612903 -0.00001695 512.40000000'''
FUND={r.split()[0]+'USDT':r.split()[1:] for r in FUNDING.splitlines()}
def rel(s,k,f,mo):
 return f'{k}/{s}/'+(f'{f}/{s}-{f}-' if f else f'{s}-fundingRate-')+mo+'.zip'
def main():
 p=ArgumentParser();p.add_argument('--root',type=Path,required=True);p.add_argument('--out',type=Path,required=True);p.add_argument('--local-only',action='store_true');a=p.parse_args();a.out.mkdir(parents=True,exist_ok=True)
 names=[rel(s,k,f,m) for s in SYMBOLS for k,f,months in [('klines','1h',[f'2025-{x:02d}' for x in range(4,12)]),('klines','5m',['2025-10','2025-11']),('markPriceKlines','5m',['2025-11']),('fundingRate','',['2025-11'])] for m in months]
 def obtain(n):
  path=a.root/n
  if a.local_only: raw=path.read_bytes();return n,digest(raw)
  _,sha=fetch_public(BASE+'monthly/'+n,path);return n,sha
 with ThreadPoolExecutor(max_workers=8) as pool: hashes=dict(pool.map(obtain,names))
 manifest=''.join(f'{v}  {k}\n' for k,v in sorted(hashes.items())).encode()
 assert len(hashes)==180 and digest(manifest)==ROOT_SHA,(len(hashes),digest(manifest))
 (a.out/'source.sha256').write_bytes(manifest)
 def read(s,k,f,m):
  n=rel(s,k,f,m);raw=(a.root/n).read_bytes();assert digest(raw)==hashes[n];return raw
 history={};tapes={};mark=[];fund=[];receipt={'archive_manifest_sha256':ROOT_SHA,'archives':180,'h1_m5_checks':0,'mark_m1_m5_checks':0,'funding_matches':0,'mark_m1_receipts':{},'historical_filters':'MODELED_NOT_VERIFIED','fee':'MODEL_0.0004','scope':'no historical research plans; public bars, funding history with settlement mark, modeled execution filters'}
 for s in SYMBOLS:
  hs=sum([bars(read(s,'klines','1h',f'2025-{m:02d}'),H) for m in range(4,12)],[])
  cs=sum([bars(read(s,'klines','5m',m),M) for m in ['2025-10','2025-11']],[])
  ms=bars(read(s,'markPriceKlines','5m','2025-11'),M)
  hs=interval(hs,hs[0][0],END,H);cs=interval(cs,cs[0][0],END,M)
  # Match all meaningful fields of overlapping H1 for the day, not just OHLC.
  for x,y in zip(aggregate(interval(cs,DAY,END,M),H,M),interval(hs,DAY,END,H)):
   assert all(D(str(x[i]))==D(str(y[i])) for i in range(11)),(s,x[0]);receipt['h1_m5_checks']+=1
  # Seed quote from last closed M5; exclude it from the historical prefix so tape merge has no duplicate.
  prefix= [r for r in hs if r[6]<CUT];m5pre=[r for r in cs if r[0]<CUT-M][-1500:]
  for f,rr,minlen in [('1h',prefix[-1500:],840),('4h',aggregate(prefix,4*H,H)[-500:],200),('6h',aggregate(prefix,6*H,H)[-240:],140),('1d',aggregate(prefix,24*H,H)[-500:],200),('5m',m5pre,1500),('15m',aggregate([r for r in cs if r[6]<CUT][-1500:],3*M,M),300)]:
   assert len(rr)>=minlen and all(r[6]<CUT for r in rr),(s,f,len(rr));history[s+':'+f]=rr
  tapes[s]={'klines':{'rows':interval(cs,CUT-M,END,M)},'markPriceKlines':{'rows':interval(ms,CUT-M,END,M)},'closed_h1':{'rows':interval(hs,CUT,END,H)}}
  raw=csv_rows(read(s,'fundingRate','','2025-11'));events=[r for r in raw if DAY<=int(r[0])<END];assert len(events)==3 and [int(r[0]) for r in events]==[DAY,DAY+8*H,DAY+16*H+3],(s,events)
  fr=[]
  for i,r in enumerate(events):
   rate,price=FUND[s][2*i:2*i+2];assert D(rate)==D(r[2]),(s,r,rate);fr.append({'symbol':s,'fundingTime':int(r[0]),'fundingRate':rate,'markPrice':price,'rateType':'Regular'});receipt['funding_matches']+=1
  fund.append({'isError':False,'symbol':s,'result':fr})
  if not a.local_only:
   n=f'markPriceKlines/{s}/1m/{s}-1m-2025-11-10.zip';raw,sha=fetch_public(BASE+'daily/'+n,a.root/'daily'/n);mr=interval(bars(raw,60000),DAY,END,60000)
   for x,y in zip(aggregate(mr,M,60000),interval(ms,DAY,END,M)):
    assert x[0]==y[0] and list(map(D,x[1:5]))==list(map(D,y[1:5])),(s,x[0]);receipt['mark_m1_m5_checks']+=1
   mark.append({'isError':False,'request':{'symbol':s},'result':mr});receipt['mark_m1_receipts'][s]={'sha256':sha,'path':n}
 # Fix 15m spanning cutoff: prefix contains only fully closed 15m, source merge handles subsequent bars.
 tape={'schema':'WB_R7_CAUSAL_V1','scope':'public historical bars only; no signals or plans','cases':{'WB-R7-20251110':{'case_id':'WB-R7-20251110','symbol':'BTCUSDT','cutoff_ms':CUT,'observed_at_ms':EPOCH,'end_exclusive_ms':END,'symbols':tapes}}}
 outputs={'r65-synchronized-tape-24h.json':encoded(tape),'r63-original-history.json':encoded(history),'original-funding-15-symbols.json':encoded({'start_ms':DAY,'end_exclusive_ms':END,'requests':fund})}
 if not a.local_only: outputs['original-mark1m-15-symbols.json']=encoded({'start_ms':DAY,'end_exclusive_ms':END,'interval':'1m','requests':mark})
 receipt.update({'start_ms':EPOCH,'end_exclusive_ms':END,'files':{n:digest(raw) for n,raw in outputs.items()}})
 for n,raw in outputs.items():(a.out/n).write_bytes(raw)
 (a.out/'r7-input-receipt.json').write_bytes(encoded(receipt));print(receipt)
if __name__=='__main__':main()
