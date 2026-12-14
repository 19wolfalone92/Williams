import json
from fractions import Fraction as F
import pytest
from test_futures_order_lifecycle import armed_runtime, isolate_source_for_legacy_transport_fixtures

@pytest.mark.parametrize('armed_runtime',['BUY','SELL'],indirect=True)
def test_exit_receipt_is_not_entry(armed_runtime):
    bot,ex,armed=armed_runtime
    ex.fill_entry(); assert bot._reconcile_pending()[0]['state']=='OPEN'
    owner=bot.engine.load_campaign(armed['campaign_id'])
    assert bot._exit_market(owner,'MANUAL_EXIT')['state']=='CLOSED'
    with bot.db.transaction():
        view=bot.db.r97_retained_commitment_view()
        exit_ids={r[0] for r in bot.db.conn.execute('SELECT client_id FROM exit_financial_state WHERE campaign_id=?',(owner.campaign_id,))}
        assert exit_ids
        assert not any(b.startswith('R97_ENTRY_EVIDENCE_UNPROVEN:'+cid+':') for b in view['blockers'] for cid in exit_ids),view
        assert view['terminal_retained']>0

@pytest.mark.parametrize('armed_runtime',['BUY','SELL'],indirect=True)
def test_closure_quantity_certificate_is_durable_and_late_conflict_invalidates(armed_runtime):
    bot,ex,armed=armed_runtime
    ex.fill_entry(); assert bot._reconcile_pending()[0]['state']=='OPEN'
    owner=bot.engine.load_campaign(armed['campaign_id']);bot.r96_financial_research=True
    assert bot._exit_market(owner,'MANUAL_EXIT')['state']=='CLOSED'
    with bot.db.transaction():
        rows=bot.db.conn.execute("SELECT payload_json FROM campaign_events WHERE campaign_id=? AND event='R99_CLOSURE_WITNESS'",(owner.campaign_id,)).fetchall()
        assert len(rows)==1
        cert=json.loads(rows[0][0]); assert cert['quantity_closed'] and cert['funding_status']=='UNVERIFIED'
        assert F(cert['entry_quantity'])==F(cert['exit_quantity'])>0
        assert cert['release_authorized'] is False
        assert bot.db.r99_closure_witness_status(owner.campaign_id)=='CURRENT_HISTORICAL_WITNESS'
        assert bot.db.r97_retained_commitment_view()['retained']>0
    # The original signed zero/terminal evidence must never be overwritten by
    # a late contradictory receipt. A stale historical certificate is not a grant.
    with bot.db.transaction():
        bot.db.log_campaign_event(owner.campaign_id,'RETIRED_ENTRY_RECEIPT_CONFLICT',order_id=armed['client_order_id'],reason='test conflicting observation',payload={'observed':{'executedQty':'999'}})
        assert bot.db.r99_closure_witness_status(owner.campaign_id)=='STALE_OR_CONTRADICTORY'
        assert json.loads(bot.db.conn.execute("SELECT payload_json FROM campaign_events WHERE campaign_id=? AND event='R99_CLOSURE_WITNESS'",(owner.campaign_id,)).fetchone()[0])==cert

@pytest.mark.parametrize('armed_runtime',['BUY','SELL'],indirect=True)
def test_exit_role_collision_not_silently_discarded(armed_runtime):
    bot,ex,armed=armed_runtime;ex.fill_entry();bot._reconcile_pending();owner=bot.engine.load_campaign(armed['campaign_id'])
    bot._exit_market(owner,'MANUAL_EXIT')
    with bot.db.transaction():
        cid=bot.db.conn.execute('SELECT client_id FROM exit_financial_state WHERE campaign_id=?',(owner.campaign_id,)).fetchone()[0]
        # Conflicting role evidence must remain visible, even though a valid
        # exit page exists. Do not silently drop it just because it is an exit.
        bot.db.log_campaign_event(owner.campaign_id,'ENTRY_FILL_OBSERVATION',order_id=cid,reason='test ambiguous ownership',payload={})
        v=bot.db.r97_retained_commitment_view()
        assert 'R99_EXIT_ENTRY_ROLE_UNPROVEN:'+owner.campaign_id+':'+cid in v['blockers']
        assert v['retained']>0

@pytest.mark.parametrize('armed_runtime',['BUY','SELL'],indirect=True)
def test_late_funding_receipt_invalidates_historical_witness(armed_runtime,monkeypatch):
    from test_r83_exit_financial import opened
    bot,ex,owner,_=opened(armed_runtime,monkeypatch,fee='0.123456789')
    bot.r96_financial_research=True;bot._exit_market(owner,'MANUAL_EXIT')
    with bot.db.transaction():
        cert=json.loads(bot.db.conn.execute("SELECT payload_json FROM campaign_events WHERE campaign_id=? AND event='R99_CLOSURE_WITNESS'",(owner.campaign_id,)).fetchone()[0])
        assert cert['quantity_closed'] and cert['funding_status']=='UNVERIFIED'
        assert F(cert['fees_by_asset']['USDT'])==F('0.423456789')
        assert F(cert['realized_pnl_before_fees'])==F('-1.25')
        aid=bot.db.conn.execute('SELECT account_id FROM entry_financial_state WHERE campaign_id=?',(owner.campaign_id,)).fetchone()[0]
    first,last=cert['sequence'][0][0],cert['sequence'][-1][0]
    event={'incomeType':'FUNDING_FEE','asset':'USDT','income':'-0.0123456789' if owner.side=='BUY' else '0.0123456789','symbol':owner.symbol,'time':(first+last)//2,'tranId':99999,'tradeId':''}
    # Receipt delivered after full closure, but its economic timestamp lies
    # inside the original position interval. Account posting remains exact;
    # no fabricated tranche or campaign attribution is made.
    bot.db.record_account_income_window(aid,first,last,[event])
    bot.db.record_account_income_window(aid,first,last,[event])
    with bot.db.transaction():
        rows=bot.db.conn.execute("SELECT payload_json FROM account_income_postings WHERE tran_id='99999'").fetchall()
        assert len(rows)==1 and F(json.loads(rows[0][0])['income'])==F(event['income'])
        assert bot.db.r99_closure_witness_status(owner.campaign_id)=='STALE_OR_CONTRADICTORY'
        assert bot.db.r97_retained_commitment_view()['retained']>0

@pytest.mark.parametrize('armed_runtime',['BUY','SELL'],indirect=True)
def test_closure_witness_keeps_research_fence_and_corrupt_evidence_is_unproven(armed_runtime):
    bot,ex,armed=armed_runtime;ex.fill_entry();bot._reconcile_pending();owner=bot.engine.load_campaign(armed['campaign_id'])
    bot.r96_financial_research=True;bot._exit_market(owner,'MANUAL_EXIT')
    with bot.db.transaction():
        assert bot.db.state_get('r96_incremental_research')=='BLOCK_NEW_RISK'
        row=bot.db.conn.execute("SELECT id,payload_json FROM campaign_events WHERE campaign_id=? AND event='R99_CLOSURE_WITNESS'",(owner.campaign_id,)).fetchone()
        cert=json.loads(row['payload_json']);cert['entry_quantity']='9999'
        bot.db.conn.execute('UPDATE campaign_events SET payload_json=? WHERE id=?',(json.dumps(cert,sort_keys=True),row['id']))
        assert bot.db.r99_closure_witness_status(owner.campaign_id)=='UNPROVEN'
        assert bot.db.r97_retained_commitment_view()['retained']>0
