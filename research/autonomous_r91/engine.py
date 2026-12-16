"""Bounded autonomous research cycle. Two pinned plans, no arbitrary commands.
Run in a dedicated clean Git checkout. Outputs are outside the source tree.
The reviewer reads immutable evidence and does not import the simulator.
"""
from __future__ import annotations
import argparse, hashlib, json, os, signal, subprocess, sys
from pathlib import Path
from .source_audit import file_sha, write_json

BASE='f8cc9581f28883131fb42b11f6d3eafad5fc5aad'
ROOT=Path(__file__).resolve().parents[2]
PREFIX='research/autonomous_r91/'
PLAN_DIR=Path(__file__).resolve().parent
PLAN_HASHES={'plan.json':'daa4ae8ba05ba4754d6488aa3d47492c668fa054da56101b8f6368936eee7ef2','plan_15.json':'8bb08ac600fd79a8ace9575e5a2f2c385dd32eab0579bc3df8a594ba65bb0384'}
RAW={'campaigns.jsonl','daily.jsonl','equity_curve.jsonl','events.jsonl','fills.jsonl','metrics.json','risk_events.jsonl','signals.jsonl'}


def git(*args):return subprocess.check_output(['git','-C',str(ROOT),*args],text=True).strip()
def confirm_tree(expected):
    tree=git('rev-parse','HEAD^{tree}')
    if tree!=expected:raise ValueError('research tree mismatch')
    if git('status','--porcelain','--untracked-files=all'):raise ValueError('dirty checkout')
    paths=git('diff','--name-only',BASE,tree).splitlines()
    if not paths or any(not x.startswith(PREFIX) for x in paths):raise ValueError('out-of-scope change')
    return tree


def plan_load(name):
    if name not in PLAN_HASHES:raise ValueError('unknown plan')
    p=PLAN_DIR/name
    if file_sha(p)!=PLAN_HASHES[name]:raise ValueError('plan hash mismatch')
    plan=json.loads(p.read_text())
    if plan['source_tree']!=BASE or len(plan['experiments'])>plan['max_experiments'] or plan['max_workers']>4 or plan['runtime_budget_seconds']>480:raise ValueError('budget or identity')
    return plan,p


def external(p):
    p=Path(p).resolve()
    if p==ROOT or ROOT in p.parents:raise ValueError('outputs/input must be outside source checkout')
    return p


def evidence_seal(raw,plan,audit):
    names=set()
    for exp in plan['experiments']:
        folder=raw/exp['id']
        if {x.name for x in folder.iterdir()}!=RAW:raise ValueError('incomplete/extra experiment files')
        names.update(f'{exp["id"]}/{name}' for name in RAW)
    names.update({'coverage.json','exchange_info_proxy.json','indicator_config.json','replay_summary.json'})
    if {str(x.relative_to(raw)) for x in raw.rglob('*') if x.is_file()}!=names:raise ValueError('unexpected raw evidence')
    for name in names:
        if (raw/name).is_symlink():raise ValueError('symlink evidence')
    return {"raw":{name:file_sha(raw/name) for name in sorted(names)},"audit_sha256":file_sha(audit)}


def verify_seal(raw,plan,audit,seal_path,expected_sha):
    if file_sha(seal_path)!=expected_sha:raise ValueError('untrusted seal')
    if json.loads(seal_path.read_text())!=evidence_seal(raw,plan,audit):raise ValueError('raw evidence changed')


def decision(audit,coverage,review,extra,android='BLOCKED'):
    r=review['results']; e=extra
    pfx=[p for s in coverage['symbols'] for p in s['prefix_checks']]
    causal=bool(pfx) and all(p['signals_equal'] and p['max_indicator_difference']==0 for p in pfx) and not any(s['future_context'] for s in coverage['symbols']) and not any(v['bad_context'] for v in r.values())
    arithmetic=all(v['arithmetic']=='PASS' for v in r.values()) and not any(x['archive_funding_errors'] or x['duplicate_funding'] or x['fill_transition_arithmetic_errors'] for x in e.values())
    funding=not any(v['early_funding'] or v['outside_funding'] for v in r.values())
    stop=not any(v['stop_errors'] for v in r.values());parity=not any(v['early_stop'] for v in r.values())
    risk=not any(v['reserve_excess_m5'] or v['reserve_transitions'] or v['margin_excess_m5'] for v in r.values()) and not any(x['observed_fill_reserve_excess'] or x['daily_latch_m5_errors'] or x['late_arms_after_streak_latch'] or x['overlap_filled_campaigns'] or x['nonpositive_equity'] for x in e.values())
    economics=all(float(v['net_equity'])>0 and isinstance(v['closed_metrics']['profit_factor'],(str,int,float)) and v['closed_metrics']['profit_factor']!='UNBOUNDED' and float(v['closed_metrics']['profit_factor'])>1 for k,v in r.items() if k in ('U','T'))
    roles={'Market Data Auditor':{'archive_scope':'PASS' if audit['status']=='PASS' else 'FAIL'},'Strategy Specification Auditor':{'sampled_causality':'PASS' if causal else 'FAIL','semantic_parity':'NOT_VERIFIED'},'Research Engineer':{'bounded_replay':'PASS'},'Trading Risk Auditor':{'funding_chronology':'PASS' if funding else 'FAIL','logged_stop_invariance':'PASS' if stop else 'FAIL','fixed_window_parity_diagnostic':'NOT_VERIFIED' if parity else 'FAIL','modeled_portfolio_risk':'PASS' if risk else 'FAIL'},'Android Parity Tester':{'actual_junit':android,'natural_campaigns':'NOT_VERIFIED'},'Economic Evaluator':{'arithmetic':'PASS' if arithmetic else 'FAIL','diagnostic_economics':'PASS' if economics else 'FAIL','unseen_oos':'NOT_VERIFIED'},'Independent Reviewer':{'repeatability':'PASS' if review['repeat_exact'] else 'FAIL','release':'NO_GO'}}
    queue=[]
    for key,condition in [('H-FUNDING',funding),('H-STOP',stop and parity),('H-RISK',risk),('H-ECON',economics),('H-REPRO',review['repeat_exact']),('H-CAUSAL',causal),('H-LEDGER',arithmetic)]:
        if not condition:queue.append({'hypothesis':key,'action':'PRESERVE_COUNTEREXAMPLES_AND_REQUIRE_SEPARATE_CANDIDATE','automatic_rule_change':False})
    queue.extend([{'hypothesis':'H-ANDROID','action':'BLOCKED_UNTIL_QUALIFIED_JUNIT','automatic_rule_change':False},{'hypothesis':'H-OOS','action':'REQUIRE_NEW_FROZEN_UNSEEN_DATA','automatic_rule_change':False}])
    return {'roles':roles,'next_queue':queue,'decision':'NO_GO','scope':'Logical roles, not seven independently authenticated agents; no reviewer alone authorizes release. No orders, no production changes.'}


