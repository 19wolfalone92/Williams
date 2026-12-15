"""Run the actual NativeEngine historical scanner in disposable Android processes.

Original R54 recovery data/manifest, no Python scanner or expected signal labels
are sent to the device. Host shards preserve the API 33-36 matrix; API 37 repeats shard 0 as an additional independent device check.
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


def bounded_diagnostics(output, cid):
    """Best effort only: preserve the first failure even if ADB itself is gone."""
    commands = {"adb-devices": ["adb", "devices", "-l"],
                "adb-state": ["adb", "get-state"],
                "logcat": ["adb", "logcat", "-d", "-t", "200"],
                "guest-memory": ["adb", "shell", "cat", "/proc/meminfo"],
                "host-memory": ["free", "-m"], "host-disk": ["df", "-h"]}
    for name, command in commands.items():
        try:
            result = subprocess.run(command, capture_output=True, timeout=8)
            data = (f"exit={result.returncode}\n".encode() + result.stdout + result.stderr)[-100000:]
        except Exception as exc:
            data = str(exc).encode()
        (output / (cid + "-" + name + ".txt")).write_bytes(data)


def emulator_available(api):
    try:
        return (adb("get-state", timeout=8).stdout.strip() == b"device" and
                adb("shell", "getprop", "ro.kernel.qemu", timeout=8).stdout.strip() == b"1" and
                adb("shell", "getprop", "ro.build.version.sdk", timeout=8).stdout.strip() == str(api).encode())
    except (subprocess.SubprocessError, OSError):
        return False


def recover_adb(api):
    """One bounded transport repair, never converts missing evidence into PASS."""
    try:
        adb("start-server", timeout=10)
        adb("reconnect", "offline", check=False, timeout=10)
        adb("wait-for-device", timeout=25)
        return emulator_available(api)
    except (subprocess.SubprocessError, OSError):
        return False


def run(args, cases):
    assert emulator_available(args.api), "Disposable emulator required"
    apk_sha=digest(args.apk.read_bytes())
    assert apk_sha==args.apk.with_name(args.apk.name+".sha256").read_text().split()[0]
    results=[]
    def save():
        tmp=args.output/"summary.tmp"
        tmp.write_text(json.dumps({"head":args.head,"api":args.api,"apk_sha256":apk_sha,
            "expected":len(cases),"results":results,
            "scope":"read-only NativeEngine actual scanner, not full execution admission"},indent=2))
        tmp.replace(args.output/"summary.json")
    def attempt(case, record, suffix):
        cid=case["case_id"]
        label=cid+suffix
        start=time.monotonic()
        proof={"status":"FAIL"}
        try:
            adb("shell","am","force-stop",PACKAGE)
            cleared=adb("shell","pm","clear",PACKAGE)
            assert b"Success" in cleared.stdout,cleared.stdout
            adb("shell","run-as",PACKAGE,"mkdir","-p","files")
            adb("shell","run-as",PACKAGE,"sh","-c","'cat > files/r60-case.json'",input_bytes=compact(case))
            call=adb("shell","am","instrument","-w","-e","r60_mode","historical_scanner",RUNNER,
                     check=False,timeout=100)
            (args.output/(label+".log")).write_bytes(call.stdout+call.stderr)
            remote=adb("shell","run-as",PACKAGE,"cat","files/r60-result.json",check=False)
            if remote.returncode != 0:
                (args.output/(label+"-retrieve-error.log")).write_bytes(remote.stdout+remote.stderr)
                raise RuntimeError("Instrumentation did not produce evidence")
            report=json.loads(remote.stdout)
            assert report["case_id"]==cid and report["input_sha256"]==case["input_sha256"]
            (args.output/(label+".json")).write_bytes(compact(report))
            assert call.returncode==0 and b"R60_NATIVE_SCANNER_OBSERVED" in call.stdout
            assert report["status"]=="SCANNER_PATH_OBSERVED"
            proof.update({k:report[k] for k in ("status","history_rows","elapsed_ms","forbidden_requests")})
        except Exception as exc:
            proof["error"]=str(exc)
            if isinstance(exc,subprocess.CalledProcessError):
                (args.output/(label+"-command-error.log")).write_bytes((exc.stdout or b"")+(exc.stderr or b""))
            proof["device_available_after_failure"]=emulator_available(args.api)
        proof["host_elapsed_ms"]=round((time.monotonic()-start)*1000)
        record["attempts"].append(proof)
        record.update(proof)
        save()
        if proof["status"]!="SCANNER_PATH_OBSERVED": bounded_diagnostics(args.output,label)
        try:
            cleanup=adb("shell","am","force-stop",PACKAGE,check=False)
            if cleanup.returncode!=0:
                proof["cleanup_error"]=cleanup.stderr.decode(errors="replace")[:2000]
        except Exception as exc:
            proof["cleanup_error"]=str(exc)
        save()
        return proof
    adb("shell","svc","wifi","disable")
    adb("shell","svc","data","disable")
    try:
        transport_lost=False
        for i,case in enumerate(cases):
            cid=case["case_id"]
            case=dict(case,recover_short=(i==0))
            record={"case_id":cid,"symbol":case["symbol"],"input_sha256":case["input_sha256"],
                    "apk_sha256":apk_sha,"api":args.api,"head":args.head,"attempts":[]}
            results.append(record)
            if transport_lost:
                record.update(status="NOT_VERIFIED",error="ADB unavailable after bounded repair; scenario never executed")
                save();print(cid,record["status"],flush=True);continue
            proof=attempt(case,record,"")
            if proof["status"]!="SCANNER_PATH_OBSERVED" and not proof.get("device_available_after_failure",True):
                if recover_adb(args.api):
                    adb("shell","svc","wifi","disable")
                    adb("shell","svc","data","disable")
                    retry=attempt(case,record,"-retry1")
                    if retry["status"]=="SCANNER_PATH_OBSERVED":
                        canonical=args.output/(cid+".json")
                        if canonical.exists(): canonical.rename(args.output/(cid+"-first.json"))
                        canonical.write_bytes((args.output/(cid+"-retry1.json")).read_bytes())
                        record.pop("error",None)
                    elif not retry.get("device_available_after_failure",True): transport_lost=True
                else: transport_lost=True
            save()
            print(cid,record["status"],flush=True)
    finally:
        for radio in ("wifi","data"):
            try: adb("shell","svc",radio,"enable",check=False,timeout=8)
            except Exception: pass
    assert len(results)==len(cases) and all(r["status"]=="SCANNER_PATH_OBSERVED" for r in results)


def main():
    p=argparse.ArgumentParser()
    p.add_argument("--root",type=Path,default=Path("research/r54"))
    p.add_argument("--output",type=Path,required=True)
    p.add_argument("--api",type=int,choices=[33,34,35,36,37],default=35)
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
    # Do not silently run an empty shard on API 37 or redistribute the
    # existing 198 observations across earlier Android versions.
    shard = 0 if args.api == 37 else args.api - 33
    selected = [c for i,c in enumerate(cases) if i%4 == shard]
    assert selected
    run(args,selected)

if __name__=="__main__":
    main()
