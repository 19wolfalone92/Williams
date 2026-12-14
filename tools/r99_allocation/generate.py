"""Independent discrete enumeration on a common rational quantity grid.
No runtime code imported, no assumptions about fees or funding allocation.
"""
from fractions import Fraction as F
from itertools import product
import random,pathlib

def oracle(events):
    lots={};states=[({},F(0))]
    for kind,key,units,detail in events:
        if kind=='ENTRY':
            lots[key]=(units,F(detail));states=[({**remaining,key:units},p) for remaining,p in states]
        else:
            next_states=[]
            for rem,p in states:
                keys=list(rem)
                for a in product(*(range(rem[k]+1) for k in keys)):
                    if sum(a)!=units or (detail is not None and (set(detail)-set(keys) or any(a[i]!=detail.get(k,0) for i,k in enumerate(keys)))):continue
                    released=sum((F(a[i])*lots[k][1]/lots[k][0] for i,k in enumerate(keys)),F(0))
                    next_states.append(({k:rem[k]-a[i] for i,k in enumerate(keys)},p+released))
            states=next_states
    if not states:return None
    costs=[p for _,p in states];return min(costs),max(costs)

def generate():
    rng=random.Random(99);valid=invalid=0;rows=[]
    for idx in range(360):
        events=[];available=0;n=0;step=F(1,rng.choice([7,100,1000,100000000]))
        for i in range(7):
            if not available or rng.random()<.48:
                units=rng.randint(1,3);events.append(('ENTRY',f'e{n}',units,F(rng.randint(1,40),rng.choice([3,7,11,100000000]))));available+=units;n+=1
            else:
                units=rng.randint(1,available);detail=None
                if rng.random()<.35:detail={f'e{rng.randrange(n)}':units}
                events.append(('EXIT',f'x{i}',units,detail));available-=units
        expected=oracle(events)
        wire=[]
        for kind,key,q,d in events:
            x=str(d) if kind=='ENTRY' else '-' if d is None else ':'.join(f'{k}={v*step}' for k,v in sorted(d.items()))
            wire.append(f'{kind},{key},{q*step},{x}')
        fields=[str(idx),';'.join(wire)]
        if expected is None:fields+=['INVALID','INVALID'];invalid+=1
        else:fields+=list(map(str,expected));valid+=1
        rows.append('\t'.join(fields))
    out=pathlib.Path(__file__).with_name('fractional_chronologies.tsv');out.write_text('\n'.join(rows)+'\n')
    print('valid',valid,'invalid',invalid)
if __name__=='__main__':generate()
