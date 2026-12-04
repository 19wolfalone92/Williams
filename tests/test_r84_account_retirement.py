"""Real Python/SQLite runtime with modeled signed exchange, never live Demo."""
import json
import time
from concurrent.futures import ThreadPoolExecutor
from threading import Barrier
from copy import deepcopy
import pytest
from db import Database
from daily_risk_accounting import account_fingerprint, UTC_DAY_MS
from binance_futures_client import BinanceFuturesClient
from binance_client import BinanceAPIError
from test_futures_order_lifecycle import armed_runtime, isolate_source_for_legacy_transport_fixtures


def test_signed_alias_same_account_different_key_and_environment(monkeypatch):
    a=BinanceFuturesClient('old-model-key','old-secret',testnet=True)
    b=BinanceFuturesClient('new-model-key','new-secret',testnet=True)
    def request(method,path,params=None,signed=False):
        assert method=='GET' and path=='/fapi/v3/balance' and signed
        return [{'accountAlias':'MODELED_ALIAS','asset':'USDT'},{'accountAlias':'MODELED_ALIAS','asset':'BNB'}]
    for c in (a,b):monkeypatch.setattr(c,'_request',request)
    assert a.signed_account_alias_digest()==b.signed_account_alias_digest()
    assert a.signed_account_alias_digest()!=account_fingerprint(a.api_key)
    # Construct only, no live request: the mocked endpoint supplies this model.
    b.testnet=False
    assert a.signed_account_alias_digest()!=b.signed_account_alias_digest()
    a.session.close();b.session.close()


@pytest.mark.parametrize('rows',[[],[{'asset':'USDT'}],[{'accountAlias':'A','asset':'BNB'}],
    [{'accountAlias':'A','asset':'USDT'},{'accountAlias':'B','asset':'BNB'}],
    [{'accountAlias':'A','asset':'USDT'},{'accountAlias':'A','asset':'USDT'}]])
def test_malformed_alias_never_binds(monkeypatch,rows):
    c=BinanceFuturesClient('model','secret',testnet=True)
    monkeypatch.setattr(c,'_request',lambda *args,**kwargs:rows)
    with pytest.raises(BinanceAPIError,match='ALIAS_UNPROVEN'):c.signed_account_alias_digest()
    c.session.close()


def test_alias_binding_key_rotation_and_conflict_restart(tmp_path):
    p=str(tmp_path/'bind.db'); a='a'*64;b='b'*64;alias='c'*64;wrong='d'*64
    db=Database(p);assert db.bind_signed_financial_identity(a,alias)==a
    db.conn.close();db=Database(p)
    assert db.bind_signed_financial_identity(b,alias)==a
    assert db.known_financial_observation_identity(b)==a
    assert db.known_financial_observation_identity(a) is None
    with pytest.raises(RuntimeError,match='ALIAS_CHANGED'):db.bind_signed_financial_identity(b,wrong)
    db.conn.close();db=Database(p)
    with db.transaction(),pytest.raises(RuntimeError,match='RECONCILIATION_REQUIRED'):db._require_resolved_risk_ledger()
    assert db.bind_signed_financial_identity(b,alias)==a
    assert db.state_get('financial_account_binding_conflict') is None
    db.conn.close()


def test_unenrolled_legacy_namespace_cannot_be_claimed_by_new_key(tmp_path):
    db=Database(str(tmp_path/'legacy.db'));a='a'*64;b='b'*64;alias='c'*64
    db.record_account_income_window(a,0,100,[])
    with pytest.raises(RuntimeError,match='LEGACY_ENROLLMENT_UNPROVEN'):db.bind_signed_financial_identity(b,alias)
    assert db.state_get('financial_account_binding_v1') is None
    assert db.bind_signed_financial_identity(a,alias)==a
    assert db.bind_signed_financial_identity(b,alias)==a
    assert db.conn.execute('SELECT DISTINCT account_id FROM account_income_windows').fetchone()[0]==a
    db.conn.close()


