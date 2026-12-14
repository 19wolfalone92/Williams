"""Pure proof helper for retained original commitments; never dispatches."""
from fractions import Fraction as F
CAP=F(3,500)

def excess(commitment,equity):return F(commitment)-CAP*F(equity)

def transition_bound(c,e,dc_upper,de_lower):
    """Tight sufficient bound on X after transition for independent bounds.
    None is not a finite certificate. No inferred fill/mark bound."""
    if dc_upper is None or de_lower is None:return None
    if F(c)<0 or F(e)<=0 or F(c)+F(dc_upper)<0 or F(e)+F(de_lower)<=0:return None
    return excess(c,e)+F(dc_upper)-CAP*F(de_lower)

def permits(c,e,dc_upper,de_lower):
    b=transition_bound(c,e,dc_upper,de_lower)
    return b is not None and b<=0 and excess(c,e)<=0
