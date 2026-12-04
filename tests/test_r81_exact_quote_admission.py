"""Strict new-risk admission, on the real published SQLite production store.
Does not certify exchange sequencing or continuous mark-to-market compliance.
"""
import concurrent.futures
import threading
from decimal import Decimal

import pytest
from db import Database
from test_futures_portfolio_risk_ledger import _campaign


def reserve(db, c, equity=5000):
    return db.reserve_campaign_risk(c, equity_quote=equity, portfolio_limit_pct=.006)


def transport(db, symbol, amount, equity=5000):
    return db.require_campaign_quote_risk(campaign_id=f'campaign-{symbol}',
        reservation_id=f'client-{symbol}', expected_pending_quote=amount,
        equity_quote=equity, portfolio_limit_pct=.006,
        campaign_limit_pct=.006, entry_limit_pct=.0025)


@pytest.mark.parametrize('delta', [1e-10, 1e-9, 1e-8])
def test_exact_reservation_rejects_small_positive_excess(tmp_path, delta):
    db = Database(str(tmp_path/'ledger.sqlite3'))
    reserve(db, _campaign('BTCUSDT', 10))
    reserve(db, _campaign('ETHUSDT', 10))
    with pytest.raises(RuntimeError, match='PORTFOLIO_RISK_RESERVATION_EXCEEDED'):
        reserve(db, _campaign('SOLUSDT', 10+delta))
    assert db.get_campaign('campaign-SOLUSDT') is None
    assert db.campaign_risk_reserved_quote() == 20


def test_exact_signed_equity_recheck_does_not_release_existing_liability(tmp_path):
    db = Database(str(tmp_path/'ledger.sqlite3'))
    for s in ('BTCUSDT','ETHUSDT','SOLUSDT'): reserve(db,_campaign(s,10))
    assert Decimal(transport(db,'SOLUSDT',10)['portfolio_usdt']) == 30
    with pytest.raises(RuntimeError, match='QUOTE_RISK_LEDGER_PORTFOLIO_CAP'):
        transport(db,'SOLUSDT',10,Decimal('4999.9999999999'))
    assert db.campaign_risk_reserved_quote() == 30


@pytest.mark.parametrize('field', ['position_state', 'campaign_state'])
def test_unresolved_other_writer_blocks_reserve_and_transport_after_restart(tmp_path, field):
    path=str(tmp_path/'ledger.sqlite3')
    a,b=Database(path),Database(path)
    c=_campaign('BTCUSDT',10); reserve(a,c)
    if field=='position_state': b.state_set('position_state:ETHUSDT','RECONCILE_REQUIRED')
    else:
        c['reconciliation_state']='REQUIRED'; a.save_campaign(c)
    a.conn.close(); a=Database(path)
    with pytest.raises(RuntimeError, match='QUOTE_RISK_LEDGER_RECONCILIATION_REQUIRED'):
        reserve(a,_campaign('SOLUSDT',1))
    with pytest.raises(RuntimeError, match='QUOTE_RISK_LEDGER_RECONCILIATION_REQUIRED'):
        transport(a,'BTCUSDT',10)
    assert a.campaign_risk_reserved_quote()==10


def test_same_symbol_concurrent_distinct_owner_rejected_atomically(tmp_path):
    path=str(tmp_path/'ledger.sqlite3'); dbs=[Database(path) for _ in range(12)]
    b=threading.Barrier(len(dbs))
    def run(i):
        c=_campaign('BTCUSDT',1,campaign_id=f'c{i}',reservation_id=f'r{i}')
        b.wait(10)
        try: reserve(dbs[i],c); return True
        except RuntimeError as e:
            assert 'PORTFOLIO_RISK_SYMBOL_ALREADY_OWNED' in str(e); return False
    with concurrent.futures.ThreadPoolExecutor(max_workers=len(dbs)) as pool:
        results=list(pool.map(run,range(len(dbs))))
    assert sum(results)==1
    assert dbs[0].campaign_risk_reserved_quote()==1
    assert len(dbs[0].open_campaigns())==1
    for db in dbs: db.conn.close()


def test_exact_limit_cannot_be_rounded_down_into_configured_maximum(tmp_path):
    db=Database(str(tmp_path/'ledger.sqlite3'))
    with pytest.raises(RuntimeError, match='PORTFOLIO_RISK_RESERVATION_INPUTS_UNPROVEN'):
        db.reserve_campaign_risk(_campaign('BTCUSDT',1),equity_quote=5000,
            portfolio_limit_pct=Decimal('0.00600000000000000000001'))
    assert db.campaign_risk_reserved_quote()==0


@pytest.mark.parametrize('which',['reserve','transport'])
def test_excessive_decimal_precision_fails_closed_before_cap_comparison(tmp_path, which):
    db=Database(str(tmp_path/'ledger.sqlite3'))
    # Below 5000, but at unbounded precision. A finite arithmetic context
    # must not round this value into authorization at the cap.
    equity=Decimal('4999.'+'9'*1100)
    if which=='reserve':
        with pytest.raises(RuntimeError,match='PORTFOLIO_RISK_RESERVATION_INPUTS_UNPROVEN'):
            reserve(db,_campaign('BTCUSDT',30),equity)
    else:
        for s in ('BTCUSDT','ETHUSDT','SOLUSDT'): reserve(db,_campaign(s,10))
        with pytest.raises(RuntimeError,match='QUOTE_RISK_LEDGER_UNPROVEN'):
            transport(db,'SOLUSDT',10,equity)
        assert db.campaign_risk_reserved_quote()==30
