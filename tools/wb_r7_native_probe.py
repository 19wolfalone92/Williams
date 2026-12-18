"""One exact-APK API35 lane, ten historical minutes; no exchange egress.
Continuous and process-restart lanes have identical original source inputs.
This is the initial autonomous admission/continuity slice, not R44-053 closure.
"""
import argparse, hashlib, json, os, subprocess, time
from pathlib import Path
from android_causal_lifecycle import adb,shell,synchronize_pre_runtime_clock,PACKAGE
RUNNER=PACKAGE+'.test/com.williamsbot.HistoryStoreInstrumentation'
CASE='WB-R7-20251110'
NAMES=('r65-synchronized-tape-24h.json','r63-original-history.json','original-mark1m-15-symbols.json','original-funding-15-symbols.json')
PINNED={'r65-synchronized-tape-24h.json':'13e077efd427a36c85e51e08da06f29e1949cc9609ec203ce8361c5fc43cdbc8','r63-original-history.json':'849e0469c3b97af92157faf8eb29a010e97b237a192aabc9685eb1c21e0d9c63','original-funding-15-symbols.json':'24f368be9bf15617c2618f952795d3d2190818e1840d2cd43ec865ade688ca42'}
def sha(raw):return hashlib.sha256(raw).hexdigest()
def get(name,check=True):return shell('run-as',PACKAGE,'cat','files/'+name,check=check,timeout=120)
def main():
 p=argparse.ArgumentParser();p.add_argument('--apk',type=Path,required=True);p.add_argument('--test-apk',type=Path,required=True);p.add_argument('--input',type=Path,required=True);p.add_argument('--out',type=Path,required=True);p.add_argument('--lane',choices=['continuous','restart'],required=True);a=p.parse_args();a.out.mkdir(parents=True,exist_ok=True)
 receipt=json.loads((a.input/'r7-input-receipt.json').read_text());digests=receipt['files'];assert receipt['archives']==180 and receipt['h1_m5_checks']==360 and receipt['mark_m1_m5_checks']==4320 and receipt['funding_matches']==45
 assert set(digests)==set(NAMES) and all(digests[n]==h for n,h in PINNED.items())
 raw={n:(a.input/n).read_bytes() for n in NAMES};assert all(sha(b)==digests[n] for n,b in raw.items())
 assert sha(a.apk.read_bytes())=='cc1d30e51f17ec1f7265cf1136db2426d0eb500c2e4cc8052ea8b5d2b26eee5f'
 assert shell('getprop','ro.kernel.qemu').stdout.strip()==b'1' and shell('getprop','ro.build.version.sdk').stdout.strip()==b'35'
 adb('root');adb('wait-for-device');assert shell('id','-u').stdout.strip()==b'0'
 shell('settings','put','global','auto_time','0');shell('settings','put','global','auto_time_zone','0');shell('svc','wifi','disable');shell('svc','data','disable')
 adb('install','-r','-g',str(a.apk));adb('install','-r','-t',str(a.test_apk));shell('am','force-stop',PACKAGE);shell('pm','clear',PACKAGE);shell('pm','grant',PACKAGE,'android.permission.POST_NOTIFICATIONS');shell('run-as',PACKAGE,'mkdir','-p','files')
 for n,b in raw.items():shell('run-as',PACKAGE,'sh','-c',f"'cat > files/{n}'",data=b)
 result={'lane':a.lane,'scope':'initial ten-minute real NativeEngine slice; not full historical campaign or 730d','source_digests':digests,'phases':[],'status':'NOT_COMPLETE'}
 def phase(mode,start):
  d=a.out/mode;d.mkdir();info={'mode':mode,'target_ms':start};result['phases'].append(info)
  for n in ['r7-phase-ready.json','r68-clock-ready.json','r68-clock-release.json','r7-FIRST_AUTONOMOUS_SCAN.json','r7-TERMINAL_MARKET_OBSERVATION.json','r67-'+CASE+'.json','r67-'+CASE+'.json.progress.json','r67-'+CASE+'.json.requests.jsonl','r67-'+CASE+'.json.snapshots.jsonl']:
   shell('run-as',PACKAGE,'rm','-f','files/'+n,check=False)
  command=['adb','shell','am','instrument','-w','-e','r7_mode',mode]
  for n,h in digests.items():command+=['-e','r70_'+n,h]
  command.append(RUNNER);proc=None
  try:
   with (d/'instrumentation.log').open('wb') as log:
    proc=subprocess.Popen(command,stdout=log,stderr=subprocess.STDOUT)
    info['clock']=synchronize_pre_runtime_clock(CASE,start,proc)
    deadline=time.monotonic()+max(210,(receipt['start_ms']+600000-start)/1000+120)
    while time.monotonic()<deadline:
     x=get('r7-phase-ready.json',False)
     if x.returncode==0:
      ready=json.loads(x.stdout);assert ready['mode']==mode;info['ready']=ready;break
     if proc.poll() is not None:raise RuntimeError('R7 instrumentation exited before checkpoint')
     time.sleep(2)
    else:raise TimeoutError('R7 phase readiness timeout')
   assert proc.poll() is None
   info['checkpoint']=json.loads(get('r7-peer-checkpoint.json').stdout)
   assert info['checkpoint']['pid']==info['ready']['pid'] and info['checkpoint']['at']==info['ready']['at']
   # Kill only this disposable app; no shutdown, cancel, close or exchange action.
   shell('am','force-stop',PACKAGE);proc.wait(timeout=20)
   assert not shell('pidof',PACKAGE,check=False).stdout.strip()
   info['status']='OBSERVED'
  except BaseException as e:
   info['status']='FAIL';info['first_failure']=type(e).__name__+': '+str(e);raise
  finally:
   if proc is not None and proc.poll() is None:
    shell('am','force-stop',PACKAGE,check=False);proc.kill();proc.wait(timeout=10)
   for n in ['r7-phase-ready.json','r7-peer-checkpoint.json','r7-peer-restored.json','r7-FIRST_AUTONOMOUS_SCAN.json','r7-TERMINAL_MARKET_OBSERVATION.json','r67-'+CASE+'.json','r67-'+CASE+'.json.progress.json','r67-'+CASE+'.json.requests.jsonl','r67-'+CASE+'.json.snapshots.jsonl']:
    x=get(n,False)
    if x.returncode==0:(d/n).write_bytes(x.stdout)
   (d/'logcat.txt').write_bytes(adb('logcat','-d','-t','3000',check=False).stdout)
   (a.out/'summary.json').write_text(json.dumps(result,indent=2)+'\n')
  return info
 try:
  if a.lane=='continuous':phase('continuous',receipt['start_ms'])
  else:
   first=phase('checkpoint',receipt['start_ms']);target=((first['checkpoint']['at']+999)//1000)*1000
   second=phase('resume',target);restored=json.loads((a.out/'resume'/'r7-peer-restored.json').read_text())
   assert restored['status']=='PEER_STATE_EXACT_MATCH' and restored['previous_pid']==first['ready']['pid'] and restored['pid']==second['ready']['pid'] and restored['pid']!=restored['previous_pid']
   result['peer_restart']='EXACT_MATCH'
  result['status']='BOUNDED_OBSERVATION_COMPLETE'
 finally:
  (a.out/'summary.json').write_text(json.dumps(result,indent=2)+'\n');shell('am','force-stop',PACKAGE,check=False)
  shell('date','-s',f'@{int(time.time())}',check=False)
if __name__=='__main__':main()
