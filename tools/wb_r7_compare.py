"""Compare raw and semantic observations; never treat empty trades as lifecycle parity."""
import argparse,json
from pathlib import Path
from decimal import Decimal as D
p=argparse.ArgumentParser();p.add_argument('--continuous',type=Path,required=True);p.add_argument('--restart',type=Path,required=True);p.add_argument('--out',type=Path,required=True);a=p.parse_args()
def read(root,phase,name):return json.loads((root/phase/name).read_text())
def first(x,y,path='$'):
 if type(x)!=type(y):return {'path':path,'a':x,'b':y}
 if isinstance(x,dict):
  for k in sorted(x.keys()|y.keys()):
   if k not in x or k not in y:return {'path':path+'.'+k,'a':x.get(k),'b':y.get(k),'missing':True}
   v=first(x[k],y[k],path+'.'+k)
   if v:return v
 elif isinstance(x,list):
  if len(x)!=len(y):return {'path':path+'.length','a':len(x),'b':len(y)}
  for i,(l,r) in enumerate(zip(x,y)):
   v=first(l,r,f'{path}[{i}]')
   if v:return v
 elif x!=y:return {'path':path,'a':x,'b':y}
 return None
result={'scope':'bounded raw state comparison; no source substitution, no historical exchange receipts','status':'NOT_QUALIFIED'}
try:
 c=json.loads((a.continuous/'summary.json').read_text());r=json.loads((a.restart/'summary.json').read_text());assert c['source_digests']==r['source_digests'];assert c['status']==r['status']=='BOUNDED_OBSERVATION_COMPLETE'
 x=read(a.continuous,'continuous','r7-TERMINAL_MARKET_OBSERVATION.json');y=read(a.restart,'resume','r7-TERMINAL_MARKET_OBSERVATION.json')
 result['first_raw_difference']=first(x,y)
 result['first_peer_difference']=first(x['peer'],y['peer'])
 result['first_runtime_state_difference']=first(x['states'],y['states'])
 result['first_scanner_difference']=first(x['scanner'],y['scanner'])
 result['peer_restart']=r.get('peer_restart');result['trades']=[sum(len(t) for t in z['peer']['trades'].values()) for z in [x,y]]
 result['positions']=[len(z['peer']['positions']) for z in [x,y]]
 result['status']='BOUNDED_RAW_MATCH_NOT_FULL_LIFECYCLE' if all(result[k] is None for k in ('first_peer_difference','first_runtime_state_difference','first_scanner_difference')) else 'BOUNDED_DIVERGENCE'
except Exception as e:result['first_failure']=type(e).__name__+': '+str(e)
a.out.parent.mkdir(parents=True,exist_ok=True);a.out.write_text(json.dumps(result,indent=2)+'\n');print(result)
if result['status']!='BOUNDED_RAW_MATCH_NOT_FULL_LIFECYCLE':raise SystemExit(1)
