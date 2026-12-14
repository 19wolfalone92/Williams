"""Independent exact-decimal census of WM2/WM3/TC2 extraction, not order authority.
WM1 engineering geometry remains out of scope; no new author semantics.
"""
import sys,pickle,json,hashlib,collections,bisect
from decimal import Decimal as D, localcontext
from pathlib import Path
p=Path(sys.argv[1]);assert hashlib.sha256(p.read_bytes()).hexdigest()==sys.argv[2];common=pickle.loads(p.read_bytes());out=Path(sys.argv[3]);H=3600000
rows=[];summary={}
for sym in common['symbols']:
 df=common['data'][sym]['h1'];times=list(map(int,df.index.as_unit('ms').asi8));a={k:[D(str(v)) for v in df[k]] for k in ('open','high','low','close')};n=len(times);tick=D(str(common['specs'][sym]['tick']));med=[(x+y)/2 for x,y in zip(a['high'],a['low'])];psum=[D(0)]
 for x in med:psum.append(psum[-1]+x)
 ao=[None]*33+[34*(psum[i+1]-psum[i-4])-5*(psum[i+1]-psum[i-33]) for i in range(33,n)]
 with localcontext() as ctx:
  ctx.prec=50;teeth=[None]*n;teeth[7]=sum(med[:8])/8
  for i in range(8,n):teeth[i]=(7*teeth[i-1]+med[i])/8
 for long in (True,False):
  side='BUY' if long else 'SELL';sign=1 if long else -1;edge=a['high' if long else 'low'];other=a['low' if long else 'high'];rise=[False]*n
  for i in range(34,n):rise[i]=sign*(ao[i]-ao[i-1])>0
  both=[r and sign*(c-o)>0 for r,c,o in zip(rise,a['close'],a['open'])]
  def thirds(v):return [i for i in range(3,n) if all(v[i-2:i+1]) and not v[i-3]]
  third_ao=thirds(rise);third_both=thirds(both)
  # Independent confirmation-centric enumeration of possible pivots. A
  # first confirmation is never revoked by a future right-hand bar.
  confirmed={};collisions=[]
  for center in range(2,n-2):
   v=edge[center]
   if edge[center+1]==v:continue
   strict=0;group=center;j=center-1
   while j>=0 and strict<2:
    if edge[j]==v:group=j;strict=0
    elif sign*(v-edge[j])>0:strict+=1
    else:break
    j-=1
   if strict!=2:continue
   strict=0
   for j in range(center+1,n):
    if edge[j]==v:continue
    if sign*(v-edge[j])<=0:break
    strict+=1
    if strict==2:
     if j in confirmed:collisions.append([j,confirmed[j][0],center])
     confirmed[j]=(center,group);break
  confirms=sorted(confirmed)
  def ident(typ,i):return f'{sym}:1h:{side}:{typ}:{times[i]}'
  def grid(x):return x>0 and x%tick==0
  def valid_price(i,end,stop_required):
   tr=edge[i]+sign*tick;st=other[i]-sign*tick
   if not grid(edge[i]) or not grid(other[i]):return False
   if sign*(a['close'][end]-tr)>=0 or any(sign*(x-tr)>=0 for x in edge[i+1:end+1]):return False
   return not stop_required or (sign*(a['close'][end]-st)>0 and all(sign*(x-st)>0 for x in other[i+1:end+1]))
  for k,t in enumerate(common['timeline']):
   if t%H:continue
   end=bisect.bisect_right(times,int(t)-H)-1;start=end-179
   expected={}
   for typ,indices,age,protect in [('SUPER_AO',third_ao,179,True),('THREE_GREEN_BARS',third_both,3,False)]:
    j=bisect.bisect_right(indices,end)-1
    if j>=0:
     i=indices[j]
     # WM2's local proof needs the preceding 3 AO pairs within window.
     if i>=max(start+(3 if typ=='SUPER_AO' else 0),end-age) and valid_price(i,end,protect):expected[typ]=ident(typ,i)
   z=bisect.bisect_right(confirms,end)-1
   for i in reversed(confirms[:z+1]):
    if i<start:break
    center,group=confirmed[i]
    if group<start or center<start:continue
    tr=edge[center]+sign*tick;stext=(min if long else max)(other[max(start,min(group,i-4)):i+1])
    if not grid(edge[center]) or not grid(stext) or sign*(tr-teeth[end-5])<=0 or sign*(tr-a['close'][end])<=0:continue
    if any(sign*(x-tr)>=0 for x in edge[i:end+1]):continue
    expected['FRACTAL']=ident('FRACTAL',i);break
   actual={str(x['signal'].signal_id) for x in common['signals_by_index'][sym].get(k,[]) if x['signal'].side==side and str(x['signal'].signal_id).split(':')[3] in ('SUPER_AO','THREE_GREEN_BARS','FRACTAL')}
   exp=set(expected.values());rows.append(dict(symbol=sym,side=side,asof=int(t),expected=sorted(exp),actual=sorted(actual),missing=sorted(exp-actual),unexpected=sorted(actual-exp)))
  summary[f'{sym}:{side}']={'confirm_collision_total_full_history':len(collisions)}
c=collections.Counter();unique_e=set();unique_a=set()
for row in rows:
 exp=set(row['expected']);act=set(row['actual']);unique_e|=exp;unique_a|=act;c.update({'TP':len(exp&act),'FP':len(act-exp),'FN':len(exp-act)})
for typ in ('SUPER_AO','THREE_GREEN_BARS','FRACTAL'):
 e={x for x in unique_e if x.split(':')[3]==typ};a={x for x in unique_a if x.split(':')[3]==typ};summary[typ]={'reference_unique':len(e),'actual_unique':len(a),'TP':len(e&a),'FP':len(a-e),'FN':len(e-a),'missing':sorted(e-a),'unexpected':sorted(a-e)}
res={'scope':'Project detector contract on closed historical 180-row windows; exact decimal AO/Teeth, independent OHLC enumeration; WM1 author geometry excluded. Disagreements require separate root-cause review.', 'direction_windows':len(rows),'counts_occurrences':dict(c),'precision':c['TP']/(c['TP']+c['FP']),'recall':c['TP']/(c['TP']+c['FN']),'window_disagreements':sum(bool(x['missing'] or x['unexpected']) for x in rows),'summary':summary,'rows':rows};out.write_text(json.dumps(res,indent=2));print({k:v for k,v in res.items() if k!='rows'})
