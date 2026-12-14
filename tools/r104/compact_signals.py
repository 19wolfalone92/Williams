"""Preserve computed causal signals without duplicating immutable price arrays.
Use as --previous for preparation, including equal cutoff for reconstruction.
Only read trusted, hash-verified generated artifacts.
"""
import argparse,json,pickle
from pathlib import Path
from tools.r103.run_prefix import sha

def compact(root,out):
 out.mkdir(exist_ok=False,parents=True);m=json.loads((root/'prepare.json').read_text());result=[]
 for row in m['symbols']:
  sym=row['symbol'];p=root/(sym+'.pkl');assert sha(p)==row['prepared_sha256']
  with p.open('rb') as f:x=pickle.load(f)
  assert x['signal_end']==row['signal_end']
  dest=out/(sym+'.pkl')
  with dest.open('wb') as f:pickle.dump({'signals':x['signals'],'signal_end':x['signal_end']},f,protocol=5)
  result.append(dict(row,full_prepared_sha256=row['prepared_sha256'],prepared_sha256=sha(dest),compact_signals_only=True));del x
 (out/'prepare.json').write_text(json.dumps(dict(m,symbols=result),indent=2))
if __name__=='__main__':
 p=argparse.ArgumentParser();p.add_argument('root',type=Path);p.add_argument('out',type=Path);a=p.parse_args();compact(a.root,a.out)
