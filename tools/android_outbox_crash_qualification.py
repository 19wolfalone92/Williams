"""External ADB orchestrator for actual process death on a disposable emulator.

No credentials, no live or Demo network. The test APK invokes the production
coordinator and SQLite; its deterministic exchange peer has a separate durable
snapshot. A marker is written only at the named boundary. The host kills the
parked process, verifies its disappearance, then starts a new instrumentation.
"""
from __future__ import annotations
import argparse
import hashlib
import json
from pathlib import Path
import subprocess
import time

PACKAGE = "com.williamsbot.debug"
RUNNER = PACKAGE + ".test/com.williamsbot.HistoryStoreInstrumentation"


def adb(*args, check=True, timeout=30):
    return subprocess.run(["adb", *args], capture_output=True, text=True,
                          timeout=timeout, check=check)


def read_remote(name):
    result = adb("shell", "run-as", PACKAGE, "cat", "files/" + name, check=False)
    return json.loads(result.stdout) if result.returncode == 0 else None


def instrument(mode, window, direction):
    return ["adb", "shell", "am", "instrument", "-w", "-e", "r58_mode", mode,
            "-e", "window", str(window), "-e", "direction", direction, RUNNER]


def run(output, apk):
    if adb("shell", "getprop", "ro.kernel.qemu").stdout.strip() != "1":
        raise RuntimeError("Disposable emulator required")
    output.mkdir(parents=True, exist_ok=True)
    digest = hashlib.sha256(apk.read_bytes()).hexdigest()
    if digest != apk.with_name(apk.name + ".sha256").read_text().split()[0]:
        raise RuntimeError("APK checksum mismatch")
    results = []
    for window in range(1, 10):
        for direction in ("LONG", "SHORT"):
            tag = f"r58_{window}_{direction}"
            adb("shell", "am", "force-stop", PACKAGE)
            adb("shell", "run-as", PACKAGE, "rm", "-f", f"files/{tag}.marker.json",
                f"files/{tag}.marker.json.bak", f"files/{tag}.result.json")
            with (output / (tag + "-crash.log")).open("w") as log:
                process = subprocess.Popen(instrument("crash", window, direction),
                                           stdout=log, stderr=subprocess.STDOUT)
                try:
                    deadline = time.monotonic() + 40
                    marker = None
                    while time.monotonic() < deadline:
                        marker = read_remote(tag + ".marker.json")
                        if marker is not None:
                            break
                        if process.poll() is not None:
                            raise RuntimeError(f"{tag}: exited before boundary")
                        time.sleep(0.25)
                    if marker is None:
                        raise RuntimeError(f"{tag}: boundary not reached")
                    pid = int(marker["pid"])
                    before = adb("shell", "ps", "-A", "-o", "PID,NAME").stdout
                    if not any(row.split()[0] == str(pid) and PACKAGE in row
                               for row in before.splitlines() if row.split()):
                        raise RuntimeError(f"{tag}: marker process not present")
                    adb("shell", "am", "force-stop", PACKAGE)
                    # ActivityManager returns before Linux has necessarily reaped
                    # the killed process. Observe actual disappearance, never
                    # treat command success alone as proof of termination.
                    death_deadline = time.monotonic() + 15
                    while True:
                        after = adb("shell", "ps", "-A", "-o", "PID,NAME").stdout
                        if not any(row.split()[0] == str(pid) for row in after.splitlines() if row.split()):
                            break
                        if time.monotonic() >= death_deadline:
                            raise RuntimeError(f"{tag}: old PID survived force-stop for 15 seconds")
                        time.sleep(0.1)
                    process.wait(timeout=20)
                    (output / (tag + "-pids.json")).write_text(json.dumps({
                        "old_pid": pid, "before_ps": before, "after_ps": after,
                        "kill_method": "adb shell am force-stop"}, indent=2))
                finally:
                    if process.poll() is None:
                        adb("shell", "am", "force-stop", PACKAGE, check=False)
                        process.kill()
                        process.wait(timeout=10)
            recovered = subprocess.run(instrument("recover", window, direction),
                                       capture_output=True, text=True, timeout=45)
            (output / (tag + "-recover.log")).write_text(recovered.stdout + recovered.stderr)
            if recovered.returncode or "R58_CRASH_RECOVERY_PASS" not in recovered.stdout:
                raise RuntimeError(f"{tag}: recovery failed; see captured log")
            report = read_remote(tag + ".result.json")
            if not report or report["status"] != "PASS" or report["before"] != marker or report["new_pid"] == pid:
                raise RuntimeError(f"{tag}: invalid recovery evidence")
            (output / (tag + ".json")).write_text(json.dumps(report, indent=2))
            results.append({"window": window, "direction": direction, "status": "PASS",
                            "old_pid": pid, "new_pid": report["new_pid"]})
            (output / "summary.json").write_text(json.dumps({
                "apk_sha256": digest, "api": adb("shell", "getprop", "ro.build.version.sdk").stdout.strip(),
                "scope": "production coordinator and real SQLite; modeled exchange; actual OS process termination",
                "results": results, "complete": len(results) == 18}, indent=2))
    assert len(results) == 18


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--apk", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    arguments = parser.parse_args()
    run(arguments.output, arguments.apk)
