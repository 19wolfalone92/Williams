"""Causal AO/AC from source OHLC, one rounding at the output boundary.

AO numerator = slow*sum_fast(H+L) - fast*sum_slow(H+L).
AC numerator = period*N[t] - sum(N[t-period+1:t+1]).
Never average already-rounded AO values to compute AC from source prices.
Inputs are the shortest decimal representations of received finite doubles;
this is not a claim of original exchange-string fidelity.
"""
from collections import deque
from decimal import Decimal, localcontext
from math import isfinite
from typing import NamedTuple

class Oscillators(NamedTuple):
    ao: list[float]
    signal: list[float]
    ac: list[float]

def source_oscillators(high, low, fast=5, slow=34, acceleration=5):
    fast, slow, acceleration = int(fast), int(slow), int(acceleration)
    if min(fast, slow, acceleration) <= 0:
        raise ValueError('oscillator periods must be positive')
    n = max(fast, slow)
    q = deque(); ns = deque(); sums = [Decimal(0), Decimal(0)]; counts = [0, 0]
    ao, signal, ac = [], [], []
    nan = float('nan')
    with localcontext() as ctx:
        ctx.prec = 80
        divisor = Decimal(2*fast*slow)
        for h,l in zip(high,low,strict=True):
            v = Decimal(str(h))+Decimal(str(l)) if isfinite(h) and isfinite(l) else None
            q.append(v)
            for i,p in enumerate((fast,slow)):
                if v is not None:
                    sums[i]+=v; counts[i]+=1
                if len(q)>p:
                    old=q[-p-1]
                    if old is not None:
                        sums[i]-=old; counts[i]-=1
            if len(q)>n: q.popleft()
            num = slow*sums[0]-fast*sums[1] if counts==[fast,slow] else None
            ao.append(float(num/divisor) if num is not None else nan)
            ns.append(num)
            if len(ns)>acceleration: ns.popleft()
            if len(ns)==acceleration and all(x is not None for x in ns):
                total=sum(ns,Decimal(0)); d=divisor*acceleration
                signal.append(float(total/d)); ac.append(float((acceleration*num-total)/d))
            else:
                signal.append(nan); ac.append(nan)
    return Oscillators(ao,signal,ac)

def bar_oscillators(bars):
    return source_oscillators((b.h for b in bars),(b.l for b in bars))
