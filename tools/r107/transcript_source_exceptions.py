"""Locate historical source exceptions in original causal transcripts.
Read-only; no inference of counterfactual PnL from a deleted trade.
"""
import collections,hashlib,io,json,sys,zipfile,re
from pathlib import Path
from tools.r107.reanchor_counterfactual import VARIANTS,sha
from research.run_williams_portfolio_backtest import START_MS
M=300000

def main(root,exceptions,out):
    wanted={r['signal_id']:r['reason'] for r in json.loads(exceptions.read_text())['exceptions']}
    result={'variants':{},'prescan_cancellation':{}}
    pattern=re.compile(b'|'.join(re.escape(s.encode()) for s in wanted))
    for variant,(name,pin,cp_pin) in VARIANTS.items():
        path=root/name;assert sha(path)==pin
        with zipfile.ZipFile(path) as outer:
            blob=outer.read('checkpoint.zip');assert hashlib.sha256(blob).hexdigest()==cp_pin
        counts=collections.Counter();hits=[];cancel=[];h=hashlib.sha256();dec=json.JSONDecoder();i=0
        with zipfile.ZipFile(io.BytesIO(blob)) as z:
            meta=json.loads(z.read('metadata.json'))
            with z.open('digest.bin') as f:
                for line in f:
                    h.update(line)
                    if not line.startswith(b'{'):
                        assert int(line.split(b'|',1)[0])==START_MS+(i+1)*M;i+=1;continue
                    if not pattern.search(line) and i!=142416:continue
                    remaining=line.decode().strip()
                    while remaining:
                        if remaining[0]!='{':
                            assert int(remaining.split('|',1)[0])==START_MS+(i+1)*M;i+=1;break
                        r,end=dec.raw_decode(remaining);remaining=remaining[end:].strip()
                        if remaining.startswith('\\n'):remaining=remaining[2:].lstrip()
                        # Complete original event order at the previously ambiguous opening.
                        if i==142416 and variant.endswith('_T') and (r.get('event') in ('CAMPAIGN_CLOSED','PENDING_EXPOSURE_CANCELLED','LOSS_STREAK_LATCHED') or r.get('symbol') in ('LTCUSDT','LINKUSDT') or r.get('signal',[None])[0] in ('LTCUSDT','LINKUSDT') or 'THREE_CONSECUTIVE_LOSSES' in json.dumps(r)):
                            cancel.append(r)
                        raw=json.dumps(r,separators=(',',':'))
                        ids=set(x.decode() for x in pattern.findall(raw.encode()))
                        if not ids:continue
                        for sid in ids:
                            kind=r.get('event','SIGNAL_STATUS_'+r.get('status','UNKNOWN'));counts[wanted[sid]+'|'+kind]+=1
                            hits.append({'index':i,'time_ms':START_MS+i*M,'signal_id':sid,'reason':wanted[sid],'row':r})
            assert h.hexdigest()==meta['digest'];assert i==210240
        result['variants'][variant]={'transcript_sha256':h.hexdigest(),'counts':dict(counts),'hits':hits}
        if cancel:result['prescan_cancellation'][variant]=cancel
        out.write_text(json.dumps(result,indent=2));print(variant,dict(counts),flush=True)
if __name__=='__main__':main(*map(Path,sys.argv[1:]))
