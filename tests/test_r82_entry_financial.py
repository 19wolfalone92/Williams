"""Real SQLite and runtime boundaries with the existing modeled exchange.

No network/credential access and no claim of Binance Demo qualification.
"""
from concurrent.futures import ThreadPoolExecutor
from copy import deepcopy
from decimal import Decimal
from threading import Barrier

import pytest
from daily_risk_accounting import account_fingerprint
from db import Database
from futures_entry_financial import evaluate_trade_page
from test_futures_order_lifecycle import armed_runtime, isolate_source_for_legacy_transport_fixtures
from test_futures_portfolio_risk_ledger import _campaign


def trade(symbol="BTCUSDT",side="BUY",order="42",tid="7",qty="0.1",price="100",fee="0.004",asset="USDT",pnl="-0.01"):
    return dict(symbol=symbol,side=side,positionSide="BOTH",orderId=order,id=tid,time=1700000000000,
                qty=qty,price=price,commission=fee,commissionAsset=asset,realizedPnl=pnl)


@pytest.mark.parametrize('side',['BUY','SELL'])
def test_exact_trade_page_and_duplicate_reordering(side):
    a=trade(side=side,tid="1",qty="0.10",price="100.00")
    b=trade(side=side,tid="2",qty=".2",price="105",fee="0.008",pnl="0.02")
    canonical,reason,proof=evaluate_trade_page("BTCUSDT",side,"42",".3",[b,a,a])
    assert reason=="" and len(canonical)==2
    assert proof==dict(quantity="0.3",notional="31",realized_pnl="0.01",commissions={"USDT":"0.012"},trade_ids=["1","2"])
    assert evaluate_trade_page("BTCUSDT",side,"42",".3",[a,b],canonical)==(canonical,"",proof)


@pytest.mark.parametrize('update,reason',[
    ({'commission':None},'ENTRY_TRADE_ROW_UNPROVEN'),
    ({'commissionAsset':None},'ENTRY_TRADE_ROW_UNPROVEN'),
    ({'commissionAsset':'BNB'},'ENTRY_TRADE_COMMISSION_ASSET_UNVALUED'),
    ({'realizedPnl':None},'ENTRY_TRADE_ROW_UNPROVEN'),
    ({'orderId':'43'},'ENTRY_TRADE_IDENTITY_UNPROVEN'),
    ({'side':'SELL'},'ENTRY_TRADE_IDENTITY_UNPROVEN'),
    ({'positionSide':'LONG'},'ENTRY_TRADE_IDENTITY_UNPROVEN'),
    ({'symbol':'ETHUSDT'},'ENTRY_TRADE_IDENTITY_UNPROVEN'),
    ({'qty':'0.10000000000000000000000000000001'},'ENTRY_TRADE_QUANTITY_CONFLICT'),
    ({'qty':'0.09'},'ENTRY_TRADE_PAGE_INCOMPLETE'),
    ({'qty':0.1},'ENTRY_TRADE_ROW_UNPROVEN'),
    ({'price':'NaN'},'ENTRY_TRADE_ROW_UNPROVEN'),
    ({'id':'9223372036854775808'},'ENTRY_TRADE_ROW_UNPROVEN'),
    ({'qty':'1_0'},'ENTRY_TRADE_ROW_UNPROVEN'),
    ({'qty':' 0.1'},'ENTRY_TRADE_ROW_UNPROVEN'),
])
def test_bad_trade_fields_fail_closed(update,reason):
    row=trade();row.update(update)
    assert evaluate_trade_page('BTCUSDT','BUY','42','0.1',[row])[1]==reason


def test_missing_prior_trade_and_conflicting_duplicate():
    a=trade(tid='1');b=trade(tid='2');prior=evaluate_trade_page('BTCUSDT','BUY','42','.2',[a,b])[0]
    assert evaluate_trade_page('BTCUSDT','BUY','42','.2',[a],prior)[1]=='ENTRY_TRADE_PAGE_INCOMPLETE'
    wrong=dict(a,commission='0.005')
    assert evaluate_trade_page('BTCUSDT','BUY','42','.2',[a,wrong,b],prior)[1]=='ENTRY_TRADE_ID_CONFLICT'
    assert evaluate_trade_page('BTCUSDT','BUY','42','.1',[a]*1000)[1]=='ENTRY_TRADE_PAGE_SATURATED'