@pytest.mark.parametrize('armed_runtime',['BUY','SELL'],indirect=True)
def test_runtime_rotated_key_keeps_original_entry_exit_namespace(armed_runtime,monkeypatch):
    bot,ex,armed=armed_runtime;old=account_fingerprint(bot.client.api_key)
    ex.fill_entry();assert bot._reconcile_pending()[0]['state']=='OPEN'
    campaign=bot.engine.load_campaign(armed['campaign_id'])
    previous=bot.client;rotated=BinanceFuturesClient('rotated-test-key','rotated-test-secret',testnet=True)
    monkeypatch.setattr(rotated,'_request',ex.request);monkeypatch.setattr(bot,'client',rotated)
    assert bot._financial_account_identity()==old
    assert bot._exit_market(campaign,'MANUAL_EXIT')['state']=='CLOSED'
    for table in ('entry_financial_state','entry_financial_trades','exit_financial_state','retired_entry_orders'):
        assert {r[0] for r in bot.db.conn.execute(f'SELECT DISTINCT account_id FROM {table}')}=={old}
    assert bot.db.conn.execute('SELECT COUNT(*) FROM trades WHERE exit_time IS NOT NULL').fetchone()[0]==1
    rotated.session.close();previous.session.close()


@pytest.mark.parametrize('armed_runtime',['BUY','SELL'],indirect=True)
def test_alias_outage_does_not_prevent_stop_and_does_not_retire(armed_runtime,monkeypatch):
    bot,ex,armed=armed_runtime;ex.fill_entry();original=bot.client.signed_account_alias_digest
    def unavailable():raise BinanceAPIError('modeled signed alias unavailable')
    monkeypatch.setattr(bot.client,'signed_account_alias_digest',unavailable)
    bot._reconcile_pending()
    assert any(r.get('closePosition')=='true' and r['algoStatus']=='NEW' for r in ex.algos.values())
    assert bot._pending_entries() and bot.db.campaign_risk_reserved_quote()>0
    assert bot.db.conn.execute('SELECT COUNT(*) FROM retired_entry_orders').fetchone()[0]==0
    monkeypatch.setattr(bot.client,'signed_account_alias_digest',original)
    assert bot.recover()['ok'] and not bot._pending_entries()


def anchor(db,aid,day=0,end=100):
    snap={'schema_version':2,'utc_day_start_ms':day,'account_fingerprint':aid,
          'wallet_balance_at_midnight_usdt':'1000','unrealized_pnl_at_midnight_usdt':'0',
          'equity_at_midnight_usdt':'1000','source':'BINANCE_INCOME_USER_TRADES_MARK_PRICE_1M',
          'complete':True,'observed_window_start_ms':end-1,'observed_window_end_ms':end,
          'positions_at_midnight':[],'income_rows':0,'trade_rows':0}
    db.state_set(f'futures_daily_risk_model_b_snapshot:{day}',json.dumps(snap));return snap


def account(wallet,upnl='0',equity=None):
    from decimal import Decimal,localcontext
    with localcontext() as ctx:
        ctx.prec=1000
        return {'multiAssetsMargin':False,'totalWalletBalance':wallet,'totalUnrealizedProfit':upnl,
                'totalMarginBalance':str(Decimal(wallet)+Decimal(upnl)) if equity is None else equity}


def posting(kind,tid,amount,stamp):
    return {'incomeType':kind,'tranId':str(tid),'income':amount,'asset':'USDT','time':stamp,'symbol':'BTCUSDT','tradeId':''}


def test_wallet_anchor_exact_postings_and_restart_mismatch(tmp_path):
    path=str(tmp_path/'wallet.db');db=Database(path);aid='a'*64;snap=anchor(db,aid)
    db.record_account_income_window(aid,0,100,[])
    assert db.record_account_wallet_reconciliation(aid,0,100,account('1000'))==''
    row=db.conn.execute('SELECT proof_json FROM account_wallet_reconciliation').fetchone();assert json.loads(row[0])['evidence']=='DERIVED_BASELINE'
    fund=posting('FUNDING_FEE',1,'-0.1234567890123456789',150)
    db.record_account_income_window(aid,0,200,[fund,fund]);assert db.record_account_wallet_reconciliation(aid,0,200,account('999.8765432109876543211','-1'))==''
    assert db.record_account_wallet_reconciliation(aid,0,200,account('999.8765432109876543210','-1'))=='ACCOUNT_WALLET_SAME_WINDOW_CONFLICT'
    db.conn.close();db=Database(path)
    with db.transaction(),pytest.raises(RuntimeError,match='RECONCILIATION_REQUIRED'):db._require_resolved_risk_ledger()
    assert db.record_account_wallet_reconciliation(aid,0,100,account('1000'))=='ACCOUNT_WALLET_WINDOW_REGRESSED'
    assert db.conn.execute('SELECT reason FROM account_wallet_reconciliation').fetchone()[0]=='ACCOUNT_WALLET_SAME_WINDOW_CONFLICT'
    db.record_account_income_window(aid,0,201,[fund]);assert db.record_account_wallet_reconciliation(aid,0,201,account('999.8765432109876543211','-1'))==''
    assert json.loads(db.state_get('futures_daily_risk_model_b_snapshot:0'))==snap
    assert db.conn.execute('SELECT COUNT(*) FROM account_wallet_reconciliation_events').fetchone()[0]==5
    db.conn.close()


