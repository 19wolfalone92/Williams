"""R54: use actual scanner history gate, no order transport."""
import pandas as pd
import pytest
import futures_williams_runtime as runtime

HOUR=3600000
NOW=1731949200000
def frame(n, *, stale=False):
    end=NOW-(HOUR if stale else 0)
    ts=[end-(n-i)*HOUR for i in range(n)]
    return pd.DataFrame({"open_time_ms":ts,"open":[100.]*n,"high":[101.]*n,
        "low":[99.]*n,"close":[100.]*n,"volume":[1.]*n},
        index=pd.to_datetime(ts,unit="ms",utc=True))
class Client:
    def exchange_info(self,symbol):
        return {"symbols":[{"filters":[{"filterType":"PRICE_FILTER","tickSize":"0.1"}]}]}
    def book_ticker(self,symbol):
        raise RuntimeError("no quote")
@pytest.mark.parametrize("reason,n",[("H1_HISTORY_WARMUP_INSUFFICIENT",499),
    ("H1_HISTORY_GAP",520),("H1_SNAPSHOT_STALE",520)])
def test_r54_scanner_records_distinct_history_blockers(monkeypatch,reason,n):
    monkeypatch.setattr(runtime.time,"time",lambda:NOW/1000)
    a=frame(n,stale=reason=="H1_SNAPSHOT_STALE")
    if reason=="H1_HISTORY_GAP":a=a.drop(a.index[100])
    monkeypatch.setattr(runtime,"fetch_klines",lambda *a0,**kw:a)
    s=runtime.FuturesWilliamsScanner(Client())
    s.decision_traces["BTCUSDT"]={"old":True}
    assert s.analyse("BTCUSDT")==[]
    assert s.history_readiness["BTCUSDT"]["reason"]==reason
    assert s.decision_traces["BTCUSDT"]["reason"]==reason
    assert "old" not in s.decision_traces["BTCUSDT"]

def test_r54_short_history_recovery_is_symbol_local(monkeypatch):
    monkeypatch.setattr(runtime.time,"time",lambda:NOW/1000)
    seen=[]
    def fetch(client,symbol,interval,limit):
        seen.append((symbol,interval,limit))
        return frame(499 if len(seen)==1 else 520)
    monkeypatch.setattr(runtime,"fetch_klines",fetch)
    s=runtime.FuturesWilliamsScanner(Client())
    s.analyse("BTCUSDT")
    assert seen[:2]==[("BTCUSDT","1h",501),("BTCUSDT","1h",1000)]
    assert s.history_readiness["BTCUSDT"]["state"]=="READY"
    assert s.history_readiness["BTCUSDT"]["attempts"]==2
    assert "ETHUSDT" not in s.history_readiness
