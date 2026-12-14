"""Generate immutable comparison input from independent discrete enumeration."""
from pathlib import Path
import random,sys
from fractions import Fraction as F
sys.path.insert(0,str(Path(__file__).resolve().parents[2]/'tests'))
from test_r98_chronological_allocation import oracle
rng=random.Random(98);out=[]
for i in range(600):
    events=[]; available=0; n=0
    for j in range(7):
        if not available or rng.random()<.5:
            q=rng.randint(1,3);events.append(('ENTRY',f'e{n}',q,F(rng.randint(1,40),rng.choice([3,7,11]))));available+=q;n+=1
        else:
            q=rng.randint(1,available); detail=None
            if rng.random()<.35:detail={f'e{rng.randrange(n)}':q}
            events.append(('EXIT',f'x{j}',q,detail));available-=q
    expected=oracle(events)
    code=';'.join(','.join([kind,k,str(q),str(d) if kind=='ENTRY' else '-' if d is None else ':'.join(f'{a}={b}' for a,b in d.items())]) for kind,k,q,d in events)
    out.append(f'{i}\t{code}\t'+('INVALID' if expected is None else '\t'.join(map(str,expected))))
Path(__file__).with_name('chronologies.tsv').write_text('\n'.join(out)+'\n')
