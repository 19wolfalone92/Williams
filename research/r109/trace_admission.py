"""Read original R107 journal, NOT the market replay. Python stdlib only for trace.
Pickle is loaded only after pinning the original archive and payload hashes.
"""
from pathlib import Path
from decimal import Decimal as D, localcontext
from copy import deepcopy
import hashlib, json, zipfile, pickle, sys

PINS={'archive':'115156d0d17c1bb22257ae7f27719d67e46022889e7c0fdd4449484d22f75228','state.pkl':'ed02b0b86064d4eefebd42f3e65172c203d3c8b79f560bf666e173effadb16c3','digest.bin':'96491a2c3e686c2c73a0e9ae633722b2df40f0c092175f5d2715ccdbec79f4d1'}
WINDOWS={332443:(332440,332447,332471),491300:(491297,491302,491327)}

def sha(b):return hashlib.sha256(b).hexdigest()
def components(ledger):
 return [x for c in ledger.values() for x in c['filled']+([c['pending']['risk']] if c['pending'] else [])]
def total(ledger):return sum(components(ledger),D(0))
def pending_total(ledger):return sum((c['pending']['risk'] for c in ledger.values() if c['pending']),D(0))
def rows(line):
 # R107 writes campaign summaries with literal backslash-n, then the next JSON.
 decoder=json.JSONDecoder()
 while line.startswith('{'):
  obj,end=decoder.raw_decode(line);yield obj;line=line[end:]
  if line.startswith('\\n'):line=line[2:]
  elif line:raise ValueError('unexpected JSON suffix')
 if line:yield line

