"""Read-only qualification of BTCUSDT 2024-10-28 UTC source conflict."""
import argparse, csv, hashlib, io, json, zipfile
from datetime import datetime, timezone
from decimal import Decimal as D, getcontext
from pathlib import Path
from urllib.request import urlopen

getcontext().prec = 50
DAY = int(datetime(2024, 10, 28, tzinfo=timezone.utc).timestamp()) * 1000
H = 3600000
TARGETS = (DAY + 20*H, DAY + 21*H)
BASE = 'https://data.binance.vision/data/futures/um/'
FIELDS = ('openTime','open','high','low','close','volume','closeTime','quoteVolume','numberOfTrades','takerBuyBaseVolume','takerBuyQuoteVolume')
SOURCES = {
    'monthly_h1': 'monthly/klines/BTCUSDT/1h/BTCUSDT-1h-2024-10.zip',
    'daily_h1': 'daily/klines/BTCUSDT/1h/BTCUSDT-1h-2024-10-28.zip',
    'daily_m5': 'daily/klines/BTCUSDT/5m/BTCUSDT-5m-2024-10-28.zip',
    'daily_m1': 'daily/klines/BTCUSDT/1m/BTCUSDT-1m-2024-10-28.zip',
    'trades': 'daily/trades/BTCUSDT/BTCUSDT-trades-2024-10-28.zip',
    'aggTrades': 'daily/aggTrades/BTCUSDT/BTCUSDT-aggTrades-2024-10-28.zip',
}

def sha(raw): return hashlib.sha256(raw).hexdigest()

def fetch(out, name, rel):
    dst = out / (name + '.zip')
    url = BASE + rel
    with urlopen(url + '.CHECKSUM', timeout=45) as r: check = r.read()
    dst.with_suffix('.zip.CHECKSUM').write_bytes(check)
    expected = check.decode().split()[0].lower()
    assert len(expected) == 64 and all(c in '0123456789abcdef' for c in expected)
    digest = hashlib.sha256()
    with urlopen(url, timeout=90) as r, dst.open('wb') as f:
        while block := r.read(1 << 20): digest.update(block); f.write(block)
    assert digest.hexdigest() == expected, 'official checksum mismatch'
    with zipfile.ZipFile(dst) as z: assert len(z.infolist()) == 1 and z.testzip() is None
    if name == 'monthly_h1': assert expected == 'e3dcb9fe9d70fea19dfbdc5294044da69b9061c6f7411e99468825fac1ce8d61'
    return dst, {'url':url,'bytes':dst.stat().st_size,'sha256':expected}

def rows(path):
    with zipfile.ZipFile(path) as z, z.open(z.namelist()[0]) as raw:
        it = csv.reader(io.TextIOWrapper(raw, encoding='utf-8-sig', newline=''))
        for i, r in enumerate(it):
            if i == 0 and not r[0].isdigit(): continue
            yield r

def candle_aggregate(path, step, daily):
    result = {}; day_seen = []
    for r in rows(path):
        assert len(r) == 12
        t = int(r[0]); end = int(r[6]); assert t % step == 0 and end == t+step-1
        if DAY <= t < DAY + 24*H: day_seen.append(t)
        if t//H*H not in TARGETS: continue
        o,h,l,c,v,q,n,b,bq = [D(r[i]) for i in (1,2,3,4,5,7,8,9,10)]
        assert 0 < l <= min(o,c) <= max(o,c) <= h and min(v,q,n,b,bq) >= 0
        result.setdefault(t//H*H,[]).append((t,o,h,l,c,v,q,n,b,bq))
    assert day_seen == list(range(DAY,DAY+24*H,step)), 'incomplete daily candle grid'
    out = {}
    for t, rr in result.items():
        assert [x[0] for x in rr] == list(range(t,t+H,step))
        out[t] = [t,rr[0][1],max(x[2] for x in rr),min(x[3] for x in rr),rr[-1][4],sum(x[5] for x in rr),t+H-1,sum(x[6] for x in rr),sum(x[7] for x in rr),sum(x[8] for x in rr),sum(x[9] for x in rr)]
    assert set(out) == set(TARGETS)
    return out

def trade_aggregate(path, agg):
    out = {}; prev = prev_time = None; gaps = regressions = count = 0; first = last = None
    for r in rows(path):
        assert len(r) == (7 if agg else 6), 'unrecognized trade schema'
        if agg:
            _, p, q, first_id, last_id, tm, maker = r; qv = D(p)*D(q)
        else:
            first_id, p, q, quote, tm, maker = r; last_id = first_id; qv = D(quote)
        i,j,t = int(first_id),int(last_id),int(tm); p,q = D(p),D(q)
        assert j >= i and DAY <= t < DAY+24*H and p>0 and q>0 and qv>0
        assert maker.lower() in ('true','false')
        if prev is not None:
            gaps += int(i != prev+1); regressions += int(t < prev_time)
        if first is None: first = [i,t]
        last = [j,t]; prev,prev_time = j,t; count += 1
        hour = t//H*H
        if hour not in TARGETS: continue
        x = out.setdefault(hour,[hour,p,p,p,p,D(0),hour+H-1,D(0),0,D(0),D(0)])
        x[2]=max(x[2],p); x[3]=min(x[3],p); x[4]=p; x[5]+=q; x[7]+=qv; x[8]+=j-i+1
        if maker.lower()=='false': x[9]+=q; x[10]+=qv
    assert count>0
    return out, {'records':count,'first':first,'last':last,'id_discontinuities':gaps,'timestamp_regressions':regressions,'exact_day_coverage_not_implied_by_checksum':True}

def compare(a,b):
    if a is None or b is None: return None
    return [f for f,x,y in zip(FIELDS,a,b) if D(str(x)) != D(str(y))]

def main():
    p=argparse.ArgumentParser();p.add_argument('--out',type=Path,required=True);p.add_argument('--r54',type=Path,required=True);a=p.parse_args();a.out.mkdir(parents=True,exist_ok=True)
    report={'scope':'public archive diagnostic only; not qualification or source substitution','source_qualification':'SOURCE_CONFLICT','sources':{},'errors':{},'comparisons':{},'trade_continuity':{}}
    data={}
    try:
        raw=a.r54.read_bytes();assert sha(raw)=='944f3a567b59b77dcbda78eba6ecfa93b9b6dd4920a877f958fafbd50e2ced2a'
        data['r54']={int(r[0]):r[:11] for r in json.loads(raw)['rows'] if int(r[0]) in TARGETS};assert set(data['r54'])==set(TARGETS)
        report['sources']['r54']={'sha256':sha(raw)}
        for name,rel in SOURCES.items():
            try:
                path,receipt=fetch(a.out,name,rel);report['sources'][name]=receipt
                if name in ('trades','aggTrades'): data[name],report['trade_continuity'][name]=trade_aggregate(path,name=='aggTrades')
                else: data[name]=candle_aggregate(path,60000 if name.endswith('m1') else 300000 if name.endswith('m5') else H,name.startswith('daily'))
            except Exception as e: report['errors'][name]=type(e).__name__+': '+str(e)
        for t in TARGETS:
            report['comparisons'][str(t)]={f'{x}__{y}':compare(data[x].get(t),data[y].get(t)) for i,x in enumerate(data) for y in list(data)[i+1:]}
        report['aggregated_rows']=data
    finally:
        (a.out/'report.json').write_text(json.dumps(report,indent=2,default=str)+'\n')
    print(json.dumps({k:v for k,v in report.items() if k!='aggregated_rows'},indent=2,default=str))
    if report['errors']: raise SystemExit(2)

if __name__=='__main__': main()
