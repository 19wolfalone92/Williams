"""The real pivot can precede confirmation by more than two bars (TC2 Fig 11.1D)."""
from types import SimpleNamespace
from decimal import Decimal
from dataclasses import replace
import pytest
from campaign_model import SignalSpec, SignalRole, SignalType
from research.williams_portfolio_engine import PortfolioSimulator, H1_MS

@pytest.mark.parametrize('side',['BUY','SELL'])
@pytest.mark.parametrize('case',['OLDER_TRUE_PIVOT','NO_OLD_PROOF','NO_NEW_PROOF','INVALID_NEW_PROOF'])
def test_reanchor_requires_proven_chronology(side,case):
    start=1_728_000_000_000;h=H1_MS;long=side=='BUY'
    def sig(t,p,trigger,stop):
        return SignalSpec.new(symbol='BTCUSDT',side=side,signal_type=SignalType.FRACTAL,role=SignalRole.ENTRY,timeframe='1h',signal_bar_time_ms=t,trigger_price=trigger,protective_reference=stop,setup_context={'fractal_center_time_ms':p})
    old=sig(start+5*h,start+3*h,110. if long else 90.,90. if long else 110.)
    new=sig(start+6*h,start+2*h,105. if long else 95.,95. if long else 105.)
    if case!='OLDER_TRUE_PIVOT':new=replace(new,setup_context={'fractal_center_time_ms':start+4*h})
    if case=='NO_OLD_PROOF':old=replace(old,setup_context={})
    if case=='NO_NEW_PROOF':new=replace(new,setup_context={})
    if case=='INVALID_NEW_PROOF':new=replace(new,setup_context={'fractal_center_time_ms':start+5*h})
    pending={'signal':old};campaign={'symbol':'BTCUSDT','pending':pending}
    # Deliberately no timeline/exchange. Ineligible proposals MUST return
    # before any reservation release, execution or historical price lookup.
    self=SimpleNamespace(specs={'BTCUSDT':{'tick':Decimal('.1')}})
    PortfolioSimulator._replace_pending_initial(self,campaign,{'signal':new,'known_at_ms':start+7*h},0)
    assert campaign['pending'] is pending
