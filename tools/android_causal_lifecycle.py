"""Run the existing production-runtime probe on a disposable, offline emulator.

Only the emulator clock and test inputs are configured. No signal, order,
production state, SQLite record, or readiness flag is supplied by this runner.
Offsets choose independent causal starting windows within the immutable tape;
elapsed replay remains 1x. A failed/missing lifecycle assertion fails the run.
"""
import argparse
import gzip
import hashlib
import json
import os
from pathlib import Path
import subprocess
import time

ROOT = Path(__file__).resolve().parents[1]
PACKAGE = "com.williamsbot.debug"
TAPE_SHA = "755ef9f827c22e87effa8ed52e30d284662cf93a635352dc4612b458e96a933e"
FINANCIAL_INPUTS = {
    "original-mark1m-15-symbols.json": "93abdf6006b7c1e2c8d1418f854df6da0c210fea08114e1e5a73c38435589451",
    "original-funding-15-symbols.json": "f46ddea60bdc3e31fd749ccd15e132b0be924e5815dd28865b29e1a3bae78750",
}


def load_financial_inputs():
    inputs = {}
    for name, digest in FINANCIAL_INPUTS.items():
        raw = gzip.decompress((ROOT / "research/r68" / (name + ".gz")).read_bytes())
        if hashlib.sha256(raw).hexdigest() != digest:
            raise ValueError(f"Original financial input digest mismatch: {name}")
        inputs[name] = raw
    return inputs


def adb(*args, data=None, timeout=60, check=True):
    return subprocess.run(["adb", *args], input=data, capture_output=True,
                          timeout=timeout, check=check)


def shell(*args, **kwargs):
    return adb("shell", *args, **kwargs)


def load_tape():
    raw = gzip.decompress((ROOT / "research/r68/r65-synchronized-tape-24h.json.gz").read_bytes())
    if hashlib.sha256(raw).hexdigest() != TAPE_SHA:
        raise ValueError("Immutable original tape digest mismatch")
    return raw, json.loads(raw)


def publish_clock_release(marker):
    # A consumer waiting for isFile() must never see a partially written JSON.
    # Both files are in the same app-private directory and owned by run-as.
    shell("run-as", PACKAGE, "sh", "-c", "'cat > files/r68-clock-release.json.tmp'",
          data=json.dumps(marker).encode())
    shell("run-as", PACKAGE, "mv", "files/r68-clock-release.json.tmp", "files/r68-clock-release.json")


