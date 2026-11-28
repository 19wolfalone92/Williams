import math

import pandas as pd
import pytest

from campaign_model import SignalRole, SignalSpec, SignalType
from williams_paper_replay import PaperReplayConfig, run_williams_paper_replay


def signal(side="BUY", *, trigger=101.0, stop=98.0, ts=0, symbol="BTCUSDT"):
    return SignalSpec.new(
        symbol=symbol,
        side=side,
        signal_type=SignalType.FRACTAL,
        role=SignalRole.ENTRY,
        timeframe="1h",
        signal_bar_time_ms=ts,
        trigger_price=trigger,
        protective_reference=stop,
    )


def candles(rows):
    return pd.DataFrame(
        rows, columns=["open", "high", "low", "close"],
        index=pd.date_range("2026-01-01", periods=len(rows), freq="h", tz="UTC"),
    )


@pytest.mark.parametrize("short",[False,True])
@pytest.mark.parametrize("crossed",[False,True])
def test_opposite_formation_must_trigger_on_a_later_bar_under_the_owned_source(short,crossed):
    from dataclasses import replace
    frame=candles([(100,100.5,99.5,100),(100.2,101.5,100.1,101.2),
        (101.2,102.5,101,102),(102,104,101.8,103.5),
        (103.5,105,100.6 if crossed else 101.9,101 if crossed else 104.8)])
    if short:
        frame=pd.DataFrame({"open":220-frame.open,"high":220-frame.low,
                            "low":220-frame.high,"close":220-frame.close},index=frame.index)
    initial=signal("SELL" if short else "BUY",trigger=119 if short else 101,stop=122 if short else 98)
    opposite=signal("BUY" if short else "SELL",trigger=118.25 if short else 101.75,stop=110,ts=2)
    _,trades,_=run_williams_paper_replay(frame,{0:[initial],2:[opposite]})
    assert len(trades)==1
    assert trades.iloc[0].exit_reason==("OPPOSITE_WILLIAMS_LEVEL_TRIGGERED" if crossed else "END_OF_DATA")
    assert trades.iloc[0].exit_time==frame.index[-1]
    other=replace(opposite,strategy_profile="NTD_FIVE_DIMENSIONS")
    _,trades,_=run_williams_paper_replay(frame,{0:[initial],2:[other]})
    assert trades.iloc[0].exit_reason=="END_OF_DATA"



@pytest.mark.parametrize("short",[False,True])
@pytest.mark.parametrize("unfavorable_gap",[False,True])
def test_tc2_opposite_signal_never_forces_a_discretionary_loss(short,unfavorable_gap):
    # The trade's structural STOP remains active. A counter-WM trigger can
    # justify a voluntary close only if post-fill profit exceeds project costs.
    frame=candles([(100,100.5,99.5,100),(100.2,101.5,100.1,101.2),
        (101.2,102.5,101,102),(102,104,101.8,103.5),
        ((100.3 if unfavorable_gap else 103.5),104.0,
         (100.0 if unfavorable_gap else 100.6),101.0)])
    if short:
        frame=pd.DataFrame({"open":220-frame.open,"high":220-frame.low,
                            "low":220-frame.high,"close":220-frame.close},index=frame.index)
    initial=signal("SELL" if short else "BUY",trigger=119 if short else 101,
                   stop=122 if short else 98)
    opposite=signal("BUY" if short else "SELL",
                    trigger=(118.4 if unfavorable_gap else 119.3) if short
                            else (101.6 if unfavorable_gap else 100.7),
                    stop=110,ts=2)
    _,trades,metrics=run_williams_paper_replay(frame,{0:[initial],2:[opposite]})
    assert len(trades)==1
    assert trades.iloc[0].exit_reason=="END_OF_DATA"
    assert metrics["opposite_exits_blocked_by_profit_reserve"]==1


