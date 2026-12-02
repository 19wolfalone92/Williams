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
# Test-selection metadata only; runtime sees the original market inputs.
EXTENDED_CASES = {"R44-053": (1732734330000, 1732748400000, 7200),
                  "R44-125": (1732248330000, 1732262400000, 11400)}
EXTENDED_MANIFEST_SHA = "378e591c07a53dccf8773cad76cf6a9996468221a4139bbe570cd158dbbd6e08"
SHORT_SOURCE_SHA = {"r65-synchronized-tape-24h.json": "05dd6a9ce112c062ca802b305e47492691af6c75e978c346e21fed6207959e25",
                    "r63-original-history.json": "e19f7a17a15110751ebfa311f8d082798e1b6b3b080d67a2536e1f358b5fb062"}
INPUT_NAMES = ("r65-synchronized-tape-24h.json", "r63-original-history.json",
               "original-mark1m-15-symbols.json", "original-funding-15-symbols.json")
SYMBOLS = set("BTC ETH BNB SOL XRP DOGE ADA LINK AVAX LTC SUI NEAR DOT TRX BCH".split())
SYMBOLS = {s + "USDT" for s in SYMBOLS}


def load_extended_input(directory, case):
    receipt = json.loads((directory / "r70-input-receipt.json").read_bytes())
    start, end, seconds = EXTENDED_CASES[case]
    if (receipt.get("schema") != "R70_EXTENDED_INPUT_V1" or receipt.get("case_id") != case
            or (receipt.get("start_ms"), receipt.get("end_exclusive_ms"), receipt.get("observation_seconds")) != (start, end, seconds)
            or receipt.get("speed") != 1 or receipt.get("manifest_sha256") != EXTENDED_MANIFEST_SHA
            or receipt.get("m1_m5_matches") != 720 or set(receipt.get("files", {})) != set(INPUT_NAMES)):
        raise ValueError("Invalid extended source receipt")
    inputs = {n: (directory / n).read_bytes() for n in INPUT_NAMES}
    digests = {n: hashlib.sha256(data).hexdigest() for n, data in inputs.items()}
    if digests != receipt["files"]:
        raise ValueError("Extended input digest mismatch")
    if case == "R44-053" and any(digests[n] != sha for n, sha in (SHORT_SOURCE_SHA | FINANCIAL_INPUTS).items()):
        raise ValueError("Pinned SHORT input mismatch")
    tape = json.loads(inputs[INPUT_NAMES[0]])
    if tape.get("schema") != "R70_EXTENDED_CAUSAL_V1" or set(tape["cases"]) != {case}:
        raise ValueError("Extended tape case mismatch")
    row = tape["cases"][case]
    if row["observed_at_ms"] != start or row["end_exclusive_ms"] != end or set(row["symbols"]) != SYMBOLS:
        raise ValueError("Extended tape coverage mismatch")
    history = json.loads(inputs[INPUT_NAMES[1]])
    for s in SYMBOLS:
        for frame, count in {"1h":840, "6h":140,"4h":200,"1d":200,"5m":1000,"15m":300}.items():
            rows = history[s+":"+frame]
            if len(rows) < count or any(r[6] >= row["cutoff_ms"] for r in rows):
                raise ValueError("Insufficient or future history")
    return inputs, tape, receipt


