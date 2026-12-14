"""Historical decimal midpoints must not create artificial TC2 reversal bars."""
from decimal import Decimal as D
import pandas as pd
import pytest
from strategy import calculate_indicators,canonical_indicator_config_from_env
from williams_signals import _tc2_reversal_bar_price_proof

CASES=[('LONG','1.16810','1.17430','1.16010','1.16720'),
       ('SHORT','75.4800','75.5900','75.4500','75.5200'),
       ('LONG','0.092010','0.092070','0.091030','0.091550'),
       ('SHORT','10.387','10.444','10.378','10.411')]

@pytest.mark.parametrize('side,o,h,l,c',CASES)
@pytest.mark.parametrize('offset',[-1,0,1])
def test_exact_decimal_half_proof(side,o,h,l,c,offset):
    step=D(1).scaleb(D(c).as_tuple().exponent);c=D(c)+step*offset
    assert (2*c-D(h)-D(l)).compare(D(0))==offset
    prior=(D(h)+D(l))/2
    rows=pd.DataFrame([dict(open=float(prior),high=float(prior),low=float(prior),close=float(prior)),
                      dict(open=float(o),high=float(h),low=float(l),close=float(c))])
    assert _tc2_reversal_bar_price_proof(rows,1,side)==(offset==(1 if side=='LONG' else -1))

@pytest.mark.parametrize('side,o,h,l,c',CASES)
def test_strategy_prefilter_rejects_exact_midpoint(side,o,h,l,c):
    o,h,l,c=map(float,(o,h,l,c));p=h*2 if side=='LONG' else l/2
    rows=pd.DataFrame([dict(open=p,high=p,low=p,close=p,volume=1.)]*180+[dict(open=o,high=h,low=l,close=c,volume=1.)],index=pd.date_range('2026-01-01',periods=181,freq='h',tz='UTC'))
    ind=calculate_indicators(rows,canonical_indicator_config_from_env({}))
    assert not bool(ind.iloc[-1]['bullish_reversal_bar' if side=='LONG' else 'bearish_reversal_bar'])
