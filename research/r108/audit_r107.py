"""Read exact trusted R107 checkpoint, no market replay or trading. CLI evidence dir."""
import collections,csv,hashlib,json,math,pickle,sys,zipfile
from decimal import Decimal as D
from pathlib import Path
import numpy as np
ROOT=Path(sys.argv[1]); OUT=Path(sys.argv[2]);OUT.mkdir(exist_ok=True,parents=True)
checkpoint=ROOT/'candidate/checkpoint.zip'
assert hashlib.file_digest(checkpoint.open('rb'),'sha256').hexdigest()=='115156d0d17c1bb22257ae7f27719d67e46022889e7c0fdd4449484d22f75228'
with zipfile.ZipFile(checkpoint) as z:
 assert z.testzip() is None
 assert hashlib.sha256(z.read('digest.bin')).hexdigest()=='96491a2c3e686c2c73a0e9ae633722b2df40f0c092175f5d2715ccdbec79f4d1'
 s=pickle.loads(z.read('state.pkl'))
def write(name,obj):
 (OUT/name).write_text(json.dumps(obj,indent=2,ensure_ascii=False,default=str,allow_nan=False)+'\n')
def d(x):return D(str(x))
def summ(xs):return sum(xs,D(0))
rows=s['completed_summaries']; fills=s['fills']; events=s['events']; equity=s['equity_rows']; assert len(equity)==210240
by=collections.defaultdict(list); funding=collections.defaultdict(lambda:D(0))
for f in fills: by[f['campaign_id']].append(f)
for e in events:
 if e['event']=='FUNDING':funding[e['campaign_id']]+=d(e['payment'])
assert set(by)=={r['campaign_id'] for r in rows}
ledger=[]; max_gross_err=D(0); max_net_err=D(0)
for r in rows:
 fs=by[r['campaign_id']]; opens=[f for f in fs if f['purpose'] in ['INITIAL','ADD_ON']]; exits=[f for f in fs if f['purpose']=='EXIT'];assert len(exits)==1 and len([f for f in opens if f['purpose']=='INITIAL'])==1
 end=exits[0];sign=D(1 if r['direction']=='LONG' else -1); assert abs(summ(d(f['quantity']) for f in opens)-d(end['quantity']))<D('1e-10')
 gross=summ(sign*d(f['quantity'])*(d(end['price'])-d(f['price'])) for f in opens); fee=summ(d(f['fee']) for f in fs); slip=summ(d(f['slippage_quote']) for f in fs); fund=funding[r['campaign_id']];net=gross-fee+fund
 addon_gross=summ(sign*d(f['quantity'])*(d(end['price'])-d(f['price'])) for f in opens if f['purpose']=='ADD_ON'); addon_fee=summ(d(f['fee'])+d(end['fee'])*d(f['quantity'])/d(end['quantity']) for f in opens if f['purpose']=='ADD_ON')
 max_gross_err=max(max_gross_err,abs(gross-d(r['gross_pnl']))); max_net_err=max(max_net_err,abs(net-d(r['net_pnl'])))
 ledger.append({**{k:r[k] for k in ['campaign_id','symbol','direction','initial_wise_man','market_regime','strategic_exit_reason','entry_time_ms','exit_time_ms','signal_time_ms','additions','MFE_R_lower','MFE_R_upper','MAE_R_lower','initial_risk_quote','stop_source']},'gross':gross,'fee':fee,'slip':slip,'funding':fund,'net':net,'gross_before_modeled_slip':gross+slip,'addon_gross':addon_gross,'addon_fee_excluding_funding':addon_fee,'duration_h':(r['exit_time_ms']-r['entry_time_ms'])/3600000,'signal_age_h':(r['entry_time_ms']-r['signal_time_ms'])/3600000,'h1_state':json.loads(r['entry_h1_alligator'])['state'],'stop_changes':len(json.loads(r['stop_history']))-1})
assert max_gross_err<D('1e-8') and max_net_err<D('1e-8')
keys=['gross','fee','slip','funding','net','gross_before_modeled_slip','addon_gross','addon_fee_excluding_funding']
def stats(rs):
 n=len(rs); out={k:str(summ(r[k] for r in rs)) for k in keys};wins=summ(r['net'] for r in rs if r['net']>0);loss=-summ(r['net'] for r in rs if r['net']<0)
 return dict(n=n,**out,wins=sum(r['net']>0 for r in rs),losses=sum(r['net']<0 for r in rs),pf=str(wins/loss) if loss else None,expectancy=str(summ(r['net'] for r in rs)/n) if n else None,mfe_lower_ge_1_losses=sum(r['MFE_R_lower']>=1 and r['net']<0 for r in rs))
