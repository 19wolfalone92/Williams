"""Independent host tests: fake ADB only, never touch a device or exchange."""
import json
import subprocess
import pytest
from tools import android_writer_qualification as w


@pytest.mark.parametrize("mode,expected_runs,expected_repairs,expected_status", [
    ("normal", 2, 0, ["PASS", "PASS"]),
    ("offline_retrieve", 2, 1, ["PASS", "PASS"]),
    ("lost_report", 3, 1, ["PASS", "PASS"]),
    ("offline_unrecoverable", 1, 1, ["FAIL", "NOT_VERIFIED"]),
    ("invalid_report", 1, 0, ["FAIL", "NOT_VERIFIED"]),
    ("logic_fail", 1, 0, ["FAIL", "NOT_VERIFIED"]),
    ("offline_instrumentation", 3, 1, ["PASS", "PASS"]),
    ("cleanup_error", 2, 0, ["PASS", "PASS"]),
])
def test_writer_attempts(monkeypatch, tmp_path, mode, expected_runs, expected_repairs, expected_status):
    online = True
    runs = repairs = reads = 0
    current = None
    calls = []

    def fake(*cmd, timeout=30, check=True):
        nonlocal online, runs, reads, current
        calls.append(cmd)
        def result(code=0, stdout=b"", stderr=b""):
            if check and code:
                raise subprocess.CalledProcessError(code, cmd, stdout, stderr)
            return subprocess.CompletedProcess(cmd, code, stdout, stderr)
        if not online:
            return result(1, stderr=b"device offline")
        if cmd[:3] == ("shell", "pm", "clear"):
            return result(stdout=b"Success\n")
        if cmd[:3] == ("shell", "am", "instrument"):
            runs += 1
            current = cmd[-2]
            if mode == "offline_instrumentation" and runs == 1:
                online = False
                return result(1, stderr=b"device offline")
            if mode == "logic_fail" and runs == 1:
                return result(0, stdout=b"HISTORY_SQLITE_FAIL")
            return result(stdout=("R62_NATIVE_WRITER_PASS " + current + "\r\n").encode())
        if cmd[:4] == ("shell", "run-as", w.PACKAGE, "cat"):
            reads += 1
            if reads == 1 and mode in ("offline_retrieve", "lost_report", "offline_unrecoverable"):
                online = False
                return result(1, stderr=b"device offline")
            if mode == "lost_report" and reads == 2:
                return result(1, stderr=b"No such file")
            report = dict(status="PASS", direction=current, version="test-debug", forbidden=0,
                          runtime_execution_ready=False)
            if mode == "invalid_report" and reads == 1:
                report["direction"] = "WRONG"
            return result(stdout=json.dumps(report).encode())
        if mode == "cleanup_error" and cmd == ("shell", "svc", "wifi", "enable"):
            return result(1, stderr=b"cleanup failed")
        return result()

    def recover(api):
        nonlocal repairs, online
        repairs += 1
        if mode == "offline_unrecoverable":
            return False
        online = True
        return True

    monkeypatch.setattr(w, "adb", fake)
    monkeypatch.setattr(w, "emulator_available", lambda api: online)
    monkeypatch.setattr(w, "recover_adb", recover)
    monkeypatch.setattr(w, "bounded_diagnostics", lambda *a: None)
    if "FAIL" in expected_status or mode == "cleanup_error":
        with pytest.raises((AssertionError, RuntimeError)):
            w.run(36, tmp_path, "test-debug")
    else:
        w.run(36, tmp_path, "test-debug")
    results = json.loads((tmp_path / "r64-writer-attempts.json").read_text())["results"]
    assert [r["status"] for r in results] == expected_status
    assert (runs, repairs) == (expected_runs, expected_repairs)
    if repairs:
        assert results[0]["attempts"][0]["status"] == "FAIL"
    if mode in ("offline_retrieve", "lost_report", "offline_unrecoverable"):
        assert (tmp_path / "r62-writer-LONG-retrieve-error.log").read_bytes() == b"device offline"
    if mode == "offline_retrieve":
        assert results[0]["attempts"][1]["attempt"] == "retrieve-after-reconnect"
        assert results[0]["attempts"][1]["status"] == "PASS"
    if mode == "invalid_report":
        assert json.loads((tmp_path / "r62-writer-LONG.json").read_text())["direction"] == "WRONG"
    if mode == "cleanup_error":
        assert json.loads((tmp_path / "r64-writer-cleanup.json").read_text())


def test_non_emulator_never_executes_or_repairs(monkeypatch, tmp_path):
    monkeypatch.setattr(w, "emulator_available", lambda api: False)
    def forbidden(*args, **kwargs):
        pytest.fail("Unsafe operation before confirming disposable emulator")
    monkeypatch.setattr(w, "adb", forbidden)
    monkeypatch.setattr(w, "recover_adb", forbidden)
    with pytest.raises(RuntimeError, match="disposable emulator"):
        w.run(36, tmp_path, "test-debug")
