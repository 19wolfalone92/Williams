"""Existing SQLite journal and signed mock runtime; no income allocation policy."""
import json
from fractions import Fraction as F
import pytest
from test_futures_order_lifecycle import armed_runtime, isolate_source_for_legacy_transport_fixtures
from db import Database

@pytest.mark.parametrize('armed_runtime',['BUY','SELL'],indirect=True)
def test_reconciliation_separates_funding_economic_time_and_release(armed_runtime):
    bot,ex,armed=armed_runtime;ex.fill_entry();assert bot._reconcile_pending()[0]['state']=='OPEN'
    owner=bot.engine.load_campaign(armed['campaign_id']);cid=owner.campaign_id
    entry=bot.db.conn.execute('SELECT account_id,proof_json FROM entry_financial_state WHERE campaign_id=?',(cid,)).fetchone()
    t0=int(json.loads(entry['proof_json'])['trades'][0]['time']);t1=1700000000101
    q=F(json.loads(entry['proof_json'])['totals']['quantity'])
    def posting(n,ts,symbol=owner.symbol,amount='-0.1234567890123456789'):
        return {'incomeType':'FUNDING_FEE','asset':'USDT','income':amount,'symbol':symbol,'time':ts,'tranId':n,'tradeId':''}
    rows=[posting(1,t0-1),posting(2,t0),posting(3,t0+1),posting(4,t1),posting(5,t1+1),posting(6,t0+2,''),posting(7,t0+2,'ETHUSDT')]
    bot.db.record_account_income_window(entry['account_id'],t0-1,t1+1,list(reversed(rows)))
    bot.db.record_account_income_window(entry['account_id'],t0-1,t1+1,rows)
    bot.r96_financial_research=True;assert bot._exit_market(owner,'MANUAL_EXIT')['state']=='CLOSED'
    with bot.db.transaction():
        cert=json.loads(bot.db.conn.execute("SELECT payload_json FROM campaign_events WHERE campaign_id=? AND event='R100_RECONCILIATION_CERTIFICATE'",(cid,)).fetchone()[0])
        assert cert['exposure_closed'] and cert['signed_fill_arithmetic']=='PROVEN'
        assert cert['financial_event_completeness']=='UNVERIFIED' and not cert['release_authorized']
        assert F(cert['quantity_by_role']['ENTRY'])==F(cert['quantity_by_role']['EXIT'])==q
        assert cert['funding_observed_window_covered']
        got={i['transaction_id']:i for i in cert['funding_candidates']}
        assert set(got)==set(map(str,range(1,7)))
        assert [got[str(n)]['classification'] for n in range(1,7)]==['OUTSIDE_PROVEN_POSITION','EXECUTION_TIME_TIE_UNRESOLVED','OPEN_POSITION_CANDIDATE','EXECUTION_TIME_TIE_UNRESOLVED','OUTSIDE_PROVEN_POSITION','SYMBOL_UNATTRIBUTED']
        assert F(got['3']['position_qty_before'])==q and all(i['campaign_attribution']=='UNPROVEN' for i in got.values())
        assert F(cert['funding_candidate_sum_by_asset']['USDT'])==F(rows[2]['income'])
        assert bot.db.r100_reconciliation_certificate_status(cid)=='CURRENT_HISTORICAL_CERTIFICATE_NO_RELEASE'
        assert bot.db.r99_closure_witness_status(cid)=='CURRENT_HISTORICAL_WITNESS'
        assert bot.db.r97_retained_commitment_view()['retained']>0
    path=bot.db.conn.execute('PRAGMA database_list').fetchone()['file'];other=Database(path)
    try:
        with other.transaction():assert other.r100_reconciliation_certificate_status(cid)=='CURRENT_HISTORICAL_CERTIFICATE_NO_RELEASE'
        other.record_account_income_window(entry['account_id'],t0-1,t1+1,rows+[posting(8,t0+3)])
        with other.transaction():
            assert other.r100_reconciliation_certificate_status(cid)=='STALE_OR_CONTRADICTORY'
            assert json.loads(other.conn.execute("SELECT payload_json FROM campaign_events WHERE campaign_id=? AND event='R100_RECONCILIATION_CERTIFICATE'",(cid,)).fetchone()[0])==cert
            assert other.r97_retained_commitment_view()['retained']>0
    finally:other.conn.close()

@pytest.mark.parametrize('armed_runtime',['BUY','SELL'],indirect=True)
def test_certificate_corruption_and_missing_income_window_fail_closed(armed_runtime):
    bot,ex,armed=armed_runtime;ex.fill_entry();bot._reconcile_pending();owner=bot.engine.load_campaign(armed['campaign_id'])
    bot.r96_financial_research=True;bot._exit_market(owner,'MANUAL_EXIT')
    with bot.db.transaction():
        row=bot.db.conn.execute("SELECT id,payload_json FROM campaign_events WHERE campaign_id=? AND event='R100_RECONCILIATION_CERTIFICATE'",(owner.campaign_id,)).fetchone()
        cert=json.loads(row['payload_json']);assert not cert['funding_observed_window_covered']
        assert 'CAMPAIGN_INCOME_WINDOW_COVERAGE_UNPROVEN' in cert['blockers'] and not cert['release_authorized']
        cert['funding_final_attribution']='PROVEN'
        bot.db.conn.execute('UPDATE campaign_events SET payload_json=? WHERE id=?',(json.dumps(cert,sort_keys=True),row['id']))
        assert bot.db.r100_reconciliation_certificate_status(owner.campaign_id)=='UNPROVEN'
        assert bot.db.r97_retained_commitment_view()['retained']>0

