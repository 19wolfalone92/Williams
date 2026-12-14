"""A later confirmation is not necessarily the newest eligible structural pivot."""
from decimal import Decimal
from types import SimpleNamespace
from dataclasses import replace
import pytest
from campaign_model import SignalSpec, SignalRole, SignalType
from research.williams_portfolio_engine import PortfolioSimulator, H1_MS

@pytest.mark.parametrize('side',['BUY','SELL'])
@pytest.mark.parametrize('case',['farther','older_pivot','missing_proof','future','wrong_semantics','invalid_stop','newer_pivot'])
def test_select_eligible_reanchor_before_ranking(side,case):
    start=1730419200000;h=H1_MS;long=side=='BUY';now=start+12*h
    def sig(t,p,trigger,stop):
        return SignalSpec.new(symbol='BTCUSDT',side=side,signal_type=SignalType.FRACTAL,role=SignalRole.ENTRY,timeframe='1h',signal_bar_time_ms=start+t*h,trigger_price=trigger,protective_reference=stop,setup_context={'fractal_center_time_ms':start+p*h})
    old=sig(3,1,110. if long else 90.,90. if long else 110.)
    good=sig(8,6,105. if long else 95.,95. if long else 105.)
    later=sig(9,7,106. if long else 94.,95. if long else 105.)
    expected=good
    if case=='farther':later=replace(later,trigger_price=111. if long else 89.)
    if case=='older_pivot':later=replace(later,setup_context={'fractal_center_time_ms':start})
    if case=='missing_proof':later=replace(later,setup_context={})
    if case=='future':later=replace(later,signal_bar_time_ms=now,setup_context={'fractal_center_time_ms':now-2*h})
    if case=='wrong_semantics':later=replace(later,execution_semantics='MARKET')
    if case=='invalid_stop':later=replace(later,protective_reference=112. if long else 88.)
    if case=='newer_pivot':expected=later
    calls=[]
    sim=SimpleNamespace(reversal_requests={},signal_records={},terminal_entry_signals=set(),specs={'BTCUSDT':{'tick':Decimal('.1')}},active={'BTCUSDT':{'symbol':'BTCUSDT','side':side,'status':'PENDING_INITIAL','pending':{'signal':old}}},_signal_status=lambda *a,**k:None,_replace_pending_initial=lambda campaign,item,index:calls.append(item['signal'].signal_id))
    items=[{'signal':s,'known_at_ms':now,'context':{}} for s in (later,good)]
    PortfolioSimulator._handle_signals(sim,'BTCUSDT',items,0,now)
    assert calls==[expected.signal_id]
