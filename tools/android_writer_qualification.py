"""Bounded recovery for the existing R62 writer test on a disposable emulator.

The first failed command/result retrieval is always retained. A retry is permitted
only after transport loss and an independently revalidated emulator. No trading
account is used; successful writer output is component evidence, not TC2 READY.
"""
from __future__ import annotations

import argparse
import json
from pathlib import Path
import subprocess

from tools.android_native_integration import (
    PACKAGE, RUNNER, adb, bounded_diagnostics, emulator_available, recover_adb,
)


class EvidenceUnavailable(RuntimeError):
    """The remote evidence could not be read; distinct from an invalid report."""


def run(api: int, output: Path, expected_version: str) -> None:
    output.mkdir(parents=True, exist_ok=True)
    if not emulator_available(api):
        raise RuntimeError("Expected disposable emulator/API unavailable before writer test")
    results = []
    summary = output / "r64-writer-attempts.json"

    def save():
        tmp = summary.with_suffix(".tmp")
        tmp.write_text(json.dumps({"api": api, "results": results,
            "scope": "R62 deterministic writer recovery and manual exit, not automatic TC2"}, indent=2))
        tmp.replace(summary)

    def checked(*args, timeout=30):
        result = adb(*args, timeout=timeout, check=True)
        return result.stdout

    def isolate():
        if not emulator_available(api):
            raise RuntimeError("Expected disposable emulator/API unavailable")
        checked("shell", "svc", "wifi", "disable")
        checked("shell", "svc", "data", "disable")

    def retrieve(direction, label):
        result = adb("shell", "run-as", PACKAGE, "cat", "files/r62-writer.json", check=False)
        if result.returncode:
            (output / (label + "-retrieve-error.log")).write_bytes(result.stdout + result.stderr)
            raise EvidenceUnavailable("Writer evidence retrieval failed")
        # Save unaltered bytes, including incomplete/malformed evidence, before validation.
        (output / (label + ".json")).write_bytes(result.stdout)
        report = json.loads(result.stdout)
        if (report.get("status") != "PASS" or report.get("direction") != direction
                or report.get("version") != expected_version or report.get("forbidden") != 0
                or report.get("runtime_execution_ready") is not False):
            raise ValueError("Writer report identity or outcome mismatch")
        return result.stdout

    def attempt(direction, record, suffix):
        label = "r62-writer-" + direction + suffix
        proof = {"attempt": suffix or "first", "status": "FAIL", "phase": "setup"}
        record["attempts"].append(proof)
        save()
        try:
            isolate()
            checked("shell", "am", "force-stop", PACKAGE)
            if b"Success" not in checked("shell", "pm", "clear", PACKAGE):
                raise RuntimeError("Disposable application reset failed")
            proof["phase"] = "instrumentation"
            call = adb("shell", "am", "instrument", "-w", "-e", "r62_mode", "writer_recovery",
                       "-e", "direction", direction, RUNNER, timeout=120, check=False)
            (output / (label + ".log")).write_bytes(call.stdout + call.stderr)
            marker = ("R62_NATIVE_WRITER_PASS " + direction).encode()
            proof["marker"] = call.returncode == 0 and marker in call.stdout.splitlines()
            if not proof["marker"]:
                # Preserve the last stage of the actual journal and peer even
                # on a negative marker; this is diagnostic, never acceptance.
                remote = adb("shell", "run-as", PACKAGE, "cat", "files/r62-writer.json", check=False)
                if remote.returncode == 0:
                    (output / (label + "-incomplete.json")).write_bytes(remote.stdout)
                else:
                    (output / (label + "-retrieve-error.log")).write_bytes(remote.stdout + remote.stderr)
                raise RuntimeError("Writer instrumentation did not confirm success")
            proof["phase"] = "retrieve"
            data = retrieve(direction, label)
            proof.update(status="PASS", phase="complete")
            (output / ("r62-writer-" + direction + ".json")).write_bytes(data)
        except Exception as exc:
            proof["error"] = str(exc)
            proof["invalid_evidence"] = isinstance(exc, (ValueError, TypeError, KeyError))
            if isinstance(exc, subprocess.CalledProcessError):
                (output / (label + "-command-error.log")).write_bytes((exc.stdout or b"") + (exc.stderr or b""))
            proof["device_available_after_failure"] = emulator_available(api)
            save()
            bounded_diagnostics(output, label)
        save()
        return proof

    try:
        for direction in ("LONG", "SHORT"):
            record = {"direction": direction, "status": "FAIL", "attempts": []}
            results.append(record)
            first = attempt(direction, record, "")
            if first["status"] == "PASS":
                record["status"] = "PASS"
            elif first.get("device_available_after_failure") is False and not first.get("invalid_evidence"):
                record["recovery_attempted"] = True
                record["recovery_success"] = recover_adb(api)
                save()
                if record["recovery_success"]:
                    # If the original instrumentation completed, try retrieving its actual
                    # result before clearing anything. Do not mask malformed evidence.
                    if first.get("marker") and first["phase"] == "retrieve":
                        recovery = {"attempt": "retrieve-after-reconnect", "status": "FAIL"}
                        record["attempts"].append(recovery)
                        try:
                            isolate()
                            data = retrieve(direction, "r62-writer-" + direction + "-recovered")
                            (output / ("r62-writer-" + direction + ".json")).write_bytes(data)
                            recovery["status"] = "PASS"
                            record["status"] = "PASS"
                        except Exception as exc:
                            recovery["error"] = str(exc)
                            save()
                            bounded_diagnostics(output, "r62-writer-" + direction + "-recovered")
                            # If evidence was lost, one clean replay is permitted only on
                            # the same validated isolated emulator; invalid content never retries.
                            if isinstance(exc, EvidenceUnavailable) and emulator_available(api):
                                retry = attempt(direction, record, "-retry1")
                                record["status"] = retry["status"]
                    # Only a missing or interrupted run may be repeated on a clean,
                    # isolated test device. A present but invalid report is not retried.
                    elif first["phase"] != "retrieve" and not first.get("marker"):
                        retry = attempt(direction, record, "-retry1")
                        record["status"] = retry["status"]
            save()
            if record["status"] != "PASS":
                for pending in ("SHORT",) if direction == "LONG" else ():
                    results.append({"direction": pending, "status": "NOT_VERIFIED", "attempts": []})
                save()
                raise AssertionError(f"Writer {direction} not qualified; see {summary}")
    finally:
        # Always record cleanup separately, including failures; preserve the primary failure.
        cleanup = []
        for cmd in (("shell", "am", "force-stop", PACKAGE),
                    ("shell", "pm", "clear", PACKAGE),
                    ("shell", "svc", "wifi", "enable"),
                    ("shell", "svc", "data", "enable")):
            try:
                # Never wipe or modify a device that has not been revalidated.
                if not emulator_available(api):
                    raise RuntimeError("Emulator unavailable; cleanup not executed")
                checked(*cmd, timeout=8)
            except Exception as exc:
                cleanup.append({"command": list(cmd), "error": str(exc)})
        (output / "r64-writer-cleanup.json").write_text(json.dumps(cleanup, indent=2))
        if cleanup and all(r["status"] == "PASS" for r in results):
            raise RuntimeError("Writer cleanup failed; see r64-writer-cleanup.json")


def main():
    p = argparse.ArgumentParser()
    p.add_argument("--api", type=int, choices=(33, 34, 35, 36, 37), required=True)
    p.add_argument("--output", type=Path, required=True)
    p.add_argument("--version", required=True)
    args = p.parse_args()
    run(args.api, args.output, args.version)


if __name__ == "__main__":
    main()
