import math
import os
from types import SimpleNamespace

import pandas as pd

from campaign_engine import CampaignEngine
from campaign_model import CampaignState, PendingSignal, SignalRole, SignalSpec, SignalState, SignalType, stop_only_reduces_risk
from futures_williams_runtime import (
    FuturesWilliamsRuntime,
    FuturesWilliamsScanner,
    _pending_entry_preflight_reason,
    _signal_profile_entry_block_reason,
    canonical_alligator_raw_history_limit,
)
from trading_config import TradingConfig, DEFAULT_SYMBOLS, DEFAULT_FUTURES_SYMBOLS
from williams_signals import (
    extract_long_signal_specs, extract_short_signal_specs,
    extract_ntd_ao_signal_specs, extract_ntd_ac_signal_specs,
    extract_ntd_fractal_signal_specs, extract_ntd_zone_add_on_specs,
    _latest_super_ao, _latest_three_price_bar_signal,
)


def test_tc2_three_bullish_price_bars_create_add_on_not_initial_entry():
    ind = pd.DataFrame({
        "open": [100.0, 101.0, 102.0],
        "high": [101.5, 102.5, 104.0],
        "low": [99.5, 100.5, 101.5],
        "close": [101.0, 102.0, 103.5],
        "ao_green": [True, True, True],
        "ao_red": [False, False, False],
        "teeth_shifted": [100.0, 100.5, 101.0],
        "bullish_alligator": [True, True, True],
        "alligator_awake": [True, True, True],
    })
    specs = extract_long_signal_specs("BTCUSDT", ind, timeframe="5m", tick_size=0.1)
    add_on = [s for s in specs if s.signal_type == SignalType.THREE_GREEN_BARS]
    assert len(add_on) == 1
    assert add_on[0].role == SignalRole.ADD_ON
    assert add_on[0].side == "BUY"
    assert math.isclose(add_on[0].trigger_price, 104.1)


def test_tc2_three_bearish_price_bars_create_short_add_on():
    ind = pd.DataFrame({
        "open": [103.0, 102.0, 101.0],
        "high": [103.5, 102.5, 101.5],
        "low": [101.5, 100.5, 99.0],
        "close": [102.0, 101.0, 99.5],
        "ao_green": [False, False, False],
        "ao_red": [True, True, True],
        "teeth_shifted": [102.0, 101.5, 101.0],
        "bearish_alligator": [True, True, True],
        "alligator_awake": [True, True, True],
    })
    specs = extract_short_signal_specs("BTCUSDT", ind, timeframe="5m", tick_size=0.1)
    add_on = [s for s in specs if s.signal_type == SignalType.THREE_GREEN_BARS]
    assert len(add_on) == 1
    assert add_on[0].role == SignalRole.ADD_ON
    assert add_on[0].side == "SELL"
    assert math.isclose(add_on[0].trigger_price, 98.9)


def test_super_ao_recovers_original_third_bar_after_scanner_gap():
    ind = pd.DataFrame({
        "ao_green_streak": [0, 1, 2, 3, 4, 5],
        "ao": [0, 1, 2, 3, 4, 5],
        "close": [100, 101, 102, 103, 104, 105],
        "high": [101, 102, 103, 104, 105, 106],
        "low": [99, 100, 101, 102, 103, 104],
    })
    result = _latest_super_ao(ind, side="LONG")
    assert result is not None
    assert result[0] == 3
    assert result[1] == 104.0
    # TC2 PDF156/printed141 explicitly permits the signal-bar initial
    # stop; the 3–5 bar window is subsequent trailing, not this anchor.
    assert result[2] == 102.0


def test_super_ao_does_not_require_fractal_gate():
    ind = pd.DataFrame({
        "ao_red_streak": [0, 1, 2, 3],
        "ao": [0, -1, -2, -3],
        "close": [100, 99, 98, 97],
        "high": [101, 100, 99, 98],
        "low": [99, 98, 97, 96],
        "jaw_shifted": [100, 100, 100, 100],
    })
    result = _latest_super_ao(ind, side="SHORT")
    assert result is not None
    assert result[0] == 3


def test_short_super_ao_can_be_first_wise_man():
    ind = pd.DataFrame({
        "ao_red_streak": [0, 1, 2, 3],
        "ao": [0, -1, -2, -3],
        "close": [100, 99, 98, 97],
        "high": [101, 100, 99, 98],
        "low": [99, 98, 97, 96],
        "jaw_shifted": [100, 100, 100, 100],
        "teeth_shifted": [100, 100, 100, 100],
        "short_fractal_outside": [False, False, False, False],
    })
    specs = extract_short_signal_specs(
        "BTCUSDT",
        ind,
        timeframe="5m",
        tick_size=0.1,
    )
    assert any(s.signal_type == SignalType.SUPER_AO and s.side == "SELL" for s in specs)


def test_campaign_initial_signal_accepts_short():
    signal = SignalSpec.new(
        symbol="BTCUSDT",
        side="SELL",
        signal_type=SignalType.SUPER_AO,
        role=SignalRole.ENTRY,
        timeframe="5m",
        signal_bar_time_ms=100,
        trigger_price=99.0,
        protective_reference=101.0,
    )
    engine = CampaignEngine(None)
    assert engine.choose_initial_signal([signal]) is signal


def test_stop_monotonicity_is_directional():
    assert stop_only_reduces_risk("LONG", 100.0, 101.0)
    assert not stop_only_reduces_risk("LONG", 100.0, 99.0)
    assert stop_only_reduces_risk("SHORT", 100.0, 99.0)
    assert not stop_only_reduces_risk("SHORT", 100.0, 101.0)


def test_futures_risk_sizing_is_independent_of_leverage(monkeypatch):
    runtime = object.__new__(FuturesWilliamsRuntime)
    runtime.config = TradingConfig.from_env({
        "BINANCE_MARKET": "futures_usdt",
        "FUTURES_LEVERAGE": "2",
    })
    runtime._equity = lambda: 10000.0
    runtime._available_margin = lambda: 10000.0
    runtime._min_notional = lambda symbol: 0.0
    runtime._normalize_qty = lambda symbol, qty: qty
    runtime._filters = lambda symbol: {
        "LOT_SIZE": {"stepSize": "0.001", "minQty": "0", "maxQty": "100000"}
    }
    monkeypatch.setenv("FUTURES_MAX_MARGIN_FRACTION", "0.25")
    monkeypatch.setenv("MAX_RISK_PER_TRADE_PCT", "0.005")
    monkeypatch.setenv("FUTURES_LEVERAGE", "2")
    qty, risk, notional = runtime._size_from_risk("BTCUSDT", 100.0, 98.0, 0.001)
    assert risk == 10.0
    assert notional <= 5000.0 + 1e-9
    assert math.isclose(qty, notional / 100.0)


def test_liquidation_guard_requires_liquidation_beyond_stop():
    runtime = object.__new__(FuturesWilliamsRuntime)
    long_campaign = type("C", (), {"side": "BUY", "current_stop_price": 95.0, "average_entry_price": 100.0})()
    short_campaign = type("C", (), {"side": "SELL", "current_stop_price": 105.0, "average_entry_price": 100.0})()
    assert runtime._liquidation_guard(long_campaign, {"liquidationPrice": "90"})
    assert not runtime._liquidation_guard(long_campaign, {"liquidationPrice": "96"})
    assert runtime._liquidation_guard(short_campaign, {"liquidationPrice": "110"})
    assert not runtime._liquidation_guard(short_campaign, {"liquidationPrice": "104"})


def test_directional_williams_triggers_are_not_same_side_only():
    long_signal = SignalSpec.new(
        symbol="BTCUSDT", side="BUY", signal_type=SignalType.FRACTAL,
        role=SignalRole.ENTRY, timeframe="5m", signal_bar_time_ms=10,
        trigger_price=101, protective_reference=99,
    )
    short_signal = SignalSpec.new(
        symbol="BTCUSDT", side="SELL", signal_type=SignalType.FRACTAL,
        role=SignalRole.ENTRY, timeframe="5m", signal_bar_time_ms=11,
        trigger_price=99, protective_reference=101,
    )
    engine = CampaignEngine(None)
    selected = engine.choose_initial_signal([long_signal, short_signal])
    assert selected is long_signal


def test_pending_signal_has_explicit_durable_lifecycle():
    signal = SignalSpec.new(
        symbol="BTCUSDT", side="BUY", signal_type=SignalType.SUPER_AO,
        role=SignalRole.ENTRY, timeframe="5m", signal_bar_time_ms=1000,
        trigger_price=101.0, protective_reference=98.0,
    )
    pending = PendingSignal(signal=signal)
    pending.transition(SignalState.VALIDATED)
    pending.client_order_id = "WILLF_ENTRY_TEST"
    pending.order_id = "123"
    pending.transition(SignalState.ARMED)
    pending.filled_quantity = 0.5
    pending.transition(SignalState.FILLED)
    payload = pending.to_dict()
    assert payload["signal"]["signal_id"] == signal.signal_id
    assert payload["state"] == "FILLED"
    assert payload["client_order_id"] == "WILLF_ENTRY_TEST"
    assert payload["filled_quantity"] == 0.5