def get_real_trade_page(bot,exchange,receipt):
    return bot.client.raw_entry_trades(exchange.symbol,receipt.get('actualOrderId') or receipt['orderId'])


def interrupt_at_protected_marker(bot,exchange,armed,monkeypatch):
    exchange.fill_entry()
    with monkeypatch.context() as fault:
        fault.setattr(bot,'_audit_confirmed_futures_risk',lambda *a,**k: (_ for _ in ()).throw(RuntimeError('modeled crash before financial read')))
        bot._reconcile_pending()
    owner=bot.engine.load_campaign(armed['campaign_id'])
    return owner,owner.tags['entry_fill_finalize']['receipt']


@pytest.mark.parametrize('armed_runtime',['BUY','SELL'],indirect=True)
def test_entry_incomplete_trade_page_is_retryable_and_stop_remains(armed_runtime,monkeypatch):
    bot,exchange,armed=armed_runtime
    exchange.fill_entry()
    real=bot.client.raw_entry_trades
    with monkeypatch.context() as fault:
        fault.setattr(bot.client,'raw_entry_trades',lambda *a,**k: [])
        result=bot._reconcile_pending()[0]
    assert result['state']=='RECONCILE_REQUIRED' and 'ENTRY_TRADE_PAGE_INCOMPLETE' in result['error']
    assert bot._pending_entries()
    assert any(o.get('closePosition')=='true' and o['algoStatus']=='NEW' for o in exchange.algos.values())
    assert bot.db.conn.execute('SELECT reason FROM entry_financial_state').fetchone()[0]=='ENTRY_TRADE_PAGE_INCOMPLETE'
    assert bot.recover()['ok'] and not bot._pending_entries()
    assert bot.db.conn.execute('SELECT COUNT(*) FROM entry_financial_trades').fetchone()[0]==1
    assert bot.db.conn.execute('SELECT COUNT(*) FROM retired_entry_orders').fetchone()[0]==1
    assert len([r for r in exchange.algos.values() if r.get('closePosition')=='true' and r['algoStatus']=='NEW'])==1
    assert bot.client.raw_entry_trades==real


@pytest.mark.parametrize('armed_runtime',['BUY','SELL'],indirect=True)
def test_missing_fee_quarantines_even_after_clean_page(armed_runtime,monkeypatch):
    bot,exchange,armed=armed_runtime;exchange.fill_entry();real=bot.client.raw_entry_trades
    def no_fee(*a,**k):
        rows=real(*a,**k);rows[0].pop('commission');return rows
    with monkeypatch.context() as fault:
        fault.setattr(bot.client,'raw_entry_trades',no_fee)
        result=bot._reconcile_pending()[0]
    assert 'ENTRY_TRADE_ROW_UNPROVEN' in result['error']
    assert bot.db.state_get('entry_fill_conflict:'+exchange.symbol)
    assert not bot.recover()['ok']
    assert bot._pending_entries()
    assert bot.db.conn.execute('SELECT COUNT(*) FROM retired_entry_orders').fetchone()[0]==0
    assert bot.db.conn.execute("SELECT COUNT(*) FROM campaign_events WHERE event='ENTRY_TRADE_PAGE' AND reason='ENTRY_TRADE_ROW_UNPROVEN'").fetchone()[0]==1


