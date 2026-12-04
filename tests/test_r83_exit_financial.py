"""Production runtime + actual SQLite, modeled exchange transport only."""
from copy import deepcopy
from decimal import Decimal
from threading import Barrier
from concurrent.futures import ThreadPoolExecutor
import json
import pytest
from db import Database
from daily_risk_accounting import account_fingerprint
from campaign_model import CampaignState
from test_futures_order_lifecycle import armed_runtime, isolate_source_for_legacy_transport_fixtures


def opened(armed_runtime,monkeypatch,fee='0.2'):
    bot,exchange,armed=armed_runtime
    raw=bot.client.raw_entry_trades
    def signed(symbol,oid):
        rows=raw(symbol,oid)
        for row in rows:
            if str(oid)=='42':row['commission']=fee
            else:row.update(commission='0.3',realizedPnl='-1.25')
        return rows
    monkeypatch.setattr(bot.client,'raw_entry_trades',signed)
    exchange.fill_entry()
    assert bot._reconcile_pending()[0]['state']=='OPEN'
    return bot,exchange,bot.engine.load_campaign(armed['campaign_id']),signed


@pytest.mark.parametrize('armed_runtime',['BUY','SELL'],indirect=True)
def test_signed_exit_pnl_and_both_commissions(armed_runtime,monkeypatch):
    bot,ex,c,_=opened(armed_runtime,monkeypatch)
    # The exchange's signed realized PnL is authoritative, not the ticker or reconstructed price move.
    assert bot._exit_market(c,'MANUAL_EXIT')['state']=='CLOSED'
    row=bot.db.conn.execute('SELECT * FROM trades WHERE exit_time IS NOT NULL').fetchone()
    assert row['pnl']==pytest.approx(-1.25) and row['fees']==pytest.approx(.5)
    assert bot.engine.load_campaign(c.campaign_id).realized_pnl_quote==pytest.approx(-1.75)
    assert bot.db.campaign_risk_reserved_quote()==0
    assert bot.db.conn.execute('SELECT applied FROM exit_financial_state').fetchone()[0]==1


@pytest.mark.parametrize('armed_runtime',['BUY','SELL'],indirect=True)
def test_missing_exit_fee_does_not_close_or_release(armed_runtime,monkeypatch):
    bot,ex,c,raw=opened(armed_runtime,monkeypatch)
    def malformed(symbol,oid):
        rows=raw(symbol,oid)
        for row in rows:row.pop('commission')
        return rows
    monkeypatch.setattr(bot.client,'raw_entry_trades',malformed)
    with pytest.raises(RuntimeError,match='ENTRY_TRADE_ROW_UNPROVEN'):
        bot._exit_market(c,'MANUAL_EXIT')
    assert ex.amount==0 and bot.db.open_trade(ex.symbol) is not None
    assert bot.db.campaign_risk_reserved_quote()>0 and bot._pending_exits()
    monkeypatch.setattr(bot.client,'raw_entry_trades',raw)
    assert not bot.recover()['ok']
    assert bot.db.state_get('exit_financial_conflict:'+ex.symbol)


@pytest.mark.parametrize('armed_runtime',['BUY','SELL'],indirect=True)
def test_final_commit_rollback_then_retry_exact_exit(armed_runtime,monkeypatch):
    bot,ex,c,raw=opened(armed_runtime,monkeypatch)
    bot.db.conn.execute("CREATE TRIGGER fail_exit_commit BEFORE UPDATE OF applied ON exit_financial_state BEGIN SELECT RAISE(ABORT,'modeled atomic posting interruption'); END")
    bot.db.conn.commit()
    with pytest.raises(Exception,match='atomic posting interruption'):bot._exit_market(c,'MANUAL_EXIT')
    assert ex.amount==0 and bot.db.open_trade(ex.symbol) is not None and bot._pending_exits()
    assert bot.db.conn.execute('SELECT applied FROM exit_financial_state').fetchone()[0]==0
    assert bot.db.campaign_risk_reserved_quote()>0
    bot.db.conn.execute('DROP TRIGGER fail_exit_commit');bot.db.conn.commit()
    assert bot.recover()['ok']
    assert bot.db.conn.execute('SELECT applied FROM exit_financial_state').fetchone()[0]==1
    assert bot.db.conn.execute('SELECT COUNT(*) FROM trades WHERE exit_time IS NOT NULL').fetchone()[0]==1
    assert bot.db.campaign_risk_reserved_quote()==0
    assert bot.recover()['ok']
    assert bot.db.conn.execute('SELECT COUNT(*) FROM trades WHERE exit_time IS NOT NULL').fetchone()[0]==1


