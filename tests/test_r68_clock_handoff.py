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
    prepared = next(i for i, x in enumerate(args) if "'cat > files/r68-clock-release.json.tmp'" in x)
    release = next(i for i, x in enumerate(args) if x == ("run-as", runner.PACKAGE, "mv",
                   "files/r68-clock-release.json.tmp", "files/r68-clock-release.json"))
    assert identity < changed < prepared < release
    assert json.loads(calls[prepared][1]["data"]) == marker
    assert result["android_clock_before_ms"] == EPOCH


@pytest.mark.parametrize("case,pid,live", [("R44-119", 123, "123"), ("R44-079", 123, "456")])
def test_wrong_marker_never_changes_clock_or_releases_runtime(monkeypatch, case, pid, live):
    calls, _ = install_transport(monkeypatch, case=case, pid=pid, live_pid=live)
    with pytest.raises(RuntimeError, match="identity mismatch"):
        runner.synchronize_pre_runtime_clock("R44-079", EPOCH, SimpleNamespace(poll=lambda: None))
    assert not any(args[0] == "date" or any("r68-clock-release" in str(a) for a in args) for args, _ in calls)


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


def test_release_is_not_visible_during_partial_write(tmp_path, monkeypatch):
    marker = {"pid": 123, "case_id": "R44-119", "target_epoch_ms": EPOCH}
    live = tmp_path / "r68-clock-release.json"
    preparing = tmp_path / (live.name + ".tmp")
    partial_reads = []

    def shell(*args, **kwargs):
        if args[:4] == ("run-as", runner.PACKAGE, "sh", "-c"):
            assert args[4] == "'cat > files/r68-clock-release.json.tmp'"
            payload = kwargs['data']
            with preparing.open('wb') as stream:
                # Exercise the actual race window: destination creation and half JSON.
                partial_reads.append(live.exists())
                stream.write(payload[:len(payload) // 2])
                stream.flush()
                partial_reads.append(live.exists())
                stream.write(payload[len(payload) // 2:])
        else:
            assert args == ("run-as", runner.PACKAGE, "mv",
                            "files/r68-clock-release.json.tmp", "files/r68-clock-release.json")
            assert json.loads(preparing.read_bytes()) == marker
            preparing.replace(live)
        return SimpleNamespace(returncode=0, stdout=b'')

    monkeypatch.setattr(runner, "shell", shell)
    runner.publish_clock_release(marker)
    assert partial_reads == [False, False]
    assert json.loads(live.read_bytes()) == marker
    assert not preparing.exists()


def test_failed_prepare_never_publishes_clock_release(monkeypatch):
    calls = []

    def shell(*args, **kwargs):
        calls.append(args)
        raise OSError('interrupted marker write')

    monkeypatch.setattr(runner, 'shell', shell)
    with pytest.raises(OSError, match='interrupted'):
        runner.publish_clock_release({'pid': 123})
    assert len(calls) == 1
    assert not any('mv' in args for args in calls)