def test_structural_trail_uses_min_low_for_long_and_max_high_for_short(monkeypatch):
    frame = pd.DataFrame({
        "low": list(range(80, 160)),
        "open": list(range(90, 170)),
        "close": list(range(90, 170)),
        "volume": [1000.0] * 80,
        "high": list(range(100, 180)),
    })

    frame["open_time"]=pd.date_range("2024-01-01",periods=80,freq="h",tz="UTC")
    frame["close_time"]=frame["open_time"]+pd.Timedelta(hours=1)-pd.Timedelta(milliseconds=1)
    now=(frame["open_time"].iloc[-1]+pd.Timedelta(minutes=30)).timestamp()
    monkeypatch.setattr("futures_williams_runtime.time.time",lambda:now)
    opened=int(frame["open_time"].iloc[0].timestamp()*1000)

    class Client:
        def __init__(self, price):
            self.price = price
        def ticker_price(self, symbol):
            return {"price": str(self.price)}

    runtime = object.__new__(FuturesWilliamsRuntime)
    # Bypass the documented DRY_RUN short-circuit because this test exercises
    # structural stop proposals, not the execution-mode gate.
    runtime.dry_run = False
    runtime._tick = lambda symbol: 1.0

    calls = []
    runtime._replace_protection = lambda campaign, proposed, **kwargs: calls.append((campaign.side, proposed, kwargs)) or True

    monkeypatch.setattr("futures_williams_runtime.fetch_klines", lambda *args, **kwargs: frame)

    long_campaign = type("C", (), {
        "symbol": "BTCUSDT", "side": "BUY", "current_stop_price": 70.0,
        "execution_timeframe": "1h", "state": CampaignState.OPEN_INITIAL,
        "tags":{"strategy_profile":"TC2_THREE_WISE_MEN","position_open_observed_at_ms":opened},
    })()
    runtime.client = Client(160.0)
    runtime._trail(long_campaign)
    assert calls[-1][0] == "BUY"
    assert calls[-1][1] == 153.0  # five closed-bar low minus one tick
    assert calls[-1][2] == {}

    short_campaign = type("C", (), {
        "symbol": "BTCUSDT", "side": "SELL", "current_stop_price": 190.0,
        "execution_timeframe": "1h", "state": CampaignState.OPEN_INITIAL,
        "tags":{"strategy_profile":"TC2_THREE_WISE_MEN","position_open_observed_at_ms":opened},
    })()
    runtime.client = Client(90.0)
    runtime._trail(short_campaign)
    assert calls[-1][0] == "SELL"
    assert calls[-1][1] == 179.0  # five closed-bar high plus one tick
    assert calls[-1][2] == {}