@pytest.mark.parametrize('armed_runtime',[{'side':'BUY','course_units':5},{'side':'SELL','course_units':5}],indirect=True)
def test_partial_exit_changes_economic_quantity_before_funding(armed_runtime):
    bot,ex,armed=armed_runtime;ex.fill_entry();bot._reconcile_pending();owner=bot.engine.load_campaign(armed['campaign_id']);cid=owner.campaign_id
    entry=bot.db.conn.execute('SELECT account_id,proof_json FROM entry_financial_state WHERE campaign_id=?',(cid,)).fetchone()
    t0=int(json.loads(entry['proof_json'])['trades'][0]['time']);q0=F(json.loads(entry['proof_json'])['totals']['quantity'])
    bot.r96_financial_research=True;ex.close_fraction=.4;ex.close_status='EXPIRED_IN_MATCH'
    with pytest.raises(RuntimeError,match='residual|terminal failure'):bot._exit_market(owner,'MANUAL_EXIT')
    result=bot._reconcile_pending_exits();assert not any('error' in r for r in result),result
    p=json.loads(bot.db.conn.execute('SELECT proof_json FROM exit_financial_state WHERE campaign_id=? AND applied=1',(cid,)).fetchone()[0]);t1=int(p['trades'][0]['time']);remaining=q0-F(p['totals']['quantity'])
    # The mock's order IDs are consecutive, so separate its final execution timestamp
    # explicitly, rather than inventing event order at the same timestamp.
    raw=bot.client.raw_entry_trades
    def later_final(symbol,oid):
        rows=raw(symbol,oid)
        if str(oid) not in ('42',p['trades'][0]['orderId']):
            for row in rows:row['time']=t1+10
        return rows
    bot.client.raw_entry_trades=later_final
    def funding(n,ts):return {'incomeType':'FUNDING_FEE','asset':'USDT','income':'.01' if owner.side=='SELL' else '-.01','symbol':owner.symbol,'time':ts,'tranId':n,'tradeId':''}
    bot.db.record_account_income_window(entry['account_id'],t0,t1+10,[funding(11,t0+1),funding(12,t1),funding(13,t1+1)])
    ex.close_fraction=1;ex.close_status='FILLED'
    owner=bot.engine.load_campaign(cid);assert bot._exit_market(owner,'MANUAL_EXIT')['state']=='CLOSED'
    with bot.db.transaction():
        cert=json.loads(bot.db.conn.execute("SELECT payload_json FROM campaign_events WHERE campaign_id=? AND event='R100_RECONCILIATION_CERTIFICATE'",(cid,)).fetchone()[0]);assert cert['exposure_closed']
        got={i['transaction_id']:i for i in cert['funding_candidates']}
        assert F(got['11']['position_qty_before'])==q0 and F(got['13']['position_qty_before'])==remaining
        assert got['12']['classification']=='EXECUTION_TIME_TIE_UNRESOLVED'
        assert F(cert['quantity_by_role']['ENTRY'])==F(cert['quantity_by_role']['EXIT'])==q0
        assert not cert['release_authorized']


@pytest.mark.parametrize('armed_runtime',['BUY','SELL'],indirect=True)
def test_reconciliation_references_exact_current_closure_witness(armed_runtime):
    bot,ex,armed=armed_runtime;ex.fill_entry();bot._reconcile_pending();owner=bot.engine.load_campaign(armed['campaign_id']);cid=owner.campaign_id
    bot.r96_financial_research=True;bot._exit_market(owner,'MANUAL_EXIT')
    with bot.db.transaction():
        cert=json.loads(bot.db.conn.execute("SELECT payload_json FROM campaign_events WHERE campaign_id=? AND event='R100_RECONCILIATION_CERTIFICATE'",(cid,)).fetchone()[0])
        assert bot.db.r100_reconciliation_certificate_status(cid)=='CURRENT_HISTORICAL_CERTIFICATE_NO_RELEASE'
        # A second valid witness with different raw flat evidence is not the
        # exact historical witness this certificate binds to.
        changed=dict(cert['flat_observation'],positionAmt='0.0000')
        if changed==cert['flat_observation']:changed['positionAmt']='0.0'
        new=bot.db.record_r99_closure_witness(cid,changed)
        assert new['quantity_closed'] and new['witness_sha256']!=cert['closure_witness_sha256']
        assert bot.db.r99_closure_witness_status(cid)=='CURRENT_HISTORICAL_WITNESS'
        assert bot.db.r100_reconciliation_certificate_status(cid)=='STALE_OR_CONTRADICTORY'
        assert bot.db.r97_retained_commitment_view()['retained']>0
