"""Prepare immutable, source-bound market observations for an isolated runtime probe.

No signal, side, quantity, admission, or order is supplied to the Android runtime.
The archived M5 high/low/close is visible only after that M5 candle closes.
This is not tick replay and cannot establish the intra-bar execution price.
"""
from __future__ import annotations
import argparse
import csv
import hashlib
import io
import json
from decimal import Decimal as D
from pathlib import Path
import zipfile

ROOT = Path(__file__).resolve().parents[1]
M5 = 300_000
H1 = 3_600_000
MANIFEST_SHA = '26ebaca8afbe6d5f5bd2dc91daec405bdc94481e4244a639579fef9314a5775a'
CASES = ('R44-079', 'R44-119')

def sha(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()

def require(condition, message):
    if not condition:
        raise ValueError(message)

def read_archive(path: Path):
    raw = path.read_bytes()
    with zipfile.ZipFile(io.BytesIO(raw)) as z:
        require(z.testzip() is None, f'CRC: {path}')
        names = z.namelist()
        require(len(names) == 1 and names[0].endswith('.csv'), f'archive layout: {path}')
        reader = csv.reader(io.StringIO(z.read(names[0]).decode('utf-8-sig')))
        rows = []
        for row in reader:
            if row[0] == 'open_time':
                continue
            rows.append([int(row[0]), *row[1:6], int(row[6]), row[7], int(row[8]), *row[9:12]])
    return rows, sha(raw)

def validate(rows, start, end):
    require([r[0] for r in rows] == list(range(start, end, M5)), 'M5 gap/duplicate/coverage')
    for r in rows:
        require(len(r) == 12 and r[6] == r[0] + M5 - 1, 'M5 row geometry')
        o,h,l,c = map(D,r[1:5]); require(0 < l <= min(o,c) <= max(o,c) <= h, 'M5 OHLC')
        require(all(D(r[i]) >= 0 for i in (5,7,8,9,10)), 'M5 negative volume')

def observed_h1(rows, observed_at):
    """Current forming H1, aggregated only from *already closed* M5 bars."""
    start = observed_at // H1 * H1
    part = [r for r in rows if r[0] >= start and r[6] < observed_at]
    if not part:
        return None
    validate(part, start, start + len(part) * M5)
    return [start, part[0][1], str(max(D(r[2]) for r in part)), str(min(D(r[3]) for r in part)),
            part[-1][4], str(sum(D(r[5]) for r in part)), start + H1 - 1,
            str(sum(D(r[7]) for r in part)), sum(r[8] for r in part),
            str(sum(D(r[9]) for r in part)), str(sum(D(r[10]) for r in part)), '0']

def originals():
    raw = (ROOT/'research/r54/case-manifest.json').read_bytes()
    require(sha(raw) == MANIFEST_SHA, 'original manifest mismatch')
    manifest = json.loads(raw)
    cases = {c['case_id']: c for c in manifest['cases']}
    files = sorted((ROOT/'research/r54/data').glob('*-5m.json'))
    m5 = {p.name.split('-')[0]: json.loads(p.read_bytes())['rows'] for p in files}
    require(len(m5) == 15, 'approved instrument corpus incomplete')
    return cases, m5

def same_row(a, b):
    return len(a) == len(b) == 12 and all(D(str(x)) == D(str(y)) for x,y in zip(a,b))

def build(archive_root: Path):
    cases, old = originals()
    output = {'schema':1, 'source_manifest_sha256':MANIFEST_SHA, 'scope':'Closed M5 observations; no order decisions; MARK_PRICE distinct from CONTRACT_PRICE; not tick execution', 'cases':{}}
    for cid in CASES:
        c=cases[cid]; cutoff=int(c['cutoff_ms']); target=c['symbol']; start=cutoff//H1*H1
        # First complete 5m bar + 30s is available when the normal runtime starts.
        observed_at = start + M5 + 30_000
        record={'case_id':cid, 'symbol':target, 'cutoff_ms':cutoff, 'observed_at_ms':observed_at, 'symbols':{}}
        for symbol in sorted(old):
            a={r[0]:r for r in old[symbol]}
            # Target receives all original post-cutoff bars through the later crossing.
            end=start+(8*H1 if symbol==target else H1)
            item={}
            for kind in ('klines','markPriceKlines'):
                path=archive_root/f'portfolio-archives-{symbol}'/kind/symbol/'5m'/f'{symbol}-5m-2024-11.zip'
                rows,digest=read_archive(path)
                part=[r for r in rows if start <= r[0] < end]
                validate(part,start,end)
                overlap=0
                if kind=='klines':
                    for row in part:
                        if row[0] in a:
                            require(same_row(row,a[row[0]]),f'original overlap mismatch {cid}/{symbol}/{row[0]}')
                            overlap+=1
                    require(overlap==len(part),f'original source overlap incomplete {cid}/{symbol}')
                item[kind]={'archive_sha256':digest,'archive_member':str(path.relative_to(archive_root)), 'r54_overlap':overlap,'rows':part}
            record['symbols'][symbol]=item
        output['cases'][cid]=record
    return output

def verify(data):
    cases, old=originals(); require(data['schema']==1 and data['source_manifest_sha256']==MANIFEST_SHA,'schema/provenance')
    require(set(data['cases'])==set(CASES),'missing case')
    total=0
    for cid,record in data['cases'].items():
        require(record['case_id']==cid and record['symbol']==cases[cid]['symbol'] and record['cutoff_ms']==cases[cid]['cutoff_ms'],'case mismatch')
        start=record['cutoff_ms']//H1*H1
        require(record['observed_at_ms']==start+M5+30_000,'observation clock mismatch')
        require(set(record['symbols'])==set(old),'symbol set mismatch')
        for s,item in record['symbols'].items():
            end=start+(8*H1 if s==record['symbol'] else H1)
            r=item['klines']['rows']; m=item['markPriceKlines']['rows']; validate(r,start,end);validate(m,start,end)
            by_time={row[0]:row for row in old[s]}
            require(len(r)==item['klines']['r54_overlap'] and all(row[0] in by_time and same_row(row,by_time[row[0]]) for row in r),'original M5 mismatch')
            part=observed_h1(r,record['observed_at_ms']); require(part is not None and part[0]==start and part[4]==r[0][4] and part[6]>=record['observed_at_ms'],'current H1 evidence missing')
            for i in range(len(r)):
                t=r[i][6]+1; b=observed_h1(r,t)
                if t%H1==0: require(b is None,'future hour leaked')
                else:
                    require(b is not None and b[4]==r[i][4],'future close leaked')
            total+=len(r)
    return {'cases':len(CASES),'instruments_per_case':15,'exact_contract_m5_r54_matches':total,'mark_m5_rows':total,'future_bar_leaks':0}

def main():
    p=argparse.ArgumentParser();p.add_argument('fixture',type=Path);p.add_argument('--archive-root',type=Path);a=p.parse_args()
    if a.archive_root:
        data=build(a.archive_root);a.fixture.parent.mkdir(parents=True,exist_ok=True);a.fixture.write_text(json.dumps(data,separators=(',',':'))+'\n')
    print(json.dumps(verify(json.loads(a.fixture.read_bytes())),sort_keys=True))
    print('fixture_sha256',sha(a.fixture.read_bytes()))
if __name__=='__main__':main()
