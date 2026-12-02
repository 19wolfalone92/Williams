import copy
import json
from pathlib import Path
import pytest
from tools.r65_causal_replay import verify, observed_h1, M5, H1

FIXTURE=Path(__file__).resolve().parents[1]/'research/r65/replay-observations.json'

def data():return json.loads(FIXTURE.read_bytes())

def test_original_cases_and_all_symbols_are_source_bound():
    assert verify(data())=={'cases':2,'instruments_per_case':15,'exact_contract_m5_r54_matches':528,'mark_m5_rows':528,'future_bar_leaks':0}

@pytest.mark.parametrize('bad',['gap','duplicate','future','tampered','missing_symbol'])
def test_invalid_replay_evidence_rejected(bad):
    x=data();c=x['cases']['R44-079'];r=c['symbols']['DOGEUSDT']['klines']['rows']
    if bad=='gap':r.pop(0)
    if bad=='duplicate':r[1]=copy.deepcopy(r[0])
    if bad=='future':c['observed_at_ms']+=M5
    if bad=='tampered':r[0][5]='0'
    if bad=='missing_symbol':del c['symbols']['BTCUSDT']
    with pytest.raises(ValueError):verify(x)

def test_forming_hour_at_boundary_contains_no_future_extrema():
    c=data()['cases']['R44-079'];r=c['symbols']['DOGEUSDT']['klines']['rows'];start=c['cutoff_ms']//H1*H1
    assert observed_h1(r,start) is None
    assert observed_h1(r,start+M5-1) is None
    b=observed_h1(r,start+M5)
    assert b[1:5]==r[0][1:5]
    assert observed_h1(r,start+H1) is None
