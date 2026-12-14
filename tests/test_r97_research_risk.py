"""Actual runtime/SQLite with the existing offline mock, no external orders."""
from fractions import Fraction as F
import json
import pytest
from test_futures_order_lifecycle import armed_runtime, isolate_source_for_legacy_transport_fixtures

@pytest.mark.parametrize('armed_runtime',['BUY','SELL'],indirect=True)
def test_unknown_partial_exit_retains_commitment_and_fences(armed_runtime):
    bot,exchange,armed=armed_runtime
    bot.r96_financial_research=True
    exchange.fill_entry(); assert bot._reconcile_pending()[0]['state']=='OPEN'
    owner=bot.engine.load_campaign(armed['campaign_id']); before=F(str(owner.open_risk_quote)); original=owner.position_qty
    old_stop=owner.current_stop_price
    exchange.close_fraction=.4; exchange.close_status='EXPIRED_IN_MATCH'
    with pytest.raises(RuntimeError,match='residual|terminal failure'):
        bot._exit_market(owner,'MANUAL_EXIT')
    result=bot._reconcile_pending_exits(); assert not any('error' in r for r in result),result
    saved=bot.engine.load_campaign(owner.campaign_id)
    assert saved.position_qty==pytest.approx(original*.6)
    assert F(str(saved.open_risk_quote))==before
    assert saved.current_stop_price==old_stop
    assert saved.reconciliation_state=='REQUIRED'
    assert bot.db.state_get('r96_incremental_research')=='BLOCK_NEW_RISK'
    assert bot.db.conn.execute("SELECT count(*) FROM trades WHERE exit_time IS NOT NULL").fetchone()[0]==1
    assert not bot._pending_exits()
    assert bot.db.conn.execute("SELECT count(*) FROM campaign_events WHERE event='R97_EXIT_ALLOCATION_UNRESOLVED'").fetchone()[0]==1

@pytest.mark.parametrize('armed_runtime',['BUY','SELL'],indirect=True)
def test_unknown_exit_fence_survives_generic_protection_recovery(armed_runtime):
    bot,exchange,armed=armed_runtime; bot.r96_financial_research=True
    exchange.fill_entry(); assert bot._reconcile_pending()[0]['state']=='OPEN'
    owner=bot.engine.load_campaign(armed['campaign_id']); before=owner.open_risk_quote
    exchange.close_fraction=.4; exchange.close_status='EXPIRED_IN_MATCH'
    with pytest.raises(RuntimeError,match='residual|terminal failure'): bot._exit_market(owner,'MANUAL_EXIT')
    bot._reconcile_pending_exits(); bot.r96_financial_research=False
    bot.recover()
    saved=bot.engine.load_campaign(owner.campaign_id)
    assert saved.open_risk_quote==before
    assert saved.reconciliation_state=='REQUIRED'
    assert bot.db.state_get('r96_incremental_research')=='BLOCK_NEW_RISK'

@pytest.mark.parametrize('armed_runtime',['BUY','SELL'],indirect=True)
def test_research_gate_sees_signed_commitment_not_stale_real(armed_runtime,monkeypatch):
    bot,exchange,armed=armed_runtime; bot.r96_financial_research=True
    exchange.fill_entry(.5)
    exchange.orders[42]['avgPrice']='140' if armed_runtime[0].engine.load_campaign(armed['campaign_id']).side=='BUY' else '60'
    monkeypatch.setattr(bot,'_cancel',lambda *a,**k: (_ for _ in ()).throw(RuntimeError('mock timeout')))
    bot._reconcile_pending()
    # The legacy campaign reservation is below 6 USDT, the signed exact
    # commitment exceeds 6. The actual existing gate must not ignore it.
    legacy=bot.db.campaign_risk_reserved_quote(); assert legacy<6
    with pytest.raises(RuntimeError,match='R97_EXACT_PORTFOLIO_CAP'):
        bot.db.require_campaign_quote_risk(campaign_id=armed['campaign_id'],reservation_id=armed['client_order_id'],
            expected_pending_quote='4',equity_quote='1000',portfolio_limit_pct='0.006',campaign_limit_pct='0.006',entry_limit_pct='0.0025')
    with bot.db.transaction():
        view=bot.db.r97_retained_commitment_view()
    assert view['retained']>6 and view['known']>6
    assert len(view['orders'])==1
    assert view['orders'][0]['filled']>0 and view['orders'][0]['pending']>0
    assert view['blockers']

