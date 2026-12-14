"""Read-only source-pivot audit of four frozen digest transcripts. No replay.
Only loads trusted, hash-pinned self-generated compact signal pickle archives.
"""
import collections,hashlib,io,json,pickle,sys,zipfile
from pathlib import Path
H=3_600_000

def sha(p):
    with open(p,'rb') as f:return hashlib.file_digest(f,'sha256').hexdigest()

def main(root,out):
    au=root/'r104/Williams_R104_resume_730day.zip'
    assert sha(au)=='cbed550c89bc2f2acf59e33336f8eb4e8c8df0db0b4a9dc7ec198b3ddb4651bb'
    pivots=collections.defaultdict(set);stats=collections.Counter();extended=set()
    with zipfile.ZipFile(au) as z:
        m={name.lstrip('./'):h for h,name in (r.split(maxsplit=1) for r in z.read('MANIFEST.sha256').decode().splitlines())}
        for name in sorted(n for n in z.namelist() if n.startswith('compact_signals/') and n.endswith('.pkl')):
            blob=z.read(name);assert hashlib.sha256(blob).hexdigest()==m[name];d=pickle.loads(blob);del blob
            for rows in d['signals'].values():
                for row in rows:
                    s=row['signal'];stats['observations']+=1
                    if s.signal_type.value!='FRACTAL':continue
                    t=s.signal_bar_time_ms;c=s.setup_context.get('fractal_center_time_ms');pivots[s.signal_id].add(c);stats['fractal_observations']+=1
                    if c is None or t-c<2*H or (t-c)%H:stats['invalid_proof']+=1
                    elif t-c>2*H:extended.add(s.signal_id);stats['extended_observations']+=1
            del d
            print(name,flush=True)
        stats['unique_fractal_ids']=len(pivots);stats['extended_ids']=len(extended);stats['ambiguous_ids']=sum(len(p)!=1 for p in pivots.values())
    def pivot(sid):
        _,_,_,type_,t=sid.split(':');t=int(t)
        if type_!='FRACTAL':return t,t
        p=pivots.get(sid,set());return t-2*H,next(iter(p)) if len(p)==1 else None
    result={'signal_audit':dict(stats),'variants':{},'differences':[]}
    paths={'Fixed_T':('r105_work/r16/checkpoint.zip','fc114fb30fc2b99a1a69fb274844dcb0b22b1a6ef80b656744abeb9cc7540bd7'), 'Fixed_U':('r105_work/fu/checkpoint.zip','77f9efe487e704b6f4961e313f098001d997db931e530e345d85cad37df14261'), 'Adaptive_T':('r105_work/at/checkpoint.zip','da3d9ea92f3798a6ff3a2c2d2187aa79fd634b8861f35987505c3b8a1f537f85')}
    for variant in ('Fixed_T','Fixed_U','Adaptive_T','Adaptive_U'):
        if variant=='Adaptive_U':
            with zipfile.ZipFile(au) as z:blob=z.read('checkpoint.zip');assert hashlib.sha256(blob).hexdigest()==m['checkpoint.zip']
            src=io.BytesIO(blob)
        else:
            path,expected=paths[variant];src=root/path;assert sha(src)==expected
        count=collections.Counter();h=hashlib.sha256();dec=json.JSONDecoder()
        with zipfile.ZipFile(src) as z:
            meta=json.loads(z.read('metadata.json'))
            with z.open('digest.bin') as f:
                for line in f:
                    h.update(line)
                    if b'PENDING_INITIAL_REPLACEMENT_REQUESTED' not in line:continue
                    assert line.startswith(b'{');remaining=line.decode().strip()
                    while remaining:
                        r,end=dec.raw_decode(remaining);remaining=remaining[end:].strip()
                        if remaining.startswith('\\n'):remaining=remaining[2:].lstrip()
                        if r.get('event')!='PENDING_INITIAL_REPLACEMENT_REQUESTED':continue
                        count['requests']+=1
                        a,b=pivot(r['old_signal_id']);c,d=pivot(r['new_signal_id'])
                        if b is None or d is None:count['missing_or_ambiguous']+=1
                        elif d>b:count['proven_newer']+=1
                        else:
                            count['not_proven_newer']+=1;result['differences'].append({'variant':variant,'old_inferred':a,'new_inferred':c,'old_actual':b,'new_actual':d,'event':r})
                        count['extended_in_request']+=int((b is not None and a!=b) or (d is not None and c!=d))
            assert h.hexdigest()==meta['digest'];count['transcript_digest_match']=1
        result['variants'][variant]=dict(count);out.write_text(json.dumps(result,indent=2));print(variant,count,flush=True)
    return result
if __name__=='__main__':main(*map(Path,sys.argv[1:]))