@pytest.mark.parametrize('armed_runtime',['BUY','SELL'],indirect=True)
def test_partial_terminal_exit_signed_pnl_and_fee_conservation(armed_runtime,monkeypatch):
    bot,ex,c,raw=opened(armed_runtime,monkeypatch)
    original=c.position_qty;ex.close_fraction=.4;ex.close_status='EXPIRED_IN_MATCH'
    with pytest.raises(RuntimeError,match='residual|terminal failure'):bot._exit_market(c,'MANUAL_EXIT')
    result=bot._reconcile_pending_exits()
    assert not any('error' in row for row in result),result
    open_row=bot.db.open_trade(ex.symbol);closed=bot.db.conn.execute('SELECT * FROM trades WHERE exit_time IS NOT NULL').fetchone()
    assert closed['pnl']==pytest.approx(-1.25)
    assert closed['fees']+open_row['fees']==pytest.approx(.5)
    assert open_row['quantity']==pytest.approx(original*.6)
    assert bot.db.conn.execute('SELECT applied FROM exit_financial_state').fetchone()[0]==1
    assert bot.recover()['ok']


@pytest.mark.parametrize('armed_runtime',['BUY','SELL'],indirect=True)
def test_retired_exit_repeat_and_conflict(armed_runtime,monkeypatch):
    bot,ex,c,raw=opened(armed_runtime,monkeypatch)
    assert bot._exit_market(c,'MANUAL_EXIT')['state']=='CLOSED'
    row=bot.db.conn.execute('SELECT * FROM exit_financial_state').fetchone()
    receipt=json.loads(row['receipt_json']);order=bot.client.get_order(ex.symbol,orig_client_order_id=receipt['clientOrderId'])
    rows=raw(ex.symbol,receipt['actualOrderId']);aid=account_fingerprint(bot.client.api_key)
    before=bot.db.conn.execute("SELECT COUNT(*) FROM campaign_events WHERE event='EXIT_TRADE_PAGE'").fetchone()[0]
    for _ in range(3):bot.db.record_exit_financial_page(c,order,aid,deepcopy(rows))
    assert bot.db.conn.execute("SELECT COUNT(*) FROM campaign_events WHERE event='EXIT_TRADE_PAGE'").fetchone()[0]==before
    conflict=deepcopy(rows);conflict[0]['commission']='0.31'
    with pytest.raises(RuntimeError,match='ENTRY_TRADE_ID_CONFLICT'):bot.db.record_exit_financial_page(c,order,aid,conflict)
    assert bot.db.state_get('exit_financial_conflict:'+ex.symbol)
    assert ex.symbol in bot.unresolved_symbols()
    with pytest.raises(RuntimeError,match='ENTRY_TRADE_ID_CONFLICT'):bot.db.record_exit_financial_page(c,order,aid,rows)
    assert bot.db.conn.execute('SELECT COUNT(*) FROM trades WHERE exit_time IS NOT NULL').fetchone()[0]==1


def income(kind,tid,amount,asset='USDT',stamp=100):
    return {'incomeType':kind,'tranId':str(tid),'income':amount,'asset':asset,'time':stamp,'symbol':'BTCUSDT','tradeId':''}