@pytest.mark.parametrize('armed_runtime',['BUY','SELL'],indirect=True)
def test_retired_exact_receipt_duplicate_is_noop_changed_receipt_quarantined(armed_runtime):
    bot,exchange,armed=armed_runtime;exchange.fill_entry()
    assert bot._reconcile_pending()[0]['state']=='OPEN'
    owner=bot.engine.load_campaign(armed['campaign_id']);cid=armed['client_order_id'];aid=account_fingerprint(bot.client.api_key)
    signed=bot.client.get_order(exchange.symbol,orig_client_order_id=cid,conditional=True)
    before=bot.db.conn.execute('SELECT COUNT(*) FROM campaign_events').fetchone()[0]
    for _ in range(3): bot.db.record_entry_fill_observation(owner,cid,signed,account_id=aid)
    assert bot.db.conn.execute('SELECT COUNT(*) FROM campaign_events').fetchone()[0]==before
    assert bot.db.state_get('entry_fill_audit:'+exchange.symbol) is None
    assert bot.db.state_get('entry_fill_conflict:'+exchange.symbol) is None
    wrong=dict(signed,executedQty='0')
    with pytest.raises(RuntimeError,match='ENTRY_FILL_'):
        bot.db.record_entry_fill_observation(owner,cid,wrong,account_id=aid)
    assert bot.db.state_get('entry_fill_conflict:'+exchange.symbol)
    bot.db.record_entry_fill_observation(owner,cid,signed,account_id=aid)
    assert bot.db.state_get('entry_fill_conflict:'+exchange.symbol)


@pytest.mark.parametrize('armed_runtime',['BUY','SELL'],indirect=True)
def test_trade_page_commit_rollback_then_resume(armed_runtime,monkeypatch):
    bot,exchange,armed=armed_runtime;owner,receipt=interrupt_at_protected_marker(bot,exchange,armed,monkeypatch)
    bot.db.conn.execute("CREATE TRIGGER fail_financial BEFORE INSERT ON entry_financial_state BEGIN SELECT RAISE(ABORT,'modeled interrupted financial commit'); END");bot.db.conn.commit()
    assert not bot.recover()['ok']
    assert bot.db.conn.execute('SELECT COUNT(*) FROM entry_financial_trades').fetchone()[0]==0
    assert bot._pending_entries()
    bot.db.conn.execute('DROP TRIGGER fail_financial');bot.db.conn.commit()
    assert bot.recover()['ok']
    assert bot.db.conn.execute('SELECT COUNT(*) FROM entry_financial_trades').fetchone()[0]==1


@pytest.mark.parametrize('armed_runtime',['BUY','SELL'],indirect=True)
def test_concurrent_trade_page_duplicate_one_receipt(armed_runtime,monkeypatch):
    bot,exchange,armed=armed_runtime;owner,receipt=interrupt_at_protected_marker(bot,exchange,armed,monkeypatch)
    cid=armed['client_order_id'];aid=account_fingerprint(bot.client.api_key);rows=get_real_trade_page(bot,exchange,receipt)
    path=bot.db.conn.execute('PRAGMA database_list').fetchone()['file'];dbs=[Database(path) for _ in range(12)];barrier=Barrier(12)
    def run(db):
        barrier.wait(10);return db.record_entry_financial_page(owner,cid,receipt,aid,deepcopy(rows))
    try:
        with ThreadPoolExecutor(max_workers=12) as pool: proofs=list(pool.map(run,dbs))
        assert all(p==proofs[0] for p in proofs)
        assert bot.db.conn.execute('SELECT COUNT(*) FROM entry_financial_trades').fetchone()[0]==1
        assert bot.db.conn.execute("SELECT COUNT(*) FROM campaign_events WHERE event='ENTRY_TRADE_PAGE'").fetchone()[0]==1
        # A conflicting monetary value on the same ID cannot overwrite it.
        changed=deepcopy(rows);changed[0]['commission']='0.01'
        with pytest.raises(RuntimeError,match='ENTRY_TRADE_ID_CONFLICT'):
            bot.db.record_entry_financial_page(owner,cid,receipt,aid,changed)
        assert bot.db.conn.execute('SELECT COUNT(*) FROM entry_financial_trades').fetchone()[0]==1
        assert bot.db.state_get('entry_fill_conflict:'+exchange.symbol)
    finally:
        for db in dbs: db.conn.close()
