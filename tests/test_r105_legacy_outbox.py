"""Offline MockExchange only. No Spot/Futures deployment authorization."""
import pytest
from db import Database
from mock_exchange import MockExchange
from test_campaign_execution import service,signal
from campaign_model import SignalType,SignalRole
from campaign_execution import CampaignExecutionService,CampaignExecutionError

def test_prepare_fault_rolls_back_owner_campaign_and_signal(tmp_path,monkeypatch):
    monkeypatch.setenv('BINANCE_MARKET','spot')
    path=str(tmp_path/'db.sqlite');db=Database(path);client=MockExchange();svc=service(db,client)
    spec=signal()
    def fail(*a,**k):raise RuntimeError('fault before commit')
    monkeypatch.setattr(db,'prepare_campaign_intent',fail)
    with pytest.raises(RuntimeError,match='fault before commit'):
        svc.arm_initial_entry(spec,equity_quote=10000,candidate_risk_pct=.004)
    fresh=Database(path);assert fresh.state_get('entry_client_order_id:BTCUSDT') is None
    assert not fresh.open_campaigns() and fresh.campaign_risk_reserved_quote()==0
    assert fresh.conn.execute('SELECT COUNT(*) FROM execution_intents').fetchone()[0]==0
    assert fresh.conn.execute('SELECT COUNT(*) FROM campaign_signals').fetchone()[0]==0
    assert not client.open_orders('BTCUSDT')

def test_outbox_committed_before_mock_transport(tmp_path,monkeypatch):
    monkeypatch.setenv('BINANCE_MARKET','spot');path=str(tmp_path/'db.sqlite');db=Database(path);client=MockExchange();svc=service(db,client)
    old=client.order_safe;observed=[]
    def inspect(*args,**kwargs):
        fresh=Database(path);row=fresh.conn.execute("SELECT * FROM execution_intents WHERE purpose='CAMPAIGN_ENTRY'").fetchone()
        assert row['status']=='DISPATCHING';assert fresh.campaign_risk_reserved_quote()>0
        assert fresh.conn.execute("SELECT count(*) FROM execution_events WHERE event='OUTBOX_PREPARED'").fetchone()[0]==1
        assert fresh.state_get('entry_client_order_id:BTCUSDT')==row['client_order_id'];observed.append(row['client_order_id']);return old(*args,**kwargs)
    monkeypatch.setattr(client,'order_safe',inspect);r=svc.arm_initial_entry(signal(),equity_quote=10000,candidate_risk_pct=.004)
    assert observed==[r['client_order_id']]
    assert db.conn.execute("SELECT status FROM execution_intents WHERE purpose='CAMPAIGN_ENTRY'").fetchone()[0]=='SUBMITTED'

def test_spot_adapter_still_rejected_in_futures_mode(tmp_path,monkeypatch):
    monkeypatch.setenv('BINANCE_MARKET','futures')
    with pytest.raises(RuntimeError,match='disabled in Futures'):
        CampaignExecutionService(MockExchange(),Database(str(tmp_path/'db.sqlite')))

def test_add_on_prepare_receipt(tmp_path,monkeypatch):
    monkeypatch.setenv('BINANCE_MARKET','spot');db=Database(str(tmp_path/'db.sqlite'));client=MockExchange();svc=service(db,client)
    svc.arm_initial_entry(signal(trigger=101),equity_quote=10000,candidate_risk_pct=.004);client.set_price('BTCUSDT',101.5);svc.reconcile_pending_entries()
    r=svc.arm_add_on(signal(SignalType.SUPER_AO,SignalRole.ADD_ON,bar=200,trigger=103),equity_quote=10000,candidate_risk_pct=.001)
    row=db.conn.execute("SELECT status,client_order_id FROM execution_intents WHERE purpose='CAMPAIGN_ADD_ON'").fetchone()
    assert row['status']=='SUBMITTED' and row['client_order_id']==r['client_order_id']
    assert db.conn.execute("SELECT count(*) FROM execution_events WHERE event='OUTBOX_PREPARED'").fetchone()[0]==2
