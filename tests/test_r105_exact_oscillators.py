import json, math, random
from fractions import Fraction as F
from pathlib import Path
import pytest
from williams_exact_oscillators import source_oscillators

def oracle(high, low):
    m=[(F(str(h))+F(str(l)))/2 if math.isfinite(h) and math.isfinite(l) else None for h,l in zip(high,low)]
    ao=[None if i<33 or None in m[i-33:i+1] else sum(m[i-4:i+1])/5-sum(m[i-33:i+1])/34 for i in range(len(m))]
    ac=[None if i<37 or None in ao[i-4:i+1] else ao[i]-sum(ao[i-4:i+1])/5 for i in range(len(m))]
    return ao,ac

@pytest.mark.parametrize('kind',['linear','random','gap','flat','mirror'])
def test_source_against_fraction(kind):
    rng=random.Random(105);h=[round(100+rng.random()*5,8) for _ in range(250)]
    if kind=='linear':h=[100+i*.125 for i in range(250)]
    if kind=='flat':h=[100.1]*250
    l=[round(x-.125,8) for x in h]
    if kind=='gap':h[100]=float('nan')
    if kind=='mirror':h,l=[-x for x in l],[-x for x in h]
    a,c=oracle(h,l);p=source_oscillators(h,l)
    for observed,expected in [(p.ao,a),(p.ac,c)]:
        assert all(math.isnan(x) if y is None else x==float(y) for x,y in zip(observed,expected))
    if kind=='linear':assert set(p.ac[37:])=={0.0}
    if kind=='gap':assert math.isnan(p.ac[137]) and math.isfinite(p.ac[138])
    prefix=source_oscillators(h[:150],l[:150]);assert all(x==y or math.isnan(x) and math.isnan(y) for x,y in zip(prefix.ac,p.ac))

def test_lengths():
    with pytest.raises(ValueError):source_oscillators([1.,2.],[1.])
    with pytest.raises(ValueError):source_oscillators([1.],[1.],fast=0)

def test_old_fixture_unique_exact_peak():
    path=Path(__file__).parents[1]/'app/src/test/resources/williams_wave_contract.json'
    for case in json.loads(path.read_text())['cases']:
        h=[r[2] for r in case['bars']];l=[r[3] for r in case['bars']];a,_=oracle(h,l)
        sign=-1 if case['name']=='synthetic_long' else 1
        assert sign*a[143]>sign*a[144] and sign*a[143]>sign*a[145]
        from williams_wave_hierarchy import WaveBar,build_wave_hierarchy
        report=build_wave_hierarchy({'1h':[WaveBar(*r) for r in case['bars']]},case['as_of'])
        w4=next(s for s in report.scenarios if s.label=='W4')
        assert w4.status=='INVALIDATED' and w4.w4_zero=='MINIMUM_ONLY'
        assert w4.third_momentum['global_peak_indexes']==[143]
        assert w4.third_momentum['status']=='GLOBAL_PEAK_OUTSIDE_W3_PRICE_LAG_WINDOW'
        assert w4.third_momentum['can_place_orders'] is False
