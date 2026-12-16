"""Independent exact-decimal verification of archived R95 snapshot witnesses."""
import json,sys
from pathlib import Path
from decimal import Decimal as D
p=Path(sys.argv[1]);rows=json.loads((p/'equity_breaches.json').read_text());phase=json.loads((p/'equity_event_phase_reconciliation.json').read_text());results=[];k=D('.006')
for r in rows:
 c,e,oldc,olde=map(D,(r['commitment'],r['equity'],r['prior_commitment'],r['prior_equity']));x=c-k*e;old=oldc-k*olde;dc=c-oldc;de=e-olde
 assert x==D(r['excess']) and old==D(r['prior_excess']) and dc==D(r['delta_commitment']) and de==D(r['delta_equity']) and x-old==dc-k*de
 results.append({'utc':r['utc'],'X':str(x),'delta_C':str(dc),'delta_E':str(de),'delta_X':str(x-old),'counterfactual_fixed_C':str(oldc-k*e),'identity':'PASS'})
assert D(results[-1]['X'])==D('0.009880128718042')
ev=phase['event'];assert D(ev['new_reserved_risk'])-D(ev['old_reserved_risk'])==D(phase['delta_reserve_from_replacement']);assert D(results[1]['counterfactual_fixed_C'])==D(phase['breach_if_commitment_unchanged'])
print(json.dumps({'scope':'exact archived modeled snapshots; not exchange or intrabar proof','results':results,'phase':phase,'global_cap':'FAIL; arbitrary external equity shock with positive C violates cap','conditional_bound':'C + max_delta_C <= 0.006 * (E + min_delta_E), requiring proven simultaneous bounds'},indent=2))
