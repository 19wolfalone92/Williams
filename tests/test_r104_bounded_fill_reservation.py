from decimal import Decimal as D,localcontext
import random
from research.r104_bounded_fill_reservation import admit

BASE=dict(side='BUY',purpose='INITIAL',trigger=D('100'),original_stop=D('99'),adverse_fill_bound=D('101'),post_fill_equity_floor=D('5000'),existing_portfolio=D('20'),existing_tranches=(D('10'),D('10')),existing_campaign=D('0'),planned_commitment=D('9'),requested_quantity=D('10'),quantity_step=D('.001'))

def test_exact_bound_and_quantity_floor():
    v=admit(**BASE);assert v and v.quantity<BASE['requested_quantity'] and v.commitment<=D(10) and v.portfolio_headroom>=0
    assert v.commitment>=BASE['planned_commitment']
    assert admit(**(BASE|{'planned_commitment':D('10.00001')})) is None

def test_missing_or_unproven_floor_and_fill_fail_closed():
    for k in ('adverse_fill_bound','post_fill_equity_floor'):
        for v in (None,D('NaN'),D('Infinity'),D('0')):assert admit(**(BASE|{k:v})) is None
    assert admit(**(BASE|{'adverse_fill_bound':D(99)})) is None
    assert admit(**(BASE|{'existing_portfolio':D(31)})) is None
    assert admit(**(BASE|{'existing_tranches':(D(20),)})) is None
    assert admit(**(BASE|{'existing_tranches':None})) is None

def test_symmetric_monotonic_loss_and_budget_on_5000_seeded_scenarios():
    rng=random.Random(104);accepted=0
    with localcontext() as ctx:
        ctx.prec=80
        for i in range(5000):
            side='BUY' if i%2 else 'SELL';purpose='INITIAL' if i%3==0 else 'ADD_ON';e=D(rng.randrange(100,10001));trigger=D(rng.randrange(10,10000));dist=trigger*D(rng.randrange(1,100))/1000;gap=trigger*D(rng.randrange(0,200))/1000
            stop=trigger-dist if side=='BUY' else trigger+dist;bound=trigger+gap if side=='BUY' else trigger-gap
            existing=e*D(rng.randrange(0,550))/100000;campaign=D(0) if purpose=='INITIAL' else existing/2;planned=e*D(rng.randrange(1,180))/100000
            v=admit(side=side,purpose=purpose,trigger=trigger,original_stop=stop,adverse_fill_bound=bound,post_fill_equity_floor=e,existing_portfolio=existing,existing_campaign=campaign,existing_tranches=(existing/3,existing/3,existing-existing/3-existing/3) if existing else (),planned_commitment=planned,requested_quantity=D(1000),quantity_step=D('.001'))
            if v is None:continue
            accepted+=1
            for k in range(11):
                f=trigger+(bound-trigger)*D(k)/10;actual=v.quantity*(abs(f-stop)+D('.0035')*f)
                assert actual<=v.commitment and planned<=v.commitment
                assert existing+max(planned,actual)<=e*D('.006')
                assert campaign+max(planned,actual)<=e*D('.006')
                assert max(planned,actual)<=e*(D('.002') if purpose=='INITIAL' else D('.0025'))
            assert v.quantity%D('.001')==0
    assert accepted>1000
