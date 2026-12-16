"""Offline, pinned original-archive auditor. Never downloads or repairs data."""
from __future__ import annotations
import csv, hashlib, io, json, zipfile
from decimal import Decimal
from pathlib import Path
from research.fetch_portfolio_archives import BASE, DATASETS, month_bounds, validate


def sha(raw: bytes) -> str:
    return hashlib.sha256(raw).hexdigest()


def file_sha(path: Path) -> str:
    with path.open('rb') as f:
        return hashlib.file_digest(f, 'sha256').hexdigest()


def write_json(path: Path, obj):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(obj, sort_keys=True, indent=2, allow_nan=False, default=str) + '\n')


def rows(raw):
    with zipfile.ZipFile(io.BytesIO(raw)) as z:
        members = [x for x in z.namelist() if x.endswith('.csv')]
        if len(members) != 1 or z.testzip() is not None:
            raise ValueError('bad CSV archive')
        out = list(csv.reader(io.StringIO(z.read(members[0]).decode('utf-8-sig'))))
    if out and out[0][0].lower() in ('open_time','opentime','calc_time','fundingtime'):
        out = out[1:]
    return out


def compare_hourly(h1, m5):
    """Independent exact-decimal aggregation, no imputation or float tolerance."""
    result=[]
    if len(m5) != 12*len(h1):
        raise ValueError('H1/M5 count mismatch')
    for i, hr in enumerate(h1):
        chunks=m5[i*12:(i+1)*12]
        if [int(x[0]) for x in chunks] != [int(hr[0])+j*300000 for j in range(12)]:
            raise ValueError('H1/M5 grid mismatch')
        obs = {1:Decimal(chunks[0][1]),2:max(Decimal(x[2]) for x in chunks),3:min(Decimal(x[3]) for x in chunks),4:Decimal(chunks[-1][4])}
        for field in (5,7,8,9,10):
            obs[field]=sum((Decimal(x[field]) for x in chunks),Decimal(0))
        differences={str(k):{'h1':hr[k],'m5':str(v)} for k,v in obs.items() if Decimal(hr[k])!=v}
        if differences:
            result.append({'open_ms':int(hr[0]),'fields':differences})
    return result


