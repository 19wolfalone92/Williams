"""Use actual runtime and HTTP client up to a local session transport. No exchange I/O."""
import json
import sqlite3
import pytest
import requests
from binance_futures_client import BinanceFuturesClient
from test_futures_order_lifecycle import half_margin_entry, isolate_source_for_legacy_transport_fixtures

@pytest.mark.parametrize('side',['BUY','SELL'])
@pytest.mark.parametrize('change',['OUTBOX','STATUS'])
def test_changed_dispatch_evidence_at_http_boundary_keeps_reserve(half_margin_entry,monkeypatch,side,change):
    bot,ex,candidate=half_margin_entry
    # The fixture's synthetic signal deliberately tests transport, not source candles.
    monkeypatch.setattr('futures_williams_runtime.verify_tc2_transport_receipt',lambda *a,**k:None)
    posted=[]
    def request(method,path,params=None,signed=False):
        if method=='POST' and path=='/fapi/v1/algoOrder' and not (params or {}).get('closePosition'):
            dbpath=bot.db.conn.execute('PRAGMA database_list').fetchone()['file']
            with sqlite3.connect(dbpath) as other:
                row=other.execute("SELECT intent_id,status FROM execution_intents WHERE purpose='CAMPAIGN_ENTRY'").fetchone()
                assert row[1]=='DISPATCHING'
                if change=='OUTBOX':other.execute("UPDATE execution_events SET payload_json='{}' WHERE intent_id=? AND event='OUTBOX_PREPARED'",(row[0],))
                else:other.execute("UPDATE execution_intents SET status='AMBIGUOUS' WHERE intent_id=?",(row[0],))
            return BinanceFuturesClient._request(bot.client,method,path,params,signed)
        return ex.request(method,path,params,signed)
    def session_request(method,url,**kwargs):
        posted.append((method,url))
        result=ex.request(method,'/fapi/v1/algoOrder',kwargs['params'],True)
        response=requests.Response();response.status_code=200;response._content=json.dumps(result).encode();return response
    monkeypatch.setattr(bot.client,'_request',request)
    monkeypatch.setattr(bot.client.session,'request',session_request)
    with pytest.raises(RuntimeError,match='DISPATCH_EVIDENCE_CHANGED'):
        bot._arm_entry(candidate(side))
    assert posted==[]
    assert bot.db.campaign_risk_reserved_quote()>0
    assert bot.db.conn.execute("SELECT status FROM execution_intents WHERE purpose='CAMPAIGN_ENTRY'").fetchone()[0]=='AMBIGUOUS'
    assert bot.db.conn.execute('PRAGMA integrity_check').fetchone()[0]=='ok'
