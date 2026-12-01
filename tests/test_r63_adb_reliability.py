"""Host-only ADB recovery regression: no device or trading account."""
import hashlib
import json
import subprocess
from types import SimpleNamespace
from unittest.mock import patch
import pytest
from tools import android_native_integration as m


@pytest.mark.parametrize("mode", ["success", "lost", "retry", "logic"])
def test_r63_adb_failure_evidence(tmp_path, mode):
    apk=tmp_path/"test.apk"
    apk.write_bytes(b"fixture")
    (tmp_path/"test.apk.sha256").write_text(hashlib.sha256(b"fixture").hexdigest())
    args=SimpleNamespace(api=35,head="a"*40,apk=apk,output=tmp_path)
    cases=[{"case_id":"case1","symbol":"BTCUSDT","input_sha256":"test"},
           {"case_id":"case2","symbol":"ETHUSDT","input_sha256":"test"}]
    current=None
    disconnected=False
    failed_once=False
    attempts=0
    repairs=0
    def fake(*cmd,check=True,timeout=30,input_bytes=None):
        nonlocal current,disconnected,failed_once,attempts,repairs
        def ok(x=b""):
            return subprocess.CompletedProcess(cmd,0,x,b"")
        if cmd==("get-state",):
            if disconnected:
                raise subprocess.CalledProcessError(1,cmd,stderr=b"device offline")
            return ok(b"device")
        if cmd[:2]==("shell","getprop"):
            return ok(b"1" if cmd[2]=="ro.kernel.qemu" else b"35")
        if cmd[:3]==("shell","pm","clear"):
            return ok(b"Success")
        if cmd[:3]==("shell","run-as",m.PACKAGE) and input_bytes:
            current=json.loads(input_bytes)
            return ok()
        if cmd[:3]==("shell","am","instrument"):
            attempts+=1
            return ok(b"R60_NATIVE_SCANNER_OBSERVED")
        if cmd[:4]==("shell","run-as",m.PACKAGE,"cat"):
            if not failed_once and mode in ("lost","retry","logic"):
                failed_once=True
                disconnected=mode!="logic"
                return subprocess.CompletedProcess(cmd,1,b"",b"device offline" if disconnected else b"missing file")
            return ok(json.dumps({"case_id":current["case_id"],"input_sha256":current["input_sha256"],
                "status":"SCANNER_PATH_OBSERVED","history_rows":500,"elapsed_ms":1,"forbidden_requests":0}).encode())
        if cmd==("start-server",):
            repairs+=1
            return ok()
        if cmd==("wait-for-device",):
            if mode=="lost":
                raise subprocess.TimeoutExpired(cmd,25)
            disconnected=False
            return ok()
        return ok()
    with patch.object(m,"adb",fake),patch.object(m,"bounded_diagnostics",lambda *a:None):
        if mode in ("lost","logic"):
            with pytest.raises(AssertionError):
                m.run(args,cases)
        else:
            m.run(args,cases)
    records=json.loads((tmp_path/"summary.json").read_text())["results"]
    if mode=="lost":
        assert [x["status"] for x in records]==["FAIL","NOT_VERIFIED"] and attempts==1 and repairs==1
    if mode=="retry":
        assert len(records[0]["attempts"])==2 and records[0]["attempts"][0]["status"]=="FAIL"
        assert attempts==3 and repairs==1 and (tmp_path/"case1-retrieve-error.log").exists()
        assert (tmp_path/"case1.json").read_bytes()==(tmp_path/"case1-retry1.json").read_bytes()
    if mode=="logic":
        assert attempts==2 and repairs==0 and records[0]["status"]=="FAIL"
    if mode=="success":
        assert attempts==2 and repairs==0
