"""Host qualification of the extended test harness (not Android E2E)."""
import json
from pathlib import Path
import pytest
from tools import android_causal_lifecycle as runner
from tools import r70_extended_fixture as fixture


def trace():
    start,end,seconds=runner.EXTENDED_CASES['R44-053']
    receipt={'case_id':'R44-053','start_ms':start,'end_exclusive_ms':end,'files':{'fixture':'digest'}}
    now=start+seconds*1000
    boundary=list(range((start//300000+1)*300000,now+1,300000))
    proof={'case_id':receipt['case_id'],'historical_clock_start_ms':start,'model_now_ms':now,'android_wall_start_ms':start,'r70_model_elapsed_ms':seconds*1000,
           'r70_source_digests':receipt['files'],'r70_committed_boundaries':boundary,'r70_committed_funding':[start+1000]}
    funding={'original-funding-15-symbols.json':json.dumps({'requests':[{'result':[{'fundingTime':start-1},{'fundingTime':start+1000},{'fundingTime':end}]}]}).encode()}
    return proof,receipt,funding


def test_exact_trace_and_no_relabelled_clock():
    proof,receipt,funding=trace()
    assert len(proof['r70_committed_boundaries'])==24
    assert runner.validate_extended_trace(proof,receipt,funding)
    proof['r70_model_elapsed_ms']-=60000
    assert not runner.validate_extended_trace(proof,receipt,funding)


@pytest.mark.parametrize('fault',['gap','duplicate','reorder','funding','digest','case','clock'])
def test_reject_incomplete_trace(fault):
    p,r,f=trace()
    if fault=='gap':p['r70_committed_boundaries'].pop(1)
    elif fault=='duplicate':p['r70_committed_boundaries'].insert(1,p['r70_committed_boundaries'][0])
    elif fault=='reorder':p['r70_committed_boundaries'].reverse()
    elif fault=='funding':p['r70_committed_funding']=[]
    elif fault=='digest':p['r70_source_digests']={}
    elif fault=='case':p['case_id']='R44-125'
    elif fault=='clock':p['model_now_ms']=r['end_exclusive_ms']
    assert not runner.validate_extended_trace(p,r,f)


def test_original_case_lengths_and_source_pin():
    assert fixture.MANIFEST_SHA==runner.EXTENDED_MANIFEST_SHA
    for case,(cutoff,end,_,seconds) in fixture.CASES.items():
        start,runner_end,obs=runner.EXTENDED_CASES[case]
        assert (start,runner_end,obs)==(cutoff+330000,end,seconds)
        assert obs>1800 and start+(obs+240)*1000<end
    assert fixture.digest((fixture.ROOT/'research/r70/november-source-manifest.json').read_bytes())==fixture.MANIFEST_SHA


def test_missing_original_archive_fails_closed(tmp_path):
    with pytest.raises(FileNotFoundError):
        fixture.build(tmp_path,tmp_path/'out','R44-053',allow_download=False)


def test_manifest_change_fails_before_emulator(tmp_path):
    start,end,seconds=runner.EXTENDED_CASES['R44-053']
    (tmp_path/'r70-input-receipt.json').write_text(json.dumps({'schema':'R70_EXTENDED_INPUT_V1','case_id':'R44-053','start_ms':start,'end_exclusive_ms':end,'observation_seconds':seconds,'speed':1,'manifest_sha256':'invalid','m1_m5_matches':720,'files':dict.fromkeys(runner.INPUT_NAMES,'fake')}))
    with pytest.raises(ValueError,match='receipt'):
        runner.load_extended_input(tmp_path,'R44-053')


def duration_proof(seconds=7200, actual=None, completed=False):
    start=1732734330000
    elapsed=(actual if actual is not None else seconds)*1000
    duration=seconds*1000
    snapshots=[{'stage':'r67_bounded_probe_result','core_campaign_observed':completed,
                'proof':{'campaign_id':'test'} if completed else None}]
    return {'requested_observation_ms':duration,'effective_observation_ms':duration,
            'observation_start_monotonic_ms':1234,'observation_end_monotonic_ms':1234+elapsed,
            'observation_start_market_ms':start,'observation_end_market_ms':start+elapsed,
            'expected_terminal_market_ms':start+duration,
            'r70_committed_boundaries':list(range((start//300000+1)*300000,start+elapsed+1,300000)),
            'r70_committed_funding':[],'request_count':0,'snapshot_count':1,'requests':[],
            'snapshots':snapshots,'status':'OBSERVED' if completed else 'FAIL',
            'termination_reason':'CORE_CAMPAIGN_OBSERVED' if completed else 'FULL_HORIZON_NO_CAMPAIGN',
            'first_failure':None if completed else 'R67_CORE_CAMPAIGN_NOT_OBSERVED','cleanup_result':'COMPLETE'}


@pytest.mark.parametrize('seconds',[900,1800,7200,11400,86400])
def test_exact_observation_horizon(seconds):
    p=duration_proof(seconds)
    r=runner.observation_contract(p,seconds)
    assert r['valid'] and r['full_horizon'] and not r['valid_early_terminal']
    assert len(r['processed_m5_boundaries'])==seconds//300


def test_r70_prefix_is_not_complete_horizon():
    p=duration_proof(actual=927)
    p['termination_reason']='TECHNICAL_FAILURE'
    r=runner.observation_contract(p,7200)
    assert len(r['processed_m5_boundaries'])==3
    assert len(r['expected_m5_boundaries'])==24
    assert not r['valid'] and not r['full_horizon']


@pytest.mark.parametrize('change', ['clamp','missing','clock','boundary','count','early','cleanup','failure','no_proof'])
def test_reject_invalid_duration_contract(change):
    p=duration_proof()
    if change=='clamp': p['effective_observation_ms']=900000
    elif change=='missing': p.pop('observation_start_monotonic_ms')
    elif change=='clock': p['observation_end_market_ms']-=2000
    elif change=='boundary':p['r70_committed_boundaries'].pop()
    elif change=='count':p['request_count']=1
    else:
        p=duration_proof(actual=927,completed=True)
        if change=='early':p['status']='FAIL'
        elif change=='cleanup':p['cleanup_result']='FAILED'
        elif change=='failure':p['first_failure']='OOM'
        elif change=='no_proof':p['snapshots'][0]['proof']=None
    assert not runner.observation_contract(p,7200)['valid']


def test_strict_early_terminal_is_distinct_from_full_horizon():
    p=duration_proof(actual=927,completed=True)
    r=runner.observation_contract(p,7200)
    assert r['valid'] and r['valid_early_terminal'] and not r['full_horizon']


def test_exact_decimal_overlap_and_field_receipt(tmp_path):
    a=[1730145600000,'69605.80','69691.10','69389.00','69500.00','5536.706',1730149199999,'384850459.03950',77957,'2912.252','202434171.18060','0']
    b=list(a);b[1]='69605.800';b[7]='384850459.0395'
    assert fixture.merge_rows([a],[b])==[a]
    b[5]='5536.707'
    path=tmp_path/'conflict.json'
    with pytest.raises(ValueError,match='1730145600000'):
        fixture.merge_rows([a],[b],names=['api','archive'],conflict_path=path,context={'symbol':'BTCUSDT'})
    obj=json.loads(path.read_text());row=obj['conflicts'][0]
    assert row['a_source']=='api' and row['b_source']=='archive'
    assert [f['field'] for f in row['fields'] if f['meaningful'] and not f['decimal_equal']]==['volume']
    assert row['a_row']==a and row['b_row']==b
