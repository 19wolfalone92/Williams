"""Unified-account, causal TC2 USD-M Futures portfolio replay.

This is a research simulator. It reuses the production H1 signal extractors,
TC2 stop policy, reverse-pyramid contract, and Model B arithmetic. Exchange
fills, historical contract filters and Android parity remain explicitly
unverified where the archived OHLC data cannot prove them.
"""
from __future__ import annotations

from collections import defaultdict
from decimal import Decimal, ROUND_CEILING, ROUND_FLOOR, localcontext
from hashlib import sha256
import json
import math
from typing import Any

import numpy as np

from campaign_engine import CampaignEngine
from campaign_model import SignalRole, SignalType
from daily_risk_accounting import calculate_daily_risk_model_b
from williams_edition_rules import TC2
from williams_execution_policy import tc2_opposite_exit_profit_blocker
from williams_exit_policy import plan_williams_stop, tc2_exact_structural_stop
from williams_tc2_pyramid import (
    POLICY as TC2_PYRAMID_POLICY,
    cap_book_tranche,
    initial_unit_risk_pct,
    next_tranche as tc2_next_tranche,
)
from williams_wave_hierarchy import wave_bars_from_dataframe
from williams_scenario_lifecycle import ScenarioSignal, assess_scenario_opposition

DAY_MS = 86_400_000
H1_MS = 3_600_000
M5_MS = 300_000
RISK_COST_ALLOWANCE = 0.0035  # 2 x 0.10% fee reserve + 0.15% slippage reserve
MAX_TOTAL_RISK_PCT = 0.006
CAMPAIGN_RISK_CAP_PCT = 0.006
PER_ENTRY_RISK_CAP_PCT = 0.0025
INITIAL_ENTRY_RISK_CAP_PCT = 0.002
MAX_CAMPAIGNS = 10
MAX_MARGIN_FRACTION = 0.50
PER_ORDER_MARGIN_FRACTION = 0.25
DEFAULT_LEVERAGE = 2


def _canonical(value: Any) -> str:
    return json.dumps(value, sort_keys=True, separators=(",", ":"), default=str)


def _sign(side: str) -> int:
    if side == "BUY":
        return 1
    if side == "SELL":
        return -1
    raise ValueError(f"unsupported side: {side}")


def _floor_qty(value: float, step: Decimal) -> Decimal:
    if not math.isfinite(value) or value <= 0 or step <= 0:
        return Decimal(0)
    raw = Decimal(str(value))
    return (raw / step).to_integral_value(rounding=ROUND_FLOOR) * step


def _round_price(value: float, tick: Decimal, *, side: str, purpose: str) -> float:
    if not math.isfinite(value) or value <= 0 or tick <= 0:
        raise ValueError("invalid price/tick")
    # Adverse rounding: buy fills round up; sell fills round down.
    round_up = (purpose == "ENTRY" and side == "BUY") or (purpose == "EXIT" and side == "SELL")
    mode = ROUND_CEILING if round_up else ROUND_FLOOR
    q = Decimal(str(value)) / tick
    return float(q.to_integral_value(rounding=mode) * tick)


def entry_fill_price(open_price: float, trigger: float, side: str, slippage: float, tick: Decimal) -> float:
    raw = max(open_price, trigger) if side == "BUY" else min(open_price, trigger)
    adjusted = raw * (1.0 + slippage if side == "BUY" else 1.0 - slippage)
    return _round_price(adjusted, tick, side=side, purpose="ENTRY")


def exit_fill_price(raw_price: float, side: str, slippage: float, tick: Decimal) -> float:
    adjusted = raw_price * (1.0 - slippage if side == "BUY" else 1.0 + slippage)
    return _round_price(adjusted, tick, side=side, purpose="EXIT")


def stop_triggered(side: str, stop: float, mark_open: float, mark_high: float, mark_low: float) -> bool:
    if side == "BUY":
        return mark_open <= stop or mark_low <= stop
    return mark_open >= stop or mark_high >= stop


def stop_fill_raw(side: str, contract_open: float, contract_high: float,
                  contract_low: float, contract_close: float, mark_open: float, stop: float) -> float:
    """Worst observable contract OHLC price after a Mark Price stop trigger."""
    if side == "BUY":
        return contract_open if mark_open <= stop else min(contract_low, contract_close)
    return contract_open if mark_open >= stop else max(contract_high, contract_close)


def pending_initial_path(side: str, trigger: float, invalidation: float,
                         open_price: float, high: float, low: float,
                         *, policy: str = "ENTRY_FIRST") -> str:
    """A bounded causal OHLC scenario, not a reconstruction of actual trades.

    Opening gaps establish the first observable event. If both levels are
    subsequently touched, either order is possible. The conservative scenario
    retains the potential fill; the alternative cancels first. Cancellation at
    an observed opening invalidation assumes an immediately effective cancel.
    """
    if side not in ("BUY", "SELL") or policy not in ("ENTRY_FIRST", "INVALIDATION_FIRST"):
        raise ValueError("invalid entry path side/policy")
    if not all(math.isfinite(x) and x > 0 for x in (trigger, invalidation, open_price, high, low)):
        raise ValueError("invalid entry path prices")
    if not low <= open_price <= high or (side == "BUY" and invalidation >= trigger) or (
            side == "SELL" and invalidation <= trigger):
        raise ValueError("invalid entry path geometry")
    if side == "BUY":
        at_entry, at_invalid = open_price >= trigger, open_price <= invalidation
        hit, invalid = high >= trigger, low <= invalidation
    else:
        at_entry, at_invalid = open_price <= trigger, open_price >= invalidation
        hit, invalid = low <= trigger, high >= invalidation
    if at_entry:
        return "FILL_AT_OPEN"
    if at_invalid:
        return "INVALIDATE_AT_OPEN"
    if hit and invalid:
        return "AMBIGUOUS_FILL_FIRST" if policy == "ENTRY_FIRST" else "AMBIGUOUS_INVALIDATE_FIRST"
    if hit:
        return "FILL"
    if invalid:
        return "INVALIDATE"
    return "WAIT"


def active_campaign_slot_count(opened_symbols, pending_initial_symbols) -> int:
    """A pending initial order reserves one slot; a pending add-on does not."""
    return len({str(x).strip().upper() for x in opened_symbols if str(x).strip()} |
               {str(x).strip().upper() for x in pending_initial_symbols if str(x).strip()})


def _signal_type(signal) -> str:
    return str(getattr(getattr(signal, "signal_type", None), "value", getattr(signal, "signal_type", "")))


def _signal_role(signal) -> str:
    return str(getattr(getattr(signal, "role", None), "value", getattr(signal, "role", "")))


def proven_reanchor_pivot(signal):
    """Use the actual structural centre, never confirmation minus two bars."""
    at = signal.signal_bar_time_ms
    if type(at) is not int or at <= 0:
        return None
    if _signal_type(signal) != SignalType.FRACTAL.value:
        return at
    center = (getattr(signal, "setup_context", {}) or {}).get("fractal_center_time_ms")
    if type(center) is not int or center <= 0 or at-center < 2*H1_MS or (at-center) % H1_MS:
        return None
    return center


def reanchor_candidate_key(old, new, known_at, now, tick):
    """Read-only eligibility and ranking, aligned to confirmedBetterFractal.

    This is not a cancellation or admission. Exchange/portfolio state gates
    still apply after selecting an eligible source. Unknown proof is not a
    reason to discard the existing pending order.
    """
    old_pivot, new_pivot = proven_reanchor_pivot(old), proven_reanchor_pivot(new)
    if old_pivot is None or new_pivot is None:
        return None
    if (_signal_type(old) not in {SignalType.REVERSAL.value, SignalType.SUPER_AO.value, SignalType.FRACTAL.value}
            or _signal_type(new) != SignalType.FRACTAL.value
            or old.symbol != new.symbol or old.side != new.side or old.side not in {"BUY", "SELL"}
            or old.strategy_profile != TC2 or new.strategy_profile != TC2
            or _signal_role(new) != SignalRole.ENTRY.value
            or new.execution_semantics != "STOP_ENTRY"
            or not new.signal_id or old.signal_id == new.signal_id
            or new.signal_bar_time_ms <= old.signal_bar_time_ms or new_pivot <= old_pivot
            or type(known_at) is not int or type(now) is not int
            or not new.signal_bar_time_ms + H1_MS <= known_at <= now):
        return None
    old_price, price, stop = old.trigger_price, new.trigger_price, new.protective_reference
    if not all(math.isfinite(x) and x > 0 for x in (old_price, price, stop, tick)):
        return None
    if old.side == "BUY":
        if not (price < old_price-tick/2 and stop < price):
            return None
    elif not (price > old_price+tick/2 and stop > price):
        return None
    return new_pivot, new.signal_bar_time_ms


def _signal_record(symbol: str, signal, known_at_ms: int, context: dict) -> dict:
    signal_type = _signal_type(signal)
    signal_time = int(signal.signal_bar_time_ms)
    is_fractal = signal_type == SignalType.FRACTAL.value
    return {
        "symbol": symbol,
        "signal_id": str(signal.signal_id),
        "known_at_ms": int(known_at_ms),
        "signal_bar_time_ms": signal_time,
        "direction": "LONG" if signal.side == "BUY" else "SHORT",
        "side": signal.side,
        "signal_type": signal_type,
        "role": _signal_role(signal),
        "strategy_profile": str(signal.strategy_profile),
        "timeframe": str(signal.timeframe),
        "execution_semantics": str(signal.execution_semantics),
        "trigger_price": float(signal.trigger_price),
        "protective_reference": float(signal.protective_reference),
        "invalidation_price": float(getattr(signal, "invalidation_price", 0.0) or 0.0),
        "expires_at_ms": int(getattr(signal, "expires_at_ms", 0) or 0),
        "signal_reason": str(getattr(signal, "reason", "")),
        "setup_context": _canonical(getattr(signal, "setup_context", {}) or {}),
        # Do not infer the center from confirmation minus two bars: TC2
        # permits equal-extreme extended formations. Observation is not confirmation.
        "fractal_center_time_ms": (getattr(signal, "setup_context", {}) or {}).get("fractal_center_time_ms") if is_fractal else None,
        "fractal_confirmation_time_ms": signal_time + H1_MS if is_fractal else None,
        "fractal_first_observed_at_ms": int(known_at_ms) if is_fractal else None,
        "fractal_confirmed_right_bars": 2 if is_fractal and (getattr(signal, "setup_context", {}) or {}).get("fractal_center_time_ms") is not None else None,
        "angulation_score": float(getattr(signal, "angulation_score", 0.0) or 0.0),
        "wave_confidence": float(getattr(signal, "wave_confidence", 0.0) or 0.0),
        "wave_exhaustion_risk": float(getattr(signal, "wave_exhaustion_risk", 0.0) or 0.0),
        "h1_ao": context.get("h1_ao"),
        "h1_ac": context.get("h1_ac"),
        "h1_jaw": context.get("h1_jaw"),
        "h1_teeth": context.get("h1_teeth"),
        "h1_lips": context.get("h1_lips"),
        "h1_gator_state": context.get("h1_gator_state", "UNKNOWN"),
        "h4_context": _canonical(context.get("h4", {})),
        "d1_context": _canonical(context.get("d1", {})),
        "market_regime": context.get("market_regime", ""),
        "wave_phase": "NOT_INDEPENDENTLY_CLASSIFIED",
        "decision_status": "OBSERVED",
        "block_reason": "",
    }


