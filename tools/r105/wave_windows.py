"""Local affected-window market reading / wave hypothesis compare, NOT replay."""
import json,sys
from pathlib import Path
from tools.r103.corpus import records,H
from research.run_williams_portfolio_backtest import archive_file_for,_load_klines,_aggregate_higher
from williams_market_reading import market_reading
from williams_wave_hierarchy import wave_bars_from_dataframe,build_wave_hierarchy

def run(root,changes,out):
 m,w,d=records(root);data={};results=[]
 for x in changes:
  sym=x['symbol'];size=x['frame_hours'];frame={1:'1h',4:'4h',24:'1d'}[size]
  if sym not in data:
   rr=[r for r in m['archives'] if r['symbol']==sym and r['kind']=='klines' and r['frame']=='1h'];ww=[r for r in w if r['symbol']==sym]
   h1=_load_klines([root/'warmup'/sym/Path(r['path']).name for r in ww]+[archive_file_for(root,r) for r in rr]);h4,_=_aggregate_higher(h1,'4h',4*H);d1,_=_aggregate_higher(h1,'1D',24*H);data[sym]={'1h':h1,'4h':h4,'1d':d1}
  for offset in range(6):
   t=x['t']+size*H+offset*H;frames={}
   for f,df in data[sym].items():
    n={'1h':1,'4h':4,'1d':24}[f];end=t-n*H;df=df[df.index.asi8//1000000<=end].tail(500)
    frames[f]=wave_bars_from_dataframe(df)
   bar=frames[frame];r=market_reading(bar,{},frame,t);h=build_wave_hierarchy(frames,t,analysis_frames=('1d','4h','1h'))
   sem={k:r.get(k) for k in ('state','ao_direction','ac_direction','ao_sign','ac_sign','zone','wave_phase','observed_bias','can_place_orders','can_close')}
   semantic_scenarios=[dict(id=s.scenario_id,status=s.status,w4_zero=s.w4_zero,momentum_shift=s.momentum_shift,third_status=(s.third_momentum or {}).get('status')) for s in h.scenarios]
   results.append(dict(case=x,as_of=t,reading=sem,scenarios=semantic_scenarios,warnings=h.warnings,errors=h.frame_errors))
  print(sym,frame,x['t'],flush=True)
 out.write_text(json.dumps(results,indent=2))
if __name__=='__main__':run(Path(sys.argv[1]),json.load(open(sys.argv[2]))['changes'],Path(sys.argv[3]))
