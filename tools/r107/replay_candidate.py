"""R107 composite candidate: exact WM1 source proof, corrected WM3 selection.
Frozen other signal arrays. Original Fixed T prefix verified byte for byte.
Research simulation only, not exchange execution or OOS.
"""
import argparse,gc,hashlib,json,zipfile,os,time
from pathlib import Path
from tools.r104.run import load_both,save_stream
from tools.r104.checkpoint_io import restore_stream
from tools.r103.run_prefix import sha,output,canonical
from tools.r103.corpus import START,END,M
from research.williams_portfolio_engine import PortfolioSimulator

def main():
 p=argparse.ArgumentParser();p.add_argument('--root',type=Path,required=True);p.add_argument('--prefix',type=Path,required=True);p.add_argument('--baseline',type=Path,required=True);p.add_argument('--days',type=int,default=30);a=p.parse_args();root=a.root;out=root/'candidate';out.mkdir(exist_ok=True);bars=out/'bars';bars.mkdir(exist_ok=True)
 audit=json.loads((root/'evidence/wm1_causal_candidates.json').read_text());assert len(audit['symbols'])==15 and not audit.get('baseline_mismatches');changes=audit['changes'];assert len(changes)==58 and all(x['actual_extractor_match'] and x['after'] is None for x in changes);first=min(x['index'] for x in changes)
 common,old,contract=load_both(root/'prepared',bars,START+8640*M,END);extra=dict(policy='T',variant='A',intrabar='ENTRY_FIRST',funding_boundary='BEFORE_OPEN_ACTIONS',jar_sha=None);old.update(extra);contract.update(extra)
 with zipfile.ZipFile(a.baseline) as z:base=json.loads(z.read('metadata.json'));assert base['input_contract']==contract and base['cursor']==210240
 with zipfile.ZipFile(a.prefix) as z:meta=json.loads(z.read('metadata.json'));assert old==meta['input_contract'] and meta['cursor']==8640 and first>=8640
 new={**contract,'intervention':'R107_WM1_EXACT_HALF_AND_WM3_ELIGIBLE_CENTER','baseline_terminal_sha256':sha(a.baseline),'baseline_prefix_sha256':sha(a.prefix),'changes_sha256':hashlib.sha256(canonical(changes).encode()).hexdigest(),'engine_sha256':sha(Path('research/williams_portfolio_engine.py')),'first_changed_cursor':first,'changed_decisions':len(changes)}
 for c in changes:
  rows=common['signals_by_index'][c['symbol']][c['index']];selected=[r for r in rows if r['signal'].signal_id==c['before']];assert len(selected)==1;assert selected[0]['known_at_ms']==c['known_at_ms'] and selected[0]['context']==c['context'];rows.remove(selected[0])
 (out/'intervention.json').write_text(json.dumps({'contract':new,'changes':changes},indent=2));sim=PortfolioSimulator(**common,opposite_policy='T',intrabar_policy='ENTRY_FIRST');gc.collect();t=time.monotonic()
 try:
  if (out/'latest.json').exists():
   latest=json.loads((out/'latest.json').read_text());assert latest['contract']==new;meta=restore_stream(sim,out/'checkpoint.zip',latest['checkpoint_sha256'],new,out/'digest.bin');assert meta['cursor']==latest['cursor'];print('RESUME',meta['cursor'],meta['digest'],flush=True)
  else:
   meta=restore_stream(sim,a.prefix,new['baseline_prefix_sha256'],old,out/'digest.bin');sim.advance(first)
   sim.digest.flush()
   with zipfile.ZipFile(a.baseline) as z,z.open('digest.bin') as f,(out/'digest.bin').open('rb') as prior:
    while b:=prior.read(1<<20):assert f.read(len(b))==b
   print('PREFIX_MATCH',first,sim.digest.hexdigest(),flush=True)
  for stop in list(range(sim._cursor+288*a.days,210240,288*a.days))+[210240]:
   sim.advance(stop);ch=save_stream(sim,out/'checkpoint.zip',new);info={'cursor':stop,'checkpoint_sha256':ch,'event_sha256':sim.digest.hexdigest(),'equity':sim.equity_rows[-1]['equity'],'contract':new};tmp=out/'latest.tmp';tmp.write_text(json.dumps(info));os.replace(tmp,out/'latest.json');print('CHECKPOINT',stop,ch,info['equity'],info['event_sha256'],flush=True)
  output(sim,out,new,ch,0,time.monotonic()-t)
 finally:sim.digest.close()
if __name__=='__main__':main()