def band(v,bounds):return next((f'lt_{x}' for x in bounds if v<x),f'ge_{bounds[-1]}')
last={}
for r in sorted(ledger,key=lambda r:r['entry_time_ms']):
 k=(r['symbol'],r['direction']);r['reentry_24h']=k in last and 0<=r['entry_time_ms']-last[k]<=86400000;last[k]=r['exit_time_ms'];r['duration_band']=band(r['duration_h'],[1,6,24,72]);r['age_band']=band(r['signal_age_h'],[2,6,24,72]);r['pyramiding']=r['additions']>0;r['risk_band']=band(r['initial_risk_quote'],[2,5,10]);r['MFE_band']=band(r['MFE_R_lower'],[0.5,1,2]);r['MAE_band']=band(r['MAE_R_lower'],[0.5,1,2]);r['horizon_half']='first' if r['entry_time_ms']<equity[105119]['time_ms'] else 'second'
groups={}
for k in ['symbol','direction','initial_wise_man','market_regime','strategic_exit_reason','duration_band','age_band','pyramiding','reentry_24h','h1_state','risk_band','MFE_band','MAE_band','horizon_half']:
 g=collections.defaultdict(list)
 for r in ledger:g[str(r[k])].append(r)
 groups[k]={v:stats(rs) for v,rs in sorted(g.items())}
for k in ['direction','market_regime','strategic_exit_reason','age_band','h1_state','reentry_24h','pyramiding']:
 g=collections.defaultdict(list)
 for r in ledger:g[str(r[k])].append(r) if r['initial_wise_man']=='FRACTAL' else None
 groups['WM3_'+k]={v:stats(rs) for v,rs in sorted(g.items())}
total=stats(ledger); net=d(total['net']);wallet=D(5000)+net;assert abs(wallet-d(equity[-1]['equity']))<D('1e-8')
write('FINANCIAL_RECONCILIATION.json',{'scope':'Independent Decimal fill-lot cash reconciliation on modeled journal; not exchange proof','total':total,'wallet':wallet,'max_gross_delta':max_gross_err,'max_net_delta':max_net_err,'fills':len(fills),'funding_events':sum(e['event']=='FUNDING' for e in events),'open_qty':0})
write('ECONOMIC_ROOT_CAUSE_MATRIX.json',{'scope':'Fixed realized historical path. Descriptive only, no causal trade selection. Gross before slippage adds already embedded slip exactly once. Add-on funding not allocated.','total':total,'groups':groups,'not_identifiable':['counterfactual entries/exits','missed trends','execution loss beyond modeled slip','correlated exposure causal effect','pyramiding funding split']})
abl=[]
for name,cf,cs,ff in [('baseline',1,1,1),('fee_zero',0,1,1),('slip_zero',1,0,1),('funding_zero',1,1,0),('all_costs_zero',0,0,0),('fee_slip_half',.5,.5,1),('fee_slip_double',2,2,1)]:
 val=d(total['gross_before_modeled_slip'])-d(cs)*d(total['slip'])-d(cf)*d(total['fee'])+d(ff)*d(total['funding']);abl.append(dict(name=name,net=val,delta=val-net))
write('ECONOMIC_ABLATION_RESULTS.json',{'scope':'Accounting-only cost perturbation on fixed fills/quantity/exit times, not dynamic causal replay; no strategy candidate accepted','results':abl})
# Historical temporal dependence is retained through daily marked equity and block bootstrap.
a=np.array([5000.]+[e['equity'] for e in equity[287::288]]);rets=a[1:]/a[:-1]-1;assert len(rets)==730
rng=np.random.default_rng(108); n=len(rets);boots=[]
for block in [7,30]:
 samples=np.concatenate([rets[(rng.integers(0,n,size=(2000,math.ceil(n/block),1))+np.arange(block))%n].reshape(2000,-1)[:,:n]],axis=0);boots.append({'block_days':block,'mean_daily_return_percent_95ci':(100*np.quantile(samples.mean(axis=1),[.025,.975])).tolist()})
write('PORTFOLIO_REPLAY_RESULTS.json',{'scope':'Recovered exact R107 terminal, no rerun; historical descriptive metrics','cursor':len(equity),'days':730,'initial':5000,'terminal':float(wallet),'net':str(net),'pf':total['pf'],'max_drawdown_pct':-min(e['drawdown_pct'] for e in equity),'daily_sharpe_365_zero_rf':float(rets.mean()/rets.std(ddof=1)*np.sqrt(365)),'daily_sortino_365_zero_target':float(rets.mean()/np.sqrt(np.mean(np.minimum(rets,0)**2))*np.sqrt(365)),'daily_tail_5pct':float(np.quantile(rets,.05)),'daily_expected_shortfall_5pct':float(rets[rets<=np.quantile(rets,.05)].mean()),'bootstrap':boots,'historical_halves':groups['horizon_half']})
write('OUT_OF_SAMPLE_QUALIFICATION.json',{'status':'NOT_RUN','reason':'All R107 dates used in prior research. Chronological retrospective halves and block bootstrap are not independent holdout.','retrospective_halves':groups['horizon_half']})
# Reconstruct all observed boundary crossings from physical snapshots and exact transition evidence.
orig=json.load((ROOT/'candidate_risk.json').open()); cross=[]; exceed=0; mx=D(0);old_x=D(0);index={e['time_ms']:i for i,e in enumerate(equity)}
for i,e in enumerate(equity):
 x=d(e['reserved_risk'])-D('.006')*d(e['equity']);exceed+=x>0;mx=max(mx,x)
 if x>0 and old_x<=0 and i:cross.append(e['time_ms'])
 old_x=x
