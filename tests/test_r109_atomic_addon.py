"""Direct simulator replacement contract, independent of dispatch activation."""
from copy import deepcopy
from dataclasses import replace
from decimal import Decimal as D
import pickle
import numpy as np
import pytest
from campaign_model import SignalSpec, SignalRole, SignalType
from research.williams_portfolio_engine import PortfolioSimulator, H1_MS, M5_MS

NOW = 1730419200000 + 5*H1_MS
SYM = 'BTCUSDT'

def fixture(side='BUY'):
    long = side == 'BUY'
    opening = 105. if long else 95.
    data = {k: np.array([opening, opening]) for k in ('open','high','low','close')}
    specs = {'tick': D('.1'), 'step': D('.001'), 'min_qty': D('.001'),
             'max_qty': D('1000'), 'min_notional': D('5'), 'leverage': 2}
    sim = PortfolioSimulator(symbols=[SYM],data={SYM:{'contract':data,'mark':{'mark_'+k:v.copy() for k,v in data.items()},'h1_close_rows':{}}},timeline=np.array([NOW,NOW+M5_MS]),signals_by_index={SYM:{}},funding_by_index={SYM:{}},specs={SYM:specs},initial_capital=5000.)
    def sig(t, trigger):
        return SignalSpec.new(symbol=SYM,side=side,signal_type=SignalType.FRACTAL,role=SignalRole.ADD_ON,timeframe='1h',signal_bar_time_ms=t,trigger_price=trigger,protective_reference=99. if long else 101.,expires_at_ms=NOW+H1_MS)
    old=sig(NOW-2*H1_MS,110. if long else 90.)
    new=sig(NOW-H1_MS,112. if long else 88.)
    pending=dict(kind='ADD_ON',signal=old,context={},known_at_ms=NOW-H1_MS,trigger=old.trigger_price,stop=99. if long else 101.,qty=.5,risk_quote=1.2345,margin_quote=.5*old.trigger_price/2,expires_at_ms=NOW+H1_MS)
    c=dict(symbol=SYM,campaign_id='campaign',side=side,status='OPEN',qty=.1,avg_entry=100.,stop=pending['stop'],unit_qty=.1,completed_quantities=[],filled_risk_commitments=[2.],additions=0,last_signal_time_ms=old.signal_bar_time_ms,signal_ids=['initial',old.signal_id],pending=pending)
    sim.active[SYM]=c
    sim._signal_status(SYM,old,pending['known_at_ms'],{},'PENDING_ADD_ON')
    return sim,c,old,dict(signal=new,known_at_ms=NOW,context={})

@pytest.mark.parametrize('side',['BUY','SELL'])
@pytest.mark.parametrize('case',['profit','pyramid_complete','size','quantity','notional','risk','margin','ledger','wrong_profile','older','daily','emergency','future','expired','duplicate','wrong_symbol','crossed_old','bad_pending','nonfinite'])
def test_rejected_replacement_keeps_old(side,case,monkeypatch):
    s,c,old,item=fixture(side)
    long=side=='BUY'
    if case=='profit': c['avg_entry']=106. if long else 94.
    if case=='pyramid_complete': c.update(additions=4,filled_risk_commitments=[.4]*5)
    if case=='size': monkeypatch.setattr(s,'_size_from_risk',lambda *a,**k:None)
    if case=='quantity': c.update(qty=.1001,unit_qty=.1001)
    if case=='notional': s.specs[SYM]['min_notional']=D('80')
    if case=='risk': monkeypatch.setattr(s,'_quote_risk_admission_blocker',lambda *a,**k:'PORTFOLIO_RISK_CAP_0_60PCT')
    if case=='margin': monkeypatch.setattr(s,'_size_from_risk',lambda *a,**k:(D('1'),2.,112.));monkeypatch.setattr(s,'_margin_used',lambda *a,**k:2500.)
    if case=='ledger': c['completed_quantities']=[.5]
    if case=='wrong_profile': item['signal']=replace(item['signal'],strategy_profile='TC1')
    if case=='older': item['signal']=replace(item['signal'],signal_bar_time_ms=old.signal_bar_time_ms)
    if case=='daily': s.daily_entry_blocked=True
    if case=='emergency': s.emergency_latched=True
    if case=='future': item['known_at_ms']=NOW+M5_MS
    if case=='expired': item['signal']=replace(item['signal'],expires_at_ms=NOW)
    if case=='duplicate': item['signal']=old;s.daily_entry_blocked=True
    if case=='wrong_symbol': item['signal']=replace(item['signal'],symbol='ETHUSDT')
    if case=='crossed_old': s.data[SYM]['contract']['open'][0]=old.trigger_price
    if case=='bad_pending': c['pending']['kind']='INITIAL'
    if case=='nonfinite': item['signal']=replace(item['signal'],trigger_price=float('nan'))
    before=deepcopy(c); identity=c['pending']; old_row=deepcopy(s.signal_records[(SYM,old.signal_id)]);risk=s._quote_risk_money(); margin=s._margin_used(0) if case!='margin' else None
    s._arm_addon(c,item,0)
    assert c == before and c['pending'] is identity
    assert s._quote_risk_money()==risk
    if margin is not None: assert s._margin_used(0)==margin
    assert s.signal_records[(SYM,old.signal_id)]==old_row
    assert (SYM,old.signal_id) not in s.terminal_entry_signals
    assert s.replaced_count==0
    assert not any(e['event']=='TC2_ADD_ON_STOP_ORDER_ARMED' for e in s.events)