class PortfolioSimulator:
    """One shared wallet, margin envelope, risk budget and campaign registry."""

    def __init__(
        self,
        *,
        symbols: list[str],
        data: dict,
        timeline: np.ndarray,
        signals_by_index: dict,
        funding_by_index: dict,
        specs: dict,
        initial_capital: float,
        fee_rate: float = 0.0005,
        slippage_rate: float = 0.0005,
        trail_bars: int = 5,
        collect: bool = True,
        intrabar_policy: str = "ENTRY_FIRST",
        opposite_policy: str = "U",
        funding_boundary_policy: str = "BEFORE_OPEN_ACTIONS",
        stop_reviewer=None,
    ):
        if opposite_policy not in ("U", "T"):
            raise ValueError("unknown research opposite policy")
        self.opposite_policy = opposite_policy
        self.reversal_requests = {}
        self.reversal_fills = 0
        if trail_bars not in (3, 4, 5):
            raise ValueError("TC2 trail window must be 3, 4 or 5 closed H1 bars")
        if initial_capital <= 0 or not math.isfinite(initial_capital):
            raise ValueError("initial capital must be finite and positive")
        self.symbols = list(symbols)
        self.data = data
        self.timeline = timeline
        self.signals_by_index = signals_by_index
        self.funding_by_index = funding_by_index
        if funding_boundary_policy not in ("BEFORE_OPEN_ACTIONS", "AFTER_OPEN_ACTIONS", "BEFORE_PREVIOUS_BAR_END"):
            raise ValueError("unknown funding boundary policy")
        self.funding_boundary_policy = funding_boundary_policy
        # All events are validated before any replay mutation. A repeated delivery
        # is harmless only if its source rate is identical; conflict fails closed.
        self._funding_schedule = defaultdict(list)
        seen_funding = {}
        for symbol in self.symbols:
            for index, rows in funding_by_index[symbol].items():
                if not 0 <= index < len(timeline):
                    raise ValueError("funding bucket index outside timeline")
                opening = int(timeline[index])
                for row in rows:
                    t = row["time_ms"]
                    if isinstance(t, bool) or int(t) != t or not opening <= int(t) < opening + M5_MS:
                        raise ValueError("funding timestamp outside exact M5 bucket")
                    rate = float(row["rate"])
                    if not math.isfinite(rate):
                        raise ValueError("invalid funding rate")
                    key = (symbol, int(t))
                    if key in seen_funding:
                        if seen_funding[key] != rate:
                            raise ValueError("conflicting duplicate funding event")
                        continue
                    seen_funding[key] = rate
                    self._funding_schedule[index].append((int(t), symbol, rate))
        for events in self._funding_schedule.values():
            events.sort()
        self._funding_consumed = set()
        self._run_started = False
        self.specs = specs
        self.initial_capital = float(initial_capital)
        self.balance = float(initial_capital)
        self.fee_rate = float(fee_rate)
        self.slippage_rate = float(slippage_rate)
        self.trail_bars = int(trail_bars)
        # Explicit offline research injection; default historical contract unchanged.
        self.stop_reviewer = stop_reviewer
        self.collect = bool(collect)
        if intrabar_policy not in ("ENTRY_FIRST", "INVALIDATION_FIRST"):
            raise ValueError("unknown intrabar policy")
        self.intrabar_policy = intrabar_policy
        self.ambiguous_initial_count = 0
        self.emergency_exit_count = 0
        self.terminal_entry_signals = set()

        self.active: dict[str, dict] = {}
        self.closed: list[dict] = []
        self.completed_summaries: list[dict] = []
        self.signal_records: dict[tuple[str, str], dict] = {}
        self.fills: list[dict] = []
        self.risk_events: list[dict] = []
        self.events: list[dict] = []
        self.equity_rows: list[dict] = []
        self.daily_rows: list[dict] = []
        self.monthly_rows: list[dict] = []

        self.daily_start_equity = self.initial_capital
        self.daily_entry_blocked = False
        self.daily_block_reason = ""
        self.loss_streak = 0
        self.loss_streak_latched = False
        self.emergency_latched = False
        self.emergency_latched_at_ms = None
        self.current_day = None
        self.daily_min_equity = self.initial_capital
        self.daily_max_loss_pct = 0.0
        self.daily_3pct_days = set()
        self.daily_5pct_days = set()
        self.consecutive_loss_days = set()

        self.peak_equity = self.initial_capital
        self.max_drawdown = 0.0
        self.drawdown_started_ms = None
        self.max_drawdown_duration_ms = 0
        self.max_margin_pct = 0.0
        self.max_risk_pct = 0.0
        self.max_active_campaigns = 0
        self.risk_breach_active = False
        self.margin_breach_active = False
        self.risk_cap_breach_count = 0
        self.margin_cap_breach_count = 0
        self._wave_cache = {symbol: (-1, None) for symbol in self.symbols}
        self.total_funding = 0.0
        self.total_fees = 0.0
        self.total_slippage = 0.0
        self.entry_count = 0
        self.addition_count = 0
        self.stop_count = 0
        self.structural_exit_count = 0
        self.opposite_exit_count = 0
        self.expired_count = 0
        self.replaced_count = 0
        self.blocked_count = 0
        self.digest = sha256()
        self._last_month = None
        self._last_equity = self.initial_capital

    def _emit(self, timestamp_ms: int, event_type: str, **fields):
        row = {"time_ms": int(timestamp_ms), "event": event_type, **fields}
        self.digest.update((_canonical(row) + "\n").encode())
        if self.collect:
            self.events.append(row)

    def _risk_event(self, timestamp_ms: int, reason: str, **fields):
        row = {"time_ms": int(timestamp_ms), "reason": reason, **fields}
        self.digest.update((_canonical(row) + "\n").encode())
        if self.collect:
            self.risk_events.append(row)

    def _signal_status(self, symbol: str, signal, known_at_ms: int, context: dict,
                       status: str, reason: str = ""):
        key = (symbol, str(signal.signal_id))
        if key not in self.signal_records:
            self.signal_records[key] = _signal_record(symbol, signal, known_at_ms, context)
        row = self.signal_records[key]
        if status in ("FILLED_INITIAL", "FILLED_ADD_ON", "INVALIDATED", "EXPIRED", "REPLACED"):
            self.terminal_entry_signals.add(key)
        row["decision_status"] = status
        row["block_reason"] = reason
        self.digest.update((_canonical({"signal": key, "status": status, "reason": reason}) + "\n").encode())
        if reason:
            self.blocked_count += 1
        return row

    def _equity(self, index: int, price_field: str = "mark_close") -> float:
        equity = self.balance
        for symbol, campaign in self.active.items():
            if campaign["status"] != "OPEN":
                continue
            mark = float(self.data[symbol]["mark"][price_field][index])
            equity += _sign(campaign["side"]) * campaign["qty"] * (mark - campaign["avg_entry"])
        return equity

    def _margin_used(self, index: int, price_field: str = "mark_open", *,
                     replacing_pending: dict | None = None) -> float:
        used = 0.0
        for symbol, campaign in self.active.items():
            leverage = float(self.specs[symbol]["leverage"])
            if campaign["status"] == "OPEN":
                mark = float(self.data[symbol]["mark"][price_field][index])
                used += campaign["qty"] * mark / leverage
            pending = campaign.get("pending")
            if pending and pending is not replacing_pending:
                used += pending["qty"] * pending["trigger"] / leverage
        return used

    @staticmethod
    def _open_risk(campaign: dict) -> float:
        if campaign["status"] != "OPEN" or campaign["qty"] <= 0:
            return 0.0
        distance = (campaign["avg_entry"] - campaign["stop"] if campaign["side"] == "BUY"
                    else campaign["stop"] - campaign["avg_entry"])
        return campaign["qty"] * max(0.0, distance) + campaign["qty"] * campaign["avg_entry"] * RISK_COST_ALLOWANCE

    @staticmethod
    def _commitment_components(campaign: dict, *, replacing_pending: dict | None = None) -> list[Decimal]:
        """Original per-tranche obligations, separate from current STOP risk.

        This candidate covers the simulator's full-fill/confirmed-cancel model.
        Never infer an unlogged filled commitment from a current STOP.
        """
        status = campaign["status"]
        stored = campaign["filled_risk_commitments"]
        if not isinstance(stored, list):
            raise ValueError("UNVERIFIED_PORTFOLIO_RISK_COMPONENT")
        if status == "OPEN" and (not stored or len(stored) != 1 + campaign["additions"]):
            raise ValueError("UNVERIFIED_PORTFOLIO_RISK_COMPONENT")
        if status == "PENDING_INITIAL" and stored:
            raise ValueError("UNVERIFIED_PORTFOLIO_RISK_COMPONENT")
        if status not in ("OPEN", "PENDING_INITIAL"):
            raise ValueError("UNVERIFIED_PORTFOLIO_RISK_COMPONENT")
        amounts = [Decimal(str(x)) for x in stored]
        pending = campaign.get("pending")
        if pending:
            amounts.append(Decimal(str(pending["risk_quote"])))
        if not amounts or any(not x.is_finite() or x <= 0 for x in amounts):
            raise ValueError("UNVERIFIED_PORTFOLIO_RISK_COMPONENT")
        # Validate even the removed component before projecting a model-only swap.
        return amounts[:-1] if pending is not None and pending is replacing_pending else amounts

    def _reserved_risk(self) -> float:
        return float(self._quote_risk_money())

    def _quote_risk_money(self, *, replacing_pending: dict | None = None) -> Decimal:
        with localcontext() as ctx:
            ctx.prec = 80
            return sum((x for campaign in self.active.values()
                        for x in self._commitment_components(campaign, replacing_pending=replacing_pending)), Decimal(0))

    def _current_stop_risk_money(self) -> float:
        # Diagnostic only. Do not silently substitute this for commitments.
        return sum(self._open_risk(c) for c in self.active.values())

    def _quote_risk_snapshot(self, equity: float) -> tuple[Decimal, Decimal, Decimal]:
        with localcontext() as ctx:
            ctx.prec = 80
            e = Decimal(str(equity))
            if not e.is_finite() or e <= 0:
                raise ValueError("UNVERIFIED_PORTFOLIO_EQUITY")
            r = self._quote_risk_money()
            return e, r, r - e * Decimal(str(MAX_TOTAL_RISK_PCT))

    def _quote_risk_admission_blocker(self, equity: float, requested: float, *,
                                      replacing_pending: dict | None = None) -> str:
        """Check at the commitment boundary without a percentage tolerance."""
        try:
            e = Decimal(str(equity))
            if not e.is_finite() or e <= 0:
                return "PORTFOLIO_RISK_INPUT_UNVERIFIED"
            amount = Decimal(str(requested))
            if not amount.is_finite() or amount <= 0:
                return "PORTFOLIO_RISK_INPUT_UNVERIFIED"
            with localcontext() as ctx:
                ctx.prec = 80
                e = Decimal(str(equity))
                components = [x for c in self.active.values() for x in
                              self._commitment_components(c, replacing_pending=replacing_pending)]
                if any(x > e * Decimal(str(PER_ENTRY_RISK_CAP_PCT)) for x in components + [amount]):
                    return "PORTFOLIO_RISK_EXISTING_ENTRY_CAP_0_25PCT"
                excess = sum(components, Decimal(0)) + amount - e * Decimal(str(MAX_TOTAL_RISK_PCT))
                return "PORTFOLIO_RISK_CAP_0_60PCT" if excess > 0 else ""
        except (ValueError, ArithmeticError, TypeError, KeyError):
            return "PORTFOLIO_RISK_INPUT_UNVERIFIED"

    def _fill_risk_observation(self, index: int):
        try:
            return self._quote_risk_snapshot(self._equity(index, "mark_open"))
        except (ValueError, ArithmeticError, TypeError, KeyError):
            return None

    def _record_fill_risk_transition(self, symbol, campaign, pending, index, timestamp_ms, before, at_open):
        # A fill is an observed/modelled obligation, never an admission request.
        # Keep it even if the risk cap is now exceeded. For intrabar fills the
        # opening mark is a labelled proxy, not a contemporaneous quote.
        after = self._fill_risk_observation(index)
        fields = dict(symbol=symbol, campaign_id=campaign["campaign_id"],
                      signal_id=str(pending["signal"].signal_id), purpose=pending["kind"],
                      mark_basis="M5_OPEN" if at_open else "M5_OPEN_PROXY_INTRABAR",
                      exact_exchange_equity=False)
        if before is None or after is None:
            self._risk_event(timestamp_ms, "FILL_RISK_TRANSITION_UNVERIFIED", **fields)
            return
        e0,r0,b0 = before
        e1,r1,b1 = after
        self._risk_event(timestamp_ms, "FILL_RISK_TRANSITION", **fields,
                         equity_before=str(e0), equity_after=str(e1),
                         reserved_before=str(r0), reserved_after=str(r1),
                         excess_before=str(b0), excess_after=str(b1),
                         current_stop_risk_diagnostic=self._current_stop_risk_money(),
                         filled_campaign_commitment=str(sum(self._commitment_components(campaign), Decimal(0))),
                         crossed=b0 <= 0 < b1)

    def _size_from_risk(self, symbol: str, trigger: float, stop: float, risk_pct: float,
                        index: int, *, replacing_pending: dict | None = None) -> tuple[Decimal, float, float] | None:
        equity = self._equity(index, "mark_open")
        if equity <= 0 or not all(math.isfinite(x) for x in (equity, trigger, stop, risk_pct)):
            return None
        if risk_pct <= 0 or risk_pct > PER_ENTRY_RISK_CAP_PCT + 1e-12:
            return None
        distance = abs(trigger - stop) / trigger
        effective = distance + RISK_COST_ALLOWANCE
        if effective <= 0:
            return None
        risk_quote = equity * risk_pct
        margin_used = self._margin_used(index, replacing_pending=replacing_pending)
        available_margin = max(0.0, equity * MAX_MARGIN_FRACTION - margin_used)
        leverage = float(self.specs[symbol]["leverage"])
        max_notional = min(equity * PER_ORDER_MARGIN_FRACTION,
                           available_margin * 0.95) * leverage
        notional = min(risk_quote / effective, max_notional)
        qty = _floor_qty(notional / trigger, self.specs[symbol]["step"])
        if qty <= 0:
            return None
        if qty < self.specs[symbol]["min_qty"] or qty > self.specs[symbol]["max_qty"]:
            return None
        if qty * Decimal(str(trigger)) < self.specs[symbol]["min_notional"]:
            return None
        return qty, risk_quote, float(qty * Decimal(str(trigger)))

    def _entry_block_reason(self) -> str:
        if self.emergency_latched:
            return "FUTURES_DAILY_EMERGENCY_BREAKER_5PCT_LATCHED"
        if self.daily_entry_blocked:
            return self.daily_block_reason or "DAILY_RISK_OR_LOSS_STREAK_BLOCK"
        return ""

    def _new_day(self, index: int, timestamp_ms: int):
        day = timestamp_ms // DAY_MS
        if self.current_day == day:
            return
        if self.current_day is not None:
            self.daily_rows.append({
                "utc_day": int(self.current_day),
                "start_equity": self.daily_start_equity,
                "min_equity": self.daily_min_equity,
                "max_daily_loss_pct": self.daily_max_loss_pct,
                "entry_blocked": self.daily_entry_blocked,
                "block_reason": self.daily_block_reason,
                "loss_streak_at_close": self.loss_streak,
                "emergency_latched": self.emergency_latched,
            })
        self.current_day = day
        self.daily_entry_blocked = False
        self.daily_block_reason = ""
        self.loss_streak = 0
        self.loss_streak_latched = False
        self.daily_min_equity = self._equity(index, "mark_open")
        self.daily_start_equity = self.daily_min_equity
        self.daily_max_loss_pct = 0.0
        self._emit(timestamp_ms, "UTC_DAY_BASELINE", equity=self.daily_start_equity,
                   emergency_latched=self.emergency_latched)
        if self.emergency_latched:
            self.daily_entry_blocked = True
            self.daily_block_reason = "EMERGENCY_BREAKER_REMAINS_LATCHED"

    def _apply_funding(self, index: int, timestamp_ms: int, *, boundary: bool):
        """Apply exact archive timestamps to the modeled event clock.

        Opening actions occur at the opening timestamp; OHLC fills/exits are
        modeled at bar end. Real intrabar order and settlement are unknown.
        Mark open is a causal proxy, NOT an exact settlement mark. Boundary
        policy explicitly orders equal-time previous bar-end and opening actions.
        No exchange time is invented.
        """
        for t, symbol, rate in self._funding_schedule.get(index, ()):
            if (t == timestamp_ms) != boundary:
                continue
            key = (symbol, t)
            if key in self._funding_consumed:
                continue
            self._funding_consumed.add(key)
            campaign = self.active.get(symbol)
            if campaign is None or campaign["status"] != "OPEN":
                continue
            if int(campaign["entry_time_ms"]) > t:
                raise ValueError("future modeled entry at funding event")
            mark = float(self.data[symbol]["mark"]["mark_open"][index])
            if not math.isfinite(mark) or mark <= 0:
                raise ValueError("invalid funding mark proxy")
            payment = -_sign(campaign["side"]) * campaign["qty"] * mark * rate
            self.balance += payment
            campaign["funding"] += payment
            self.total_funding += payment
            self._emit(t, "FUNDING", symbol=symbol, campaign_id=campaign["campaign_id"],
                       source_event_time_ms=t, alignment_offset_ms=0,
                       modeled_processing_time_ms=t, source_mark_time_ms=timestamp_ms,
                       mark_basis="M5_OPEN_PROXY", boundary_policy=self.funding_boundary_policy,
                       execution_order_scope="MODELED_M5_NOT_EXCHANGE_SETTLEMENT",
                       rate=rate, mark_price=mark, quantity=campaign["qty"], payment=payment)

    def _campaign_context(self, symbol: str, signal, known_at_ms: int, context: dict) -> dict:
        return _signal_record(symbol, signal, known_at_ms, context)

    def _arm_initial(self, symbol: str, item: dict, index: int, *, reversal_at_open: bool = False):
        signal = item["signal"]
        known_at = int(item["known_at_ms"])
        context = item.get("context", {})
        reason = self._entry_block_reason()
        if reason:
            self._signal_status(symbol, signal, known_at, context, "BLOCKED", reason)
            return
        if len(self.active) >= MAX_CAMPAIGNS:
            self._signal_status(symbol, signal, known_at, context, "BLOCKED", "MAX_10_CAMPAIGNS")
            return
        if signal.strategy_profile != TC2 or _signal_role(signal) != SignalRole.ENTRY.value:
            self._signal_status(symbol, signal, known_at, context, "IGNORED", "NOT_TC2_INITIAL_WISE_MAN")
            return
        if signal.execution_semantics != "STOP_ENTRY":
            self._signal_status(symbol, signal, known_at, context, "BLOCKED", "UNSUPPORTED_EXECUTION_SEMANTICS")
            return
        if signal.expires_at_ms and known_at >= int(signal.expires_at_ms):
            self._signal_status(symbol, signal, known_at, context, "EXPIRED", "SIGNAL_EXPIRED_BEFORE_ARM")
            self.expired_count += 1
            return
        trigger = float(signal.trigger_price)
        stop = float(signal.protective_reference)
        if trigger <= 0 or stop <= 0 or (signal.side == "BUY" and stop >= trigger) or (signal.side == "SELL" and stop <= trigger):
            self._signal_status(symbol, signal, known_at, context, "BLOCKED", "INVALID_INITIAL_STOP_GEOMETRY")
            return
        current = float(self.data[symbol]["contract"]["open"][index])
        crossed = (signal.side == "BUY" and current >= trigger) or (signal.side == "SELL" and current <= trigger)
        if reversal_at_open:
            # A previously confirmed opposite event, not an ordinary new STOP.
            # Size using the new observable opening price, not the old trigger.
            if self.opposite_policy != "T" or not crossed or not math.isfinite(current) or current <= 0:
                self._signal_status(symbol, signal, known_at, context, "BLOCKED", "REVERSAL_TRIGGER_NOT_ACTIVE_AT_ADMISSION")
                return
            trigger = current
        elif crossed:
            self._signal_status(symbol, signal, known_at, context, "INVALIDATED", "TRIGGER_ALREADY_CROSSED_NO_MARKET_CHASE")
            return
        if (signal.side == "BUY" and current <= stop) or (signal.side == "SELL" and current >= stop):
            self._signal_status(symbol, signal, known_at, context, "INVALIDATED", "STRUCTURAL_INVALIDATION_AT_ARM")
            return
        equity = self._equity(index, "mark_open")
        risk_pct = initial_unit_risk_pct(INITIAL_ENTRY_RISK_CAP_PCT,
                                         CAMPAIGN_RISK_CAP_PCT,
                                         PER_ENTRY_RISK_CAP_PCT)
        risk_quote = equity * risk_pct
        cap_blocker = self._quote_risk_admission_blocker(equity, risk_quote)
        if cap_blocker:
            self._signal_status(symbol, signal, known_at, context, "BLOCKED", cap_blocker)
            fields = dict(symbol=symbol, requested=risk_quote, equity=equity)
            if cap_blocker == "PORTFOLIO_RISK_CAP_0_60PCT":
                fields["reserved"] = float(self._quote_risk_money())
            self._risk_event(known_at, cap_blocker, **fields)
            return
        sized = self._size_from_risk(symbol, trigger, stop, risk_pct, index)
        if sized is None:
            self._signal_status(symbol, signal, known_at, context, "BLOCKED", "SIZE_OR_EXCHANGE_FILTER_REJECTED")
            return
        qty, risk_quote, notional = sized
        leverage = float(self.specs[symbol]["leverage"])
        margin = notional / leverage
        if self._margin_used(index) + margin > equity * MAX_MARGIN_FRACTION + 1e-9:
            self._signal_status(symbol, signal, known_at, context, "BLOCKED", "PORTFOLIO_MARGIN_CAP_50PCT")
            return
        # Final check on the actual sized monetary commitment immediately
        # before the serial account publishes the pending campaign.
        cap_blocker = self._quote_risk_admission_blocker(equity, risk_quote)
        if cap_blocker:
            self._signal_status(symbol, signal, known_at, context, "BLOCKED", cap_blocker)
            return
        campaign = {
            "campaign_id": f"{symbol}:{signal.signal_id}",
            "symbol": symbol,
            "side": signal.side,
            "status": "PENDING_INITIAL",
            "initial_signal": signal,
            "initial_signal_type": _signal_type(signal),
            "initial_signal_time_ms": int(signal.signal_bar_time_ms),
            "last_signal_time_ms": int(signal.signal_bar_time_ms),
            "signal_ids": [str(signal.signal_id)],
            "initial_context": context,
            "pending": {
                "kind": "INITIAL",
                "signal": signal,
                "context": context,
                "known_at_ms": known_at,
                "trigger": trigger,
                "stop": stop,
                "qty": float(qty),
                "risk_quote": risk_quote,
                "margin_quote": margin,
                "expires_at_ms": int(getattr(signal, "expires_at_ms", 0) or 0),
                "research_reversal": reversal_at_open,
            },
            "qty": 0.0,
            "avg_entry": 0.0,
            "unit_qty": 0.0,
            "completed_quantities": [],
            "filled_risk_commitments": [],
            "additions": 0,
            "initial_stop": stop,
            "stop": stop,
            "stop_source": "INITIAL_SIGNAL",
            "stop_history": [{"time_ms": known_at, "stop": stop, "reason": "INITIAL_SIGNAL"}],
            "entry_time_ms": None,
            "exit_time_ms": None,
            "entry_fee": 0.0,
            "fees": 0.0,
            "funding": 0.0,
            "gross_realized": 0.0,
            "slippage_quote": 0.0,
            "initial_risk_quote": risk_quote,
            "max_unrealized": 0.0,
            "min_unrealized": 0.0,
            "mfe_quote": 0.0,
            "mae_quote": 0.0,
            "opposition_watchers": [],
            "fills": [],
        }
        self.active[symbol] = campaign
        self._signal_status(symbol, signal, known_at, context, "PENDING_INITIAL")
        self._emit(known_at, "REVERSAL_OPEN_EXECUTION_RESERVED" if reversal_at_open else "INITIAL_STOP_ORDER_ARMED", symbol=symbol,
                   campaign_id=campaign["campaign_id"], trigger=trigger, stop=stop,
                   quantity=float(qty), risk_quote=risk_quote, margin_quote=margin)
        self.max_active_campaigns = max(self.max_active_campaigns, len(self.active))

    def _replace_pending_initial(self, campaign: dict, item: dict, index: int):
        old = campaign["pending"]["signal"]
        new = item["signal"]
        tick = float(self.specs[campaign["symbol"]]["tick"])
        # Check the same source eligibility used by the selector. No order
        # or reservation mutation occurs before a proven replacement.
        known_at = item["known_at_ms"]
        if reanchor_candidate_key(old, new, known_at, known_at, tick) is None:
            return
        if known_at > int(self.timeline[index]):
            return
        old_item = campaign["pending"]
        symbol = campaign["symbol"]
        now = int(self.timeline[index])
        opening = float(self.data[symbol]["contract"]["open"][index])
        old_expiry = int(old_item.get("expires_at_ms", 0) or 0)
        expired = bool(old_expiry and now >= old_expiry)
        invalidated = (opening <= old_item["stop"] if old.side == "BUY"
                       else opening >= old_item["stop"])
        old_triggered = (opening >= old_item["trigger"] if old.side == "BUY"
                         else opening <= old_item["trigger"])
        block = self._entry_block_reason()
        evidence = {
            "symbol": symbol, "old_campaign_id": campaign["campaign_id"],
            "old_signal_id": old.signal_id, "new_signal_id": new.signal_id,
            "old_trigger": old_item["trigger"], "new_trigger": new.trigger_price,
            "old_stop": old_item["stop"], "old_reserved_risk": old_item["risk_quote"],
            "old_margin": old_item["margin_quote"],
        }
        if old_triggered and not expired and not block:
            # An already resting order can execute at the opening print. Do
            # not retrospectively cancel it in favor of a later admission.
            self._emit(now, "PENDING_INITIAL_REPLACEMENT_DEFERRED_OLD_TRIGGER_AT_OPEN", **evidence)
            return
        self._emit(now, "PENDING_INITIAL_REPLACEMENT_REQUESTED", **evidence)
        old_status = ("CANCELLED" if block else "EXPIRED" if expired else
                      "INVALIDATED" if invalidated else None)
        old_reason = (block if block else "PENDING_ORDER_EXPIRED" if expired else
                      "INVALIDATE_AT_OPEN" if invalidated else "")
        # Replay has no exchange cancel/POST latency: this is a provisional,
        # atomic in-memory swap, not an actual cancellation acknowledgement.
        # Release only for the new admission calculation; if admission fails,
        # retain a still-valid resting order, without marking it consumed.
        del self.active[symbol]
        try:
            self._arm_initial(symbol, item, index)
        except Exception:
            if old_status is None and symbol not in self.active:
                self.active[symbol] = campaign
            raise
        armed = self.active.get(symbol)
        if old_status is not None:
            self._signal_status(symbol, old, old_item["known_at_ms"],
                                old_item.get("context", {}), old_status, old_reason)
            if expired and old_status == "EXPIRED":
                self.expired_count += 1
            self._emit(now, "PENDING_INITIAL_REPLACEMENT_OLD_RETIRED",
                       **evidence, old_status=old_status, old_reason=old_reason)
        if armed is not None:
            if old_status is None:
                self._signal_status(symbol, old, old_item["known_at_ms"],
                                    old_item.get("context", {}), "REPLACED",
                                    "NEWER_CONFIRMED_TC2_FRACTAL")
                self.replaced_count += 1
                event = "PENDING_INITIAL_REPLACED"
            else:
                event = "PENDING_INITIAL_NEW_ARMED_AFTER_OLD_RETIREMENT"
            self._emit(now, event, **evidence,
                       new_campaign_id=armed["campaign_id"],
                       new_reserved_risk=armed["pending"]["risk_quote"],
                       new_margin=armed["pending"]["margin_quote"])
            return
        if old_status is None:
            self.active[symbol] = campaign
        rejection = self.signal_records.get((symbol, str(new.signal_id)), {})
        self._emit(now, "PENDING_INITIAL_REPLACEMENT_REJECTED", **evidence,
                   old_retained=old_status is None,
                   new_status=rejection.get("decision_status", "UNKNOWN"),
                   new_reason=rejection.get("block_reason", "UNRECORDED"),
                   new_reserved_risk=0.0, new_margin=0.0)

    def _arm_addon(self, campaign: dict, item: dict, index: int):
        signal = item["signal"]
        symbol = campaign["symbol"]
        known_at = int(item["known_at_ms"])
        context = item.get("context", {})
        pending = campaign.get("pending")
        key = (symbol, str(signal.signal_id))
        # Duplicate delivery must not overwrite the resting or retired signal.
        if key in self.terminal_entry_signals or (pending and
                str(pending["signal"].signal_id) == key[1]):
            return
        if self._entry_block_reason():
            self._signal_status(symbol, signal, known_at, context, "BLOCKED", self._entry_block_reason())
            return
        if (signal.strategy_profile != TC2 or signal.side != campaign["side"]
                or (pending and (signal.symbol != symbol or signal.execution_semantics != "STOP_ENTRY"))):
            self._signal_status(symbol, signal, known_at, context, "IGNORED", "NOT_SAME_TC2_CAMPAIGN")
            return
        if int(signal.signal_bar_time_ms) <= int(campaign["last_signal_time_ms"]):
            self._signal_status(symbol, signal, known_at, context, "IGNORED", "SIGNAL_NOT_NEWER_THAN_CAMPAIGN")
            return
        now = int(self.timeline[index])
        if pending and (known_at > now or int(signal.signal_bar_time_ms) + H1_MS > now):
            self._signal_status(symbol, signal, known_at, context, "BLOCKED", "ADD_ON_OBSERVATION_NOT_CAUSAL")
            return
        if pending and signal.expires_at_ms and now >= int(signal.expires_at_ms):
            self._signal_status(symbol, signal, known_at, context, "BLOCKED", "ADD_ON_SIGNAL_EXPIRED")
            return
        if pending:
            old = pending["signal"]
            # This projection is only valid for a uniquely owned modeled resting ADD_ON.
            if (self.active.get(symbol) is not campaign or campaign["status"] != "OPEN"
                    or pending.get("kind") != "ADD_ON" or old.symbol != symbol
                    or old.side != campaign["side"]
                    or sum(c.get("pending") is pending for c in self.active.values()) != 1):
                self._signal_status(symbol, signal, known_at, context, "BLOCKED", "ADD_ON_REPLACEMENT_OWNER_UNPROVEN")
                return
            opening = float(self.data[symbol]["contract"]["open"][index])
            if (opening >= pending["trigger"] if old.side == "BUY" else opening <= pending["trigger"]):
                self._signal_status(symbol, signal, known_at, context, "BLOCKED", "ADD_ON_REPLACEMENT_OLD_TRIGGER_AT_OPEN")
                return
            tick = float(self.specs[symbol]["tick"])
            if not CampaignEngine.should_replace_pending(old, signal, tick_size=tick):
                self._signal_status(symbol, signal, known_at, context, "IGNORED", "ADD_ON_ALREADY_PENDING")
                return
            # Do not retire the old signal or release its risk/margin here.
        if campaign["additions"] >= 4:
            self._signal_status(symbol, signal, known_at, context, "BLOCKED", "TC2_15_UNIT_PYRAMID_COMPLETE")
            return
        trigger = float(signal.trigger_price)
        stop = float(campaign["stop"])
        current = float(self.data[symbol]["contract"]["open"][index])
        entry_price = float(campaign["avg_entry"])
        if not all(math.isfinite(x) and x > 0 for x in (trigger, stop, current, entry_price)):
            self._signal_status(symbol, signal, known_at, context, "BLOCKED", "ADD_ON_INVALID_PRICE_INPUT")
            return
        if (signal.side == "BUY" and (current <= entry_price or trigger <= entry_price or stop >= trigger)) or (
                signal.side == "SELL" and (current >= entry_price or trigger >= entry_price or stop <= trigger)):
            self._signal_status(symbol, signal, known_at, context, "BLOCKED", "TC2_ADDITION_REQUIRES_PROFITABLE_POSITION")
            return
        equity = self._equity(index, "mark_open")
        if not math.isfinite(equity) or equity <= 0:
            self._signal_status(symbol, signal, known_at, context, "BLOCKED", "UNVERIFIED_PORTFOLIO_EQUITY")
            return
        try:
            campaign_used = float(sum(self._commitment_components(campaign, replacing_pending=pending), Decimal(0)))
            projected_base = self._quote_risk_money(replacing_pending=pending)
            reserved_before = self._quote_risk_money() if pending else projected_base
        except (ValueError, ArithmeticError, TypeError, KeyError):
            self._signal_status(symbol, signal, known_at, context, "BLOCKED", "PORTFOLIO_RISK_INPUT_UNVERIFIED")
            return
        campaign_remaining = max(0.0, equity * CAMPAIGN_RISK_CAP_PCT - campaign_used)
        portfolio_remaining = max(0.0, equity * MAX_TOTAL_RISK_PCT - float(projected_base))
        risk_pct = min(campaign_remaining / equity, PER_ENTRY_RISK_CAP_PCT,
                       portfolio_remaining / equity) if equity > 0 else 0.0
        sized = self._size_from_risk(symbol, trigger, stop, risk_pct, index, replacing_pending=pending)
        if sized is None:
            self._signal_status(symbol, signal, known_at, context, "BLOCKED", "ADD_ON_RISK_OR_MARGIN_SIZE_REJECTED")
            return
        qty_capacity, risk_quote, notional = sized
        plan = {
            "policy": TC2_PYRAMID_POLICY,
            "unit_quantity": str(campaign["unit_qty"]),
            "completed_quantities": [str(x) for x in campaign["completed_quantities"]],
        }
        try:
            required = tc2_next_tranche(plan, owned_quantity=campaign["qty"],
                                        additions=campaign["additions"])
            qty = Decimal(str(cap_book_tranche(required, float(qty_capacity))))
        except Exception as exc:
            self._signal_status(symbol, signal, known_at, context, "BLOCKED", str(exc))
            return
        step = self.specs[symbol]["step"]
        if qty % step != 0 or qty < self.specs[symbol]["min_qty"] or qty > self.specs[symbol]["max_qty"]:
            self._signal_status(symbol, signal, known_at, context, "BLOCKED", "TC2_PYRAMID_QUANTITY_FILTER_CHANGED")
            return
        if qty * Decimal(str(trigger)) < self.specs[symbol]["min_notional"]:
            self._signal_status(symbol, signal, known_at, context, "BLOCKED", "TC2_PYRAMID_BELOW_MIN_NOTIONAL")
            return
        ratio = float(qty) / float(qty_capacity)
        risk_quote *= ratio
        margin = float(qty) * trigger / float(self.specs[symbol]["leverage"])
        cap_blocker = self._quote_risk_admission_blocker(equity, risk_quote, replacing_pending=pending)
        if cap_blocker:
            self._signal_status(symbol, signal, known_at, context, "BLOCKED", cap_blocker)
            return
        margin_base = self._margin_used(index, replacing_pending=pending)
        margin_before = self._margin_used(index) if pending else margin_base
        projected_margin = margin_base + margin
        if not math.isfinite(projected_margin) or projected_margin > equity * MAX_MARGIN_FRACTION + 1e-9:
            self._signal_status(symbol, signal, known_at, context, "BLOCKED", "PORTFOLIO_MARGIN_CAP_50PCT")
            return
        replacement = {
            "kind": "ADD_ON", "signal": signal, "context": context,
            "known_at_ms": known_at, "trigger": trigger, "stop": stop,
            "qty": float(qty), "risk_quote": risk_quote, "margin_quote": margin,
            "expires_at_ms": int(getattr(signal, "expires_at_ms", 0) or 0),
        }
        with localcontext() as ctx:
            ctx.prec = 80
            reserved_after = projected_base + Decimal(str(risk_quote))
            excess_after = reserved_after - Decimal(str(equity)) * Decimal(str(MAX_TOTAL_RISK_PCT))
        # Serial simulator only: all vetoes have passed, no exchange cancel is implied.
        if pending is not None:
            if campaign.get("pending") is not pending or self.active.get(symbol) is not campaign:
                raise RuntimeError("ADD_ON_REPLACEMENT_STATE_CHANGED")
            self._signal_status(symbol, pending["signal"], pending["known_at_ms"], pending.get("context", {}),
                                "REPLACED", "NEWER_VALID_ADD_ON")
            self.replaced_count += 1
        campaign["pending"] = replacement
        campaign["last_signal_time_ms"] = int(signal.signal_bar_time_ms)
        campaign["signal_ids"].append(str(signal.signal_id))
        self._signal_status(symbol, signal, known_at, context, "PENDING_ADD_ON")
        self._emit(known_at, "TC2_ADD_ON_STOP_ORDER_ARMED", symbol=symbol,
                   campaign_id=campaign["campaign_id"], signal_id=signal.signal_id,
                   tranche=campaign["additions"] + 1, quantity=float(qty),
                   trigger=trigger, stop=stop, risk_quote=risk_quote, margin_quote=margin)
        self._risk_event(now, "ADD_ON_ADMISSION_COMMITTED", symbol=symbol,
                         campaign_id=campaign["campaign_id"], signal_id=str(signal.signal_id),
                         mark_basis="M5_OPEN", exact_exchange_equity=False,
                         equity=str(Decimal(str(equity))),
                         reserved_before=str(reserved_before), projected_base=str(projected_base),
                         reserved_after=str(reserved_after), excess_after=str(excess_after),
                         margin_before=margin_before, margin_projected_base=margin_base,
                         margin_after=projected_margin,
                         replaced_signal_id=str(pending["signal"].signal_id) if pending else None,
                         retired_risk=str(pending["risk_quote"]) if pending else None,
                         retired_margin=pending["margin_quote"] if pending else None)

    def _handle_signals(self, symbol: str, items: list[dict], index: int, timestamp_ms: int):
        if symbol in self.reversal_requests:
            # Do not let the same scan bypass a queued close/re-admission sequence.
            return
        if not items:
            return
        items = sorted(items, key=lambda x: (int(x["signal"].signal_bar_time_ms),
                                             str(x["signal"].signal_id)))
        for item in items:
            key = (symbol, str(item["signal"].signal_id))
            if key not in self.signal_records:
                self._signal_status(symbol, item["signal"], item["known_at_ms"],
                                    item.get("context", {}), "OBSERVED")
        # Re-emission of a consumed, expired or structurally invalidated
        # formation must not start a second campaign with that same identity.
        items = [x for x in items
                 if (symbol, str(x["signal"].signal_id)) not in self.terminal_entry_signals]
        campaign = self.active.get(symbol)
        if campaign and campaign["status"] == "PENDING_INITIAL":
            # Match the native selector: first filter all eligible source
            # pivots; then choose the newest actual centre, not the last
            # confirmation in the unfiltered list.
            old = campaign["pending"]["signal"]
            tick = float(self.specs[symbol]["tick"])
            ranked = [(key, x) for x in items
                      if (key := reanchor_candidate_key(old, x["signal"],
                              x["known_at_ms"], timestamp_ms, tick)) is not None]
            if ranked:
                self._replace_pending_initial(campaign, max(ranked, key=lambda pair: pair[0])[1], index)
            return
        if campaign and campaign["status"] == "OPEN":
            if not campaign.get("pending"):
                eligible = [x for x in items
                            if x["signal"].side == campaign["side"]
                            and x["signal"].strategy_profile == TC2
                            and int(x["signal"].signal_bar_time_ms) > int(campaign["last_signal_time_ms"])]
                if eligible:
                    self._arm_addon(campaign, eligible[0], index)
            return
        if campaign is not None:
            return
        entries = [x for x in items if _signal_role(x["signal"]) == SignalRole.ENTRY.value
                   and x["signal"].strategy_profile == TC2]
        if entries:
            # Android orders by signal time BEFORE context/heuristic ties.
            # Only a truly simultaneous opposite tie is unresolved here;
            # never veto an older independent Wise Man merely because a
            # newer opposite level also remains pending. Full Android
            # secondary ranking and congestion parity are still unqualified.
            earliest = int(entries[0]["signal"].signal_bar_time_ms)
            tied = [x for x in entries if int(x["signal"].signal_bar_time_ms) == earliest]
            if len({x["signal"].side for x in tied}) > 1:
                for item in tied:
                    self._signal_status(symbol, item["signal"], item["known_at_ms"], item.get("context", {}),
                                        "BLOCKED", "SIMULTANEOUS_OPPOSITE_ENTRY_RANK_UNVERIFIED")
                return
            self._arm_initial(symbol, tied[0], index)
        else:
            for item in items:
                if item["signal"].strategy_profile != TC2:
                    self._signal_status(symbol, item["signal"], item["known_at_ms"],
                                        item.get("context", {}), "OBSERVATION_ONLY_NON_TC2")
                elif _signal_role(item["signal"]) == SignalRole.ADD_ON.value:
                    self._signal_status(symbol, item["signal"], item["known_at_ms"],
                                        item.get("context", {}), "IGNORED", "NO_OPEN_CAMPAIGN_FOR_ADD_ON")

    def _refresh_opposition_watchers(self, symbol: str, items: list[dict], timestamp_ms: int):
        campaign = self.active.get(symbol)
        if not campaign or campaign["status"] != "OPEN":
            return
        watchers = {str(w["signal"].signal_id): w for w in campaign.get("opposition_watchers", [])}
        for item in items:
            signal = item["signal"]
            if (signal.strategy_profile != TC2 or signal.side == campaign["side"]
                    or _signal_role(signal) != SignalRole.ENTRY.value
                    or _signal_type(signal) not in {
                        SignalType.REVERSAL.value, SignalType.SUPER_AO.value, SignalType.FRACTAL.value
                    }):
                continue
            signal_id = str(signal.signal_id)
            actual_expiry = int(getattr(signal, "expires_at_ms", 0) or 0)
            expires_at = actual_expiry if actual_expiry > 0 else 0
            if signal_id in watchers:
                watcher = watchers[signal_id]
                watcher["last_seen_ms"] = timestamp_ms
                watcher["expires_at_ms"] = expires_at
                watcher["context"] = item.get("context", {})
            else:
                watcher = {
                    "signal": signal, "context": item.get("context", {}),
                    "known_at_ms": int(item["known_at_ms"]),
                    "last_seen_ms": timestamp_ms, "expires_at_ms": expires_at,
                }
                watchers[signal_id] = watcher
                self._signal_status(symbol, signal, item["known_at_ms"], item.get("context", {}),
                                    "OPPOSITE_EXIT_WATCH")
        kept = []
        for signal_id, watcher in watchers.items():
            if int(watcher.get("expires_at_ms",0) or 0)>0 and timestamp_ms >= int(watcher["expires_at_ms"]):
                signal = watcher["signal"]
                self._signal_status(symbol, signal, watcher["known_at_ms"], watcher.get("context", {}),
                                    "EXPIRED", "OPPOSITE_SIGNAL_NO_LONGER_REEMITTED")
            else:
                kept.append(watcher)
        campaign["opposition_watchers"] = kept

    def _check_opposition(self, symbol: str, campaign: dict, index: int,
                          timestamp_ms: int, bars: list) -> bool:
        watchers = campaign.get("opposition_watchers", [])
        if not watchers or len(bars) < 45 or not campaign.get("entry_time_ms"):
            return False
        scenario_signals = []
        by_id = {}
        for watcher in watchers:
            signal = watcher["signal"]
            # TC2 pp.121-122,133,149 explicitly establish reversals for WM1
            # and opposite fractals. Do not infer a universal WM2 reversal.
            if getattr(self, "opposite_policy", "U") == "T" and (
                _signal_type(signal) not in {SignalType.REVERSAL.value, SignalType.FRACTAL.value}
                or (symbol, str(signal.signal_id)) in self.terminal_entry_signals
            ):
                continue
            invalidation_value = float(getattr(signal, "invalidation_price", 0.0) or 0.0)
            scenario = ScenarioSignal(
                str(signal.signal_id),
                "LONG" if signal.side == "BUY" else "SHORT",
                str(signal.strategy_profile),
                str(signal.execution_semantics),
                int(signal.signal_bar_time_ms),
                float(signal.trigger_price),
                invalidation_value if invalidation_value > 0 else None,
                int(watcher["expires_at_ms"]),
            )
            scenario_signals.append(scenario)
            by_id[scenario.id] = watcher
        direction = "LONG" if campaign["side"] == "BUY" else "SHORT"
        mark = float(self.data[symbol]["mark"]["mark_open"][index])
        now_price = float(self.data[symbol]["contract"]["open"][index])
        try:
            assessment = assess_scenario_opposition(
                direction, int(campaign["entry_time_ms"]), scenario_signals,
                bars, now_price, int(timestamp_ms), H1_MS,
            )
        except Exception as exc:
            campaign["opposition_advisory_error"] = type(exc).__name__
            self._emit(timestamp_ms, "OPPOSITE_SIGNAL_ASSESSMENT_UNCERTAIN",
                       symbol=symbol, campaign_id=campaign["campaign_id"],
                       error=type(exc).__name__)
            return False
        if assessment.get("uncertain"):
            campaign["opposition_advisory_error"] = str(assessment.get("blocker") or "H1_OPPOSITION_UNCERTAIN")
            self._emit(timestamp_ms, "OPPOSITE_SIGNAL_ASSESSMENT_UNCERTAIN",
                       symbol=symbol, campaign_id=campaign["campaign_id"],
                       blocker=campaign["opposition_advisory_error"])
            return False
        evidence = assessment.get("opposition")
        if evidence is None:
            return False
        source, event = evidence
        watcher = by_id.get(str(source.id))
        if watcher is None:
            return False
        signal = watcher["signal"]
        trigger = float(signal.trigger_price)
        active = (
            signal.strategy_profile == TC2
            and _signal_role(signal) == SignalRole.ENTRY.value
            and _signal_type(signal) in {
                SignalType.REVERSAL.value, SignalType.SUPER_AO.value, SignalType.FRACTAL.value
            }
            and event.state == "TRIGGERED"
            and (now_price <= trigger if campaign["side"] == "BUY" else now_price >= trigger)
        )
        # CONTRACT_PRICE is the Wise-Man breakout basis; MARK_PRICE is the
        # protective STOP basis. The user-approved profit overlay is separate.
        policy = getattr(self, "opposite_policy", "U")
        blocker = (tc2_opposite_exit_profit_blocker(
            campaign["side"], campaign["avg_entry"], now_price,
            RISK_COST_ALLOWANCE, float(self.specs[symbol]["tick"]),
        ) if active and policy == "U" else None)
        advisory_reason = blocker if active else "CURRENT_PRICE_NOT_BEYOND_TRIGGER"
        campaign["opposition_evidence"] = {
            "signal_id": str(source.id), "direction": source.direction,
            "strategy_profile": source.profile, "trigger": trigger,
            "event": event.to_dict(), "observed_at_ms": int(timestamp_ms),
            "contract_price": now_price, "mark_price": mark,
            "trigger_price_basis": "CONTRACT_PRICE",
            "current_price_beyond_trigger": bool(active),
        }
        if active and blocker is None:
            self._signal_status(symbol, signal, watcher["known_at_ms"], watcher.get("context", {}),
                                "TRIGGERED_EXIT")
            self._close_campaign(symbol, campaign, now_price, index, timestamp_ms,
                                 "OPPOSITE_SIGNAL", "OPPOSITE_WILLIAMS_LEVEL_TRIGGERED")
            if policy == "T":
                # Simulator-only confirmation: _close_campaign settles full
                # fill and removes the owner. Never authorize a new position
                # if an old owner is still present.
                if symbol not in self.active:
                    self.reversal_requests[symbol] = {
                        "signal": signal, "context": watcher.get("context", {}),
                        "known_at_ms": timestamp_ms, "next_index": index + 1,
                        "closed_campaign_id": campaign["campaign_id"],
                    }
                    self._emit(timestamp_ms, "RESEARCH_REVERSAL_CLOSE_CONFIRMED",
                               symbol=symbol, campaign_id=campaign["campaign_id"],
                               signal_id=str(signal.signal_id), next_index=index + 1)
            return True
        campaign["opposition_advisory"] = {
            "signal_id": str(source.id), "profit_exit_blocker": blocker,
            "current_price_beyond_trigger": bool(active),
            "observed_at_ms": int(timestamp_ms), "market_close_authorized": False,
        }
        self._signal_status(symbol, signal, watcher["known_at_ms"], watcher.get("context", {}),
                            "TRIGGERED_ADVISORY", advisory_reason)
        self._emit(timestamp_ms, "OPPOSITE_SIGNAL_ADVISORY_ONLY",
                   symbol=symbol, campaign_id=campaign["campaign_id"],
                   signal_id=str(source.id), blocker=advisory_reason,
                   current_price_beyond_trigger=bool(active),
                   trigger_price_basis="CONTRACT_PRICE", trigger=trigger,
                   contract_price=now_price, mark_price=mark,
                   average_entry=campaign["avg_entry"], protective_stop=campaign["stop"],
                   quantity=campaign["qty"], signal_event=event.to_dict())
        return False

    def _execute_reversal_admissions(self, index: int, timestamp_ms: int):
        for symbol, item in list(self.reversal_requests.items()):
            if index < item["next_index"]:
                continue
            del self.reversal_requests[symbol]
            signal = item["signal"]
            # Recalculate the opening Model B loss after the old close, including
            # fees, funding and current equity; the regular arm checks slots,
            # exchange filters, reserved risk and margin again.
            model_b = calculate_daily_risk_model_b(
                Decimal(str(self.daily_start_equity)), Decimal(str(self._equity(index, "mark_open"))),
                Decimal("0"))
            mark = float(self.data[symbol]["mark"]["mark_open"][index])
            stop = float(signal.protective_reference)
            mark_protectable = math.isfinite(mark) and mark > 0 and (
                mark > stop if signal.side == "BUY" else mark < stop)
            reason = ("OLD_OWNER_NOT_FLAT" if symbol in self.active else
                      "MODEL_B_OPENING_RISK_BLOCK" if model_b["entry_blocked"] else
                      "INITIAL_MARK_STOP_ALREADY_CROSSED" if not mark_protectable else "")
            if not reason:
                self._arm_initial(symbol, {**item, "known_at_ms": timestamp_ms}, index,
                                  reversal_at_open=True)
                armed = self.active.get(symbol)
                if armed is None:
                    reason = self.signal_records.get((symbol, str(signal.signal_id)), {}).get(
                        "block_reason", "REVERSAL_ADMISSION_FAILED")
            if reason:
                self._signal_status(symbol, signal, timestamp_ms, item["context"], "INVALIDATED",
                                    "RESEARCH_REVERSAL_NOT_ADMITTED:" + reason)
                self._emit(timestamp_ms, "RESEARCH_REVERSAL_REJECTED", symbol=symbol,
                           signal_id=str(signal.signal_id), reason=reason)
            else:
                self._emit(timestamp_ms, "RESEARCH_REVERSAL_ADMITTED", symbol=symbol,
                           signal_id=str(signal.signal_id), closed_campaign_id=item["closed_campaign_id"])

    def _closed_wave_window(self, symbol: str, row_index: int):
        """Reuse only overlapping already-converted immutable H1 source rows.

        The original converter, 500-bar window, and availability boundary
        are unchanged. Cache is per simulation, not persisted or shared.
        Non-overlapping/backward windows use the original full conversion.
        """
        h1 = self.data[symbol]["h1"]
        cached_index, bars = self._wave_cache[symbol]
        if cached_index != row_index or bars is None:
            start = max(0, row_index - 499)
            if bars is not None and start <= cached_index < row_index:
                previous_start = max(0, cached_index - 499)
                bars = bars[start - previous_start:] + wave_bars_from_dataframe(
                    h1.iloc[cached_index + 1:row_index + 1])
            else:
                bars = wave_bars_from_dataframe(h1.iloc[start:row_index + 1])
            self._wave_cache[symbol] = (row_index, bars)
        return bars

    def _trail(self, symbol: str, index: int, timestamp_ms: int):
        campaign = self.active.get(symbol)
        if not campaign or campaign["status"] != "OPEN":
            return
        close_rows = self.data[symbol]["h1_close_rows"]
        row_index = close_rows.get(index) if isinstance(close_rows, dict) else int(close_rows[index])
        if row_index is None or row_index < 0:
            return
        bars = self._closed_wave_window(symbol, row_index)
        try:
            current = float(self.data[symbol]["contract"]["open"][index])
            mark_open = float(self.data[symbol]["mark"]["mark_open"][index])
            if (mark_open <= campaign["stop"] if campaign["side"] == "BUY"
                    else mark_open >= campaign["stop"]):
                # The independent protective order already triggered at this
                # opening print. Leave it to the STOP execution path.
                return
            if self._check_opposition(symbol, campaign, index, timestamp_ms, bars):
                return
            mark = float(self.data[symbol]["mark"]["mark_open"][index])
            proposal = plan_williams_stop(
                campaign["side"], campaign["stop"], campaign["avg_entry"],
                campaign["initial_stop"], mark, float(self.specs[symbol]["tick"]),
                int(campaign["entry_time_ms"]), bars, window=self.trail_bars,
                fee_allowance=RISK_COST_ALLOWANCE,
            )
        except Exception as exc:
            self._emit(timestamp_ms, "TRAIL_ANALYSIS_UNAVAILABLE", symbol=symbol,
                       campaign_id=campaign["campaign_id"], error=type(exc).__name__)
            return
        # Outside the legacy analysis exception handler: a broken host adapter
        # must fail the experiment, never silently act as a valid DEFER.
        if self.stop_reviewer is not None:
            proposal = self.stop_reviewer(symbol=symbol, campaign=campaign,
                timestamp_ms=timestamp_ms, mark=mark,
                tick=float(self.specs[symbol]["tick"]), h1=bars,
                fixed_proposal=proposal)
        if not proposal:
            return
        new_stop = float(proposal["stop"])
        old_stop = float(campaign["stop"])
        tighter = new_stop > old_stop if campaign["side"] == "BUY" else new_stop < old_stop
        if tighter:
            campaign["stop"] = new_stop
            campaign["stop_source"] = str(proposal["reason"])
            campaign["stop_history"].append({
                "time_ms": timestamp_ms, "old_stop": old_stop,
                "stop": new_stop, "reason": str(proposal["reason"]),
            })
            self._emit(timestamp_ms, "PROTECTIVE_STOP_TIGHTENED", symbol=symbol,
                       campaign_id=campaign["campaign_id"], old_stop=old_stop,
                       new_stop=new_stop, reason=str(proposal["reason"]))

    def _cancel_pending_exposure(self, timestamp_ms: int, reason: str):
        for symbol, campaign in list(self.active.items()):
            pending = campaign.get("pending")
            if not pending:
                continue
            self._signal_status(symbol, pending["signal"], pending["known_at_ms"],
                                pending.get("context", {}), "CANCELLED", reason)
            if pending["kind"] == "INITIAL":
                del self.active[symbol]
            else:
                campaign["pending"] = None
            self._emit(timestamp_ms, "PENDING_EXPOSURE_CANCELLED", symbol=symbol,
                       campaign_id=campaign["campaign_id"], kind=pending["kind"], reason=reason)

    def _close_campaign(self, symbol: str, campaign: dict, raw_exit: float,
                        index: int, timestamp_ms: int, reason: str, detail: str):
        if reason == "STOP" and detail not in ("INITIAL_STRUCTURAL_STOP", "SAME_M5_BAR_AS_INITIAL_FILL"):
            reason = "STRUCTURAL_EXIT"
        exit_mechanism = "STOP_ORDER" if reason in ("STOP", "STRUCTURAL_EXIT") else "MARKET_ORDER"
        fill = exit_fill_price(raw_exit, campaign["side"], self.slippage_rate,
                               self.specs[symbol]["tick"])
        qty = float(campaign["qty"])
        # Opening exits cannot observe any subsequent bar extrema.
        if reason in ("OPPOSITE_SIGNAL", "EMERGENCY_BREAKER"):
            opening = float(self.data[symbol]["mark"]["mark_open"][index])
            self._observe_mark_excursion(campaign, (opening,), (opening,))
        gross = _sign(campaign["side"]) * qty * (fill - campaign["avg_entry"])
        fee = qty * fill * self.fee_rate
        slippage_base = raw_exit
        slip_quote = abs(fill - slippage_base) * qty
        self.balance += gross - fee
        self.total_fees += fee
        self.total_slippage += slip_quote
        campaign["fees"] += fee
        campaign["gross_realized"] += gross
        campaign["slippage_quote"] += slip_quote
        campaign["exit_time_ms"] = int(timestamp_ms)
        campaign["exit_price"] = fill
        campaign["exit_reason"] = reason
        campaign["exit_detail"] = detail
        campaign["exit_mechanism"] = exit_mechanism
        campaign["status"] = "CLOSED"
        campaign["final_net_pnl"] = campaign["gross_realized"] + campaign["funding"] - campaign["fees"]
        campaign["final_qty"] = qty
        campaign["qty"] = 0.0
        # Preserve the modeled disposition of a resting add-on when its owner
        # closes. No change to execution, terminal-signal reuse, or reserves.
        pending = campaign.get("pending")
        if pending and pending["kind"] == "ADD_ON":
            self._signal_status(symbol, pending["signal"], pending["known_at_ms"],
                                pending.get("context", {}), "CANCELLED", "CAMPAIGN_CLOSED")
            self._emit(timestamp_ms, "PENDING_EXPOSURE_CANCELLED_ON_CLOSE", symbol=symbol,
                       campaign_id=campaign["campaign_id"], signal_id=str(pending["signal"].signal_id),
                       kind="ADD_ON", reason="CAMPAIGN_CLOSED")
        campaign["pending"] = None
        if reason == "STOP":
            self.stop_count += 1
        elif reason == "STRUCTURAL_EXIT":
            self.stop_count += 1
            self.structural_exit_count += 1
        elif reason == "OPPOSITE_SIGNAL":
            self.opposite_exit_count += 1
        elif reason == "EMERGENCY_BREAKER":
            self.emergency_exit_count += 1
        summary = self._campaign_output(campaign)
        self.completed_summaries.append(summary)
        self.digest.update((_canonical(summary) + "\\n").encode())
        if self.collect:
            self.closed.append(summary)
            self.fills.append({
                "time_ms": timestamp_ms, "symbol": symbol, "campaign_id": campaign["campaign_id"],
                "purpose": "EXIT", "side": "SELL" if campaign["side"] == "BUY" else "BUY",
                "quantity": qty, "price": fill, "fee": fee, "gross_pnl": gross,
                "funding": 0.0, "slippage_quote": slip_quote, "reason": reason,
                "detail": detail, "exit_mechanism": exit_mechanism,
            })
        self._emit(timestamp_ms, "CAMPAIGN_CLOSED", symbol=symbol,
                   campaign_id=campaign["campaign_id"], reason=reason, detail=detail,
                   exit_mechanism=exit_mechanism,
                   net_pnl=campaign["final_net_pnl"], gross_pnl=gross, fees=campaign["fees"],
                   funding=campaign["funding"], exit_price=fill)
        del self.active[symbol]
        net = float(campaign["final_net_pnl"])
        if net < -1e-12:
            self.loss_streak += 1
        else:
            self.loss_streak = 0
        if self.loss_streak >= 3 and not self.loss_streak_latched:
            self.loss_streak_latched = True
            self.daily_entry_blocked = True
            self.daily_block_reason = "THREE_CONSECUTIVE_LOSSES_UTC_DAY"
            self.consecutive_loss_days.add(self.current_day)
            self._risk_event(timestamp_ms, self.daily_block_reason, symbol=symbol,
                             loss_streak=self.loss_streak, utc_day=self.current_day)
            self._cancel_pending_exposure(timestamp_ms, self.daily_block_reason)

    def _signal_digest_campaign(self, campaign: dict):
        row = self._campaign_output(campaign)
        self.digest.update((_canonical(row) + "\n").encode())

    def _campaign_output(self, campaign: dict) -> dict:
        signal = campaign["initial_signal"]
        context = campaign.get("initial_context", {})
        return {
            "campaign_id": campaign["campaign_id"], "symbol": campaign["symbol"],
            "direction": "LONG" if campaign["side"] == "BUY" else "SHORT",
            "initial_wise_man": campaign["initial_signal_type"],
            "initial_signal_id": str(signal.signal_id),
            "initial_signal_reason": str(getattr(signal, "reason", "")),
            "initial_setup_context": _canonical(getattr(signal, "setup_context", {}) or {}),
            "initial_fractal_center_time_ms": ((getattr(signal, "setup_context", {}) or {}).get("fractal_center_time_ms") if _signal_type(signal) == SignalType.FRACTAL.value else None),
            "initial_fractal_confirmation_time_ms": (int(campaign["initial_signal_time_ms"]) + H1_MS if _signal_type(signal) == SignalType.FRACTAL.value else None),
            "initial_fractal_confirmed_right_bars": 2 if _signal_type(signal) == SignalType.FRACTAL.value and (getattr(signal, "setup_context", {}) or {}).get("fractal_center_time_ms") is not None else None,
            "signal_time_ms": campaign["initial_signal_time_ms"],
            "entry_time_ms": campaign.get("entry_time_ms"),
            "exit_time_ms": campaign.get("exit_time_ms"),
            "entry_price": campaign.get("initial_entry_price"),
            "average_entry_price": campaign.get("avg_entry"),
            "exit_price": campaign.get("exit_price"),
            "initial_stop": campaign.get("initial_stop"),
            "final_stop": campaign.get("stop"),
            "stop_history": _canonical(campaign.get("stop_history", [])),
            "stop_source": campaign.get("stop_source"),
            "opposition_evidence": _canonical(campaign.get("opposition_evidence", {})),
            "opposition_advisory": _canonical(campaign.get("opposition_advisory", {})),
            "opposition_advisory_error": campaign.get("opposition_advisory_error", ""),
            "initial_risk_quote": campaign.get("initial_risk_quote"),
            "quantity": campaign.get("final_qty", campaign.get("qty")),
            "additions": campaign.get("additions", 0),
            "add_on_signal_ids": _canonical(campaign.get("signal_ids", [])[1:]),
            "gross_pnl": campaign.get("gross_realized", 0.0),
            "fees": campaign.get("fees", 0.0),
            "funding": campaign.get("funding", 0.0),
            "net_pnl": campaign.get("final_net_pnl", 0.0),
            "R_multiple": (campaign.get("final_net_pnl", 0.0) /
                          campaign.get("initial_risk_quote", 1.0)) if campaign.get("initial_risk_quote", 0) else None,
            # Legacy fields report lower bounds conditional on the modeled path.
            "MFE_usdt": campaign.get("mfe_quote", 0.0),
            "MAE_usdt": campaign.get("mae_quote", 0.0),
            "MFE_upper_usdt": campaign.get("mfe_upper_quote", 0.0),
            "MAE_upper_usdt": campaign.get("mae_upper_quote", 0.0),
            "MFE_price_lower": campaign.get("mfe_price", 0.0),
            "MAE_price_lower": campaign.get("mae_price", 0.0),
            "MFE_price_upper": campaign.get("mfe_upper_price", 0.0),
            "MAE_price_upper": campaign.get("mae_upper_price", 0.0),
            "MFE_R_lower": (campaign.get("mfe_quote", 0.0) / campaign["initial_risk_quote"]
                            if campaign.get("initial_risk_quote", 0) > 0 else None),
            "MAE_R_lower": (campaign.get("mae_quote", 0.0) / campaign["initial_risk_quote"]
                            if campaign.get("initial_risk_quote", 0) > 0 else None),
            "MFE_R_upper": (campaign.get("mfe_upper_quote", 0.0) / campaign["initial_risk_quote"]
                            if campaign.get("initial_risk_quote", 0) > 0 else None),
            "MAE_R_upper": (campaign.get("mae_upper_quote", 0.0) / campaign["initial_risk_quote"]
                            if campaign.get("initial_risk_quote", 0) > 0 else None),
            "excursion_ambiguous_intervals": campaign.get("excursion_ambiguous_intervals", 0),
            "excursion_basis": "MODEL_CONDITIONAL_MARK_PRICE_WEIGHTED_ENTRY_GROSS_UNREALIZED_BOUNDS",
            "entry_angulation_score": float(getattr(signal, "angulation_score", 0.0) or 0.0),
            "entry_h1_ao": context.get("h1_ao"),
            "entry_h1_ac": context.get("h1_ac"),
            "entry_h1_alligator": _canonical({
                "jaw": context.get("h1_jaw"), "teeth": context.get("h1_teeth"),
                "lips": context.get("h1_lips"),
                "state": context.get("h1_gator_state", "UNKNOWN"),
            }),
            "entry_h4_context": _canonical(context.get("h4", {})),
            "entry_d1_context": _canonical(context.get("d1", {})),
            "market_regime": context.get("market_regime", ""),
            "exit_reason": campaign.get("exit_reason", "OPEN_AT_END"),
            "strategic_exit_reason": (
                {"STOP": "INITIAL_STOP", "STRUCTURAL_EXIT": "TRAILING_STOP",
                 "EMERGENCY_BREAKER": "EMERGENCY_EXIT"}.get(
                     campaign.get("exit_reason"), campaign.get("exit_reason", "OPEN_AT_END"))
            ),
            "exit_mechanism": campaign.get("exit_mechanism", ""),
            "exit_detail": campaign.get("exit_detail", ""),
            "status": campaign["status"],
        }

    @staticmethod
    def _observe_mark_excursion(campaign: dict, known: tuple, possible: tuple, *, ambiguous: bool = False):
        """Bounds on gross Mark excursion for one fixed-size modeled exposure interval."""
        sign = _sign(campaign["side"])
        qty = float(campaign["qty"])
        entry = float(campaign["avg_entry"])
        if qty <= 0 or entry <= 0:
            return
        known_moves = [sign * (float(p) - entry) for p in known if math.isfinite(float(p))]
        possible_moves = known_moves + [sign * (float(p) - entry) for p in possible if math.isfinite(float(p))]
        for prefix, moves in (("", known_moves), ("upper_", possible_moves)):
            favorable = max([0.0] + moves)
            adverse = max([0.0] + [-x for x in moves])
            for kind, value in (("mfe", favorable), ("mae", adverse)):
                price_key = f"{kind}_{prefix}price"
                quote_key = f"{kind}_{prefix}quote"
                campaign[price_key] = max(campaign.get(price_key, 0.0), value)
                campaign[quote_key] = max(campaign.get(quote_key, 0.0), value * qty)
        if ambiguous:
            campaign["excursion_ambiguous_intervals"] = campaign.get("excursion_ambiguous_intervals", 0) + 1
        campaign["max_unrealized"] = campaign.get("mfe_quote", 0.0)
        campaign["min_unrealized"] = -campaign.get("mae_quote", 0.0)

    def _process_open_position(self, symbol: str, campaign: dict, index: int, timestamp_ms: int):
        contract = self.data[symbol]["contract"]
        mark = self.data[symbol]["mark"]
        opening, high, low, closing = (float(mark[k][index]) for k in
            ("mark_open", "mark_high", "mark_low", "mark_close"))
        stop = float(campaign["stop"])
        if stop_triggered(campaign["side"], stop, opening, high, low):
            at_open = opening <= stop if campaign["side"] == "BUY" else opening >= stop
            # At-open protection cannot observe any later bar extrema. An
            # intrabar STOP only establishes opening and an adverse crossing.
            self._observe_mark_excursion(campaign, (opening,) if at_open else (opening, stop),
                (opening,) if at_open else (low, high), ambiguous=not at_open)
            raw = stop_fill_raw(campaign["side"], contract["open"][index],
                                contract["high"][index], contract["low"][index],
                                contract["close"][index], opening, stop)
            detail = "INITIAL_STRUCTURAL_STOP" if campaign["stop_source"] == "INITIAL_SIGNAL" else campaign["stop_source"]
            self._close_campaign(symbol, campaign, raw, index, timestamp_ms, "STOP", detail)
            return
        pending = campaign.get("pending")
        add_hit = pending is not None and pending["kind"] == "ADD_ON" and (
            contract["high"][index] >= pending["trigger"] if campaign["side"] == "BUY"
            else contract["low"][index] <= pending["trigger"])
        if add_hit and pending.get("expires_at_ms") and timestamp_ms - M5_MS >= pending["expires_at_ms"]:
            add_hit = False
        if add_hit:
            self._observe_mark_excursion(campaign, (opening,), (low, high), ambiguous=True)
        else:
            self._observe_mark_excursion(campaign, (opening, low, high, closing), (low, high))

    def _process_pending(self, symbol: str, campaign: dict, index: int, timestamp_ms: int):
        pending = campaign.get("pending")
        if not pending:
            return
        expires = int(pending.get("expires_at_ms", 0) or 0)
        if expires and timestamp_ms - M5_MS >= expires:
            signal = pending["signal"]
            self._signal_status(symbol, signal, pending["known_at_ms"], pending.get("context", {}),
                                "EXPIRED", "PENDING_ORDER_EXPIRED")
            self.expired_count += 1
            if pending["kind"] == "INITIAL":
                del self.active[symbol]
            else:
                campaign["pending"] = None
            self._emit(timestamp_ms, "PENDING_ORDER_EXPIRED", symbol=symbol,
                       campaign_id=campaign["campaign_id"], kind=pending["kind"])
            return
        contract = self.data[symbol]["contract"]
        trigger = float(pending["trigger"])
        side = campaign["side"]
        hit = (contract["high"][index] >= trigger if side == "BUY"
               else contract["low"][index] <= trigger)
        path = None
        if pending["kind"] == "INITIAL":
            path = pending_initial_path(side, trigger, float(pending["stop"]),
                                        float(contract["open"][index]), float(contract["high"][index]),
                                        float(contract["low"][index]), policy=self.intrabar_policy)
            if path.startswith("AMBIGUOUS_"):
                self.ambiguous_initial_count += 1
                self._emit(timestamp_ms, "PENDING_ENTRY_INTRABAR_SCENARIO", symbol=symbol,
                           campaign_id=campaign["campaign_id"], scenario=path,
                           trigger=trigger, stop=float(pending["stop"]))
            if path in ("INVALIDATE", "INVALIDATE_AT_OPEN", "AMBIGUOUS_INVALIDATE_FIRST"):
                self._signal_status(symbol, pending["signal"], pending["known_at_ms"], pending.get("context", {}),
                                    "INVALIDATED", path)
                self._emit(timestamp_ms, "PENDING_ENTRY_INVALIDATED", symbol=symbol,
                           campaign_id=campaign["campaign_id"], reason=path)
                del self.active[symbol]
                return
            hit = path in ("FILL", "FILL_AT_OPEN", "AMBIGUOUS_FILL_FIRST")
        if not hit:
            return
        raw = (max(float(contract["open"][index]), trigger) if side == "BUY"
               else min(float(contract["open"][index]), trigger))
        fill = entry_fill_price(raw, trigger, side, self.slippage_rate,
                                self.specs[symbol]["tick"])
        qty = float(pending["qty"])
        fee = qty * fill * self.fee_rate
        slip_quote = abs(fill - raw) * qty
        risk_before_fill = self._fill_risk_observation(index)
        # Diagnostic C3: the observed modeled full fill is not an admission.
        # Preserve its original arm-time liability and record any increase at
        # the original tranche STOP. The existing cost allowance is unchanged.
        # The serial research simulator has no exchange partial-fill transport.
        # This is not authorization for a new cap-response/liquidation policy.
        with localcontext() as ctx:
            ctx.prec = 80
            planned = Decimal(str(pending["risk_quote"]))
            filled_qty = Decimal(str(qty))
            filled_price = Decimal(str(fill))
            original_stop = Decimal(str(pending["stop"]))
            distance = (filled_price-original_stop if side == "BUY"
                        else original_stop-filled_price)
            if (not all(x.is_finite() and x > 0 for x in
                        (planned, filled_qty, filled_price, original_stop))
                    or distance <= 0):
                raise ValueError("C3_INVALID_MODELED_FULL_FILL_RISK_INPUT")
            actual_estimate = filled_qty * (distance + filled_price * Decimal(str(RISK_COST_ALLOWANCE)))
            obligation = max(planned, actual_estimate)
        self.balance -= fee
        self.total_fees += fee
        self.total_slippage += slip_quote
        campaign["fees"] += fee
        campaign["slippage_quote"] += slip_quote
        campaign["fills"].append({"purpose": pending["kind"], "time_ms": timestamp_ms,
                                  "price": fill, "quantity": qty, "signal_id": pending["signal"].signal_id})
        if pending["kind"] == "INITIAL":
            campaign["status"] = "OPEN"
            campaign["qty"] = qty
            campaign["avg_entry"] = fill
            campaign["initial_entry_price"] = fill
            campaign["unit_qty"] = qty
            campaign["entry_time_ms"] = timestamp_ms
            campaign["entry_fee"] = fee
            self.entry_count += 1
            if pending.get("research_reversal"):
                self.reversal_fills += 1
            signal_status = "FILLED_INITIAL"
        else:
            old_qty = campaign["qty"]
            campaign["avg_entry"] = (old_qty * campaign["avg_entry"] + qty * fill) / (old_qty + qty)
            campaign["qty"] = old_qty + qty
            campaign["completed_quantities"].append(qty)
            campaign["additions"] += 1
            self.addition_count += 1
            signal_status = "FILLED_ADD_ON"
        campaign["filled_risk_commitments"].append(str(obligation))
        campaign["pending"] = None
        self._risk_event(timestamp_ms, "C3_MODELED_FULL_FILL_COMMITMENT_RECONCILED",
                         symbol=symbol, campaign_id=campaign["campaign_id"],
                         purpose=pending["kind"], planned=str(planned),
                         estimated_original_stop_loss=str(actual_estimate),
                         obligation=str(obligation), increase=str(obligation-planned),
                         original_tranche_stop=str(original_stop),
                         actual_fill_price=str(filled_price), actual_fill_qty=str(filled_qty))
        self._signal_status(symbol, pending["signal"], pending["known_at_ms"],
                            pending.get("context", {}), signal_status)
        if self.collect:
            self.fills.append({
                "time_ms": timestamp_ms, "symbol": symbol, "campaign_id": campaign["campaign_id"],
                "purpose": pending["kind"], "side": side, "quantity": qty,
                "price": fill, "fee": fee, "gross_pnl": 0.0, "funding": 0.0,
                "slippage_quote": slip_quote, "reason": "STOP_ENTRY", "detail": signal_status,
                "signal_id": str(pending["signal"].signal_id),
            })
        self._emit(timestamp_ms, "ORDER_FILLED", symbol=symbol, campaign_id=campaign["campaign_id"],
                   purpose=pending["kind"], quantity=qty, price=fill, fee=fee,
                   tranche=campaign["additions"])
        self._record_fill_risk_transition(symbol, campaign, pending, index,
                                          timestamp_ms, risk_before_fill,
                                          path == "FILL_AT_OPEN" or (pending["kind"] == "ADD_ON" and
                                          (raw == float(contract["open"][index]))))
        mark = self.data[symbol]["mark"]
        opening, high, low, closing = (float(mark[k][index]) for k in
            ("mark_open", "mark_high", "mark_low", "mark_close"))
        if pending["kind"] == "INITIAL":
            if stop_triggered(side, campaign["stop"], opening, high, low):
                # For an entry not filled at the opening print, do not use
                # that pre-entry print as a later exit price. In the adverse
                # scenario a touched Mark stop is ordered AFTER the fill;
                # the adverse contract extreme is a possible, not proven,
                # execution. The alternative only exits if the opening
                # entry or the closing Mark proves the temporal ordering.
                close_crossed = (mark["mark_close"][index] <= campaign["stop"] if side == "BUY"
                                 else mark["mark_close"][index] >= campaign["stop"])
                self._emit(timestamp_ms, "INITIAL_FILL_AND_MARK_STOP_SAME_M5",
                           symbol=symbol, campaign_id=campaign["campaign_id"],
                           scenario=self.intrabar_policy, opening_fill=path == "FILL_AT_OPEN",
                           mark_close_crossed=bool(close_crossed))
                if self.intrabar_policy == "INVALIDATION_FIRST" and path != "FILL_AT_OPEN" and not close_crossed:
                    self._observe_mark_excursion(campaign, (closing,), (low, high), ambiguous=True)
                    return
                at_open = path == "FILL_AT_OPEN"
                stop_at_open = at_open and (opening <= campaign["stop"] if side == "BUY"
                                            else opening >= campaign["stop"])
                known = ((opening,) if stop_at_open else
                         (opening, campaign["stop"]) if at_open else (campaign["stop"],))
                self._observe_mark_excursion(campaign, known,
                    (opening,) if stop_at_open else (low, high), ambiguous=not stop_at_open)
                if path == "FILL_AT_OPEN":
                    raw_exit = stop_fill_raw(side, contract["open"][index], contract["high"][index],
                                             contract["low"][index], contract["close"][index],
                                             mark["mark_open"][index], campaign["stop"])
                else:
                    raw_exit = (min(contract["low"][index], contract["close"][index]) if side == "BUY"
                                else max(contract["high"][index], contract["close"][index]))
                self._close_campaign(symbol, campaign, raw_exit, index, timestamp_ms,
                                     "STOP", "SAME_M5_BAR_AS_INITIAL_FILL")
                return
        # The modeled close follows the fill. Only an opening initial fill
        # with no exit holds the complete candle.
        if pending["kind"] == "INITIAL" and path == "FILL_AT_OPEN":
            self._observe_mark_excursion(campaign, (opening, low, high, closing), (low, high))
        else:
            self._observe_mark_excursion(campaign, (closing,), (low, high), ambiguous=True)


    def _execute_emergency_exits(self, index: int, timestamp_ms: int):
        if not self.emergency_latched:
            return
        # The research account contains only simulator-owned positions.
        # Unknown/invalid prices leave the position and its STOP under
        # supervision rather than asserting flatness.
        for symbol in self.symbols:
            campaign = self.active.get(symbol)
            if not campaign or campaign["status"] != "OPEN":
                continue
            raw = float(self.data[symbol]["contract"]["open"][index])
            if not math.isfinite(raw) or raw <= 0:
                self._emit(timestamp_ms, "EMERGENCY_EXIT_PRICE_UNAVAILABLE",
                           symbol=symbol, campaign_id=campaign["campaign_id"])
                continue
            self._close_campaign(symbol, campaign, raw, index, timestamp_ms,
                                 "EMERGENCY_BREAKER", "KILL_SWITCH_NEXT_OBSERVED_OPEN_ASSUMPTION")

    def _observe_daily_risk(self, equity: float, timestamp_ms: int, *, opening: bool = False) -> float:
        """Latch Model B from an already observable equity snapshot."""
        model_b = calculate_daily_risk_model_b(
            Decimal(str(self.daily_start_equity)), Decimal(str(equity)), Decimal("0")
        )
        loss_pct = float(model_b["loss_pct"])
        self.daily_min_equity = min(self.daily_min_equity, equity)
        self.daily_max_loss_pct = max(self.daily_max_loss_pct, loss_pct)
        if model_b["entry_blocked"] and self.current_day not in self.daily_3pct_days:
            self.daily_entry_blocked = True
            self.daily_block_reason = "DAILY_RISK_MODEL_B_3PCT"
            self.daily_3pct_days.add(self.current_day)
            self._risk_event(timestamp_ms, self.daily_block_reason,
                             baseline=self.daily_start_equity, equity=equity, loss_pct=loss_pct)
            if not opening:
                self._cancel_pending_exposure(timestamp_ms, self.daily_block_reason)
        if model_b["emergency_breaker_tripped"] and not self.emergency_latched:
            self.emergency_latched = True
            self.emergency_latched_at_ms = timestamp_ms
            self.daily_entry_blocked = True
            self.daily_block_reason = "FUTURES_DAILY_EMERGENCY_BREAKER_5PCT_LATCHED"
            self.daily_5pct_days.add(self.current_day)
            self._risk_event(timestamp_ms, self.daily_block_reason,
                             baseline=self.daily_start_equity, equity=equity, loss_pct=loss_pct)
            # Latch and cancel now; market exits are modeled at the next
            # observed bar open, never an earlier price in this closed bar.
            # No liquidity, partial-fill, transport or signed-flat proof is
            # implied by a simulated market exit.
            if not opening:
                self._cancel_pending_exposure(timestamp_ms, "EMERGENCY_BREAKER_NEW_EXPOSURE_PAUSED")
        # At an observed opening, new admissions are blocked immediately.
        # A resting order may already have crossed before a cancellation ACK.
        # Retain it through the existing M5 fill model; cancel any remainder
        # at the close. This is a conservative exposure assumption, not
        # evidence of actual cancel/fill chronology or a live protection rule.
        if not opening and self._entry_block_reason():
            self._cancel_pending_exposure(timestamp_ms, self._entry_block_reason())
        return loss_pct

    def _record_equity(self, index: int, timestamp_ms: int):
        equity = self._equity(index, "mark_close")
        loss_pct = self._observe_daily_risk(equity, timestamp_ms)
        self.peak_equity = max(self.peak_equity, equity)
        drawdown = (equity / self.peak_equity - 1.0) if self.peak_equity > 0 else 0.0
        self.max_drawdown = min(self.max_drawdown, drawdown)
        if drawdown < 0 and self.drawdown_started_ms is None:
            self.drawdown_started_ms = timestamp_ms
        elif drawdown >= 0 and self.drawdown_started_ms is not None:
            self.max_drawdown_duration_ms = max(self.max_drawdown_duration_ms,
                                                timestamp_ms - self.drawdown_started_ms)
            self.drawdown_started_ms = None
        margin = self._margin_used(index, "mark_close")
        risk = self._reserved_risk()
        margin_breach = equity > 0 and margin > equity * MAX_MARGIN_FRACTION + 1e-8
        try:
            _, _, exact_excess = self._quote_risk_snapshot(equity)
            risk_breach = exact_excess > 0
        except (ValueError, ArithmeticError, TypeError, KeyError):
            # Unknown is not proof of recovery from a previous breach.
            risk_breach = self.risk_breach_active
            self._risk_event(timestamp_ms, "PORTFOLIO_RISK_SNAPSHOT_UNVERIFIED", equity=equity)
        if margin_breach and not self.margin_breach_active:
            self.margin_cap_breach_count += 1
            self._risk_event(timestamp_ms, "PORTFOLIO_MARGIN_CAP_BREACH_AFTER_MARK_OR_FILL",
                             margin_used=margin, equity=equity, margin_pct=margin / equity * 100.0)
        if risk_breach and not self.risk_breach_active:
            self.risk_cap_breach_count += 1
            self._risk_event(timestamp_ms, "PORTFOLIO_RISK_CAP_BREACH_AFTER_FILL_OR_MARK",
                             reserved_risk=risk, equity=equity, risk_pct=risk / equity * 100.0)
        self.margin_breach_active = margin_breach
        self.risk_breach_active = risk_breach
        self.max_margin_pct = max(self.max_margin_pct, margin / equity if equity > 0 else 0.0)
        self.max_risk_pct = max(self.max_risk_pct, risk / equity if equity > 0 else 0.0)
        self._last_equity = equity
        self.digest.update((f"{timestamp_ms}|{self.balance:.12g}|{equity:.12g}|{len(self.active)}|{margin:.12g}|{risk:.12g}\n").encode())
        if self.collect:
            self.equity_rows.append({
                "time_ms": timestamp_ms, "wallet_balance": self.balance,
                "unrealized_pnl": equity - self.balance, "equity": equity,
                "drawdown_pct": drawdown * 100.0, "active_campaigns": len(self.active),
                "margin_used": margin, "margin_pct": margin / equity * 100.0 if equity > 0 else None,
                "reserved_risk": risk, "reserved_risk_pct": risk / equity * 100.0 if equity > 0 else None,
                "current_stop_risk_diagnostic": self._current_stop_risk_money(),
                "current_stop_plus_pending_risk_diagnostic": self._current_stop_risk_money() + sum(float(c["pending"]["risk_quote"]) for c in self.active.values() if c.get("pending")),
                "daily_loss_pct": loss_pct, "daily_entry_blocked": self.daily_entry_blocked,
                "emergency_latched": self.emergency_latched,
            })

    def _finalize_open(self, index: int, timestamp_ms: int):
        for symbol, campaign in list(self.active.items()):
            if campaign["status"] == "PENDING_INITIAL":
                pending = campaign.get("pending")
                if pending:
                    self._signal_status(symbol, pending["signal"], pending["known_at_ms"],
                                        pending.get("context", {}), "PENDING_AT_END", "")
            elif campaign["status"] == "OPEN":
                pending = campaign.get("pending")
                if pending:
                    self._signal_status(symbol, pending["signal"], pending["known_at_ms"],
                                        pending.get("context", {}), "PENDING_AT_END", "")
                campaign["final_net_pnl"] = campaign["gross_realized"] + campaign["funding"] - campaign["fees"]
                campaign["final_qty"] = campaign["qty"]
                campaign["exit_reason"] = "OPEN_AT_END"
                campaign["exit_detail"] = "MARK_TO_MARKET_NOT_FORCE_CLOSED"
                if self.collect:
                    self.closed.append(self._campaign_output(campaign))
                self.digest.update((_canonical(self._campaign_output(campaign)) + "\n").encode())

    def run(self, *, end_index: int | None = None) -> dict:
        if self._run_started:
            raise RuntimeError("replay instance already used; restart from fresh state")
        stop_index = len(self.timeline) if end_index is None else min(len(self.timeline), int(end_index))
        self.advance(stop_index, terminal_index=stop_index)
        return self.finish()

    def advance(self, stop_index: int, *, terminal_index: int | None = None):
        """Advance a research portfolio without finalizing open obligations.

        The terminal index is fixed on the first advance, so an artificial
        checkpoint boundary never changes BEFORE_PREVIOUS_BAR_END funding.
        A failed advance must be discarded; recover the last durable snapshot.
        """
        if getattr(self, "_advance_failed", False) or getattr(self, "_finished", False):
            raise RuntimeError("cannot advance failed or finalized replay")
        cursor = getattr(self, "_cursor", 0)
        terminal = getattr(self, "_terminal_index", None)
        if terminal is None:
            terminal = len(self.timeline) if terminal_index is None else terminal_index
        if terminal_index is not None and terminal_index != terminal:
            raise ValueError("terminal index cannot change")
        if not 0 <= cursor <= stop_index <= terminal <= len(self.timeline):
            raise ValueError("invalid replay bounds")
        self._terminal_index = terminal
        self._run_started = True
        self._advance_failed = True
        self._advance_range(cursor, stop_index, terminal)
        self._cursor = stop_index
        self._advance_failed = False

    def _advance_range(self, cursor: int, stop_index: int, terminal: int):
        for index in range(cursor, stop_index):
            timestamp_ms = int(self.timeline[index])
            self._new_day(index, timestamp_ms)
            if self.funding_boundary_policy in ("BEFORE_OPEN_ACTIONS", "BEFORE_PREVIOUS_BAR_END"):
                self._apply_funding(index, timestamp_ms, boundary=True)
            self._execute_emergency_exits(index, timestamp_ms)
            # Opening Mark Price and posted funding are observable now.
            # Newly latched emergency exits still use the next observed open.
            self._observe_daily_risk(self._equity(index, "mark_open"), timestamp_ms, opening=True)
            self._execute_reversal_admissions(index, timestamp_ms)
            # Live process() manages confirmed protection before scanner admission.
            for symbol in self.symbols:
                if timestamp_ms % H1_MS == 0:
                    current_signals = self.signals_by_index[symbol].get(index, [])
                    self._refresh_opposition_watchers(symbol, current_signals, timestamp_ms)
                    self._trail(symbol, index, timestamp_ms)
                    if current_signals:
                        # An opening exit can change wallet/equity before admission.
                        self._observe_daily_risk(self._equity(index, "mark_open"), timestamp_ms, opening=True)
                    self._handle_signals(symbol, current_signals, index, timestamp_ms)
                else:
                    self._trail(symbol, index, timestamp_ms)
            if self.funding_boundary_policy == "AFTER_OPEN_ACTIONS":
                self._apply_funding(index, timestamp_ms, boundary=True)
            # Exact interior funding events follow opening actions and precede
            # bar-end modeled fills/exits. True intrabar sequence is unresolved.
            self._apply_funding(index, timestamp_ms, boundary=False)
            # Alternative: settle next exact boundary before previous-bar end
            # mutations. The next opening mark is available at that same time.
            if self.funding_boundary_policy == "BEFORE_PREVIOUS_BAR_END" and index + 1 < terminal:
                next_time = int(self.timeline[index + 1])
                if next_time == timestamp_ms + M5_MS:
                    self._apply_funding(index + 1, next_time, boundary=True)
            # Existing protected positions are evaluated before any pending add-on.
            for symbol in self.symbols:
                campaign = self.active.get(symbol)
                if campaign and campaign["status"] == "OPEN":
                    self._process_open_position(symbol, campaign, index, timestamp_ms + M5_MS)
            # Initial and add-on STOP entries are checked on contract-price M5 OHLC.
            for symbol in self.symbols:
                campaign = self.active.get(symbol)
                if campaign and campaign.get("pending"):
                    self._process_pending(symbol, campaign, index, timestamp_ms + M5_MS)
            self._record_equity(index, timestamp_ms + M5_MS)
            self.max_active_campaigns = max(self.max_active_campaigns, len(self.active))
    def finish(self) -> dict:
        if (not self._run_started or getattr(self, "_advance_failed", False)
                or getattr(self, "_finished", False)
                or self._cursor != self._terminal_index):
            raise RuntimeError("replay is not ready for finalization")
        stop_index = self._cursor
        self._finished = True
        if self.drawdown_started_ms is not None:
            self.max_drawdown_duration_ms = max(
                self.max_drawdown_duration_ms,
                int(self.timeline[stop_index - 1]) + M5_MS - self.drawdown_started_ms,
            )
        if stop_index:
            self._finalize_open(stop_index - 1, int(self.timeline[stop_index - 1]) + M5_MS)
        final_equity = self._equity(stop_index - 1, "mark_close") if stop_index else self.initial_capital
        closed_rows = self.closed if self.collect else []
        completed = self.completed_summaries
        nets = [float(x["net_pnl"]) for x in completed]
        wins = [x for x in nets if x > 1e-12]
        losses = [x for x in nets if x < -1e-12]
        gross_positive = sum(max(0.0, float(x.get("gross_pnl", 0.0))) for x in completed)
        gross_negative = abs(sum(min(0.0, float(x.get("gross_pnl", 0.0))) for x in completed))
        net_positive = sum(wins)
        net_negative = abs(sum(losses))
        metrics = {
            "initial_capital_usdt": self.initial_capital,
            "final_wallet_balance_usdt": self.balance,
            "final_equity_usdt": final_equity,
            "final_unrealized_pnl_usdt": final_equity - self.balance,
            "total_net_pnl_usdt": final_equity - self.initial_capital,
            "closed_campaign_net_pnl_usdt": sum(nets),
            "gross_profit_usdt": gross_positive,
            "gross_loss_usdt": gross_negative,
            "commission_usdt": self.total_fees,
            "funding_usdt": self.total_funding,
            "slippage_cost_usdt": self.total_slippage,
            "return_pct": (final_equity / self.initial_capital - 1.0) * 100.0,
            "closed_campaigns": len(completed),
            "open_campaigns_at_end": sum(1 for x in self.active.values() if x["status"] == "OPEN"),
            "pending_initial_at_end": sum(1 for x in self.active.values() if x["status"] == "PENDING_INITIAL"),
            "win_rate_pct": len(wins) / len(completed) * 100.0 if completed else None,
            "profit_factor_net": net_positive / net_negative if net_negative else (None if not wins else "UNBOUNDED"),
            "profit_factor_gross": gross_positive / gross_negative if gross_negative else (None if not gross_positive else "UNBOUNDED"),
            "expectancy_usdt": float(np.mean(nets)) if nets else None,
            "average_win_usdt": float(np.mean(wins)) if wins else None,
            "average_loss_usdt": float(np.mean(losses)) if losses else None,
            "average_R_multiple": float(np.mean([float(x["R_multiple"]) for x in completed if x.get("R_multiple") is not None])) if completed else None,
            "maximum_drawdown_pct": self.max_drawdown * 100.0,
            "maximum_drawdown_duration_hours": self.max_drawdown_duration_ms / 3_600_000,
            "max_active_campaigns": self.max_active_campaigns,
            "max_margin_usage_pct": self.max_margin_pct * 100.0,
            "max_reserved_risk_pct": self.max_risk_pct * 100.0,
            "entry_fills": self.entry_count,
            "add_on_fills": self.addition_count,
            "stop_exits": self.stop_count,
            "structural_stop_exits": self.structural_exit_count,
            "opposite_signal_exits": self.opposite_exit_count,
            "opposite_policy": self.opposite_policy,
            "research_reversal_fills": self.reversal_fills,
            "research_reversals_unexecuted_at_end": len(self.reversal_requests),
            "emergency_exits": self.emergency_exit_count,
            "ambiguous_initial_cases": self.ambiguous_initial_count,
            "intrabar_scenario": self.intrabar_policy,
            "expired_pending_signals": self.expired_count,
            "replaced_pending_signals": self.replaced_count,
            "blocked_signal_decisions": self.blocked_count,
            "signals_generated": len(self.signal_records),
            "signal_status_counts": dict(__import__("collections").Counter(
                row.get("decision_status", "UNKNOWN") for row in self.signal_records.values()
            )),
            "risk_cap_breach_transitions": self.risk_cap_breach_count,
            "margin_cap_breach_transitions": self.margin_cap_breach_count,
            "daily_3pct_block_days": len(self.daily_3pct_days),
            "daily_5pct_emergency_days": len(self.daily_5pct_days),
            "three_consecutive_loss_days": len(self.consecutive_loss_days),
            "emergency_latched": self.emergency_latched,
            "emergency_latched_at_ms": self.emergency_latched_at_ms,
            "simulation_digest_sha256": self.digest.hexdigest(),
            "trail_bars": self.trail_bars,
            "fee_rate_per_side": self.fee_rate,
            "slippage_rate_per_side": self.slippage_rate,
            "risk_model": {
                "model": "B", "daily_entry_loss_limit_pct": 3.0,
                "emergency_breaker_pct": 5.0, "portfolio_risk_cap_pct": 0.6,
                "campaign_risk_cap_pct": 0.6, "per_entry_risk_cap_pct": 0.25,
                "initial_unit_risk_pct": initial_unit_risk_pct(
                    INITIAL_ENTRY_RISK_CAP_PCT, CAMPAIGN_RISK_CAP_PCT, PER_ENTRY_RISK_CAP_PCT
                ) * 100.0,
                "margin_limit_pct": 50.0, "leverage": DEFAULT_LEVERAGE,
            },
            "execution_model": {
                "entry_trigger_basis": "CONTRACT_PRICE_M5_OHLC",
                "protective_stop_trigger_basis": "MARK_PRICE_M5_OHLC",
                "stop_fill": "WORST_OBSERVED_CONTRACT_OHLC_WITH_ADVERSE_SLIPPAGE",
                "intrabar_ambiguity": self.intrabar_policy + "_CAUSAL_OHLC_SCENARIO_NOT_TRADE_SEQUENCE",
                "emergency_breaker": "LATCH_CANCEL_THEN_MARKET_EXIT_AT_NEXT_OBSERVED_OPEN_FULL_FILL_ASSUMPTION",
                "funding": "ARCHIVED_EXACT_ECONOMIC_TIMESTAMP_WITH_CAUSAL_M5_MARK_OPEN_PROXY",
                "funding_boundary_policy": self.funding_boundary_policy,
                "partial_fills": "NOT_RECONSTRUCTABLE_FROM_OHLC; NOT SIMULATED",
                "historical_contract_filters": "CURRENT_EXCHANGE_INFO_PROXY_ONLY",
                "liquidation_brackets": "HISTORICAL_BRACKETS_UNAVAILABLE; 2X DEFAULT AND 50% PORTFOLIO MARGIN CAP",
                "utc_midnight_baseline": "M5_MARK_OPEN_PROXY; NOT EXACT_1M_MARK_PRICE",
            },
        }
        if self.collect:
            self.daily_rows.append({
                "utc_day": int(self.current_day) if self.current_day is not None else None,
                "start_equity": self.daily_start_equity,
                "min_equity": self.daily_min_equity,
                "max_daily_loss_pct": self.daily_max_loss_pct,
                "entry_blocked": self.daily_entry_blocked,
                "block_reason": self.daily_block_reason,
                "loss_streak_at_close": self.loss_streak,
                "emergency_latched": self.emergency_latched,
            })
        return {
            "metrics": metrics,
            "campaigns": closed_rows,
            "signals": list(self.signal_records.values()) if self.collect else [],
            "fills": self.fills,
            "risk_events": self.risk_events,
            "events": self.events,
            "equity_curve": self.equity_rows,
            "daily": self.daily_rows,
            "digest": self.digest.hexdigest(),
        }
