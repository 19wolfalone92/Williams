"""Controlled BTC source substitution in-memory, original raw files untouched."""
import sys,json,pickle,hashlib,time
from pathlib import Path
import pandas as pd
from research.autonomous_r91.replay import prepare_symbol
from research import run_williams_portfolio_backtest as original
from research.williams_portfolio_engine import _signal_record
from research.autonomous_r91.source_audit import file_sha
E=Path(sys.argv[1]);P=Path(sys.argv[2]);p=Path(sys.argv[3]);assert file_sha(p)==sys.argv[4]
base=pickle.loads(p.read_bytes());symbol='BTCUSDT';audit=json.loads((P/'market/audit.json').read_text());plan=json.loads((P/'evidence/month_plan.json').read_text());records=[r for r in audit['files'] if r['symbol']==symbol and (r['step_ms']==3600000 or r['month']=='2026-10')];api=Path('research/r54/data/BTCUSDT-1h.json');assert file_sha(api)=='944f3a567b59b77dcbda78eba6ecfa93b9b6dd4920a877f958fafbd50e2ced2a';rows={int(x[0]):x for x in json.loads(api.read_text())['rows']};orig=original._load_klines;changes=[]
def load(paths):
 df=orig(paths)
 if len(df)==23400:
  df=df.copy()
  for t in (1730145600000,1730149200000):
   idx=pd.Timestamp(t,unit='ms',tz='UTC');before=df.loc[idx].to_dict();x=rows[t];cols=['open','high','low','close','volume','quote_volume','trades'];df.loc[idx,cols]=list(map(float,[x[1],x[2],x[3],x[4],x[5],x[7],x[8]]));changes.append(dict(t=t,original=before,replaced=df.loc[idx].to_dict()))
 return df
original._load_klines=load
try:s,d,sigs,f,coverage=prepare_symbol((symbol,str(P/'market'),records,plan,base['specs'][symbol]))
finally:original._load_klines=orig
assert len(changes)==2 and f==base['funding_by_index'][symbol]
old=base['data'][symbol];old_s=base['signals_by_index'][symbol];diff=[];ctx_diff=[];all_windows=744
for k,t in enumerate(base['timeline']):
 if int(t)%3600000:continue
 a=old_s.get(k,[]);b=sigs.get(k,[])
 def rec(z):return [_signal_record(symbol,q['signal'],q['known_at_ms'],{}) for q in z]
 if rec(a)!=rec(b):diff.append(dict(index=k,time_ms=int(t),a=rec(a),b=rec(b)))
 if [q['context'] for q in a]!=[q['context'] for q in b]:ctx_diff.append(int(t))
ind_cols=['ao','ac','jaw_current','teeth_current','lips_current'];m=[]
for col in ind_cols:
 a=old['h1_indicators'][col].iloc[-744:];b=d['h1_indicators'][col].iloc[-744:];m.append(dict(col=col,max_abs=float((a-b).abs().max()),changed=int((a!=b).sum())))
base['data'][symbol]=d;base['signals_by_index'][symbol]=sigs;base['funding_by_index'][symbol]=f
out=E/'prepared_btc_api_variant.pkl';out.write_bytes(pickle.dumps(base));sha=file_sha(out)
r=dict(scope='Only two disputed H1 rows substituted from original saved API in memory; no claim source authority. Same prepare pipeline; model uses unchanged M5 execution data.',changes=changes,windows=all_windows,signal_differences=len(diff),differences=diff,context_windows_with_difference=len(ctx_diff),context_times=ctx_diff,indicator_differences=m,coverage=coverage,prepared_sha256=sha,stop_source_last500H1_and_H4_unchanged=bool(old['h1'].iloc[-2744:].equals(d['h1'].iloc[-2744:])))
(E/'R102_BTC_sensitivity.json').write_text(json.dumps(r,default=str,indent=2));print({k:v for k,v in r.items() if k not in ('differences','context_times','coverage')})
