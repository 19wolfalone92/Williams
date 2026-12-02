"""Build immutable R70 test inputs from verified public source archives.

This is offline market-input preparation only. It never writes application
state, signals, triggers or orders. Original R68 inputs remain unchanged.
"""
from __future__ import annotations

import argparse
import csv
import gzip
import hashlib
import io
import json
from collections import defaultdict
from decimal import Decimal as D
from pathlib import Path
import urllib.request
import zipfile

ROOT = Path(__file__).resolve().parents[1]
M1, M5, H1, H6 = 60_000, 300_000, 3_600_000, 21_600_000
MANIFEST_SHA = '378e591c07a53dccf8773cad76cf6a9996468221a4139bbe570cd158dbbd6e08'
SYMBOLS = ('BTCUSDT','ETHUSDT','BNBUSDT','SOLUSDT','XRPUSDT','DOGEUSDT','ADAUSDT','LINKUSDT','AVAXUSDT','LTCUSDT','SUIUSDT','NEARUSDT','DOTUSDT','TRXUSDT','BCHUSDT')
# Test window selection only. No target symbol, direction or order price is
# used by the production scanner. Start buffer is a test-design constraint.
CASES = {
    'R44-053': (1732734000000, 1732748400000, 'SOLUSDT', 7200),
    'R44-125': (1732248000000, 1732262400000, 'LTCUSDT', 11400),
}
BASE = 'https://data.binance.vision/data/futures/um/'


def digest(raw):
    return hashlib.sha256(raw).hexdigest()


def encoded(value):
    return json.dumps(value, separators=(',', ':'), sort_keys=True).encode()


def require(condition, reason):
    if not condition:
        raise ValueError(reason)


def verified_bytes(path, expected):
    raw = path.read_bytes()
    require(digest(raw) == expected, f'SHA-256 mismatch: {path}')
    return raw


def csv_rows(raw):
    with zipfile.ZipFile(io.BytesIO(raw)) as archive:
        require(len(archive.namelist()) == 1 and archive.testzip() is None, 'Invalid source ZIP')
        rows = list(csv.reader(io.TextIOWrapper(archive.open(archive.namelist()[0]), encoding='utf-8-sig', newline='')))
    require(bool(rows), 'Empty archive')
    return rows[1:] if not rows[0][0].isdigit() else rows


def bars(raw, step):
    result = []
    for r in csv_rows(raw):
        require(len(r) == 12, 'Invalid candle schema')
        t, close = int(r[0]), int(r[6])
        require(t % step == 0 and close == t + step - 1, 'Invalid candle boundary')
        o,h,l,c = map(D,r[1:5])
        require(0 < l <= min(o,c) <= max(o,c) <= h, 'Invalid OHLC')
        require(all(D(r[i]) >= 0 for i in (5,7,8,9,10)), 'Invalid volume')
        result.append([t,*r[1:6],close,r[7],int(r[8]),*r[9:12]])
    require(bool(result) and [r[0] for r in result] == list(range(result[0][0],result[-1][0]+step,step)), 'Candle gap/duplicate')
    return result


def interval(rows, start, end, step):
    result = [r for r in rows if start <= r[0] < end]
    require([r[0] for r in result] == list(range(start,end,step)), 'Incomplete requested interval')
    return result


