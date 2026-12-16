"""Independent OHLC and rational AO audit of historical signal source bars.
No trading calls. Geometry is an engineering interpretation, not author proof.
"""
import collections,csv,hashlib,io,json,pickle,sys,zipfile
from pathlib import Path
from decimal import Decimal as D
from itertools import accumulate
import numpy as np
from tools.r107.reanchor_counterfactual import sha,VARIANTS
from tools.r106.alligator_economics import shifted_smma
from williams_market_geometry import angulation_evidence
from williams_wave_hierarchy import WaveBar
H=3600000;START=1730419200000;END=1793491200000

def verified(z,n,h,size=None):
 b=z.read(n);assert hashlib.sha256(b).hexdigest()==h,n
 if size is not None:assert len(b)==size,n
 return b

def manifest(z):
 return {n.lstrip('./'):h for h,n in (s.split(maxsplit=1) for s in z.read('MANIFEST.sha256').decode().splitlines())}

def parse(blob,r):
 with zipfile.ZipFile(io.BytesIO(blob)) as z:
  assert len(z.namelist())==1
  reader=csv.reader(io.TextIOWrapper(z.open(z.namelist()[0]),encoding='utf-8'));rows=[]
  for a in reader:
   if a[0]=='open_time':continue
   t=int(a[0]);close=int(a[6]);o,h,l,c,v=map(D,a[1:6]);assert t%H==0 and close==t+H-1 and l>0 and l<=min(o,c)<=max(o,c)<=h and v>=0
   rows.append((t,o,h,l,c,v))
  assert len(rows)==r['rows'] and rows[0][0]==r['first_ms'] and rows[-1][0]==r['last_ms']
  assert all(b[0]-a[0]==H for a,b in zip(rows,rows[1:]))
  return rows