@pytest.mark.parametrize("short",[False,True])
def test_opposite_profit_gate_requires_real_net_after_high_costs(short):
    frame=candles([(100,100.5,99.5,100),(100.2,101.5,100.1,101.2),
        (101.2,102.5,101,102),(102,104,101.8,103.5),
        (103.5,104.0,100.6,101.0)])
    if short:
        frame=pd.DataFrame({"open":220-frame.open,"high":220-frame.low,
                            "low":220-frame.high,"close":220-frame.close},index=frame.index)
    initial=signal("SELL" if short else "BUY",trigger=119 if short else 101,
                   stop=122 if short else 98)
    opposite=signal("BUY" if short else "SELL",trigger=118.4 if short else 101.6,
                    stop=110,ts=2)
    _,trades,metrics=run_williams_paper_replay(frame,{0:[initial],2:[opposite]},
        PaperReplayConfig(fee_rate_per_side=.02))
    assert trades.iloc[0].exit_reason=="END_OF_DATA"
    assert metrics["opposite_exits_blocked_by_profit_reserve"]==1


def test_h1_replay_rejects_nonfinite_ohlc_and_missing_time_periods():
    frame=candles([(100,101,99,100),(100,102,99,101),(101,102,100,101)])
    bad=frame.astype(float).copy()
    bad.loc[bad.index[1],"high"]=float("inf")
    with pytest.raises(ValueError,match="invalid OHLC"):
        run_williams_paper_replay(bad,{})
    with pytest.raises(ValueError,match="continuous ordered"):
        run_williams_paper_replay(frame.drop(frame.index[1]),{})
    with pytest.raises(ValueError,match="continuous ordered"):
        run_williams_paper_replay(frame.iloc[::-1],{})


def test_expiring_wm1_pending_stop_cannot_fill_after_its_lifetime():
    frame=candles([(100,100.5,99.5,100),(100,100.5,99.5,100),
        (100,100.5,99.5,100),(100,102,99.5,101)])
    from dataclasses import replace
    # Valid signal known on bar 0 close, but expired at bar 3 OPEN.
    expiry=int(frame.index[3].timestamp()*1000)
    s=replace(signal(trigger=101,stop=98,ts=int(frame.index[0].timestamp()*1000)),
              expires_at_ms=expiry)
    _,trades,metrics=run_williams_paper_replay(frame,{0:[s]})
    assert trades.empty
    assert metrics["expired_pending_entries"]==1

def test_long_paper_campaign_uses_conditional_entry_structural_stop_and_real_costs():
    frame = candles([
        (100.0, 100.5, 99.5, 100.0),
        (100.2, 101.5, 100.1, 101.2),
        (101.2, 102.5, 100.5, 102.0),
        (102.0, 104.0, 101.8, 103.5),
        (103.5, 105.0, 103.0, 104.8),
    ])
    cfg = PaperReplayConfig(
        starting_equity_usdt=5000.0, risk_pct_per_entry=0.002,
        fee_rate_per_side=0.001, slippage_rate_per_side=0.001,
        leverage=2.0, tick_size=0.1, trailing_lookback_bars=5,
    )
    equity, trades, metrics = run_williams_paper_replay(
        frame, {0: [signal("BUY", trigger=101.0, stop=98.0, ts=int(frame.index[0].timestamp() * 1000))]}, cfg
    )
    assert len(trades) == 1
    trade = trades.iloc[0]
    assert trade.direction == "LONG"
    assert trade.entry_price > trade.trigger_price  # adverse buy-side slippage
    assert trade.net_pnl_usdt < trade.gross_pnl_usdt
    assert trade.fees_usdt > 0
    assert trade.initial_risk_usdt <= 5000.0 * 0.002 + 1e-7
    assert trade.exit_reason == "END_OF_DATA"
    assert metrics["trades"] == 1
    assert math.isfinite(float(equity.equity_usdt.iloc[-1]))


