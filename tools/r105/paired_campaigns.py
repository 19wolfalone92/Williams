"""Read frozen evidence only, compare identity-linked realized campaigns; no replay."""
import collections, hashlib, json, sys, tempfile, zipfile, shutil
from decimal import Decimal as D
from pathlib import Path

def events(p):
 with zipfile.ZipFile(p) as z:
  m=json.loads(z.read('metadata.json'));h=hashlib.sha256();decoder=json.JSONDecoder(parse_float=D);n=0
  with z.open('digest.bin') as f:
   for line in f:
    h.update(line)
    if not line.startswith(b'{'):n+=1;continue
    remaining=line.decode().strip()
    while remaining:
     r,end=decoder.raw_decode(remaining);remaining=remaining[end:].strip()
     if remaining.startswith('\\n'):remaining=remaining[2:].lstrip()
     yield r
  assert n==210240==m['cursor'] and h.hexdigest()==m['digest']

def group(cs):
 p=[c['net_pnl'] for c in cs];profit=sum((v for v in p if v>0),D(0));loss=-sum((v for v in p if v<0),D(0))
 return dict(n=len(cs),losses=sum(v<0 for v in p),net=sum(p,D(0)),pf=profit/loss if loss else None,gross=sum((c['gross_pnl'] for c in cs),D(0)),fees=sum((c['fees'] for c in cs),D(0)),funding=sum((c['funding'] for c in cs),D(0)),mfe1_loss=sum(c['net_pnl']<0 and c['MFE_R_lower']>=1 for c in cs))

def compare(f,a):
 ids=f.keys()&a.keys();same_entry=[i for i in ids if f[i]['entry_time_ms']==a[i]['entry_time_ms'] and f[i]['entry_price']==a[i]['entry_price']];out={}
 for name,subset in [('matched',ids),('same_entry',same_entry)]:
  pairs=[(f[i],a[i]) for i in subset];delta=[y['net_pnl']-x['net_pnl'] for x,y in pairs]
  out[name]=dict(n=len(pairs),improved=sum(v>0 for v in delta),worsened=sum(v<0 for v in delta),same=sum(v==0 for v in delta),delta=sum(delta,D(0)),loss_to_profit=sum(x['net_pnl']<0<y['net_pnl'] for x,y in pairs),profit_to_loss=sum(y['net_pnl']<0<x['net_pnl'] for x,y in pairs),longer=sum(y['exit_time_ms']-y['entry_time_ms']>x['exit_time_ms']-x['entry_time_ms'] for x,y in pairs),shorter=sum(y['exit_time_ms']-y['entry_time_ms']<x['exit_time_ms']-x['entry_time_ms'] for x,y in pairs),mae_increased=sum(y['MAE_R_lower']>x['MAE_R_lower'] for x,y in pairs))
 out['fixed_only']=group([f[i] for i in f.keys()-a.keys()]);out['adaptive_only']=group([a[i] for i in a.keys()-f.keys()]);return out

def run(root,au,out):
 with tempfile.TemporaryDirectory() as d:
  temp=Path(d)/'au.zip'
  with zipfile.ZipFile(au) as z,z.open('checkpoint.zip') as f,temp.open('wb') as t:shutil.copyfileobj(f,t)
  allc={};result={'scope':'realized closed modeled campaigns, identity-matched descriptive not isolated STOP causal effect; adaptive U has 4 terminal open positions, realized sum not final equity'}
  for name,p in [('Fixed_T',root/'r16/checkpoint.zip'),('Fixed_U',root/'fu/checkpoint.zip'),('Adaptive_T',root/'at/checkpoint.zip'),('Adaptive_U',temp)]:
   cs={};stops=collections.Counter();kinds=collections.Counter()
   for e in events(p):
    kinds[e.get('event','NON_EVENT_RECORD')]+=1
    if 'initial_wise_man' in e and 'MFE_R_lower' in e:
     assert e['campaign_id'] not in cs;cs[e['campaign_id']]=e
   allc[name]=cs;by=collections.defaultdict(list)
   for c in cs.values():
    state=json.loads(c['entry_h1_alligator'])['state'];by[(c['initial_wise_man'],state,c['market_regime'])].append(c)
   result[name]={'total':group(list(cs.values())),'event_counts':dict(kinds),'by_signal_alligator_regime':{'|'.join(k):group(v) for k,v in sorted(by.items())}}
   print(name,len(cs),flush=True)
  for x in ('U','T'):result['paired_'+x]=compare(allc['Fixed_'+x],allc['Adaptive_'+x])
 out.write_text(json.dumps(result,default=str,indent=2));print(json.dumps({k:v for k,v in result.items() if k.startswith('paired')},default=str,indent=2))
if __name__=='__main__':run(Path(sys.argv[1]),Path(sys.argv[2]),Path(sys.argv[3]))
