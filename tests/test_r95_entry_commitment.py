from fractions import Fraction as F
import pytest
from futures_entry_financial import entry_commitment, commitment_admission, classify_commitment_breach

def trade(tid,q,p,side='BUY',fee='0.01'):
    return dict(symbol='BTCUSDT',side=side,positionSide='BOTH',orderId='42',id=str(tid),time='1700000000000',qty=str(q),price=str(p),commission=fee,commissionAsset='USDT',realizedPnl='0')

def calc(rows, status='PARTIALLY_FILLED', observed=None, **kw):
    return entry_commitment('BTCUSDT',kw.pop('side','BUY'),'42',kw.pop('planned_qty','3'),kw.pop('budget','1'),kw.pop('stop','90'),status,observed or str(sum(F(r['qty']) for r in rows)),rows,**kw)

def test_pending_and_nonterminating_allocation():
    x=calc([], 'NEW','0')
    assert x['pending']==F(1) and x['filled']==0 and x['total']==1
    x=calc([trade(1,'1','100')]); assert x['pending']==F(2,3) and x['filled']==F('10.35') and x['actual']==F('10.35')
    assert x['total']==F(2,3)+F('10.35')

def test_better_fill_retains_original_and_worse_cannot_net():
    a=trade(1,'1','100');b=trade(2,'1','91')
    x=calc([a,b],budget='15'); assert x['filled']==F('10.35')+5 and x['pending']==5
    assert x['actual']==F('11.6685')
    assert calc([b,a,a],budget='15',observed='2')==x

def test_partial_cancel_and_full():
    a=trade(1,'1','100');b=trade(2,'2','100')
    x=calc([a],'CANCELED','1'); assert x['pending']==0 and x['filled']==F('10.35')
    x=calc([a,b],'FILLED','3'); assert x['pending']==0 and x['filled']==F('31.05')
    x=calc([a],'CANCELED','2'); assert x['pending']==F(1,3) and x['unpriced_commitment']==F(1,3) and x['blocker']

def test_stale_page_preserves_prior_and_conflicting_id_blocks():
    a=trade(1,'1','100'); b=trade(2,'1','101')
    x=calc([b],observed='2',prior=[a]); assert x['qty']==2 and x['blocker'] and x['pending']==F(1,3)
    x=calc([trade(1,'1','101')],observed='1',prior=[a]); assert x['qty']==1 and x['actual']==F('10.35') and x['blocker']=='ENTRY_TRADE_ID_CONFLICT'

def test_bad_geometry_and_overfill_keep_actual_evidence():
    x=calc([trade(1,'1','89')]); assert x['qty']==1 and x['actual']==F('0.3115') and x['geometry_invalid'] and x['blocker']
    x=calc([trade(1,'4','100')],'FILLED','4'); assert x['qty']==4 and x['filled']==F('41.4') and x['pending']==0 and x['blocker']

def test_short_symmetry_and_fee_separate():
    x=calc([trade(1,'1','100','SELL')],side='SELL',stop='110'); assert x['actual']==F('10.35') and x['commissions']=={'USDT':F('.01')}

def test_strict_admission_and_breach_classification():
    assert commitment_admission([F('10'),F('10'),F('10')],F(5000)) is None
    assert commitment_admission([F('10'),F('10'),F('10.000000000000000001')],F(5000))=='QUOTE_RISK_LEDGER_PORTFOLIO_CAP'
    assert commitment_admission([F('12.500000000000000001')],F(5000))=='QUOTE_RISK_LEDGER_ENTRY_CAP'
    assert classify_commitment_breach(F('29.690426401333582'),F('4948.9712228632325'),F('29.690426401333582'),F('4947.768460969972'),'EQUITY')=='EQUITY_INDUCED_BREACH'
    assert classify_commitment_breach(F('29.690426401333582'),F('4949.582901188232'),F('29.69373223944862'),F('4948.3898888910635'),'REPLACE')=='MIXED_BREACH'

@pytest.mark.parametrize('status',['PARTIALLY_FILLED','CANCELED'])
def test_unpriced_observed_fill_retains_original_reservation(status):
    x=calc([],status,'2'); assert x['qty']==0 and x['observed_qty']==2 and x['unpriced_qty']==2
    assert x['filled']==F(2,3) and x['unpriced_commitment']==F(2,3) and x['pending']==F(1,3)
    assert x['total']==1 and x['blocker']=='ENTRY_TRADE_PAGE_INCOMPLETE'

def test_non_usdt_fee_is_not_imputed_and_unknown_geometry_is_fenced():
    t={**trade(1,'1','90'),'commissionAsset':'BNB'}
    x=calc([t]);assert x['commissions']=={'BNB':F('.01')} and x['geometry_invalid']
    assert x['blocker']=='ENTRY_TRADE_COMMISSION_ASSET_UNVALUED'

def test_cancelled_zero_is_releasable_only_with_consistent_page():
    assert calc([], 'CANCELED','0')['total']==0
    x=calc(None,'CANCELED','0'); assert x['total']==1 and x['blocker']=='ENTRY_TRADE_PAGE_MALFORMED'