def validate_extended_trace(proof, receipt, financial_inputs):
    # The committed sequence must be complete, not merely a final clock value.
    start = receipt["start_ms"]
    now = proof.get("model_now_ms", 0)
    if (proof.get("case_id") != receipt["case_id"] or proof.get("historical_clock_start_ms") != start
            or not start <= now < receipt["end_exclusive_ms"] or proof.get("r70_source_digests") != receipt["files"]):
        return False
    boundaries = list(range((start//300000+1)*300000, now+1, 300000))
    funding = json.loads(financial_inputs["original-funding-15-symbols.json"])
    settlements = sorted({r["fundingTime"] for req in funding["requests"] for r in req["result"] if start <= r["fundingTime"] <= now})
    return (proof.get("r70_committed_boundaries") == boundaries
            and proof.get("r70_committed_funding") == settlements
            and abs(now-proof.get("android_wall_start_ms",0)-proof.get("r70_model_elapsed_ms",-1_000_000)) <= 15000)


def observation_contract(proof, requested_seconds):
    """Separately validate duration, sequence and early lifecycle termination.

    This is test evidence validation, not a production clock or order timeout.
    No tolerance is used to waive the monotonic duration or required boundary.
    The existing device clock alignment/continuity tolerances are preserved.
    """
    duration = requested_seconds * 1000
    start = proof.get("observation_start_monotonic_ms")
    end = proof.get("observation_end_monotonic_ms")
    market_start = proof.get("observation_start_market_ms")
    market_end = proof.get("observation_end_market_ms")
    reason = proof.get("termination_reason")
    result = {"requested_observation_ms": duration,
              "effective_observation_ms": proof.get("effective_observation_ms"),
              "start_monotonic_ms": start, "end_monotonic_ms": end,
              "start_market_ms": market_start, "end_market_ms": market_end,
              "expected_terminal_market_ms": proof.get("expected_terminal_market_ms"),
              "termination_reason": reason, "first_failure": proof.get("first_failure"),
              "cleanup_result": proof.get("cleanup_result"),
              "full_horizon": False, "valid_early_terminal": False, "valid": False}
    if (proof.get("requested_observation_ms") != duration
            or proof.get("effective_observation_ms") != duration
            or not all(type(v) is int for v in (start, end, market_start, market_end))
            or not 0 <= start <= end or not 0 < market_start <= market_end
            or proof.get("expected_terminal_market_ms") != market_start + duration
            or abs((end-start)-(market_end-market_start)) > 1000):
        return result
    actual = [b for b in proof.get("r70_committed_boundaries", []) if market_start < b <= market_end]
    expected = list(range((market_start//300000+1)*300000, market_start+duration+1, 300000))
    observed_expected = list(range((market_start//300000+1)*300000, market_end+1, 300000))
    result.update(processed_m5_boundaries=actual, expected_m5_boundaries=expected,
                  actual_duration_ms=end-start, actual_market_duration_ms=market_end-market_start,
                  funding_events=[t for t in proof.get("r70_committed_funding", []) if market_start<=t<=market_end])
    if (actual != observed_expected or proof.get("request_count") != len(proof.get("requests", []))
            or proof.get("snapshot_count") != len(proof.get("snapshots", []))):
        return result
    full = end-start >= duration and market_end >= market_start+duration and all(b in actual for b in expected)
    bounded = [x for x in proof.get("snapshots", []) if x.get("stage") == "r67_bounded_probe_result"]
    completed = (len(bounded) == 1 and bounded[0].get("core_campaign_observed") is True
                 and isinstance(bounded[0].get("proof"), dict)
                 and bool(bounded[0]["proof"].get("campaign_id")))
    early = (reason == "CORE_CAMPAIGN_OBSERVED" and completed and proof.get("status") == "OBSERVED"
             and proof.get("first_failure") is None and proof.get("cleanup_result") == "COMPLETE")
    exhausted = (full and reason == "FULL_HORIZON_NO_CAMPAIGN" and len(bounded) == 1
                 and bounded[0].get("core_campaign_observed") is False
                 and bounded[0].get("proof") is None and proof.get("status") == "FAIL")
    result.update(full_horizon=full, valid_early_terminal=early,
                  valid=(early or exhausted))
    return result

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
    parser.add_argument("--history", type=Path)
    parser.add_argument("--extended-input", type=Path)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--observation-seconds", type=int, default=900)
    parser.add_argument("--offset-minutes", type=int, nargs="+", default=[0, 515])
    parser.add_argument("--case-ids", nargs="+", choices=["R44-079", "R44-119", *EXTENDED_CASES], default=["R44-079", "R44-119"])
    args = parser.parse_args()
    # This destructive test setup is restricted to the disposable Actions job.
    if os.environ.get("GITHUB_ACTIONS") != "true" or os.environ.get("WILLIAMS_DISPOSABLE_EMULATOR") != "true":
        raise RuntimeError("An explicitly disposable GitHub Actions emulator is required")
    if shell("getprop", "ro.kernel.qemu").stdout.strip() != b"1":
        raise RuntimeError("Physical devices are prohibited")
    if shell("getprop", "ro.hardware").stdout.strip() not in (b"ranchu", b"goldfish"):
        raise RuntimeError("Unexpected emulator hardware")
    extended = None
    if args.extended_input is not None:
        if len(args.case_ids) != 1 or args.case_ids[0] not in EXTENDED_CASES or args.offset_minutes != [0] or args.history is not None:
            raise ValueError("Extended qualification requires a single exact source window, offset zero")
        inputs, tape, extended = load_extended_input(args.extended_input, args.case_ids[0])
        raw, history = (inputs[n] for n in INPUT_NAMES[:2])
        financial_inputs = {n: inputs[n] for n in FINANCIAL_INPUTS}
        if args.observation_seconds != extended["observation_seconds"]:
            raise ValueError("Extended observation duration mismatch")
    else:
        if args.history is None or any(c in EXTENDED_CASES for c in args.case_ids) or not 60 <= args.observation_seconds <= 1800:
            raise ValueError("Invalid legacy observation window")
        raw, tape = load_tape()
        financial_inputs = load_financial_inputs()
        history = args.history.read_bytes()
    if any(x < 0 for x in args.offset_minutes):
        raise ValueError("Invalid bounded observation offset")
    args.output.mkdir(parents=True, exist_ok=True)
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
                        "requested_observation_seconds": args.observation_seconds,
                        "tape_sha256": hashlib.sha256(raw).hexdigest(), "status": "FAILED"}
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
                    if extended:
                        for n, digest in extended["files"].items():
                            command[-1:-1] = ["-e", "r70_" + n, digest]
                    item["instrumentation_observation_ms"] = args.observation_seconds * 1000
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
                    result = shell("run-as", PACKAGE, "cat", f"files/r67-{case}.json", check=False, timeout=180)
                    (args.output / f"{tag}.json").write_bytes(result.stdout)
                    log = (args.output / f"{tag}.log").read_text(errors="replace")
                    item["instrumentation_success_marker"] = f"R67_CORE_CAMPAIGN_OBSERVED {case}" in log
                    if "HISTORY_SQLITE_FAIL:" in log:
                        item["instrumentation_failure"] = log.split("HISTORY_SQLITE_FAIL:", 1)[1].splitlines()[0].strip()
                    proof = json.loads(result.stdout)
                    observed = (proc.returncode == 0 and result.returncode == 0 and proof.get("status") == "OBSERVED"
                                and f"R67_CORE_CAMPAIGN_OBSERVED {case}" in log)
                    if extended:
                        item["extended_prefix_complete"] = validate_extended_trace(proof, extended, financial_inputs)
                        item["observation_contract"] = observation_contract(proof, args.observation_seconds)
                        item["extended_trace_complete"] = (item["extended_prefix_complete"]
                            and item["observation_contract"]["valid"])
                        observed = observed and item["extended_trace_complete"]
                    item["status"] = "OBSERVED" if observed else "FAILED"
                    item["scope"] = "Core Android lifecycle; not full Demo, fault, funding, liquidity or EQ qualification"
                except (OSError, ValueError, RuntimeError, subprocess.SubprocessError) as error:
                    item["error"] = f"{type(error).__name__}: {error}"
                    item["termination_reason"] = "TECHNICAL_TIMEOUT" if isinstance(error, subprocess.TimeoutExpired) else "TECHNICAL_FAILURE"
                    result = shell("run-as", PACKAGE, "cat", f"files/r67-{case}.json", check=False, timeout=180)
                    (args.output / f"{tag}-failure.json").write_bytes(result.stdout)
                finally:
                    cleanup_errors = []
                    def cleanup(name, action):
                        try:
                            result = action()
                            if result.returncode != 0:
                                cleanup_errors.append({"stage": name, "return_code": result.returncode})
                            return result
                        except (OSError, RuntimeError, subprocess.SubprocessError) as error:
                            cleanup_errors.append({"stage": name, "error": f"{type(error).__name__}: {error}"})
                            return None
                    capture = cleanup("logcat", lambda: adb("logcat", "-d", "-t", "2000", check=False))
                    if capture is not None:
                        (args.output / f"{tag}-logcat.txt").write_bytes(capture.stdout)
                    stopped = cleanup("force_stop", lambda: shell("am", "force-stop", PACKAGE, check=False))
                    # Even a killed instrumentation may leave intact incremental
                    # evidence. Preserve it before clearing the disposable app.
                    suffixes = ("progress.json", "requests.jsonl", "snapshots.jsonl")
                    if item["status"] == "OBSERVED":
                        # Complete final JSON already contains both lossless arrays.
                        suffixes = ("progress.json",)
                    for suffix in suffixes:
                        recovered = cleanup("capture_" + suffix, lambda: shell("run-as", PACKAGE, "cat", f"files/r67-{case}.json.{suffix}", check=False, timeout=180))
                        if recovered is not None and recovered.returncode == 0:
                            (args.output / f"{tag}.{suffix}").write_bytes(recovered.stdout)
                    cleared = cleanup("clear", lambda: shell("pm", "clear", PACKAGE, check=False))
                    item["host_cleanup"] = {"force_stop_return_code": None if stopped is None else stopped.returncode,
                                             "clear_return_code": None if cleared is None else cleared.returncode,
                                             "errors": cleanup_errors}
                    if cleanup_errors:
                        item["status"] = "FAILED"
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
