"""Actual outbox, runtime fixture and independent SQLite processes; no network."""
from dataclasses import replace
import multiprocessing as mp
import os
import sqlite3
import pytest
from db import Database
from test_futures_order_lifecycle import half_margin_entry, isolate_source_for_legacy_transport_fixtures


def prepared(half_margin_entry, monkeypatch, side):
    bot,exchange,candidate=half_margin_entry
    captured=[]
    path=bot.db.conn.execute('PRAGMA database_list').fetchone()['file']+'.before_dispatch'
    def interrupted(intent,*args,**kwargs):
        captured.append(intent)
        assert bot.db.save_execution_intent(intent,'PENDING') is True
        # Preserve the exact pre-transport DB. The outer exception handler
        # subsequently changes its live state to RECONCILE_REQUIRED.
        with sqlite3.connect(path) as target:
            bot.db.conn.backup(target)
        raise RuntimeError('stop before transport')
    monkeypatch.setattr(bot,'_submit',interrupted)
    with pytest.raises(RuntimeError,match='stop before transport'):
        bot._arm_entry(candidate(side))
    intent=captured[0]
    bot.db.conn.close();bot.db=Database(path);bot.engine.db=bot.db;bot.execution_barrier.db=bot.db
    with bot.db.transaction():bot.db._require_resolved_risk_ledger()
    return bot,exchange,intent

@pytest.mark.parametrize('side',['BUY','SELL'])
@pytest.mark.parametrize('change',['quantity','outbox'])
def test_dispatch_rechecks_full_prepared_identity(half_margin_entry,monkeypatch,side,change):
    bot,ex,intent=prepared(half_margin_entry,monkeypatch,side)
    if change=='quantity':
        changed=replace(intent,quantity='999999')
    else:
        changed=intent
        bot.db.conn.execute("UPDATE execution_events SET payload_json='{}' WHERE intent_id=? AND event='OUTBOX_PREPARED'",(intent.intent_id,));bot.db.conn.commit()
    assert bot.db.save_execution_intent(changed,'DISPATCHING') is False
    assert bot.db.conn.execute('SELECT status FROM execution_intents WHERE intent_id=?',(intent.intent_id,)).fetchone()[0]=='PENDING'
    assert bot.db.campaign_risk_reserved_quote()>0
    assert not any(m=='POST' and p.endswith('algoOrder') for m,p,_ in ex.calls)


def _claim(path,intent,barrier,queue):
    db=Database(path);barrier.wait(20)
    queue.put(db.save_execution_intent(intent,'DISPATCHING'));db.conn.close()

@pytest.mark.parametrize('workers',[2,4])
def test_dispatch_claim_race(half_margin_entry,monkeypatch,workers):
    bot,ex,intent=prepared(half_margin_entry,monkeypatch,'BUY' if workers==2 else 'SELL')
    path=bot.db.conn.execute('PRAGMA database_list').fetchone()['file']
    ctx=mp.get_context('spawn');b=ctx.Barrier(workers);q=ctx.Queue()
    ps=[ctx.Process(target=_claim,args=(path,intent,b,q)) for _ in range(workers)]
    try:
        for p in ps:p.start()
        results=[q.get(timeout=30) for p in ps]
        for p in ps:p.join(10);assert p.exitcode==0
    finally:
        for p in ps:
            if p.is_alive():p.kill();p.join()
    assert results.count(True)==1
    assert bot.db.conn.execute('SELECT status FROM execution_intents WHERE intent_id=?',(intent.intent_id,)).fetchone()[0]=='DISPATCHING'
    assert bot.db.conn.execute('PRAGMA integrity_check').fetchone()[0]=='ok'
    assert bot.db.campaign_risk_reserved_quote()>0
    print('independent dispatch CAS workers',workers,'accepted',results.count(True))


def _death(path,intent,phase):
    db=Database(path)
    if phase=='BEFORE_COMMIT':
        with db.transaction():
            assert db.save_execution_intent(intent,'DISPATCHING') is True
            os._exit(79)
    assert db.save_execution_intent(intent,'DISPATCHING') is True
    os._exit(79)

@pytest.mark.parametrize('phase',['BEFORE_COMMIT','AFTER_COMMIT'])
def test_dispatch_process_death_preserves_reservation(half_margin_entry,monkeypatch,phase):
    bot,ex,intent=prepared(half_margin_entry,monkeypatch,'BUY')
    path=bot.db.conn.execute('PRAGMA database_list').fetchone()['file']
    before=bot.db.campaign_risk_reserved_quote()
    p=mp.get_context('spawn').Process(target=_death,args=(path,intent,phase));p.start();p.join(15)
    if p.is_alive():p.kill();p.join();pytest.fail('timeout')
    assert p.exitcode==79
    reopened=Database(path)
    try:
        conn=reopened.conn
        status=conn.execute('SELECT status FROM execution_intents WHERE intent_id=?',(intent.intent_id,)).fetchone()[0]
        assert status==('PENDING' if phase=='BEFORE_COMMIT' else 'DISPATCHING')
        assert conn.execute('PRAGMA integrity_check').fetchone()[0]=='ok'
    finally:reopened.conn.close()
    assert bot.db.campaign_risk_reserved_quote()==before
    if phase=='AFTER_COMMIT':assert bot.db.save_execution_intent(intent,'DISPATCHING') is False

@pytest.mark.parametrize('flag,value',[('entry_fill_conflict:BTCUSDT','RECONCILIATION_REQUIRED'),('r96_incremental_research','BLOCK_NEW_RISK'),('kill_switch_latched','true'),('entry_admission_paused','true')])
def test_dispatch_claim_rechecks_durable_fence(half_margin_entry,monkeypatch,flag,value):
    bot,ex,intent=prepared(half_margin_entry,monkeypatch,'SELL')
    path=bot.db.conn.execute('PRAGMA database_list').fetchone()['file']
    other=Database(path)
    try:other.state_set(flag,value)
    finally:other.conn.close()
    assert bot.db.save_execution_intent(intent,'DISPATCHING') is False
    assert bot.db.conn.execute('SELECT status FROM execution_intents WHERE intent_id=?',(intent.intent_id,)).fetchone()[0]=='PENDING'
    assert bot.db.campaign_risk_reserved_quote()>0