@pytest.mark.parametrize('armed_runtime',['BUY','SELL'],indirect=True)
def test_research_fence_precedes_reservation_retry(armed_runtime):
    bot,exchange,armed=armed_runtime
    owner=bot.engine.load_campaign(armed['campaign_id'])
    bot.db.state_set('r96_incremental_research','BLOCK_NEW_RISK')
    with pytest.raises(RuntimeError,match='R96_EXACT_LEDGER_RESEARCH_NO_NEW_RISK'):
        bot.db.reserve_campaign_risk(owner,equity_quote='5000',portfolio_limit_pct='0.006')

def test_exact_allocation_counterexample_and_explicit_identity():
    from futures_entry_financial import exit_allocation_comparison
    a=exit_allocation_comparison([('WM1',1,1),('WM2',1,9)],1,{'WM1':1})
    assert a['min_release']==1 and a['max_release']==9
    assert a['fifo_release']==1 and a['lifo_release']==9 and a['proportional_release']==5
    assert a['explicit_release']==1 and a['conservative_release']==0
    assert a['total']-a['explicit_release']==9 and a['total']-a['proportional_release']==5
    with pytest.raises(ValueError):exit_allocation_comparison([('WM1',1,1),('WM2',1,9)],1,{'unknown':1})
    with pytest.raises(ValueError):exit_allocation_comparison([('WM1',1,1)],1,{'WM1':2})

def test_allocation_bounds_against_independent_enumeration():
    from futures_entry_financial import exit_allocation_comparison
    from itertools import product
    import random
    rng=random.Random(97); cases=0
    for _ in range(120):
        lots=[(str(i),rng.randint(1,4),F(rng.randint(1,30),7)) for i in range(rng.randint(1,3))]
        for closed in range(sum(x[1] for x in lots)+1):
            candidates=[sum((F(t)*c/q for t,(_,q,c) in zip(v,lots)),F(0)) for v in product(*(range(q+1) for _,q,c in lots)) if sum(v)==closed]
            a=exit_allocation_comparison(lots,closed)
            assert (a['min_release'],a['max_release'])==(min(candidates),max(candidates))
            assert a['min_release']<=a['fifo_release']<=a['max_release']
            assert a['min_release']<=a['lifo_release']<=a['max_release']
            assert a['min_release']<=a['proportional_release']<=a['max_release']
            assert a['total']>=a['max_release']>=0
            cases+=1
    print('independently enumerated allocation cases:',cases)

