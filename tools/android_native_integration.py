"""Run the actual NativeEngine historical scanner in disposable Android processes.

Original R54 recovery data/manifest, no Python scanner or expected signal labels
are sent to the device. Host shards follow the existing API 33-36 matrix.
Offline read-only scope: no signed account or final admission qualification.
"""
from __future__ import annotations
import argparse
import hashlib
import json
from decimal import Decimal
from pathlib import Path
import subprocess
import time

PACKAGE = "com.williamsbot.debug"
RUNNER = PACKAGE + ".test/com.williamsbot.HistoryStoreInstrumentation"
MANIFEST_SHA = "26ebaca8afbe6d5f5bd2dc91daec405bdc94481e4244a639579fef9314a5775a"
FRAMES = {"1h":3600000,"4h":14400000,"1d":86400000,"15m":900000,"5m":300000}


def digest(raw):
    return hashlib.sha256(raw).hexdigest()


def compact(obj):
    return json.dumps(obj,separators=(",",":"),ensure_ascii=False).encode()


def fixtures(root):
    raw=(root/"case-manifest.json").read_bytes()
    assert digest(raw)==MANIFEST_SHA
    manifest=json.loads(raw)
    data={}
    for path in sorted((root/"data").glob("*.json")):
        x=json.loads(path.read_bytes())
        symbol,frame,rows=x["symbol"],x["interval"],x["rows"]
        step=FRAMES[frame]
        assert len(rows)==x["limit"] and rows[0][0]==x["startTime"] and rows[-1][6]==x["endTime"]
        assert all(len(r)==12 and r[0]%step==0 and r[6]==r[0]+step-1 and
                   (i==0 or r[0]-rows[i-1][0]==step) for i,r in enumerate(rows)),path
        data[symbol,frame]=rows
    assert len(data)==75
    for symbol,proof in manifest["h1_overlap"].items():
        rows=[r for r in data[symbol,"1h"] if r[0]>=proof["first_open_ms"]][:proof["rows"]]
        text="".join(",".join([str(r[0])]+[format(Decimal(x).normalize(),"f") for x in r[1:6]])+"\n" for r in rows)
        assert len(rows)==proof["rows"] and digest(text.encode())==proof["sha256"]
    result=[]
    for case in manifest["cases"]:
        symbol,cutoff=case["symbol"],case["cutoff_ms"]
        frames={f:[r for r in data[symbol,f] if r[6]<cutoff][-501:] for f in FRAMES}
        h1=frames["1h"]
        assert len(h1)==501 and h1[-1][6]+1==cutoff
        digits=max(0,max(-Decimal(r[i]).normalize().as_tuple().exponent for r in h1 for i in range(1,5)))
        result.append(dict(case,frames=frames,input_sha256=digest(compact(h1)),
                           inferred_tick=str(Decimal(1).scaleb(-digits))))
    assert len(result)==198 and len({c["case_id"] for c in result})==198
    return result


def adb(*args, check=True, timeout=30, input_bytes=None):
    return subprocess.run(["adb",*args],input=input_bytes,capture_output=True,timeout=timeout,check=check)


def run(args, cases):
    assert adb("shell","getprop","ro.kernel.qemu").stdout.strip()==b"1", "Disposable emulator required"
    assert adb("shell","getprop","ro.build.version.sdk").stdout.strip()==str(args.api).encode()
    apk_sha=digest(args.apk.read_bytes())
    assert apk_sha==args.apk.with_name(args.apk.name+".sha256").read_text().split()[0]
    results=[]
    # Interceptor is fail closed even without this second isolation boundary.
    adb("shell","svc","wifi","disable")
    adb("shell","svc","data","disable")
    try:
        for i,case in enumerate(cases):
            cid=case["case_id"]
            case=dict(case,recover_short=(i==0))
            record={"case_id":cid,"symbol":case["symbol"],"input_sha256":case["input_sha256"],
                    "apk_sha256":apk_sha,"api":args.api,"head":args.head}
            start=time.monotonic()
            try:
                adb("shell","am","force-stop",PACKAGE)
                cleared=adb("shell","pm","clear",PACKAGE)
                assert b"Success" in cleared.stdout,cleared.stdout
                adb("shell","run-as",PACKAGE,"mkdir","-p","files")
                adb("shell","run-as",PACKAGE,"sh","-c","'cat > files/r60-case.json'",input_bytes=compact(case))
                call=adb("shell","am","instrument","-w","-e","r60_mode","historical_scanner",RUNNER,
                         check=False,timeout=100)
                (args.output/(cid+".log")).write_bytes(call.stdout+call.stderr)
                remote=adb("shell","run-as",PACKAGE,"cat","files/r60-result.json",check=False)
                if remote.returncode==0:
                    report=json.loads(remote.stdout)
                    assert report["case_id"]==cid and report["input_sha256"]==case["input_sha256"]
                    (args.output/(cid+".json")).write_bytes(compact(report))
                    record["status"]=report["status"]
                    record["history_rows"]=report["history_rows"]
                    record["elapsed_ms"]=report["elapsed_ms"]
                    record["forbidden_requests"]=report["forbidden_requests"]
                    assert call.returncode==0 and b"R60_NATIVE_SCANNER_OBSERVED" in call.stdout
                    assert report["status"]=="SCANNER_PATH_OBSERVED"
                else:
                    raise RuntimeError("Instrumentation did not produce evidence")
            except Exception as exc:
                record["status"]="FAIL"
                record["error"]=str(exc)
            finally:
                adb("shell","am","force-stop",PACKAGE,check=False)
            record["host_elapsed_ms"]=round((time.monotonic()-start)*1000)
            results.append(record)
            (args.output/"summary.json").write_text(json.dumps({"head":args.head,"api":args.api,
                "apk_sha256":apk_sha,"expected":len(cases),"results":results,
                "scope":"read-only NativeEngine actual scanner, not full execution admission"},indent=2))
            print(cid,record["status"],flush=True)
    finally:
        adb("shell","svc","wifi","enable",check=False)
        adb("shell","svc","data","enable",check=False)
    assert len(results)==len(cases) and all(r["status"]=="SCANNER_PATH_OBSERVED" for r in results)


def main():
    p=argparse.ArgumentParser()
    p.add_argument("--root",type=Path,default=Path("research/r54"))
    p.add_argument("--output",type=Path,required=True)
    p.add_argument("--api",type=int,choices=[33,34,35,36],default=35)
    p.add_argument("--apk",type=Path)
    p.add_argument("--head",default="")
    p.add_argument("--prepare-only",action="store_true")
    args=p.parse_args()
    args.output.mkdir(parents=True,exist_ok=True)
    cases=fixtures(args.root)
    (args.output/"fixture-index.json").write_text(json.dumps(
        [{k:v for k,v in c.items() if k!="frames"} for c in cases],indent=2))
    if args.prepare_only:
        print("Original fixture cases:",len(cases),"H1 rows:",sum(len(c["frames"]["1h"]) for c in cases))
        return
    assert args.apk and len(args.head)==40
    run(args,[c for i,c in enumerate(cases) if i%4==args.api-33])

if __name__=="__main__":
    main()