@pytest.mark.parametrize('side',['BUY','SELL'])
def test_successful_swap_single_commit_and_duplicate(side):
    s,c,old,item=fixture(side)
    before=s._quote_risk_money();m0=s._margin_used(0);old_pending=c['pending'];new=item['signal']
    s._arm_addon(c,item,0)
    p=c['pending'];assert p is not old_pending and p['signal']==new
    assert s._quote_risk_money()==before-D(str(old_pending['risk_quote']))+D(str(p['risk_quote']))
    assert s._margin_used(0)==pytest.approx(m0-old_pending['margin_quote']+p['margin_quote'])
    assert s.signal_records[(SYM,old.signal_id)]['decision_status']=='REPLACED'
    assert s.signal_records[(SYM,new.signal_id)]['decision_status']=='PENDING_ADD_ON'
    assert s.replaced_count==1 and (SYM,old.signal_id) in s.terminal_entry_signals
    assert len(c['signal_ids'])==3
    after=deepcopy(c);s._arm_addon(c,item,0)
    assert c==after and s.replaced_count==1
    assert s.signal_records[(SYM,new.signal_id)]['decision_status']=='PENDING_ADD_ON'

@pytest.mark.parametrize('side',['BUY','SELL'])
def test_validation_observes_original_pending_until_commit(side,monkeypatch):
    s,c,old,item=fixture(side);p=c['pending'];orig=s._size_from_risk
    def check(*a,**k):
        assert c['pending'] is p
        assert s._quote_risk_money()==D('3.2345')
        return orig(*a,**k)
    monkeypatch.setattr(s,'_size_from_risk',check)
    s._arm_addon(c,item,0)
    assert s.replaced_count==1

@pytest.mark.parametrize('side',['BUY','SELL'])
def test_validation_exception_does_not_destroy_old(side,monkeypatch):
    s,c,old,item=fixture(side);p=c['pending']
    def fail(*a,**k):raise RuntimeError('injected validation failure')
    monkeypatch.setattr(s,'_size_from_risk',fail)
    with pytest.raises(RuntimeError,match='injected'):
        s._arm_addon(c,item,0)
    assert c['pending'] is p and s._quote_risk_money()==D('3.2345') and s.replaced_count==0

@pytest.mark.parametrize('side',['BUY','SELL'])
def test_real_budget_exhaustion_preserves_commitment(side):
    s,c,old,item=fixture(side)
    # No capacity to add any tranche even after projected retirement.
    c['filled_risk_commitments']=[31.]
    p=c['pending']; before=s._quote_risk_money(); margin=s._margin_used(0)
    s._arm_addon(c,item,0)
    assert c['pending'] is p and s._quote_risk_money()==before
    assert s._margin_used(0)==margin and s.replaced_count==0
    assert s.signal_records[(SYM,item['signal'].signal_id)]['decision_status']=='BLOCKED'

