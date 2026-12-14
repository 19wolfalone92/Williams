"""Independent exhaustive chronological allocation oracle; no release authority."""
from fractions import Fraction as F
from itertools import product
import random
import pytest
from futures_entry_financial import exit_allocation_comparison


def bounds(events):
    from futures_entry_financial import chronological_exit_bounds
    return chronological_exit_bounds(events)

def test_temporal_availability_changes_static_bound():
    ev=[('ENTRY','e1',1,9),('EXIT','x1',1,None),('ENTRY','e2',1,1)]
    assert exit_allocation_comparison([('e1',1,9),('e2',1,1)],1)['min_release']==1
    r=bounds(ev);assert r['min_remaining']==r['max_remaining']==1

def test_later_known_exit_reserves_attributed_lot():
    ev=[('ENTRY','e1',1,1),('ENTRY','e2',1,9),('EXIT','x1',1,None),('EXIT','x2',1,{'e1':1})]
    r=bounds(ev); assert r['min_release']==r['max_release']==10
    assert r['max_remaining']==0

def test_duplicate_and_invalid_chronology():
    ev=[('ENTRY','e1','0.3','2.1'),('EXIT','x1','0.1',None)]
    assert bounds(ev+ev)==bounds(ev)
    with pytest.raises(ValueError):bounds(ev+[('EXIT','x1','0.2',None)])
    with pytest.raises(ValueError):bounds([('EXIT','x1',1,None),('ENTRY','e1',1,1)])
    with pytest.raises(ValueError):bounds([('ENTRY','e1',1,1),('EXIT','x1',1,{'e2':1}),('ENTRY','e2',1,1)])
    with pytest.raises(ValueError):bounds([('ENTRY','e1',1,1),('EXIT','x1',1,{'e1':1}),('EXIT','x2',1,{'e1':1})])

def oracle(events):
    lots={}; states=[({},F(0))]
    for kind,key,q,detail in events:
        q=int(q)
        if kind=='ENTRY':
            lots[key]=(q,F(detail));states=[({**remaining,key:q},p) for remaining,p in states]
        else:
            new=[]
            for rem,p in states:
                keys=list(rem)
                for a in product(*(range(rem[k]+1) for k in keys)):
                    if sum(a)!=q or (detail is not None and any(a[i]!=detail.get(k,0) for i,k in enumerate(keys))):continue
                    released=sum((F(a[i])*lots[k][1]/lots[k][0] for i,k in enumerate(keys)),F(0))
                    new.append(({k:rem[k]-a[i] for i,k in enumerate(keys)},p+released))
            states=new
    if not states:return None
    costs=[p for _,p in states];return min(costs),max(costs)

def test_interleaved_heterogeneous_lots_vs_independent_exhaustion():
    rng=random.Random(98); feasible=0; invalid=0
    for _ in range(600):
        events=[]; available=0; n=0
        for i in range(7):
            if not available or rng.random()<.5:
                q=rng.randint(1,3);events.append(('ENTRY',f'e{n}',q,F(rng.randint(1,40),rng.choice([3,7,11]))));available+=q;n+=1
            else:
                q=rng.randint(1,available); detail=None
                if rng.random()<.35:detail={f'e{rng.randrange(n)}':q}
                events.append(('EXIT',f'x{i}',q,detail));available-=q
        expected=oracle(events)
        if expected is None:
            with pytest.raises(ValueError):bounds(events)
            invalid+=1
        else:
            r=bounds(events);assert (r['min_release'],r['max_release'])==expected
            assert r['min_remaining']==r['total']-expected[1]
            assert r['max_remaining']==r['total']-expected[0]
            assert 0<=r['min_remaining']<=r['max_remaining']<=r['total']
            feasible+=1
    print('independent chronology feasible',feasible,'infeasible',invalid)