def synchronize_pre_runtime_clock(case, start, process):
    """Set UTC only after the correct fresh test process has parsed its tape.

    The instrumentation parks before creating the production runtime. Binding
    its marker/release to PID, case and source epoch prevents stale handoff.
    """
    deadline = time.monotonic() + 90
    while True:
        result = shell("run-as", PACKAGE, "cat", "files/r68-clock-ready.json", check=False, timeout=10)
        if result.returncode == 0:
            marker = json.loads(result.stdout)
            break
        if process.poll() is not None:
            raise RuntimeError("Instrumentation exited before pre-runtime clock readiness")
        if time.monotonic() >= deadline:
            raise RuntimeError("Pre-runtime clock readiness timeout")
        time.sleep(0.1)
    pids = shell("pidof", PACKAGE).stdout.decode().split()
    if (marker.get("schema") != "R68_PRE_RUNTIME_CLOCK_V1" or marker.get("case_id") != case
            or marker.get("target_epoch_ms") != start or str(marker.get("pid")) not in pids):
        raise RuntimeError("Pre-runtime clock marker identity mismatch")
    shell("date", "-s", f"@{start // 1000}")
    actual = int(shell("date", "+%s").stdout.strip()) * 1000
    if not start <= actual <= start + 5000:
        raise RuntimeError("Historical Android clock was not set")
    publish_clock_release(marker)
    return {"marker": marker, "android_clock_before_ms": actual,
            "scope": "Clock handoff before production runtime startup; no clock changes during replay"}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--apk", type=Path, required=True)
    parser.add_argument("--test-apk", type=Path, required=True)
    parser.add_argument("--history", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--observation-seconds", type=int, default=900)
    parser.add_argument("--offset-minutes", type=int, nargs="+", default=[0, 515])
    parser.add_argument("--case-ids", nargs="+", choices=["R44-079", "R44-119"], default=["R44-079", "R44-119"])
    args = parser.parse_args()
    # This destructive test setup is restricted to the disposable Actions job.
    if os.environ.get("GITHUB_ACTIONS") != "true" or os.environ.get("WILLIAMS_DISPOSABLE_EMULATOR") != "true":
        raise RuntimeError("An explicitly disposable GitHub Actions emulator is required")
    if shell("getprop", "ro.kernel.qemu").stdout.strip() != b"1":
        raise RuntimeError("Physical devices are prohibited")
    if shell("getprop", "ro.hardware").stdout.strip() not in (b"ranchu", b"goldfish"):
        raise RuntimeError("Unexpected emulator hardware")
    raw, tape = load_tape()
    financial_inputs = load_financial_inputs()
    if not 60 <= args.observation_seconds <= 1800 or any(x < 0 for x in args.offset_minutes):
        raise ValueError("Invalid bounded observation window")
    args.output.mkdir(parents=True, exist_ok=True)
    history = args.history.read_bytes()
    adb("root")
    adb("wait-for-device")
    if shell("id", "-u").stdout.strip() != b"0":
        raise RuntimeError("Disposable emulator cannot set its historical UTC clock")
    shell("settings", "put", "global", "auto_time", "0")
    shell("settings", "put", "global", "auto_time_zone", "0")
    shell("svc", "wifi", "disable")
    shell("svc", "data", "disable")
    adb("install", "-r", "-g", str(args.apk))
    adb("install", "-r", "-t", str(args.test_apk))
    results = []
    try:
        for offset in args.offset_minutes:
            for case, source in tape["cases"].items():
                if case not in args.case_ids:
                    continue
                start = source["observed_at_ms"] + offset * 60_000
                if start + (args.observation_seconds + 240) * 1000 >= source["end_exclusive_ms"]:
                    raise ValueError("Observation exceeds original source interval")
                tag = f"{case}-offset{offset}"
                item = {"case_id": case, "offset_minutes": offset, "start_ms": start,
                        "tape_sha256": TAPE_SHA, "status": "FAILED"}
                results.append(item)
                try:
                    shell("am", "force-stop", PACKAGE)
                    shell("pm", "clear", PACKAGE)
                    shell("pm", "grant", PACKAGE, "android.permission.POST_NOTIFICATIONS")
                    shell("run-as", PACKAGE, "mkdir", "-p", "files")
                    for name, data in [("r63-original-history.json", history),
                                       ("r65-synchronized-tape-24h.json", raw), *financial_inputs.items()]:
                        shell("run-as", PACKAGE, "sh", "-c", f"'cat > files/{name}'", data=data)
                    command = ["shell", "am", "instrument", "-w", "-e", "r67_mode", "causal_lifecycle_probe",
                               "-e", "case_id", case, "-e", "start_ms", str(start),
                               "-e", "clock_handshake", "true",
                               "-e", "observation_ms", str(args.observation_seconds * 1000),
                               f"{PACKAGE}.test/com.williamsbot.HistoryStoreInstrumentation"]
                    began = time.monotonic()
                    with (args.output / f"{tag}.log").open("wb") as log:
                        proc = subprocess.Popen(["adb", *command], stdout=log, stderr=subprocess.STDOUT)
                        try:
                            item["clock_handshake"] = synchronize_pre_runtime_clock(case, start, proc)
                            proc.wait(timeout=args.observation_seconds + 300)
                        finally:
                            if proc.poll() is None:
                                shell("am", "force-stop", PACKAGE, check=False)
                                proc.kill()
                                proc.wait(timeout=10)
                    item["elapsed_seconds"] = time.monotonic() - began
                    item["return_code"] = proc.returncode
                    result = shell("run-as", PACKAGE, "cat", f"files/r67-{case}.json", check=False)
                    (args.output / f"{tag}.json").write_bytes(result.stdout)
                    log = (args.output / f"{tag}.log").read_text(errors="replace")
                    proof = json.loads(result.stdout)
                    observed = (proc.returncode == 0 and result.returncode == 0 and proof.get("status") == "OBSERVED"
                                and f"R67_CORE_CAMPAIGN_OBSERVED {case}" in log)
                    item["status"] = "OBSERVED" if observed else "FAILED"
                    item["scope"] = "Core Android lifecycle; not full Demo, fault, funding, liquidity or EQ qualification"
                except (OSError, ValueError, RuntimeError, subprocess.SubprocessError) as error:
                    item["error"] = f"{type(error).__name__}: {error}"
                    result = shell("run-as", PACKAGE, "cat", f"files/r67-{case}.json", check=False)
                    (args.output / f"{tag}-failure.json").write_bytes(result.stdout)
                finally:
                    (args.output / f"{tag}-logcat.txt").write_bytes(adb("logcat", "-d", "-t", "2000", check=False).stdout)
                    shell("am", "force-stop", PACKAGE, check=False)
                    shell("pm", "clear", PACKAGE, check=False)
                    (args.output / "summary.json").write_text(json.dumps(results, indent=2) + "\n")
    finally:
        shell("date", "-s", f"@{int(time.time())}", check=False)
        shell("settings", "put", "global", "auto_time", "1", check=False)
        shell("svc", "wifi", "enable", check=False)
        shell("svc", "data", "enable", check=False)
    print(json.dumps(results, indent=2))
    if not results or any(x["status"] != "OBSERVED" for x in results):
        raise SystemExit(1)


if __name__ == "__main__":
    main()