@pytest.mark.parametrize('armed_runtime',['BUY','SELL'],indirect=True)
def test_unknown_exit_evidence_and_finances_commit_together(armed_runtime):
    bot,exchange,armed=armed_runtime;bot.r96_financial_research=True
    exchange.fill_entry();assert bot._reconcile_pending()[0]['state']=='OPEN'
    owner=bot.engine.load_campaign(armed['campaign_id']);before=owner.open_risk_quote
    exchange.close_fraction=.4;exchange.close_status='EXPIRED_IN_MATCH'
    with pytest.raises(RuntimeError,match='residual|terminal failure'):bot._exit_market(owner,'MANUAL_EXIT')
    bot.db.conn.execute("CREATE TRIGGER r97_fault BEFORE INSERT ON campaign_events WHEN NEW.event='R97_EXIT_ALLOCATION_UNRESOLVED' BEGIN SELECT RAISE(ABORT,'R97 injected write failure'); END")
    bot.db.conn.commit()
    r=bot._reconcile_pending_exits();assert any('error' in x for x in r)
    current=bot.engine.load_campaign(owner.campaign_id);assert current.position_qty==owner.position_qty and current.open_risk_quote==before
    assert bot.db.conn.execute('SELECT count(*) FROM trades WHERE exit_time IS NOT NULL').fetchone()[0]==0
    assert bot._pending_exits()
    bot.db.conn.execute('DROP TRIGGER r97_fault');bot.db.conn.commit()
    r=bot._reconcile_pending_exits();assert not any('error' in x for x in r),r
    assert bot.db.conn.execute('SELECT count(*) FROM trades WHERE exit_time IS NOT NULL').fetchone()[0]==1
    assert bot.db.conn.execute("SELECT count(*) FROM campaign_events WHERE event='R97_EXIT_ALLOCATION_UNRESOLVED'").fetchone()[0]==1
    current=bot.engine.load_campaign(owner.campaign_id);assert current.open_risk_quote==before
    bot._reconcile_pending_exits();assert bot.db.conn.execute('SELECT count(*) FROM trades WHERE exit_time IS NOT NULL').fetchone()[0]==1

@pytest.mark.parametrize('armed_runtime',['BUY','SELL'],indirect=True)
def test_multiple_real_entry_orders_are_not_double_counted_and_unknown_exit_is_held(armed_runtime):
    import time
    from campaign_model import SignalSpec, SignalRole, SignalType
    bot,exchange,armed=armed_runtime
    exchange.fill_entry();assert bot._reconcile_pending()[0]['state']=='OPEN'
    campaign=bot.engine.load_campaign(armed['campaign_id']);sign=1 if campaign.side=='BUY' else -1
    now=int(time.time()*1000)
    for i in range(2):
        exchange.price=exchange.entry_price+3*sign
        bot._replace_protection(campaign,exchange.price-2*sign)
        signal=SignalSpec.new(symbol=campaign.symbol,side=campaign.side,signal_type=SignalType.SUPER_AO,
            role=SignalRole.ADD_ON,timeframe='1h',signal_bar_time_ms=now-500+i,
            trigger_price=exchange.price+sign,protective_reference=campaign.current_stop_price,
            expires_at_ms=now+3600000,setup_context={'h1_closed_at_ms':now-1000})
        pending=bot._arm_add_on(campaign,signal);exchange.fill_addition(pending['client_order_id']);bot._reconcile_pending()
        campaign=bot.engine.load_campaign(campaign.campaign_id)
        assert campaign.additions==i+1 and bot.state(campaign.symbol)=='OPEN'
    assert len(campaign.tags['r95_entry_commitments'])==3
    with bot.db.transaction():view=bot.db.r97_retained_commitment_view()
    expected=sum((F(x['filled']) for x in campaign.tags['r95_entry_commitments'].values()),F(0))
    assert len(view['orders'])==3 and view['known']==expected
    assert sum((r['filled'] for r in view['orders']),F(0))==expected
    assert sum((r['pending'] for r in view['orders']),F(0))==0
    before=campaign.open_risk_quote;bot.r96_financial_research=True
    exchange.close_fraction=.4;exchange.close_status='EXPIRED_IN_MATCH'
    with pytest.raises(RuntimeError,match='residual|terminal failure'):bot._exit_market(campaign,'MANUAL_EXIT')
    result=bot._reconcile_pending_exits();assert not any('error' in r for r in result),result
    saved=bot.engine.load_campaign(campaign.campaign_id);assert saved.open_risk_quote==before
    with bot.db.transaction():after=bot.db.r97_retained_commitment_view()
    assert after['known']==expected and any('TRANCHE_ALLOCATION_UNRESOLVED' in s for s in after['blockers'])
    payload=json.loads(bot.db.conn.execute("SELECT payload_json FROM campaign_events WHERE event='R97_EXIT_ALLOCATION_UNRESOLVED'").fetchone()[0])
    print('MULTI_TRANCHE',campaign.side,json.dumps(payload,sort_keys=True))
    assert bot.db.conn.execute('SELECT count(*) FROM trades WHERE exit_time IS NOT NULL').fetchone()[0]==1

