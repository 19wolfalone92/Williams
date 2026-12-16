#!/usr/bin/env bash
# Executes ONLY original CI5514 isolated harnesses on a disposable emulator.
# This is a local handoff; do not install on a real phone or a funded account.
set -euo pipefail
usage(){ echo "Usage: $0 --execute API EXACT_SOURCE_CHECKOUT APK_ARTIFACT_ZIP TEST_ARTIFACT_ZIP NEW_OUTPUT_DIR" >&2; exit 64; }
[[ $# == 6 && "$1" == --execute ]] || usage
api=$2; case "$api" in 33|34|36|37) ;; *) echo 'Only missing API 33/34/36/37; API35 excluded' >&2;exit 65;; esac
for tool in adb git python3 timeout sha256sum; do command -v "$tool" >/dev/null || { echo "BLOCKED: missing $tool" >&2;exit 69; };done
repo=$(realpath "$3"); apkzip=$(realpath "$4");testzip=$(realpath "$5");out=$(realpath -m "$6")
[[ ! -e "$out" ]] || { echo 'Output already exists; preserve evidence' >&2;exit 73; }
cd "$repo"
[[ $(git rev-parse HEAD) == 8353e5a9759639defdca1197c69c521b16e70167 ]]
[[ $(git rev-parse HEAD^{tree}) == f3c54ef569411f88c6b808115afcb3e1da66c5a3 ]]
[[ -z $(git status --porcelain --untracked-files=normal) ]] || { echo 'Source checkout not clean' >&2;exit 65; }
case "$out/" in "$repo/"*) echo 'Output must be outside source checkout' >&2;exit 65;;esac
for f in tools/android_outbox_crash_qualification.py tools/r63_runtime_history.py tools/r65_causal_replay.py research/r65/replay-observations.json;do [[ -f "$f" ]];done
# No accidental use of physical device. Existing original harness invokes bare adb.
mapfile -t devices < <(adb devices | awk 'NR>1 && NF>0 {print $1 ":" $2}')
[[ ${#devices[@]} == 1 && ${devices[0]} =~ ^emulator-[0-9]+:device$ ]] || { echo 'BLOCKED: exactly one disposable emulator required' >&2;exit 69; }
export ANDROID_SERIAL=${devices[0]%:device}
[[ $(adb shell getprop ro.kernel.qemu | tr -d '\r') == 1 ]]
[[ $(adb shell getprop ro.build.version.sdk | tr -d '\r') == "$api" ]]
[[ $(adb shell getprop sys.boot_completed | tr -d '\r') == 1 ]]
[[ $(sha256sum "$apkzip" | cut -d' ' -f1) == ff75bc1133a29cff2fcb48fa9461470fdafa6e96720eca913977a70a1bc79932 ]]
[[ $(sha256sum "$testzip" | cut -d' ' -f1) == da564c7734ebb8543ec665e852ad151b6f8a810b3b2a3c74fcb285873bae5c70 ]]
mkdir -p "$out/apk"; export PYTHONDONTWRITEBYTECODE=1
python3 - "$apkzip" "$testzip" "$out/apk" <<'PY'
import sys,zipfile,hashlib,pathlib
root=pathlib.Path(sys.argv[3]);expected={'app-debug.apk':'6c48094ff82378a4b0fbd367fe0c2f67e9c5cb2aac0319b9b74c5cba77cc9ef7','app-debug-androidTest.apk':'19d9cb2442e2a06b34426ce6076fa18614a6d7ed075b36176d9eb07a4b784794'}
for src,name in zip(sys.argv[1:3],expected):
 with zipfile.ZipFile(src) as z:
  assert z.testzip() is None
  b=z.read(name);assert hashlib.sha256(b).hexdigest()==expected[name];(root/name).write_bytes(b)
  if name=='app-debug.apk':(root/(name+'.sha256')).write_bytes(z.read(name+'.sha256'))
PY
pkg=com.williamsbot.debug; inst=com.williamsbot.debug.test/com.williamsbot.HistoryStoreInstrumentation
cleanup(){ adb shell am force-stop "$pkg" || true; adb shell pm clear "$pkg" || true; adb shell svc wifi enable || true; adb shell svc data enable || true; }
trap cleanup EXIT
adb shell svc wifi disable; adb shell svc data disable
adb install -r -g "$out/apk/app-debug.apk"
adb install -r -t "$out/apk/app-debug-androidTest.apk"
adb shell am force-stop "$pkg";adb shell pm clear "$pkg"
# Original R58, previously run only on API35.
python3 tools/android_outbox_crash_qualification.py --apk "$out/apk/app-debug.apk" --output "$out/r58-outbox"
# R63 extended is run separately using the newly qualified test APK. Do not duplicate the old incomplete R63.
python3 tools/r63_runtime_history.py "$out/r63-input" --h6-extension research/r64/h6-extension
reset_peer(){ adb shell am force-stop "$pkg";adb shell pm clear "$pkg";adb shell pm grant "$pkg" android.permission.POST_NOTIFICATIONS;adb shell svc wifi disable;adb shell svc data disable;adb shell run-as "$pkg" mkdir -p files; }
# Original R65 isolated ACK/cancel scenarios; no fills, no real exchange.
python3 tools/r65_causal_replay.py research/r65/replay-observations.json | tee "$out/r65-fixture-verification.txt"
failures=0
for case_id in R44-079 R44-119; do
 reset_peer
 adb shell run-as "$pkg" sh -c "'cat > files/r63-original-history.json'" < "$out/r63-input/r63-original-history.json"
 adb shell run-as "$pkg" sh -c "'cat > files/r65-replay-observations.json'" < research/r65/replay-observations.json
 set +e
 timeout 240 adb shell am instrument -w -e r65_mode admission_observation -e case_id "$case_id" "$inst" | tee "$out/r65-$case_id.log"
 rc=${PIPESTATUS[0]};set -e
 adb shell run-as "$pkg" cat "files/r65-$case_id.json" > "$out/r65-$case_id.json" || failures=1
 [[ "$rc" == 0 ]] && grep -qx "R65_PENDING_ACK_CANCEL_OBSERVED $case_id" <(tr -d '\r' < "$out/r65-$case_id.log") || failures=1
done
[[ "$failures" == 0 ]]
python3 - "$out" "$api" <<'PY'
import sys,json,pathlib
p=pathlib.Path(sys.argv[1]);api=int(sys.argv[2]);r58=json.loads((p/'r58-outbox/summary.json').read_text())
assert r58['complete'] and len(r58['results'])==18 and int(r58['api'])==api
assert all(x['status']=='PASS' and x['old_pid']!=x['new_pid'] for x in r58['results'])
for case in ['R44-079','R44-119']:
 d=json.loads((p/f'r65-{case}.json').read_text());assert int(d['api'])==api and d['case_id']==case and d['cleanup_result']=='COMPLETE' and d['forbidden']==0 and [e['type'] for e in d['modeled_exchange_events']]==['ALGO_NEW','ALGO_CANCELED']
(p/'scope-result.json').write_text(json.dumps({'api':api,'R58':'18/18 PASS','R63':'NOT RUN (separate integrated scope)','R65':'2/2 OBSERVED, no fills','release_gate':'HOLD / NO GO','physical_demo':'NOT RUN'},indent=2)+'\n')
PY
