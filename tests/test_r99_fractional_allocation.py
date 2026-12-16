from pathlib import Path
from fractions import Fraction as F
import pytest
from futures_entry_financial import chronological_exit_bounds


def test_fractional_chronologies_against_independent_grid_oracle():
    valid=invalid=0
    path=Path(__file__).resolve().parents[1]/'tools/r99_allocation/fractional_chronologies.tsv'
    for line in path.read_text().splitlines():
        _,wire,low,high=line.split('\t');events=[]
        for item in wire.split(';'):
            kind,key,q,d=item.split(',');detail=F(d) if kind=='ENTRY' else None if d=='-' else {k:F(v) for k,v in (a.split('=') for a in d.split(':'))}
            events.append((kind,key,F(q),detail))
        if low=='INVALID':
            with pytest.raises(ValueError):chronological_exit_bounds(events)
            invalid+=1
        else:
            r=chronological_exit_bounds(events)
            assert (r['min_release'],r['max_release'])==(F(low),F(high))
            assert chronological_exit_bounds(events+events)==r
            assert r['min_remaining']==r['total']-F(high)
            valid+=1
    assert valid+invalid==360
    print('R99 rational chronology valid',valid,'invalid',invalid)