def _partial_exit_child(exchange_state, phase):
    """New process opens the same actual SQLite file; mock transport only."""
    import os
    from futures_williams_runtime import FuturesWilliamsRuntime
    from test_futures_order_lifecycle import DemoExchangeModel
    exchange=DemoExchangeModel(exchange_state['symbol']);exchange.__dict__.update(exchange_state)
    child=FuturesWilliamsRuntime('test-key','test-secret',testnet=True)
    child.client._request=exchange.request
    if phase=='BEFORE_COMMIT':
        original=child.db.log_campaign_event
        def log(*args,**kwargs):
            value=original(*args,**kwargs)
            if len(args)>1 and args[1]=='R97_EXIT_ALLOCATION_UNRESOLVED':os._exit(79)
            return value
        child.db.log_campaign_event=log
    else:
        original=child._accept_terminal_exit_remainder
        def accept(*args,**kwargs):
            original(*args,**kwargs);os._exit(79)
        child._accept_terminal_exit_remainder=accept
    child._reconcile_pending_exits()
    os._exit(80)

@pytest.mark.parametrize('armed_runtime',['BUY','SELL'],indirect=True)
@pytest.mark.parametrize('phase',['BEFORE_COMMIT','AFTER_COMMIT'])
def test_host_process_death_partial_exit_recovery(armed_runtime,phase):
    import multiprocessing
    bot,exchange,armed=armed_runtime;bot.r96_financial_research=True
    exchange.fill_entry();assert bot._reconcile_pending()[0]['state']=='OPEN'
    owner=bot.engine.load_campaign(armed['campaign_id']);before=owner.open_risk_quote
    exchange.close_fraction=.4;exchange.close_status='EXPIRED_IN_MATCH'
    with pytest.raises(RuntimeError,match='residual|terminal failure'):bot._exit_market(owner,'MANUAL_EXIT')
    # The durable research flag survives a new process whose opt-in is false.
    assert bot.db.state_get('r96_incremental_research')=='BLOCK_NEW_RISK'
    exchange_state={k:v for k,v in vars(exchange).items() if not callable(v)}
    proc=multiprocessing.get_context('spawn').Process(target=_partial_exit_child,args=(exchange_state,phase));proc.start();proc.join(10)
    if proc.is_alive():proc.kill();proc.join();pytest.fail('child timeout')
    assert proc.exitcode==79
    current=bot.engine.load_campaign(owner.campaign_id)
    assert current.open_risk_quote==before
    count=bot.db.conn.execute('SELECT count(*) FROM trades WHERE exit_time IS NOT NULL').fetchone()[0]
    assert count==(0 if phase=='BEFORE_COMMIT' else 1)
    assert bool(bot._pending_exits())==(phase=='BEFORE_COMMIT')
    assert not any('error' in r for r in bot._reconcile_pending_exits())
    current=bot.engine.load_campaign(owner.campaign_id);assert current.open_risk_quote==before
    assert current.position_qty==pytest.approx(owner.position_qty*.6)
    assert current.reconciliation_state=='REQUIRED'
    assert bot.db.conn.execute('SELECT count(*) FROM trades WHERE exit_time IS NOT NULL').fetchone()[0]==1
    assert bot.db.conn.execute("SELECT count(*) FROM campaign_events WHERE event='R97_EXIT_ALLOCATION_UNRESOLVED'").fetchone()[0]==1
    assert not bot._pending_exits()
    assert bot.db.conn.execute('PRAGMA integrity_check').fetchone()[0]=='ok'