def aggregate(rows, duration, step):
    groups = defaultdict(list)
    for r in rows:
        groups[r[0]//duration*duration].append(r)
    out = []
    for t, rs in sorted(groups.items()):
        if [r[0] for r in rs] != list(range(t,t+duration,step)):
            continue
        d = lambda r,i: D(str(r[i]))
        out.append([t,rs[0][1],str(max(d(r,2) for r in rs)),str(min(d(r,3) for r in rs)),rs[-1][4],
                    str(sum(d(r,5) for r in rs)),t+duration-1,str(sum(d(r,7) for r in rs)),
                    sum(int(r[8]) for r in rs),str(sum(d(r,9) for r in rs)),str(sum(d(r,10) for r in rs)), '0'])
    return out


CANDLE_FIELDS = ('openTime','open','high','low','close','volume','closeTime','quoteVolume','numberOfTrades','takerBuyBaseVolume','takerBuyQuoteVolume','ignore')


def compare_rows(a,b):
    """All 11 meaningful fields must agree exactly; retain ignored field too."""
    require(len(a)==len(b)==12, 'Invalid overlap candle schema')
    return [{'field':field,'a':str(x),'b':str(y),'text_equal':str(x)==str(y),
             'decimal_equal':D(str(x))==D(str(y)) if i<11 else None, 'meaningful':i<11}
            for i,(field,x,y) in enumerate(zip(CANDLE_FIELDS,a,b))]


def merge_rows(*sources, names=None, conflict_path=None, context=None):
    merged = {}
    provenance = {}
    names = names or [f'source-{i}' for i in range(len(sources))]
    require(len(names)==len(sources),'Invalid source identities')
    conflicts=[]
    for name,rows in zip(names,sources):
        for r in rows:
            old = merged.get(r[0])
            if old is not None:
                comparisons=compare_rows(old,r)
                if not all(c['decimal_equal'] for c in comparisons if c['meaningful']):
                    conflicts.append({'openTime':r[0],'a_source':provenance[r[0]],'b_source':name,'a_row':old,'b_row':r,'fields':comparisons})
            else:
                merged[r[0]] = r
                provenance[r[0]]=name
    if conflicts:
        if conflict_path is not None:
            conflict_path.parent.mkdir(parents=True,exist_ok=True)
            conflict_path.write_bytes(encoded({'status':'FAIL','context':context,'conflicts':conflicts})+b'\n')
        raise ValueError(f'Original source overlap differs at {conflicts[0]["openTime"]}; {len(conflicts)} exact conflicts')
    return [merged[t] for t in sorted(merged)]


def original(data, manifest, symbol, kind, frame):
    r = next(x for x in manifest['archives'] if x['symbol']==symbol and x['kind']==kind and x['frame']==frame and x['month']=='2024-11')
    require(r['status'] != 'VERIFIED_REPAIRED', 'Unexpected repaired November archive')
    path = data/'original'/f'portfolio-archives-{symbol}'/r['path']
    raw = verified_bytes(path,r['sha256'])
    require(len(raw)==int(r['bytes']), 'Archive size mismatch')
    return raw,r


def fetch_public(url, path, expected=None):
    """Use checksum plus optional pinned prior SHA; never substitute prices."""
    path.parent.mkdir(parents=True,exist_ok=True)
    checksum = path.with_suffix(path.suffix+'.CHECKSUM')
    if not checksum.exists():
        with urllib.request.urlopen(url+'.CHECKSUM',timeout=30) as resp:
            checksum.write_bytes(resp.read())
    actual = checksum.read_text().split()[0].lower()
    require(len(actual)==64 and all(c in '0123456789abcdef' for c in actual), 'Invalid official checksum')
    if expected:
        require(actual==expected, 'Historical source checksum changed')
    if not path.exists():
        with urllib.request.urlopen(url,timeout=60) as resp:
            path.write_bytes(resp.read())
    return verified_bytes(path,actual),actual


def raw_prefix(symbol, cutoff, h1, m5, october=None, conflict_path=None, october_receipt=None):
    files = {f:json.loads((ROOT/'research/r54/data'/f'{symbol}-{f}.json').read_text())['rows'] for f in ('1h','4h','1d')}
    extensions = []
    extension_path=None
    for path in sorted((ROOT/'research/r64/h6-extension').glob('batch-*.json')):
        item = json.loads(path.read_text())['symbols'].get(symbol)
        if item:
            require(not extensions, 'Duplicate H6 extension')
            extensions = item['rows']
            extension_path=path
    require(bool(extensions), 'Missing original H6 extension')
    saved=ROOT/'research/r54/data'/f'{symbol}-1h.json'
    joined = merge_rows(files['1h'],extensions,october or [],h1,
                        names=[str(saved.relative_to(ROOT)),str(extension_path.relative_to(ROOT)), 'official October H1 ZIP','verified November H1 ZIP'],
                        conflict_path=conflict_path,
                        context={'symbol':symbol,'interval':'1h','type':'USD-M Contract Price','r54_sha256':digest(saved.read_bytes()),
                                 'h6_extension_sha256':digest(extension_path.read_bytes()),'october':october_receipt})
    before = [r for r in joined if r[6] < cutoff]
    require(len(before)>=840 and [r[0] for r in before]==list(range(before[0][0],before[-1][0]+H1,H1)), 'Insufficient or noncontiguous H1/H6 prehistory')
    h6 = aggregate(before,H6,H1)
    require(len(h6)>=140, 'Insufficient closed H6 history')
    recent_m5 = [r for r in m5 if r[6]<cutoff][-1500:]
    require(len(recent_m5)==1500, 'Insufficient M5 prehistory')
    frames = {'1h':before[-1500:],'6h':h6[-1500:],'5m':recent_m5,'15m':aggregate(recent_m5,3*M5,M5)}
    for f in ('4h','1d'):
        frames[f] = [r for r in files[f] if r[6]<cutoff]
    for f,count in {'1h':500,'6h':140,'5m':500,'15m':140,'4h':140,'1d':140}.items():
        require(len(frames[f])>=count, f'{symbol}:{f} insufficient history')
        require(all(r[6]<cutoff for r in frames[f]), 'Future history row')
    return frames


def build(data, out, case, *, allow_download=False):
    cutoff,end,target,seconds = CASES[case]
    start=cutoff+330_000
    require(start+(seconds+240)*1000 < end, 'Observation outside source interval')
    manifest_raw=verified_bytes(ROOT/'research/r70/november-source-manifest.json',MANIFEST_SHA)
    manifest=json.loads(manifest_raw)
    out.mkdir(parents=True,exist_ok=True)
    financial_source = ROOT/'research/r68'
    old_mark = gzip.decompress((financial_source/'original-mark1m-15-symbols.json.gz').read_bytes())
    old_funding = gzip.decompress((financial_source/'original-funding-15-symbols.json.gz').read_bytes())
    require(digest(old_mark)=='93abdf6006b7c1e2c8d1418f854df6da0c210fea08114e1e5a73c38435589451','Original Mark M1 mismatch')
    require(digest(old_funding)=='f46ddea60bdc3e31fd749ccd15e132b0be924e5815dd28865b29e1a3bae78750','Original funding mismatch')
    old_mark_obj=json.loads(old_mark)
    old_covered=old_mark_obj['start_ms']<=cutoff and end<=old_mark_obj['end_exclusive_ms']
    existing_m1=defaultdict(list)
    for r in old_mark_obj['requests']:
        require(not r['isError'],'Source M1 request error')
        existing_m1[r['request']['symbol']].extend(r['result'])
    tape={'schema':'R70_EXTENDED_CAUSAL_V1','scope':'Original closed price bars; no trading decisions','cases':{case:{'case_id':case,'symbol':target,'cutoff_ms':cutoff,'observed_at_ms':start,'end_exclusive_ms':end,'symbols':{}}}}
    history={}; receipts=[]; marks=[]; fundings=[]; overlaps=0; baseline_overlaps=0
    for s in SYMBOLS:
        c,cr=original(data,manifest,s,'klines','5m'); m,mr=original(data,manifest,s,'markPriceKlines','5m'); h,hr=original(data,manifest,s,'klines','1h')
        c,m,h=bars(c,M5),bars(m,M5),bars(h,H1)
        receipts.extend({'symbol':s,'kind':r['kind'],'frame':r['frame'],'sha256':r['sha256'],'path':r['path']} for r in (cr,mr,hr))
        oct_rows=None
        oct_receipt=None
        if case=='R44-125':
            pinned=json.loads((ROOT/'research/r70/october-warmup-sha256.json').read_text())[s]
            relative=f'monthly/klines/{s}/1h/{s}-1h-2024-10.zip'; path=data/'r70-public'/relative
            if not allow_download and not path.exists():
                raise FileNotFoundError(f'Original October warmup missing: {s}')
            if allow_download:
                raw,sha=fetch_public(BASE+relative,path,pinned)
            else:
                raw,sha=verified_bytes(path,pinned),pinned
            oct_rows=bars(raw,H1)
            oct_receipt={'symbol':s,'kind':'October H1 warmup','sha256':sha,'path':relative,'url':BASE+relative,'bytes':len(raw)}
            receipts.append(oct_receipt)
        frames=raw_prefix(s,cutoff,h,c,oct_rows,out/f'{s}-source-conflict.json',oct_receipt)
        history.update({f'{s}:{f}':v for f,v in frames.items()})
        values={}
        for kind,step,rs,r in [('klines',M5,c,cr),('markPriceKlines',M5,m,mr),('closed_h1',H1,h,hr)]:
            values[kind]={'archive_member':r['path'],'archive_sha256':r['sha256'],'rows':interval(rs,cutoff,end,step)}
        tape['cases'][case]['symbols'][s]=values
        if old_covered:
            mr1=interval(existing_m1[s],cutoff,end,M1)
        else:
            relative=f'daily/markPriceKlines/{s}/1m/{s}-1m-2024-11-22.zip';path=data/'r70-public'/relative
            if not allow_download:
                raise FileNotFoundError(f'Original Mark M1 missing/unchecked: {s}')
            raw,sha=fetch_public(BASE+relative,path)
            # Include the original UTC midnight minute for Model B.
            day_start=cutoff//86_400_000*86_400_000
            day_mark=interval(bars(raw,M1),day_start,end,M1)
            mr1=interval(day_mark,cutoff,end,M1)
            for a,b in zip(aggregate(day_mark,M5,M1),interval(m,day_start,end,M5)):
                require(a[0]==b[0] and list(map(D,a[1:5]))==list(map(D,b[1:5])), 'Original midnight M1/M5 OHLC mismatch')
                baseline_overlaps+=1
            receipts.append({'symbol':s,'kind':'Mark M1','sha256':sha,'path':relative})
            f,fr=original(data,manifest,s,'fundingRate','')
            fund_rows=csv_rows(f)
            require(not [r for r in fund_rows if start<=int(r[0])<end], 'Funding exists in active window; original exact Mark settlement input required')
            receipts.append({'symbol':s,'kind':'fundingRate','sha256':fr['sha256'],'path':fr['path'],'window_events':0,'before_account_start': [r for r in fund_rows if day_start<=int(r[0])<start]})
            marks.append({'isError':False,'request':{'symbol':s},'result':day_mark})
            fundings.append({'isError':False,'symbol':s,'result':[]})
        m5_from_m1=aggregate(mr1,M5,M1)
        require(len(m5_from_m1)==len(values['markPriceKlines']['rows']),'M1/M5 coverage mismatch')
        for a,b in zip(m5_from_m1,values['markPriceKlines']['rows']):
            require(a[0]==b[0] and list(map(D,a[1:5]))==list(map(D,b[1:5])), 'Original M1/M5 OHLC mismatch')
            overlaps+=1
    if old_covered:
        mark_raw,funding_raw=old_mark,old_funding
    else:
        day_start=cutoff//86_400_000*86_400_000
        mark_raw=encoded({'start_ms':day_start,'end_exclusive_ms':end,'interval':'1m','requests':marks})
        funding_raw=encoded({'start_ms':day_start,'end_exclusive_ms':end,'requests':fundings,'scope':'No original funding events after isolated account initialization in this window; earlier events retained in source receipt, no modeled pre-start position'})
    outputs={'r65-synchronized-tape-24h.json':encoded(tape),'r63-original-history.json':encoded(history),'original-mark1m-15-symbols.json':mark_raw,'original-funding-15-symbols.json':funding_raw}
    for n,raw in outputs.items():
        (out/n).write_bytes(raw)
    receipt={'schema':'R70_EXTENDED_INPUT_V1','case_id':case,'start_ms':start,'end_exclusive_ms':end,'observation_seconds':seconds,'speed':1,'manifest_sha256':MANIFEST_SHA,'files':{n:digest(raw) for n,raw in outputs.items()},'sources':receipts,'m1_m5_matches':overlaps,'midnight_m1_m5_matches':baseline_overlaps,'history_counts':{k:len(v) for k,v in history.items()},'scope':'Verified original price input; NOT scanner admission or actual lifecycle proof'}
    (out/'r70-input-receipt.json').write_bytes(encoded(receipt)+b'\n')
    return receipt


if __name__=='__main__':
    p=argparse.ArgumentParser(description=__doc__);p.add_argument('--data-root',type=Path,required=True);p.add_argument('--output',type=Path,required=True);p.add_argument('--case',choices=CASES,required=True);p.add_argument('--download-public',action='store_true');a=p.parse_args()
    print(json.dumps(build(a.data_root,a.output,a.case,allow_download=a.download_public),indent=2))