def test_wallet_mismatch_is_not_rebased_or_cleared_across_utc(tmp_path):
    db=Database(str(tmp_path/'days.db'));aid='b'*64;anchor(db,aid)
    db.record_account_income_window(aid,0,100,[])
    assert db.record_account_wallet_reconciliation(aid,0,100,account('1000.000000000000000001'))=='ACCOUNT_WALLET_POSTINGS_MISMATCH'
    day=UTC_DAY_MS;anchor(db,aid,day,day+100);db.record_account_income_window(aid,day,day+100,[])
    assert db.record_account_wallet_reconciliation(aid,day,day+100,account('1000'))==''
    with db.transaction(),pytest.raises(RuntimeError,match='RECONCILIATION_REQUIRED'):db._require_resolved_risk_ledger()
    db.conn.close()


def test_runtime_wallet_mismatch_blocks_then_real_income_reconciles(armed_runtime,monkeypatch):
    bot,ex,_=armed_runtime;now=int(time.time()*1000);day=now-now%UTC_DAY_MS
    snap=json.loads(bot.db.state_get(f'futures_daily_risk_model_b_snapshot:{day}'))
    time.sleep(.025)
    ex.account_transform=lambda a:{**a,'totalWalletBalance':'10001','totalMarginBalance':'10001','availableBalance':'10001'}
    allowed,reason=bot._daily_model_b_entry_guard();assert not allowed and reason=='ACCOUNT_WALLET_POSTINGS_MISMATCH'
    original=ex.request;stamp=int(time.time()*1000);time.sleep(.025)
    def request(method,path,params=None,signed=False):
        if path.endswith('/income'):
            assert signed;return [posting('TRANSFER',800,'1',stamp)]
        return original(method,path,params,signed)
    monkeypatch.setattr(bot.client,'_request',request)
    assert bot._daily_model_b_entry_guard()[0]
    assert json.loads(bot.db.state_get(f'futures_daily_risk_model_b_snapshot:{day}'))==snap


def due(db,kind):
    with db.transaction():
        db.conn.execute('UPDATE retired_financial_rechecks SET next_due_ms=? WHERE kind=?',(int(time.time()*1000)-1,kind))


@pytest.mark.parametrize('armed_runtime',['BUY','SELL'],indirect=True)
def test_automatic_entry_and_exit_recheck_no_order_mutation(armed_runtime,monkeypatch):
    bot,ex,armed=armed_runtime;ex.fill_entry();assert bot._reconcile_pending()[0]['state']=='OPEN'
    c=bot.engine.load_campaign(armed['campaign_id']);assert bot._exit_market(c,'MANUAL_EXIT')['state']=='CLOSED'
    assert bot.db.conn.execute('SELECT COUNT(*) FROM retired_financial_rechecks').fetchone()[0]==2
    before=sum(m in ('POST','DELETE') for m,_,_ in ex.calls)
    due(bot.db,'ENTRY');result=bot.poll_retired_financial_receipts();assert result['kind']=='ENTRY' and not result['reason'] and result['committed']
    due(bot.db,'EXIT');original=bot.client.get_order
    monkeypatch.setattr(bot.client,'get_order',lambda *a,**kw:(_ for _ in ()).throw(BinanceAPIError('lost signed receipt')))
    result=bot.poll_retired_financial_receipts();assert result['kind']=='EXIT' and result['reason'] and result['committed']
    assert ex.symbol in bot.unresolved_symbols()
    with bot.db.transaction(),pytest.raises(RuntimeError,match='RECONCILIATION_REQUIRED'):bot.db._require_resolved_risk_ledger()
    monkeypatch.setattr(bot.client,'get_order',original);due(bot.db,'EXIT')
    assert bot.poll_retired_financial_receipts()['reason']==''
    assert ex.symbol not in bot.unresolved_symbols()
    assert sum(m in ('POST','DELETE') for m,_,_ in ex.calls)==before
    assert bot.db.conn.execute('SELECT COUNT(*) FROM trades WHERE exit_time IS NOT NULL').fetchone()[0]==1


