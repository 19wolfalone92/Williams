from fractions import Fraction as F
import random
from tools.r105.risk_invariant import excess,transition_bound,permits

def test_any_negative_equity_shock_at_boundary_violates_continuous_cap():
    for e in (F(1),F(5000),F(1000000)):
        c=e*F(3,500)
        for shock in (e/10**12,e/10,e/2):
            assert excess(c,e)==0 and excess(c,e-shock)>0

def test_missing_bounds_fail_closed():
    assert not permits(10,5000,None,0)
    assert not permits(10,5000,0,None)
    assert not permits(10,5000,0,-5000)

def test_tight_rectangle_upper_bound_and_no_hidden_tolerance():
    rng=random.Random(105)
    for _ in range(5000):
        c=F(rng.randrange(0,30));e=F(5000);dc=F(rng.randrange(0,500),100);de=-F(rng.randrange(0,100000),100)
        bound=transition_bound(c,e,dc,de)
        assert bound==excess(c+dc,e+de)
        for alpha,beta in ((0,0),(1,1),(F(1,2),F(1,3))):
            assert excess(c+dc*alpha,e+de*beta)<=bound
        assert permits(c,e,dc,de)==(bound<=0)
