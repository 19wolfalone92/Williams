"""Recover exact *original* pre-period ZIPs using the R37/R47 immutable manifest.
No authenticated exchange API, no orders, no inferred seed. Any byte mismatch fails.
"""
import argparse
import concurrent.futures
import csv
import hashlib
import io
import json
from pathlib import Path
import urllib.request
import zipfile

PIN = "bf4e4111b9977f9b1af040d8af7aa283b44f63193fab38249403c67150db980e"
SYMBOLS = "BTCUSDT ETHUSDT BNBUSDT SOLUSDT XRPUSDT DOGEUSDT ADAUSDT LINKUSDT AVAXUSDT LTCUSDT SUIUSDT NEARUSDT DOTUSDT TRXUSDT BCHUSDT".split()
HOUR = 3600000

def digest(raw):
    return hashlib.sha256(raw).hexdigest()

def recover(row, out):
    symbol, month = row["symbol"], row["month"]
    expected_url = f"https://data.binance.vision/data/futures/um/monthly/klines/{symbol}/1h/{symbol}-1h-{month}.zip"
    assert row["source"] == expected_url
    with urllib.request.urlopen(expected_url, timeout=45) as response:
        raw = response.read(2_000_000)
    assert digest(raw) == row["sha256"] and len(raw) == row["bytes"], (symbol, month, "ORIGINAL_BYTES_MISMATCH")
    with zipfile.ZipFile(io.BytesIO(raw)) as archive:
        assert archive.testzip() is None and len(archive.namelist()) == 1
        table = list(csv.DictReader(io.StringIO(archive.read(archive.namelist()[0]).decode())))
    assert len(table) == row["rows"]
    times = [int(x["open_time"]) for x in table]
    assert times == list(range(row["first_ms"],row["last_ms"]+HOUR,HOUR))
    assert all(int(x["close_time"]) == int(x["open_time"])+HOUR-1 for x in table)
    file=out / symbol / f"{symbol}-1h-{month}.zip"
    file.parent.mkdir(parents=True,exist_ok=True)
    file.write_bytes(raw)
    return dict(row, recovered_sha256=digest(raw), status="EXACT_ORIGINAL")

def main():
    parser=argparse.ArgumentParser()
    parser.add_argument("--r37",type=Path,required=True)
    parser.add_argument("--r47",type=Path,required=True)
    parser.add_argument("--output",type=Path,required=True)
    args=parser.parse_args()
    raw=args.r37.read_bytes()
    assert digest(raw)==PIN and args.r47.read_bytes()==raw
    manifest=json.loads(raw)
    assert len(manifest)==120 and {(r["symbol"],r["month"]) for r in manifest}=={
        (s,f"2024-{m:02}") for s in SYMBOLS for m in range(3,11)}
    args.output.mkdir(parents=True,exist_ok=True)
    (args.output/"original-warmup-manifest.json").write_bytes(raw)
    results=[]
    with concurrent.futures.ThreadPoolExecutor(max_workers=8) as pool:
        futures={pool.submit(recover,row,args.output):row for row in manifest}
        for f in concurrent.futures.as_completed(futures):
            row=futures[f]
            try:
                results.append(f.result())
            except Exception as e:
                results.append(dict(row,status="FAIL",error=str(e)))
    results.sort(key=lambda r:(r["symbol"],r["month"]))
    (args.output/"verification.json").write_text(json.dumps(results,indent=2))
    count=sum(x["status"]=="EXACT_ORIGINAL" for x in results)
    print(f"Exact original warmup ZIPs: {count}/120")
    assert count==120

if __name__=="__main__":
    main()
