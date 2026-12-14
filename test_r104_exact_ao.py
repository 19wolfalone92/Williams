import pandas as pd
import numpy as np
import pytest
from decimal import Decimal as D
from strategy import exact_awesome_oscillator

def test_exact_ao_against_direct_rational():
    rng=np.random.default_rng(104);h=pd.Series(rng.integers(100,300,256)/1000);l=h-0.01
    for a,b in [(5,34),(3,7),(7,3),(3,3)]:
        got=exact_awesome_oscillator(h,l,a,b);x=[D(str(v))+D(str(w)) for v,w in zip(h,l)]
        for i in range(len(x)):
            if i+1<max(a,b):assert np.isnan(got[i]);continue
            exp=(b*sum(x[i-a+1:i+1])-a*sum(x[i-b+1:i+1]))/D(2*a*b)
            assert got[i]==float(exp)

def test_missing_window_recovery():
    h=pd.Series([1.0]*80);h[35]=np.nan;l=pd.Series([1.0]*80)
    x=exact_awesome_oscillator(h,l);assert x[34]==0 and x.iloc[35:69].isna().all() and x[69]==0

def test_invalid_period():
    with pytest.raises(ValueError):exact_awesome_oscillator(pd.Series([1.]),pd.Series([1.]),0,34)
