"""Research-only sufficient admission condition for a *proven bounded* STOP fill.

Never substitutes current STOP risk for prior commitments. An unbounded
STOP_MARKET gap or unverified post-fill equity floor has no admissible proof.
No live order, risk-policy, or exchange adapter is modified by this module.
"""
from dataclasses import dataclass
from decimal import Decimal as D, ROUND_FLOOR, localcontext

PORTFOLIO_CAP=D('0.006');CAMPAIGN_CAP=D('0.006');TRANCHE_CAP=D('0.0025');INITIAL_CAP=D('0.002');COST=D('0.0035')

@dataclass(frozen=True)
class BoundedAdmission:
    quantity:D
    commitment:D
    worst_loss:D
    post_fill_equity_floor:D
    portfolio_headroom:D


def admit(*, side, purpose, trigger, original_stop, adverse_fill_bound,
          post_fill_equity_floor, existing_portfolio, existing_campaign, existing_tranches,
          planned_commitment, requested_quantity, quantity_step):
    """None = cannot prove admission. All inputs are exact Decimals.

    Equity floor includes the complete possible post-fill fee/mark shock.
    Existing commitments exclude this new order; original reservations are
    never released speculatively. The adverse price bound must be externally
    guaranteed, not merely a historical percentile or stop trigger.
    """
    vals=(trigger,original_stop,adverse_fill_bound,post_fill_equity_floor,
          existing_portfolio,existing_campaign,planned_commitment,requested_quantity,quantity_step)
    if side not in ('BUY','SELL') or purpose not in ('INITIAL','ADD_ON') or any(not isinstance(x,D) or not x.is_finite() for x in vals):return None
    if min(trigger,original_stop,adverse_fill_bound,post_fill_equity_floor,planned_commitment,requested_quantity,quantity_step)<=0:return None
    if not D(0)<=existing_campaign<=existing_portfolio:return None
    if not isinstance(existing_tranches,(tuple,list)) or any(not isinstance(x,D) or not x.is_finite() or x<=0 for x in existing_tranches):return None
    if purpose=='INITIAL' and existing_campaign!=0:return None
    if side=='BUY' and not original_stop<trigger<=adverse_fill_bound:return None
    if side=='SELL' and not adverse_fill_bound<=trigger<original_stop:return None
    with localcontext() as ctx:
        ctx.prec=80
        e=post_fill_equity_floor
        if sum(existing_tranches,D(0))!=existing_portfolio or any(x>e*TRANCHE_CAP for x in existing_tranches):return None
        unit=abs(adverse_fill_bound-original_stop)+COST*adverse_fill_bound
        capacity=min(e*PORTFOLIO_CAP-existing_portfolio,e*CAMPAIGN_CAP-existing_campaign,e*(INITIAL_CAP if purpose=='INITIAL' else TRANCHE_CAP))
        if capacity<planned_commitment or unit<=0:return None
        q=(min(requested_quantity,capacity/unit)/quantity_step).to_integral_value(rounding=ROUND_FLOOR)*quantity_step
        if q<=0:return None
        worst=q*unit;reserve=max(planned_commitment,worst)
        if reserve>capacity:return None
        return BoundedAdmission(q,reserve,worst,e,e*PORTFOLIO_CAP-existing_portfolio-reserve)