def test_short_paper_campaign_accounts_for_short_direction_and_exit_slippage():
    frame = candles([
        (100.0, 100.5, 99.5, 100.0),
        (99.8, 99.9, 98.5, 99.0),
        (99.0, 100.0, 97.0, 98.0),
        (98.0, 98.5, 96.5, 97.2),
        (97.2, 97.5, 94.5, 95.0),
    ])
    cfg = PaperReplayConfig(
        starting_equity_usdt=5000.0, risk_pct_per_entry=0.002,
        fee_rate_per_side=0.0004, slippage_rate_per_side=0.0005,
        tick_size=0.1, trailing_lookback_bars=5,
    )
    _, trades, metrics = run_williams_paper_replay(
        frame, {0: [signal("SELL", trigger=99.0, stop=102.0, ts=int(frame.index[0].timestamp() * 1000))]}, cfg
    )
    assert len(trades) == 1
    trade = trades.iloc[0]
    assert trade.direction == "SHORT"
    assert trade.entry_price < trade.trigger_price
    assert trade.exit_price < trade.entry_price
    assert trade.net_pnl_usdt > 0
    assert trade.r_multiple > 0
    assert metrics["wins"] == 1


def test_intrabar_entry_and_stop_collision_is_conservatively_stop_first():
    frame = candles([
        (100.0, 100.5, 99.5, 100.0),
        (100.0, 102.0, 97.5, 100.5),
    ])
    _, trades, _ = run_williams_paper_replay(
        frame, {0: [signal("BUY", trigger=101.0, stop=99.0, ts=1)]},
        PaperReplayConfig(tick_size=0.1, fee_rate_per_side=0.0, slippage_rate_per_side=0.001),
    )
    assert len(trades) == 1
    assert trades.iloc[0].exit_reason == "SAME_BAR_STOP_FIRST"
    assert trades.iloc[0].net_pnl_usdt < 0


def test_no_signal_means_flat_no_trades_and_wrong_side_stop_is_rejected():
    frame = candles([(100, 101, 99, 100), (100, 102, 99, 101), (101, 102, 100, 101)])
    _, no_trades, metrics = run_williams_paper_replay(frame, {})
    _, invalid_trades, _ = run_williams_paper_replay(
        frame, {0: [signal("BUY", trigger=101.0, stop=102.0, ts=1)]}
    )
    assert no_trades.empty
    assert invalid_trades.empty
    assert metrics["ending_equity_usdt"] == metrics["starting_equity_usdt"]


def test_paper_replay_rejects_risk_above_entry_cap_and_bad_candles():
    with pytest.raises(ValueError, match="0.25%"):
        run_williams_paper_replay(
            candles([(100, 101, 99, 100)]), {},
            PaperReplayConfig(risk_pct_per_entry=0.003),
        )
    with pytest.raises(ValueError, match="invalid OHLC"):
        run_williams_paper_replay(candles([(100, 99, 101, 100)]), {})

@pytest.mark.parametrize("short",[False,True])
def test_future_dated_wise_man_cannot_trade_on_past_closed_h1(short):
    from dataclasses import replace
    frame=candles([(100,100.5,99.5,100),(100,101.5,98.5,100.5),
        (100.5,105,97.0,101.0),(101,106,97.0,102.0)])
    if short:
        frame=pd.DataFrame({"open":220-frame.open,"high":220-frame.low,
            "low":220-frame.high,"close":220-frame.close},index=frame.index)
    side="SELL" if short else "BUY"
    future=signal(side,trigger=119 if short else 101,
        stop=122 if short else 98,ts=int(frame.index[3].timestamp()*1000))
    _,unearned,_=run_williams_paper_replay(frame,{0:[future]})
    assert unearned.empty
    genuine=replace(future,signal_bar_time_ms=int(frame.index[0].timestamp()*1000))
    _,actual,_=run_williams_paper_replay(frame,{0:[genuine]})
    assert len(actual)==1
    assert actual.iloc[0].entry_time>=frame.index[1]


