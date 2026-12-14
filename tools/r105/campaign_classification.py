"""Loss attribution from frozen events; observational labels, not entry verdicts."""
import collections, gzip, json, shutil, sys, tempfile, zipfile
from pathlib import Path
from tools.r105.paired_campaigns import events

def main(root,au,out):
 stats={}
 with tempfile.TemporaryDirectory() as d:
  temp=Path(d)/'au.zip'
  with zipfile.ZipFile(au) as z,z.open('checkpoint.zip') as f,temp.open('wb') as t:shutil.copyfileobj(f,t)
  for name,p in [('Fixed_T',root/'r16/checkpoint.zip'),('Fixed_U',root/'fu/checkpoint.zip'),('Adaptive_T',root/'at/checkpoint.zip'),('Adaptive_U',temp)]:
   count=collections.Counter();closed=0
   with gzip.open(out/(name+'_campaign_diagnostics.jsonl.gz'),'wt',encoding='utf-8') as f:
    for r in events(p):
     if 'initial_wise_man' not in r or 'MFE_R_lower' not in r:continue
     closed+=1
     if r['net_pnl']<0:
      labels=['NET_LOSS']
      if r['gross_pnl']>0:labels.append('POSITIVE_GROSS_NEGATIVE_NET')
      elif r['gross_pnl']<0:labels.append('NEGATIVE_GROSS')
      else:labels.append('FLAT_GROSS_NEGATIVE_NET')
      if r['MFE_R_lower']>=1:labels.append('MODELED_MFE_AT_LEAST_1R')
      if r['MFE_R_upper']>=1>r['MFE_R_lower']:labels.append('MFE_1R_INDETERMINATE')
      labels.append('EXIT:'+r['exit_reason'])
     else:labels=['NONNEGATIVE_NET']
     count.update(labels)
     # All original economic/structural fields kept; none is a method verdict.
     f.write(json.dumps({'variant':name,'diagnostic_labels':labels,'methodological_classification':'NOT_INDEPENDENTLY_QUALIFIED','original':r},default=str,separators=(',',':'))+'\n')
   stats[name]={'closed':closed,'labels':dict(count)};print(name,stats[name],flush=True)
 (out/'campaign_diagnostic_counts.json').write_text(json.dumps(stats,indent=2))
if __name__=='__main__':main(Path(sys.argv[1]),Path(sys.argv[2]),Path(sys.argv[3]))
