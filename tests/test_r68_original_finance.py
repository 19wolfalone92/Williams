"""Independent checks of the preserved original response bytes and M5 overlap."""
import gzip
import json
from collections import defaultdict
from decimal import Decimal as D

import pytest
from tools import android_causal_lifecycle as runner


def test_original_m1_has_exact_coverage_and_reproduces_every_overlapping_m5():
    raw = runner.load_financial_inputs()
    source = json.loads(raw['original-mark1m-15-symbols.json'])
    minute = defaultdict(list)
    for request in source['requests']:
        assert not request['isError']
        minute[request['request']['symbol']].extend(request['result'])
    assert len(minute) == 15 and sum(map(len, minute.values())) == 43200
    for rows in minute.values():
        assert [r[0] for r in rows] == list(range(source['start_ms'], source['end_exclusive_ms'], 60000))
        assert all(r[6] == r[0] + 59999 for r in rows)
    _, tape = runner.load_tape()
    matched = 0
    for case in tape['cases'].values():
        for symbol, observations in case['symbols'].items():
            by_open = {r[0]: r for r in minute[symbol]}
            for bar in observations['markPriceKlines']['rows']:
                original = [by_open[bar[0] + offset * 60000] for offset in range(5)]
                ohlc = [D(original[0][1]), max(D(r[2]) for r in original),
                        min(D(r[3]) for r in original), D(original[-1][4])]
                assert ohlc == list(map(D, bar[1:5]))
                matched += 1
    assert matched == 8640


def test_original_funding_keeps_exact_time_rate_and_mark_without_private_receipts():
    source = json.loads(runner.load_financial_inputs()['original-funding-15-symbols.json'])
    events = [row for request in source['requests'] for row in request['result']]
    assert len(events) == 90 and len({(r['symbol'], r['fundingTime']) for r in events}) == 90
    assert any(r['fundingTime'] == 1732723200001 for r in events)
    assert all(D(r['markPrice']) > 0 and abs(D(r['fundingRate'])) <= 1 for r in events)
    assert all('income' not in r and 'positionAmt' not in r for r in events)


@pytest.mark.parametrize('name', list(runner.FINANCIAL_INPUTS))
def test_altered_financial_source_is_rejected_before_device_use(tmp_path, monkeypatch, name):
    originals = runner.load_financial_inputs()
    target = tmp_path / 'research' / 'r68'
    target.mkdir(parents=True)
    for filename, raw in originals.items():
        (target / (filename + '.gz')).write_bytes(gzip.compress(raw + (b' ' if filename == name else b'')))
    monkeypatch.setattr(runner, 'ROOT', tmp_path)
    with pytest.raises(ValueError, match='digest mismatch'):
        runner.load_financial_inputs()
