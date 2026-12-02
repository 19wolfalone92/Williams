"""Preserve the exact original BTCUSDT October H1 source conflict.

A diagnostic receipt can be successful while source qualification is FAIL.
The causal LONG preflight remains a separate mandatory fail-closed check.
"""
import argparse
import json
from pathlib import Path
from r70_extended_fixture import BASE, ROOT, H1, bars, compare_rows, digest, fetch_public, verified_bytes

SYMBOL='BTCUSDT'
TARGET=1730145600000
RELATIVE='monthly/klines/BTCUSDT/1h/BTCUSDT-1h-2024-10.zip'


def diagnostic(out, download=False):
    out.mkdir(parents=True,exist_ok=True)
    pinned=json.loads((ROOT/'research/r70/october-warmup-sha256.json').read_text())[SYMBOL]
    path=out/Path(RELATIVE).name
    if download:
        raw,sha=fetch_public(BASE+RELATIVE,path,pinned)
    else:
        raw,sha=verified_bytes(path,pinned),pinned
    archive=bars(raw,H1)
    source=ROOT/'research/r54/data/BTCUSDT-1h.json'
    saved=json.loads(source.read_text())
    api=saved['rows']
    a={r[0]:r for r in api};b={r[0]:r for r in archive}
    common=sorted(set(a)&set(b))
    diffs=[]
    for t in common:
        fields=compare_rows(a[t],b[t])
        if any(f['meaningful'] and not f['decimal_equal'] for f in fields):
            diffs.append({'openTime':t,'api_row':a[t],'archive_row':b[t],'fields':fields})
    assert TARGET in common, 'Missing original conflict row'
    around=[{'openTime':t,'api_row':a[t],'archive_row':b[t],'fields':compare_rows(a[t],b[t])}
            for t in common if abs(t-TARGET)<=2*H1]
    receipt={'schema':'R71_LONG_SOURCE_DIAGNOSTIC_V1','symbol':SYMBOL,'interval':'1h','type':'USD-M Contract Price',
             'api_source':{'endpoint':'https://fapi.binance.com/fapi/v1/klines','request':{k:v for k,v in saved.items() if k!='rows'},
                           'repo_path':str(source.relative_to(ROOT)),'sha256':digest(source.read_bytes())},
             'archive_source':{'url':BASE+RELATIVE,'sha256':sha,'bytes':len(raw),'checksum_url':BASE+RELATIVE+'.CHECKSUM'},
             'common_rows':len(common),'meaningful_conflict_count':len(diffs),'source_qualification':'FAIL' if diffs else 'PASS',
             'target_and_neighbors':around,'all_conflicts':diffs,
             'scope':'Exact original source comparison only; never chooses a source or changes trading data'}
    (out/'source-comparison.json').write_text(json.dumps(receipt,indent=2,ensure_ascii=False)+'\n')
    print(json.dumps({k:v for k,v in receipt.items() if k not in ('all_conflicts','target_and_neighbors')},indent=2))
    return receipt


if __name__=='__main__':
    p=argparse.ArgumentParser(description=__doc__);p.add_argument('--output',type=Path,required=True);p.add_argument('--download-public',action='store_true');args=p.parse_args()
    diagnostic(args.output,args.download_public)
