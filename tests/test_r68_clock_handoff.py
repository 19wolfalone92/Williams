"""The host must never change UTC for a missing/stale/wrong test process."""
import json
from types import SimpleNamespace

import pytest
from tools import android_causal_lifecycle as runner

EPOCH = 1732644330000


def install_transport(monkeypatch, *, case="R44-079", pid=123, live_pid="123", missing=False):
    calls = []
    marker = {"schema": "R68_PRE_RUNTIME_CLOCK_V1", "pid": pid,
              "case_id": case, "target_epoch_ms": EPOCH}

    def shell(*args, **kwargs):
        calls.append((args, kwargs))
        if args[:4] == ("run-as", runner.PACKAGE, "cat", "files/r68-clock-ready.json"):
            return SimpleNamespace(returncode=1 if missing else 0, stdout=json.dumps(marker).encode())
        if args[0] == "pidof":
            return SimpleNamespace(returncode=0, stdout=live_pid.encode())
        if args == ("date", "+%s"):
            return SimpleNamespace(returncode=0, stdout=str(EPOCH // 1000).encode())
        return SimpleNamespace(returncode=0, stdout=b"")

    monkeypatch.setattr(runner, "shell", shell)
    return calls, marker


def test_clock_is_set_after_identity_and_before_release(monkeypatch):
    calls, marker = install_transport(monkeypatch)
    result = runner.synchronize_pre_runtime_clock("R44-079", EPOCH, SimpleNamespace(poll=lambda: None))
    args = [x[0] for x in calls]
    identity = next(i for i, x in enumerate(args) if x[0] == "pidof")
    changed = next(i for i, x in enumerate(args) if x[:2] == ("date", "-s"))
    release = next(i for i, x in enumerate(args) if "'cat > files/r68-clock-release.json'" in x)
    assert identity < changed < release
    assert json.loads(calls[release][1]["data"]) == marker
    assert result["android_clock_before_ms"] == EPOCH


@pytest.mark.parametrize("case,pid,live", [("R44-119", 123, "123"), ("R44-079", 123, "456")])
def test_wrong_marker_never_changes_clock_or_releases_runtime(monkeypatch, case, pid, live):
    calls, _ = install_transport(monkeypatch, case=case, pid=pid, live_pid=live)
    with pytest.raises(RuntimeError, match="identity mismatch"):
        runner.synchronize_pre_runtime_clock("R44-079", EPOCH, SimpleNamespace(poll=lambda: None))
    assert not any(args[0] == "date" or "'cat > files/r68-clock-release.json'" in args for args, _ in calls)


def test_process_exit_before_ready_never_changes_clock(monkeypatch):
    calls, _ = install_transport(monkeypatch, missing=True)
    with pytest.raises(RuntimeError, match="exited before"):
        runner.synchronize_pre_runtime_clock("R44-079", EPOCH, SimpleNamespace(poll=lambda: 0))
    assert len(calls) == 1


def test_missing_marker_has_bounded_wait_and_never_changes_clock(monkeypatch):
    calls, _ = install_transport(monkeypatch, missing=True)
    clock = iter([0.0, 100.0])
    monkeypatch.setattr(runner.time, "monotonic", lambda: next(clock))
    with pytest.raises(RuntimeError, match="readiness timeout"):
        runner.synchronize_pre_runtime_clock("R44-079", EPOCH, SimpleNamespace(poll=lambda: None))
    assert len(calls) == 1
