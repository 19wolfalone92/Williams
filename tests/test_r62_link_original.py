"""Immutable R59 LINKUSDT H1 regression, using production calculation; offline."""
import csv
import hashlib
import io
import json
import zipfile
from decimal import Decimal as D, localcontext
from pathlib import Path
import pandas as pd
from strategy import calculate_indicators, canonical_indicator_config_from_env

PIN = "714b0028cfd0ec23eb4e43edc9b21d5d18df16db9e59fe9767525425b501aab6"
MANIFEST_PIN = "bf4e4111b9977f9b1af040d8af7aa283b44f63193fab38249403c67150db980e"
NOV_PIN = "e91669c64348377b593398eff836b64c09a149e6d80fb90cd50b5d32936586c4"
TARGET = 1730610000000
HOUR = 3600000
EXPECTED = D("11.189509591228251")
TOL = D("1e-10")
FIXTURE = Path(__file__).resolve().parents[1] / "app/src/test/resources/r62-link-original.zip"

def sha(raw):
    return hashlib.sha256(raw).hexdigest()

def test_r62_original_link_teeth():
    assert sha(FIXTURE.read_bytes()) == PIN
    with zipfile.ZipFile(FIXTURE) as z:
        assert z.testzip() is None
        raw = z.read("original-warmup-manifest.json")
        assert sha(raw) == MANIFEST_PIN
        selected = sorted((x for x in json.loads(raw) if x["symbol"] == "LINKUSDT"), key=lambda x:x["month"])
        assert len(selected) == 8
        nov = json.loads(z.read("november-manifest.json"))
        assert (nov["symbol"], nov["month"], nov["frame"], nov["sha256"]) == ("LINKUSDT", "2024-11", "1h", NOV_PIN)
        rows = []
        paths = [(r, f"LINKUSDT/LINKUSDT-1h-{r['month']}.zip") for r in selected] + [(nov, nov["path"])]
        for manifest, path in paths:
            raw = z.read(path)
            assert sha(raw) == manifest["sha256"]
            with zipfile.ZipFile(io.BytesIO(raw)) as monthly:
                assert monthly.testzip() is None
                chunk = list(csv.DictReader(io.StringIO(monthly.read(monthly.namelist()[0]).decode())))
                assert len(chunk) == manifest["rows"]
                rows.extend(chunk)
    rows = [r for r in rows if int(r["open_time"]) <= TARGET]
    assert len(rows) == 5934
    assert [int(r["open_time"]) for r in rows] == list(range(1709251200000,TARGET+HOUR,HOUR))
    assert all(int(r["close_time"]) == int(r["open_time"])+HOUR-1 for r in rows)
    with localcontext() as c:
        c.prec = 65
        mid = [(D(r["high"])+D(r["low"]))/2 for r in rows]
        value = sum(mid[:8])/8
        for m in mid[8:len(mid)-5]:
            value = (value*7+m)/8
        assert abs(value-EXPECTED) <= TOL
    frame = pd.DataFrame(rows)
    for k in ("open","high","low","close","volume","trades","open_time","close_time","number_of_trades"):
        if k in frame:
            frame[k] = pd.to_numeric(frame[k])
    if "trades" not in frame and "number_of_trades" in frame:
        frame["trades"] = frame["number_of_trades"]
    actual = D(str(calculate_indicators(frame,canonical_indicator_config_from_env({})).iloc[-1]["teeth_current"]))
    assert abs(actual-EXPECTED) <= TOL
