"""R62 upgrade qualification, using original signed APK artifacts.
No target uninstall or pm clear inside an upgrade chain. Offline disposable emulator.
The R58 crash fixture uses real old SQLite and coordinator, with deterministic peer.
The R56/R57 steps prove install/marker continuity only; R58 onwards also prove
the original durable outbox and modeled exchange state survive.
"""
import argparse, hashlib, json, pathlib, re, subprocess, time

PKG = "com.williamsbot.debug"
RUNNER = PKG+".test/com.williamsbot.HistoryStoreInstrumentation"
BUILDS = {5474:(46467,"36826369ed57f2cfd36de27f327a9c363af0de8ea0df912f3fe67bdc51f56986"),
5475:(46468,"48f322161121917b511ea50116dd289472ddc7b7b80ea43bf66a2f2a3e5e9c77"),
5477:(46469,"a677ed04fc565f0d9878e8af1bf9321ca1d81037a5185c4d80ebd43d9e87701a"),
5479:(46470,"40f6f3c40e65c837a6456d61896cbbb5d44dc30ff93d394ad1a0a5bae91534b9"),
5481:(46471,"57b036e76522cba9bec4142f5f31cebbbb57cc83364963e744e159601589eb17"),
5483:(46471,"3d4cdc854b84da472c781efc259ef03596beaf53f932985b8ceb5dc102622abf"),
5485:(46471,"35a4f4ea4456807c5e7a41e2c1c5f48e6392f533f2a098490e322bd21dc1bf11")}

def adb(*args, check=True, timeout=60, data=None):
    return subprocess.run(["adb",*args],check=check,capture_output=True,timeout=timeout,input=data)

def text(*args, **kw): return adb(*args,**kw).stdout.decode(errors="replace").strip()
def remote(name):
    result=adb("shell","run-as",PKG,"cat","files/"+name,check=False)
    return result.stdout if result.returncode==0 else None

def installed_version():
    body=text("shell","dumpsys","package",PKG)
    return int(re.search(r"versionCode=(\d+)",body).group(1))

def instrument(mode,window,direction):
    return ["adb","shell","am","instrument","-w","-e","r58_mode",mode,
            "-e","window",str(window),"-e","direction",direction,RUNNER]

def wait_marker(name,process):
    until=time.monotonic()+80
    while time.monotonic()<until:
        raw=remote(name)
        if raw:
            try: return json.loads(raw)
            except ValueError: pass
        if process.poll() is not None: raise RuntimeError("old instrumentation stopped before crash boundary")
        time.sleep(.2)
    raise RuntimeError("old crash marker timeout")

def run(root,out):
    assert text("shell","getprop","ro.kernel.qemu")=="1"
    out.mkdir(parents=True,exist_ok=True)
    for build,(version,digest) in BUILDS.items():
        path=root/str(build)/"app-debug.apk"
        assert hashlib.sha256(path.read_bytes()).hexdigest()==digest,build
    rows=[]
    def save(): (out/"upgrade-summary.json").write_text(json.dumps({"api":text("shell","getprop","ro.build.version.sdk"),
        "scope":"original R58 process-death fixture through actual APK install -r, plus R56/R57 marker continuity; not full user database migration",
        "target_build":5485,"target_sha256":BUILDS[5485][1],"results":rows},indent=2))
    def install(build):
        path=root/str(build)/"app-debug.apk"
        answer=text("install","-r","-g",str(path))
        assert "Success" in answer and installed_version()==BUILDS[build][0],answer
        return {"build":build,"version_code":installed_version(),"install":answer}
    def testapk(build):
        # Remove ONLY the test package if necessary. Target package is never removed in a chain.
        answer=text("install","-r","-t",str(root/str(build)/"app-debug-androidTest.apk"))
        assert "Success" in answer,answer
    adb("shell","svc","wifi","disable");adb("shell","svc","data","disable")
    try:
        # Distinct independent chains; no target uninstall/clear after fixture setup.
        for path in ("sequential","direct"):
            for window,direction in ((3,"LONG"),(3,"SHORT"),(9,"LONG"),(9,"SHORT")):
                tag=f"r58_{window}_{direction}"
                case=f"{path}-{window}-{direction}"
                record={"id":case,"path":path,"window":window,"direction":direction,"steps":[],"status":"RUNNING"}
                rows.append(record);save()
                try:
                    # Clear previous independent test installation, never during its chain.
                    adb("uninstall",PKG+".test",check=False)
                    adb("uninstall",PKG,check=False)
                    initial=5474 if path=="sequential" else 5477
                    record["steps"].append(install(initial))
                    marker=("R62_UPGRADE_"+case).encode()
                    adb("shell","run-as",PKG,"mkdir","-p","files")
                    adb("shell","run-as",PKG,"sh","-c","'cat > files/r62-upgrade-marker'",data=marker)
                    assert remote("r62-upgrade-marker")==marker
                    if path=="sequential":
                        for build in (5475,5477):
                            record["steps"].append(install(build))
                            assert remote("r62-upgrade-marker")==marker
                    testapk(5477)
                    process=subprocess.Popen(instrument("crash",window,direction),stdout=subprocess.PIPE,stderr=subprocess.STDOUT)
                    try:
                        before=wait_marker(tag+".marker.json",process)
                        assert before["direction"]==direction and before["window"]==window
                        oldpid=before["pid"]
                        assert str(oldpid) in text("shell","pidof",PKG).split()
                        adb("shell","am","force-stop",PKG)
                        process.communicate(timeout=20)
                        assert str(oldpid) not in text("shell","pidof",PKG,check=False).split()
                    finally:
                        if process.poll() is None: process.kill();process.communicate(timeout=10)
                    oldraw=remote(tag+".marker.json");peer=remote(tag+".peer.json")
                    assert oldraw and peer and json.loads(oldraw)==before
                    record["before"]=before
                    (out/(case+"-before.json")).write_bytes(oldraw)
                    (out/(case+"-peer.json")).write_bytes(peer)
                    for build in ((5479,5481,5483,5485) if path=="sequential" else (5485,)):
                        record["steps"].append(install(build))
                        assert remote("r62-upgrade-marker")==marker
                        assert remote(tag+".marker.json")==oldraw
                        assert remote(tag+".peer.json")==peer
                    testapk(5485)
                    recovered=subprocess.run(instrument("recover",window,direction),capture_output=True,timeout=75)
                    (out/(case+"-recover.log")).write_bytes(recovered.stdout+recovered.stderr)
                    assert recovered.returncode==0 and b"R58_CRASH_RECOVERY_PASS" in recovered.stdout
                    raw=remote(tag+".result.json");assert raw
                    result=json.loads(raw)
                    assert result["status"]=="PASS" and result["before"]==before and result["new_pid"]!=oldpid
                    assert remote("r62-upgrade-marker")==marker
                    (out/(case+"-recovered.json")).write_bytes(raw)
                    record["old_pid"]=oldpid;record["new_pid"]=result["new_pid"];record["status"]="PASS"
                except BaseException as e:
                    record["status"]="FAIL";record["error"]=str(e);raise
                finally: save()
    finally:
        adb("shell","am","force-stop",PKG,check=False)
        adb("shell","svc","wifi","enable",check=False);adb("shell","svc","data","enable",check=False)
    assert len(rows)==8 and all(x["status"]=="PASS" for x in rows)

if __name__=="__main__":
    p=argparse.ArgumentParser()
    p.add_argument("--root",type=pathlib.Path,required=True)
    p.add_argument("--output",type=pathlib.Path,required=True)
    args=p.parse_args();run(args.root,args.output)