@pytest.mark.parametrize('armed_runtime',['BUY','SELL'],indirect=True)
def test_retired_entry_changed_trade_page_keeps_original_posting(armed_runtime,monkeypatch):
    bot,ex,armed=armed_runtime;ex.fill_entry();assert bot._reconcile_pending()[0]['state']=='OPEN'
    original=bot.client.raw_entry_trades
    before=bot.db.conn.execute('SELECT proof_json FROM entry_financial_state').fetchone()[0]
    def changed(*args):
        rows=original(*args);rows[0]['commission']='0.01';return rows
    monkeypatch.setattr(bot.client,'raw_entry_trades',changed);due(bot.db,'ENTRY')
    result=bot.poll_retired_financial_receipts();assert result['reason']
    assert bot.db.state_get('entry_fill_conflict:'+ex.symbol)
    assert bot.db.state_get('entry_fill_audit:'+ex.symbol) is None
    assert bot.db.conn.execute('SELECT proof_json FROM entry_financial_state').fetchone()[0]==before
    assert bot.db.campaign_risk_reserved_quote()>0


def test_retired_zero_late_fill_quarantines_without_reopening(armed_runtime):
    bot,ex,armed=armed_runtime;bot.cancel_pending_entries();bot._reconcile_pending()
    row=bot.db.conn.execute('SELECT * FROM retired_entry_orders').fetchone();assert row and json.loads(row['receipt_json'])['executedQty']=='0'
    ex.fill_entry();due(bot.db,'ENTRY');before=sum(m in ('POST','DELETE') for m,_,_ in ex.calls)
    result=bot.poll_retired_financial_receipts();assert result['reason']
    assert bot.db.state_get('entry_fill_conflict:'+ex.symbol) and bot.db.state_get('entry_fill_audit:'+ex.symbol) is None
    assert bot.db.conn.execute('SELECT COUNT(*) FROM campaign_events WHERE event="RETIRED_ENTRY_RECEIPT_CONFLICT"').fetchone()[0]==1
    assert sum(m in ('POST','DELETE') for m,_,_ in ex.calls)==before


def test_retired_recheck_crash_lease_and_concurrent_claim(tmp_path):
    path=str(tmp_path/'lease.db');db=Database(path)
    with db.transaction():db._schedule_retired_financial_recheck('EXIT','c','o','a'*64,'BTCUSDT')
    start=db.conn.execute('SELECT next_due_ms FROM retired_financial_rechecks').fetchone()[0];db.conn.close()
    barrier=Barrier(12)
    def claim(_):
        local=Database(path);barrier.wait();result=local.claim_retired_financial_recheck(start);local.conn.close();return result
    with ThreadPoolExecutor(max_workers=12) as pool:claims=list(pool.map(claim,range(12)))
    active=[x for x in claims if x];assert len(active)==1
    old=active[0];db=Database(path)
    with db.transaction(),pytest.raises(RuntimeError,match='RECONCILIATION_REQUIRED'):db._require_resolved_risk_ledger()
    assert db.claim_retired_financial_recheck(start+1) is None
    new=db.claim_retired_financial_recheck(start+180000);assert new and new['lease_token']!=old['lease_token']
    assert not db.finish_retired_financial_recheck(old,start+180001,'')
    assert db.finish_retired_financial_recheck(new,start+180001,'')
    assert db.conn.execute('SELECT reason FROM retired_financial_rechecks').fetchone()[0]==''
    db.conn.close()