def audit(path):
 assert sha(Path(path).read_bytes())==PINS['archive']
 with zipfile.ZipFile(path) as z:
  assert z.testzip() is None
  b=z.read('state.pkl');journal=z.read('digest.bin')
  assert sha(b)==PINS['state.pkl'] and sha(journal)==PINS['digest.bin']
  state=pickle.loads(b)
 snapshots=iter(state['equity_rows']);ledger={};wins={};selected={};n=0;max_pending_error=D(0)
 with localcontext() as ctx:
  ctx.prec=80
  for lineno,line in enumerate(journal.decode().splitlines(),1):
   for e in rows(line):
    if isinstance(e,str):
     fields=e.split('|');assert len(fields)==6,(lineno,e)
     r=next(snapshots);n+=1
     assert int(fields[0])==r['time_ms'] and len(ledger)==r['active_campaigns'],(lineno,len(ledger),r['active_campaigns'])
     assert float(total(ledger))==r['reserved_risk'],(lineno,total(ledger),r['reserved_risk'])
     p=pending_total(ledger);diag=D(str(r['current_stop_plus_pending_risk_diagnostic']))-D(str(r['current_stop_risk_diagnostic']))
     max_pending_error=max(max_pending_error,abs(p-diag));assert abs(p-diag)<D('1e-10'),(lineno,p,diag)
     if any(lineno in w for w in WINDOWS.values()):selected[lineno]={'snapshot':r,'C_exact':str(total(ledger)),'pending_exact':str(p),'components':deepcopy(ledger)}
     continue
    typ=e.get('event') or e.get('reason');cid=e.get('campaign_id')
    if "time_ms" not in e:continue
    if lineno in WINDOWS and typ=='TC2_ADD_ON_STOP_ORDER_ARMED':
     wins[lineno]={'arm':e,'before':deepcopy(ledger),'C_before':str(total(ledger)),'P_before':str(pending_total(ledger))}
    if typ in ('INITIAL_STOP_ORDER_ARMED','REVERSAL_OPEN_EXECUTION_RESERVED'):
     assert cid not in ledger,(lineno,cid)
     ledger[cid]={'symbol':e['symbol'],'filled':[],'pending':{'kind':'INITIAL','risk':D(str(e['risk_quote'])),'margin':D(str(e['margin_quote'])),'arm_line':lineno}}
    elif typ=='TC2_ADD_ON_STOP_ORDER_ARMED':
     c=ledger[cid];assert c['filled'] and c['pending'] is None,(lineno,cid)
     c['pending']={'kind':'ADD_ON','risk':D(str(e['risk_quote'])),'margin':D(str(e['margin_quote'])),'arm_line':lineno}
    elif typ=='C3_MODELED_FULL_FILL_COMMITMENT_RECONCILED':
     c=ledger[cid];assert c['pending'] and c['pending']['risk']==D(e['planned']) and c['pending']['kind']==e['purpose'],(lineno,e,c)
     c['filled'].append(D(e['obligation']));c['pending']=None
    elif typ in ('PENDING_INITIAL_REPLACED','PENDING_INITIAL_REPLACEMENT_OLD_RETIRED'):
     old=ledger.pop(e['old_campaign_id']);assert not old['filled'] and old['pending']
    elif typ in ('PENDING_ENTRY_INVALIDATED','PENDING_ORDER_EXPIRED','PENDING_EXPOSURE_CANCELLED','PENDING_EXPOSURE_CANCELLED_ON_CLOSE'):
     c=ledger[cid];assert c['pending']
     if c['pending']['kind']=='INITIAL':del ledger[cid]
     else:c['pending']=None
    elif typ=='CAMPAIGN_CLOSED':
     ledger.pop(cid)
    if lineno in wins and typ=='TC2_ADD_ON_STOP_ORDER_ARMED':
     wins[lineno].update(after=deepcopy(ledger),C_after=str(total(ledger)),P_after=str(pending_total(ledger)))
    if any(lineno==v[1] for v in WINDOWS.values()) and typ=='PORTFOLIO_RISK_CAP_0_60PCT':selected[lineno]=e
  assert next(snapshots,None) is None and n==210240 and not ledger
  for arm,(prev,probe,close) in WINDOWS.items():
   w=wins[arm];r=selected[probe];a=selected[prev];b=selected[close];eq=D(str(r['equity']));c0=D(w['C_before']);c1=D(w['C_after']);cap=D('.006')
   # Exact source semantics: BTC first in symbol order; no funding, fills, exits,
   # or position quantity mutation from the preceding snapshot to BTC arm/probe.
   # W1 probe removes only the still-unfilled SOL PENDING_INITIAL from active;
   # _equity skips PENDING_INITIAL. W2 probe is a rejected new ETH initial.
   assert w['before'][w['arm']['campaign_id']]['pending'] is None
   assert c0==D(a['C_exact']) and c1==D(b['C_exact'])
   assert c1-c0==D(str(w['arm']['risk_quote']))
   if arm==332443:
    sol=[x for x in w['after'].values() if x['symbol']=='SOLUSDT'];assert len(sol)==1 and not sol[0]['filled'] and sol[0]['pending']['kind']=='INITIAL'
    assert float(c1-sol[0]['pending']['risk'])==r['reserved']
   else:assert float(c1)==r['reserved']
   interval=journal.decode().splitlines()[prev:probe]
   events=[(i+prev+1,e) for i,l in enumerate(interval) for e in rows(l) if isinstance(e,dict)]
   allowed={'TC2_ADD_ON_STOP_ORDER_ARMED','PENDING_INITIAL_REPLACEMENT_REQUESTED','PROTECTIVE_STOP_TIGHTENED'}
   assert all(e.get('event') in allowed or (not e.get('event') and ('signal'in e or e.get('reason')=='PORTFOLIO_RISK_CAP_0_60PCT')) for _,e in events),events
   ep=D(str(a['snapshot']['equity']));ec=D(str(b['snapshot']['equity']))
   assert c1<=eq*cap and c1>ec*cap
   w.update(probe=r,probe_line=probe,mark_phase='M5_OPEN',E_admission=str(eq),E_direct_BTC_record=False,E_recovered_from_same_phase_invariant=True,prior_snapshot=a['snapshot'],close_snapshot=b['snapshot'],X_at_admission=str(c1-eq*cap),X_at_previous_equity=str(c1-ep*cap),X_close=str(c1-ec*cap),opening_to_close_equity_delta=str(ec-eq),pre_to_open_equity_delta=str(eq-ep),margin_arm=str(w['arm']['margin_quote']),margin_admission_total='UNAVAILABLE_NO_PER_SYMBOL_OPEN_MARKS',sequence=events)
 return {'pins':PINS,'snapshots_exact':n,'max_pending_diagnostic_roundoff':str(max_pending_error),'windows':wins,'no_market_replay':True,'exact_exchange_equity':False,'scope':'R107 modeled journal; original engine SHA pinned in metadata'}

if __name__=='__main__':
 r=audit(sys.argv[1]);Path(sys.argv[2]).write_text(json.dumps(r,default=str,indent=2,sort_keys=True)+'\n')
 print('SNAPSHOTS',r['snapshots_exact'],'EXACT')
 for n,w in r['windows'].items():print(n,{k:w[k] for k in ('E_admission','C_before','C_after','P_before','P_after','X_at_admission','X_close','opening_to_close_equity_delta')})
