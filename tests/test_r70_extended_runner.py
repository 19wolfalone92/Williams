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
