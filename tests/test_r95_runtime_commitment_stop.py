"""Offline real Python runtime/SQLite, existing mock transport only."""
from fractions import Fraction as F
import pytest
from test_futures_order_lifecycle import armed_runtime, isolate_source_for_legacy_transport_fixtures

@pytest.mark.parametrize('armed_runtime',['BUY','SELL'],indirect=True)
def test_r95_original_commitment_survives_stop_and_recovery(armed_runtime):
    bot,exchange,armed=armed_runtime
    initial=bot.engine.load_campaign(armed['campaign_id']); budget=F(str(initial.pending_risk_quote))
    exchange.fill_entry(); assert bot._reconcile_pending()[0]['state']=='OPEN'
    owner=bot.engine.load_campaign(armed['campaign_id']); before=F(str(owner.open_risk_quote))
    assert before>=budget
    exchange.price=103 if owner.side=='BUY' else 97
    assert bot._replace_protection(owner,96 if owner.side=='BUY' else 104)
    assert bot.recover()['ok']
    owner=bot.engine.load_campaign(armed['campaign_id']); assert F(str(owner.open_risk_quote))==before
    assert F(str(owner.tags['actual_risk_audit']['measured_quote']))<before

@pytest.mark.parametrize('armed_runtime',['BUY','SELL'],indirect=True)
@pytest.mark.parametrize('mutation',['old_response','wrong_id'])
def test_r95_replacement_requires_exact_new_exchange_identity(armed_runtime,monkeypatch,mutation):
    bot,exchange,armed=armed_runtime;exchange.fill_entry();assert bot._reconcile_pending()[0]['state']=='OPEN'
    owner=bot.engine.load_campaign(armed['campaign_id']);old_id=owner.tags['protective_order_id'];old_stop=owner.current_stop_price
    new_stop=96 if owner.side=='BUY' else 104
    exchange.price=103 if owner.side=='BUY' else 97
    original=bot.client.get_order
    old=original(owner.symbol,order_id=old_id,conditional=True)
    def mutate(*a,**kw):
        r=original(*a,**kw)
        if kw.get('conditional') and str(kw.get('order_id'))=='algo:3':
            if mutation=='old_response':return dict(old)
            return {**r,'orderId':old_id}
        return r
    monkeypatch.setattr(bot.client,'get_order',mutate)
    with pytest.raises(RuntimeError,match='replacement protection was not confirmed'):
        bot._replace_protection(owner,new_stop)
    saved=bot.engine.load_campaign(armed['campaign_id'])
    assert saved.current_stop_price==old_stop and saved.tags['protective_order_id']==old_id
    assert exchange.algos[2]['algoStatus']=='NEW'
    assert saved.tags['pending_protection_client_id']
    assert not any(m=='DELETE' and p.endswith('algoOrder') and str(q.get('algoId'))=='2' for m,p,q in exchange.calls)

@pytest.mark.parametrize('armed_runtime',['BUY','SELL'],indirect=True)
@pytest.mark.parametrize('allow_same',[False,True])
def test_r95_normalized_stop_cannot_duplicate_or_widen(armed_runtime,allow_same):
    bot,exchange,armed=armed_runtime;exchange.fill_entry();assert bot._reconcile_pending()[0]['state']=='OPEN'
    owner=bot.engine.load_campaign(armed['campaign_id']);old=owner.current_stop_price; sign=1 if owner.side=='BUY' else -1
    # Unapproved same-grid replacement, or a request that would widen by a tick.
    raw=old+sign*(.01 if not allow_same else -.01)
    before=len(exchange.algos)
    assert bot._replace_protection(owner,raw,allow_same_price=allow_same) is False
    assert len(exchange.algos)==before and exchange.algos[2]['algoStatus']=='NEW'

@pytest.mark.parametrize('armed_runtime',['BUY','SELL'],indirect=True)
def test_r95_partial_cancel_terminal_signed_commitment(armed_runtime,monkeypatch):
    bot,exchange,armed=armed_runtime
    initial=bot.engine.load_campaign(armed['campaign_id']); budget=F(str(initial.pending_risk_quote))
    exchange.fill_entry(.5)
    original=exchange.request
    def terminal_cancel(method,path,params=None,**kwargs):
        if method=='DELETE' and path.endswith('/order') and exchange.orders[42]['status']=='PARTIALLY_FILLED':
            exchange.orders[42]['status']='CANCELED'
        return original(method,path,params,**kwargs)
    monkeypatch.setattr(bot.client,'_request',terminal_cancel)
    result=bot._reconcile_pending()[0]
    assert result['state']=='OPEN',result
    owner=bot.engine.load_campaign(armed['campaign_id']); record=owner.tags['r95_entry_commitments'][armed['client_order_id']]
    assert F(record['qty'])==F(str(exchange.orders[42]['executedQty']))
    assert F(record['filled'])>=budget*F(record['qty'])/F(record['planned_qty'])
    assert F(record['filled'])<budget and owner.pending_risk_quote==0
    assert bot.recover()['ok']
    owner=bot.engine.load_campaign(armed['campaign_id']); assert owner.tags['r95_entry_commitments'][armed['client_order_id']]==record