expected=[r['time_ms'] for r in orig['crossings']];assert cross==expected,(len(cross),len(expected))
res=[]; frozen_c=frozen_e=0
for r in orig['crossings']:
 i=index[r['time_ms']]; prev=equity[i-1];now=equity[i];c0=d(prev['reserved_risk']);c1=d(now['reserved_risk']);e0=d(prev['equity']);e1=d(now['equity']);x1=c1-D('.006')*e1
 assert abs(x1-d(r['excess']))<D('1e-8'); holdc=c0-D('.006')*e1;holde=c1-D('.006')*e0;frozen_c+=holdc>0;frozen_e+=holde>0
 res.append(dict(original=r,previous=prev,current=now,delta_commitment=c1-c0,delta_equity=e1-e0,excess_reconstructed=x1,excess_if_commitment_frozen=holdc,excess_if_equity_frozen=holde,atomicity='M5 snapshot; modeled fill phase only if included in original; exchange ordering not established'))
write('CONTINUOUS_RISK_44_BREACHES.json',{'status':'FAIL','crossings':len(res),'M5_exceedances':exceed,'maximum_excess':mx,'count_still_cross_if_commitment_frozen':frozen_c,'count_still_cross_if_equity_frozen':frozen_e,'scope':'Physical modeled snapshots, not exchange signed states or exact intra-bar causality','rows':res})
write('RISK_CONTRACT_FORMAL_PROOF.json',{'status':'ABSOLUTE_UNBOUNDED_SHOCK_GUARANTEE_IMPOSSIBLE','cap':'C <= k E, k=0.006; distinct from daily 3% and emergency 5%','proof':'For positive non-instantaneously reducible commitment C, choose 0<E_new<C/k. Then C-k E_new>0 even if C never changes. A delayed reaction cannot prevent the first crossing.','counterexample':{'C':'30','E_before':'5000','E_after':'4999.99','excess':str(D(30)-D('.006')*D('4999.99'))},'bounded_sufficient_condition':'For horizon until confirmed reduction, assume C(t)<=C0+U and E(t)>=E0-L. Enforce C0+U<=k*(E0-L), E0>L. This is sufficient only under authenticated and enforced bounds U,L.','observed':{'pure_equity':orig['classification']['PURE_UNREALIZED_EQUITY_DECLINE_OBSERVED'],'freeze_commitment_counterfactual':frozen_c,'freeze_equity_counterfactual':frozen_e},'no_contract_change':True,'remaining':['bound execution price, fees, funding, delayed fills and cancellation','mark freshness and atomic reservation','owner decision if changing contract scope']})
stop=collections.defaultdict(list)
for r in ledger:
 if r['net']<0 and r['MFE_R_lower']>=1:stop[r['strategic_exit_reason']+'|'+('TRAIL' if r['stop_changes']>0 else 'NO_TRAIL')].append(r)
write('STRUCTURAL_STOP_CAUSAL_AUDIT.json',{'scope':'Post-outcome classification, no proof of preventability; MFE known only after observation, does not trigger retrospective stop','groups':{k:stats(rs) for k,rs in stop.items()},'cases':[r for rs in stop.values() for r in rs]})
wm=json.load((ROOT/'R101_wm1_all340_original.json').open());amb=[r for r in wm['rows'] if r['classification']=='AMBIGUOUS_SOURCE_SEMANTICS'];assert len(amb)==23
for r in amb:
 r['independent_scope']='retained physical geometry; slope proxy is engineering interpretation; no author-certified angle threshold'
 r['known_before_decision']=r['known_at_ms']==r['bar_open_ms']+3600000
write('WM1_ANGULATION_QUALIFICATION.json',{'status':'UNVERIFIED_FULL_ANGULATION','counts':dict(collections.Counter(r['classification'] for r in wm['rows'])),'ambiguous_relation_counts':dict(collections.Counter(r['relation'] for r in amb)),'ambiguous_geometry_reason_counts':dict(collections.Counter(r['geometry']['reason'] for r in amb)),'rows':amb})
mat=list(csv.DictReader((ROOT/'R106_128_criteria.csv').open()));assert len(mat)==128;counts=collections.Counter(r['R104_status'] for r in mat);assert counts=={'PASS':81,'FAIL':1,'BLOCKED':36,'UNVERIFIED':10},counts
write('PRODUCT_MATRIX_128.json',{'scope':'Original IDs and entire historical rows retained; no criterion promotion without full proof','counts':dict(counts),'rows':[{'previous_status':r['R104_status'],'new_status':r['R104_status'],'r108_scope':'No promotion; original requirement and evidence below','original':r} for r in mat]})
print('PASS independent journal audit',total,'risk',len(res),exceed,mx,'frozen',frozen_c,frozen_e,'matrix',counts)
