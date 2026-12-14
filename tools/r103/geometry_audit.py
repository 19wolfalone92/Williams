"""Independent necessary-price/AO/line-side conditions and scale invariance.
Not author-semantic qualification. Test current geometry, never select by PnL.
"""
import argparse, json, pickle, hashlib, collections, math
from pathlib import Path
from decimal import Decimal as D
import numpy as np
from williams_market_geometry import angulation_evidence
from williams_wave_hierarchy import WaveBar

def sha(p):
 with p.open('rb') as f:return hashlib.file_digest(f,'sha256').hexdigest()
def bars_for(ind):
 return [WaveBar(int(t),*map(float,r)) for t,r in zip(ind.index.as_unit('ms').asi8,ind[['open','high','low','close','volume']].to_numpy())]
def check_geom(bars,lines,side):
 a=angulation_evidence(side,bars,*lines);out=[]
 for scale,time_scale in ((.001,1),(1000,1),(1,60),(.001,60),(1000,60)):
  b=[WaveBar((x.t-bars[0].t)*time_scale,x.o*scale,x.h*scale,x.l*scale,x.c*scale,x.v) for x in bars];g=angulation_evidence(side,b,*[[v*scale for v in x] for x in lines]);out.append(dict(price_scale=scale,time_scale=time_scale,valid=g['valid'],reason=g['reason'],score_delta=abs(g['score']-a['score']),match=g['valid']==a['valid'] and g['reason']==a['reason'] and math.isclose(g['score'],a['score'],rel_tol=1e-8,abs_tol=1e-10)))
 return a,out

def main():
 p=argparse.ArgumentParser();p.add_argument('--parent',type=Path,required=True);p.add_argument('--prepared',type=Path,required=True);p.add_argument('--out',type=Path,required=True);a=p.parse_args();prior=json.loads((a.parent/'evidence/R101_wm1_all340.json').read_text())['rows'];raw=pickle.loads((a.parent/'prepared/prepared.pkl').read_bytes());old=[];new=[];m=json.loads((a.prepared/'prepare.json').read_text())
 for s in raw['symbols']:
  ind=raw['data'][s]['h1_indicators'];bars=bars_for(ind);times={b.t:i for i,b in enumerate(bars)};lines=[ind[x+'_current'].to_numpy() for x in ('jaw','teeth','lips')]
  for r in prior:
   if r['symbol']!=s:continue
   i=times[r['bar_open_ms']];start=max(0,i-179);g,scale=check_geom(bars[start:i+1],[x[start:i+1] for x in lines],r['side']);old.append(dict(symbol=s,side=r['side'],bar_open_ms=r['bar_open_ms'],previous_classification=r['classification'],previous_geometry_reason=r['geometry']['reason'],current_geometry_reason=g['reason'],current_valid=g['valid'],original_match=g['valid']==r['geometry']['valid'] and g['reason']==r['geometry']['reason'],scales=scale))
 del raw
 for q in m['symbols']:
  s=q['symbol'];f=a.prepared/(s+'.pkl');assert sha(f)==q['prepared_sha256'];x=pickle.loads(f.read_bytes());ind=x['data']['h1_indicators'];bars=bars_for(ind);ms=ind.index.as_unit('ms').asi8;line=[ind[k+'_current'].to_numpy() for k in ('jaw','teeth','lips')];ao=ind['ao'].to_numpy();rr=[];counts=collections.Counter();signals={r['signal'].signal_id for rs in x['signals'].values() for r in rs if r['signal'].signal_type.value=='REVERSAL'}
  for i0 in np.flatnonzero((ms+3600000>=1730419200000)&(ms+3600000<1733011200000)):
   i=int(i0);b=bars[i];prev=bars[i-1];start=max(0,i-179)
   for side in ('LONG','SHORT'):
    counts[side+'_windows']+=1
    p=(D(str(b.l))<D(str(prev.l)) and 2*D(str(b.c))>D(str(b.h))+D(str(b.l))) if side=='LONG' else (D(str(b.h))>D(str(prev.h)) and 2*D(str(b.c))<D(str(b.h))+D(str(b.l)))
    momentum=ao[i]<ao[i-1] if side=='LONG' else ao[i]>ao[i-1]
    if not (p and momentum):continue
    counts[side+'_necessary_price_ao']+=1;mouth=[D(str(v[i])) for v in line];outside=D(str(b.h))<min(mouth) if side=='LONG' else D(str(b.l))>max(mouth)
    if not outside:counts[side+'_inside_or_wrong_side']+=1;continue
    counts[side+'_outside']+=1;g,scale=check_geom(bars[start:i+1],[v[start:i+1] for v in line],side);counts[side+'_engineering_geometry_valid']+=g['valid'];cid=f'{s}:1h:{"BUY" if side=="LONG" else "SELL"}:REVERSAL:{b.t}';observed=cid in signals;counts[side+'_observed_signal']+=observed
    rr.append(dict(bar_open_ms=b.t,known_at_ms=b.t+3600000,side=side,geometry_valid=g['valid'],geometry_reason=g['reason'],signal_observed=observed,scale_invariance=all(y['match'] for y in scale),scales=scale))
  new.append(dict(symbol=s,counts=dict(counts),rows=rr));print(s,dict(counts),flush=True);del x,ind,bars,line
 result=dict(scope='R101 340 re-examined numerical model; Nov2024 all 15 independent price/AO/side necessary candidates, engineering geometry and scale invariance; not exhaustive author semantics or all order-arm gates',prior=old,new=new);a.out.write_text(json.dumps(result,indent=2,default=lambda x:x.item()));print('prior',len(old),'same',sum(r['original_match'] for r in old),'scale invariant',sum(all(y['match'] for y in r['scales']) for r in old),'new',sum(len(r['rows']) for r in new),'scale invariant',sum(y['scale_invariance'] for r in new for y in r['rows']),flush=True)
if __name__=='__main__':main()