@pytest.mark.parametrize('armed_runtime',['BUY','SELL'],indirect=True)
@pytest.mark.parametrize('fault_sql',[
    "CREATE TRIGGER r95_fault BEFORE INSERT ON retired_entry_orders BEGIN SELECT RAISE(ABORT,'R95 injected retirement failure'); END",
    "CREATE TRIGGER r95_fault BEFORE UPDATE ON campaigns WHEN NEW.tags_json LIKE '%r95_filled_commitment_exact%' BEGIN SELECT RAISE(ABORT,'R95 injected campaign write failure'); END",
    "CREATE TRIGGER r95_fault BEFORE DELETE ON bot_state WHEN OLD.key GLOB 'entry_fill_audit:*' BEGIN SELECT RAISE(ABORT,'R95 injected latch deletion failure'); END",
])
def test_r95_commitment_finalization_rollback(armed_runtime,monkeypatch,fault_sql):
    from test_r82_entry_financial import interrupt_at_protected_marker
    bot,exchange,armed=armed_runtime
    owner,receipt=interrupt_at_protected_marker(bot,exchange,armed,monkeypatch)
    before=owner.open_risk_quote; cid=armed['client_order_id']
    bot.db.conn.execute(fault_sql);bot.db.conn.commit()
    assert not bot.recover()['ok']
    owner=bot.engine.load_campaign(armed['campaign_id'])
    assert owner.open_risk_quote==before and 'r95_entry_commitments' not in owner.tags
    assert bot.db.state_get('entry_fill_audit:'+exchange.symbol)==cid
    assert bot.db.conn.execute('SELECT COUNT(*) FROM retired_entry_orders').fetchone()[0]==0
    assert bot.db.conn.execute('SELECT COUNT(*) FROM entry_financial_trades').fetchone()[0]==1
    assert any(o.get('closePosition')=='true' and o['algoStatus']=='NEW' for o in exchange.algos.values())
    bot.db.conn.execute('DROP TRIGGER r95_fault');bot.db.conn.commit()
    assert bot.recover()['ok']
    owner=bot.engine.load_campaign(armed['campaign_id']);assert cid in owner.tags['r95_entry_commitments']
    assert bot.db.conn.execute('SELECT COUNT(*) FROM retired_entry_orders').fetchone()[0]==1
    assert bot.db.conn.execute('SELECT COUNT(*) FROM entry_financial_trades').fetchone()[0]==1
    assert not bot._pending_entries()

@pytest.mark.parametrize('armed_runtime',['BUY','SELL'],indirect=True)
def test_r95_recovery_rejects_mutated_confirmed_protection_id(armed_runtime,monkeypatch):
    bot,exchange,armed=armed_runtime;exchange.fill_entry();assert bot._reconcile_pending()[0]['state']=='OPEN'
    owner=bot.engine.load_campaign(armed['campaign_id']);old_id=owner.tags['protective_order_id']
    original=bot.client.open_orders
    def mutate(*a,**kw):
        return [{**o,'orderId':'algo:999'} if str(o.get('orderId'))==old_id else o for o in original(*a,**kw)]
    monkeypatch.setattr(bot.client,'open_orders',mutate)
    assert not bot.recover()['ok']
    saved=bot.engine.load_campaign(armed['campaign_id']);assert saved.tags['protective_order_id']==old_id
    assert exchange.algos[2]['algoStatus']=='NEW'

@pytest.mark.parametrize('armed_runtime',['BUY','SELL'],indirect=True)
def test_r95_confirmation_journal_and_campaign_rollback_together(armed_runtime):
    bot,exchange,armed=armed_runtime;exchange.fill_entry();assert bot._reconcile_pending()[0]['state']=='OPEN'
    owner=bot.engine.load_campaign(armed['campaign_id']);old_id=owner.tags['protective_order_id']
    exchange.price=103 if owner.side=='BUY' else 97
    bot.db.conn.execute("CREATE TRIGGER r95_stop_fault BEFORE UPDATE ON campaigns WHEN NEW.tags_json LIKE '%\"protective_order_id\": \"algo:3\"%' BEGIN SELECT RAISE(ABORT,'R95 confirmation commit failure'); END");bot.db.conn.commit()
    with pytest.raises(Exception,match='R95 confirmation commit failure'):
        bot._replace_protection(owner,96 if owner.side=='BUY' else 104)
    saved=bot.engine.load_campaign(armed['campaign_id']);assert saved.tags['protective_order_id']==old_id
    assert bot.db.conn.execute("SELECT COUNT(*) FROM campaign_orders WHERE order_id='algo:3' AND purpose='PROTECTION'").fetchone()[0]==0
    assert exchange.algos[2]['algoStatus']=='NEW' and exchange.algos[3]['algoStatus']=='NEW'