def main(root,out):
 paths=sorted((root/'r104').glob('*historical_originals_part*.zip'));assert len(paths)==3
 third=zipfile.ZipFile(paths[2]);m3=manifest(third)
 q=zipfile.ZipFile(io.BytesIO(verified(third,'originals/github-actions-artifact-15046445768.zip',m3['originals/github-actions-artifact-15046445768.zip'])));raw=verified(q,'portfolio-manifest.json','21e5f9ce105d5aeb2ffd636bed0925b3994908e23c3dfe63f78d8683e43f3758');m=json.loads(raw)
 w=zipfile.ZipFile(io.BytesIO(verified(third,'originals/github-actions-artifact-15303589988.zip',m3['originals/github-actions-artifact-15303589988.zip'])));warm=json.loads(w.read('original-warmup-manifest.json'))
 au=root/VARIANTS['Adaptive_U'][0];assert sha(au)==VARIANTS['Adaptive_U'][1];az=zipfile.ZipFile(au);am=manifest(az)
 result={'scope':'independent source OHLC/AO and causal geometry diagnostic; no new entry or PnL authorization; R104 compact signals, all 15; no independent OOS','manifest_sha256':hashlib.sha256(raw).hexdigest(),'sources':{p.name:sha(p) for p in paths},'symbols':{},'exceptions':[]}
 for path in paths[:2]:
  z=zipfile.ZipFile(path);mm=manifest(z)
  for name in sorted(n for n in z.namelist() if n.endswith('.zip')):
   a=zipfile.ZipFile(io.BytesIO(verified(z,name,mm[name])));sym=a.namelist()[0].split('/')[1];rr=[]
   for r in sorted((r for r in warm if r['symbol']==sym),key=lambda r:r['month']):rr+=parse(verified(w,sym+'/'+Path(r['path']).name,r['sha256'],r['bytes']),r)
   for r in sorted((r for r in m['archives'] if r['symbol']==sym and r['kind']=='klines' and r['frame']=='1h'),key=lambda r:r['month']):rr+=parse(verified(a,r['path'],r['sha256'],r['bytes']),r)
   assert all(b[0]-a[0]==H for a,b in zip(rr,rr[1:]));assert rr[-1][0]+H==END
   # AO = (34*sum5(high+low)-5*sum34(high+low))/340.
   # All inputs are exact Decimals; integer numerator avoids cancellation.
   scale=max(-v.as_tuple().exponent for r in rr for v in r[1:5]);med=[int((r[2]+r[3])*10**scale) for r in rr];p=list(accumulate(med,initial=0));ao=[None]*33+[34*(p[i+1]-p[i-4])-5*(p[i+1]-p[i-33]) for i in range(33,len(rr))];assert len(ao)==len(rr)
   direction=[0 if i<34 else (ao[i]>ao[i-1])-(ao[i]<ao[i-1]) for i in range(len(rr))]
   floats=np.array([[float(v) for v in r[1:]] for r in rr]);lines=[shifted_smma((floats[:,1]+floats[:,2])/2,n,k) for n,k in [(13,8),(8,5),(5,3)]];bars=[WaveBar(r[0],*map(float,r[1:])) for r in rr];indices={r[0]:i for i,r in enumerate(rr)}
   sblob=verified(az,'compact_signals/'+sym+'.pkl',am['compact_signals/'+sym+'.pkl']);d=pickle.loads(sblob);del sblob
   counts=collections.Counter();unique={};geom_by_id={};lastobs={};
   for rows in d['signals'].values():
    for row in rows:
     s=row['signal'];k=s.signal_type.value;t=s.signal_bar_time_ms;known=row['known_at_ms'];counts[k+'_observations']+=1;assert s.symbol==sym
     if t+H>known:counts['future_source']+=1
     if k=='SUPER_AO':
      j=indices[t];i=indices[known-H];sign=1 if s.side=='BUY' else -1
      if any(x!=sign for x in direction[j+1:i+1]):counts['WM2_observed_after_colour_change']+=1
     unique.setdefault(s.signal_id,s)
   for sid,s in unique.items():
    k=s.signal_type.value;i=indices[s.signal_bar_time_ms];long=s.side=='BUY';sign=1 if long else -1;counts[k+'_unique']+=1;r=rr[i];prev=rr[i-1];reasons=[]
    if k=='REVERSAL':
     if not ((r[3]<prev[3] and 2*r[4]>r[2]+r[3]) if long else (r[2]>prev[2] and 2*r[4]<r[2]+r[3])):reasons.append('WM1_PRICE')
     if direction[i]!=-sign:reasons.append('WM1_AO')
     if not (float(r[2])<min(x[i] for x in lines) if long else float(r[3])>max(x[i] for x in lines)):reasons.append('WM1_MOUTH')
     start=max(0,i-179);g=angulation_evidence('LONG' if long else 'SHORT',bars[start:i+1],*[x[start:i+1] for x in lines]);geom_by_id[sid]=g['valid'];counts['WM1_geometry_valid_at_source_window']+=g['valid']
     if not g['valid']:counts['WM1_geometry_reason_'+g['reason']]+=1
    elif k=='SUPER_AO':
     if direction[i-2:i+1]!=[sign]*3:reasons.append('WM2_STREAK')
     if direction[i-3]==sign:reasons.append('WM2_NOT_THIRD')
    elif k=='FRACTAL':
     center=s.setup_context.get('fractal_center_time_ms');j=indices.get(center,-1)
     if j<2 or i-j<2:reasons.append('WM3_SOURCE')
     else:
      col=2 if long else 3;v=rr[j][col];left=[rr[x][col] for x in (j-2,j-1)];right=[rr[x][col] for x in range(j+1,i+1)];good=lambda x:x<v if long else x>v
      # Source may permit plateaux on the left too; this is a necessary
      # two strictly weaker right flanks, not an exhaustive figure audit.
      if not all(good(x) or x==v for x in right) or sum(good(x) for x in right)!=2 or not good(right[-1]):reasons.append('WM3_RIGHT')
    elif k in ('THREE_GREEN_BARS','THREE_RED_BARS'):
     if direction[i-2:i+1]!=[sign]*3 or not all((rr[j][4]>rr[j][1]) if long else (rr[j][4]<rr[j][1]) for j in range(i-2,i+1)):reasons.append('ADD_ON_PRICE_AO')
    for reason in reasons:
     counts[reason]+=1;result['exceptions'].append({'symbol':sym,'signal_id':sid,'reason':reason,'bar_ms':r[0]})
   # All directed H1 source windows: independent necessary conditions only.
   for i in range(1,len(rr)):
    r=rr[i];b=rr[i-1]
    if not START<=r[0]+H<END:continue
    for long in (True,False):
     side='BUY' if long else 'SELL';counts['WM1_directed_windows']+=1
     price=(r[3]<b[3] and 2*r[4]>r[2]+r[3]) if long else (r[2]>b[2] and 2*r[4]<r[2]+r[3])
     if not price or direction[i]!=(-1 if long else 1):continue
     counts['WM1_price_AO']+=1
     if not (float(r[2])<min(x[i] for x in lines) if long else float(r[3])>max(x[i] for x in lines)):continue
     counts['WM1_outside']+=1
     start=max(0,i-179);g=angulation_evidence('LONG' if long else 'SHORT',bars[start:i+1],*[x[start:i+1] for x in lines]);counts['WM1_engineering_geometry_valid']+=g['valid'];counts['WM1_geometry_valid_and_observed']+=g['valid'] and f'{sym}:1h:{side}:REVERSAL:{r[0]}' in unique
   result['symbols'][sym]={'h1_total':len(rr),'h1_archives':32,'counts':dict(counts)};out.write_text(json.dumps(result,indent=2,default=lambda x:x.item()));print(sym,dict(counts),flush=True)
 assert len(result['symbols'])==15
 print('TOTAL',dict(sum((collections.Counter(r['counts']) for r in result['symbols'].values()),collections.Counter())),flush=True)
if __name__=='__main__':main(*map(Path,sys.argv[1:]))