def clean_env(home):
    env={k:os.environ[k] for k in ('PATH','LANG','LC_ALL','LD_LIBRARY_PATH','SYSTEMROOT') if k in os.environ}
    env.update(HOME=str(home),PYTHONNOUSERSITE='1',OPENBLAS_NUM_THREADS='1',OMP_NUM_THREADS='1',PYTHONDONTWRITEBYTECODE='1')
    return env


def stage(args,log,timeout,home):
    with log.open('w') as f:
        proc=subprocess.Popen([sys.executable,'-m','research.autonomous_r91.engine',*args],cwd=ROOT,env=clean_env(home),stdout=f,stderr=subprocess.STDOUT,start_new_session=True)
        try: rc=proc.wait(timeout=timeout)
        except BaseException:
            os.killpg(proc.pid,signal.SIGKILL);proc.wait();raise
        if rc:raise subprocess.CalledProcessError(rc,proc.args)


def run_cycle(plan,path,originals,out,tree):
    confirm_tree(tree);out.mkdir(exist_ok=False,parents=True);home=out/'empty_home';home.mkdir()
    write_json(out/'run_identity.json',{'research_tree':tree,'baseline_tree':BASE,'plan_sha256':file_sha(path)})
    # Audit is offline; read original archives only. Bounded separate stages.
    stage(['_audit','--plan',path.name,'--originals',str(originals),'--out',str(out/'input')],out/'audit.log',120,home)
    if json.loads((out/'input/audit.json').read_text())['status']!='PASS':raise ValueError('source audit failed')
    raw=out/'raw';raw.mkdir()
    stage(['_replay','--plan',path.name,'--audit',str(out/'input/audit.json'),'--out',str(raw)],out/'replay.log',plan['runtime_budget_seconds'],home)
    write_json(out/'raw_seal.json',evidence_seal(raw,plan,out/'input/audit.json'))
    stage(['_review','--plan',path.name,'--audit',str(out/'input/audit.json'),'--raw',str(raw),'--seal',str(out/'raw_seal.json'),'--seal-sha',file_sha(out/'raw_seal.json'),'--out',str(out/'review')],out/'review.log',180,home)
    confirm_tree(tree)


def review_stage(plan,raw,audit,seal,seal_sha,out):
    verify_seal(raw,plan,audit,seal,seal_sha)
    from .review import review_all
    from .checks import examine
    out.mkdir(exist_ok=False,parents=True);r=review_all(raw,plan,out);e=examine(raw,audit,plan);write_json(out/'extra_checks.json',e)
    d=decision(json.loads(audit.read_text()),json.loads((raw/'coverage.json').read_text()),r,e);write_json(out/'decision.json',d)
    verify_seal(raw,plan,audit,seal,seal_sha);print(json.dumps(d,indent=2))


def main():
    p=argparse.ArgumentParser();p.add_argument('action',choices=['run','review','seal','_audit','_replay','_review']);p.add_argument('--plan',default='plan.json');p.add_argument('--originals',type=Path);p.add_argument('--out',type=Path,required=True);p.add_argument('--audit',type=Path);p.add_argument('--raw',type=Path);p.add_argument('--seal',type=Path);p.add_argument('--seal-sha');p.add_argument('--expected-tree');a=p.parse_args();plan,path=plan_load(a.plan);out=external(a.out)
    if a.action in ('run','review','seal'):confirm_tree(a.expected_tree)
    if a.action=='run':run_cycle(plan,path,external(a.originals),out,a.expected_tree)
    elif a.action=='_audit':
        from .source_audit import audit
        r=audit(plan,external(a.originals),out);print(r['status']);return 0 if r['status']=='PASS' else 2
    elif a.action=='_replay':
        from .replay import run
        source=external(a.audit);run(plan,json.loads(source.read_text()),source.parent,out)
    elif a.action=='seal':
        if out.exists():raise ValueError('seal already exists')
        write_json(out,evidence_seal(external(a.raw),plan,external(a.audit)));print(file_sha(out))
    else:review_stage(plan,external(a.raw),external(a.audit),external(a.seal),a.seal_sha,out)
    return 0

if __name__=='__main__':raise SystemExit(main())