def test_integrated_recorded_first_trigger_36(tmp_path):
    import csv
    import sqlite3
    from pathlib import Path
    from williams_replay_events import ReplayEvent, ReplayEventJournal
    with Path(__file__).with_name("first-trigger-36-synthetic-cases.csv").open() as f:
        cases = list(csv.DictReader(f))
    assert len(cases) == 36
    families = {"WM1": SignalType.REVERSAL, "WM2": SignalType.SUPER_AO, "WM3": SignalType.FRACTAL}
    frame = candles([(100,100.5,99.5,100), (100,100.5,99.5,100), (100,102,98,100)])
    conn = sqlite3.connect(tmp_path/"events.sqlite")
    journal = ReplayEventJournal(conn)
    try:
        for index, case in enumerate(cases):
            signals = {}
            events = []
            def emit(side, kind, family=""):
                n = len(events)+1
                events.append(ReplayEvent(str(n), n, signals[side].signal_id, kind,
                                          side if kind=="FORMED" else "", family))
            formation = case["formation_first"]
            order = (formation, "SHORT" if formation=="LONG" else "LONG")
            for bar, side in enumerate(order):
                wm = case["long_wm"] if side=="LONG" else case["short_wm"]
                signals[side] = SignalSpec.new(symbol="BTCUSDT", side="BUY" if side=="LONG" else "SELL",
                    signal_type=families[wm], role=SignalRole.ENTRY, timeframe="1h",
                    signal_bar_time_ms=int(frame.index[bar].timestamp()*1000),
                    trigger_price=101 if side=="LONG" else 99,
                    protective_reference=95 if side=="LONG" else 105)
                emit(side,"FORMED",wm)
                for kind in ("CONFIRMED","ADMITTED","ARMED"): emit(side,kind)
            first = case["trigger_first"]
            emit(first,"TRIGGER_CONFIRMED")
            emit("SHORT" if first=="LONG" else "LONG","TRIGGER_CONFIRMED")
            stream = str(index)
            journal.append(stream, reversed(events))
            _, trades, metrics = run_williams_paper_replay(frame, {0:[signals[order[0]]],1:[signals[order[1]]]},
                recorded_entry_prefixes={2:(journal,stream,10)})
            assert len(trades)==1
            assert trades.iloc[0].direction==case["reference"]
            assert metrics["recorded_entry_triggers"]==1
            assert metrics["entry_arbitration_complete"]
    finally:
        conn.close()


def test_ohlc_opposite_order_is_ambiguous_without_recorded_prefix():
    frame = candles([(100,100.5,99.5,100),(100,102,98,100)])
    _, trades, metrics = run_williams_paper_replay(frame,{0:[
        signal("BUY",trigger=101,stop=95), signal("SELL",trigger=99,stop=105)]})
    assert trades.empty
    assert metrics["ambiguous_entry_bars"]==1
    assert not metrics["entry_arbitration_complete"]


@pytest.mark.parametrize("side",["BUY","SELL"])
def test_same_side_first_passage_is_nearest_not_extractor_order(side):
    from dataclasses import replace
    frame = candles([(100,100.5,99.5,100),(100,104,96,100)])
    buy=side=="BUY"
    near=signal(side,trigger=101 if buy else 99,stop=95 if buy else 105)
    far=replace(signal(side,trigger=103 if buy else 97,stop=95 if buy else 105),
                signal_id="far",signal_type=SignalType.REVERSAL)
    _, trades, metrics = run_williams_paper_replay(frame,{0:[far,near]})
    assert len(trades)==1 and trades.iloc[0].signal_id==near.signal_id
    assert metrics["entry_arbitration_complete"]


def test_gap_across_two_levels_does_not_invent_first_passage():
    from dataclasses import replace
    frame = candles([(100,100.5,99.5,100),(104,105,103,104)])
    near=signal("BUY",trigger=101,stop=95)
    far=replace(signal("BUY",trigger=103,stop=95),signal_id="far",signal_type=SignalType.REVERSAL)
    _, trades, metrics = run_williams_paper_replay(frame,{0:[far,near]})
    assert trades.empty and metrics["ambiguous_entry_bars"]==1