def test_account_income_immutable_across_restart_and_window_growth(tmp_path):
    path=str(tmp_path/'income.db');db=Database(path);aid='a'*64
    a=income('FUNDING_FEE',1,'-0.123456789');b=income('COMMISSION',2,'-0.01',stamp=150)
    db.record_account_income_window(aid,0,120,[a,a]);db.conn.close();db=Database(path)
    db.record_account_income_window(aid,0,160,[b,a]);db.record_account_income_window(aid,0,160,[a,b])
    assert db.conn.execute('SELECT COUNT(*) FROM account_income_postings').fetchone()[0]==2
    assert json.loads(db.conn.execute('SELECT payload_json FROM account_income_postings WHERE tran_id=1').fetchone()[0])['income']=='-0.123456789'
    with pytest.raises(RuntimeError,match='ACCOUNT_INCOME_PAGE_INCOMPLETE'):db.record_account_income_window(aid,0,160,[a])
    with db.transaction(),pytest.raises(RuntimeError,match='RECONCILIATION_REQUIRED'):db._require_resolved_risk_ledger()
    db.record_account_income_window(aid,0,160,[a,b]);assert db.conn.execute('SELECT reason FROM account_income_windows').fetchone()[0]==''
    conflict=dict(a,income='0.12')
    with pytest.raises(RuntimeError,match='ACCOUNT_INCOME_ID_CONFLICT'):db.record_account_income_window(aid,0,160,[conflict,b])
    with pytest.raises(RuntimeError,match='ACCOUNT_INCOME_ID_CONFLICT'):db.record_account_income_window(aid,0,160,[a,b])
    assert json.loads(db.conn.execute('SELECT payload_json FROM account_income_postings WHERE tran_id=1').fetchone()[0])['income']=='-0.123456789'
    db.conn.close()


def test_account_income_nonquote_asset_retained_without_conversion(tmp_path):
    db=Database(str(tmp_path/'asset.db'));aid='b'*64
    with pytest.raises(RuntimeError,match='ACCOUNT_INCOME_ASSET_UNVALUED'):
        db.record_account_income_window(aid,0,120,[income('COMMISSION',1,'-0.0005','BNB')])
    item=json.loads(db.conn.execute('SELECT payload_json FROM account_income_postings').fetchone()[0]);assert item['asset']=='BNB' and item['income']=='-0.0005'
    db.conn.close()


def test_account_income_same_tran_id_different_types_allowed(tmp_path):
    db=Database(str(tmp_path/'id.db'));aid='c'*64
    db.record_account_income_window(aid,0,120,[income('FUNDING_FEE',1,'-.1'),income('COMMISSION',1,'-.2')])
    assert db.conn.execute('SELECT COUNT(*) FROM account_income_postings').fetchone()[0]==2
    db.conn.close()

@pytest.mark.parametrize('armed_runtime',['BUY','SELL'],indirect=True)
def test_stop_child_financial_recovery(armed_runtime,monkeypatch):
    bot,ex,c,raw=opened(armed_runtime,monkeypatch)
    stop=next(row for row in ex.algos.values() if row.get('closePosition') and row['algoStatus']=='NEW')
    oid=555;qty=str(abs(ex.amount))
    stop.update(algoStatus='FINISHED',actualOrderId=str(oid))
    ex.orders[oid]={'orderId':oid,'symbol':ex.symbol,'side':stop['side'],'clientOrderId':'actual-stop-child',
        'reduceOnly':'true','positionSide':'BOTH','status':'FILLED','executedQty':qty,'origQty':qty,'avgPrice':stop['triggerPrice']}
    ex.amount=0
    assert bot.recover()['ok']
    row=bot.db.conn.execute('SELECT * FROM exit_financial_state').fetchone();receipt=json.loads(row['receipt_json'])
    assert row['applied']==1 and receipt['actualOrderId']=='555' and receipt['orderId'].startswith('algo:')
    trade=bot.db.conn.execute('SELECT * FROM trades WHERE exit_time IS NOT NULL').fetchone()
    assert trade['pnl']==pytest.approx(-1.25) and trade['fees']==pytest.approx(.5) and trade['reason']=='STOP_FILLED'

@pytest.mark.parametrize('armed_runtime',['BUY','SELL'],indirect=True)
def test_incomplete_exit_page_retry_without_second_order(armed_runtime,monkeypatch):
    bot,ex,c,raw=opened(armed_runtime,monkeypatch)
    monkeypatch.setattr(bot.client,'raw_entry_trades',lambda *a:[])
    with pytest.raises(RuntimeError,match='ENTRY_TRADE_PAGE_INCOMPLETE'):bot._exit_market(c,'MANUAL_EXIT')
    assert bot._pending_exits() and bot.db.campaign_risk_reserved_quote()>0
    count=sum(1 for method,path,p in ex.calls if method=='POST' and path.endswith('/order') and p.get('reduceOnly')=='true')
    monkeypatch.setattr(bot.client,'raw_entry_trades',raw)
    assert bot.recover()['ok']
    assert sum(1 for method,path,p in ex.calls if method=='POST' and path.endswith('/order') and p.get('reduceOnly')=='true')==count==1