@pytest.mark.parametrize('side',['BUY','SELL'])
def test_real_margin_exhaustion_preserves_commitment(side):
    s,c,old,item=fixture(side)
    c['qty']=100.; c['unit_qty']=100.
    p=c['pending']; before=s._quote_risk_money(); margin=s._margin_used(0)
    s._arm_addon(c,item,0)
    assert c['pending'] is p and s._quote_risk_money()==before
    assert s._margin_used(0)==margin and s.replaced_count==0
    assert s.signal_records[(SYM,item['signal'].signal_id)]['decision_status']=='BLOCKED'

@pytest.mark.parametrize('side',['BUY','SELL'])
def test_admission_audit_and_authoritative_model_cancel(side):
    s,c,old,item=fixture(side)
    s._arm_addon(c,item,0)
    p=c['pending']; row=s.risk_events[-1]
    assert row['reason']=='ADD_ON_ADMISSION_COMMITTED' and row['mark_basis']=='M5_OPEN'
    assert D(row['reserved_before'])==D('3.2345') and D(row['projected_base'])==D('2')
    assert D(row['reserved_after'])==s._quote_risk_money()
    assert D(row['excess_after'])==D(row['reserved_after'])-D(row['equity'])*D('.006')
    assert row['margin_after']==pytest.approx(s._margin_used(0))
    assert row['replaced_signal_id']==old.signal_id
    s._cancel_pending_exposure(NOW+M5_MS,'MODELED_AUTHORITY_CANCEL')
    assert c['pending'] is None and s._quote_risk_money()==D('2')
    assert s.signal_records[(SYM,p['signal'].signal_id)]['decision_status']=='CANCELLED'
    assert s.replaced_count==1

@pytest.mark.parametrize('side',['BUY','SELL'])
def test_model_full_fill_after_swap_never_releases_filled_risk(side):
    s,c,old,item=fixture(side); c.update(fees=0.,slippage_quote=0.,fills=[])
    s._arm_addon(c,item,0); p=c['pending']; planned=D(str(p['risk_quote']))
    field='high' if side=='BUY' else 'low'
    s.data[SYM]['contract'][field][0]=p['trigger']
    s._process_pending(SYM,c,0,NOW+M5_MS)
    assert c['pending'] is None and c['additions']==1 and len(c['fills'])==1
    assert s._quote_risk_money()>=D('2')+planned
    assert c['fills'][0]['signal_id']==p['signal'].signal_id
    assert s.signal_records[(SYM,p['signal'].signal_id)]['decision_status']=='FILLED_ADD_ON'
    s._process_pending(SYM,c,0,NOW+M5_MS);s._arm_addon(c,item,0)
    assert c['additions']==1 and len(c['fills'])==1 and s.replaced_count==1

@pytest.mark.parametrize('side',['BUY','SELL'])
def test_checkpoint_restore_before_and_after_replacement(side,tmp_path):
    from tools.r103.checkpoint import attach_journal,save,restore
    s,c,old,item=fixture(side); attach_journal(s,tmp_path/'j0')
    s._run_started=True;s._cursor=1;s._terminal_index=2
    sha=save(s,tmp_path/'before.zip',{'fixture':'R109'})
    s.digest.close(); fresh,_,_,_=fixture(side)
    restore(fresh,tmp_path/'before.zip',sha,{'fixture':'R109'},tmp_path/'j1')
    c=fresh.active[SYM];p=c['pending'];fresh.daily_entry_blocked=True
    fresh._arm_addon(c,item,0);assert c['pending'] is p and fresh._quote_risk_money()==D('3.2345')
    fresh.daily_entry_blocked=False;fresh._arm_addon(c,item,0)
    assert fresh.replaced_count==1 and c['pending']['signal']==item['signal']
    # A clean, committed model boundary is restored as one state, not two orders.
    sha=save(fresh,tmp_path/'after.zip',{'fixture':'R109'});fresh.digest.close()
    again,_,_,_=fixture(side)
    restore(again,tmp_path/'after.zip',sha,{'fixture':'R109'},tmp_path/'j2')
    c=again.active[SYM];p=c['pending'];r=again._quote_risk_money()
    again._arm_addon(c,item,0); assert c['pending'] is p and again._quote_risk_money()==r and again.replaced_count==1
    again.digest.close()