def audit(plan, original_root: Path, output: Path):
    output.mkdir(parents=True, exist_ok=False)
    bundle_receipts={}
    for name,digest in plan['source_bundles'].items():
        p=original_root/name
        if file_sha(p)!=digest: raise ValueError('outer ZIP hash mismatch '+name)
        bundle_receipts[name]={'sha256':digest,'bytes':p.stat().st_size}
    b1=zipfile.ZipFile(original_root/'Williams_R85_historical_originals_part1.zip')
    b3=zipfile.ZipFile(original_root/'Williams_R85_historical_originals_part3.zip')
    b2=zipfile.ZipFile(original_root/'Williams_R85_historical_originals_part2.zip') if 'Williams_R85_historical_originals_part2.zip' in plan['source_bundles'] else None
    corpus=json.loads(b1.read('corpus_report.json'))
    artifact_hash={x['id']:x['sha256'] for x in corpus['artifacts']}
    def nested(outer,aid):
        raw=outer.read(f'originals/github-actions-artifact-{aid}.zip')
        if sha(raw)!=artifact_hash[aid]: raise ValueError(f'artifact SHA mismatch {aid}')
        return zipfile.ZipFile(io.BytesIO(raw))
    warm=nested(b3,plan['warmup_artifact'])
    manifest=nested(b3,plan['qualified_manifest_artifact']).read('portfolio-manifest.json')
    if sha(manifest)!=plan['qualified_manifest_sha256']: raise ValueError('qualified manifest mismatch')
    qualified={(x['symbol'],x['path']):x for x in json.loads(manifest)['archives']}
    warm_records=json.loads(warm.read('original-warmup-manifest.json'))
    result={'bundles':bundle_receipts,'selected_artifacts':{},'files':[],'comparisons':[],'funding_boundaries':[],'strict_core_conflicts':0,'auxiliary_conflicts':0,'source_scope':'Saved original R85 Binance Vision archive bytes, checked against original CI manifests and qualified manifest; not fresh checksum retrieval. No synthetic data.'}
    for sym in plan['symbols']:
        aid=plan['symbol_artifacts'][sym]
        member=f'originals/github-actions-artifact-{aid}.zip'
        outer=b1 if member in b1.namelist() else b2
        if outer is None: raise ValueError('missing symbol bundle')
        original=nested(outer,aid)
        m=json.loads(original.read('manifest.json'))
        if m['symbol']!=sym or m['source']!=BASE: raise ValueError('source identity mismatch')
        result['selected_artifacts'][sym]={'id':aid,'sha256':artifact_hash[aid],'manifest_sha256':sha(original.read('manifest.json'))}
        local={}
        def preserve(raw,path,record,kind,step,month,aid,url):
            digest=sha(raw)
            if digest!=record['sha256'] or len(raw)!=record['bytes']: raise ValueError('inner file hash/size mismatch '+path)
            start,end=month_bounds(*map(int,month.split('-')))
            facts=validate(raw,kind,step,start,end)
            if not facts['complete'] or facts['rows']!=record['rows']: raise ValueError('invalid rows '+path)
            dst=output/sym/path;dst.parent.mkdir(parents=True,exist_ok=True);dst.write_bytes(raw)
            dst.chmod(0o444)
            result['files'].append({'symbol':sym,'path':str(dst.relative_to(output)),'kind':kind,'step_ms':step,'month':month,'start_ms':start,'end_exclusive_ms':end,'source_url':url,'checksum_url':url+'.CHECKSUM','sha256':digest,'artifact_id':aid,'bytes':len(raw),**facts})
            return raw
        for w in warm_records:
            if w['symbol']!=sym: continue
            n=Path(w['path']).name
            preserve(warm.read(f'{sym}/{n}'),f'warmup/{n}',w,'klines',3600000,w['month'],plan['warmup_artifact'],w['source'])
        for r in m['archive_rows']:
            kind,frame,month=r['kind'],r['frame'],r['month']
            if not (kind=='klines' and frame=='1h') and month not in ('2026-09','2026-10'):continue
            q=qualified[(sym,r['path'])]
            if q['sha256']!=r['sha256'] or r['status']!='VERIFIED' or q['status']!='VERIFIED_ORIGINAL': raise ValueError('unexpected repaired or nonverified selected file')
            step=0 if kind=='fundingRate' else (3600000 if frame=='1h' else 300000)
            raw=preserve(original.read(r['path']),r['path'],r,kind,step,month,aid,BASE+'/'+r['path'])
            if month in ('2026-09','2026-10'): local[(kind,frame,month)]=rows(raw)
        fund=[]
        for month in ('2026-09','2026-10'):
            h1=local['klines','1h',month]; m5=local['klines','5m',month]
            diffs=compare_hourly(h1,m5)
            core=sum(any(k in {'1','2','3','4','5','8'} for k in x['fields']) for x in diffs)
            aux=sum(any(k in {'7','9','10'} for k in x['fields']) for x in diffs)
            result['strict_core_conflicts']+=core; result['auxiliary_conflicts']+=aux
            result['comparisons'].append({'symbol':sym,'month':month,'h1_rows':len(h1),'m5_rows':len(m5),'core_conflicts':core,'auxiliary_conflicts':aux,'differences':diffs})
            fund.extend(local['fundingRate','',month])
        gaps=[{'before':int(a[0]),'after':int(b[0])} for a,b in zip(fund,fund[1:]) if int(b[0])<=int(a[0]) or int(b[0])-int(a[0])>max(int(a[1]),int(b[1]))*3600000+1000]
        result['funding_boundaries'].append({'symbol':sym,'rows':len(fund),'suspected_gaps':gaps,'non_grid_events':sum(int(x[0])%300000!=0 for x in fund),'maximum_offset_ms':max(int(x[0])%300000 for x in fund)})
        if gaps: raise ValueError('cross-month funding gap')
    result['status']='PASS' if not (result['strict_core_conflicts'] or result['auxiliary_conflicts']) else 'FAIL'
    result['total_archives']=len(result['files']);result['total_rows']=sum(x['rows'] for x in result['files'])
    write_json(output/'audit.json',result)
    return result
