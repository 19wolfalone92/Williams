"""Research-only real runtime and SQLite ownership scope. No exchange IO."""
from fractions import Fraction as F
import json
import pytest
from test_futures_order_lifecycle import armed_runtime, isolate_source_for_legacy_transport_fixtures

@pytest.mark.parametrize('armed_runtime',['BUY','SELL'],indirect=True)
def test_terminal_campaign_evidence_remains_visible(armed_runtime):
    bot,exchange,armed=armed_runtime
    exchange.fill_entry(); assert bot._reconcile_pending()[0]['state']=='OPEN'
    owner=bot.engine.load_campaign(armed['campaign_id'])
    with bot.db.transaction(): before=bot.db.r97_retained_commitment_view()
    assert before['known']>0
    assert bot._exit_market(owner,'MANUAL_EXIT')['state']=='CLOSED'
    with bot.db.transaction(): after=bot.db.r97_retained_commitment_view()
    # No approved cross-tranche/retired release certificate yet. This is a
    # conservative retained research envelope, not actual open-position risk.
    assert after['known']==before['known']
    assert after['retained']>=before['known']
    assert 'R98_TERMINAL_RELEASE_UNQUALIFIED:'+owner.campaign_id in after['blockers']
    assert after['terminal_retained']==before['known']

@pytest.mark.parametrize('armed_runtime',['BUY','SELL'],indirect=True)
def test_durable_outbox_before_pointer_is_not_lost(armed_runtime):
    bot,exchange,armed=armed_runtime
    owner=bot.engine.load_campaign(armed['campaign_id'])
    # Simulate incomplete local snapshot, not an actual normal state transition.
    with bot.db.transaction():
        bot.db.state_delete('entry_client_order_id:'+owner.symbol)
        bot.db.conn.execute('UPDATE campaigns SET pending_risk_quote=0 WHERE campaign_id=?',(owner.campaign_id,))
        view=bot.db.r97_retained_commitment_view()
    assert view['known']>0
    assert len(view['orders'])==1
    assert view['orders'][0]['pending']>0
    assert view['blockers']

@pytest.mark.parametrize('armed_runtime',['BUY','SELL'],indirect=True)
def test_missing_campaign_owner_is_reported_not_silently_zero(armed_runtime):
    bot,exchange,armed=armed_runtime
    owner=bot.engine.load_campaign(armed['campaign_id'])
    with bot.db.transaction():
        bot.db.conn.execute('DELETE FROM campaigns WHERE campaign_id=?',(owner.campaign_id,))
        view=bot.db.r97_retained_commitment_view()
    assert any(x.startswith('R98_ORPHAN_PLAN:') for x in view['blockers'])
    assert view['orphan_plan_budget']>0
    assert view['retained']>=view['orphan_plan_budget']

@pytest.mark.parametrize('armed_runtime',['BUY','SELL'],indirect=True)
def test_retired_zero_late_fill_preserves_potential_commitment(armed_runtime):
    from test_r84_account_retirement import due
    bot,ex,armed=armed_runtime;bot.cancel_pending_entries();bot._reconcile_pending()
    with bot.db.transaction(): clean=bot.db.r97_retained_commitment_view()
    assert clean['retained']==0
    ex.fill_entry();due(bot.db,'ENTRY')
    mutations=sum(m in ('POST','DELETE') for m,_,_ in ex.calls)
    assert bot.poll_retired_financial_receipts()['reason']
    with bot.db.transaction(): result=bot.db.r97_retained_commitment_view()
    assert result['retained']>0
    assert any('RETIRED' in b or 'CONFLICT' in b for b in result['blockers'])
    assert result['orders'][0]['filled']>0
    assert sum(m in ('POST','DELETE') for m,_,_ in ex.calls)==mutations