@pytest.mark.parametrize('armed_runtime',['BUY','SELL'],indirect=True)
def test_terminal_exit_receipt_changed_after_trade_page(armed_runtime,monkeypatch):
    bot,ex,c,raw=opened(armed_runtime,monkeypatch)
    def conflicting(symbol,oid):
        result=raw(symbol,oid);ex.orders[int(oid)]['executedQty']='0';return result
    monkeypatch.setattr(bot.client,'raw_entry_trades',conflicting)
    with pytest.raises(RuntimeError,match='EXIT_TRADE_TERMINAL_RECEIPT_CHANGED'):bot._exit_market(c,'MANUAL_EXIT')
    assert bot.db.state_get('exit_financial_conflict:'+ex.symbol)
    assert bot.db.campaign_risk_reserved_quote()>0 and bot.db.open_trade(ex.symbol) is not None

@pytest.mark.parametrize('armed_runtime',['BUY','SELL'],indirect=True)
def test_exit_intent_transaction_rollback_before_post(armed_runtime,monkeypatch):
    bot,ex,c,raw=opened(armed_runtime,monkeypatch)
    bot.db.conn.execute("CREATE TRIGGER fail_exit_intent BEFORE INSERT ON campaign_orders WHEN NEW.purpose='CAMPAIGN_EXIT' BEGIN SELECT RAISE(ABORT,'intent commit fault'); END");bot.db.conn.commit()
    with pytest.raises(Exception,match='intent commit fault'):bot._exit_market(c,'MANUAL_EXIT')
    assert not bot._pending_exits() and ex.amount!=0
    assert not any(method=='POST' and path.endswith('/order') and p.get('reduceOnly')=='true' for method,path,p in ex.calls)
    assert bot.engine.load_campaign(c.campaign_id).state not in {CampaignState.EXIT_PENDING,CampaignState.CLOSED}


def test_daily_model_b_guard_records_signed_funding(armed_runtime,monkeypatch):
    import time
    from daily_risk_accounting import UTC_DAY_MS
    bot,ex,armed=armed_runtime;original=ex.request
    now=int(time.time()*1000);day=now-now%UTC_DAY_MS;item=income('FUNDING_FEE',34,'-0.123456',stamp=day+1)
    def signed_income(method,path,params=None,signed=False):
        if path.endswith('/income'):
            assert signed is True
            return [item]
        return original(method,path,params,signed)
    monkeypatch.setattr(bot.client,'_request',signed_income)
    bot._daily_model_b_entry_guard()
    row=bot.db.conn.execute('SELECT payload_json FROM account_income_postings WHERE tran_id=34').fetchone()
    assert row and json.loads(row[0])['income']=='-0.123456'
    assert bot.db.conn.execute('SELECT COUNT(*) FROM account_income_postings').fetchone()[0]==1

@pytest.mark.parametrize('armed_runtime',['BUY','SELL'],indirect=True)
def test_retired_exit_explicit_signed_retry(armed_runtime,monkeypatch):
    bot,ex,c,raw=opened(armed_runtime,monkeypatch)
    bot._exit_market(c,'MANUAL_EXIT')
    row=bot.db.conn.execute('SELECT * FROM exit_financial_state').fetchone();cid=row['client_id']
    post_count=sum(method=='POST' for method,_,_ in ex.calls)
    expected=json.loads(row['proof_json'])
    assert bot.recheck_retired_exit_financial(c.campaign_id,cid)==expected
    monkeypatch.setattr(bot.client,'raw_entry_trades',lambda *args:[])
    with pytest.raises(RuntimeError,match='ENTRY_TRADE_PAGE_INCOMPLETE'):
        bot.recheck_retired_exit_financial(c.campaign_id,cid)
    with bot.db.transaction(),pytest.raises(RuntimeError,match='RECONCILIATION_REQUIRED'):
        bot.db._require_resolved_risk_ledger()
    monkeypatch.setattr(bot.client,'raw_entry_trades',raw)
    assert bot.recheck_retired_exit_financial(c.campaign_id,cid)==expected
    assert bot.db.conn.execute('SELECT reason FROM exit_financial_state').fetchone()[0]==''
    assert bot.db.conn.execute('SELECT COUNT(*) FROM trades WHERE exit_time IS NOT NULL').fetchone()[0]==1
    assert sum(method=='POST' for method,_,_ in ex.calls)==post_count
