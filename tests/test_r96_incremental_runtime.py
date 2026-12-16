"""Offline actual runtime + SQLite. Research switch, existing mock transport."""
import json
from fractions import Fraction
import pytest
from test_futures_order_lifecycle import armed_runtime, isolate_source_for_legacy_transport_fixtures

@pytest.mark.parametrize('armed_runtime',['BUY','SELL'],indirect=True)
def test_r96_partial_before_cancel_failure(armed_runtime,monkeypatch):
    bot,exchange,armed=armed_runtime;bot.r96_financial_research=True
    exchange.fill_entry(.5)
    original=bot.client.raw_entry_trades
    rows=original(exchange.symbol,'42')
    monkeypatch.setattr(bot,'_cancel',lambda *a,**k: (_ for _ in ()).throw(RuntimeError('mock timeout before cancel confirmation')))
    first=bot._reconcile_pending()[0]
    assert first['state']=='RECONCILE_REQUIRED'
    assert bot.db.conn.execute('SELECT COUNT(*) FROM entry_financial_trades').fetchone()[0]==1
    p=bot.db.conn.execute("SELECT payload_json FROM campaign_events WHERE event='R96_ENTRY_INCREMENTAL' ORDER BY id DESC LIMIT 1").fetchone()
    v=json.loads(p['payload_json'])['projection']
    assert Fraction(v['qty'])==Fraction(rows[0]['qty'])
    assert Fraction(v['pending'])>0 and Fraction(v['filled'])>0
    assert bot.db.state_get('r96_incremental_research')=='BLOCK_NEW_RISK'
    with bot.db.transaction(),pytest.raises(RuntimeError,match='R96_EXACT_LEDGER_RESEARCH_NO_NEW_RISK'):
        bot.db._require_resolved_risk_ledger()
    before=bot.db.conn.execute("SELECT COUNT(*) FROM campaign_events WHERE event='R96_ENTRY_INCREMENTAL'").fetchone()[0]
    bot._reconcile_pending()
    assert bot.db.conn.execute("SELECT COUNT(*) FROM campaign_events WHERE event='R96_ENTRY_INCREMENTAL'").fetchone()[0]==before
    assert bot.db.conn.execute('SELECT COUNT(*) FROM entry_financial_trades').fetchone()[0]==1

@pytest.mark.parametrize('armed_runtime',['BUY','SELL'],indirect=True)
def test_r96_missing_page_preserves_observed_commitment(armed_runtime,monkeypatch):
    bot,exchange,armed=armed_runtime;bot.r96_financial_research=True
    exchange.fill_entry(.5)
    monkeypatch.setattr(bot,'_cancel',lambda *a,**k: (_ for _ in ()).throw(RuntimeError('mock timeout before cancel confirmation')))
    with monkeypatch.context() as m:
        m.setattr(bot.client,'raw_entry_trades',lambda *a,**k: (_ for _ in ()).throw(OSError('mock read timeout')))
        bot._reconcile_pending()
    event=bot.db.conn.execute("SELECT payload_json FROM campaign_events WHERE event='R96_ENTRY_INCREMENTAL' ORDER BY id DESC LIMIT 1").fetchone()
    a=json.loads(event['payload_json'])
    p=a['projection'];assert Fraction(p['unpriced_qty'])>0
    assert Fraction(p['total'])==Fraction(a['plan']['risk_quote'])
    assert a['reason']=='ENTRY_TRADE_SIGNED_PAGE_UNAVAILABLE'
    bot._reconcile_pending()
    event=bot.db.conn.execute("SELECT payload_json FROM campaign_events WHERE event='R96_ENTRY_INCREMENTAL' ORDER BY id DESC LIMIT 1").fetchone()
    a=json.loads(event['payload_json']);assert Fraction(a['projection']['unpriced_qty'])==0 and a['reason']=='ENTRY_TRADE_NONTERMINAL_RECONCILIATION_REQUIRED'
