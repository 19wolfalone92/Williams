"""Rehydrate only verified original archives in a fresh local research directory."""
import hashlib,io,json,sys,zipfile
from pathlib import Path
from tools.r107.source_signal_audit import verified,manifest,sha
from tools.r107.reanchor_counterfactual import VARIANTS
from research.run_williams_portfolio_backtest import archive_file_for,load_manifest,verify_archives

def write(path,blob):
 path.parent.mkdir(parents=True,exist_ok=True);path.write_bytes(blob)
def main(root,out,compact):
 paths=sorted((root/'r104').glob('*historical_originals_part*.zip'));assert len(paths)==3
 third=zipfile.ZipFile(paths[2]);m3=manifest(third)
 q=zipfile.ZipFile(io.BytesIO(verified(third,'originals/github-actions-artifact-15046445768.zip',m3['originals/github-actions-artifact-15046445768.zip'])));raw=verified(q,'portfolio-manifest.json','21e5f9ce105d5aeb2ffd636bed0925b3994908e23c3dfe63f78d8683e43f3758');write(out/'qualified/portfolio-manifest.json',raw);write(out/'qualified/portfolio-manifest.json.sha256',q.read('portfolio-manifest.json.sha256'));m,_=load_manifest(out)
 for r in m['archives']:
  if r['status']=='VERIFIED_REPAIRED':write(archive_file_for(out,r),verified(q,r['repaired_path'],r['sha256'],r['bytes']))
 w=zipfile.ZipFile(io.BytesIO(verified(third,'originals/github-actions-artifact-15303589988.zip',m3['originals/github-actions-artifact-15303589988.zip'])));warm=json.loads(w.read('original-warmup-manifest.json'));write(out/'historical_results/warmup_manifest.json',w.read('original-warmup-manifest.json'))
 for r in warm:
  s=r['symbol'];n=Path(r['path']).name;write(out/'warmup'/s/n,verified(w,s+'/'+n,r['sha256'],r['bytes']))
 for path in paths[:2]:
  z=zipfile.ZipFile(path);mm=manifest(z)
  for name in sorted(n for n in z.namelist() if n.endswith('.zip')):
   a=zipfile.ZipFile(io.BytesIO(verified(z,name,mm[name])));sym=a.namelist()[0].split('/')[1];cnt=0
   for r in m['archives']:
    if r['symbol']==sym and r['status']=='VERIFIED_ORIGINAL':write(archive_file_for(out,r),verified(a,r['path'],r['sha256'],r['bytes']));cnt+=1
   print(sym,cnt,flush=True)
 au=root/VARIANTS['Adaptive_U'][0];assert sha(au)==VARIANTS['Adaptive_U'][1]
 with zipfile.ZipFile(au) as z:
  mm=manifest(z)
  for n in z.namelist():
   if n.startswith('compact_signals/'):write(compact/Path(n).name,verified(z,n,mm[n]))
 print('COMPLETE',len(m['archives']),len(warm),len(list(compact.glob('*.pkl'))),'hash pins verified',flush=True)
if __name__=='__main__':main(*map(Path,sys.argv[1:]))
