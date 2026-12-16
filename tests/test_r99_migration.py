"""Synthetic legacy columns using actual current DDL and real SQLite process death."""
import multiprocessing as mp
import os,sqlite3
import pytest
from db import Database
from test_futures_portfolio_risk_ledger import _campaign

COLS=('entry_client_order_id','exit_order_list_client_id','stop_price','take_profit_price','risk_pct','updated_at')

def old_database(path):
    db=Database(path)
    with db.transaction():
        c=_campaign('BTCUSDT',4,campaign_id='legacy',reservation_id='legacy-order')
        db.save_campaign(c)
        db.conn.execute("INSERT INTO trades(symbol,side,entry_price,quantity,fees) VALUES('BTCUSDT','BUY',101,0.125,0.01)")
        db.state_set('schema_version','7')
        for col in COLS:db.conn.execute('ALTER TABLE trades DROP COLUMN '+col)
        db.conn.execute('ALTER TABLE campaigns DROP COLUMN state_revision')
    db.conn.close()

def _migrate_death(path,phase):
    if phase=='BEFORE_COMMIT':
        class Interrupted(Database):
            def _migrate_trade_columns(self):
                super()._migrate_trade_columns();os._exit(79)
        Interrupted(path)
    Database(path);os._exit(79)

@pytest.mark.parametrize('phase',['BEFORE_COMMIT','AFTER_COMMIT'])
def test_legacy_columns_and_version_atomic_reopen(tmp_path,phase):
    path=str(tmp_path/'legacy.db');old_database(path)
    p=mp.get_context('spawn').Process(target=_migrate_death,args=(path,phase));p.start();p.join(15)
    if p.is_alive():p.kill();p.join();pytest.fail('timeout')
    assert p.exitcode==79
    c=sqlite3.connect(path)
    try:
        names={r[1] for r in c.execute('PRAGMA table_info(trades)')};owner_cols={r[1] for r in c.execute('PRAGMA table_info(campaigns)')}
        version=c.execute("SELECT value FROM bot_state WHERE key='schema_version'").fetchone()[0]
        if phase=='BEFORE_COMMIT':assert not set(COLS)&names and 'state_revision' not in owner_cols and version=='7'
        else:assert set(COLS)<=names and 'state_revision' in owner_cols and version=='8'
        assert c.execute("SELECT pending_risk_quote FROM campaigns WHERE campaign_id='legacy'").fetchone()[0]==4
        assert c.execute('SELECT quantity,fees FROM trades').fetchone()==(0.125,0.01)
        assert c.execute('PRAGMA integrity_check').fetchone()[0]=='ok'
    finally:c.close()
    for _ in range(2):
        db=Database(path)
        with db.transaction():
            assert db.get_campaign('legacy')['pending_risk_quote']==4
            v=db.r97_retained_commitment_view();assert v['retained']>=4 and v['blockers']
            assert db.conn.execute("SELECT count(*) FROM campaign_events WHERE event='R99_CLOSURE_WITNESS'").fetchone()[0]==0
        db.conn.close()

def _migrate_worker(path,barrier,q):
    barrier.wait(15)
    try:
        db=Database(path);q.put((db.state_get('schema_version'),db.get_campaign('legacy')['pending_risk_quote']));db.conn.close()
    except Exception as e:q.put(('ERROR',str(e)))


def test_concurrent_legacy_migration_preserves_data(tmp_path):
    path=str(tmp_path/'legacy.db');old_database(path)
    ctx=mp.get_context('spawn');b=ctx.Barrier(4);q=ctx.Queue()
    ps=[ctx.Process(target=_migrate_worker,args=(path,b,q)) for _ in range(4)]
    try:
        for p in ps:p.start()
        results=[q.get(timeout=30) for p in ps]
        for p in ps:p.join(10);assert p.exitcode==0
    finally:
        for p in ps:
            if p.is_alive():p.kill();p.join()
    assert results==[('8',4.0)]*4
    db=Database(path)
    try:
        assert db.conn.execute('PRAGMA integrity_check').fetchone()[0]=='ok'
        assert db.conn.execute('SELECT quantity,fees FROM trades').fetchone()[:]==(0.125,0.01)
    finally:db.conn.close()
