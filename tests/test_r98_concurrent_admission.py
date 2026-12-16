"""Independent SQLite connections/processes; no transport or live exchange."""
import multiprocessing as mp
from fractions import Fraction as F
import os
import pytest
from db import Database
from test_futures_portfolio_risk_ledger import _campaign


def _reserve(db,c,equity='5000'):
    return db.reserve_campaign_risk(c,equity_quote=equity,portfolio_limit_pct='0.006')

@pytest.mark.parametrize('fault',['EQUITY','RECONCILIATION'])
def test_old_receipt_requires_fresh_gate(tmp_path,fault):
    p=str(tmp_path/'risk.db');db=Database(p);c=_campaign('BTCUSDT',4)
    _reserve(db,c)
    if fault=='RECONCILIATION':db.state_set('entry_fill_conflict:BTCUSDT','RECONCILIATION_REQUIRED')
    with pytest.raises(RuntimeError,match='PORTFOLIO_RISK_RESERVATION_EXCEEDED' if fault=='EQUITY' else 'QUOTE_RISK_LEDGER_RECONCILIATION_REQUIRED'):
        _reserve(db,c,'500' if fault=='EQUITY' else '5000')
    assert db.campaign_risk_reserved_quote()==4
    assert db.conn.execute("SELECT COUNT(*) FROM campaign_events WHERE event='RESERVE'").fetchone()[0]==1
    db.conn.close()


def worker(path,symbols,barrier,queue,retry=None):
    db=Database(path);barrier.wait(timeout=20);result=[]
    for symbol in symbols:
        c=retry.copy() if retry else _campaign(symbol,2.1)
        try:_reserve(db,c);result.append((symbol,'ACCEPT'))
        except RuntimeError as e:result.append((symbol,str(e)))
    queue.put(result);db.conn.close()

def run_workers(path,groups,retry=None):
    ctx=mp.get_context('spawn');b=ctx.Barrier(len(groups));q=ctx.Queue()
    ps=[ctx.Process(target=worker,args=(path,g,b,q,retry)) for g in groups]
    try:
        for p in ps:p.start()
        rows=[item for _ in ps for item in q.get(timeout=30)]
        for p in ps:p.join(10);assert p.exitcode==0
        return rows
    finally:
        for p in ps:
            if p.is_alive():p.kill();p.join()

def test_actual_processes_compete_for_fifteen_symbol_cap(tmp_path):
    path=str(tmp_path/'risk.db');db=Database(path)
    syms='BTC ETH BNB SOL XRP DOGE ADA LINK AVAX LTC SUI NEAR DOT TRX BCH'.split()
    rows=run_workers(path,[[s+'USDT' for s in syms[i::4]] for i in range(4)])
    assert len(rows)==15
    assert sum(r=='ACCEPT' for _,r in rows)==14
    assert all(r=='ACCEPT' or r.startswith('PORTFOLIO_RISK_RESERVATION_EXCEEDED') for _,r in rows)
    total=sum(F(str(x['pending_risk_quote'])) for x in db.open_campaigns())
    assert total==F('29.4') and total<=30
    assert db.conn.execute("SELECT count(*) FROM campaign_events WHERE event='RESERVE'").fetchone()[0]==14
    assert db.conn.execute('PRAGMA integrity_check').fetchone()[0]=='ok'
    print('process admission: attempts=15 accepted=14 rejected=1 total='+str(total))
    db.conn.close()

def test_actual_processes_retry_cannot_bypass_persistent_research_fence(tmp_path):
    path=str(tmp_path/'risk.db');db=Database(path);c=_campaign('BTCUSDT',4);_reserve(db,c)
    db.state_set('r96_incremental_research','BLOCK_NEW_RISK')
    rows=run_workers(path,[['BTCUSDT'] for _ in range(4)],retry=c)
    assert len(rows)==4 and all('R96_EXACT_LEDGER_RESEARCH_NO_NEW_RISK' in r for _,r in rows)
    assert db.campaign_risk_reserved_quote()==4
    assert db.conn.execute("SELECT count(*) FROM campaign_events WHERE event='RESERVE'").fetchone()[0]==1
    assert db.conn.execute('PRAGMA integrity_check').fetchone()[0]=='ok';db.conn.close()

def _death(path,phase):
    db=Database(path);c=_campaign('BTCUSDT',4)
    if phase=='BEFORE_COMMIT':
        original=db.log_campaign_event
        def log(*a,**kw):
            v=original(*a,**kw)
            if len(a)>1 and a[1]=='RESERVE':os._exit(79)
            return v
        db.log_campaign_event=log
    _reserve(db,c);os._exit(79 if phase=='AFTER_COMMIT' else 80)

@pytest.mark.parametrize('phase',['BEFORE_COMMIT','AFTER_COMMIT'])
def test_os_death_at_reservation_transaction(tmp_path,phase):
    path=str(tmp_path/'risk.db');db=Database(path);db.conn.close()
    p=mp.get_context('spawn').Process(target=_death,args=(path,phase));p.start();p.join(15)
    if p.is_alive():p.kill();p.join();pytest.fail('timeout')
    assert p.exitcode==79
    db=Database(path);c=_campaign('BTCUSDT',4);row=db.get_campaign(c['campaign_id'])
    if phase=='BEFORE_COMMIT':assert row is None
    else:assert row is not None;c['state_revision']=row['state_revision']
    _reserve(db,c);assert db.campaign_risk_reserved_quote()==4
    assert db.conn.execute("SELECT count(*) FROM campaign_events WHERE event='RESERVE'").fetchone()[0]==1
    assert db.conn.execute('PRAGMA integrity_check').fetchone()[0]=='ok';db.conn.close()