# A source-valid Binance H1 must start at a UTC hour boundary. Old
# tests used 1_700_000_000_000 (unaligned), an impossible exchange candle.
NTD_ALIGNED_H1_START = (1_700_000_000_000 // 3_600_000) * 3_600_000


def test_teeth_close_exit_uses_only_closed_bars_for_long(monkeypatch):
    monkeypatch.setenv("WILLIAMS_SIGNAL_PROFILE", "NTD_FIVE_DIMENSIONS")
    # Rising trend followed by a completed close below the chart-aligned Teeth.
    n = 55
    close = [100.0 + i for i in range(n)]
    close[-2] = 90.0
    frame = pd.DataFrame({
        "open_time_ms": [NTD_ALIGNED_H1_START+i*3_600_000 for i in range(55)],
        "open": [x + 0.2 for x in close],
        "high": [x + 1.0 for x in close],
        "low": [x - 1.0 for x in close],
        "close": close,
        "volume": [1000.0] * n,
    })

    class Client:
        def ticker_price(self, symbol):
            return {"price": "91"}

    runtime = object.__new__(FuturesWilliamsRuntime)
    runtime.dry_run = False
    runtime.client = Client()
    runtime._tick = lambda symbol: 0.1
    runtime._replace_protection = lambda *args, **kwargs: (_ for _ in ()).throw(
        AssertionError("trail should not run after Teeth exit")
    )
    exits = []
    runtime._exit_market = lambda campaign, reason: exits.append(reason) or {
        "state": "EXIT_SIGNALLED", "reason": reason
    }
    # The final candle is forming at this deterministic exchange time.
    monkeypatch.setattr("futures_williams_runtime.time.time",
        lambda: (int(frame.iloc[-1]["open_time_ms"])+1_800_000)/1000)
    monkeypatch.setattr("futures_williams_runtime.fetch_klines", lambda *args, **kwargs: frame)
    campaign = type("C", (), {
        "symbol": "BTCUSDT", "side": "BUY", "current_stop_price": 80.0,
        "execution_timeframe": "1h", "state": CampaignState.TREND_ACTIVE,
        "tags": {"strategy_profile":"NTD_FIVE_DIMENSIONS","position_open_observed_at_ms":NTD_ALIGNED_H1_START},
    })()

    result = runtime._trail(campaign)
    assert result["reason"] == "TEETH_CLOSE_EXIT"
    assert exits == ["TEETH_CLOSE_EXIT"]


def test_teeth_close_exit_uses_only_closed_bars_for_short(monkeypatch):
    monkeypatch.setenv("WILLIAMS_SIGNAL_PROFILE", "NTD_FIVE_DIMENSIONS")
    # Falling trend followed by a completed close above the chart-aligned Teeth.
    n = 55
    close = [200.0 - i for i in range(n)]
    close[-2] = 210.0
    frame = pd.DataFrame({
        "open_time_ms": [NTD_ALIGNED_H1_START+i*3_600_000 for i in range(55)],
        "open": [x - 0.2 for x in close],
        "high": [x + 1.0 for x in close],
        "low": [x - 1.0 for x in close],
        "close": close,
        "volume": [1000.0] * n,
    })

    class Client:
        def ticker_price(self, symbol):
            return {"price": "209"}

    runtime = object.__new__(FuturesWilliamsRuntime)
    runtime.dry_run = False
    runtime.client = Client()
    runtime._tick = lambda symbol: 0.1
    runtime._replace_protection = lambda *args, **kwargs: (_ for _ in ()).throw(
        AssertionError("trail should not run after Teeth exit")
    )
    exits = []
    runtime._exit_market = lambda campaign, reason: exits.append(reason) or {
        "state": "EXIT_SIGNALLED", "reason": reason
    }
    # The final candle is forming at this deterministic exchange time.
    monkeypatch.setattr("futures_williams_runtime.time.time",
        lambda: (int(frame.iloc[-1]["open_time_ms"])+1_800_000)/1000)
    monkeypatch.setattr("futures_williams_runtime.fetch_klines", lambda *args, **kwargs: frame)
    campaign = type("C", (), {
        "symbol": "BTCUSDT", "side": "SELL", "current_stop_price": 220.0,
        "execution_timeframe": "1h", "state": CampaignState.TREND_ACTIVE,
        "tags": {"strategy_profile":"NTD_FIVE_DIMENSIONS","position_open_observed_at_ms":NTD_ALIGNED_H1_START},
    })()

    result = runtime._trail(campaign)
    assert result["reason"] == "TEETH_CLOSE_EXIT"
    assert exits == ["TEETH_CLOSE_EXIT"]


def test_ntd_five_same_colour_bars_activate_persistent_one_bar_trailing(monkeypatch):
    monkeypatch.setenv("WILLIAMS_SIGNAL_PROFILE", "NTD_FIVE_DIMENSIONS")
    n = 55
    # Valid Binance H1 OHLC levels must be on the 0.1 PRICE_FILTER grid.
    close = [round(100.0 + (i * 0.1) ** 3, 1) for i in range(n)]
    frame = pd.DataFrame({
        "open_time_ms": [NTD_ALIGNED_H1_START+i*3_600_000 for i in range(55)],
        "open": [x - 0.5 for x in close],
        "high": [x + 1.0 for x in close],
        "low": [x - 1.0 for x in close],
        "close": close,
        "volume": [1000.0] * n,
    })

    class Client:
        def ticker_price(self, symbol):
            return {"price": "1000"}

    runtime = object.__new__(FuturesWilliamsRuntime)
    runtime.dry_run = False
    runtime.client = Client()
    runtime._tick = lambda symbol: 0.1
    proposed = []
    runtime._replace_protection = lambda campaign, price, **kwargs: proposed.append(price) or True
    runtime._exit_market = lambda campaign, reason: (_ for _ in ()).throw(
        AssertionError("rising closes must not trigger a Teeth exit")
    )
    # The final candle is forming at this deterministic exchange time.
    monkeypatch.setattr("futures_williams_runtime.time.time",
        lambda: (int(frame.iloc[-1]["open_time_ms"])+1_800_000)/1000)
    monkeypatch.setattr("futures_williams_runtime.fetch_klines", lambda *args, **kwargs: frame)
    campaign = type("C", (), {
        "symbol": "BTCUSDT", "side": "BUY", "current_stop_price": 100.0,
        "execution_timeframe": "1h", "state": CampaignState.TREND_ACTIVE,
        "tags": {"strategy_profile":"NTD_FIVE_DIMENSIONS","position_open_observed_at_ms":NTD_ALIGNED_H1_START},
    })()

    runtime._trail(campaign)
    assert campaign.tags["ntd_five_colour_trail_active"] is True
    assert proposed
    # Five joint AO/AC green zone bars activate the NTD rule: trail below the latest completed bar,
    # tighter than the older 3/5-bar structural minimum in this monotonic test.
    assert math.isclose(proposed[-1], float(frame.iloc[-2]["low"]) - 0.1)


def test_ntd_teeth_exit_uses_close_beyond_line_not_only_a_fresh_crossing(monkeypatch):
    monkeypatch.setenv("WILLIAMS_SIGNAL_PROFILE", "NTD_FIVE_DIMENSIONS")
    frame = pd.DataFrame({
        "open_time_ms": [NTD_ALIGNED_H1_START+i*3_600_000 for i in range(55)],
        "open": [100.0] * 55,
        "high": [101.0] * 55,
        "low": [99.0] * 55,
        "close": [100.0] * 55,
        "volume": [1000.0] * 55,
    })

    for side, close_price, market_price in (
        ("BUY", 95.0, 95.0),  # Already below Teeth on the previous close too.
        ("SELL", 105.0, 105.0),  # Already above Teeth on the previous close too.
    ):
        frame["close"]=close_price
        frame["open"]=close_price
        frame["high"]=max(close_price,100.0)+1
        frame["low"]=min(close_price,100.0)-1
        class Client:
            def ticker_price(self, symbol):
                return {"price": str(market_price)}

        runtime = object.__new__(FuturesWilliamsRuntime)
        runtime.dry_run = False
        runtime.client = Client()
        runtime._tick = lambda symbol: 0.1
        runtime._replace_protection = lambda *args, **kwargs: (_ for _ in ()).throw(
            AssertionError("trailing must not run after the NTD Teeth exit")
        )
        runtime._exit_market = lambda campaign, reason: {"reason": reason}
        monkeypatch.setattr(
            "futures_williams_runtime.fetch_klines",
            lambda *args, **kwargs: frame,
        )
        monkeypatch.setattr(
            "futures_williams_runtime.calculate_indicators",
            lambda data, *_args, **_kwargs: data.assign(
                open=close_price,high=max(close_price,100.0)+1,low=min(close_price,100.0)-1,
                close=close_price,teeth_shifted=100.0,lips_shifted=100.0,ao=0.0,ac=0.0),
        )
        campaign = type("C", (), {
            "symbol": "BTCUSDT", "side": side, "current_stop_price": 80.0 if side == "BUY" else 120.0,
            "execution_timeframe": "1h", "state": CampaignState.TREND_ACTIVE,
        "tags": {"strategy_profile":"NTD_FIVE_DIMENSIONS","position_open_observed_at_ms":NTD_ALIGNED_H1_START},
        })()
        assert runtime._trail(campaign)["reason"] == "TEETH_CLOSE_EXIT"


def test_tc2_profile_does_not_apply_ntd_teeth_close_exit(monkeypatch):
    monkeypatch.setenv("WILLIAMS_SIGNAL_PROFILE", "TC2_THREE_WISE_MEN")
    n = 55
    close = [100.0 + i for i in range(n)]
    close[-2] = 90.0
    frame = pd.DataFrame({
        "open": [x + 0.2 for x in close],
        "high": [x + 1.0 for x in close],
        "low": [x - 1.0 for x in close],
        "close": close,
        "volume": [1000.0] * n,
    })

    frame['open_time']=pd.date_range('2024-01-01',periods=n,freq='h',tz='UTC')
    opened=int(frame['open_time'].iloc[0].timestamp()*1000)

    class Client:
        def ticker_price(self, symbol):
            return {"price": "91"}

    runtime = object.__new__(FuturesWilliamsRuntime)
    runtime.dry_run = False
    runtime.client = Client()
    runtime._tick = lambda symbol: 0.1
    proposed = []
    runtime._replace_protection = lambda campaign, price, **kwargs: proposed.append(price) or True
    runtime._exit_market = lambda campaign, reason: (_ for _ in ()).throw(
        AssertionError("NTD-specific Teeth exit leaked into TC2")
    )
    monkeypatch.setattr("futures_williams_runtime.fetch_klines", lambda *args, **kwargs: frame)
    campaign = type("C", (), {
        "symbol": "BTCUSDT", "side": "BUY", "current_stop_price": 80.0,
        "execution_timeframe": "1h", "state": CampaignState.TREND_ACTIVE,
        "tags": {"strategy_profile":"TC2_THREE_WISE_MEN","position_open_observed_at_ms":opened},
    })()

    result = runtime._trail(campaign)
    assert result.get("reason") != "TEETH_CLOSE_EXIT"
    assert "ntd_five_colour_trail_active" not in campaign.tags
    assert proposed


def test_pending_signal_rejects_illegal_backward_transition():
    signal = SignalSpec.new(
        symbol="BTCUSDT", side="SELL", signal_type=SignalType.FRACTAL,
        role=SignalRole.ENTRY, timeframe="5m", signal_bar_time_ms=2000,
        trigger_price=99.0, protective_reference=101.0,
    )
    pending = PendingSignal(signal=signal)
    pending.transition(SignalState.VALIDATED)
    pending.transition(SignalState.ARMED)
    try:
        pending.transition(SignalState.DETECTED)
    except ValueError:
        pass
    else:
        raise AssertionError("illegal PendingSignal rollback was accepted")


def test_portfolio_risk_capacity_is_enforced_before_new_campaign():
    runtime = object.__new__(FuturesWilliamsRuntime)
    runtime.max_total_risk_pct = 0.01
    runtime.engine = type("E", (), {
        "portfolio_reserved_risk_quote": lambda self: 75.0,
    })()
    assert math.isclose(
        runtime._portfolio_available_risk_pct(10000.0),
        0.0025,
        rel_tol=0.0,
        abs_tol=1e-12,
    )


def test_liquidation_guard_violation_uses_fail_safe_flatten():
    runtime = object.__new__(FuturesWilliamsRuntime)
    calls = []
    runtime._set_state = lambda symbol, state: calls.append(("state", symbol, state))
    runtime._exit_market = lambda campaign, reason, **kwargs: calls.append(("exit", reason)) or {
        "state": "CLOSED", "symbol": campaign.symbol
    }
    campaign = type("C", (), {"symbol": "BTCUSDT", "side": "BUY", "current_stop_price": 95.0})()
    runtime._position = lambda _: {"liquidationPrice": "96"}
    result = runtime._fail_safe_flatten(campaign, "LIQUIDATION_GUARD_TEST")
    assert result["state"] == "CLOSED"
    assert ("state", "BTCUSDT", "RECONCILE_REQUIRED") in calls
    assert ("exit", "LIQUIDATION_GUARD_TEST") in calls


def test_execution_door_blocks_dry_run_before_exchange_call():
    runtime = object.__new__(FuturesWilliamsRuntime)
    runtime.dry_run = True
    runtime.config = type("Cfg", (), {"allow_live": False})()
    runtime.client = type("Client", (), {"testnet": True})()
    intent = type("Intent", (), {"purpose": "CAMPAIGN_ENTRY"})()
    try:
        runtime._submit(intent, lambda: (_ for _ in ()).throw(AssertionError("exchange called")))
    except RuntimeError as exc:
        assert "DRY_RUN" in str(exc)
    else:
        raise AssertionError("DRY_RUN did not block execution door")


def test_execution_door_blocks_live_without_allow_live():
    runtime = object.__new__(FuturesWilliamsRuntime)
    runtime.dry_run = False
    runtime.config = type("Cfg", (), {"allow_live": False})()
    runtime.client = type("Client", (), {"testnet": False})()
    intent = type("Intent", (), {"purpose": "CAMPAIGN_ENTRY"})()
    try:
        runtime._submit(intent, lambda: (_ for _ in ()).throw(AssertionError("exchange called")))
    except RuntimeError as exc:
        assert "ALLOW_LIVE" in str(exc)
    else:
        raise AssertionError("live execution bypassed ALLOW_LIVE")


def test_futures_pre_submit_blocks_entry_when_position_appears_after_signal():
    runtime = object.__new__(FuturesWilliamsRuntime)
    campaign = type("C", (), {
        "campaign_id": "c1",
        "symbol": "BTCUSDT",
        "side": "BUY",
        "state": CampaignState.ENTRY_PENDING,
    })()
    runtime.engine = type("E", (), {"load_campaign": lambda self, cid: campaign})()
    from entry_time_policy import EntryTimePolicy
    runtime.client = SimpleNamespace(time_offset_ms=0)
    runtime.config = type("Cfg", (), {"allow_long": True, "allow_short": True,"entry_time_policy":EntryTimePolicy()})()
    runtime._position = lambda symbol: {"positionAmt": "0.25"}
    runtime._signed_position_qty = lambda position: float(position["positionAmt"])
    intent = type("I", (), {
        "campaign_id": "c1",
        "symbol": "BTCUSDT",
        "side": "BUY",
        "purpose": "CAMPAIGN_ENTRY",
    })()
    try:
        runtime._futures_pre_submit_checks(intent)
    except RuntimeError as exc:
        assert "already exists" in str(exc)
    else:
        raise AssertionError("entry was admitted over an existing Futures position")


def test_short_fractal_requires_valid_teeth_context():
    ind = pd.DataFrame({
        "confirmed_down_level": [float("nan"), float("nan"), float("nan"), float("nan"), 98.0],
        "fractal_down": [False, False, True, False, False],
        "close": [99.5, 99.0, 98.5, 98.0, 97.5],
        "low": [99.0, 98.5, 97.0, 97.5, 97.0],
        "high": [100.0, 99.5, 99.0, 98.5, 98.0],
        "teeth_shifted": [0.0, 0.0, 0.0, 0.0, 0.0],
    })
    assert extract_short_signal_specs(
        "BTCUSDT",
        ind,
        timeframe="5m",
        tick_size=0.1,
    ) == []


def test_five_magic_bullets_core_math():
    from magic_bullets import (
        ao_price_divergence,
        evaluate_magic_bullets,
        momentum_change,
        price_in_target_zone,
        terminal_squat,
    )

    assert ao_price_divergence(
        side="LONG",
        wave3_price=100,
        wave5_price=110,
        wave3_ao=8,
        wave5_ao=5,
    )
    assert ao_price_divergence(
        side="SHORT",
        wave3_price=110,
        wave5_price=100,
        wave3_ao=-8,
        wave5_ao=-5,
    )
    assert price_in_target_zone(
        162,
        side="LONG",
        wave1_start=100,
        wave3_end=150,
        wave4_end=130,
    )
    assert terminal_squat(
        candidate_index=8,
        terminal_extreme_index=10,
        squat=True,
    )
    assert momentum_change(previous_ao_color="GREEN", current_ao_color="RED")

    state = evaluate_magic_bullets(
        divergence=True,
        target_zone_hit=True,
        terminal_fractal=True,
        terminal_squat_hit=True,
        momentum_change_hit=True,
    )
    assert state.count == 5
    assert state.all_five


def test_futures_universe_uses_the_configured_default_fifteen_when_env_is_absent(monkeypatch):
    monkeypatch.delenv("FUTURES_APPROVED_SYMBOLS", raising=False)
    approved = [
        "BTCUSDT", "ETHUSDT", "BNBUSDT", "SOLUSDT", "XRPUSDT",
        "DOGEUSDT", "ADAUSDT", "LINKUSDT", "AVAXUSDT", "LTCUSDT",
        "SUIUSDT", "NEARUSDT", "DOTUSDT", "TRXUSDT", "BCHUSDT",
    ]

    class Client:
        def exchange_info(self):
            return {"symbols": [
                {
                    "symbol": symbol,
                    "status": "TRADING",
                    "quoteAsset": "USDT",
                    "contractType": "PERPETUAL",
                    "filters": [
                        {"filterType": "PRICE_FILTER", "tickSize": "0.01"},
                        {"filterType": "LOT_SIZE", "stepSize": "0.001"},
                        {"filterType": "MIN_NOTIONAL", "notional": "5"},
                    ],
                }
                for symbol in approved
            ]}

    scanner = FuturesWilliamsScanner(Client(), interval="5m")
    assert scanner.universe() == approved
    assert scanner.symbols == approved
    assert scanner.last_universe_error is None


def test_futures_universe_rejects_duplicates_and_exchange_ineligible_symbols(monkeypatch):
    symbols = list(DEFAULT_FUTURES_SYMBOLS)
    monkeypatch.setenv("FUTURES_APPROVED_SYMBOLS", ",".join(symbols[:-1] + [symbols[0]]))

    class Client:
        def exchange_info(self):
            raise AssertionError("duplicate configuration must be rejected before exchange lookup")

    scanner = FuturesWilliamsScanner(Client(), interval="5m")
    assert scanner.universe() == []
    assert "duplicate" in scanner.last_universe_error

    monkeypatch.setenv("FUTURES_APPROVED_SYMBOLS", ",".join(symbols))
    rows = []
    for symbol in symbols:
        rows.append({
            "symbol": symbol,
            "status": "TRADING",
            "quoteAsset": "USDT",
            "contractType": "PERPETUAL",
            "filters": [
                {"filterType": "PRICE_FILTER", "tickSize": "0.01"},
                {"filterType": "LOT_SIZE", "stepSize": "0.001"},
                {"filterType": "MIN_NOTIONAL", "notional": "5"},
            ],
        })
    rows[-1]["status"] = "BREAK"
    class IneligibleClient:
        def exchange_info(self):
            return {"symbols": rows}

    scanner = FuturesWilliamsScanner(IneligibleClient(), interval="5m")
    assert scanner.universe() == []
    assert symbols[-1] in scanner.last_universe_error


def test_futures_universe_returns_exact_approved_fifteen_without_dynamic_additions(monkeypatch):
    symbols = list(DEFAULT_FUTURES_SYMBOLS)
    monkeypatch.setenv("FUTURES_APPROVED_SYMBOLS", ",".join(symbols))
    rows = [{
        "symbol": symbol,
        "status": "TRADING",
        "quoteAsset": "USDT",
        "contractType": "PERPETUAL",
        "filters": [
            {"filterType": "PRICE_FILTER", "tickSize": "0.01"},
            {"filterType": "LOT_SIZE", "stepSize": "0.001"},
            {"filterType": "MIN_NOTIONAL", "notional": "5"},
        ],
    } for symbol in symbols]
    rows.append({
        "symbol": "UNAPPROVEDUSDT",
        "status": "TRADING",
        "quoteAsset": "USDT",
        "contractType": "PERPETUAL",
        "filters": [
            {"filterType": "PRICE_FILTER", "tickSize": "0.01"},
            {"filterType": "LOT_SIZE", "stepSize": "0.001"},
            {"filterType": "MIN_NOTIONAL", "notional": "5"},
        ],
    })

    class Client:
        def exchange_info(self):
            return {"symbols": rows}

    scanner = FuturesWilliamsScanner(Client(), interval="5m")
    assert scanner.universe(limit=40) == symbols
    assert len(scanner.universe()) == 15
    assert len(set(scanner.universe())) == 15
    assert scanner.last_universe_error is None

def test_dry_run_still_scans_market_data_but_never_arms_orders():
    candidate = object()

    class Scanner:
        last_scan_status = {
            "state": "COMPLETE",
            "configured_symbols": 10,
            "evaluated_symbols": 10,
        }

        def __init__(self):
            self.calls = 0

        def scan(self):
            self.calls += 1
            return [candidate]

    class DB:
        def __init__(self):
            self.events = []

        def log_event(self, *args):
            self.events.append(args)

    runtime = object.__new__(FuturesWilliamsRuntime)
    runtime.preflight_report = {"ready": True}
    runtime.recovered = True
    runtime.dry_run = True
    runtime.scanner = Scanner()
    runtime.db = DB()
    runtime.recover = lambda: {"ok": True}
    runtime._arm_entry = lambda *_: (_ for _ in ()).throw(
        AssertionError("DRY_RUN must never arm an entry")
    )

    result = runtime.process()

    assert result == [candidate]
    assert runtime.scanner.calls == 1
    assert runtime.db.events[-1][1] == "futures_dry_run_cycle"
    assert "no strategy orders or exits submitted" in runtime.db.events[-1][2]



def test_tc2_wm1_wm2_wm3_do_not_require_independent_htf_confirmation():
    import inspect
    from futures_williams_runtime import FuturesWilliamsRuntime, FuturesWilliamsScanner

    entry_source = inspect.getsource(FuturesWilliamsRuntime._arm_entry)
    scanner_source = inspect.getsource(FuturesWilliamsScanner.analyse)

    # D1/H4 remains available as context/ranking, but never vetoes an H1 TC2 entry.
    assert "require_htf_confirmation" not in entry_source
    assert "candidate.htf_confirmed" not in entry_source
    assert "htf_confirmed=bool(htf_ok)" in scanner_source
    assert "score_adjustment" in scanner_source
def test_ntd_green_zone_add_on_uses_matching_ao_ac_and_price_colours_without_zero_gate():
    ind = pd.DataFrame({
        "open_time_ms": [1_699_999_700_000,1_700_000_000_000,1_700_000_300_000],
        "open": [98.0,99.0,102.0],
        "high": [100.0,100.0,103.0],
        "low": [97.0,98.0,99.0],
        "close": [98.5,99.5,101.5],
        "ao": [-1.2,-1.1,-1.0],
        "ac": [-0.7,-0.6,-0.5],
        "teeth_shifted": [98.0,99.0,99.5],
        "long_fractal_outside": [True,True,True],
        "bullish_alligator": [True,True,True],
        "alligator_awake": [True,True,True],
    })
    signals = extract_ntd_zone_add_on_specs(
        "BTCUSDT", ind, side="LONG", timeframe="5m", tick_size=0.1
    )
    assert len(signals) == 1
    assert signals[0].signal_type == SignalType.ZONE_ADD_ON
    assert signals[0].role == SignalRole.ADD_ON
    assert signals[0].execution_semantics == "MARKET_ON_CLOSE"
    assert signals[0].side == "BUY"
    assert math.isclose(signals[0].trigger_price, 101.5)


def test_ntd_red_zone_add_on_is_mirrored_and_gray_zone_is_blocked():
    ind = pd.DataFrame({
        "open_time_ms": [1_699_999_700_000,1_700_000_000_000,1_700_000_300_000],
        "open": [102.0,101.0,97.0],
        "high": [103.0,102.0,101.0],
        "low": [100.0,100.0,96.0],
        "close": [101.5,100.5,98.5],
        "ao": [1.2,1.1,1.0],
        "ac": [0.7,0.6,0.5],
        "teeth_shifted": [102.0,101.0,100.5],
        "short_fractal_outside": [True,True,True],
        "bearish_alligator": [True,True,True],
        "alligator_awake": [True,True,True],
    })
    signals = extract_ntd_zone_add_on_specs(
        "BTCUSDT", ind, side="SHORT", timeframe="5m", tick_size=0.1
    )
    assert len(signals) == 1
    assert signals[0].signal_type == SignalType.ZONE_ADD_ON
    assert signals[0].role == SignalRole.ADD_ON
    assert signals[0].execution_semantics == "MARKET_ON_CLOSE"
    assert signals[0].side == "SELL"
    assert math.isclose(signals[0].trigger_price, 98.5)

    ind.loc[2, "ac"] = 0.7  # AO falls while AC rises: Gray Zone.
    assert extract_ntd_zone_add_on_specs(
        "BTCUSDT", ind, side="SHORT", timeframe="5m", tick_size=0.1
    ) == []


def test_conditional_williams_trigger_is_not_rearmed_after_intrabar_touch():
    from williams_signals import _trigger_still_pending

    long_frame = pd.DataFrame({
        "high": [101.0, 105.2, 104.8],
        "low": [99.0, 103.0, 102.0],
        "close": [100.0, 104.0, 104.5],
    })
    assert not _trigger_still_pending(
        long_frame, 0, side="BUY", trigger_price=105.1
    )

    short_frame = pd.DataFrame({
        "high": [101.0, 100.0, 100.5],
        "low": [99.0, 94.8, 95.2],
        "close": [100.0, 96.0, 96.5],
    })
    assert not _trigger_still_pending(
        short_frame, 0, side="SELL", trigger_price=94.9
    )

    untouched = pd.DataFrame({
        "high": [101.0, 104.0, 104.5],
        "low": [99.0, 100.0, 100.5],
        "close": [100.0, 103.0, 104.0],
    })
    assert _trigger_still_pending(
        untouched, 0, side="BUY", trigger_price=105.1
    )


def test_tc2_fractal_signal_time_is_confirmation_time_not_pivot_time():
    n = 9
    times = [1_700_000_000_000 + i * 300_000 for i in range(n)]
    ind = pd.DataFrame({
        "open_time_ms": times,
        "open": [99.0, 100.0, 101.0, 102.0, 103.0, 102.5, 103.0, 103.8, 104.0],
        "high": [100.0, 101.0, 102.0, 103.0, 105.0, 103.5, 104.0, 104.2, 104.7],
        "low": [98.0, 99.0, 100.0, 101.0, 99.0, 101.0, 102.0, 102.5, 103.0],
        "close": [99.0, 100.0, 101.0, 102.0, 103.0, 102.5, 103.0, 103.8, 104.5],
        "teeth_shifted": [98.0, 98.5, 99.0, 100.0, 101.0, 102.0, 104.0, 104.0, 104.1],
        "fractal_up": [False, False, False, False, True, False, False, False, False],
        "confirmed_up_level": [float("nan")] * 6 + [105.0, float("nan"), float("nan")],
        "ao_green": [False] * n,
        "ao_red": [False] * n,
        "ao_green_streak": [0] * n,
        "ao_red_streak": [0] * n,
        "bullish_reversal_bar": [False] * n,
        "bearish_reversal_bar": [False] * n,
        "bullish_alligator": [True] * n,
        "bearish_alligator": [False] * n,
        "alligator_awake": [True] * n,
    })
    signals = extract_long_signal_specs(
        "BTCUSDT", ind, timeframe="5m", tick_size=0.1
    )
    fractals = [s for s in signals if s.signal_type == SignalType.FRACTAL]
    assert len(fractals) == 1
    assert fractals[0].source_candle_index == 4
    assert fractals[0].signal_bar_time_ms == times[6]
    assert fractals[0].expires_at_ms == 0  # Structural validity; confirmation time remains unchanged.


def test_ntd_external_fractal_is_initial_entry_and_requires_untriggered_breakout():
    n = 9
    times = [1_700_000_000_000 + i * 300_000 for i in range(n)]
    ind = pd.DataFrame({
        "open_time_ms": times,
        "high": [100.0, 101.0, 102.0, 103.0, 105.0, 103.5, 104.0, 104.2, 104.7],
        "low": [98.0, 99.0, 100.0, 101.0, 99.0, 101.0, 102.0, 102.5, 103.0],
        "close": [99.0, 100.0, 101.0, 102.0, 103.0, 102.5, 103.0, 103.8, 104.5],
        "teeth_shifted": [98.0, 98.5, 99.0, 100.0, 101.0, 102.0, 104.0, 104.0, 104.1],
        "fractal_up": [False, False, False, False, True, False, False, False, False],
        "fractal_down": [False] * n,
        "bullish_alligator": [True] * n,
        "alligator_awake": [True] * n,
    })
    signals = extract_ntd_fractal_signal_specs(
        "BTCUSDT", ind, side="LONG", timeframe="5m", tick_size=0.1
    )
    assert len(signals) == 1
    assert signals[0].signal_type == SignalType.FRACTAL
    assert signals[0].role == SignalRole.ENTRY
    assert signals[0].signal_bar_time_ms == times[6]
    assert math.isclose(signals[0].trigger_price, 105.1)
    assert math.isclose(signals[0].protective_reference, 98.9)  # one original tick below source low
    assert signals[0].strategy_profile == "NTD_FIVE_DIMENSIONS"

    # If any post-confirmation candle already touched the trigger, do not
    # resurrect that old conditional order after a scan/process gap.
    ind.loc[7, "high"] = 105.2
    assert extract_ntd_fractal_signal_specs(
        "BTCUSDT", ind, side="LONG", timeframe="5m", tick_size=0.1
    ) == []
    ind.loc[7, "high"] = 104.2
    ind.loc[6, "high"] = 105.2  # The second right-hand bar crossed before confirmation.
    assert extract_ntd_fractal_signal_specs(
        "BTCUSDT", ind, side="LONG", timeframe="5m", tick_size=0.1
    ) == []


def test_ntd_ao_saucer_is_an_explicit_conditional_entry():
    ind = pd.DataFrame({
        "ao": [1.0, 1.1, 1.0, 1.05],
        # The first Saucer bar may itself be red; only the middle
        # downswing and final upswing colours are required by NTD.
        "ao_green": [False, False, False, True],
        "ao_red": [False, False, True, False],
        "high": [100.0, 101.0, 100.5, 101.0],
        "low": [98.0, 99.0, 98.5, 99.0],
        "close": [99.0, 100.0, 99.0, 100.0],
        "teeth_shifted": [99.0, 99.5, 99.0, 99.5],
    })
    signals = extract_ntd_ao_signal_specs(
        "BTCUSDT", ind, side="LONG", timeframe="5m", tick_size=0.1
    )
    assert len(signals) == 1
    assert signals[0].signal_type == SignalType.AO_SAUCER
    assert signals[0].role == SignalRole.ADD_ON
    assert signals[0].side == "BUY"
    assert math.isclose(signals[0].trigger_price, 101.1)
    assert math.isclose(signals[0].protective_reference, 99.0)


def test_ntd_bearish_ao_saucer_does_not_require_first_bar_red():
    ind = pd.DataFrame({
        "ao": [-1.0, -0.8, -0.9],
        "ao_green": [False, True, False],
        "ao_red": [False, False, True],
        "high": [101.0, 100.5, 100.0],
        "low": [99.0, 98.5, 98.0],
        "close": [100.0, 99.0, 99.0],
    })
    signals = extract_ntd_ao_signal_specs(
        "BTCUSDT", ind, side="SHORT", timeframe="5m", tick_size=0.1
    )
    assert len(signals) == 1
    assert signals[0].signal_type == SignalType.AO_SAUCER
    assert signals[0].side == "SELL"
    assert signals[0].role == SignalRole.ADD_ON
    assert math.isclose(signals[0].trigger_price, 97.9)


def test_ntd_ao_zero_line_cross_is_directional_and_mirrored():
    long_ind = pd.DataFrame({
        "ao": [-0.2, -0.05, 0.1],
        "ao_green": [False, True, True],
        "ao_red": [False, False, False],
        "high": [100.0, 100.5, 101.0],
        "low": [98.0, 98.5, 99.0],
        "close": [99.0, 100.0, 100.0],
    })
    short_ind = pd.DataFrame({
        "ao": [0.2, 0.05, -0.1],
        "ao_green": [False, False, False],
        "ao_red": [False, True, True],
        "high": [102.0, 101.5, 101.0],
        "low": [100.0, 99.5, 99.0],
        "close": [101.0, 100.0, 100.0],
    })
    long_signals = extract_ntd_ao_signal_specs(
        "BTCUSDT", long_ind, side="LONG", timeframe="5m", tick_size=0.1
    )
    short_signals = extract_ntd_ao_signal_specs(
        "BTCUSDT", short_ind, side="SHORT", timeframe="5m", tick_size=0.1
    )
    assert [s.signal_type for s in long_signals] == [SignalType.AO_ZERO_LINE]
    assert [s.signal_type for s in short_signals] == [SignalType.AO_ZERO_LINE]
    assert long_signals[0].role == SignalRole.ADD_ON
    assert short_signals[0].role == SignalRole.ADD_ON
    assert long_signals[0].side == "BUY"
    assert short_signals[0].side == "SELL"


def test_ntd_ao_twin_peaks_requires_second_peak_closer_to_zero():
    ind = pd.DataFrame({
        "ao": [-0.5, -1.0, -0.6, -0.8, -0.4],
        "ao_green": [False, False, True, False, True],
        "ao_red": [False, True, False, True, False],
        "high": [100.0, 99.0, 100.0, 99.5, 101.0],
        "low": [98.0, 97.0, 98.0, 97.5, 99.0],
        "close": [99.0, 98.0, 99.0, 98.5, 100.0],
    })
    signals = extract_ntd_ao_signal_specs(
        "BTCUSDT", ind, side="LONG", timeframe="5m", tick_size=0.1
    )
    assert len(signals) == 1
    assert signals[0].signal_type == SignalType.AO_TWIN_PEAKS



def test_ntd_ac_requires_directional_colour_run_and_prices_the_signal_bar():
    ind = pd.DataFrame({
        "ac": [0.5, 0.4, 0.45, 0.5],
        "high": [100.0, 100.5, 100.8, 101.0],
        "low": [98.0, 98.5, 98.8, 99.0],
        "close": [99.0, 99.5, 100.0, 100.0],
    })
    signals = extract_ntd_ac_signal_specs(
        "BTCUSDT", ind, side="LONG", timeframe="5m", tick_size=0.1
    )
    assert len(signals) == 1
    assert signals[0].signal_type == SignalType.AC_SIGNAL
    assert signals[0].side == "BUY"
    assert math.isclose(signals[0].trigger_price, 101.1)
    assert math.isclose(signals[0].protective_reference, 99.0)


def test_ntd_ac_below_zero_requires_three_green_bars_for_long():
    ind = pd.DataFrame({
        "ac": [-0.5, -0.6, -0.55, -0.5, -0.45],
        "high": [100.0, 99.5, 100.0, 100.5, 101.0],
        "low": [98.0, 97.5, 98.0, 98.5, 99.0],
        "close": [99.0, 98.0, 99.0, 100.0, 100.0],
    })
    signals = extract_ntd_ac_signal_specs(
        "BTCUSDT", ind, side="LONG", timeframe="5m", tick_size=0.1
    )
    assert len(signals) == 1
    assert signals[0].signal_type == SignalType.AC_SIGNAL
    assert signals[0].source_candle_index == 4


def test_ntd_ac_below_zero_short_is_mirrored():
    ind = pd.DataFrame({
        "ac": [-0.5, -0.4, -0.45, -0.5],
        "high": [102.0, 101.5, 101.0, 100.5],
        "low": [100.0, 99.5, 99.0, 98.5],
        "close": [101.0, 100.0, 100.0, 99.0],
    })
    signals = extract_ntd_ac_signal_specs(
        "BTCUSDT", ind, side="SHORT", timeframe="5m", tick_size=0.1
    )
    assert len(signals) == 1
    assert signals[0].side == "SELL"
    assert math.isclose(signals[0].trigger_price, 98.4)



def test_invalid_williams_profile_blocks_scan_before_exchange_discovery(monkeypatch):
    monkeypatch.setenv("WILLIAMS_SIGNAL_PROFILE", "TYPO_PROFILE")

    class Client:
        def exchange_info(self):
            raise AssertionError("invalid profile must block before exchange access")

    scanner = FuturesWilliamsScanner(Client(), interval="5m")
    assert scanner.scan() == []
    assert scanner.last_scan_status["state"] == "BLOCKED"
    assert scanner.last_scan_status["reason"] == "INVALID_WILLIAMS_SIGNAL_PROFILE"



def test_newer_fractal_inside_teeth_does_not_shadow_older_valid_trigger():
    from williams_signals import _latest_confirmed_fractal

    # Two confirmed upper fractals: the newer one is not above current Teeth,
    # while the older one remains untriggered and valid. Preserve its trigger.
    ind = pd.DataFrame({
        "high": [101.0, 102.0, 110.0, 104.0, 105.0, 103.0, 102.0],
        "low":  [99.0, 100.0, 108.0, 101.0, 100.0, 101.0, 100.0],
        "fractal_up": [False, False, True, False, True, False, False],
        "confirmed_up_level": [float("nan"), float("nan"), float("nan"), float("nan"), 110.0, float("nan"), 105.0],
        "teeth_shifted": [103.0, 103.0, 103.0, 104.0, 104.0, 106.0, 106.0],
    })
    result = _latest_confirmed_fractal(
        ind, side="LONG", current_teeth=106.0, current_close=107.0, tick_size=1.0
    )
    assert result is not None
    assert result[0] == 4
    assert result[1] == 2
    assert result[2] == 110.0

    # A later intrabar touch must invalidate the pending stop even if the
    # latest close is again below the trigger.
    ind.loc[5, "high"] = 112.0
    assert _latest_confirmed_fractal(
        ind, side="LONG", current_teeth=106.0, current_close=107.0, tick_size=1.0
    ) is None



def test_default_config_keeps_intraday_h1_and_market_specific_universes():
    futures = TradingConfig.from_env({
        "BINANCE_MARKET": "futures_usdt",
        "INTERVAL": "1h",
    })
    assert futures.execution_timeframe == "1h"
    assert futures.structural_timeframes == ("1d", "4h", "1h", "15m")
    assert futures.symbols == DEFAULT_FUTURES_SYMBOLS
    assert len(futures.symbols) == 15
    assert futures.market == "futures_usdt"
    assert futures.futures_leverage == 2
    assert futures.futures_margin_type == "ISOLATED"
    assert futures.futures_force_one_way is True

    spot = TradingConfig.from_env({"BINANCE_MARKET": "spot"})
    assert spot.symbols == DEFAULT_SYMBOLS
    assert len(spot.symbols) == 5



def test_final_entry_preflight_blocks_expired_or_already_crossed_williams_triggers():
    from types import SimpleNamespace

    intent = SimpleNamespace(signal_id="BTCUSDT:1h:FRACTAL:1000", side="BUY")
    pending = {
        "state": "VALIDATED",
        "signal": {
            "signal_id": intent.signal_id,
            "side": "BUY",
            "trigger_price": 100.0,
            "protective_reference": 97.0,
            "expires_at_ms": 5000,
            "signal_type":"REVERSAL",
            "strategy_profile":"PROFITUNITY_COURSE",
        },
    }
    assert _pending_entry_preflight_reason(pending, intent, 99.9, now_ms=2000) == ""
    assert "already_crossed" in _pending_entry_preflight_reason(
        pending, intent, 100.0, now_ms=2000
    )
    assert _pending_entry_preflight_reason(pending, intent, 96.9, now_ms=2000) == "long_setup_invalidated_before_trigger"
    assert _pending_entry_preflight_reason(pending, intent, 99.9, now_ms=5000) == "pending_signal_expired"
    assert _pending_entry_preflight_reason(pending,intent,float("nan"),now_ms=2000)=="pending_signal_trigger_stop_or_market_price_invalid"
    assert _pending_entry_preflight_reason(pending,intent,float("inf"),now_ms=2000)=="pending_signal_trigger_stop_or_market_price_invalid"

    short_intent = SimpleNamespace(signal_id="ETHUSDT:1h:SUPER_AO:1000", side="SELL")
    short_pending = {
        "state": "VALIDATED",
        "signal": {
            "signal_id": short_intent.signal_id,
            "side": "SELL",
            "trigger_price": 200.0,
            "protective_reference": 203.0,
            "expires_at_ms": 5000,
            "signal_type":"SUPER_AO",
            "strategy_profile":"PROFITUNITY_COURSE",
        },
    }
    assert _pending_entry_preflight_reason(short_pending, short_intent, 200.1, now_ms=2000) == ""
    assert "already_crossed" in _pending_entry_preflight_reason(
        short_pending, short_intent, 199.9, now_ms=2000
    )
    assert _pending_entry_preflight_reason(short_pending, short_intent, 203.1, now_ms=2000) == "short_setup_invalidated_before_trigger"


def test_scanner_reports_all_fifteen_evaluated_symbols_and_both_directions(monkeypatch):
    monkeypatch.setenv("WILLIAMS_SIGNAL_PROFILE", "TC2_THREE_WISE_MEN")
    scanner = FuturesWilliamsScanner(object(), interval="1h")
    symbols = list(DEFAULT_FUTURES_SYMBOLS)
    scanner.universe = lambda limit=15: symbols
    scanner.analyse = lambda symbol: [
        SimpleNamespace(
            symbol=symbol,
            side="LONG",
            signal=SimpleNamespace(signal_bar_time_ms=100),
            score=60.0,
        ),
        SimpleNamespace(
            symbol=symbol,
            side="SHORT",
            signal=SimpleNamespace(signal_bar_time_ms=101),
            score=61.0,
        ),
    ]

    candidates = scanner.scan()

    assert len(scanner.symbols) == 15
    assert scanner.last_scan_status["state"] == "COMPLETE"
    assert scanner.last_scan_status["configured_symbols"] == 15
    assert scanner.last_scan_status["evaluated_symbols"] == 15
    assert {candidate.side for candidate in candidates} == {"LONG", "SHORT"}
    assert candidates[0].score == 61.0
    assert len(candidates) == 30


def test_futures_config_rejects_symbol_universe_drift():
    import pytest

    with pytest.raises(ValueError, match="WILLIAMS_SYMBOLS"):
        TradingConfig.from_env({
            "BINANCE_MARKET": "futures_usdt",
            "WILLIAMS_SYMBOLS": "BTCUSDT,ETHUSDT",
        })

    with pytest.raises(ValueError, match="AUTO_SCAN_SYMBOLS"):
        TradingConfig.from_env({
            "BINANCE_MARKET": "futures_usdt",
            "AUTO_SCAN_SYMBOLS": "BTCUSDT,ETHUSDT",
        })


def test_futures_config_keeps_fixed_fifteen_symbols_even_when_auto_alias_is_used():
    config = TradingConfig.from_env({
        "BINANCE_MARKET": "futures_usdt",
        "WILLIAMS_SYMBOLS": "ALL",
        "AUTO_SCAN_SYMBOLS": "AUTO",
    })
    assert config.symbols == DEFAULT_FUTURES_SYMBOLS
    assert len(config.symbols) == 15


def test_futures_universe_rejects_unapproved_fifteen_symbol_substitution(monkeypatch):
    substituted = [
        "BTCUSDT", "ETHUSDT", "BNBUSDT", "SOLUSDT", "XRPUSDT",
        "DOGEUSDT", "ADAUSDT", "LINKUSDT", "AVAXUSDT", "LTCUSDT",
        "SUIUSDT", "NEARUSDT", "DOTUSDT", "TRXUSDT", "NOTBCHUSDT",
    ]
    monkeypatch.setenv("FUTURES_APPROVED_SYMBOLS", ",".join(substituted))

    class Client:
        def exchange_info(self):
            raise AssertionError("substituted universe must be rejected before exchange lookup")

    scanner = FuturesWilliamsScanner(Client(), interval="1h")
    assert scanner.universe() == []
    assert "canonical fifteen-symbol" in scanner.last_universe_error


def test_futures_boolean_parser_matches_configuration_conventions(monkeypatch):
    from futures_williams_runtime import _env_bool

    for value in ("1", "true", "YES", "on"):
        monkeypatch.setenv("ALLOW_SHORT", value)
        assert _env_bool("ALLOW_SHORT", False) is True
    for value in ("0", "false", "no", "off", ""):
        monkeypatch.setenv("ALLOW_SHORT", value)
        assert _env_bool("ALLOW_SHORT", True) is False


def test_futures_config_enforces_margin_mode_leverage_and_daily_loss_caps():
    config = TradingConfig.from_env({
        "BINANCE_MARKET": "futures_usdt",
        "FUTURES_LEVERAGE": "20",
        "FUTURES_MARGIN_TYPE": "ISOLATED",
        "FUTURES_FORCE_ONE_WAY": "true",
        "MAX_DAILY_LOSS_PCT": "0.20",
    })
    assert config.futures_leverage == 20
    assert config.futures_margin_type == "ISOLATED"
    assert config.futures_force_one_way is True
    assert config.max_daily_loss_pct == 0.03


def test_futures_config_rejects_cross_margin_and_hedge_mode():
    import pytest

    with pytest.raises(ValueError, match="FUTURES_MARGIN_TYPE"):
        TradingConfig.from_env({
            "BINANCE_MARKET": "futures_usdt",
            "FUTURES_MARGIN_TYPE": "CROSSED",
        })
    with pytest.raises(ValueError, match="FUTURES_FORCE_ONE_WAY"):
        TradingConfig.from_env({
            "BINANCE_MARKET": "futures_usdt",
            "FUTURES_FORCE_ONE_WAY": "false",
        })


def test_futures_config_rejects_noncanonical_execution_or_structure_timeframes():
    import pytest

    with pytest.raises(ValueError, match="EXECUTION_TIMEFRAME"):
        TradingConfig.from_env({
            "BINANCE_MARKET": "futures_usdt",
            "EXECUTION_TIMEFRAME": "5m",
        })
    with pytest.raises(ValueError, match="STRUCTURAL_TIMEFRAMES"):
        TradingConfig.from_env({
            "BINANCE_MARKET": "futures_usdt",
            "EXECUTION_TIMEFRAME": "1h",
            "STRUCTURAL_TIMEFRAMES": "4h,1h,15m,5m",
        })


def test_verified_book_editions_are_available_but_unknown_profile_is_blocked():
    assert _signal_profile_entry_block_reason("TC2_THREE_WISE_MEN") == ""
    assert _signal_profile_entry_block_reason("NTD_FIVE_DIMENSIONS") == ""
    assert _signal_profile_entry_block_reason("COURSE_PROFITUNITY") == ""
    assert _signal_profile_entry_block_reason("UNKNOWN_PROFILE").startswith(
        "WILLIAMS_SIGNAL_PROFILE must be one of"
    )


def test_python_protection_proof_requires_explicit_exchange_semantics():
    class Cursor:
        def fetchone(self):
            return {"campaign_id": "C1", "purpose": "PROTECTION", "order_id": "algo:7"}

    class Connection:
        def execute(self, *_args, **_kwargs):
            return Cursor()

    runtime = SimpleNamespace(db=SimpleNamespace(conn=Connection()))
    campaign = SimpleNamespace(
        symbol="BTCUSDT", side="BUY", campaign_id="C1",
        current_stop_price=95.0, position_qty=1.0,
        tags={"protective_order_client_id": "STOP-1", "pending_protection_client_id": ""},
    )
    valid = {
        "symbol": "BTCUSDT", "side": "SELL", "type": "STOP_MARKET", "status": "NEW",
        "clientOrderId": "STOP-1", "orderId": "algo:7", "stopPrice": "95", "positionSide": "BOTH",
        "workingType": "MARK_PRICE", "priceProtect": False,
        "closePosition": True, "reduceOnly": False,
    }
    assert FuturesWilliamsRuntime._protection_matches(runtime, campaign, valid)

    for missing in ("orderId", "positionSide", "workingType", "priceProtect", "closePosition"):
        incomplete = dict(valid)
        incomplete.pop(missing)
        if missing == "closePosition":
            incomplete["reduceOnly"] = True
            incomplete["origQty"] = "1"
        assert not FuturesWilliamsRuntime._protection_matches(runtime, campaign, incomplete), missing

    assert not FuturesWilliamsRuntime._protection_matches(runtime, campaign, dict(valid, orderId="algo:8"))
    wrong_working_type = dict(valid, workingType="CONTRACT_PRICE")
    assert not FuturesWilliamsRuntime._protection_matches(runtime, campaign, wrong_working_type)
    price_protected = dict(valid, priceProtect=True)
    assert not FuturesWilliamsRuntime._protection_matches(runtime, campaign, price_protected)
    string_flags = dict(valid, priceProtect="FALSE", closePosition="TRUE")
    assert FuturesWilliamsRuntime._protection_matches(runtime, campaign, string_flags)

    quantity_stop = dict(valid, closePosition=False, reduceOnly=True, origQty="1")
    assert FuturesWilliamsRuntime._protection_matches(runtime, campaign, quantity_stop)
    missing_close_position = dict(quantity_stop)
    missing_close_position.pop("closePosition")
    assert not FuturesWilliamsRuntime._protection_matches(runtime, campaign, missing_close_position)


def test_futures_scanner_does_not_veto_valid_tc2_candidates_on_high_atr(monkeypatch):
    # Exercise the actual scanner admission path; only data/indicator and
    # source-formation collaborators are stubbed. No exchange mutations.
    import futures_williams_runtime as runtime
    from williams_edition_rules import TC2

    now = 1_800_000_000_000
    hour = 3_600_000
    now = now // hour * hour
    frame = pd.DataFrame({
        "open_time_ms": [now - (501-i)*hour for i in range(501)],
        "open": 100.0, "high": 120.0, "low": 80.0,
        "close": 100.0, "volume": 10.0,
    })
    client = SimpleNamespace(exchange_info=lambda _: {
        "symbols": [{"filters": [{"filterType": "PRICE_FILTER", "tickSize": "0.1"}]}]
    }, time_offset_ms=0)
    scanner = FuturesWilliamsScanner(client, interval="1h")
    monkeypatch.setattr(runtime.time, "time", lambda: now / 1000)
    monkeypatch.setenv("WILLIAMS_SIGNAL_PROFILE", TC2)
    monkeypatch.setenv("ALLOW_LONG", "true")
    monkeypatch.setenv("ALLOW_SHORT", "true")
    monkeypatch.setenv("MAX_ATR_PCT", "0.08")
    monkeypatch.setenv("ATR_PERIOD", "14")
    monkeypatch.setattr(runtime, "fetch_klines", lambda *args, **kwargs: frame.copy())
    monkeypatch.setattr(runtime, "calculate_indicators", lambda frame, config: frame)
    monkeypatch.setattr(scanner.wave_engine, "build_snapshot",
        lambda *args, **kwargs: SimpleNamespace(point_zero_confirmed=False, point_zero_score=0))
    monkeypatch.setattr(scanner, "wave_hierarchy", lambda *args, **kwargs: SimpleNamespace(to_dict=lambda: {}))
    monkeypatch.setattr(scanner, "_spread", lambda _: 0.001)
    monkeypatch.setattr(scanner, "_htf", lambda _: (False, False))
    monkeypatch.setattr(runtime, "observe_edition_signals", lambda *args, **kwargs: ([], []))
    monkeypatch.setattr(runtime, "build_decision_trace", lambda *args, **kwargs: {"books": []})
    monkeypatch.setattr(runtime, "evaluate_direction", lambda **kwargs:
        SimpleNamespace(to_dict=lambda: {"score_adjustment": 0.0}))
    monkeypatch.setattr(runtime, "correction_entry_context", lambda *args, **kwargs: {"allowed": False})
    def spec(side, kind):
        return SignalSpec.new(symbol="BTCUSDT", side=side, signal_type=kind,
            role=SignalRole.ENTRY, timeframe="1h", signal_bar_time_ms=now-hour,
            trigger_price=120.1 if side=="BUY" else 79.9,
            protective_reference=79.9 if side=="BUY" else 120.1)
    long_signals = [spec("BUY", SignalType.REVERSAL)]
    short_signals = [spec("SELL", SignalType.SUPER_AO)]
    monkeypatch.setattr(runtime, "extract_long_signal_specs", lambda *args, **kwargs: long_signals)
    monkeypatch.setattr(runtime, "extract_short_signal_specs", lambda *args, **kwargs: short_signals)
    candidates = scanner.analyse("BTCUSDT")
    assert {candidate.side for candidate in candidates} == {"LONG", "SHORT"}
    assert {candidate.signal.signal_type for candidate in candidates} == {SignalType.REVERSAL, SignalType.SUPER_AO}
    assert all(math.isclose(candidate.atr_pct, 0.40) for candidate in candidates)
    # The legacy environment variable may be absent, tiny or invalid;
    # it cannot affect this Futures scanner's source-valid signal pool.
    for value in ("0.00001", "invalid"):
        monkeypatch.setenv("MAX_ATR_PCT", value)
        assert [c.signal.signal_id for c in scanner.analyse("BTCUSDT")] == [
            c.signal.signal_id for c in candidates]
    # Exercise the actual production scanner with a positive correction
    # classification and then a failed optional observer. The source signal
    # is still visible; no CORRECTION execution mode is assigned to TC2.
    monkeypatch.setattr(runtime,"correction_entry_context",lambda *a,**kw:
        {"allowed":True,"parent_scenario_id":"test-parent"})
    qualified=scanner.analyse("BTCUSDT")
    assert len(qualified)==2
    assert all(c.trade_mode=="TREND" and c.correction_context["observation_only"]
               and c.correction_context["allowed"] for c in qualified)
    def unavailable(*a,**kw):
        raise RuntimeError("observer unavailable")
    monkeypatch.setattr(scanner,"wave_hierarchy",unavailable)
    monkeypatch.setattr(scanner,"_htf",unavailable)
    monkeypatch.setattr(scanner.wave_engine,"build_snapshot",unavailable)
    monkeypatch.setattr(runtime,"correction_entry_context",unavailable)
    monkeypatch.setattr(runtime,"build_decision_trace",unavailable)
    monkeypatch.setattr(runtime,"evaluate_direction",unavailable)
    monkeypatch.setenv("REQUIRE_POINT_ZERO_FOR_WM1","true")
    def actual_wm1_argument(*a,**kw):
        assert kw["require_point_zero_for_reversal"] is False
        return long_signals
    monkeypatch.setattr(runtime,"extract_long_signal_specs",actual_wm1_argument)
    qualified=scanner.analyse("BTCUSDT")
    assert len(qualified)==2 and all(c.trade_mode=="TREND" for c in qualified)
    assert all(c.correction_context["reason"]=="ANALYSIS_FAILED" for c in qualified)
    errors=scanner.decision_traces["BTCUSDT"]["observer_errors"]
    assert {"wave_snapshot","wave_hierarchy","higher_timeframe","decision_trace",
            "directional_context_LONG","directional_context_SHORT"} <= errors.keys()
    # Optional observers may fail, but bad H1 itself never becomes tradable.
    frame.loc[10,"high"]=float("nan")
    assert scanner.analyse("BTCUSDT")==[]
    assert scanner.last_signal_profile_error=="H1_OHLC_UNVERIFIED"


def test_tc2_initial_selection_is_chronological_and_direction_symmetric():
    from futures_williams_runtime import _select_tc2_initial_candidate
    from williams_edition_rules import TC2, NTD
    def candidate(side, when, score, ident, source=TC2, role=SignalRole.ENTRY):
        return SimpleNamespace(side=side, score=score,
            signal=SimpleNamespace(signal_bar_time_ms=when, signal_id=ident,
                                   role=role, strategy_profile=source))
    for side, other in [("LONG", "SHORT"), ("SHORT", "LONG")]:
        older = candidate(side, 10, 10.0, "old")
        newer = candidate(other, 20, 100.0, "new")
        observer = candidate(other, 1, 100.0, "observer", NTD)
        addon = candidate(other, 1, 100.0, "addition", role=SignalRole.ADD_ON)
        assert _select_tc2_initial_candidate([newer, observer, addon, older]) == (older, "")
        assert _select_tc2_initial_candidate([older, addon, observer, newer]) == (older, "")
        exact = candidate(other, 10, 10.0, "equal")
        assert _select_tc2_initial_candidate([older, exact])[0] is None
        assert _select_tc2_initial_candidate([exact, older])[0] is None
        better = candidate(other, 10, 20.0, "better")
        assert _select_tc2_initial_candidate([older, better]) == (better, "")
        assert _select_tc2_initial_candidate([better, older]) == (better, "")


def test_tc2_legacy_correction_cannot_veto_final_entry_preflight(monkeypatch):
    import pytest
    import futures_williams_runtime as module
    from entry_time_policy import EntryTimePolicy
    from williams_edition_rules import TC2
    now = 1_800_000_000_000 // 3_600_000 * 3_600_000
    monkeypatch.setattr(module.time,"time",lambda:now/1000)
    monkeypatch.setenv("WILLIAMS_SIGNAL_PROFILE",TC2)
    def unexpected(*a,**kw):
        pytest.fail("TC2 correction observer was used at the exchange mutation door")
    runtime=object.__new__(FuturesWilliamsRuntime)
    runtime.config=SimpleNamespace(allow_long=True,allow_short=True,entry_time_policy=EntryTimePolicy())
    runtime.scanner=SimpleNamespace(wave_hierarchy=unexpected)
    runtime.client=SimpleNamespace(time_offset_ms=0,ticker_price=lambda _: {"price":"100"})
    runtime._position=lambda _: {"positionAmt":"0"}
    runtime._signed_position_qty=lambda p: float(p["positionAmt"])
    for side,trigger,stop in [("BUY",110.0,90.0),("SELL",90.0,110.0)]:
        for family in (SignalType.REVERSAL,SignalType.SUPER_AO,SignalType.FRACTAL):
            signal=SignalSpec.new(symbol="BTCUSDT",side=side,signal_type=family,role=SignalRole.ENTRY,
                timeframe="1h",signal_bar_time_ms=now-3_600_000,trigger_price=trigger,
                protective_reference=stop,expires_at_ms=0 if family==SignalType.FRACTAL else now+3_600_000,
                setup_context={"h1_closed_at_ms":now})
            campaign=SimpleNamespace(symbol="BTCUSDT",side=side,state=CampaignState.ENTRY_PENDING,
                tags={"strategy_profile":TC2,"trade_mode":"CORRECTION","correction_context":{},
                      "pending_signal":{"state":"VALIDATED","signal":signal.to_dict()}})
            runtime.engine=SimpleNamespace(load_campaign=lambda _:campaign)
            intent=SimpleNamespace(campaign_id="owner",symbol="BTCUSDT",side=side,
                purpose="CAMPAIGN_ENTRY",order_type="STOP_MARKET",signal_id=signal.signal_id)
            runtime._futures_pre_submit_checks(intent)
            runtime._position=lambda _: {"positionAmt":"0.01"}
            with pytest.raises(RuntimeError,match="already exists"):
                runtime._futures_pre_submit_checks(intent)
            runtime._position=lambda _: {"positionAmt":"0"}


def test_tc2_wm2_old_trigger_cannot_be_resurrected_after_structural_invalidation():
    # The third AO bar remains at index 3 even when later AO bars turn
    # the other colour. A later closed bar touches the invalidation, not
    # the entry. A subsequent recovery cannot revive the old setup.
    frame = pd.DataFrame({
        "open_time_ms": [1795701600000+i*3600000 for i in range(10)],
        "open": [100.0]*10, "high": [101.0,101.0,101.0,110.0]+[105.0]*6,
        "low": [99.0,99.0,99.0,90.0]+[95.0]*6, "close": [100.0]*10,
        "ao": [0.,1.,2.,3.,2.,2.,2.,2.,2.,2.],
        "ao_green_streak": [0,1,2,3,0,0,0,0,0,0],
        "ao_red_streak": [0,0,0,0,1,0,0,0,0,0],
    })
    for short in (False, True):
        bars = frame.copy()
        if short:
            bars["high"],bars["low"] = 220-frame["low"],220-frame["high"]
            bars["open"],bars["close"],bars["ao"] = 220-frame["open"],220-frame["close"],-frame["ao"]
            bars["ao_green_streak"],bars["ao_red_streak"] = frame["ao_red_streak"],frame["ao_green_streak"]
        extractor = extract_short_signal_specs if short else extract_long_signal_specs
        def wm2(data):
            return [s for s in extractor("BTCUSDT",data,timeframe="1h",tick_size=.1)
                    if s.signal_type == SignalType.SUPER_AO]
        candidates=wm2(bars)
        assert len(candidates)==1
        assert candidates[0].source_candle_index==3
        assert wm2(bars.iloc[:4])
        invalid=bars.copy()
        invalid.loc[5,"high" if short else "low"] = candidates[0].protective_reference
        assert not wm2(invalid)
        consumed=bars.copy()
        consumed.loc[5,"low" if short else "high"] = candidates[0].trigger_price
        assert not wm2(consumed)
        missing=bars.copy()
        missing.loc[5,"high" if short else "low"] = float("nan")
        assert not wm2(missing)


def test_tc2_wm1_price_bar_lifecycle_uses_same_structural_invalidation(monkeypatch):
    import williams_signals as signals
    monkeypatch.setattr(signals,"_latest_reversal",lambda *a,**kw:(0,110.,90.) if kw["side"]=="LONG" else (0,90.,110.))
    monkeypatch.setattr(signals,"_angulation",lambda *a,**kw:(1.,True))
    for short in (False,True):
        bars=pd.DataFrame({"open_time_ms":[1795701600000+i*3600000 for i in range(3)],
            "open":[100.]*3,"high":[110.,105.,105.],"low":[90.,95.,95.],"close":[100.]*3})
        extractor=extract_short_signal_specs if short else extract_long_signal_specs
        def wm1(data):
            return [s for s in extractor("BTCUSDT",data,timeframe="1h",tick_size=.1)
                    if s.signal_type==SignalType.REVERSAL]
        candidate=wm1(bars)
        assert len(candidate)==1
        bars.loc[1,"high" if short else "low"]=candidate[0].protective_reference
        assert not wm1(bars)


def test_r49_canonical_alligator_raw_history_limit_keeps_500_closed_bars():
    assert canonical_alligator_raw_history_limit("220") == 501
    assert canonical_alligator_raw_history_limit("500") == 501
    assert canonical_alligator_raw_history_limit("750") == 750
    assert canonical_alligator_raw_history_limit("1500") == 1000
    assert canonical_alligator_raw_history_limit("not-a-number") == 501


def test_r51_same_direction_pending_stop_head_is_not_formation_order():
    from futures_williams_runtime import _tc2_pending_direction_head
    from williams_edition_rules import TC2
    from itertools import permutations
    for side in ("BUY","SELL"):
        levels = (120,110,130) if side == "BUY" else (80,90,70)
        rows = [SimpleNamespace(side=side, trigger_price=level, signal_id=family,
            signal_bar_time_ms=i+1, role=SignalRole.ENTRY, strategy_profile=TC2,
            execution_semantics="STOP_ENTRY")
            for i,(family,level) in enumerate(zip(("WM1","WM2","WM3"),levels))]
        for ordering in permutations(rows):
            assert _tc2_pending_direction_head(ordering).signal_id == "WM2"
        rows[1].role=SignalRole.ADD_ON
        assert _tc2_pending_direction_head(rows).signal_id == "WM1"
        rows[1].role=SignalRole.ENTRY
        rows[1].side="SELL" if side=="BUY" else "BUY"
        assert _tc2_pending_direction_head(rows) is None
