"""Bidirectional Williams USD-M Futures runtime.

Canonical flow:
    closed candles -> Williams Wise-Men -> initial campaign -> conditional
    trigger -> filled Futures position -> reduce-only protection -> 1:5:4:3:2
    add-ons -> 3/5-bar structural trailing -> structural/opposite-signal exit.

Safety:
- USD-M Futures, one-way position mode, isolated margin.
- DRY_RUN defaults to true; live execution requires ALLOW_LIVE=true.
- Position sizing is based on loss to the structural stop, never on leverage.
- No fixed take-profit is used by the Williams campaign.
- Every order mutation goes through ExecutionBarrier.
- Recovery is position/order-state based, not wallet-inventory based.
"""

from __future__ import annotations

from dataclasses import dataclass, field
from datetime import datetime, timezone
from functools import wraps
import os
import time
import uuid
import math
import json
from decimal import Decimal, localcontext
from fractions import Fraction

from db import Database, DispatchEvidenceConflict
from execution_barrier import ExecutionBarrier, OrderIntent
from market_context import ContextCache


from strategy import (
    calculate_indicators,
    canonical_indicator_config_from_env,
    CANONICAL_ALLIGATOR_WARMUP_BARS,
    CANONICAL_ALLIGATOR_RAW_BARS,
)
from williams_signals import (
    extract_long_signal_specs,
    extract_short_signal_specs,
)
from williams_decision_trace import build_decision_trace
from williams_tc2_admission import (verify_tc2_order, tc2_receipt_digest,
    verify_tc2_transport_receipt)
from williams_signal_lifecycle import SignalJournal,signal_facts
from williams_profiles import extract_profile_signals,addition_signal_time_allowed,observe_edition_signals
from williams_execution_policy import EXECUTION_PROFILES,OWNED_LIFECYCLE_PROFILES,new_exposure_blocker,execution_policy_snapshot,structural_fractal,h1_signal_expiry,closed_h1_history_blocker,strategy_market_close_allowed,market_exit_blocker,tc2_opposite_exit_evidence_blocker,tc2_opposite_exit_profit_blocker,signal_age_ttl_disabled
from williams_ntd_execution import FAMILIES as NTD_FAMILIES, close_entry_bound, require_close_entry
from williams_course_campaign import course_active_context,course_next_stage,course_target
from williams_course_quantity import (course_initial_quantity,course_stage_quantity,
    course_owned_quantity_blocker,course_fill_blocker)
from williams_course_location import course_trim_proof
from williams_course_exit import (BOOK_EXIT_REASONS as COURSE_BOOK_EXIT_REASONS,
    OPPOSITE_REASONS as COURSE_OPPOSITE_REASONS, TERMINAL_REASONS as COURSE_TERMINAL_REASONS,
    course_exit_plan,course_exit_proof_blocker,course_closed_motive_handoff)
from williams_edition_rules import course_initial_protection
from williams_tc2_pyramid import (
    POLICY as TC2_PYRAMID_POLICY, initial_unit_risk_pct, require_profitable_position,
    next_tranche as tc2_next_tranche, cap_book_tranche,
)
from williams_edition_rules import TC2,NTD,COURSE,UNIFIED,PROFILES,profile_allows_source,market_on_close_reason,course_airbag_stop,course_two_fractal_stop,ntd_management_plan
from campaign_engine import CampaignEngine
from equity_breaker import EquityCircuitBreaker
from daily_risk_accounting import (
    UTC_DAY_MS, account_fingerprint, calculate_daily_risk_model_b, parse_model_b_account,
    model_b_snapshot_is_valid, reconstruct_midnight_equity,
    reverse_position_at_midnight, summarize_income_rows,
)
from campaign_model import (
    CampaignState,
    SignalRole,
    SignalSpec,
    SignalState,
    SignalType,
    TradingCampaign,
    PendingOrderRecord,
    PendingSignal,
    stop_only_reduces_risk,
)
from data import fetch_klines
from binance_client import BinanceAPIError
from binance_futures_client import BinanceFuturesClient
from trading_config import DEFAULT_FUTURES_SYMBOLS, TradingConfig
from williams_symbol_policy import new_risk_symbol_blocker
from futures_half_margin import (margin_observation, assess_half_margin,
    ExposureNotSubmittedError, HalfMarginUnknown)
from wave_engine import MultiTimeframeWaveEngine
from williams_directional_context import evaluate_direction
from williams_wave_hierarchy import (
    FRAME_MS, REQUIRED_FRAMES, WaveHierarchy, build_wave_hierarchy,
    correction_entry_context, correction_price_allowed, correction_bounds_valid, wave_bars_from_dataframe,
    suggested_analytical_frames, closed_wave_bars,
)
from williams_exit_policy import zone_trailing_activation, plan_williams_stop
from williams_scenario_lifecycle import (ScenarioSignal, scenario_opposition, assess_scenario_opposition,
    pending_tc2_level_event, pending_tc2_cancel_reason)


def canonical_alligator_raw_history_limit(configured=None):
    """Raw exchange rows needed for 500 closed Alligator bars plus the forming bar."""
    if configured is None:
        configured = os.getenv("SCANNER_KLINE_LIMIT", str(CANONICAL_ALLIGATOR_WARMUP_BARS))
    try:
        requested = int(configured)
    except (TypeError, ValueError):
        requested = CANONICAL_ALLIGATOR_WARMUP_BARS
    return min(1000, max(CANONICAL_ALLIGATOR_RAW_BARS, requested))


def closed_strategy_frame(frame, interval, now_ms):
    """Use exchange close times, including the final row if it really is closed."""
    import pandas as pd
    if "close_time" in frame.columns:
        stamps = pd.to_datetime(frame["close_time"], utc=True, errors="coerce")
        # Binance closeTime is the inclusive final millisecond, not the
        # exclusive availability boundary. Equality is still forming.
        closed = stamps < pd.Timestamp(now_ms,unit="ms",tz="UTC")
        if interval in FRAME_MS:
            if "open_time_ms" in frame.columns:
                opens = pd.to_numeric(frame["open_time_ms"],errors="coerce")
                closed &= opens.notna() & (opens > 0) & (opens + FRAME_MS[interval] <= now_ms)
            elif isinstance(frame.index,pd.DatetimeIndex):
                opens = frame.index.as_unit("ms").asi8
                closed &= (opens > 0) & (opens + FRAME_MS[interval] <= now_ms)
        return frame.loc[closed].copy()
    if "open_time_ms" in frame.columns and interval in FRAME_MS:
        stamps=pd.to_numeric(frame["open_time_ms"],errors="coerce")
        return frame.loc[stamps.notna() & (stamps>0) & (stamps+FRAME_MS[interval]<=now_ms)].copy()
    if isinstance(frame.index,pd.DatetimeIndex) and interval in FRAME_MS:
        closed = frame.index.as_unit("ms").asi8 + FRAME_MS[interval] <= now_ms
        return frame.loc[closed].copy()
    # Legacy offline fixtures without exchange timestamps are never accepted
    # by the wave hierarchy. Keep their established forming-last-row contract.
    return frame.iloc[:-1].copy() if len(frame)>1 else frame.copy()

def serialized_campaign_operation(method):
    """Keep journal changes and exchange outcomes in one account-wide operation."""
    @wraps(method)
    def locked(self, *args, **kwargs):
        with self.execution_barrier.context_cache.execution_lock:
            try:
                result=method(self, *args, **kwargs)
            except Exception as failure:
                self._record_execution_decision(method.__name__,args,None,failure)
                raise
            self._record_execution_decision(method.__name__,args,result,None)
            return result
    return locked



def _env_bool(name: str, default: bool = False) -> bool:
    """Parse the same conventional boolean values used by TradingConfig."""
    raw = os.getenv(name, str(default)).strip().lower()
    return raw in {"1", "true", "yes", "on"}


def _signal_profile_entry_block_reason(profile: str) -> str:
    profile = str(profile or "").strip().upper()
    if profile not in PROFILES:
        return "WILLIAMS_SIGNAL_PROFILE must be one of " + ", ".join(PROFILES)
    return ""


@dataclass(frozen=True)
class FuturesCandidate:
    symbol: str
    side: str
    signal: SignalSpec
    all_signals: tuple[SignalSpec, ...]
    atr_pct: float
    spread_pct: float
    htf_confirmed: bool
    score: float
    directional_context: dict = field(default_factory=dict)
    trade_mode: str = "TREND"
    correction_context: dict = field(default_factory=dict)
    wave_hierarchy: dict = field(default_factory=dict)

    def to_dict(self) -> dict:
        return {
            "symbol": self.symbol,
            "side": self.side,
            "signal": self.signal.to_dict(),
            "signal_type": self.signal.signal_type.value,
            "signal_bar_time_ms": int(self.signal.signal_bar_time_ms),
            "trigger_price": float(self.signal.trigger_price),
            "protective_reference": float(self.signal.protective_reference),
            "score": float(self.score),
            "atr_pct": float(self.atr_pct),
            "spread_pct": float(self.spread_pct),
            "htf_confirmed": bool(self.htf_confirmed),
            "directional_context": dict(self.directional_context),
            "trade_mode": self.trade_mode,
            "correction_context": dict(self.correction_context),
            "wave_hierarchy": dict(self.wave_hierarchy),
            "wise_men": [
                {
                    "signal_id": s.signal_id,
                    "signal_type": s.signal_type.value,
                    "side": s.side,
                    "signal_bar_time_ms": int(s.signal_bar_time_ms),
                    "trigger_price": float(s.trigger_price),
                }
                for s in self.all_signals
            ],
        }


def _tc2_pending_direction_head(signals):
    """Select the first attainable unconsumed STOP on ONE direction.

    For a continuous price path starting on the pending side of every level,
    BUY reaches the lowest trigger first; SELL reaches the highest first.
    This is arming geometry, NOT evidence of a trigger or fill, and says
    nothing about gaps or the ordering of opposite directions.
    """
    eligible = [s for s in signals if s.role == SignalRole.ENTRY
                and s.strategy_profile == TC2 and s.execution_semantics == "STOP_ENTRY"
                and s.side in ("BUY", "SELL")
                and math.isfinite(s.trigger_price) and s.trigger_price > 0]
    if not eligible or len({s.side for s in eligible}) != 1:
        return None
    return min(eligible, key=lambda s: (s.trigger_price if s.side == "BUY" else -s.trigger_price,
                                       s.signal_id))


def _select_tc2_initial_candidate(candidates):
    """Choose one source-eligible initial candidate per symbol, chronology first.

    Scores are secondary context evidence, never authority to bypass risk,
    exchange state or signal preflight. An exactly tied opposite pair is
    unresolved; iteration order must not decide its direction.
    """
    eligible = [c for c in candidates if c.signal.role == SignalRole.ENTRY
                and c.signal.strategy_profile == TC2]
    if not eligible:
        return None, "NO_TC2_INITIAL_CANDIDATE"
    earliest = min(c.signal.signal_bar_time_ms for c in eligible)
    first = [c for c in eligible if c.signal.signal_bar_time_ms == earliest]
    if len({c.side for c in first}) > 1 and any(not math.isfinite(c.score) for c in first):
        return None, "SIMULTANEOUS_OPPOSITE_ENTRY_RANK_UNVERIFIED"
    best_score = max(c.score if math.isfinite(c.score) else float("-inf") for c in first)
    tied = [c for c in first if (c.score if math.isfinite(c.score) else float("-inf")) == best_score]
    if len({c.side for c in tied}) > 1:
        return None, "SIMULTANEOUS_OPPOSITE_ENTRY_RANK_UNVERIFIED"
    return min(tied, key=lambda c: c.signal.signal_id), ""


def _pending_entry_preflight_reason(pending, intent, current_price: float, now_ms: int | None = None) -> str:
    """Fail closed on stale H1 evidence or a crossed/invalidated conditional entry."""
    now = int(time.time() * 1000) if now_ms is None else int(now_ms)
    if not isinstance(pending, dict):
        return "pending_signal_missing"
    signal = pending.get("signal")
    if not isinstance(signal, dict):
        return "pending_signal_payload_missing"
    if str(pending.get("state", "")).upper() != SignalState.VALIDATED.value:
        return "pending_signal_not_validated"
    if str(signal.get("signal_id", "")) != str(getattr(intent, "signal_id", "")):
        return "pending_signal_id_mismatch"
    side = str(getattr(intent, "side", "")).upper()
    if str(signal.get("side", "")).upper() != side or side not in {"BUY", "SELL"}:
        return "pending_signal_side_mismatch"
    try:
        expires_at = int(signal.get("expires_at_ms", 0) or 0)
        trigger = float(signal.get("trigger_price", 0) or 0)
        protective = float(signal.get("protective_reference", 0) or 0)
        price = float(current_price)
    except (TypeError, ValueError):
        return "pending_signal_price_or_expiry_invalid"
    profile=signal.get("strategy_profile",TC2)
    signal_type=signal.get("signal_type",signal.get("type",signal.get("family","")))
    tc2_no_age=signal_age_ttl_disabled(signal_type,profile)
    structural=structural_fractal(signal.get("signal_type",signal_type),profile)
    no_age_ttl=tc2_no_age or structural
    if tc2_no_age or (structural and expires_at==0):
        setup=signal.get("setup_context") or {}
        try:
            closed_at=int(setup.get("h1_closed_at_ms",0) or 0) if isinstance(setup,dict) else 0
        except (TypeError, ValueError, OverflowError):
            closed_at=0
        if closed_at<=0 or not 0<=now-closed_at<3_600_000:
            return "pending_h1_snapshot_stale_or_unverified"
    if tc2_no_age:
        expires_at=0
    elif expires_at<=0 and not structural:
        return "pending_signal_expiry_missing"
    if expires_at>0 and now>=expires_at:
        return "pending_signal_expired"
    signal_at=int(signal.get("signal_bar_time_ms",0) or 0)
    if signal_at>0 and not no_age_ttl and now-signal_at>=5*3_600_000:
        return "pending_h1_signal_exceeded_project_freshness_limit"
    if not all(math.isfinite(v) and v>0 for v in (trigger,protective,price)):
        return "pending_signal_trigger_stop_or_market_price_invalid"
    if side == "BUY" and price <= protective:
        return "long_setup_invalidated_before_trigger"
    if side == "SELL" and price >= protective:
        return "short_setup_invalidated_before_trigger"
    if side == "BUY" and price >= trigger:
        return "long_trigger_already_crossed; late entry blocked"
    if side == "SELL" and price <= trigger:
        return "short_trigger_already_crossed; late entry blocked"
    return ""


class FuturesWilliamsScanner:
    def __init__(self, client, *, interval: str = "1h", htf_interval: str = "4h"):
        self.client = client
        self.interval = str(interval).lower()
        self.htf_interval = str(htf_interval).lower()
        self.config = canonical_indicator_config_from_env()
        # This dependency was previously referenced by analyse() but never
        # initialized: every real symbol evaluation raised AttributeError.
        self.wave_engine = MultiTimeframeWaveEngine(
            client, base_interval=self.interval, intervals=[self.interval]
        )
        self.latest_directional_view: dict[str, dict] = {}
        self.history_readiness: dict[str, dict] = {}
        self.decision_traces: dict[str,dict] = {}
        self.latest_edition_observations: dict[str,list] = {}
        self.wave_reports: dict[str, WaveHierarchy] = {}
        # Uncoupled edition-specific NTD evidence, not executable TC2 signals.
        self.latest_ntd_research: dict[str, dict] = {}
        self.symbols: list[str] = []
        self.configured_symbols = len(DEFAULT_FUTURES_SYMBOLS)
        self.last_scan_status: dict = {
            "state": "NOT_RUN",
            "reason": None,
            "configured_symbols": self.configured_symbols,
            "evaluated_symbols": 0,
            "symbols": [],
            "failures": {},
        }

    @staticmethod
    def _tick(info: dict) -> float:
        rows = info.get("symbols", []) if isinstance(info, dict) else []
        if not rows:
            return 0.0
        filters = {
            f.get("filterType"): f
            for f in rows[0].get("filters", [])
            if isinstance(f, dict)
        }
        return float((filters.get("PRICE_FILTER") or {}).get("tickSize", "0") or 0)

    def universe(self, limit: int = len(DEFAULT_FUTURES_SYMBOLS)) -> list[str]:
        # Never auto-discover or rank an unrestricted contract list for trading.
        # The approved fifteen-symbol list is a separate, explicit acceptance input.
        default_symbols = DEFAULT_FUTURES_SYMBOLS
        raw = os.getenv("FUTURES_APPROVED_SYMBOLS", "").strip()
        approved = (
            [item.strip().upper() for item in raw.split(",")]
            if raw else list(default_symbols)
        )
        self.last_universe_error = None
        self.symbols = []
        self.configured_symbols = len(approved)
        if len(approved) != len(DEFAULT_FUTURES_SYMBOLS) or any(not item for item in approved):
            self.last_universe_error = "FUTURES_APPROVED_SYMBOLS must contain exactly 15 unique symbols"
            return []
        if len(set(approved)) != len(DEFAULT_FUTURES_SYMBOLS):
            self.last_universe_error = "FUTURES_APPROVED_SYMBOLS contains duplicate symbols"
            return []
        if any(not item.isalnum() or not item.endswith("USDT") for item in approved):
            self.last_universe_error = "FUTURES_APPROVED_SYMBOLS contains an invalid USDⓈ-M USDT symbol"
            return []
        if tuple(approved) != DEFAULT_FUTURES_SYMBOLS:
            self.last_universe_error = (
                "FUTURES_APPROVED_SYMBOLS must match the canonical fifteen-symbol Futures universe"
            )
            return []

        info = self.client.exchange_info()
        rows = info.get("symbols", []) if isinstance(info, dict) else []
        exchange = {
            str(row.get("symbol", "")).upper(): row
            for row in rows
            if isinstance(row, dict)
        }
        for symbol in approved:
            row = exchange.get(symbol)
            if row is None:
                self.last_universe_error = f"Approved symbol is absent from USDⓈ-M exchangeInfo: {symbol}"
                return []
            if (
                str(row.get("status", "")).upper() != "TRADING"
                or str(row.get("quoteAsset", "")).upper() != "USDT"
                or str(row.get("contractType", "")).upper() != "PERPETUAL"
            ):
                self.last_universe_error = f"Approved symbol is not a trading USDⓈ-M USDT perpetual: {symbol}"
                return []
            filters = {
                str(item.get("filterType", "")).upper(): item
                for item in row.get("filters", [])
                if isinstance(item, dict)
            }
            if not filters.get("PRICE_FILTER") or not filters.get("LOT_SIZE") or not (
                filters.get("MIN_NOTIONAL") or filters.get("NOTIONAL")
            ):
                self.last_universe_error = f"Required exchange filters are missing for {symbol}"
                return []

        # Keep approved order stable; the limit argument can never add or remove symbols.
        # Expose the configured universe for diagnostics even when some symbols
        # have no current entry signal.
        self.symbols = list(approved)
        return list(approved)

    def _spread(self, symbol: str) -> float:
        row = self.client.book_ticker(symbol)
        bid = float(row.get("bidPrice", 0) or 0)
        ask = float(row.get("askPrice", 0) or 0)
        if bid <= 0 or ask <= 0 or ask < bid:
            return float("inf")
        return (ask - bid) / bid

    def _htf(self, symbol: str) -> tuple[bool, bool]:
        """Closed D1/H4 context flags; H1 TC2 signals remain the entry decision."""
        if not _env_bool("REQUIRE_HTF_CONFIRMATION", True):
            return True, True

        def closed_context(frame_name: str):
            frame = fetch_klines(self.client, symbol, frame_name, limit=canonical_alligator_raw_history_limit())
            now = int(time.time()*1000)+int(getattr(self.client,"time_offset_ms",0))
            closed = closed_strategy_frame(frame,frame_name,now)
            if len(closed) < CANONICAL_ALLIGATOR_WARMUP_BARS:
                return None
            # A contiguous but shifted, stale or malformed HTF series is
            # not evidence of direction. It must not influence candidate rank.
            try:
                bars = wave_bars_from_dataframe(closed)
                if len(closed_wave_bars(bars,frame_name,now)) != len(closed):
                    return None
            except (ValueError,TypeError,KeyError,OverflowError):
                return None
            indicators = calculate_indicators(closed, self.config)
            last = indicators.iloc[-1]
            bullish = bool(last.get("bullish_alligator", False)) and float(last.get("ao", 0) or 0) > 0
            bearish = bool(last.get("bearish_alligator", False)) and float(last.get("ao", 0) or 0) < 0
            return bullish, bearish

        daily = closed_context("1d")
        four_hour = closed_context("4h")
        # Missing context is UNKNOWN. Keep both H1 directions eligible; the caller records
        # this as unconfirmed context rather than using it as an entry veto.
        if daily is None or four_hour is None:
            return False, False
        d1_bull, d1_bear = daily
        h4_bull, h4_bear = four_hour
        # D1/H4 provide directional context for diagnostics and ranking only.
        # Neither timeframe is a mandatory confirmation or veto for an H1 TC2 entry.
        # No M15/M5 entry path.
        return h4_bull and not d1_bear, h4_bear and not d1_bull

    def wave_hierarchy(self, symbol: str, h1_frame=None, *, refresh=False) -> WaveHierarchy:
        now = int(time.time()*1000) + int(getattr(self.client, "time_offset_ms", 0))
        cutoff = now // FRAME_MS["15m"] * FRAME_MS["15m"]
        previous = self.wave_reports.get(symbol)
        if previous is not None and previous.as_of == cutoff and not refresh:
            return previous
        frames, failures = {}, {}
        for frame_name in REQUIRED_FRAMES:
            try:
                frame = h1_frame if frame_name == "1h" and h1_frame is not None else fetch_klines(
                    self.client, symbol, frame_name, limit=240)
                frames[frame_name] = wave_bars_from_dataframe(frame)
            except (ValueError, TypeError, KeyError, OverflowError) as exc:
                failures[frame_name] = str(exc)
            except Exception as exc:
                failures[frame_name] = type(exc).__name__ + ": " + str(exc)
        report = build_wave_hierarchy(frames, cutoff)
        for recommended in suggested_analytical_frames(report):
            if recommended in frames:
                continue
            try:
                frames[recommended] = wave_bars_from_dataframe(fetch_klines(self.client,symbol,recommended,limit=240))
            except Exception as exc:
                failures[recommended] = type(exc).__name__ + ": " + str(exc)
        report = build_wave_hierarchy(frames,cutoff)
        report.frame_errors.update(failures)
        self.wave_reports[symbol] = report
        return report

    def analyse(self, symbol: str) -> list[FuturesCandidate]:
        symbol = str(symbol).upper()
        self.last_signal_profile_error = None
        self.decision_traces.pop(symbol, None)
        self.latest_directional_view.pop(symbol, None)
        self.latest_edition_observations.pop(symbol, None)
        self.latest_ntd_research.pop(symbol, None)
        readiness = {"state":"NOT_VERIFIED", "reason":"HISTORY_NOT_READ",
                     "raw_count":0, "closed_count":0, "attempts":0}
        self.history_readiness[symbol] = readiness

        def blocked(reason):
            self.last_signal_profile_error = reason
            readiness.update(state="BLOCKED", reason=reason)
            self.decision_traces[symbol] = {"state":"ANALYSIS_FAILED","reason":reason,
                                            "books":[],"can_place_orders":False}
            return []

        info = self.client.exchange_info(symbol)
        tick = self._tick(info)
        if not math.isfinite(tick) or tick <= 0:
            return blocked("SYMBOL_TICK_UNVERIFIED")

        requested_limit = (canonical_alligator_raw_history_limit() if self.interval == "1h"
                           else max(180, int(os.getenv("SCANNER_KLINE_LIMIT", "220"))))
        def load(limit):
            readiness["attempts"] += 1
            raw = fetch_klines(self.client, symbol, self.interval, limit=limit)
            now = int(time.time()*1000)+int(getattr(self.client,"time_offset_ms",0))
            bars = closed_strategy_frame(raw,self.interval,now)
            readiness.update(raw_count=len(raw),closed_count=len(bars),requested_limit=limit)
            return raw,bars
        try:
            frame,closed = load(requested_limit)
            # One bounded recovery read, isolated to the affected symbol.
            # Do not synthesize candles or reduce the source warmup.
            if self.interval == "1h" and requested_limit < 1000 and (
                    len(frame)<CANONICAL_ALLIGATOR_RAW_BARS or
                    len(closed)<CANONICAL_ALLIGATOR_WARMUP_BARS):
                frame,closed = load(1000)
        except Exception as exc:
            readiness["error_type"] = type(exc).__name__
            return blocked("HISTORY_FETCH_FAILED")
        if self.interval == "1h" and (len(frame)<CANONICAL_ALLIGATOR_RAW_BARS or
                len(closed)<CANONICAL_ALLIGATOR_WARMUP_BARS):
            return blocked("H1_HISTORY_WARMUP_INSUFFICIENT")
        if self.interval != "1h" and len(closed)<110:
            return blocked("HISTORY_WARMUP_INSUFFICIENT")
        readiness.update(state="DEPTH_READY",reason=None)
        ind = calculate_indicators(closed, self.config)
        # Do not mix NTD fifth-dimension entries into TC2 exchange order gate.
        # A diagnostic error must not abort existing position protection.
        try:
            from williams_ntd_research import ntd_five_dimensions_research
            self.latest_ntd_research[symbol] = ntd_five_dimensions_research(
                symbol, ind, self.interval, tick)
        except Exception as exc:
            self.latest_ntd_research[symbol] = {
                "mode":"NTD_FIVE_DIMENSIONS_RESEARCH_ONLY",
                "can_place_orders":False,"reason":"NTD_RESEARCH_DIAGNOSTIC_ERROR",
                "error_type":type(exc).__name__,
            }
        # A wave hypothesis must not prevent a source-valid closed-H1 setup.
        # Fail closed on H1 itself, independently of optional wave/HTF observers.
        if self.interval == "1h":
            try:
                source_bars = wave_bars_from_dataframe(closed)
                source_error = closed_h1_history_blocker(source_bars,
                    int(time.time()*1000)+int(getattr(self.client,"time_offset_ms",0)))
                if not source_error and any(
                    not all(math.isfinite(x) for x in (bar.o,bar.h,bar.l,bar.c,bar.v))
                    or min(bar.o,bar.l,bar.c)<=0 or bar.h<max(bar.o,bar.c,bar.l)
                    or bar.l>min(bar.o,bar.c) or bar.v<0 for bar in source_bars):
                    source_error = "H1_OHLC_UNVERIFIED"
            except Exception:
                source_error = "H1_HISTORY_UNVERIFIED"
            if source_error:
                return blocked(source_error)
        readiness.update(state="READY",reason=None)
        observer_errors = {}
        try:
            wave_snapshot = self.wave_engine.build_snapshot(self.interval,closed,degree="EXECUTION")
        except Exception as exc:
            wave_snapshot = None
            observer_errors["wave_snapshot"] = type(exc).__name__
        point_zero_confirmed = bool(getattr(wave_snapshot,"point_zero_confirmed",False))
        point_zero_score = int(getattr(wave_snapshot,"point_zero_score",0) or 0)

        profile = os.getenv("WILLIAMS_SIGNAL_PROFILE",UNIFIED).strip().upper()
        profile_block_reason = _signal_profile_entry_block_reason(profile)
        if profile_block_reason:
            self.last_signal_profile_error = profile_block_reason
            return []
        execution_source_errors={}
        try:
            if profile_allows_source(profile, TC2):
                long_specs = extract_long_signal_specs(
                    symbol,
                    ind,
                    timeframe=self.interval,
                    tick_size=tick,
                    point_zero_confirmed=point_zero_confirmed,
                    point_zero_score=point_zero_score,
                    # Point zero belongs to the research context, not TC2 admission.
                    require_point_zero_for_reversal=False,
                )
                short_specs = extract_short_signal_specs(
                    symbol,
                    ind,
                    timeframe=self.interval,
                    tick_size=tick,
                    point_zero_confirmed=point_zero_confirmed,
                    point_zero_score=point_zero_score,
                    # Point zero belongs to the research context, not TC2 admission.
                    require_point_zero_for_reversal=False,
                )
            else:
                long_specs=[];short_specs=[]
        except Exception as exc:
            long_specs=[];short_specs=[]
            execution_source_errors[TC2]=type(exc).__name__
        try:
            if profile_allows_source(profile,NTD):
                long_specs+=extract_profile_signals(symbol,ind,profile=NTD,side="LONG",timeframe=self.interval,tick_size=tick)
                short_specs+=extract_profile_signals(symbol,ind,profile=NTD,side="SHORT",timeframe=self.interval,tick_size=tick)
        except Exception as exc:
            execution_source_errors[NTD]=type(exc).__name__
        long_specs=[s for s in long_specs if s.strategy_profile not in execution_source_errors]
        short_specs=[s for s in short_specs if s.strategy_profile not in execution_source_errors]
        observed,observations=observe_edition_signals(symbol,ind,timeframe=self.interval,tick_size=tick)
        for observation in observations:
            if observation["profile"] in execution_source_errors:
                observation.update(state="ANALYSIS_FAILED",error_type=execution_source_errors[observation["profile"]])
        self.latest_edition_observations[symbol]=observations
        raw_signals=list({s.signal_id:s for s in [*observed,*long_specs,*short_specs]}.values())
        trace_bars=wave_bars_from_dataframe(ind) if {"open","high","low","close","volume"}.issubset(ind.columns) else []
        try:
            hierarchy = self.wave_hierarchy(symbol,frame)
            hierarchy_payload = hierarchy.to_dict()
        except Exception as exc:
            hierarchy = None
            observer_errors["wave_hierarchy"] = type(exc).__name__
            hierarchy_payload = {"state":"ANALYSIS_FAILED","can_place_orders":False,
                                 "error_type":type(exc).__name__}
        def last_value(name):
            col=next((n for n in (name+"_current",name+"_shifted",name) if n in ind),None)
            return float(ind[col].iloc[-1]) if col else float("nan")
        try:
            self.decision_traces[symbol]=build_decision_trace(symbol,profile,trace_bars,int(time.time()*1000),
                {name:last_value(name) for name in ("ao","ac","jaw","teeth","lips")},raw_signals,hierarchy_payload)
            failed={o["profile"]:o for o in observations if o["state"]=="ANALYSIS_FAILED"}
            for book in self.decision_traces[symbol]["books"]:
                if book["profile"] in failed:
                    book.update(state="ANALYSIS_FAILED",error_type=failed[book["profile"]]["error_type"])
        except Exception as exc:
            observer_errors["decision_trace"]=type(exc).__name__
            self.decision_traces[symbol]={"state":"ANALYSIS_FAILED","books":[],"can_place_orders":False}
        self.decision_traces[symbol]["edition_observations"]=observations
        self.decision_traces[symbol]["observer_errors"]=observer_errors
        observer=getattr(self,"signal_observer",None)
        if observer:
            try:observer(symbol,signal_facts(raw_signals,trace_bars,FRAME_MS[self.interval]))
            except Exception:pass  # Diagnostics cannot alter trading decisions.
        atr = float(
            (closed["high"] - closed["low"]).rolling(
                max(5, int(os.getenv("ATR_PERIOD", "14")))
            ).mean().iloc[-1]
            or 0
        )
        price = float(closed.iloc[-1]["close"] or 0)
        atr_pct = atr / price if price > 0 else 1.0
        # ATR percentage is diagnostic: no source-defined TC2 volatility cutoff.
        # Keep malformed/nonpositive data rejected; the structural signal,
        # protective stop, financial risk and exchange gates remain authoritative.
        if not math.isfinite(atr) or atr <= 0 or not math.isfinite(price) or price <= 0:
            return []

        # STOP_MARKET is armed now but executes on a FUTURE contract-price
        # breakout. Today's bid/ask cannot price that future fill, so a wide
        # scanner quote is an observation, never a structural TC2 entry veto.
        # Keep missing metadata visible without failing the entire H1 scan.
        try:
            spread_pct = self._spread(symbol)
            if not (0 <= spread_pct < float("inf")):
                spread_pct = -1.0
        except Exception:
            spread_pct = -1.0

        if self.interval=="1h":
            history_error=closed_h1_history_blocker(trace_bars,int(time.time()*1000)+int(getattr(self.client,"time_offset_ms",0)))
            if history_error:
                self.last_signal_profile_error=history_error
                return []
        self.last_signal_profile_error = None
        try:
            long_htf, short_htf = self._htf(symbol)
        except Exception as exc:
            long_htf, short_htf = False, False
            observer_errors["higher_timeframe"] = type(exc).__name__
        # Rank only existing, valid Williams triggers. Failure of an optional
        # observation must not fabricate a signal or a direction preference.
        contexts = {}
        for side, htf_ok in (("LONG",long_htf),("SHORT",short_htf)):
            try:
                contexts[side]=evaluate_direction(side=side,snapshot=wave_snapshot,
                    last_indicator=ind.iloc[-1],closed_bar_count=len(ind),
                    htf_confirmed=htf_ok).to_dict()
            except Exception as exc:
                observer_errors["directional_context_"+side]=type(exc).__name__
                contexts[side]={"side":side,"alignment":"UNKNOWN","score_adjustment":0.0,
                    "calibration_status":"ANALYSIS_FAILED","can_place_orders":False}
        self.latest_directional_view[symbol] = contexts
        out: list[FuturesCandidate] = []

        for side, specs, htf_ok in (
            (side,[s for s in specs if s.strategy_profile==source],htf)
            for side,specs,htf in (("LONG",long_specs,long_htf),("SHORT",short_specs,short_htf))
            for source in EXECUTION_PROFILES
        ):
            if side == "LONG" and not _env_bool("ALLOW_LONG", True):
                continue
            if side == "SHORT" and not _env_bool("ALLOW_SHORT", True):
                continue
            if not specs:
                continue
            signal_pool = [
                s for s in specs
                if s.side == ("BUY" if side == "LONG" else "SELL")
            ]
            if not signal_pool:
                continue
            # A flat campaign may start only from a Wise-Man ENTRY signal.
            # TC2 three-price-bar setups are continuation add-ons and are still
            # surfaced to an existing campaign, but can never open a new one.
            initial_pool = [s for s in signal_pool if s.role == SignalRole.ENTRY]
            # Preserve every source candidate in all_signals. In a single
            # direction the closest pending STOP dominates farther levels,
            # regardless of which Wise Man formed first. The final source and
            # exchange gates still reject consumed/crossed/invalid levels.
            head = _tc2_pending_direction_head(initial_pool)
            signal = head if head is not None else min(initial_pool or signal_pool,
                key=lambda s: (s.signal_bar_time_ms, s.created_at_ms))
            try:
                correction = correction_entry_context(hierarchy, side, signal.signal_bar_time_ms, signal.signal_type.value)
            except Exception as exc:
                correction = {"allowed": False, "reason": "ANALYSIS_FAILED", "error_type": type(exc).__name__}
            if signal.strategy_profile == TC2:
                correction = dict(correction, observation_only=True)
            # Keep both-direction signals visible to the campaign
            # manager. D1/H4 context is not an initial-entry, exit or add-on gate.
            age_bonus = max(
                0.0,
                20.0 - max(0, int((int(time.time() * 1000) - signal.signal_bar_time_ms) / 60000))
            )
            freshness = age_bonus / 20.0
            type_bonus = {
                SignalType.REVERSAL: 3.0,
                SignalType.SUPER_AO: 2.0,
                SignalType.FRACTAL: 1.0,
                SignalType.AO_TWIN_PEAKS: 3.0,
                SignalType.AO_SAUCER: 2.0,
                SignalType.AO_ZERO_LINE: 1.0,
                SignalType.AC_SIGNAL: 1.5,
                SignalType.ZONE_ADD_ON: 1.0,
            }.get(signal.signal_type, 0.0)
            score = 60.0 + freshness * 20.0 + type_bonus
            if signal.alligator_awake:
                score += 10.0
            # Bounded, explainable, explicitly uncalibrated structure overlay.
            # Existing signal expiry, protective stops, Futures Risk Engine and
            # campaign state machine stay authoritative; D1/H4 remain context only.
            score += float(contexts[side]["score_adjustment"])
            out.append(
                FuturesCandidate(
                    symbol=symbol,
                    side=side,
                    signal=signal,
                    all_signals=tuple(signal_pool),
                    atr_pct=atr_pct,
                    spread_pct=spread_pct,
                    htf_confirmed=bool(htf_ok),
                    score=max(0.0, min(100.0, score)),
                    directional_context=contexts[side],
                    trade_mode="CORRECTION" if signal.strategy_profile != TC2 and correction["allowed"] else "TREND",
                    correction_context=correction,
                    wave_hierarchy=hierarchy_payload,
                )
            )
        return out

    def scan(self) -> list[FuturesCandidate]:
        result: list[FuturesCandidate] = []
        self.latest_directional_view = {}
        self.history_readiness = {}
        self.last_scan_status = {
            "state": "RUNNING",
            "reason": None,
            "configured_symbols": 0,
            "evaluated_symbols": 0,
            "symbols": [],
            "failures": {},
        }
        profile = os.getenv("WILLIAMS_SIGNAL_PROFILE",UNIFIED).strip().upper()
        if profile not in PROFILES:
            self.last_scan_status = {
                "state": "BLOCKED",
                "reason": "INVALID_WILLIAMS_SIGNAL_PROFILE",
                "signal_profile": profile,
                "configured_symbols": self.configured_symbols,
                "evaluated_symbols": 0,
            }
            return []
        symbols = self.universe()
        if len(symbols) != len(DEFAULT_FUTURES_SYMBOLS):
            self.last_scan_status = {
                "state": "BLOCKED",
                "reason": self.last_universe_error or "FUTURES_UNIVERSE_NOT_EXACTLY_FIFTEEN",
                "configured_symbols": self.configured_symbols,
                "evaluated_symbols": 0,
            }
            return []
        self.symbols = list(symbols)
        evaluated = []
        failures = {}
        for symbol in symbols:
            try:
                result.extend(self.analyse(symbol))
                evaluated.append(symbol)
            except Exception as exc:
                failures[symbol] = type(exc).__name__
                self.latest_directional_view[symbol] = {"error": type(exc).__name__}
        # Prioritize higher-quality, fresher candidates; never let an old
        # signal consume an available campaign slot before a current one.
        result.sort(key=lambda c: (-c.score, -c.signal.signal_bar_time_ms, c.symbol, c.side))
        self.last_scan_status = {
            "state": "COMPLETE" if len(evaluated) == len(symbols) else "PARTIAL",
            "reason": None if len(evaluated) == len(symbols) else "ONE_OR_MORE_SYMBOL_EVALUATIONS_FAILED",
            "configured_symbols": len(symbols),
            "evaluated_symbols": len(evaluated),
            "symbols": evaluated,
            "failures": failures,
            "directional_context": dict(self.latest_directional_view),
            "decision_traces":dict(self.decision_traces),
            "history_readiness":dict(self.history_readiness),
            "execution_policy":execution_policy_snapshot(),
            "edition_observations":dict(self.latest_edition_observations),
            "wave_hierarchy": {s: r.to_dict() for s,r in self.wave_reports.items()},
        }
        return result


def active_campaign_slot_count(open_symbols, pending_symbols):
    """Count distinct campaign slots, including unfilled pending entries.

    A pending add-on belongs to an already-counted open campaign and must not
    consume a second slot. A pending initial entry is a campaign and does.
    """
    opened = {str(symbol).strip().upper() for symbol in open_symbols if str(symbol).strip()}
    pending = {str(symbol).strip().upper() for symbol in pending_symbols if str(symbol).strip()}
    return len(opened | pending)


class FuturesWilliamsRuntime:
    """Production-facing bidirectional Williams Futures runtime."""

    is_futures_runtime = True

    def __init__(self, api_key=None, api_secret=None, testnet=None, context_cache=None):
        self.config = TradingConfig.from_env()
        self.symbol = os.getenv("SYMBOL", self.config.symbols[0]).upper()
        self.interval = self.config.execution_timeframe
        self.htf_interval = os.getenv("HTF_INTERVAL", "4h").strip().lower()
        if self.htf_interval != "4h":
            raise ValueError("HTF_INTERVAL must be H4 for the canonical Williams campaign")
        self.position_fraction = float(os.getenv("FUTURES_MAX_MARGIN_FRACTION", "0.25"))
        self.stop_pct = 0.02
        self.target_pct = 0.0
        self.poll_seconds = max(5, int(os.getenv("POLL_SECONDS", "20")))
        self.risk_per_trade_pct = self.config.risk_per_trade_pct
        self.max_daily_loss_pct = self.config.max_daily_loss_pct
        # Futures policy has NO arbitrary daily trade-count cutoff; use 3% / 3 consecutive losses.
        self.max_trades_day = 0
        self.max_consecutive_losses = self.config.max_consecutive_losses
        # A profitable exit or one/two losses may not impose an unstated 30-minute risk pause.
        self.cooldown_minutes = 0
        self.min_risk_reward = 0.0
        self.atr_period = self.config.atr_period
        self.max_atr_pct = self.config.max_atr_pct
        self.max_spread_pct = self.config.max_spread_pct
        self.recovered = False
        self.preflight_report = None
        self.dry_run = self.config.dry_run
        self.active_symbol = self.symbol
        self._last_auto_scan = 0.0

        self.db = Database(
            os.getenv("WILLIAMS_DB_PATH")
            or os.getenv("DB_PATH")
            or "data/trader.sqlite3"
        )
        self.context_cache = context_cache or ContextCache()
        self.execution_barrier = ExecutionBarrier(self.context_cache, self.db)
        self.client = BinanceFuturesClient(
            api_key if api_key is not None else os.getenv("BINANCE_API_KEY", ""),
            api_secret if api_secret is not None else os.getenv("BINANCE_API_SECRET", ""),
            testnet=(
                _env_bool("TESTNET", True)
                if testnet is None else bool(testnet)
            ),
        )
        self.db.state_set("active_symbol", self.symbol)

        self.engine = CampaignEngine(
            self.db,
            portfolio_risk_limit_pct=self.config.max_total_risk_pct,
            campaign_risk_limit_pct=self.config.campaign_risk_limit_pct,
            initial_risk_fraction_of_campaign=(
                self.config.initial_entry_risk_pct /
                max(self.config.campaign_risk_limit_pct, 1e-12)
            ),
        )
        self.scanner = FuturesWilliamsScanner(
            self.client,
            interval=self.interval,
            htf_interval=self.htf_interval,
        )
        self.scanner.signal_observer=lambda symbol,facts: SignalJournal(self.db).observe(symbol,facts,
            int(time.time()*1000)+int(getattr(self.client,"time_offset_ms",0)),self.config.entry_time_policy)
        self.auto_scan_symbols = []
        self.symbols = list(self.config.symbols)
        self.max_open_positions = self.config.max_open_positions
        self.max_total_risk_pct = self.config.max_total_risk_pct
        self.max_risk_per_trade_pct = self.config.risk_per_trade_pct
        self.scan_workers = 1
        self.wave_top_n = 0
        self.liquidity_preselect = int(os.getenv("FUTURES_SCAN_TOP_N", "40"))
        self._locks: set[str] = set()
        self._leverage_confirmations: dict[str, dict] = {}
        self.equity_breaker = EquityCircuitBreaker(self.max_daily_loss_pct)

    # Compatibility API used by the existing backend/cockpit.
    def notify(self, message: str):
        self.db.log_event("INFO", "runtime_notification", str(message))

    def state(self, symbol=None):
        symbol = str(symbol or self.symbol).upper()
        return self.db.state_get(f"position_state:{symbol}", "FLAT")

    def _set_state(self, symbol, state):
        symbol = str(symbol).upper()
        self.db.state_set(f"position_state:{symbol}", state)
        self.db.state_set("position_state", state)
        self.db.state_set("active_symbol", symbol)

    def open_trades(self):
        return self.db.open_trades()

    def open_positions(self):
        return self.open_trades()

    def unresolved_symbols(self):
        rows = self.db.conn.execute(
            "SELECT key,value FROM bot_state WHERE key LIKE 'position_state:%'"
        ).fetchall()
        blocked={str(row["key"]).split(":",1)[1] for row in rows
                 if str(row["value"]).upper()=="RECONCILE_REQUIRED"}
        blocked.update(str(row["key"]).split(":",1)[1] for row in self.db.conn.execute(
            "SELECT key FROM bot_state WHERE key GLOB 'entry_fill_audit:*' OR key GLOB 'entry_fill_conflict:*' OR key GLOB 'exit_financial_conflict:*'"))
        blocked.update(row[0] for row in self.db.conn.execute("SELECT DISTINCT c.symbol FROM exit_financial_state f JOIN campaigns c ON c.campaign_id=f.campaign_id WHERE f.applied=0 OR f.reason!=''"))
        blocked.update(row[0] for row in self.db.conn.execute("SELECT DISTINCT symbol FROM retired_financial_rechecks WHERE reason!=''"))
        return sorted(blocked)

    def _pending_entries(self):
        rows = self.db.conn.execute(
            "SELECT key,value FROM bot_state WHERE key LIKE 'entry_client_order_id:%'"
        ).fetchall()
        return [
            (str(row["key"]).split(":", 1)[1].upper(), str(row["value"]))
            for row in rows
        ]

    def _pending_exits(self):
        rows = self.db.conn.execute(
            "SELECT key,value FROM bot_state WHERE key LIKE 'exit_client_order_id:%'"
        ).fetchall()
        return [
            (str(row["key"]).split(":", 1)[1].upper(), str(row["value"]))
            for row in rows
        ]

    def _equity(self) -> float:
        account = self.client.account()
        try:
            return max(
                float(account.get("totalWalletBalance", 0) or 0)
                + float(account.get("totalUnrealizedProfit", 0) or 0),
                0.0,
            )
        except Exception:
            return max(float(account.get("availableBalance", 0) or 0), 0.0)

    def _available_margin(self) -> float:
        account = self.client.account()
        return max(float(account.get("availableBalance", 0) or 0), 0.0)

    def available_quote(self):
        return self._available_margin()

    def reserved_risk_quote(self):
        return float(self.engine.portfolio_reserved_risk_quote())

    def _portfolio_available_risk_pct(self, equity=None) -> float:
        """Return unreserved portfolio risk capacity as a fraction of equity."""
        equity = float(self._equity() if equity is None else equity)
        if equity <= 0:
            return 0.0
        capacity = equity * max(0.0, float(self.max_total_risk_pct))
        reserved = float(self.engine.portfolio_reserved_risk_quote())
        return max(0.0, (capacity - reserved) / equity)

    def _daily_entry_guard(self):
        """Block new risk on proven daily drawdown or three consecutive losses."""
        # The second entry-only stop is THREE CONSECUTIVE verified losing
        # closes, not three arbitrary losses with winning trades in between.
        # The session is exchange UTC; after the streak reaches three, keep
        # the entry block for the remainder of that UTC day even if an earlier
        # protected position later exits at a profit.
        recent = self.db.conn.execute(
            "SELECT pnl, exit_time FROM trades WHERE exit_time IS NOT NULL "
            "AND exit_time >= date('now') ORDER BY exit_time ASC, id ASC"
        ).fetchall()
        verified_pnl = []
        for row in recent:
            try:
                value = float(row["pnl"])
            except (TypeError, ValueError):
                return False, "FUTURES_LOSS_STREAK_PNL_UNKNOWN"
            if not math.isfinite(value):
                return False, "FUTURES_LOSS_STREAK_PNL_UNKNOWN"
            verified_pnl.append(value)
        streak = 0
        hard_pause = False
        for value in verified_pnl:
            streak = streak + 1 if value < 0 else 0
            if streak >= 3:
                hard_pause = True
        if hard_pause:
            return False, "MAX_CONSECUTIVE_LOSSES reached: 3"

        if self.max_consecutive_losses and streak >= self.max_consecutive_losses:
            return False, f"MAX_CONSECUTIVE_LOSSES reached: {streak}"

        return self._daily_model_b_entry_guard()

    def _financial_account_identity(self):
        """Refresh signed account evidence before admitting or retiring risk."""
        credential=account_fingerprint(self.client.api_key)
        alias=self.client.signed_account_alias_digest()
        return self.db.bind_signed_financial_identity(credential,alias)

    def _cumulative_observation_identity(self):
        # Recording a positive fill/protecting it must not depend on a new
        # balance request. The fresh signed identity is required at retirement.
        return self.db.known_financial_observation_identity(account_fingerprint(self.client.api_key))

    def _daily_model_b_entry_guard(self):
        """Use full UTC-midnight portfolio equity; never double-count fee/funding rows."""
        try:
            identity = self._financial_account_identity()
            window_start = int(time.time() * 1000) + int(getattr(self.client, "time_offset_ms", 0))
            account = self.client.account()
            account_window_end = int(time.time() * 1000) + int(getattr(self.client, "time_offset_ms", 0))
            _, _, current_equity = parse_model_b_account(account)

            now_ms = account_window_end
            day_start_ms = now_ms - (now_ms % UTC_DAY_MS)
            today = datetime.fromtimestamp(day_start_ms / 1000, tz=timezone.utc).date().isoformat()
            snapshot_key = f"futures_daily_risk_model_b_snapshot:{day_start_ms}"
            stored = self.db.state_get(snapshot_key)
            positions = None
            if stored is None:
                positions = self.client.position_risk()
                window_end = int(time.time() * 1000) + int(getattr(self.client, "time_offset_ms", 0))
            else:
                window_end = account_window_end
            if window_end < day_start_ms or window_start > window_end:
                raise ValueError("FUTURES_MODEL_B_EXCHANGE_TIME_WINDOW_INVALID")

            income_rows = self.client.income_history(day_start_ms, window_end)
            # Preserve exact signed account postings before classification. No
            # allocation to a campaign and no additional equity adjustment.
            self.db.record_account_income_window(identity,day_start_ms,window_end,income_rows)
            income_summary = summarize_income_rows(
                income_rows, day_start_ms=day_start_ms, end_ms=window_end,
                snapshot_window_start_ms=window_start,
                snapshot_window_end_ms=window_end,
            )

            if stored is None:
                positions_by_symbol = {}
                for row in positions:
                    symbol = str(row.get("symbol", "")).strip().upper()
                    if not symbol or symbol in positions_by_symbol:
                        raise ValueError("FUTURES_MODEL_B_POSITION_IDENTITY_INVALID")
                    positions_by_symbol[symbol] = row
                symbols = set(DEFAULT_FUTURES_SYMBOLS)
                symbols.update(positions_by_symbol)
                symbols.update(income_summary["symbols"])
                trades_by_symbol = {}
                mark_prices = {}
                for symbol in sorted(symbols):
                    trades = self.client.user_trades_history(symbol, day_start_ms, window_end)
                    trades_by_symbol[symbol] = trades
                    position = positions_by_symbol.get(
                        symbol, {"positionAmt": "0", "entryPrice": "0"}
                    )
                    midnight_qty, midnight_entry = reverse_position_at_midnight(
                        position.get("positionAmt", "0"), position.get("entryPrice", "0"),
                        trades, symbol=symbol, day_start_ms=day_start_ms,
                        snapshot_window_start_ms=window_start,
                        snapshot_window_end_ms=window_end,
                    )
                    if midnight_qty != 0:
                        mark_rows = self.client.mark_price_klines(
                            symbol, "1m", day_start_ms, day_start_ms + 59_999, 1
                        )
                        if len(mark_rows) != 1 or int(mark_rows[0][0]) != day_start_ms:
                            raise ValueError(f"{symbol}: exact UTC-midnight Mark Price candle unavailable")
                        mark_prices[symbol] = str(mark_rows[0][1])
                snapshot = reconstruct_midnight_equity(
                    account, positions, income_rows, trades_by_symbol, mark_prices,
                    day_start_ms=day_start_ms,
                    snapshot_window_start_ms=window_start,
                    snapshot_window_end_ms=window_end,
                    account_identity=identity, symbols=symbols,
                )
                snapshot_json = json.dumps(snapshot, sort_keys=True, separators=(",", ":"))
                with self.db.transaction():
                    existing = self.db.state_get(snapshot_key)
                    if existing is not None and existing != snapshot_json:
                        raise ValueError("FUTURES_MODEL_B_BASELINE_WRITE_CONFLICT")
                    self.db.state_set(snapshot_key, snapshot_json)
            else:
                try:
                    snapshot = json.loads(stored)
                except (TypeError, ValueError) as exc:
                    raise ValueError("FUTURES_MODEL_B_BASELINE_JSON_INVALID") from exc
                if not model_b_snapshot_is_valid(
                    snapshot, day_start_ms=day_start_ms, account_identity=identity
                ):
                    raise ValueError("FUTURES_MODEL_B_BASELINE_IDENTITY_OR_SCHEMA_MISMATCH")

            wallet_reason=self.db.record_account_wallet_reconciliation(identity,day_start_ms,window_end,account)
            result = calculate_daily_risk_model_b(
                snapshot["equity_at_midnight_usdt"],
                current_equity,
                income_summary["capital_flow"],
            )
            allowed, reason = self.equity_breaker.check_model_b(
                self.db, current_equity, snapshot["equity_at_midnight_usdt"],
                income_summary["capital_flow"], complete=True,
                account_identity=identity,
                expected_account_identity=snapshot["account_fingerprint"],
                today=today,
            )
            if result["emergency_breaker_tripped"]:
                # The native Android runtime owns exchange-side flattening. The
                # Python shadow runtime durably latches the same 5% emergency
                # condition and refuses all further exposure.
                self.db.state_set("kill_switch_latched", "true")
                self.db.state_set("entry_admission_paused", "true")
                return False, "FUTURES_DAILY_EMERGENCY_BREAKER_5PCT_LATCHED"
            if wallet_reason:
                return False, wallet_reason
            return allowed, reason
        except Exception as exc:
            return False, "FUTURES_DAILY_MODEL_B_UNKNOWN: " + str(exc)

    def _filters(self, symbol):
        info = self.client.exchange_info(symbol)
        rows = [row for row in info.get("symbols", [])
                if isinstance(row, dict) and str(row.get("symbol", "")).upper() == str(symbol).upper()]
        if len(rows) != 1:
            raise RuntimeError(f"{symbol}: Futures symbol not found")
        return {
            f.get("filterType"): f
            for f in rows[0].get("filters", [])
            if isinstance(f, dict)
        }

    def _tick(self, symbol):
        return float((self._filters(symbol).get("PRICE_FILTER") or {}).get("tickSize", "0") or 0)

    def _normalize_price(self, symbol, price, *, upward=False):
        tick = self._tick(symbol)
        if tick <= 0:
            raise RuntimeError(f"{symbol}: missing Futures tickSize")
        from decimal import Decimal, ROUND_CEILING, ROUND_FLOOR
        q = Decimal(str(price)) / Decimal(str(tick))
        rounding = ROUND_CEILING if upward else ROUND_FLOOR
        return float(q.to_integral_value(rounding=rounding) * Decimal(str(tick)))

    def _normalize_qty(self, symbol, qty):
        f = self._filters(symbol)
        lot = f.get("LOT_SIZE") or f.get("MARKET_LOT_SIZE") or {}
        step = float(lot.get("stepSize", "0") or 0)
        minimum = float(lot.get("minQty", "0") or 0)
        maximum = float(lot.get("maxQty", "0") or 0)
        if not all(math.isfinite(v) for v in (step,minimum,maximum)) or step<=0 or minimum<0 or maximum<0:
            raise RuntimeError("Invalid Futures LOT_SIZE quantity grid")
        market=f.get("MARKET_LOT_SIZE") or {}
        market_step=Decimal(str(market.get("stepSize",0) or 0))
        if market_step>0:
            lot_step=Decimal(str(step))
            scale=10**max(0,-lot_step.as_tuple().exponent,-market_step.as_tuple().exponent)
            step=float(Decimal(math.lcm(int(lot_step*scale),int(market_step*scale)))/Decimal(scale))
            minimum=max(minimum,float(market.get("minQty",0) or 0))
            market_max=float(market.get("maxQty",0) or 0)
            if market_max>0:maximum=min(maximum,market_max) if maximum>0 else market_max
        if step <= 0:
            raise RuntimeError(f"{symbol}: missing Futures stepSize")
        value = float(self.client.decimal_floor(qty, step))
        if maximum > 0:
            value = min(value, float(self.client.decimal_floor(maximum, step)))
        if value < minimum:
            return 0.0
        return value

    def _course_quantity_grid(self,symbol):
        filters=self._filters(symbol)
        return ((filters.get("LOT_SIZE") or {}).get("stepSize",0),
                (filters.get("MARKET_LOT_SIZE") or {}).get("stepSize",0))

    def _record_course_entry_stage_fill(self,campaign,order,position,cid,*,addition):
        """Protection and actual exposure survive a partial/unproved Course fill.

        Stage authority does not: bind it to this intent's exact signed fill,
        rather than reconstructing a unit from the current position on restart.
        """
        if campaign.tags.get("strategy_profile")!=COURSE:return
        plan=campaign.tags.get("course_plan") or {}
        proposal=campaign.tags.get("course_pending_add_quantity" if addition else "course_initial_quantity") or {}
        blocker="COURSE_EXACT_QUANTITY_PROPOSAL_UNVERIFIED"
        try:
            expected=campaign.tags.get("course_pending_add_client_id" if addition else "course_initial_client_id",
                campaign.tags.get("pending_order_client_id"))
            if expected!=cid:
                raise RuntimeError("COURSE_QUANTITY_FILL_OWNER_MISMATCH")
            actual_id=order.get("actualOrderId")
            actual=self.client.get_order(campaign.symbol,order_id=actual_id) if actual_id and str(actual_id)!="0" else order
            # Conditional child identity is attributed through the signed algo
            # parent above; a parent ACK cannot stand in for this actual fill.
            expected_client=actual.get("clientOrderId","") if actual_id else cid
            blocker=course_fill_blocker(proposal,actual,position,campaign.symbol,campaign.side,
                expected_client_id=expected_client,expected_order_id=actual_id or order.get("orderId"),protection_verified=True)
            if not blocker:
                if proposal.get("from_stage")!=(plan.get("stage","") if addition else ""):
                    raise RuntimeError("COURSE_QUANTITY_FILL_STAGE_CHANGED")
                if addition and str(plan.get("unit_quantity"))!=str(proposal.get("unit_quantity")):
                    # Decimal spelling may differ, its actual value must not.
                    if Decimal(str(plan.get("unit_quantity")))!=Decimal(proposal["unit_quantity"]):
                        raise RuntimeError("COURSE_QUANTITY_FILL_UNIT_CHANGED")
                plan.update(stage=proposal["stage"],unit_quantity=proposal["unit_quantity"],
                    unit_is_actual=True,unit_basis="CONFIRMED_INITIAL_FILL")
                if "w3_to_w1_ratio" in proposal:plan["w3_to_w1_ratio"]=proposal["w3_to_w1_ratio"]
                campaign.tags["course_plan"]=plan
                receipts=campaign.tags.setdefault("course_stage_fills",[])
                if not any(r.get("client_id")==cid for r in receipts):
                    receipts.append({"source":"SIGNED_EXACT_COURSE_STAGE_FILL","client_id":cid,
                        "order_id":str(actual.get("orderId")),"stage":proposal["stage"],
                        "quantity":proposal["quantity"],"target_quantity":proposal["target_quantity"],
                        "unit_quantity":proposal["unit_quantity"]})
                campaign.tags.pop("course_quantity_blocker",None)
                if addition:
                    for key in ("course_pending_add_stage","course_pending_add_target","course_pending_add_quantity","course_pending_add_client_id"):
                        campaign.tags.pop(key,None)
                return
        except Exception as exc:
            blocker=str(exc) if str(exc).startswith("COURSE_") else "COURSE_SIGNED_STAGE_FILL_UNAVAILABLE"
        campaign.tags["course_quantity_blocker"]=blocker

    def _full_market_close_qty(self, symbol, qty):
        value = Decimal(str(qty))
        if not value.is_finite() or value <= 0:
            raise RuntimeError("full close requires a positive finite exchange quantity")
        filters = self._filters(symbol)
        if "LOT_SIZE" not in filters:
            raise RuntimeError("cannot verify full close without LOT_SIZE")
        for kind in ("LOT_SIZE", "MARKET_LOT_SIZE"):
            lot = filters.get(kind)
            if not lot:
                continue
            step = Decimal(str(lot.get("stepSize", "0")))
            minimum = Decimal(str(lot.get("minQty", "0")))
            maximum = Decimal(str(lot.get("maxQty", "0")))
            if (not all(x.is_finite() and x >= 0 for x in (step, minimum, maximum))
                    or kind == "LOT_SIZE" and step <= 0):
                raise RuntimeError(f"invalid {kind} for full close")
            if (step > 0 and value % step != 0) or value < minimum or (maximum > 0 and value > maximum):
                raise RuntimeError(f"full close violates {kind}; refusing a rounded partial close")
        return float(value)

    def _min_notional(self, symbol):
        f = self._filters(symbol)
        row = f.get("MIN_NOTIONAL") or f.get("NOTIONAL") or {}
        return float(row.get("notional", row.get("minNotional", 0)) or 0)

    def _ensure_symbol_config(self, symbol):
        symbol = str(symbol).upper()
        leverage = self.config.leverage_for(symbol)
        position = self._position(symbol)
        amount = float(position.get("positionAmt", "nan"))
        if not math.isfinite(amount):
            raise RuntimeError("Invalid position amount before leverage configuration")
        pending_entry = amount == 0 and bool(self.db.state_get(f"entry_client_order_id:{symbol}"))
        if amount != 0 or pending_entry:
            # Do not change the margin policy of an existing campaign after a
            # restart/config edit. Exits and protection remain independent.
            # V3 positionRisk does not supply leverage/marginType. Read the
            # current signed symbolConfig instead of assuming V2 fields exist.
            configuration = self.client.symbol_configuration(symbol)
            if (str(configuration.get("marginType", "")).upper() != "ISOLATED"
                    or str(configuration.get("leverage", "")) != str(leverage)):
                raise RuntimeError("FUTURES_LEVERAGE_ACTIVE_POSITION_MISMATCH: reconcile before adding exposure")
            self._leverage_confirmations[symbol] = configuration
            return
        self.client.set_margin_type(symbol, self.config.futures_margin_type)
        response = self.client.set_leverage(symbol, leverage)
        if (not isinstance(response, dict) or response.get("symbol") != symbol
                or type(response.get("leverage")) is not int or response.get("leverage") != leverage
                or not math.isfinite(float(response.get("maxNotionalValue", "nan")))
                or float(response["maxNotionalValue"]) <= 0):
            raise RuntimeError("Binance did not confirm requested Futures leverage")
        configuration = self.client.symbol_configuration(symbol)
        if (str(configuration.get("marginType", "")).upper() != "ISOLATED"
                or str(configuration.get("leverage", "")) != str(leverage)):
            raise RuntimeError("Binance symbol configuration does not match requested isolated leverage")
        self._leverage_confirmations[symbol] = configuration

    def _validate_entry_leverage(self, symbol, qty, entry, stop, side):
        from futures_leverage import validate_isolated_leverage
        position = self._position(symbol)
        amount = float(position.get("positionAmt", "nan"))
        position_entry = float(position.get("entryPrice", 0) or 0)
        if (not math.isfinite(amount) or not math.isfinite(position_entry)
                or (amount != 0 and position_entry <= 0)):
            raise RuntimeError("Invalid position before leverage risk assessment")
        if (side not in {"BUY", "SELL"} or (side == "BUY" and stop >= entry)
                or (side == "SELL" and stop <= entry)
                or (amount != 0 and ((amount > 0) != (side == "BUY")))):
            raise RuntimeError("FUTURES_LEVERAGE_DIRECTION_MISMATCH: position or structural stop conflicts with entry")
        # Add-ons must fit the combined exposure's tier, not just the new order.
        total_qty = qty + abs(amount)
        average_entry = (qty * entry + abs(amount) * position_entry) / total_qty
        confirmed = self._leverage_confirmations.get(symbol, {})
        maximum = float(confirmed.get("maxNotionalValue", "nan"))
        if not math.isfinite(maximum) or maximum <= total_qty * max(average_entry, entry, stop):
            raise RuntimeError("FUTURES_LEVERAGE_NOTIONAL_CAP: confirmed symbol limit is insufficient or unknown")
        costs = 2.0 * float(os.getenv("FEE_BUFFER_PER_SIDE_PCT", "0.001")) + float(
            os.getenv("RISK_SLIPPAGE_BUFFER_PCT", "0.0015")
        )
        validate_isolated_leverage(
            self.client.leverage_brackets(symbol), symbol, self.config.leverage_for(symbol),
            total_qty * average_entry, average_entry, stop, costs,
            float(os.getenv("FUTURES_LIQUIDATION_BUFFER_PCT", "0.01")),
        )

    def _preflight(self):
        report = {"ready": False, "environment": "TESTNET" if self.client.testnet else "LIVE", "checks": {}, "details": {}}
        if not self.client.api_key or not self.client.api_secret:
            report["checks"]["credentials"] = "FAIL"
            report["details"]["reason"] = "missing Binance API credentials"
            return report
        try:
            if not self.client.testnet and not self.config.allow_live:
                report["checks"]["live_permission"] = "FAIL"
                report["details"]["reason"] = "LIVE Futures requires ALLOW_LIVE=true"
                return report
            report["checks"]["live_permission"] = "PASS" if self.client.testnet or self.config.allow_live else "FAIL"

            self.client.sync_time()
            report["checks"]["server_time"] = "PASS"
            self.client.ping()
            report["checks"]["api_reachable"] = "PASS"

            account = self.client.account()
            report["checks"]["futures_account"] = (
                "PASS" if account.get("status", "TRADING") == "TRADING" else "FAIL"
            )
            if report["checks"]["futures_account"] != "PASS":
                return report
            try:
                self._financial_account_identity()
            except Exception as exc:
                report["checks"]["financial_account_identity"]="FAIL"
                report["details"]["reason"]=str(exc)
                return report
            report["checks"]["financial_account_identity"]="PASS"

            # Production Futures runtime uses one-way + single-asset mode.
            # Both are account-wide settings and must be changed only when
            # there are no existing positions/orders.
            try:
                multi_mode = self.client.get_multi_assets_mode()
                multi_assets = bool(multi_mode.get("multiAssetsMargin", False))
            except Exception as exc:
                report["checks"]["multi_assets_mode"] = "FAIL"
                report["details"]["reason"] = f"cannot verify Multi-Assets Mode: {type(exc).__name__}: {exc}"
                return report
            if multi_assets:
                existing_positions = [
                    p for p in (self.client.position_risk() or [])
                    if abs(float(p.get("positionAmt", 0) or 0)) > 0
                ]
                existing_orders = self.client.open_orders()
                if existing_positions or existing_orders:
                    report["checks"]["multi_assets_mode"] = "FAIL"
                    report["details"]["reason"] = "Multi-Assets Mode active with existing position/orders"
                    return report
                if self.dry_run:
                    report["checks"]["multi_assets_mode"] = "FAIL"
                    report["details"]["reason"] = "DRY_RUN will not mutate Futures account mode"
                    return report
                self.client.set_multi_assets_mode_single()
                multi_assets = bool(
                    self.client.get_multi_assets_mode().get("multiAssetsMargin", False)
                )
            report["checks"]["multi_assets_mode"] = "PASS" if not multi_assets else "FAIL"
            if multi_assets:
                return report

            mode = self.client.get_position_mode()
            dual = bool(mode.get("dualSidePosition", False))
            if dual:
                existing_positions = [
                    p for p in (self.client.position_risk() or [])
                    if abs(float(p.get("positionAmt", 0) or 0)) > 0
                ]
                if existing_positions or self.client.open_orders():
                    report["checks"]["position_mode"] = "FAIL"
                    report["details"]["reason"] = "Hedge Mode active with existing position/orders"
                    return report
                if self.dry_run:
                    report["checks"]["position_mode"] = "FAIL"
                    report["details"]["reason"] = "DRY_RUN will not mutate Futures account mode"
                    return report
                self.client.set_position_mode_one_way()
                mode = self.client.get_position_mode()
                dual = bool(mode.get("dualSidePosition", False))
            report["checks"]["position_mode"] = "PASS" if not dual else "FAIL"
            if dual:
                return report

            managed_symbols = {
                str(x["symbol"]).upper()
                for x in self.db.open_campaigns()
                if str(x.get("state", "")).upper() not in {"CLOSED", "FLAT"}
            }
            foreign_positions = []
            for position in self.client.position_risk() or []:
                amount = abs(float(position.get("positionAmt", 0) or 0))
                symbol = str(position.get("symbol", "")).upper()
                if amount > 0 and symbol not in managed_symbols:
                    foreign_positions.append({
                        "symbol": symbol,
                        "positionAmt": position.get("positionAmt"),
                        "positionSide": position.get("positionSide"),
                    })
            if foreign_positions:
                report["checks"]["foreign_positions"] = "FAIL"
                report["details"]["foreign_positions"] = foreign_positions
                return report
            report["checks"]["foreign_positions"] = "PASS"

            unknown_orders = []
            for order in self.client.open_orders() or []:
                cid = str(order.get("clientOrderId", ""))
                if not cid.startswith("WILLF_"):
                    unknown_orders.append({
                        "symbol": order.get("symbol"),
                        "orderId": order.get("orderId"),
                        "clientOrderId": cid,
                        "type": order.get("type"),
                    })
            if unknown_orders:
                report["checks"]["foreign_orders"] = "FAIL"
                report["details"]["foreign_orders"] = unknown_orders
                return report
            report["checks"]["foreign_orders"] = "PASS"

            info = self.client.exchange_info(self.symbol)
            if not info.get("symbols"):
                report["checks"]["exchange_info"] = "FAIL"
                return report
            report["checks"]["exchange_info"] = "PASS"
            report["checks"]["market_mode"] = "USD_M_FUTURES"
            report["details"]["leverage"] = self.config.futures_leverage
            report["details"]["symbol_leverages"] = {s: self.config.leverage_for(s) for s in self.config.symbols}
            report["details"]["margin_type"] = self.config.futures_margin_type
            report["details"]["one_way_mode_required"] = self.config.futures_force_one_way
            report["details"]["allow_long"] = self.config.allow_long
            report["details"]["allow_short"] = self.config.allow_short
            report["ready"] = True
            return report
        except Exception as exc:
            report["checks"]["runtime"] = "FAIL"
            report["details"]["reason"] = f"{type(exc).__name__}: {exc}"
            return report

    def setup(self):
        self.preflight_report = self._preflight()
        if not self.preflight_report.get("ready"):
            raise RuntimeError("FUTURES SAFETY GATE BLOCKED: " + str(self.preflight_report))
        self.recover()
        self.recovered = True
        self.notify(
            f"Williams Futures READY | TESTNET={self.client.testnet} | "
            f"LONG={self.config.allow_long} SHORT={self.config.allow_short} | "
            f"LEVERAGE={self.config.futures_leverage} | "
            f"MARGIN={self.config.futures_margin_type} | ONE_WAY={self.config.futures_force_one_way}"
        )

    def _position(self, symbol):
        return self.client.position(symbol)

    @staticmethod
    def _signed_position_qty(position):
        return float(position.get("positionAmt", 0) or 0)

    def _active_campaign(self, symbol):
        rows = self.db.conn.execute(
            "SELECT campaign_id FROM campaigns WHERE symbol=? "
            "AND state NOT IN ('CLOSED','FLAT') ORDER BY updated_at DESC LIMIT 1",
            (str(symbol).upper(),),
        ).fetchall()
        if not rows:
            return None
        return self.engine.load_campaign(str(rows[0]["campaign_id"]))

    def _position_matches(self, campaign, position):
        qty = self._signed_position_qty(position)
        expected = float(campaign.position_qty or 0)
        if not math.isfinite(qty) or not math.isfinite(expected) or position.get("positionSide", "BOTH") != "BOTH":
            return False
        if expected <= 0:
            return abs(qty) <= 1e-12
        try:
            entry = float(position["entryPrice"])
            expected_entry = float(campaign.average_entry_price)
            if not (math.isfinite(entry) and math.isfinite(expected_entry) and entry > 0 and
                    math.isclose(entry, expected_entry, rel_tol=1e-8, abs_tol=1e-8)):
                return False
        except (KeyError, TypeError, ValueError):
            return False
        if campaign.side == "BUY":
            return qty > 0 and math.isclose(qty, expected, rel_tol=1e-12, abs_tol=1e-12)
        return campaign.side == "SELL" and qty < 0 and math.isclose(abs(qty), expected, rel_tol=1e-12, abs_tol=1e-12)

    def _liquidation_guard(self, campaign, position):
        return self._liquidation_status(campaign, position) == "PASS"

    def _liquidation_status(self, campaign, position, stop=None):
        from futures_leverage import liquidation_protection_status
        return liquidation_protection_status(campaign.side,
            campaign.current_stop_price if stop is None else stop,
            position.get("liquidationPrice"), os.getenv("FUTURES_LIQUIDATION_BUFFER_PCT", "0.01"))

    def _record_liquidation_status(self, campaign, status):
        campaign.tags["liquidation_guard_status"] = status
        campaign.tags["liquidation_guard_audited_at_ms"] = int(time.time() * 1000)
        if status == "UNKNOWN":
            campaign.reconciliation_state = "REQUIRED"
            campaign.health = "RED"
        self.db.save_campaign(campaign)
        self._set_state(campaign.symbol, "RECONCILE_REQUIRED" if status == "UNKNOWN" else "OPEN")

    def _fail_safe_flatten(self, campaign, reason):
        """Flatten when the structural stop cannot safely sit before liquidation."""
        symbol = campaign.symbol
        # The exit revalidates exact ownership at the execution boundary. Latching
        # RECONCILE_REQUIRED before it would block the very reduce-only close.
        try:
            if reason.startswith("LIQUIDATION_GUARD") and self._liquidation_status(campaign, self._position(symbol)) != "UNSAFE":
                raise RuntimeError("Liquidation breach is no longer confirmed; automatic exit blocked")
            return self._exit_market(campaign, reason, risk_emergency=True)
        finally:
            # The known position may be flat, but the protection/liquidation fault
            # still requires reconciliation before accepting another entry.
            self._set_state(symbol, "RECONCILE_REQUIRED")

    def _record_trade_if_missing(self, campaign, order, avg, qty):
        symbol = campaign.symbol
        if self.db.open_trade(symbol) is not None:
            return
        self.db.save_trade(
            entry_time=datetime.fromtimestamp(
                int(order.get("transactTime", order.get("time", int(time.time() * 1000))) or 0) / 1000,
                tz=timezone.utc,
            ).isoformat(),
            symbol=symbol,
            side="LONG" if campaign.side == "BUY" else "SHORT",
            entry_price=avg,
            quantity=qty,
            entry_order_id=str(order.get("orderId", "")),
            entry_client_order_id=str(order.get("clientOrderId", "")),
            stop_price=float(campaign.current_stop_price),
            take_profit_price=None,
            risk_pct=float(campaign.open_risk_quote / max(self._equity(), 1e-12)) * 100.0,
            fees=0.0,
        )

    def _require_entry_time(self):
        now=int(time.time()*1000)+int(getattr(self.client,"time_offset_ms",0))
        if not self.config.entry_time_policy.allows(now):
            raise RuntimeError("ENTRY_TIME_POLICY_BLOCKED: "+str(self.config.entry_time_policy.to_dict()))

    def _require_new_risk_controls(self):
        for flag in ("kill_switch_latched", "entry_admission_paused"):
            if str(self.db.state_get(flag, "false")).strip().lower() not in {"false", "0", ""}:
                raise RuntimeError(f"New Futures exposure blocked: {flag}")

    def _futures_pre_submit_checks(self, intent):
        """Final exchange-state checks immediately before a Futures mutation."""
        if intent.purpose.upper() in {"CAMPAIGN_ENTRY", "CAMPAIGN_ADD_ON"}:
            blocker = new_risk_symbol_blocker(intent.symbol)
            if blocker:
                raise RuntimeError(blocker)
        if not intent.campaign_id:
            return

        campaign = self.engine.load_campaign(intent.campaign_id)
        if campaign is None:
            raise RuntimeError(f"{intent.symbol}: campaign {intent.campaign_id} not found")
        safety_management = intent.purpose in {"CAMPAIGN_FLAT_CLEANUP", "CAMPAIGN_CANCEL_ENTRY", "CAMPAIGN_EXIT", "CAMPAIGN_PROTECTION", "CAMPAIGN_TRAIL"}
        if campaign.state == CampaignState.RECONCILE_REQUIRED and not safety_management:
            raise RuntimeError(f"{intent.symbol}: campaign requires reconciliation")
        if campaign.symbol != intent.symbol or campaign.side != intent.side and intent.purpose.upper() in {
            "CAMPAIGN_ENTRY", "CAMPAIGN_ADD_ON"
        }:
            raise RuntimeError(f"{intent.symbol}: order/campaign direction mismatch")

        purpose = intent.purpose.upper()
        if purpose in {"CAMPAIGN_ENTRY","CAMPAIGN_ADD_ON"}:self._require_entry_time()
        if purpose in {"CAMPAIGN_ENTRY","CAMPAIGN_ADD_ON"}:
            profile=getattr(campaign,"tags",{}).get("strategy_profile",TC2)
            if not profile_allows_source(os.getenv("WILLIAMS_SIGNAL_PROFILE",UNIFIED).strip().upper(),profile):
                raise RuntimeError("WILLIAMS_SOURCE_CHANGED_BEFORE_SUBMISSION")
            if profile==NTD:
                self._revalidate_ntd_signal(campaign,intent)
        if purpose == "CAMPAIGN_CANCEL_ENTRY":
            if campaign.tags.get("pending_order_client_id") != intent.client_order_id:
                raise RuntimeError("Entry cancellation lacks durable campaign ownership")
            order = self.client.get_order(intent.symbol, orig_client_order_id=intent.client_order_id,
                conditional=campaign.tags.get("pending_order_type","STOP_MARKET")!="MARKET")
            if (order.get("clientOrderId") != intent.client_order_id or order.get("symbol") != intent.symbol
                    or order.get("side") != campaign.side):
                raise RuntimeError("Entry cancellation exchange identity does not match campaign")
            return

        position = self._position(intent.symbol)
        pos_qty = abs(self._signed_position_qty(position))

        if purpose == "CAMPAIGN_FLAT_CLEANUP":
            if not math.isfinite(pos_qty) or pos_qty != 0:
                raise RuntimeError("campaign cleanup requires an exchange-confirmed flat position")
            return

        if purpose == "CAMPAIGN_ENTRY":
            if new_exposure_blocker(getattr(campaign,"tags",{}).get("strategy_profile",TC2)):
                raise RuntimeError("WILLIAMS_SOURCE_OBSERVATION_ONLY")
            if campaign.state != CampaignState.ENTRY_PENDING:
                raise RuntimeError(
                    f"{intent.symbol}: entry mutation from invalid campaign state {campaign.state.value}"
                )
            if pos_qty > 0:
                raise RuntimeError(
                    f"{intent.symbol}: campaign entry blocked because a Futures position already exists"
                )
            if intent.side == "BUY" and not self.config.allow_long:
                raise RuntimeError("LONG entries are disabled by configuration")
            if intent.side == "SELL" and not self.config.allow_short:
                raise RuntimeError("SHORT entries are disabled by configuration")
            if campaign.tags.get("strategy_profile", TC2) != TC2 and campaign.tags.get("trade_mode") == "CORRECTION":
                checked = correction_entry_context(self.scanner.wave_hierarchy(intent.symbol, refresh=True),
                    intent.side, int(campaign.tags.get("signal_bar_time_ms", 0)), campaign.current_signal_type)
                prior = campaign.tags.get("correction_context", {})
                mark = float(self.client.ticker_price(intent.symbol).get("price", 0) or 0)
                if (not checked["allowed"] or checked.get("parent_scenario_id") != prior.get("parent_scenario_id")
                        or not correction_price_allowed(checked, mark)):
                    raise RuntimeError("CORRECTION_PARENT_INVALIDATED_BEFORE_SUBMIT")
            pending = campaign.tags.get("pending_signal")
            price_row = self.client.ticker_price(intent.symbol)
            current_price = float(price_row.get("price", 0) or 0)
            if intent.order_type=="MARKET":
                payload=(pending or {}).get("signal",{})
                parent=campaign.tags.get("ntd_reentry_owner_id","")
                if (campaign.tags.get("strategy_profile")!=NTD or payload.get("signal_type")!="ZONE_ADD_ON" or
                    not parent or self.db.state_get("ntd_reentry_consumed:"+parent)!=campaign.campaign_id):
                    raise RuntimeError("NTD market reentry has no owned profitable cycle")
                reason=market_on_close_reason(int(payload.get("signal_bar_time_ms",0)),FRAME_MS.get(payload.get("timeframe"),0),
                    int(time.time()*1000)+int(getattr(self.client,"time_offset_ms",0)),float(payload.get("trigger_price",0)),current_price)
            else:
                reason = _pending_entry_preflight_reason(pending, intent, current_price, int(time.time() * 1000))
            if reason:
                raise RuntimeError(f"{intent.symbol}: entry preflight blocked: {reason}")
        elif purpose == "CAMPAIGN_ADD_ON":
            if new_exposure_blocker(getattr(campaign,"tags",{}).get("strategy_profile",TC2)):
                raise RuntimeError("WILLIAMS_SOURCE_OBSERVATION_ONLY")
            if campaign.state != CampaignState.ADD_ON_PENDING:
                raise RuntimeError(
                    f"{intent.symbol}: add-on mutation from invalid campaign state {campaign.state.value}"
                )
            if not self._position_matches(campaign, position):
                raise RuntimeError(
                    f"{intent.symbol}: add-on blocked because exchange position no longer matches campaign"
                )
            payload=(campaign.tags.get("pending_signal") or {}).get("signal") or {}
            if payload.get("strategy_profile",TC2)!=campaign.tags.get("strategy_profile",TC2):
                raise RuntimeError("Add-on edition changed before submission")
            if campaign.tags.get("strategy_profile",TC2) in OWNED_LIFECYCLE_PROFILES:
                current=float(self.client.ticker_price(intent.symbol).get("price",0) or 0)
                if intent.order_type!="MARKET":
                    reason=_pending_entry_preflight_reason(campaign.tags.get("pending_signal"),intent,current,
                        int(time.time()*1000)+int(getattr(self.client,"time_offset_ms",0)))
                    if reason:raise RuntimeError("BOOK_ADDITION_PREFLIGHT_BLOCKED: "+reason)
                require_profitable_position(campaign.side,position.get("entryPrice"),current,
                    campaign.tags.get("pending_order_trigger"))
                pyramid=campaign.tags.get("tc2_reverse_pyramid")
                if campaign.tags.get("strategy_profile",TC2)==TC2 and pyramid is not None:
                    required=tc2_next_tranche(pyramid,owned_quantity=pos_qty,additions=campaign.additions)
                    if Decimal(str(intent.quantity))!=required:
                        raise RuntimeError("TC2_PYRAMID_EXACT_BOOK_QUANTITY_REQUIRED")
            if intent.order_type=="MARKET":
                if campaign.tags.get("strategy_profile")!=NTD or payload.get("signal_type")!="ZONE_ADD_ON" or payload.get("execution_semantics")!="MARKET_ON_CLOSE":
                    raise RuntimeError("MARKET add-on requires an owned NTD close event")
                reason=market_on_close_reason(int(payload.get("signal_bar_time_ms",0)),FRAME_MS.get(payload.get("timeframe"),0),
                    int(time.time()*1000)+int(getattr(self.client,"time_offset_ms",0)),float(payload.get("trigger_price",0)),
                    float(self.client.ticker_price(intent.symbol).get("price",0) or 0))
                if reason:raise RuntimeError(reason)
        elif purpose in {"CAMPAIGN_PROTECTION", "CAMPAIGN_TRAIL"}:
            if pos_qty <= 0 or not self._position_matches(campaign, position):
                raise RuntimeError(
                    f"{intent.symbol}: protection mutation requires an exact active campaign position"
                )
            stop = campaign.tags.get("pending_protection_price", campaign.current_stop_price) if purpose == "CAMPAIGN_TRAIL" else campaign.current_stop_price
            if self._liquidation_status(campaign, position, stop) == "UNSAFE":
                raise RuntimeError(
                    f"{intent.symbol}: liquidation safety buffer is violated"
                )
        elif purpose == "CAMPAIGN_EXIT":
            reason=campaign.tags.get("pending_exit_reason","")
            if reason=="COURSE_STAGE_TRIM":
                self._revalidate_course_trim(campaign,float(intent.quantity))
            if (campaign.tags.get("strategy_profile")==COURSE and reason!="COURSE_STAGE_TRIM" and
                    reason not in {"MANUAL_EXIT","KILL_SWITCH"} and campaign.tags.get("pending_exit_authority")!="VERIFIED_RISK_REDUCTION"):
                self._revalidate_course_exit(campaign,reason)
            if campaign.tags.get("strategy_profile")==NTD and reason not in {"MANUAL_EXIT","KILL_SWITCH"} and campaign.tags.get("pending_exit_authority")!="VERIFIED_RISK_REDUCTION":
                self._revalidate_ntd_exit(campaign,reason)
            if pos_qty <= 0 or not self._position_matches(campaign, position):
                raise RuntimeError(
                    f"{intent.symbol}: exit requires the exact active campaign position"
                )
            if str(campaign.tags.get("pending_exit_reason", "")).startswith("LIQUIDATION_GUARD") and self._liquidation_status(campaign, position) != "UNSAFE":
                raise RuntimeError("Liquidation breach is no longer confirmed before exit submission")

    def _half_margin_observation(self, symbol):
        # Raw ordinary/algo identities are kept distinct. The normalized order
        # API is for campaign recovery, not an account-wide liability ledger.
        configuration = self.client.account_configuration()
        account = self.client.account()
        ordinary = self.client._require_array(self.client._request(
            "GET", "/fapi/v1/openOrders", signed=True))
        algos = self.client._require_array(self.client._request(
            "GET", "/fapi/v1/openAlgoOrders", signed=True))
        symbols = {symbol}
        for order in ordinary + algos:
            if str(order.get("reduceOnly", "")).lower() != "true" and str(order.get("closePosition", "")).lower() != "true":
                symbols.add(order.get("symbol"))
        configurations = self.client.half_margin_symbol_configurations(symbols)
        return margin_observation(account, configuration, ordinary + algos, configurations)

    def _half_margin_liabilities(self, intent):
        liabilities = []
        for row in self.db.open_campaigns():
            tags = json.loads(row["tags_json"] or "{}")
            if row["state"] == "RECONCILE_REQUIRED":
                raise RuntimeError("FUTURES_HALF_MARGIN_UNKNOWN:CAMPAIGN_RECONCILE_REQUIRED")
            cid = self.db.state_get("entry_client_order_id:" + row["symbol"], "")
            if not cid:
                if float(row.get("pending_risk_quote") or 0) > 0:
                    raise RuntimeError("FUTURES_HALF_MARGIN_UNKNOWN:RESERVATION_IDENTITY")
                continue
            if cid != tags.get("pending_order_client_id"):
                raise RuntimeError("FUTURES_HALF_MARGIN_UNKNOWN:RESERVATION_IDENTITY")
            # A client ID alone is NOT an exchange-global identity: an
            # unrelated symbol may legitimately use the same ID. Only the
            # exact current (symbol,clientId) intent can be excluded from
            # the signed pending-liability budget.
            if row["symbol"] == intent.symbol and cid == intent.client_order_id:
                liabilities.append({"symbol": row["symbol"], "client_id": cid,
                                    "current_proposal": True})
                continue
            # The exact signed lookup resolves a known partial child, not an
            # inferred fill from price/time or a locally decremented reserve.
            actual = self.client.get_order(row["symbol"], orig_client_order_id=cid,
                conditional=tags.get("pending_order_type", "STOP_MARKET") != "MARKET")
            liabilities.append({"client_id": cid, "symbol": row["symbol"], "side": row["side"],
                "quantity": tags.get("pending_order_quantity"), "executed": actual.get("executedQty"),
                "actual_order_id": actual.get("actualOrderId"), "status": actual.get("status"),
                # Filled/terminal intents must be consumed by reconciliation
                # before a new campaign can release their durable reservation.
                "fill_confirmed": False, "terminal_confirmed": False})
        return liabilities

    def _assess_half_margin(self, intent):
        campaign = self.engine.load_campaign(intent.campaign_id)
        if campaign is None:
            raise RuntimeError("FUTURES_HALF_MARGIN_UNKNOWN:CAMPAIGN_MISSING")
        started = time.monotonic()
        first = self._half_margin_observation(intent.symbol)
        liabilities = self._half_margin_liabilities(intent)
        second = self._half_margin_observation(intent.symbol)
        expected = (Decimal(str(campaign.position_qty)) * (1 if campaign.side == "BUY" else -1)
                    if intent.purpose == "CAMPAIGN_ADD_ON" else Decimal(0))
        if second["live"].get(intent.symbol, Decimal(0)) != expected:
            raise HalfMarginUnknown("FUTURES_HALF_MARGIN_UNKNOWN:TARGET_POSITION_CHANGED")
        proof = assess_half_margin(first, second, {"symbol": intent.symbol,
            "side": intent.side, "quantity": intent.quantity, "client_id": intent.client_order_id,
            "price": campaign.tags.get("pending_order_trigger"),
            "leverage": self.config.leverage_for(intent.symbol)}, liabilities,
            elapsed_ms=int((time.monotonic() - started) * 1000))
        # Mandatory durable evidence is part of write-before-network admission.
        self.db.save_execution_event(intent.intent_id, "HALF_MARGIN_ASSESSED", proof)
        if not proof["allowed"]:
            raise RuntimeError(proof["blocker"])
        equity = min(first["equity"], second["equity"])
        self._require_quote_risk(intent, equity)
        return started, equity

    def _require_quote_risk(self, intent, equity, *, dispatch_revision=None):
        return self.db.require_campaign_quote_risk(
            campaign_id=intent.campaign_id, reservation_id=intent.client_order_id,
            expected_pending_quote=intent.risk_quote, equity_quote=equity,
            portfolio_limit_pct=self.config.max_total_risk_pct,
            campaign_limit_pct=min(self.config.campaign_risk_limit_pct, 0.006),
            entry_limit_pct=0.0025, intent_id=intent.intent_id,
            dispatch_intent=intent if dispatch_revision is not None else None, expected_revision=dispatch_revision)

    def _submit(self, intent, fn, checks=None):
        if self.dry_run:
            raise RuntimeError(
                f"DRY_RUN=true blocks Futures order mutation: {intent.purpose}"
            )
        if not self.client.testnet and not self.config.allow_live:
            raise RuntimeError("LIVE Futures order mutation requires ALLOW_LIVE=true")

        new_exposure = intent.purpose.upper() in {"CAMPAIGN_ENTRY", "CAMPAIGN_ADD_ON"}
        margin_started = None
        risk_equity = None
        source_receipt = None
        source_revision = None
        source_digest = None

        def combined_checks(snapshot):
            nonlocal margin_started, risk_equity, source_receipt, source_revision, source_digest
            self._futures_pre_submit_checks(intent)
            if checks is not None:
                checks(snapshot)
            if new_exposure:
                owner = self.engine.load_campaign(intent.campaign_id)
                # Reuse the production source-policy gate. Legacy lifecycle
                # tests explicitly replace that policy on their local exchange
                # model; they must never acquire a real TC2 transport receipt.
                profile = owner.tags.get("strategy_profile") if owner is not None else None
                if not profile or new_exposure_blocker(profile):
                    raise RuntimeError("TC2_CANONICAL_ADMISSION:EXPLICIT_TC2_OWNER_REQUIRED")
                if profile == TC2:
                    source_receipt = self._revalidate_tc2_signal(owner, intent)
                    source_revision = owner.state_revision
                    source_digest = tc2_receipt_digest(source_receipt)
                try:
                    margin_started, risk_equity = self._assess_half_margin(intent)
                except Exception as failure:
                    # Any failed/malformed signed read here precedes the POST.
                    # Preserve that definite outcome even for unexpected parser
                    # or arithmetic exceptions; never create a phantom UNKNOWN.
                    raise HalfMarginUnknown("FUTURES_HALF_MARGIN_UNKNOWN:ASSESSMENT_FAILED:" +
                        str(failure)) from failure

        def fenced_submit():
            if not new_exposure:
                return fn()
            previous = getattr(self.client, "before_exposure_transport", None)
            def fence(params):
                age = (time.monotonic() - margin_started) * 1000 if margin_started is not None else -1
                if not 0 <= age <= 15_000:
                    raise ExposureNotSubmittedError("FUTURES_HALF_MARGIN_UNKNOWN:STALE")
                if (params.get("symbol") != intent.symbol or params.get("side") != intent.side
                        or Decimal(str(params.get("quantity"))) != Decimal(intent.quantity)
                        or params.get("clientAlgoId", params.get("newClientOrderId")) != intent.client_order_id):
                    raise ExposureNotSubmittedError("FUTURES_HALF_MARGIN_UNKNOWN:TRANSPORT_PLAN_CHANGED")
                for flag in ("kill_switch_latched", "entry_admission_paused"):
                    if str(self.db.state_get(flag, "false")).strip().lower() not in {"false", "0", ""}:
                        raise ExposureNotSubmittedError(flag)
                try:
                    self._require_entry_time()
                    latest = self.engine.load_campaign(intent.campaign_id)
                    pending_record = (latest.tags.get("pending_signal") or {}) if latest else {}
                    pending = pending_record.get("signal") if pending_record else None
                    if not pending or pending.get("signal_id") != intent.signal_id:
                        raise ValueError("SIGNAL_CHANGED_BEFORE_TRANSPORT")
                    transport_trigger = params.get("triggerPrice", params.get("stopPrice"))
                    if intent.order_type != "MARKET" and Decimal(str(transport_trigger)) != Decimal(str(latest.tags.get("pending_order_trigger"))):
                        raise ValueError("FUTURES_HALF_MARGIN_UNKNOWN:TRANSPORT_PLAN_CHANGED")
                    now = int(time.time()*1000) + int(getattr(self.client, "time_offset_ms", 0))
                    profile=pending.get("strategy_profile",TC2)
                    signal_type=pending.get("signal_type",pending.get("type",pending.get("family","")))
                    tc2_no_age=signal_age_ttl_disabled(signal_type,profile)
                    structural=structural_fractal(pending.get("signal_type",signal_type),profile)
                    expires=0 if tc2_no_age else int(pending.get("expires_at_ms",0))
                    if expires>0 and now>=expires:
                        raise ValueError("SIGNAL_EXPIRED_BEFORE_TRANSPORT")
                    if tc2_no_age or (structural and expires==0):
                        setup=pending.get("setup_context") or {}
                        closed=int(setup.get("h1_closed_at_ms",0) or 0) if isinstance(setup,dict) else 0
                        if closed<=0 or not 0<=now-closed<3_600_000:
                            raise ValueError("H1_SNAPSHOT_STALE_BEFORE_TRANSPORT")
                    # All new-risk paths require an explicit TC2 receipt, even
                    # if a damaged/legacy pending signal claims another edition.
                    verify_tc2_transport_receipt(source_receipt, issued_digest=source_digest,
                        campaign=latest, intent=intent, expected_revision=source_revision,
                        params=params, now_ms=now)
                    self.db.require_unconsumed_campaign_signal(intent.signal_id)
                    # Re-read durable liabilities AFTER any rate/clock wait.
                    # The signed equity lease is bounded by the margin fence.
                    self._require_quote_risk(intent, risk_equity, dispatch_revision=latest.state_revision)
                except DispatchEvidenceConflict:
                    # Even though this attempt has not sent HTTP, another
                    # writer's outcome is unknown. Do not retire its reserve.
                    raise
                except Exception as failure:
                    raise ExposureNotSubmittedError(str(failure)) from failure
                if previous is not None:
                    previous(params)
            self.client.before_exposure_transport = fence
            try:
                return fn()
            finally:
                self.client.before_exposure_transport = previous

        result = self.execution_barrier.execute(
            intent,
            fenced_submit,
            pre_submit_checks=combined_checks,
        )
        if not result.accepted:
            if new_exposure and ("FUTURES_HALF_MARGIN" in result.reason or "exposure_not_submitted:" in result.reason or "TC2_CANONICAL_ADMISSION:" in result.reason):
                self._retire_unsubmitted_exposure(intent, result.reason)
                raise ExposureNotSubmittedError(f"Futures execution blocked: {result.reason}")
            raise RuntimeError(f"Futures execution blocked: {result.reason}")
        if result.reason:
            self._set_state(intent.symbol, "RECONCILE_REQUIRED")
            raise RuntimeError(result.reason)
        return result.response

    def _retire_unsubmitted_exposure(self, intent, reason):
        """Release ONLY a locally proven never-submitted current reservation.

        AMBIGUOUS/accepted POSTs never reach this path. Older pending orders,
        position risk and protective STOP identities remain unchanged.
        """
        campaign = self.engine.load_campaign(intent.campaign_id)
        if campaign is None or campaign.tags.get("pending_order_client_id") != intent.client_order_id:
            raise RuntimeError("FUTURES_HALF_MARGIN_UNKNOWN:REJECTED_INTENT_OWNERSHIP")
        with self.db.transaction():
            campaign.pending_risk_quote = 0.0
            campaign.capital_reserved_quote = 0.0
            campaign.tags["entry_not_submitted"] = {"client_id": intent.client_order_id, "reason": reason}
            self._set_pending_signal_state(campaign, SignalState.CANCELLED)
            self.db.set_campaign_signal_state(intent.signal_id, SignalState.CANCELLED.value)
            if self.db.state_get("entry_client_order_id:" + intent.symbol, "") == intent.client_order_id:
                self.db.state_delete("entry_client_order_id:" + intent.symbol)
            campaign.tags.pop("pending_order_client_id", None)
            campaign.state = CampaignState.CLOSED if intent.purpose == "CAMPAIGN_ENTRY" else CampaignState.TREND_ACTIVE
            campaign.next_action = "WAIT"
            self.db.save_campaign(campaign)
            self._set_state(intent.symbol, "FLAT" if intent.purpose == "CAMPAIGN_ENTRY" else "TREND_ACTIVE")

    def _client_id(self, prefix):
        return f"WILLF_{prefix}_{uuid.uuid4().hex[:20]}"

    @staticmethod
    def _set_pending_signal_state(campaign, state, *, filled_quantity=None):
        pending = campaign.tags.get("pending_signal")
        if not isinstance(pending, dict):
            return
        pending["state"] = state.value if isinstance(state, SignalState) else str(state)
        if filled_quantity is not None:
            pending["filled_quantity"] = float(filled_quantity)
        pending["updated_at_ms"] = int(time.time() * 1000)
        campaign.tags["pending_signal"] = pending

    def _initial_risk_pct(self, profile=TC2):
        cap=max(0.0, min(
            float(self.config.initial_entry_risk_pct),
            float(self.config.risk_per_trade_pct),
            0.0025,
        ))
        if profile!=TC2:
            return cap
        # Engineering risk ceiling, separate from the book's quantity ratios.
        return initial_unit_risk_pct(cap,min(float(self.config.campaign_risk_limit_pct),
            float(self.config.max_total_risk_pct),0.006),min(float(self.config.risk_per_trade_pct),0.0025))

    def _next_add_risk_pct(self, campaign, equity=None):
        # Add-ons consume the same persisted campaign/portfolio risk budget;
        # this is a ceiling; pinned TC2 book quantities must fit it unchanged.
        cap = max(0.0, min(
            float(self.config.campaign_risk_limit_pct),
            float(self.config.max_total_risk_pct),
            0.006,
        ))
        equity = max(float(self._equity() if equity is None else equity), 1e-12)
        used = float(campaign.open_risk_quote or 0.0) + float(campaign.pending_risk_quote or 0.0)
        remaining = max(0.0, cap * equity - used)
        # Even when the legacy campaign engine asks for an add, keep its risk
        # bounded by one per-entry limit and the remaining campaign allocation.
        return min(remaining / equity, float(self.config.risk_per_trade_pct), 0.0025)

    def _size_from_risk(self, symbol, trigger, stop, risk_pct, *, equity=None, available_margin=None):
        equity = float(self._equity() if equity is None else equity)
        if not all(math.isfinite(value) for value in (equity, trigger, stop, risk_pct)):
            raise RuntimeError("non-finite equity/risk/price inputs")
        if risk_pct > self.config.risk_per_trade_pct + 1e-12:
            raise RuntimeError("per-entry risk cap exceeded")
        risk_quote = equity * max(0.0, float(risk_pct))
        if equity <= 0 or risk_quote <= 0 or trigger <= 0 or stop <= 0:
            raise RuntimeError("invalid equity/risk/price inputs")
        distance_fraction = abs(trigger - stop) / trigger
        if distance_fraction <= 0:
            raise RuntimeError("zero stop distance")
        fee_side = float(os.getenv("FEE_BUFFER_PER_SIDE_PCT", "0.001"))
        slippage_buffer = float(os.getenv("RISK_SLIPPAGE_BUFFER_PCT", "0.0015"))
        if not all(math.isfinite(value) and value >= 0 for value in (fee_side, slippage_buffer)):
            raise RuntimeError("invalid fee/slippage risk assumptions")
        fee_buffer = 2.0 * fee_side
        effective_loss_fraction = distance_fraction + fee_buffer + slippage_buffer
        leverage = self.config.leverage_for(symbol)
        try:
            configured_margin_fraction = float(os.getenv("FUTURES_MAX_MARGIN_FRACTION", "0.25"))
        except (TypeError, ValueError, OverflowError):
            raise RuntimeError("FUTURES_MARGIN_FRACTION_INVALID") from None
        # min/max do not validate NaN: min(0.90, NaN) selects 0.90 and silently
        # increases the entry budget. Unknown limits must never grant sizing.
        if not math.isfinite(configured_margin_fraction):
            raise RuntimeError("FUTURES_MARGIN_FRACTION_INVALID")
        max_margin_fraction = max(0.01, min(0.90, configured_margin_fraction))
        available_margin = float(self._available_margin() if available_margin is None else available_margin)
        if not math.isfinite(available_margin) or available_margin <= 0:
            raise RuntimeError("Fresh available Futures margin is invalid or exhausted")
        max_notional = min(equity * max_margin_fraction, available_margin * 0.95) * leverage
        notional = min(risk_quote / max(effective_loss_fraction, 1e-12), max_notional)
        qty = self._normalize_qty(symbol, notional / trigger)
        if not math.isfinite(qty) or qty <= 0:
            raise RuntimeError("sized quantity below Futures minimum")
        if self._min_notional(symbol) and qty * trigger < self._min_notional(symbol):
            raise RuntimeError("sized notional below Futures minimum")
        # Rounding down must also reduce the reported margin reservation.
        return qty, risk_quote, qty * trigger

    def _measured_open_risk(self,campaign):
        """Existing structural stop and cost semantics; conservative REAL boundary."""
        number=self.db._bounded_quote_decimal
        with localcontext() as ctx:
            ctx.prec=1000
            allowance=2*number(os.getenv("FEE_BUFFER_PER_SIDE_PCT","0.001"))+number(os.getenv("RISK_SLIPPAGE_BUFFER_PCT","0.0015"))
            qty,entry,stop=(number(x,positive=True) for x in (campaign.position_qty,campaign.average_entry_price,campaign.current_stop_price))
            if campaign.side not in {"BUY","SELL"}:
                raise RuntimeError("ACTUAL_FUTURES_RISK_INPUTS_UNPROVEN")
            gross=qty*max(Decimal(0),(entry-stop) if campaign.side=="BUY" else (stop-entry))
            exact=gross+qty*entry*allowance
            measured=float(exact)
            if not math.isfinite(measured):
                raise RuntimeError("ACTUAL_FUTURES_RISK_INPUTS_UNPROVEN")
            if Decimal(str(measured)) < exact:
                measured=math.nextafter(measured, math.inf)
            if not math.isfinite(measured):
                raise RuntimeError("ACTUAL_FUTURES_RISK_INPUTS_UNPROVEN")
            return exact, measured, allowance

    def _confirmed_risk_equity(self):
        """Same wallet + unrealized basis, without availableBalance substitution."""
        account=self.client.account()
        number=self.db._bounded_quote_decimal
        with localcontext() as ctx:
            ctx.prec=1000
            wallet=number(account["totalWalletBalance"])
            unrealized=Decimal(str(account["totalUnrealizedProfit"]))
            number(unrealized.copy_abs())
            return number(wallet+unrealized,positive=True)

    # Explicit local research switch, not an environment/configured production policy.
    r96_financial_research=False

    def _r96_capture_incremental_financial(self,campaign,client_id,receipt):
        if not self.r96_financial_research or Decimal(receipt['executedQty'])<=0:return
        # First preserve the new-risk fence even if the signed transport is lost.
        self.db.state_set('r96_incremental_research','BLOCK_NEW_RISK')
        account_id=None;rows=None;unavailable=False
        try:
            account_id=self._financial_account_identity()
            rows=self.client.raw_entry_trades(campaign.symbol,receipt.get('actualOrderId') or receipt['orderId'])
        except Exception:
            unavailable=True
        self.db.record_r96_incremental_entry_page(campaign,client_id,receipt,account_id,rows,transport_unavailable=unavailable)

    def _r95_commitment_projection(self, campaign, client_id, proof):
        """Local research policy A, terminal signed trade page only.

        The immutable pre-transport outbox binds the plan. Per-tranche exact
        commitments are keyed by client ID; the REAL legacy field is an upward
        representation for old readers, never permission to reduce liability.
        This does not claim migration of pre-R95 open positions or partial exits.
        """
        import hashlib
        from futures_entry_financial import entry_commitment
        rows = self.db.conn.execute("SELECT i.intent_id,i.purpose,e.payload_json FROM execution_intents i "
            "JOIN execution_events e ON i.intent_id=e.intent_id AND e.event='OUTBOX_PREPARED' "
            "WHERE i.client_order_id=? AND i.symbol=? AND i.purpose IN ('CAMPAIGN_ENTRY','CAMPAIGN_ADD_ON')",
            (client_id,campaign.symbol)).fetchall()
        if len(rows)!=1: raise RuntimeError("R95_ORIGINAL_COMMITMENT_PLAN_UNPROVEN")
        row=rows[0]; event=json.loads(row['payload_json']); raw=event['payload']
        if hashlib.sha256(raw.encode()).hexdigest()!=event['sha256']:
            raise RuntimeError("R95_ORIGINAL_COMMITMENT_PLAN_UNPROVEN")
        envelope=json.loads(raw); plan=envelope['intent']
        if (envelope.get('schema')!='CAMPAIGN_INTENT_V1' or plan['intent_id']!=row['intent_id']
                or plan['client_order_id']!=client_id or plan['campaign_id']!=campaign.campaign_id
                or plan['symbol']!=campaign.symbol or plan['side']!=campaign.side or plan['purpose']!=row['purpose']):
            raise RuntimeError("R95_ORIGINAL_COMMITMENT_PLAN_UNPROVEN")
        receipt=proof['receipt']; oid=receipt.get('actualOrderId') or receipt['orderId']
        p=entry_commitment(campaign.symbol,campaign.side,oid,str(plan['quantity']),str(plan['risk_quote']),
            str(plan['invalidation_level']),receipt['status'],receipt['executedQty'],proof['trades'])
        # No pending remainder may be silently retired before terminal proof.
        if p['pending'] or p['unpriced_qty']:
            raise RuntimeError("R95_ENTRY_COMMITMENT_RECONCILIATION_REQUIRED")
        record={k:str(p[k]) for k in ('qty','filled','actual','total','realized_pnl','observed_qty','unpriced_qty')}
        record.update(order_id=str(oid),trade_ids=p['ids'],budget=str(plan['risk_quote']),planned_qty=str(plan['quantity']),
            initial_stop=str(plan['invalidation_level']),blocker=p['blocker'],geometry_invalid=p['geometry_invalid'],
            commissions={k:str(v) for k,v in p['commissions'].items()})
        records=dict(campaign.tags.get('r95_entry_commitments',{}))
        if row['purpose']=='CAMPAIGN_ADD_ON' and not records:
            raise RuntimeError("R95_LEGACY_FILLED_COMMITMENT_UNPROVEN")
        if client_id in records and records[client_id]!=record:
            raise RuntimeError("R95_ENTRY_COMMITMENT_ID_CONFLICT")
        records[client_id]=record
        exact=sum((Fraction(r['filled']) for r in records.values()),Fraction(0))
        represented=float(exact)
        if not math.isfinite(represented): raise RuntimeError("R95_COMMITMENT_REPRESENTATION_UNPROVEN")
        if Fraction(str(represented))<exact: represented=math.nextafter(represented,math.inf)
        if not math.isfinite(represented) or Fraction(str(represented))<exact:
            raise RuntimeError("R95_COMMITMENT_REPRESENTATION_UNPROVEN")
        return records,exact,represented,p['blocker']

    def _audit_confirmed_futures_risk(self, campaign, *, final_client_id=None, liquidation_status=None):
        """Account for existing exposure, even if it exceeds the admission cap.

        Signed account observation precedes the SQLite writer transaction.
        Compare and commit represented liabilities, risk audit and retirement
        of the protected fill pointer together. Never call transport under lock.
        """
        financial_proof=None
        if final_client_id is not None:
            marker=campaign.tags.get("entry_fill_finalize") or {}
            receipt=marker.get("receipt") or {}
            if marker.get("client_id")!=final_client_id:
                raise RuntimeError("ENTRY_FILL_FINALIZATION_OWNER_CHANGED")
            # The protected-stage marker is already committed. Obtain actual
            # individual signed trades, not the normalized convenience API.
            # Failed or incomplete reads keep the marker and all admission fences.
            rows=self.client.raw_entry_trades(campaign.symbol,receipt.get("actualOrderId") or receipt.get("orderId"))
            account_id=self._financial_account_identity()
            financial_proof=self.db.record_entry_financial_page(campaign,final_client_id,receipt,account_id,rows)
            # Detect any intervening contradiction before retiring the pointer.
            # A trade page is not authority for a different order snapshot.
            latest=self.client.get_order(campaign.symbol,orig_client_order_id=final_client_id,
                conditional=campaign.tags.get("pending_order_type","STOP_MARKET")!="MARKET")
            confirmed=self.db.record_entry_fill_observation(campaign,final_client_id,latest,account_id=account_id)
            if confirmed!=receipt:
                raise RuntimeError("ENTRY_TRADE_ORDER_SNAPSHOT_CHANGED")
        equity=self._confirmed_risk_equity()
        number=self.db._bounded_quote_decimal
        with localcontext() as ctx:
            ctx.prec=1000
            exact,measured,allowance=self._measured_open_risk(campaign)
            # The measured current STOP risk is diagnostic. The retained
            # original commitment is not released by tightening protection.
            reason=""
            for fill in campaign.tags.get("verified_entry_risk_components",[]):
                try:
                    q,p,st,e=(number(fill[k],positive=True) for k in ("quantity","price","stop","equity"))
                except (KeyError, TypeError, ValueError, ArithmeticError):
                    reason="ACTUAL_ENTRY_RISK_UNPROVEN";break
                if q*(abs(p-st)+p*allowance)>e*Decimal("0.0025"):
                    reason="ACTUAL_ENTRY_RISK_EXCEEDS_0_25_PERCENT";break
            with self.db.transaction():
                # A confirmed STOP is not evidence that an ambiguous exit was
                # allocated. Keep the durable financial reconciliation fence.
                if self.db.conn.execute("SELECT 1 FROM campaign_events WHERE campaign_id=? AND event='R97_EXIT_ALLOCATION_UNRESOLVED' LIMIT 1",(campaign.campaign_id,)).fetchone():
                    reason=reason or "R97_TRANCHE_ALLOCATION_UNRESOLVED"
                if final_client_id is not None:
                    marker=campaign.tags.get("entry_fill_finalize") or {}
                    if (marker.get("client_id")!=final_client_id or
                            self.db.state_get("entry_client_order_id:"+campaign.symbol)!=final_client_id or
                            self.db.state_get("entry_fill_audit:"+campaign.symbol)!=final_client_id):
                        raise RuntimeError("ENTRY_FILL_FINALIZATION_OWNER_CHANGED")
                    if self.db.state_get("entry_fill_conflict:"+campaign.symbol) is not None:
                        raise RuntimeError("ENTRY_FILL_PRIOR_CONFLICT_UNRESOLVED")
                    self.db.require_entry_financial_page(campaign,final_client_id,financial_proof)
                    records,commitment,represented,commitment_blocker=self._r95_commitment_projection(campaign,final_client_id,financial_proof)
                    campaign.tags['r95_entry_commitments']=records
                    campaign.tags['r95_filled_commitment_exact']=str(commitment)
                    campaign.open_risk_quote=represented
                    if commitment_blocker: reason=reason or commitment_blocker
                    self.db.archive_retired_entry(campaign,final_client_id,marker["receipt"],financial_proof["account_id"])
                    entry_trade=self.db.open_trade(campaign.symbol)
                    if entry_trade is None:raise RuntimeError("ENTRY_TRADE_JOURNAL_OWNER_MISSING")
                    fee=Decimal(financial_proof["totals"]["commissions"].get("USDT","0"))
                    projected=float(Decimal(str(entry_trade.get("fees") or 0))+fee)
                    if not math.isfinite(projected):raise RuntimeError("ENTRY_TRADE_LEGACY_FEE_PROJECTION_UNPROVEN")
                    self.db.conn.execute("UPDATE trades SET fees=? WHERE id=? AND exit_time IS NULL",(projected,entry_trade["id"]))
                    if self.db.conn.execute("SELECT 1 FROM campaign_events WHERE campaign_id=? AND event='ENTRY_FILL_OBSERVATION' AND order_id=? AND reason!='' LIMIT 1",
                                            (campaign.campaign_id,final_client_id)).fetchone():
                        raise RuntimeError("ENTRY_FILL_PRIOR_CONFLICT_UNRESOLVED")
                try:
                    others=sum((a+b for row,a,b in self.db._quote_risk_rows_exact()
                                if row['campaign_id']!=campaign.campaign_id),Decimal(0))
                    total=number(campaign.open_risk_quote)+others+number(campaign.pending_risk_quote)
                    limit=number(self.config.max_total_risk_pct,positive=True)
                    if limit>Decimal("0.006"):
                        raise ValueError("portfolio limit")
                    if not reason and total>equity*limit:
                        reason="ACTUAL_PORTFOLIO_RISK_EXCEEDS_0_60_PERCENT"
                except (RuntimeError, ValueError, ArithmeticError, TypeError):
                    reason=reason or "ACTUAL_PORTFOLIO_RISK_UNPROVEN"
                if liquidation_status is not None:
                    campaign.tags["liquidation_guard_status"]=liquidation_status
                    campaign.tags["liquidation_guard_audited_at_ms"]=int(time.time()*1000)
                    if liquidation_status!="PASS":
                        reason=reason or "ACTUAL_LIQUIDATION_GUARD_UNPROVEN"
                    campaign.reconciliation_state="REQUIRED" if reason else "CLEAN"
                    campaign.health="RED" if reason else "GREEN"
                campaign.tags["actual_risk_audit"]={"status":"BLOCKED" if reason else "PASS","reason":reason,
                    "measured_quote":measured,"measured_exact_quote":str(exact),
                    "retained_commitment_quote":campaign.open_risk_quote,
                    "equity":float(equity),"checked_at":int(time.time()*1000)}
                if reason:
                    campaign.reconciliation_state="REQUIRED";campaign.health="RED"
                if final_client_id is not None:
                    campaign.tags.pop("entry_fill_finalize",None)
                    campaign.tags.pop("pending_order_id",None)
                self.db.save_campaign(campaign)
                if reason:
                    self._set_state(campaign.symbol,"RECONCILE_REQUIRED")
                elif liquidation_status is not None:
                    self._set_state(campaign.symbol,"OPEN")
                if final_client_id is not None:
                    self.db.state_delete("entry_client_order_id:"+campaign.symbol)
                    self.db.state_delete("entry_fill_audit:"+campaign.symbol)
                    self.db.log_campaign_event(campaign.campaign_id,"ENTRY_FILL_RISK_FINALIZED",order_id=final_client_id,
                                               reason=reason,payload=campaign.tags["actual_risk_audit"])
                return not reason

    def _retire_confirmed_unfilled_entry(self,campaign,cid,receipt,signal_id,final_signal_state):
        """Consume a proven terminal-zero receipt without an intermediate release."""
        account_id=self._financial_account_identity()
        with self.db.transaction():
            self.db.require_entry_retirement_without_fill(campaign,cid,receipt)
            self.db.archive_retired_entry(campaign,cid,receipt,account_id)
            self._set_pending_signal_state(campaign,final_signal_state)
            self.db.set_campaign_signal_state(signal_id,final_signal_state.value)
            campaign.pending_risk_quote=0.0
            campaign.capital_reserved_quote=0.0
            campaign.tags.pop("pending_order_id",None)
            campaign.state=CampaignState.TREND_ACTIVE if campaign.position_qty>0 else CampaignState.CLOSED
            self.db.save_campaign(campaign)
            self.db.state_delete("entry_client_order_id:"+campaign.symbol)
            self._set_state(campaign.symbol,"OPEN" if campaign.position_qty>0 else "FLAT")

    def _resume_protected_entry_audit(self,campaign,cid,receipt):
        """Retry only the last, already-protected stage; never apply quantity twice."""
        marker=campaign.tags.get("entry_fill_finalize") or {}
        if marker.get("client_id")!=cid or marker.get("receipt")!=receipt:
            raise RuntimeError("ENTRY_FILL_FINALIZATION_RECEIPT_CHANGED")
        position=self._position(campaign.symbol)
        if not self._position_matches(campaign,position):
            raise RuntimeError("ENTRY_FILL_FINALIZATION_POSITION_CHANGED")
        orders=self.client.open_orders(campaign.symbol)
        stops=[o for o in orders if str(o.get("type", "")).upper() in {"STOP","STOP_MARKET","STOP_LOSS"}]
        if len(stops)!=1 or not self._protection_matches(campaign,stops[0]):
            raise RuntimeError("ENTRY_FILL_FINALIZATION_PROTECTION_UNPROVEN")
        status=self._liquidation_status(campaign,position)
        if status=="UNSAFE":
            raise RuntimeError("ENTRY_FILL_FINALIZATION_LIQUIDATION_UNSAFE")
        return self._audit_confirmed_futures_risk(campaign,final_client_id=cid,liquidation_status=status)

    def decision_trace_snapshot(self):
        now=int(time.time()*1000)
        out={}
        for symbol in self.config.symbols:
            trace=dict(getattr(self.scanner,"decision_traces",{}).get(symbol,{"symbol":symbol,"state":"NOT_ANALYSED"}))
            try:trace["signal_history"]=SignalJournal(self.db).view(symbol,now)
            except Exception:trace["signal_history"]={"state":"HISTORY_UNAVAILABLE","can_place_orders":False}
            out[symbol]=trace
        return out

    def _record_execution_decision(self,stage,args,result,failure):
        if stage not in {"_arm_entry","_arm_add_on","_trail","_exit_market"} or not args:return
        try:
            symbol=getattr(args[0],"symbol","")
            if not symbol:return
            event={"stage":stage,"observed_at_ms":int(time.time()*1000),"outcome":result,
                "error_type":type(failure).__name__ if failure else None,
                "blocker":str(failure)[:1000] if failure else None,"execution_proof":"SEE_DURABLE_CAMPAIGN_AND_EXCHANGE_LEDGER"}
            import re
            if event["blocker"]:
                event["blocker"]=re.sub(r"(?i)(api[_-]?key|api[_-]?secret|signature|X-MBX-APIKEY)([\s=:]+)[^&\s]+",r"\1\2[REDACTED]",event["blocker"])
            self.db.log_event("WARNING" if failure else "INFO","decision_trace_execution",stage,{"symbol":symbol,"decision":event})
            signal=getattr(args[0],"signal",None) if stage=="_arm_entry" else args[1] if stage=="_arm_add_on" and len(args)>1 else None
            if signal is not None:
                admitted=not failure and isinstance(result,dict) and bool(result.get("client_order_id"))
                SignalJournal(self.db).decision(symbol,stage,event["blocker"] or str(result),event["observed_at_ms"],signal.signal_id,admitted)
        except Exception:
            pass  # Observation failure never turns a financial mutation into a retry.

    def _revalidate_tc2_signal(self, campaign, intent):
        """Refresh raw source evidence before every new TC2 exchange mutation."""
        try:
            self.db.require_unconsumed_campaign_signal(intent.signal_id)
            pending = campaign.tags.get("pending_signal") or {}
            payload = pending.get("signal") or {}
            if (pending.get("state") != SignalState.VALIDATED.value or
                    payload.get("signal_id") != intent.signal_id or
                    campaign.tags.get("pending_order_client_id") != intent.client_order_id):
                raise RuntimeError("TC2_CANONICAL_ADMISSION:OWNERSHIP")
            raw = self.client.klines(intent.symbol, "1h",
                limit=canonical_alligator_raw_history_limit())
            now = int(time.time()*1000) + int(getattr(self.client,"time_offset_ms",0))
            proof = verify_tc2_order(payload, symbol=intent.symbol, side=intent.side,
                purpose=intent.purpose, raw=raw, now_ms=now, tick=self._tick(intent.symbol))
            if Decimal(proof["trigger"]) != Decimal(str(campaign.tags["pending_order_trigger"])):
                raise RuntimeError("TC2_CANONICAL_ADMISSION:ARMED_LEVEL_CHANGED")
            if intent.purpose == "CAMPAIGN_ENTRY" and Decimal(proof["book_stop"]) != Decimal(str(campaign.initial_stop_price)):
                raise RuntimeError("TC2_CANONICAL_ADMISSION:INITIAL_STOP_CHANGED")
            self.db.save_execution_event(intent.intent_id, "TC2_FRESH_SOURCE_VERIFIED", proof)
            return proof
        except Exception as exc:
            raise RuntimeError("TC2_CANONICAL_ADMISSION:" + str(exc)) from exc

    def _revalidate_ntd_signal(self,campaign,intent):
        """Recompute the pinned NTD dimension from fresh CLOSED H1 data.

        A saved boolean or a profitable former campaign is insufficient to
        authorize a new order. No Course/TC2 signal can substitute for NTD.
        """
        if intent.purpose.upper()=="CAMPAIGN_ADD_ON" and campaign.tags.get("ntd_cycle_basis") not in {"FIRST_EXTERNAL_FRACTAL","AUTHENTICATED_PROFITABLE_REENTRY"}:
            raise RuntimeError("NTD_OWNED_FRACTAL_OR_PROFITABLE_CYCLE_NOT_PROVEN")
        payload=(campaign.tags.get("pending_signal") or {}).get("signal") or {}
        now=int(time.time()*1000)+int(getattr(self.client,"time_offset_ms",0))
        if (payload.get("strategy_profile")!=NTD or payload.get("timeframe")!="1h" or
                payload.get("signal_type") not in NTD_FAMILIES or payload.get("signal_id")!=intent.signal_id):
            raise RuntimeError("NTD_SOURCE_SIGNAL_IDENTITY_UNVERIFIED")
        frame=fetch_klines(self.client,campaign.symbol,"1h",limit=220)
        closed=closed_strategy_frame(frame,"1h",now)
        bars=wave_bars_from_dataframe(closed)
        if closed_h1_history_blocker(bars,now):
            raise RuntimeError("NTD_CLOSED_H1_HISTORY_UNVERIFIED")
        ind=calculate_indicators(closed,self.config)
        found=extract_profile_signals(campaign.symbol,ind,profile=NTD,
            side="LONG" if campaign.side=="BUY" else "SHORT",timeframe="1h",tick_size=self._tick(campaign.symbol))
        actual=next((s for s in found if s.signal_id==intent.signal_id),None)
        if (actual is None or actual.signal_type.value!=payload["signal_type"] or
                actual.execution_semantics!=payload.get("execution_semantics","STOP_ENTRY") or
                abs(actual.trigger_price-float(payload.get("trigger_price",0)))>self._tick(campaign.symbol)*.11 or
                abs(actual.protective_reference-float(payload.get("protective_reference",0)))>self._tick(campaign.symbol)*.11):
            raise RuntimeError("NTD_FRESH_H1_FORMATION_CHANGED")
        if intent.purpose.upper()=="CAMPAIGN_ENTRY" and not campaign.tags.get("ntd_reentry_owner_id"):
            if actual.signal_type!=SignalType.FRACTAL or actual.role!=SignalRole.ENTRY or not actual.setup_context.get("ntd_initial",{}).get("eligible"):
                raise RuntimeError("NTD_SLEEP_OR_FIRST_BREAKOUT_NOT_PROVEN")
        if intent.order_type=="MARKET":
            contract=float(self.client.ticker_price(campaign.symbol).get("price",0))
            mark_row=self.client.mark_price(campaign.symbol)
            quote=self.client.book_ticker(campaign.symbol)
            if mark_row.get("symbol")!=campaign.symbol or quote.get("symbol")!=campaign.symbol:
                raise RuntimeError("NTD_CLOSE_QUOTE_SYMBOL_UNVERIFIED")
            require_close_entry(campaign.side,actual.signal_bar_time_ms,actual.trigger_price,
                float(campaign.tags.get("pending_order_trigger",0)),now,contract,float(mark_row.get("markPrice",0)),quote,self._tick(campaign.symbol))

    def _ntd_reentry_source(self,signal):
        row=self.db.conn.execute("SELECT campaign_id FROM campaigns WHERE symbol=? ORDER BY created_at DESC,rowid DESC LIMIT 1",(signal.symbol,)).fetchone()
        previous=self.engine.load_campaign(row["campaign_id"]) if row else None
        if (previous is None or previous.state!=CampaignState.CLOSED or previous.side!=signal.side or
            previous.tags.get("strategy_profile")!=NTD or self.db.state_get("ntd_reentry_consumed:"+previous.campaign_id)):
            return None
        proof=previous.tags.get("verified_trade_result",{})
        if (proof.get("source")!="BINANCE_USER_TRADES" or not proof.get("fees_known") or
            not math.isfinite(float(proof.get("net_pnl",float("nan")))) or float(proof["net_pnl"])<=0 or
            signal.signal_bar_time_ms<=int(proof.get("closed_at",0))):return None
        return previous

    def _record_ntd_trade_result(self,campaign):
        if campaign.tags.get("strategy_profile")!=NTD:return False
        try:
            owned={}
            for row in self.db.conn.execute("SELECT * FROM campaign_orders WHERE campaign_id=? ORDER BY id",(campaign.campaign_id,)):
                if row["order_type"] in {"MARKET","STOP_MARKET"}:owned[row["client_order_id"]]=dict(row)
            seen=set();opened=closed=net=0.0
            for cid,row in owned.items():
                if not cid:continue
                order=self.client.get_order(campaign.symbol,orig_client_order_id=cid,conditional=row["order_type"]=="STOP_MARKET")
                qty=float(order.get("executedQty",0) or 0)
                if qty<=0:continue
                fills=self.client.my_trades(campaign.symbol,order_id=order.get("orderId"),limit=1000)
                if len(fills)>=1000 or not math.isclose(sum(float(f["qty"]) for f in fills),qty,rel_tol=1e-12,abs_tol=1e-12):return False
                for fill in fills:
                    key=str(fill["id"])
                    if key in seen:continue
                    seen.add(key)
                    amount=float(fill["qty"]);fee=float(fill["commission"]);pnl=float(fill["realizedPnl"])
                    if not all(math.isfinite(v) for v in (amount,fee,pnl)) or amount<=0 or fee<0 or fill["commissionAsset"]!="USDT":return False
                    if order["side"]==campaign.side:opened+=amount
                    else:closed+=amount
                    net+=pnl-fee
            if len(seen)<2 or opened<=0 or not math.isclose(opened,closed,rel_tol=1e-12,abs_tol=1e-12):return False
            campaign.tags["verified_trade_result"]={"source":"BINANCE_USER_TRADES","fees_known":True,"net_pnl":net,
                "closed_at":int(time.time()*1000),"fill_count":len(seen)}
            self.db.save_campaign(campaign);return True
        except Exception:
            return False  # Incomplete accounting never grants a re-entry cycle.

    @serialized_campaign_operation
    def _arm_entry(self, candidate: FuturesCandidate):
        blocker = new_risk_symbol_blocker(candidate.signal.symbol)
        if blocker:
            raise RuntimeError(blocker)
        self._require_new_risk_controls()
        self._require_entry_time()
        if self.dry_run:
            self.db.log_event("INFO", "futures_dry_run_entry_blocked", "DRY_RUN=true; conditional entry not submitted", {"symbol": candidate.symbol})
            return {"state": "DRY_RUN_BLOCKED", "symbol": candidate.symbol}
        signal = candidate.signal
        self.db.require_unconsumed_campaign_signal(signal.signal_id)
        if new_exposure_blocker(signal.strategy_profile):
            raise RuntimeError(new_exposure_blocker(signal.strategy_profile))
        selected_profile=os.getenv("WILLIAMS_SIGNAL_PROFILE",UNIFIED).strip().upper()
        if not profile_allows_source(selected_profile,signal.strategy_profile):
            raise RuntimeError("Williams signal source changed before Futures entry")
        reentry=self._ntd_reentry_source(signal) if signal.strategy_profile==NTD else None
        market_close=bool(reentry and signal.signal_type==SignalType.ZONE_ADD_ON and signal.execution_semantics=="MARKET_ON_CLOSE")
        if signal.execution_semantics != "STOP_ENTRY" and not market_close:
            raise RuntimeError("Unsupported signal execution semantics: " + signal.execution_semantics)
        if reentry:signal=__import__("dataclasses").replace(signal,role=SignalRole.ENTRY)
        if signal.role!=SignalRole.ENTRY or _signal_profile_entry_block_reason(signal.strategy_profile):
            raise RuntimeError("Invalid edition-specific initiating signal")
        if signal.strategy_profile==NTD and signal.signal_type not in {SignalType.FRACTAL,SignalType.AO_SAUCER,SignalType.AO_ZERO_LINE,SignalType.AO_TWIN_PEAKS,SignalType.AC_SIGNAL,SignalType.ZONE_ADD_ON,SignalType.BALANCE_LINE}:
            raise RuntimeError("Signal does not belong to NTD")
        if signal.strategy_profile==NTD and signal.signal_type!=SignalType.FRACTAL and not reentry:
            raise RuntimeError("NTD must initiate with its first external fractal")
        if signal.strategy_profile==NTD and not reentry and not signal.setup_context.get("ntd_initial",{}).get("eligible",False):
            raise RuntimeError("NTD_SLEEP_OR_FIRST_BREAKOUT_NOT_PROVEN")
        if signal.strategy_profile==COURSE and signal.signal_type not in {SignalType.COURSE_HUMP,SignalType.COURSE_THUMB,SignalType.COURSE_SQUAT}:
            raise RuntimeError("Course requires a Course initiating formation")
        symbol = signal.symbol
        if signal.strategy_profile != TC2 and candidate.trade_mode == "CORRECTION":
            verified = correction_entry_context(self.scanner.wave_hierarchy(symbol, refresh=True),
                candidate.side, signal.signal_bar_time_ms, signal.signal_type.value)
            if not verified["allowed"]:
                raise RuntimeError("CORRECTION_CONTEXT_INVALIDATED: " + verified["reason"])
        trigger = self._normalize_price(
            symbol,
            signal.trigger_price,
            upward=signal.side == "BUY",
        )
        stop = self._normalize_price(
            symbol,
            signal.protective_reference,
            upward=signal.side == "SELL",
        )
        if signal.strategy_profile==COURSE:
            higher=closed_strategy_frame(fetch_klines(self.client,symbol,"6h",limit=80),"6h",
                int(time.time()*1000)+int(getattr(self.client,"time_offset_ms",0)))
            higher_bars=wave_bars_from_dataframe(higher)
            if len(higher_bars)<40 or any(b.t-a.t!=FRAME_MS["6h"] for a,b in zip(higher_bars,higher_bars[1:])):
                raise RuntimeError("COURSE_AIRBAG_HISTORY_NOT_PROVEN")
            airbag=course_airbag_stop("LONG" if signal.side=="BUY" else "SHORT",higher_bars,self._tick(symbol))
            if airbag is None:raise RuntimeError("COURSE_AIRBAG_UNAVAILABLE")
            stop=course_initial_protection("LONG" if signal.side=="BUY" else "SHORT",stop,airbag,trigger)
            if stop is None:raise RuntimeError("COURSE_FORMATION_OR_AIRBAG_ALREADY_INVALIDATED")
        if signal.side == "BUY":
            if stop >= trigger:
                raise RuntimeError("LONG protective stop is not below entry trigger")
        else:
            if stop <= trigger:
                raise RuntimeError("SHORT protective stop is not above entry trigger")

        # D1/H4 are market context and candidate-ranking inputs only.
        # TC2 WM1, WM2 and WM3 are independent H1 entries; no independent
        # higher-timeframe directional confirmation is a prerequisite.

        current = float(self.client.ticker_price(symbol).get("price", 0) or 0)
        if current <= 0:
            raise RuntimeError("invalid current price")
        if market_close:
            reason=market_on_close_reason(signal.signal_bar_time_ms,FRAME_MS.get(signal.timeframe,0),
                int(time.time()*1000)+int(getattr(self.client,"time_offset_ms",0)),signal.trigger_price,current)
            if reason:raise RuntimeError(reason)
            trigger=close_entry_bound(signal.side,signal.trigger_price,self._tick(symbol))
        self._ensure_symbol_config(symbol)
        if not market_close and signal.side == "BUY" and current >= trigger:
            raise RuntimeError("LONG trigger already crossed")
        if not market_close and signal.side == "SELL" and current <= trigger:
            raise RuntimeError("SHORT trigger already crossed")

        entry_ok, entry_reason = self._daily_entry_guard()
        if not entry_ok:
            raise RuntimeError(entry_reason)

        equity = self._equity()
        available_margin = self._available_margin()
        initial_risk_pct = min(
            self._initial_risk_pct(signal.strategy_profile),
            self._portfolio_available_risk_pct(equity),
        )
        if initial_risk_pct <= 0:
            raise RuntimeError("portfolio risk budget exhausted")
        qty, risk_quote, notional = self._size_from_risk(
            symbol, trigger, stop, initial_risk_pct,
            equity=equity, available_margin=available_margin,
        )
        course_quantity=None
        course_context=None
        if signal.strategy_profile==COURSE:
            course_context=course_active_context(self.scanner.wave_hierarchy(symbol,refresh=True),signal.side)
            # Current H1 W3/W5 labels do not prove genesis of the illustrated
            # FIRST larger wave. Do not bootstrap a late campaign from them.
            if not course_context or course_context["phase"]!="W1":
                raise RuntimeError("COURSE_INITIAL_PARENT_CHILD_DEGREE_UNPROVEN")
            course_quantity=course_initial_quantity(qty,*self._course_quantity_grid(symbol))
            if course_quantity["status"]!="EXACT_COURSE_QUANTITY":raise RuntimeError(course_quantity["reason"])
            admitted=float(course_quantity["quantity"])
            if Decimal(str(self._normalize_qty(symbol,admitted)))!=Decimal(course_quantity["quantity"]):
                raise RuntimeError("COURSE_FULL_INITIAL_QUANTITY_FILTER_CHANGED")
            ratio=admitted/qty;qty=admitted;risk_quote*=ratio;notional*=ratio
        self._validate_entry_leverage(symbol, qty, trigger, stop, signal.side)
        # Reservation, ownership claims and signal arming commit as one unit.
        # No exchange POST can occur before this durable transaction succeeds.
        cid = self._client_id("ENTRY")
        with self.db.transaction():
            if not self.db.try_claim_state(f"entry_client_order_id:{symbol}", cid):
                raise RuntimeError(f"{symbol}: pending entry already exists")
            campaign = self.engine.create_campaign(signal, initial_risk_pct=initial_risk_pct)
            if reentry:
                campaign.tags["ntd_reentry_owner_id"]=reentry.campaign_id
            campaign.initial_stop_price = stop
            campaign.current_stop_price = stop
            campaign.tags["signal_bar_time_ms"] = int(signal.signal_bar_time_ms)
            campaign.tags["last_signal_time_ms"] = max(int(campaign.tags.get("last_signal_time_ms",0)),int(signal.signal_bar_time_ms))
            campaign.tags["directional_context_at_entry"] = dict(candidate.directional_context)
            campaign.tags["scanner_score_at_entry"] = float(candidate.score)
            campaign.tags["trade_mode"] = "TREND" if signal.strategy_profile == TC2 else candidate.trade_mode
            campaign.tags["strategy_profile"] = signal.strategy_profile
            if signal.strategy_profile==NTD:
                campaign.tags["ntd_cycle_basis"]="AUTHENTICATED_PROFITABLE_REENTRY" if reentry else "FIRST_EXTERNAL_FRACTAL"
            campaign.tags["setup_context"] = dict(signal.setup_context)
            if signal.strategy_profile==TC2:
                campaign.tags["tc2_reverse_pyramid"]={"policy":TC2_PYRAMID_POLICY,
                    "unit_quantity":None,"completed_quantities":[]}
            if signal.strategy_profile==COURSE:
                campaign.tags["course_initial_quantity"]=course_quantity
                campaign.tags["course_plan"]={"stage":"W1","origin_at":course_context["origin_at"],
                    "unit_is_actual":False,"policy":"COURSE_EXACT_CONTRACT_UNITS_V1"}
            campaign.tags["pending_order_type"] = "MARKET" if market_close else "STOP_MARKET"
            campaign.tags["correction_context"] = dict(candidate.correction_context)
            campaign.pending_risk_quote = risk_quote
            campaign.capital_reserved_quote = notional / self.config.leverage_for(symbol)
            campaign.tags["futures_leverage"] = self.config.leverage_for(symbol)
            campaign.tags["pending_order_quantity"] = qty
            campaign.tags["pending_risk_equity"]=equity
            campaign.tags["pending_order_trigger"] = trigger
            campaign.tags["last_signal_time_ms"] = max(int(campaign.tags.get("last_signal_time_ms",0)),int(signal.signal_bar_time_ms))
            campaign.tags["signal_bar_time_ms"] = int(signal.signal_bar_time_ms)
            campaign.tags["pending_order_stop"] = stop
            campaign.tags["pending_order_client_id"] = cid
            if signal.strategy_profile==COURSE:campaign.tags["course_initial_client_id"]=campaign.tags["pending_order_client_id"]
            pending_signal = PendingSignal(signal=signal)
            pending_signal.transition(SignalState.VALIDATED)
            campaign.tags["pending_signal"] = pending_signal.to_dict()
            if reentry and not self.db.try_claim_state("ntd_reentry_consumed:"+reentry.campaign_id,campaign.campaign_id):
                raise RuntimeError("NTD profit cycle was already consumed")
            self.db.reserve_campaign_risk(
                campaign, equity_quote=equity,
                portfolio_limit_pct=self.config.max_total_risk_pct,
            )
            self.db.set_campaign_signal_state(signal.signal_id, SignalState.VALIDATED.value)
            self.engine.arm_entry(campaign, signal)
            self._set_state(symbol, "ENTRY_PENDING")

            intent = OrderIntent.new(
                symbol,
                signal.side,
                "MARKET" if market_close else "STOP_MARKET",
                required_context_versions={},
                hypothesis_id=f"WILLIAMS_{signal.signal_type.value}",
                invalidation_level=stop,
                quantity=self.client.decimal_format(qty),
                client_order_id=cid,
                purpose="CAMPAIGN_ENTRY",
                permission_interval=signal.timeframe,
                campaign_id=campaign.campaign_id,
                signal_id=signal.signal_id,
                risk_quote=risk_quote,
                capital_reserved_quote=campaign.capital_reserved_quote,
            )
            self.db.prepare_campaign_intent(intent,campaign,trigger_price=trigger)
        try:
            result = self._submit(
                intent,
                lambda: self.client.order_safe(
                    symbol,
                    signal.side,
                    "MARKET" if market_close else "STOP_MARKET",
                    quantity=self.client.decimal_format(qty),
                    stop_price=None if market_close else self.client.decimal_format(trigger),
                    new_client_order_id=cid,
                ),
                lambda _snapshot: None,
            )
            self.db.save_campaign_order(
                PendingOrderRecord(
                    order_id=str(result.get("orderId", "")),
                    client_order_id=cid,
                    symbol=symbol,
                    side=signal.side,
                    order_type="MARKET" if market_close else "STOP_MARKET",
                    purpose="ENTRY",
                    status=str(result.get("status", "NEW")),
                    stop_price=trigger,
                    quantity=qty,
                    risk_quote=risk_quote,
                    capital_reserved_quote=campaign.capital_reserved_quote,
                    signal_id=signal.signal_id,
                    campaign_id=campaign.campaign_id,
                )
            )
            try:SignalJournal(self.db).order(symbol,signal.signal_id,result,int(time.time()*1000))
            except Exception:pass
            pending_signal.order_id = str(result.get("orderId", ""))
            pending_signal.client_order_id = cid
            pending_signal.transition(SignalState.ARMED)
            campaign.tags["pending_signal"] = pending_signal.to_dict()
            campaign.tags["pending_order_id"] = str(result.get("orderId", ""))
            self.db.save_campaign(campaign)
            if market_close:self._reconcile_pending()
            return {"campaign_id": campaign.campaign_id, "order_id": result.get("orderId"), "client_order_id": cid, "trigger_price": trigger, "stop_price": stop, "quantity": qty}
        except ExposureNotSubmittedError:
            raise
        except Exception:
            if market_close:self._reconcile_pending()
            self._set_state(symbol, "RECONCILE_REQUIRED")
            raise

    @serialized_campaign_operation
    def _arm_add_on(self, campaign, signal):
        # A legacy/pending owner does not authorize an arbitrary, partially
        # populated add-on object. Reject malformed evidence before touching
        # the exchange or attempting campaign-state transitions.
        blocker = new_risk_symbol_blocker(getattr(signal, "symbol", None))
        if blocker:
            raise RuntimeError(blocker)
        if any(not hasattr(signal, field) for field in ("timeframe", "signal_id")):
            raise RuntimeError("FUTURES_ADD_ON_SIGNAL_UNVERIFIED")
        self._require_new_risk_controls()
        self._require_entry_time()
        if signal.symbol!=campaign.symbol or signal.timeframe!=campaign.execution_timeframe:
            raise RuntimeError("Add-on symbol/timeframe does not match the campaign")
        admitted_key=f"campaign_signal_admitted:{campaign.campaign_id}:{signal.signal_id}"
        if self.db.state_get(admitted_key,""):
            raise RuntimeError("This campaign signal was already admitted; reconcile instead of resubmitting")
        self.db.require_unconsumed_campaign_signal(signal.signal_id)
        profile=campaign.tags.get("strategy_profile",TC2)
        if new_exposure_blocker(profile) or new_exposure_blocker(signal.strategy_profile):
            raise RuntimeError("WILLIAMS_SOURCE_OBSERVATION_ONLY")
        if signal.strategy_profile!=profile:
            raise RuntimeError("Add-on profile does not match the durable campaign edition")
        if profile==NTD and campaign.tags.get("ntd_cycle_basis") not in {"FIRST_EXTERNAL_FRACTAL","AUTHENTICATED_PROFITABLE_REENTRY"}:
            raise RuntimeError("NTD_OWNED_FRACTAL_OR_PROFITABLE_CYCLE_NOT_PROVEN")
        if not profile_allows_source(os.getenv("WILLIAMS_SIGNAL_PROFILE",UNIFIED).strip().upper(),profile):
            raise RuntimeError("ADDITION_SOURCE_PROFILE_CHANGED_BEFORE_SUBMISSION")
        if profile==NTD and signal.signal_type.value not in NTD_FAMILIES:
            raise RuntimeError("Signal does not belong to NTD")
        if profile==NTD and not addition_signal_time_allowed(signal,campaign):
            raise RuntimeError("NTD addition must be a distinct formation in the owned fractal cycle")
        market_close=(profile==NTD and signal.signal_type==SignalType.ZONE_ADD_ON and signal.execution_semantics=="MARKET_ON_CLOSE")
        if signal.execution_semantics != "STOP_ENTRY" and not market_close:
            raise RuntimeError("Unsupported signal execution semantics: " + signal.execution_semantics)
        if self.dry_run:
            self.db.log_event("INFO", "futures_dry_run_add_on_blocked", "DRY_RUN=true; conditional add-on not submitted", {"symbol": campaign.symbol})
            return {"state": "DRY_RUN_BLOCKED", "symbol": campaign.symbol}
        if signal.side != campaign.side:
            raise RuntimeError("add-on direction mismatch")
        trigger = self._normalize_price(
            signal.symbol,
            signal.trigger_price,
            upward=signal.side == "BUY",
        )
        current = float(self.client.ticker_price(signal.symbol).get("price", 0) or 0)
        if market_close:
            reason=market_on_close_reason(signal.signal_bar_time_ms,FRAME_MS.get(signal.timeframe,0),
                int(time.time()*1000)+int(getattr(self.client,"time_offset_ms",0)),signal.trigger_price,current)
            if reason:raise RuntimeError(reason)
            trigger=close_entry_bound(signal.side,signal.trigger_price,self._tick(signal.symbol))
        elif (signal.side == "BUY" and current >= trigger) or (signal.side == "SELL" and current <= trigger):
            raise RuntimeError("add-on trigger already crossed")
        if profile in OWNED_LIFECYCLE_PROFILES:
            require_profitable_position(campaign.side,campaign.average_entry_price,current,trigger)
        self._ensure_symbol_config(signal.symbol)

        add_ok, add_reason = self._daily_entry_guard()
        if not add_ok:
            raise RuntimeError(add_reason)

        stop = self._normalize_price(
            signal.symbol,
            campaign.current_stop_price,
            upward=signal.side == "SELL",
        )
        equity = self._equity()
        available_margin = self._available_margin()
        add_risk_pct = min(
            self._next_add_risk_pct(campaign, equity=equity),
            self._portfolio_available_risk_pct(equity),
        )
        if add_risk_pct <= 0:
            raise RuntimeError("portfolio risk budget exhausted for add-on")
        qty, risk_quote, notional = self._size_from_risk(
            signal.symbol,
            trigger,
            stop,
            add_risk_pct,
            equity=equity, available_margin=available_margin,
        )
        if profile==TC2 and campaign.tags.get("tc2_reverse_pyramid") is not None:
            required=tc2_next_tranche(campaign.tags["tc2_reverse_pyramid"],
                owned_quantity=campaign.position_qty,additions=campaign.additions)
            admitted=cap_book_tranche(required,qty)
            # Quantization must not alter the fixed multiple of the actual unit.
            if Decimal(str(self._normalize_qty(signal.symbol,admitted)))!=required:
                raise RuntimeError("TC2_PYRAMID_QUANTITY_FILTER_CHANGED")
            ratio=admitted/qty;qty=admitted;risk_quote*=ratio;notional*=ratio
        if profile==COURSE and campaign.tags.get("course_plan"):
            plan=campaign.tags["course_plan"]
            if campaign.tags.get("course_quantity_blocker") or not plan.get("unit_is_actual"):
                raise RuntimeError("COURSE_PREVIOUS_EXACT_STAGE_FILL_UNVERIFIED")
            context=course_active_context(self.scanner.wave_hierarchy(signal.symbol),signal.side,plan["origin_at"])
            next_stage=course_next_stage(plan["stage"],context["phase"],True,context.get("w3_to_w1_ratio")) if context else None
            units=course_target(next_stage,context.get("w3_to_w1_ratio")) if context else None
            if units is None:raise RuntimeError("COURSE_STAGE_OR_W3_W1_RATIO_UNCONFIRMED")
            exact=course_stage_quantity(plan["unit_quantity"],plan["stage"],next_stage,campaign.position_qty,
                *self._course_quantity_grid(signal.symbol),risk_cap=qty,w3_to_w1_ratio=context.get("w3_to_w1_ratio"))
            if exact["status"]!="EXACT_COURSE_QUANTITY":raise RuntimeError(exact["reason"])
            if exact["action"]!="ADD":raise RuntimeError("COURSE_ADDITION_MUST_INCREASE_OWNED_STAGE")
            admitted=float(exact["quantity"]);target=float(exact["target_quantity"])
            if Decimal(str(self._normalize_qty(signal.symbol,admitted)))!=Decimal(exact["quantity"]):
                raise RuntimeError("COURSE_FULL_TRANCHE_QUANTITY_FILTER_CHANGED")
            ratio=admitted/qty;qty=admitted;risk_quote*=ratio;notional*=ratio
            campaign.tags["course_pending_add_stage"]=next_stage
            campaign.tags["course_pending_add_target"]=target
            campaign.tags["course_pending_add_quantity"]=exact
        self._validate_entry_leverage(signal.symbol, qty, trigger, stop, signal.side)
        campaign.tags["pending_order_quantity"] = qty
        campaign.tags["pending_order_stop"]=stop
        campaign.tags["pending_risk_equity"]=equity
        campaign.tags["pending_order_trigger"] = trigger
        campaign.tags["pending_order_type"] = "MARKET" if market_close else "STOP_MARKET"
        campaign.pending_risk_quote = risk_quote
        campaign.capital_reserved_quote = notional / self.config.leverage_for(signal.symbol)
        campaign.tags["pending_order_client_id"] = self._client_id("ADD")
        if profile==COURSE:campaign.tags["course_pending_add_client_id"]=campaign.tags["pending_order_client_id"]
        campaign.tags["last_signal_time_ms"] = max(int(campaign.tags.get("last_signal_time_ms",0)),int(signal.signal_bar_time_ms))
        cid = campaign.tags["pending_order_client_id"]
        add_signal = __import__("dataclasses").replace(signal, role=SignalRole.ADD_ON)
        pending_signal = PendingSignal(signal=add_signal)
        pending_signal.transition(SignalState.VALIDATED)
        campaign.tags["pending_signal"] = pending_signal.to_dict()

        # Cross-symbol risk reservation and both ownership claims are serialized
        # by SQLite BEGIN IMMEDIATE before the add-on can reach Binance.
        with self.db.transaction():
            if not self.db.try_claim_state(admitted_key,"true"):
                raise RuntimeError("This campaign signal is already owned by another admission")
            if not self.db.try_claim_state(f"entry_client_order_id:{signal.symbol}", cid):
                raise RuntimeError(f"{signal.symbol}: another pending order exists")
            self.db.reserve_campaign_risk(
                campaign, equity_quote=equity,
                portfolio_limit_pct=self.config.max_total_risk_pct,
            )
            self.db.set_campaign_signal_state(add_signal.signal_id, SignalState.VALIDATED.value)
            self.engine.arm_add_on(
                campaign,
                add_signal,
                risk_quote=risk_quote,
                capital_reserved_quote=campaign.capital_reserved_quote,
            )
            intent = OrderIntent.new(
                signal.symbol,
                signal.side,
                "MARKET" if market_close else "STOP_MARKET",
                required_context_versions={},
                hypothesis_id=f"WILLIAMS_ADD_{signal.signal_type.value}",
                invalidation_level=stop,
                quantity=self.client.decimal_format(qty),
                client_order_id=cid,
                purpose="CAMPAIGN_ADD_ON",
                campaign_id=campaign.campaign_id,
                signal_id=signal.signal_id,
                risk_quote=risk_quote,
                capital_reserved_quote=campaign.capital_reserved_quote,
            )
            self.db.prepare_campaign_intent(intent,campaign,trigger_price=trigger)
        try:
            result = self._submit(
                intent,
                lambda: self.client.order_safe(
                    signal.symbol,
                    signal.side,
                    "MARKET" if market_close else "STOP_MARKET",
                    quantity=self.client.decimal_format(qty),
                    stop_price=None if market_close else self.client.decimal_format(trigger),
                    new_client_order_id=cid,
                ),
                lambda _snapshot: None,
            )
        except ExposureNotSubmittedError:
            raise
        except Exception:
            if market_close:self._reconcile_pending()
            raise
        self.db.save_campaign_order(
            PendingOrderRecord(
                order_id=str(result.get("orderId", "")),
                client_order_id=cid,
                symbol=signal.symbol,
                side=signal.side,
                order_type="MARKET" if market_close else "STOP_MARKET",
                purpose="ADD_ON",
                status=str(result.get("status", "NEW")),
                stop_price=trigger,
                quantity=qty,
                risk_quote=risk_quote,
                capital_reserved_quote=campaign.capital_reserved_quote,
                signal_id=signal.signal_id,
                campaign_id=campaign.campaign_id,
            )
        )
        pending_signal.order_id = str(result.get("orderId", ""))
        pending_signal.client_order_id = cid
        pending_signal.transition(SignalState.ARMED)
        campaign.tags["pending_signal"] = pending_signal.to_dict()
        campaign.tags["pending_order_id"] = str(result.get("orderId", ""))
        self.db.save_campaign(campaign)
        if market_close:self._reconcile_pending()
        return {"campaign_id": campaign.campaign_id, "order_id": result.get("orderId"), "client_order_id": cid, "trigger_price": trigger, "quantity": qty}

    def _cancel(self, symbol, order_id, purpose="CAMPAIGN_CANCEL"):
        intent = OrderIntent.new(
            symbol,
            "SELL",
            "CANCEL",
            required_context_versions={},
            client_order_id=self._client_id("CANCEL"),
            purpose="CAMPAIGN_CANCEL",
        )
        return self._submit(
            intent,
            lambda: self.client.cancel_order(symbol, order_id=order_id),
            lambda _snapshot: None,
        )

    @serialized_campaign_operation
    def cancel_pending_entries(self, only_symbol=None):
        """Cancel only durably owned entry intents, then resolve any racing fill."""
        errors = []
        for symbol, cid in list(self._pending_entries()):
            if only_symbol is not None and symbol != only_symbol:
                continue
            try:
                campaign = self._active_campaign(symbol)
                if campaign is None or campaign.tags.get("pending_order_client_id") != cid:
                    raise RuntimeError("Pending entry lacks a matching durable campaign")
                conditional=campaign.tags.get("pending_order_type","STOP_MARKET")!="MARKET"
                order = self.client.get_order(symbol, orig_client_order_id=cid, conditional=conditional)
                if str(order.get("status", "")).upper() not in {"FILLED", "CANCELED", "CANCELLED", "EXPIRED", "EXPIRED_IN_MATCH", "REJECTED"}:
                    intent = OrderIntent.new(symbol, campaign.side, "CANCEL", {}, client_order_id=cid,
                        purpose="CAMPAIGN_CANCEL_ENTRY", campaign_id=campaign.campaign_id)
                    self._submit(intent, lambda: self.client.cancel_order(symbol, order_id=order["orderId"]))
                confirmed = self.client.get_order(symbol, orig_client_order_id=cid, conditional=conditional)
                if str(confirmed.get("status", "")).upper() not in {"FILLED", "CANCELED", "CANCELLED", "EXPIRED", "EXPIRED_IN_MATCH", "REJECTED"}:
                    raise RuntimeError("Entry cancellation is not terminal on the exchange")
            except Exception as exc:
                self._set_state(symbol, "RECONCILE_REQUIRED")
                errors.append(f"{symbol}: {exc}")
        self._reconcile_pending()
        pending = [(symbol, cid) for symbol, cid in self._pending_entries() if only_symbol is None or symbol == only_symbol]
        return {"ok": not errors and not pending, "errors": errors, "pending_entries": len(pending)}

    @serialized_campaign_operation
    def _protect(self, campaign):
        symbol = campaign.symbol
        qty = abs(float(campaign.position_qty))
        if not math.isfinite(qty) or qty <= 0:
            raise RuntimeError("cannot protect empty position")
        side = "SELL" if campaign.side == "BUY" else "BUY"
        cid = self._client_id("STOP")
        # Ownership must survive a crash/lost response between POST and its reply.
        campaign.tags["protective_order_client_id"] = cid
        self.db.save_campaign_order(PendingOrderRecord(
            order_id="", client_order_id=cid, symbol=symbol, side=side,
            order_type="STOP_MARKET", purpose="PROTECTION", status="PENDING",
            stop_price=float(campaign.current_stop_price), quantity=qty,
            campaign_id=campaign.campaign_id, signal_id=campaign.current_signal_id,
        ))
        self.db.save_campaign(campaign)
        intent = OrderIntent.new(
            symbol,
            side,
            "STOP_MARKET",
            required_context_versions={},
            client_order_id=cid,
            purpose="CAMPAIGN_PROTECTION",
            campaign_id=campaign.campaign_id,
            signal_id=campaign.current_signal_id,
        )
        result = self._submit(
            intent,
            lambda: self.client.order_safe(
                symbol,
                side,
                "STOP_MARKET",
                stop_price=self.client.decimal_format(campaign.current_stop_price),
                new_client_order_id=cid,
                close_position=True,
                working_type="MARK_PRICE",
            ),
            lambda _snapshot: None,
        )
        result = self.client.get_order(symbol, order_id=result.get("orderId"), conditional=True)
        if not self._protection_matches(campaign, result):
            raise RuntimeError("exchange did not confirm the exact campaign protective stop")
        campaign.tags["protective_order_id"] = str(result.get("orderId", ""))
        campaign.tags["protective_order_client_id"] = cid
        self.db.save_campaign_order(
            PendingOrderRecord(
                order_id=str(result.get("orderId", "")),
                client_order_id=cid,
                symbol=symbol,
                side=side,
                order_type="STOP_MARKET",
                purpose="PROTECTION",
                status=str(result.get("status", "NEW")),
                stop_price=float(campaign.current_stop_price),
                quantity=qty,
                risk_quote=campaign.open_risk_quote,
                signal_id=campaign.current_signal_id,
                campaign_id=campaign.campaign_id,
            )
        )
        self.db.save_campaign(campaign)
        return result

    @serialized_campaign_operation
    def _replace_protection(self, campaign, proposed, *, allow_same_price: bool = False):
        """Place the new reduce-only stop before removing the old stop."""
        current = float(campaign.current_stop_price or 0)
        if not stop_only_reduces_risk(campaign.side, current, proposed):
            return False
        if not allow_same_price and Decimal(str(proposed)) == Decimal(str(current)):
            return False
        symbol = campaign.symbol
        proposed = self._normalize_price(
            symbol,
            proposed,
            upward=campaign.side == "SELL",
        )
        # The transport uses the grid-normalized value, not the raw proposal.
        if not stop_only_reduces_risk(campaign.side, current, proposed):
            return False
        if not allow_same_price and Decimal(str(proposed)) == Decimal(str(current)):
            return False
        old_order_id = str(campaign.tags.get("protective_order_id", "") or "")
        qty = abs(float(campaign.position_qty))
        if not math.isfinite(qty) or qty <= 0:
            raise RuntimeError("cannot replace protection for empty position")
        side = "SELL" if campaign.side == "BUY" else "BUY"
        cid = self._client_id("STOP")
        campaign.tags["pending_protection_client_id"] = cid
        campaign.tags["pending_protection_price"] = proposed
        # A stale snapshot must not leave a phantom pending protective order.
        with self.db.transaction():
            self.db.save_campaign(campaign)
            self.db.save_campaign_order(PendingOrderRecord(
                order_id="", client_order_id=cid, symbol=symbol, side=side,
                order_type="STOP_MARKET", purpose="PROTECTION", status="PENDING",
                stop_price=proposed, quantity=qty, campaign_id=campaign.campaign_id,
                signal_id=campaign.current_signal_id,
            ))
        intent = OrderIntent.new(
            symbol,
            side,
            "STOP_MARKET",
            required_context_versions={},
            client_order_id=cid,
            purpose="CAMPAIGN_TRAIL",
            campaign_id=campaign.campaign_id,
            signal_id=campaign.current_signal_id,
        )
        result = self._submit(
            intent,
            lambda: self.client.order_safe(
                symbol,
                side,
                "STOP_MARKET",
                stop_price=self.client.decimal_format(proposed),
                new_client_order_id=cid,
                close_position=True,
                working_type="MARK_PRICE",
            ),
            lambda _snapshot: None,
        )
        submitted_id = str(result.get("orderId", "") or "")
        if not submitted_id or submitted_id == old_order_id:
            self._set_state(symbol, "RECONCILE_REQUIRED")
            raise RuntimeError("replacement protection was not confirmed; retaining old stop")
        # Persist transport identity independently of later confirmation.
        campaign.tags["pending_protection_order_id"] = submitted_id
        self.db.save_campaign(campaign)
        result = self.client.get_order(symbol, order_id=submitted_id, conditional=True)
        new_order_id = str(result.get("orderId", "") or "")
        if (new_order_id != submitted_id or new_order_id == old_order_id
                or str(result.get("clientOrderId", "")) != cid
                or not self._protection_matches(campaign, result)):
            self._set_state(symbol, "RECONCILE_REQUIRED")
            raise RuntimeError("replacement protection was not confirmed; retaining old stop")
        # Persist the new stop before touching the old one. Recovery can then
        # prove ownership even if the process crashes during replacement.
        with self.db.transaction():
            self.db.save_campaign_order(
                PendingOrderRecord(
                    order_id=new_order_id,
                    client_order_id=cid,
                    symbol=symbol,
                    side=side,
                    order_type="STOP_MARKET",
                    purpose="PROTECTION",
                    status=str(result.get("status", "NEW")),
                    stop_price=proposed,
                    quantity=qty,
                    risk_quote=campaign.open_risk_quote,
                    signal_id=campaign.current_signal_id,
                    campaign_id=campaign.campaign_id,
                )
            )
            campaign.current_stop_price = proposed
            campaign.structural_stop_source = "3_5_BAR_STRUCTURE"
            campaign.tags["protective_order_id"] = new_order_id
            campaign.tags["protective_order_client_id"] = cid
            campaign.tags.pop("pending_protection_client_id", None)
            campaign.tags.pop("pending_protection_price", None)
            campaign.tags.pop("pending_protection_order_id", None)
            self.db.save_campaign(campaign)

        if old_order_id and old_order_id != "0" and old_order_id != new_order_id:
            try:
                self._cancel(symbol, old_order_id, "CAMPAIGN_OLD_STOP_CANCEL")
            except Exception as exc:
                self.db.log_event(
                    "ERROR",
                    "futures_old_stop_cancel_failed",
                    str(exc),
                    {"symbol": symbol, "old_order_id": old_order_id, "new_order_id": new_order_id},
                )
                self._set_state(symbol, "RECONCILE_REQUIRED")
                campaign.reconciliation_state = "REQUIRED"
                campaign.health = "RED"
                self.db.save_campaign(campaign)
                raise
        return True


    def _revalidate_ntd_exit(self,campaign,reason):
        if market_exit_blocker(NTD,reason):raise RuntimeError("NTD_EXIT_REQUIRES_OWN_BOOK_RULE")
        now=int(time.time()*1000)+int(getattr(self.client,"time_offset_ms",0))
        closed=closed_strategy_frame(fetch_klines(self.client,campaign.symbol,"1h",limit=220),"1h",now)
        bars=wave_bars_from_dataframe(closed)
        if closed_h1_history_blocker(bars,now):raise RuntimeError("NTD_EXIT_H1_HISTORY_UNVERIFIED")
        if reason in {"TEETH_CLOSE_EXIT","LIPS_CLOSE_EXIT","NTD_FIVE_ZONE_PROTECTION_CROSSED"}:
            ind=calculate_indicators(closed,canonical_indicator_config_from_env())
            def values(name):
                column=next((n for n in (name+"_current",name+"_shifted",name) if n in ind),None)
                return [float(v) for v in ind[column]] if column else [float("nan")]*len(ind)
            plan=ntd_management_plan("LONG" if campaign.side=="BUY" else "SHORT",bars,
                values("teeth"),values("lips"),values("ao"),values("ac"),self._tick(campaign.symbol),
                int(campaign.tags.get("position_open_observed_at_ms",0)),campaign.tags.get("edition_management",{}))
            if reason=="NTD_FIVE_ZONE_PROTECTION_CROSSED":
                stop=plan["stop"];mark=float(self.client.mark_price(campaign.symbol).get("markPrice",0))
                if stop is None or not math.isfinite(mark) or mark<=0 or not (mark<=stop if campaign.side=="BUY" else mark>=stop):
                    raise RuntimeError("NTD_ZONE_STOP_NO_LONGER_CROSSED")
            elif plan["exit_reason"]!=reason:raise RuntimeError("NTD_CLOSED_LINE_EXIT_NO_LONGER_VALID")
        else:
            self._require_ntd_opposite_profit(campaign)
            current=float(self.client.ticker_price(campaign.symbol).get("price",0))
            if self._triggered_opposite_from_history(campaign,closed,self._tick(campaign.symbol),current) is None:
                raise RuntimeError("NTD_OPPOSITE_TRIGGER_NO_LONGER_VALID")

    def _require_ntd_opposite_profit(self,campaign):
        row=self.client.mark_price(campaign.symbol)
        if not isinstance(row,dict) or row.get("symbol")!=campaign.symbol:
            raise RuntimeError("NTD_OPPOSITE_EXIT_MARK_UNVERIFIED")
        blocker=tc2_opposite_exit_profit_blocker(campaign.side,campaign.average_entry_price,
            row.get("markPrice"),tick=self._tick(campaign.symbol))
        if blocker:raise RuntimeError(blocker)

    def _course_correction_handoff(self,campaign):
        plan=campaign.tags.get("course_plan") or {}
        previous=self.engine.load_campaign(plan.get("motive_campaign_id","")) if plan.get("motive_campaign_id") else None
        proof=previous.tags.get("course_flat_handoff") if previous else None
        opened=int(campaign.tags.get("position_open_observed_at_ms",0))
        if (previous is None or previous.state!=CampaignState.CLOSED or previous.position_qty!=0 or
                previous.symbol!=campaign.symbol or previous.side==campaign.side or previous.tags.get("strategy_profile")!=COURSE or
                previous.exit_reason!="COURSE_W5_TERMINAL_CONFIRMED" or not isinstance(proof,dict) or
                proof.get("source")!="SIGNED_FLAT_COURSE_MOTIVE" or proof.get("motive_campaign_id")!=previous.campaign_id or
                not 0<proof.get("flat_confirmed_at_ms",0)<opened or
                self.db.state_get("course_correction_consumed:"+previous.campaign_id)!=campaign.campaign_id):
            raise RuntimeError("COURSE_CORRECTION_DURABLE_FLAT_HANDOFF_UNVERIFIED")
        return dict(proof,tick=self._tick(campaign.symbol))

    def _course_exit_observation(self,campaign):
        if campaign.tags.get("strategy_profile")!=COURSE:raise RuntimeError("COURSE_EXIT_OWNER_UNVERIFIED")
        now=int(time.time()*1000)+int(getattr(self.client,"time_offset_ms",0))
        frame=closed_strategy_frame(fetch_klines(self.client,campaign.symbol,"1h",limit=260),"1h",now)
        bars=wave_bars_from_dataframe(frame)
        if closed_h1_history_blocker(bars,now):raise RuntimeError("COURSE_EXIT_H1_HISTORY_UNVERIFIED")
        quote=self.client.ticker_price(campaign.symbol)
        if not isinstance(quote,dict) or quote.get("symbol")!=campaign.symbol:
            raise RuntimeError("COURSE_EXIT_LIVE_CONTRACT_UNVERIFIED")
        contract=float(quote.get("price",0))
        if not math.isfinite(contract) or contract<=0:raise RuntimeError("COURSE_EXIT_LIVE_CONTRACT_UNVERIFIED")
        plan=campaign.tags.get("course_plan") or {}
        correction=self._course_correction_handoff(campaign) if plan.get("stage") in {"A_ENTRY","A_REDUCE","C_ADD"} else None
        if plan.get("unit_basis")!="CONFIRMED_INITIAL_FILL" or not plan.get("unit_is_actual"):
            return {"status":"BLOCKED","blocker":"COURSE_ACTUAL_UNIT_BASIS_UNVERIFIED"}
        quantity_blocker=course_owned_quantity_blocker(plan.get("unit_quantity"),plan.get("stage"),campaign.position_qty,
            *self._course_quantity_grid(campaign.symbol),w3_to_w1_ratio=plan.get("w3_to_w1_ratio"))
        if quantity_blocker:return {"status":"BLOCKED","blocker":quantity_blocker}
        hierarchy=self.scanner.wave_hierarchy(campaign.symbol,refresh=True).to_dict()
        return course_exit_plan(hierarchy,campaign.side,plan.get("origin_at",0),plan.get("stage",""),
            int(campaign.tags.get("position_open_observed_at_ms",0)),now,bars,contract,correction)

    def _revalidate_course_exit(self,campaign,reason,*,create=False):
        if reason not in COURSE_BOOK_EXIT_REASONS or reason=="COURSE_STAGE_TRIM":
            raise RuntimeError("COURSE_EXIT_REQUIRES_OWN_BOOK_RULE")
        now=int(time.time()*1000)+int(getattr(self.client,"time_offset_ms",0))
        if campaign.tags.get("strategy_profile")!=COURSE:raise RuntimeError("COURSE_EXIT_OWNER_UNVERIFIED")
        opened=int(campaign.tags.get("position_open_observed_at_ms",0))
        old=campaign.tags.get("course_exit_evidence")
        if not create:
            blocker=course_exit_proof_blocker(old,campaign.campaign_id,campaign.symbol,campaign.side,reason,opened,now)
            if blocker:raise RuntimeError(blocker)
        if reason in COURSE_TERMINAL_REASONS or reason.startswith("COURSE_W3_") or reason.startswith("COURSE_W5_") or reason=="COURSE_CORRECTION_INVALIDATED":
            proof=self._course_exit_observation(campaign)
            if proof.get("status")!="OBSERVED_COURSE_SOURCE_RULE" or proof.get("reason")!=reason:
                raise RuntimeError(proof.get("blocker") or "COURSE_SOURCE_EXIT_NO_LONGER_VALID")
        else:
            frame=closed_strategy_frame(fetch_klines(self.client,campaign.symbol,"1h",limit=260),"1h",now)
            if closed_h1_history_blocker(wave_bars_from_dataframe(frame),now):raise RuntimeError("COURSE_EXIT_H1_HISTORY_UNVERIFIED")
            quote=self.client.ticker_price(campaign.symbol)
            if not isinstance(quote,dict) or quote.get("symbol")!=campaign.symbol:raise RuntimeError("COURSE_EXIT_LIVE_CONTRACT_UNVERIFIED")
            contract=float(quote.get("price",0))
            if not math.isfinite(contract) or contract<=0:raise RuntimeError("COURSE_EXIT_LIVE_CONTRACT_UNVERIFIED")
            if reason=="COURSE_HIGHER_FRAME_AIRBAG_TRIGGERED":
                higher=wave_bars_from_dataframe(closed_strategy_frame(fetch_klines(self.client,campaign.symbol,"6h",limit=80),"6h",now))
                if (len(higher)<40 or any(y.t-x.t!=FRAME_MS["6h"] for x,y in zip(higher,higher[1:])) or
                        not 0<=now-(higher[-1].t+FRAME_MS["6h"])<FRAME_MS["6h"]):
                    raise RuntimeError("COURSE_AIRBAG_HISTORY_UNVERIFIED")
                boundary=course_airbag_stop("LONG" if campaign.side=="BUY" else "SHORT",higher,self._tick(campaign.symbol))
                if boundary is None or not (contract<=boundary if campaign.side=="BUY" else contract>=boundary):
                    raise RuntimeError("COURSE_AIRBAG_NO_LONGER_CROSSED")
                proof={"rule_id":"COURSE:AIRBAG:"+str(higher[-1].t),"boundary":boundary}
            else:
                signal=self._triggered_opposite_from_history(campaign,frame,self._tick(campaign.symbol),contract)
                if (signal is None or signal.strategy_profile!=COURSE or signal.side==campaign.side or
                        signal.role!=SignalRole.ENTRY or signal.execution_semantics!="STOP_ENTRY"):
                    raise RuntimeError("COURSE_OPPOSITE_SOURCE_TRIGGER_UNVERIFIED")
                proof={"rule_id":"COURSE:OPPOSITION:"+signal.signal_id,"signal_id":signal.signal_id,"boundary":signal.trigger_price}
        if reason in COURSE_TERMINAL_REASONS|COURSE_OPPOSITE_REASONS:
            mark=self.client.mark_price(campaign.symbol)
            if not isinstance(mark,dict) or mark.get("symbol")!=campaign.symbol:raise RuntimeError("COURSE_EXIT_LIVE_MARK_UNVERIFIED")
            profit=tc2_opposite_exit_profit_blocker(campaign.side,campaign.average_entry_price,mark.get("markPrice"),
                2*float(os.getenv("FEE_BUFFER_PER_SIDE_PCT","0.001"))+float(os.getenv("RISK_SLIPPAGE_BUFFER_PCT","0.0015")),self._tick(campaign.symbol))
            if profit:raise RuntimeError(profit.replace("TC2_OPPOSITE_EXIT","COURSE_DISCRETIONARY_EXIT"))
        proof.update(reason=reason,owner_id=campaign.campaign_id,symbol=campaign.symbol,side=campaign.side,
                     observed_at_ms=now,trigger_price_basis="CONTRACT_PRICE")
        if create:
            campaign.tags["course_exit_evidence"]=proof;self.db.save_campaign(campaign)
        elif old.get("rule_id")!=proof.get("rule_id") or old.get("boundary")!=proof.get("boundary"):
            raise RuntimeError("COURSE_EXIT_SOURCE_CHANGED_BEFORE_SUBMIT")
        return proof

    def _record_course_flat_handoff(self,campaign,order):
        if campaign.tags.get("strategy_profile")!=COURSE or campaign.exit_reason!="COURSE_W5_TERMINAL_CONFIRMED":return False
        if campaign.tags.get("course_flat_handoff"):return True
        try:
            qty=float(order.get("executedQty",0))
            cid=str(order.get("clientOrderId",""))
            row=self.db.conn.execute("SELECT campaign_id,purpose,quantity FROM campaign_orders WHERE client_order_id=? ORDER BY id DESC LIMIT 1",(cid,)).fetchone()
            if (campaign.state!=CampaignState.CLOSED or campaign.position_qty!=0 or order.get("status")!="FILLED" or
                    order.get("symbol")!=campaign.symbol or order.get("side")==campaign.side or not math.isfinite(qty) or qty<=0 or
                    str(order.get("reduceOnly","")).lower()!="true" or not row or row["campaign_id"]!=campaign.campaign_id or row["purpose"]!="CAMPAIGN_EXIT" or
                    not math.isclose(qty,float(row["quantity"]),rel_tol=1e-12,abs_tol=1e-12) or
                    self._signed_position_qty(self._position(campaign.symbol))!=0 or self.client.open_orders(campaign.symbol)):
                return False
            proof=course_closed_motive_handoff(campaign.campaign_id,campaign.side,
                (campaign.tags.get("course_plan") or {}).get("origin_at",0),campaign.exit_reason,
                int(time.time()*1000)+int(getattr(self.client,"time_offset_ms",0)),
                signed_exit_filled=True,signed_flat=True,orders_clean=True)
            if proof is None:return False
            proof["exit_client_id"]=str(order.get("clientOrderId",""))
            campaign.tags["course_flat_handoff"]=proof;self.db.save_campaign(campaign);return True
        except Exception:return False

    def _course_trim_plan(self,campaign):
        plan=campaign.tags.get("course_plan") or {}
        if (campaign.tags.get("strategy_profile")!=COURSE or not plan.get("unit_is_actual") or
                plan.get("unit_basis")!="CONFIRMED_INITIAL_FILL"):
            return {"status":"BLOCKED","reason":"COURSE_ACTUAL_UNIT_BASIS_UNVERIFIED"}
        now=int(time.time()*1000)+int(getattr(self.client,"time_offset_ms",0))
        closed=closed_strategy_frame(fetch_klines(self.client,campaign.symbol,"1h",limit=260),"1h",now)
        bars=wave_bars_from_dataframe(closed)
        blocker=closed_h1_history_blocker(bars,now)
        if blocker:return {"status":"BLOCKED","reason":"COURSE_TRIM_H1_HISTORY_UNVERIFIED"}
        report=self.scanner.wave_hierarchy(campaign.symbol,refresh=True)
        proof=course_trim_proof(report.to_dict(),campaign.side,plan.get("origin_at",0),plan.get("stage",""),
            int(campaign.tags.get("position_open_observed_at_ms",0)),now,bars)
        if proof["status"]!="OBSERVED_SOURCE_PINNED_REDUCTION":return proof
        exact=course_stage_quantity(plan.get("unit_quantity"),plan["stage"],proof["stage"],campaign.position_qty,
            *self._course_quantity_grid(campaign.symbol),w3_to_w1_ratio=plan.get("w3_to_w1_ratio"))
        if exact["status"]!="EXACT_COURSE_QUANTITY":return {"status":"BLOCKED","reason":exact["reason"]}
        if exact["action"]!="REDUCE":return {"status":"BLOCKED","reason":"COURSE_TRIM_MUST_REDUCE_OWNED_STAGE"}
        proof["target_quantity"]=float(exact["target_quantity"])
        proof["reduction_quantity"]=float(exact["quantity"])
        proof["exact_quantity"]=exact
        mark=self.client.mark_price(campaign.symbol)
        if not isinstance(mark,dict) or mark.get("symbol")!=campaign.symbol:
            return {"status":"BLOCKED","reason":"COURSE_TRIM_LIVE_MARK_UNVERIFIED"}
        profit=tc2_opposite_exit_profit_blocker(campaign.side,campaign.average_entry_price,mark.get("markPrice"),
            2*float(os.getenv("FEE_BUFFER_PER_SIDE_PCT","0.001"))+float(os.getenv("RISK_SLIPPAGE_BUFFER_PCT","0.0015")),self._tick(campaign.symbol))
        if profit:return {"status":"BLOCKED","reason":profit.replace("TC2_OPPOSITE_EXIT","COURSE_STAGE_TRIM")}
        return proof

    def _revalidate_course_trim(self,campaign,quantity):
        proof=self._course_trim_plan(campaign)
        if proof.get("status")!="OBSERVED_SOURCE_PINNED_REDUCTION":
            raise RuntimeError(proof.get("reason","COURSE_SOURCE_TRIM_UNVERIFIED"))
        if (campaign.tags.get("pending_course_stage")!=proof["stage"] or
                not math.isfinite(quantity) or quantity<=0 or
                Decimal(str(quantity))!=Decimal(proof["exact_quantity"]["quantity"]) or
                not 0<proof["target_quantity"]<campaign.position_qty):
            raise RuntimeError("COURSE_SOURCE_TRIM_STAGE_OR_QUANTITY_CHANGED")
        return proof

    @serialized_campaign_operation
    def _exit_market(self, campaign, reason, *, partial_quantity=None, risk_emergency=False):
        """Durable reduce-only market exit; protection is cancelled only after flat."""
        blocker = market_exit_blocker(campaign.tags.get("strategy_profile", TC2), reason,
                                     risk_emergency=risk_emergency)
        if blocker:
            raise RuntimeError(blocker)
        if reason=="COURSE_STAGE_TRIM":
            if partial_quantity is None:raise RuntimeError("COURSE_TRIM_MUST_BE_PARTIAL")
            trim=self._revalidate_course_trim(campaign,float(partial_quantity))
            if isinstance(trim,dict):campaign.tags["course_pending_trim_quantity"]=trim.get("exact_quantity")
        if campaign.tags.get("strategy_profile")==COURSE and reason!="COURSE_STAGE_TRIM" and reason not in {"MANUAL_EXIT","KILL_SWITCH"} and not risk_emergency:
            self._revalidate_course_exit(campaign,reason,create=True)
        if campaign.tags.get("strategy_profile")==NTD and campaign.state==CampaignState.ADD_ON_PENDING and not risk_emergency and reason not in {"MANUAL_EXIT","KILL_SWITCH"}:
            self._revalidate_ntd_exit(campaign,reason)
        ntd_opposite=(campaign.tags.get("strategy_profile")==NTD and not risk_emergency and
            reason in ("NTD_OPPOSITE_SIGNAL_TRIGGERED","OPPOSITE_WILLIAMS_LEVEL_TRIGGERED",
                       "OPPOSITE_WILLIAMS_TRIGGER_IN_HIGHER_CORRECTION"))
        if ntd_opposite:self._require_ntd_opposite_profit(campaign)
        # TC2 book exit MUST have a fresh, pinned-source causal trigger before
        # canceling resting additions or reading/mutating any exchange orders.
        if (campaign.tags.get("strategy_profile",TC2)==TC2 and not risk_emergency
                and reason in ("OPPOSITE_WILLIAMS_LEVEL_TRIGGERED",
                               "OPPOSITE_WILLIAMS_TRIGGER_IN_HIGHER_CORRECTION")):
            proof_error=tc2_opposite_exit_evidence_blocker(
                campaign.tags,reason,int(time.time()*1000)+
                int(getattr(getattr(self,"client",None),"time_offset_ms",0)),
                campaign.side,campaign.symbol)
            if proof_error:
                raise RuntimeError(proof_error)
        symbol = campaign.symbol
        # An armed addition can reopen exposure after a successful market close.
        # Cancel/reconcile it first; a racing fill changes the quantity we must close.
        if (campaign.state == CampaignState.ADD_ON_PENDING and not risk_emergency
                and campaign.tags.get("strategy_profile",TC2)==TC2
                and reason in ("OPPOSITE_WILLIAMS_LEVEL_TRIGGERED",
                               "OPPOSITE_WILLIAMS_TRIGGER_IN_HIGHER_CORRECTION")):
            # An opposite setup is advisory during unresolved addition fills.
            # Do not mutate/cancel already authorized risk merely on that hint.
            raise RuntimeError("TC2_OPPOSITE_EXIT_PENDING_ADDITION_NOT_RECONCILED")
        if campaign.state == CampaignState.ADD_ON_PENDING:
            cancelled = self.cancel_pending_entries(symbol)
            if not cancelled["ok"]:
                raise RuntimeError(f"{symbol}: cannot exit while a pending addition is unresolved")
            campaign = self.engine.load_campaign(campaign.campaign_id)
            if campaign is None:
                raise RuntimeError("Campaign disappeared during pending-addition cancellation")
        existing_exit = str(campaign.tags.get("pending_exit_client_id", "") or "")
        if campaign.state in {CampaignState.EXIT_SIGNALLED, CampaignState.EXIT_PENDING} and existing_exit:
            raise RuntimeError(f"{symbol}: exit already pending ({existing_exit})")

        position = self._position(symbol)
        signed_pos_qty = self._signed_position_qty(position)
        if not math.isfinite(signed_pos_qty):
            self._set_state(symbol, "RECONCILE_REQUIRED")
            raise RuntimeError(f"{symbol}: FUTURES_EXIT_POSITION_QUANTITY_NOT_FINITE")
        pos_qty = abs(signed_pos_qty)
        if pos_qty > 0 and not (
                (campaign.side == "BUY" and signed_pos_qty > 0)
                or (campaign.side == "SELL" and signed_pos_qty < 0)):
            # A recovered/externally reversed position can no longer be closed
            # under the original campaign's claimed side. Even reduceOnly must
            # never claim an unknown Binance position belongs to this owner.
            self._set_state(symbol, "RECONCILE_REQUIRED")
            raise RuntimeError(f"{symbol}: FUTURES_EXIT_LIVE_SIDE_MISMATCH")
        if pos_qty > 0 and reason not in ("MANUAL_EXIT", "KILL_SWITCH") and not risk_emergency:
            owned_qty=float(getattr(campaign,"position_qty",0) or 0)
            if not math.isfinite(owned_qty) or owned_qty <= 0 or not math.isclose(
                    pos_qty,owned_qty,rel_tol=1e-9,abs_tol=1e-9):
                self._set_state(symbol, "RECONCILE_REQUIRED")
                raise RuntimeError(f"{symbol}: FUTURES_EXIT_LIVE_QUANTITY_OWNER_MISMATCH")
        if pos_qty <= 0:
            try:
                orders = self.client.all_orders(symbol, limit=1000)
            except Exception as exc:
                campaign.mark_reconcile_required(
                    f"position already flat but exit evidence cannot be read: {exc}"
                )
                self.db.save_campaign(campaign)
                self._set_state(symbol, "RECONCILE_REQUIRED")
                raise RuntimeError(
                    f"{symbol}: cannot verify bot-owned exit while position is flat"
                ) from exc
            if self._finalize_confirmed_exchange_exit(campaign, orders):
                return {"state": "CLOSED", "symbol": symbol, "reason": campaign.exit_reason}
            campaign.mark_reconcile_required(
                "position is flat without attributable campaign exit"
            )
            self.db.save_campaign(campaign)
            self._set_state(symbol, "RECONCILE_REQUIRED")
            raise RuntimeError(
                f"{symbol}: position is flat without attributable campaign exit"
            )

        if campaign.tags.get("strategy_profile")==NTD and not risk_emergency and reason not in {"MANUAL_EXIT","KILL_SWITCH"}:
            self._revalidate_ntd_exit(campaign,reason)
        if ntd_opposite:self._require_ntd_opposite_profit(campaign)
        # Last possible read-only check before persisting EXIT_PENDING.
        # A prior contract quote cannot authorize a later H1 book exit.
        # Recheck its original price basis; retain MARK for risk/profit only.
        if (campaign.tags.get("strategy_profile",TC2)==TC2 and not risk_emergency
                and reason in ("OPPOSITE_WILLIAMS_LEVEL_TRIGGERED",
                               "OPPOSITE_WILLIAMS_TRIGGER_IN_HIGHER_CORRECTION")):
            try:
                contract_row=self.client.ticker_price(symbol)
                if not isinstance(contract_row,dict) or contract_row.get("symbol")!=symbol:
                    raise ValueError("contract quote symbol mismatch")
                current_contract=float(contract_row["price"])
            except Exception as exc:
                raise RuntimeError("TC2_EXIT_LIVE_CONTRACT_UNVERIFIED") from exc
            blocker=tc2_opposite_exit_evidence_blocker(
                campaign.tags,reason,int(time.time()*1000)+
                int(getattr(self.client,"time_offset_ms",0)),
                campaign.side,symbol,live_contract=current_contract)
            if blocker:
                raise RuntimeError(blocker)
            try:
                mark_row=self.client.mark_price(symbol)
                if not isinstance(mark_row,dict) or mark_row.get("symbol")!=symbol:
                    raise ValueError("symbol missing or does not match current campaign")
                current_mark=float(mark_row["markPrice"])
            except Exception as exc:
                # Network outage, malformed payload or stale/missing mark:
                # no strategy close, the existing exchange STOP remains.
                raise RuntimeError("TC2_EXIT_LIVE_MARK_UNVERIFIED") from exc
            # The final signed exchange position (not the original hypothetical
            # signal's price) defines actual break-even for this campaign.
            try:
                live_entry=float(position["entryPrice"])
                owned_entry=float(campaign.average_entry_price)
                fees=2*float(os.getenv("FEE_BUFFER_PER_SIDE_PCT","0.001"))
                slippage=float(os.getenv("RISK_SLIPPAGE_BUFFER_PCT","0.0015"))
            except (KeyError,TypeError,ValueError,OverflowError,AttributeError) as exc:
                raise RuntimeError("TC2_OPPOSITE_EXIT_PROFIT_EVIDENCE_UNVERIFIED") from exc
            if not (math.isfinite(live_entry) and math.isfinite(owned_entry)
                    and live_entry>0 and owned_entry>0 and
                    math.isclose(live_entry,owned_entry,rel_tol=1e-8,abs_tol=1e-8)):
                raise RuntimeError("TC2_OPPOSITE_EXIT_PROFIT_EVIDENCE_UNVERIFIED")
            profit_blocker=tc2_opposite_exit_profit_blocker(
                campaign.side,live_entry,current_mark,fees+slippage)
            if profit_blocker:
                raise RuntimeError(profit_blocker)

        is_partial=partial_quantity is not None
        if campaign.tags.get("strategy_profile")==COURSE and reason!="COURSE_STAGE_TRIM" and reason not in {"MANUAL_EXIT","KILL_SWITCH"} and not risk_emergency:
            self._revalidate_course_exit(campaign,reason)
        if reason=="COURSE_STAGE_TRIM":self._revalidate_course_trim(campaign,float(partial_quantity))
        if is_partial and (campaign.tags.get("strategy_profile")!=COURSE or reason!="COURSE_STAGE_TRIM"):
            raise RuntimeError("Partial reduction requires an owned Course campaign stage")
        qty = self._full_market_close_qty(symbol, float(partial_quantity) if is_partial else pos_qty)
        if is_partial and not 0<qty<pos_qty:raise RuntimeError("Course reduction must leave positive owned exposure")
        campaign.tags["pending_exit_is_course_reduction"]=is_partial
        campaign.tags["pending_exit_authority"] = ("VERIFIED_RISK_REDUCTION" if risk_emergency else
                                                  "OPERATOR_CONFIRMED" if reason == "MANUAL_EXIT" else
                                                  "EMERGENCY_KILL" if reason == "KILL_SWITCH" else
                                                  "PINNED_EDITION_RULE")

        if campaign.state != CampaignState.EXIT_SIGNALLED:
            campaign.transition(
                CampaignState.EXIT_SIGNALLED,
                reason=f"exit signalled: {reason}",
            )

        side = "SELL" if campaign.side == "BUY" else "BUY"
        cid = self._client_id("EXIT")
        campaign.tags["pending_exit_client_id"] = cid
        campaign.tags["pending_exit_reason"] = reason
        campaign.tags["pending_exit_quantity"] = qty
        campaign.next_action = "SUBMIT_EXIT"
        campaign.transition(
            CampaignState.EXIT_PENDING,
            reason="reduce-only market exit admitted",
        )
        with self.db.transaction():
            self.db.state_set(f"exit_client_order_id:{symbol}", cid)
            self.db.save_campaign_order(
                PendingOrderRecord(
                    order_id="",
                    client_order_id=cid,
                    symbol=symbol,
                    side=side,
                    order_type="MARKET",
                    purpose="CAMPAIGN_EXIT",
                    status="INTENT_PENDING",
                    quantity=qty,
                    signal_id=campaign.current_signal_id,
                    campaign_id=campaign.campaign_id,
                )
            )
            self.db.save_campaign(campaign)

        intent = OrderIntent.new(
            symbol,
            side,
            "MARKET",
            required_context_versions={},
            quantity=self.client.decimal_format(qty),
            client_order_id=cid,
            purpose="CAMPAIGN_EXIT",
            campaign_id=campaign.campaign_id,
            signal_id=campaign.current_signal_id,
        )
        try:
            result = self._submit(
                intent,
                lambda: self.client.order_safe(
                    symbol,
                    side,
                    "MARKET",
                    quantity=self.client.decimal_format(qty),
                    new_client_order_id=cid,
                    reduce_only=True,
                ),
                lambda _snapshot: None,
            )
            self.db.save_campaign_order(
                PendingOrderRecord(
                    order_id=str(result.get("orderId", "")),
                    client_order_id=cid,
                    symbol=symbol,
                    side=side,
                    order_type="MARKET",
                    purpose="CAMPAIGN_EXIT",
                    status=str(result.get("status", "NEW")),
                    quantity=qty,
                    signal_id=campaign.current_signal_id,
                    campaign_id=campaign.campaign_id,
                )
            )
            self.db.save_order(result)

            verify = self._position(symbol)
            remaining = abs(self._signed_position_qty(verify))
            if is_partial:
                confirmed=self.client.get_order(symbol,orig_client_order_id=cid)
                executed=float(confirmed.get("executedQty",0) or 0)
                if str(confirmed.get("status","")).upper()!="FILLED" or not math.isclose(executed,qty,rel_tol=1e-12,abs_tol=1e-12):
                    raise RuntimeError("Course reduction fill is not terminal and complete")
                self._accept_terminal_exit_remainder(campaign,confirmed,verify,executed,remaining)
                return {"state":campaign.state.value,"symbol":symbol,"partial_reduction":True,"remaining_quantity":remaining}
            if not math.isfinite(remaining) or remaining > 0:
                self._set_state(symbol, "RECONCILE_REQUIRED")
                raise RuntimeError(
                    f"{symbol}: Futures exit left residual position {remaining}"
                )

            result = self.client.get_order(symbol, orig_client_order_id=cid)
            if (str(result.get("status", "")).upper() != "FILLED" or
                    result.get("symbol") != symbol or result.get("side") != side or
                    result.get("clientOrderId") != cid or
                    not math.isclose(float(result.get("executedQty", "nan")), qty, rel_tol=1e-12, abs_tol=1e-12)):
                raise RuntimeError("Futures exit is not confirmed filled for the exact campaign quantity")

            if not self._finalize_confirmed_exchange_exit(campaign,[result],exit_reason=reason):
                raise RuntimeError("Confirmed exit financial reconciliation incomplete")
            return {"state":"CLOSED","symbol":symbol,"exit_price":campaign.tags["final_exit_price"],"reason":reason}
        except Exception:
            # Never persist an in-memory object mutated by a rolled-back finalization.
            self._set_state(symbol, "RECONCILE_REQUIRED")
            persisted=self.engine.load_campaign(campaign.campaign_id)
            if persisted is not None and persisted.state!=CampaignState.CLOSED:
                persisted.reconciliation_state="REQUIRED"
                persisted.health="RED"
                self.db.save_campaign(persisted)
            raise


    @serialized_campaign_operation
    def _reconcile_pending_exits(self):
        results = []
        for symbol, cid in list(self._pending_exits()):
            try:
                row = self.db.conn.execute(
                    "SELECT campaign_id,order_id FROM campaign_orders WHERE client_order_id=? "
                    "ORDER BY id DESC LIMIT 1",
                    (cid,),
                ).fetchone()
                campaign = (
                    self.engine.load_campaign(str(row["campaign_id"]))
                    if row else None
                )
                if campaign is None:
                    for item in self.db.open_campaigns():
                        if str(item["symbol"]).upper() != symbol:
                            continue
                        candidate = self.engine.load_campaign(item["campaign_id"])
                        if candidate and candidate.tags.get("pending_exit_client_id") == cid:
                            campaign = candidate
                            break
                if campaign is None:
                    self._set_state(symbol, "RECONCILE_REQUIRED")
                    results.append({
                        "symbol": symbol,
                        "state": "RECONCILE_REQUIRED",
                        "reason": "pending exit has no campaign",
                    })
                    continue

                order = self.client.get_order(symbol, orig_client_order_id=cid)
                status = str(order.get("status", "")).upper()
                if row is None or not str(row["campaign_id"] or "") or not str(row["campaign_id"]) == str(campaign.campaign_id):
                    self._set_state(symbol, "RECONCILE_REQUIRED")
                    raise RuntimeError("pending exit durable ownership mismatch")
                durable_order_id = str(row["order_id"] or "")
                if not durable_order_id or (
                    order.get("orderId") is not None
                    and durable_order_id != str(order.get("orderId"))
                ):
                    if durable_order_id:
                        raise RuntimeError("Pending exit exchange order id changed")
                    self.db.save_campaign_order(
                        PendingOrderRecord(
                            order_id=str(order.get("orderId", "")),
                            client_order_id=cid,
                            symbol=symbol,
                            side="SELL" if campaign.side == "BUY" else "BUY",
                            order_type="MARKET",
                            purpose="CAMPAIGN_EXIT",
                            status=status,
                            quantity=float(order.get("origQty", 0) or 0),
                            signal_id=campaign.current_signal_id,
                            campaign_id=campaign.campaign_id,
                        )
                    )

                executed = float(
                    order.get("executedQty", order.get("cumQty", 0)) or 0
                )
                position = self._position(symbol)
                remaining = abs(self._signed_position_qty(position))
                if (order.get("symbol") != symbol or order.get("clientOrderId") != cid or
                        order.get("side") != ("SELL" if campaign.side == "BUY" else "BUY") or
                        not all(math.isfinite(x) for x in (executed, remaining)) or executed < 0):
                    raise RuntimeError("Pending exit identity/quantity cannot be verified")

                if status in {"NEW", "PENDING_NEW", "PARTIALLY_FILLED"}:
                    results.append({
                        "symbol": symbol,
                        "campaign_id": campaign.campaign_id,
                        "state": "EXIT_PENDING",
                        "order_status": status,
                        "executed_quantity": executed,
                        "remaining_position": remaining,
                    })
                    continue

                if status == "FILLED":
                    if campaign.tags.get("pending_exit_is_course_reduction",False) and campaign.tags.get("strategy_profile")==COURSE:
                        requested=float(campaign.tags.get("pending_exit_quantity",0) or 0)
                        if not math.isclose(executed,requested,rel_tol=1e-12,abs_tol=1e-12):
                            raise RuntimeError("Course reduction executed quantity differs from its durable request")
                        self._accept_terminal_exit_remainder(campaign,order,position,executed,remaining)
                        results.append({"symbol":symbol,"state":campaign.state.value,"partial_reduction":True,"remaining_quantity":remaining})
                        continue
                    if not math.isfinite(remaining) or remaining > 0:
                        self._set_state(symbol, "RECONCILE_REQUIRED")
                        campaign.mark_reconcile_required(
                            "exit order filled but position remains"
                        )
                        self.db.save_campaign(campaign)
                        results.append({
                            "symbol": symbol,
                            "state": "RECONCILE_REQUIRED",
                            "reason": "exit filled but residual position remains",
                        })
                        continue
                    if self._finalize_confirmed_exchange_exit(
                        campaign, [order]
                    ):
                        continue
                    campaign.mark_reconcile_required(
                        "filled exit cannot be durably attributed"
                    )
                    self.db.save_campaign(campaign)
                    self._set_state(symbol, "RECONCILE_REQUIRED")
                    continue

                if status in {"CANCELED", "CANCELLED", "EXPIRED", "EXPIRED_IN_MATCH", "REJECTED"}:
                    if remaining > 0:
                        self._accept_terminal_exit_remainder(campaign, order, position, executed, remaining)
                        results.append({
                            "symbol": symbol,
                            "campaign_id": campaign.campaign_id,
                            "state": "RECONCILE_REQUIRED" if campaign.reconciliation_state == "REQUIRED" else "TREND_ACTIVE",
                            "order_status": status,
                        })
                    else:
                        campaign.mark_reconcile_required(
                            f"exit order {status.lower()} while position is flat"
                        )
                        self.db.save_campaign(campaign)
                        self._set_state(symbol, "RECONCILE_REQUIRED")
                    continue

                campaign.mark_reconcile_required(
                    f"unknown exit order state {status!r}"
                )
                self.db.save_campaign(campaign)
                self._set_state(symbol, "RECONCILE_REQUIRED")
            except Exception as exc:
                self._set_state(symbol, "RECONCILE_REQUIRED")
                results.append({
                    "symbol": symbol,
                    "state": "RECONCILE_REQUIRED",
                    "error": str(exc),
                })
        return results

    def _accept_terminal_exit_remainder(self, campaign, order, position, executed, remaining):
        """Attribute a partial exit before releasing its reservation or changing quantity."""
        original = float(campaign.position_qty)
        signed = self._signed_position_qty(position)
        if (not math.isfinite(original) or original <= 0 or executed > original or
                not math.isclose(original - executed, remaining, rel_tol=1e-12, abs_tol=1e-12) or
                (signed > 0) != (campaign.side == "BUY") or position.get("positionSide", "BOTH") != "BOTH"):
            raise RuntimeError("Terminal exit does not explain the exact remaining campaign position")
        partial = None
        trade = self.db.open_trade(campaign.symbol)
        if executed > 0:
            if trade is None:
                raise RuntimeError("Partial exit has no open campaign trade")
            proof=self._strict_exit_financial_page(campaign,order)
            totals=proof["totals"]
            total=float(totals["quantity"]);quote=float(totals["notional"])
            fees=float(totals["commissions"].get("USDT","0"))
            entry=float(campaign.average_entry_price)
            price=quote/total
            pnl=float(totals["realized_pnl"])
            if not all(math.isfinite(x) for x in (total,quote,fees,entry,price,pnl)) or entry<=0:
                raise RuntimeError("EXIT_TRADE_LEGACY_PROJECTION_UNPROVEN")
            partial = dict(entry_time=trade["entry_time"], exit_time=datetime.now(timezone.utc).isoformat(),
                symbol=campaign.symbol, side=trade["side"], entry_price=entry, exit_price=price, quantity=executed,
                pnl=pnl, pnl_pct=pnl / (entry * executed), fees=fees + float(trade.get("fees") or 0) * executed / original,
                reason="PARTIAL_CAMPAIGN_EXIT:" + order["clientOrderId"])
        course_blocker=None
        course_proposal=campaign.tags.get("course_pending_trim_quantity") or {}
        if campaign.tags.get("pending_exit_is_course_reduction",False):
            protected=False
            try:protected=any(self._protection_matches(campaign,row) for row in self.client.open_orders(campaign.symbol))
            except Exception:pass
            course_blocker=course_fill_blocker(course_proposal,order,position,campaign.symbol,campaign.side,
                expected_client_id=campaign.tags.get("pending_exit_client_id",""),protection_verified=protected)
            plan=campaign.tags.get("course_plan") or {}
            if not course_blocker and (course_proposal.get("from_stage")!=plan.get("stage") or
                    course_proposal.get("stage")!=campaign.tags.get("pending_course_stage") or
                    Decimal(str(plan.get("unit_quantity")))!=Decimal(course_proposal["unit_quantity"])):
                course_blocker="COURSE_QUANTITY_FILL_STAGE_OR_UNIT_CHANGED"
        with self.db.transaction():
            if partial is not None:
                self.db.consume_exit_financial_page(campaign,proof)
                if self.db.conn.execute("SELECT 1 FROM trades WHERE reason=?", (partial["reason"],)).fetchone():
                    raise RuntimeError("Partial exit was already accounted; reconciliation required")
                self.db.save_trade(**partial)
                campaign.realized_pnl_quote += partial["pnl"] - partial["fees"]
                self.db.update_trade_position(trade["id"], remaining, campaign.average_entry_price)
                self.db.conn.execute("UPDATE trades SET fees=? WHERE id=?", (float(trade.get("fees") or 0) * remaining / original, trade["id"]))
            if campaign.tags.get("pending_exit_is_course_reduction",False):
                pending_stage=campaign.tags.pop("pending_course_stage",None)
                if pending_stage and not course_blocker:
                    campaign.tags.setdefault("course_plan",{})["stage"]=pending_stage
                    campaign.tags.setdefault("course_stage_fills",[]).append({"source":"SIGNED_EXACT_COURSE_STAGE_FILL",
                        "client_id":order["clientOrderId"],"order_id":str(order["orderId"]),"stage":pending_stage,
                        "quantity":course_proposal["quantity"],"target_quantity":course_proposal["target_quantity"],
                        "unit_quantity":course_proposal["unit_quantity"]})
                    campaign.tags.pop("course_quantity_blocker",None)
                elif course_blocker:campaign.tags["course_quantity_blocker"]=course_blocker
                campaign.tags.pop("pending_exit_is_course_reduction",None)
                campaign.tags.pop("course_pending_trim_quantity",None)
            # R97: net-position evidence does not identify which WM tranche
            # was closed. Under the existing research fence, retain the whole
            # commitment until signed allocation is resolved. Accounting for
            # the confirmed exit above is independent of reserve release.
            unresolved_allocation = partial is not None and (
                self.r96_financial_research or self.db.state_get('r96_incremental_research') is not None)
            if unresolved_allocation:
                self.db.state_set('r96_incremental_research','BLOCK_NEW_RISK')
                campaign.reconciliation_state = 'REQUIRED'
                campaign.health = 'RED'
                # Compare attribution alternatives only when the signed entry
                # lots explain the exact pre-exit quantity. No choice is made.
                from fractions import Fraction
                from futures_entry_financial import exit_allocation_comparison
                comparison=None
                try:
                    view=self.db.r97_retained_commitment_view()
                    entries=[r for r in view['orders'] if r['campaign_id']==campaign.campaign_id]
                    if not entries or any(r['pending'] or r['blocker'] for r in entries):
                        raise ValueError('incomplete entry evidence')
                    signed_closed=Fraction(proof['totals']['quantity'])
                    signed_remaining=abs(Fraction(str(position['positionAmt'])))
                    lots=sorted([(int(l['time']),r['client_id']+':'+l['trade_id'],l['quantity'],l['commitment'])
                                 for r in entries for l in r['lots']],key=lambda l:(l[0],l[1]))
                    if sum((l[2] for l in lots),Fraction(0))!=signed_closed+signed_remaining:
                        raise ValueError('prior exits or missing lot identity')
                    comparison={k:str(v) if v is not None else None for k,v in
                        exit_allocation_comparison([(l[1],l[2],l[3]) for l in lots],signed_closed).items()}
                except (KeyError,ValueError,TypeError,ArithmeticError,RuntimeError):
                    comparison=None
                self.db.log_campaign_event(campaign.campaign_id,'R97_EXIT_ALLOCATION_UNRESOLVED',
                    order_id=order['clientOrderId'], reason='TRANCHE_IDENTITY_UNPROVEN', payload={
                        'receipt':proof['receipt'], 'totals':proof['totals'],
                        'retained_commitment':str(campaign.open_risk_quote),
                        'remaining_quantity':str(remaining), 'allocation_comparison':comparison})
            else:
                campaign.open_risk_quote *= remaining / original
            campaign.position_qty = remaining
            if campaign.state == CampaignState.EXIT_PENDING:
                campaign.transition(CampaignState.TREND_ACTIVE, reason="terminal exit remainder confirmed")
            campaign.tags.pop("pending_exit_client_id", None)
            campaign.tags.pop("pending_exit_order_id", None)
            self.db.state_delete(f"exit_client_order_id:{campaign.symbol}")
            self._set_state(campaign.symbol, "RECONCILE_REQUIRED" if unresolved_allocation else "OPEN")
            self.db.save_campaign(campaign)


    @serialized_campaign_operation
    def _reconcile_pending(self):
        results = []
        for symbol, cid in list(self._pending_entries()):
            campaign = None
            try:
                row = self.db.conn.execute(
                    "SELECT campaign_id FROM campaign_orders WHERE client_order_id=? ORDER BY id DESC LIMIT 1",
                    (cid,),
                ).fetchone()
                if row:
                    campaign = self.engine.load_campaign(str(row["campaign_id"]))
                if campaign is None:
                    for item in self.db.open_campaigns():
                        if str(item["symbol"]).upper() != symbol:
                            continue
                        c = self.engine.load_campaign(item["campaign_id"])
                        if c and c.tags.get("pending_order_client_id") == cid:
                            campaign = c
                            break
                if campaign is None:
                    self._set_state(symbol, "RECONCILE_REQUIRED")
                    results.append({"symbol": symbol, "state": "RECONCILE_REQUIRED", "reason": "pending order has no campaign"})
                    continue

                # The CAS and reserve release are one SQLite transaction.
                # A stale pre-POST operation cannot race a later dispatch.
                with self.db.transaction():
                    never_sent=self.db.claim_expired_undispatched_campaign_intent(
                        campaign,cid,int(time.time()*1000))
                    if never_sent is not None:
                        self._retire_unsubmitted_exposure(never_sent,"R54_RECOVERY_NOT_DISPATCHED")
                if never_sent is not None:
                    results.append({"symbol":symbol,"campaign_id":campaign.campaign_id,
                        "state":self.state(symbol),"reason":"R54_RECOVERY_NOT_DISPATCHED"})
                    continue

                conditional=campaign.tags.get("pending_order_type","STOP_MARKET")!="MARKET"
                order = self.client.get_order(symbol, orig_client_order_id=cid, conditional=conditional)
                status = str(order.get("status", "")).upper()
                receipt = self.db.record_entry_fill_observation(campaign,cid,order,account_id=self._cumulative_observation_identity())
                self._r96_capture_incremental_financial(campaign,cid,receipt)
                executed = float(receipt["executedQty"])
                if campaign.tags.get("entry_fill_finalize"):
                    self._resume_protected_entry_audit(campaign,cid,receipt)
                    results.append({"symbol":symbol,"campaign_id":campaign.campaign_id,"state":self.state(symbol),"filled_quantity":executed})
                    continue
                if executed>0 and campaign.position_qty>0 and campaign.pending_risk_quote<=0:
                    # A crash during protection may have applied the position
                    # but not committed the protected-stage marker. Do not
                    # apply a second initial unit or addition. Recovery may
                    # repair STOP; financial attribution remains quarantined.
                    raise RuntimeError("ENTRY_FILL_APPLICATION_STAGE_UNPROVEN")

                pending = campaign.tags.get("pending_signal") or {}
                signal_payload = pending.get("signal") if isinstance(pending, dict) else {}
                profile=campaign.tags.get("strategy_profile",TC2)
                signal_type=(signal_payload or {}).get("signal_type",(signal_payload or {}).get("type",(signal_payload or {}).get("family","")))
                tc2_no_age=signal_age_ttl_disabled(signal_type,profile)
                structural=structural_fractal((signal_payload or {}).get("signal_type",signal_type),profile)
                no_age_ttl=tc2_no_age or structural
                expires_at_ms=0 if tc2_no_age else int((signal_payload or {}).get("expires_at_ms",0) or 0)
                try:SignalJournal(self.db).order(symbol,(signal_payload or {}).get("signal_id",campaign.current_signal_id),order,int(time.time()*1000))
                except Exception:pass
                signal_at_ms=int((signal_payload or {}).get("signal_bar_time_ms",0) or 0)
                if signal_at_ms>0 and not no_age_ttl:
                    cap=signal_at_ms+5*3_600_000
                    expires_at_ms=min(expires_at_ms,cap) if expires_at_ms>0 else cap
                outside_entry_time=not self.config.entry_time_policy.allows(int(time.time()*1000)+int(getattr(self.client,"time_offset_ms",0)))
                invalid_correction=False
                invalid_edition=new_exposure_blocker(getattr(campaign,"tags",{}).get("strategy_profile",TC2)) is not None
                profile=campaign.tags.get("strategy_profile",TC2)
                pending_invalidation_reason = None
                family = (signal_payload or {}).get("signal_type")
                signal_id = (signal_payload or {}).get("signal_id",campaign.current_signal_id)
                prior_invalidation = campaign.tags.get("tc2_structural_invalidation") or {}
                structurally_invalidated = (
                    profile == TC2 and prior_invalidation.get("client_order_id") == cid
                    and prior_invalidation.get("signal_id") == signal_id
                    and prior_invalidation.get("state") == "INVALIDATED"
                )
                structural_event = None
                if structurally_invalidated:
                    invalid_edition = True
                    pending_invalidation_reason = "H1_PARENT_STRUCTURAL_INVALIDATION"
                if (status in {"NEW","PENDING_NEW"} and executed<=0 and not invalid_edition and conditional
                        and profile==TC2 and family in {"REVERSAL","SUPER_AO","FRACTAL","THREE_GREEN_BARS"}):
                    try:
                        observed_now=int(time.time()*1000)+int(getattr(self.client,"time_offset_ms",0))
                        closed=closed_strategy_frame(fetch_klines(self.client,symbol,"1h",limit=220),"1h",observed_now)
                        bars=wave_bars_from_dataframe(closed)
                        contract=float(self.client.ticker_price(symbol).get("price",0) or 0)
                        direction="LONG" if campaign.side=="BUY" else "SHORT"
                        trigger=float((signal_payload or {}).get("trigger_price",0) or 0)
                        stop=float((signal_payload or {}).get("protective_reference",0) or 0)
                        # Only an initial, unfilled WM3 entry has a planned (not active) STOP.
                        # Additions to an existing position keep the previous protection policy.
                        event=pending_tc2_level_event(direction,signal_at_ms,trigger,stop,contract,bars,observed_now,
                            family=family if (signal_payload or {}).get("role")=="ENTRY"
                                and campaign.position_qty==0 else "")
                        teeth=float("nan")
                        if family=="FRACTAL" and event.state=="WAITING":
                            indicators=calculate_indicators(closed,canonical_indicator_config_from_env())
                            # The forming H1 activation line uses the value
                            # known five bars back; no forming OHLC is read.
                            if len(indicators)>=5 and "teeth" in indicators:
                                teeth=float(indicators["teeth"].iloc[-5])
                        pending_invalidation_reason=pending_tc2_cancel_reason(event,family,direction,trigger,teeth)
                        invalid_edition=pending_invalidation_reason is not None
                        if event.state == "INVALIDATED":
                            structural_event = event
                        if event.state in {"UNVERIFIED","AMBIGUOUS","TRIGGERED"}:
                            SignalJournal(self.db).decision(symbol,"PENDING_REVALIDATION",
                                "ORDER_"+event.state+":"+event.basis,observed_now,
                                (signal_payload or {}).get("signal_id",campaign.current_signal_id))
                    except Exception:
                        # Data/transport/observation failure is not proof of
                        # invalidity. The signed order reconciliation continues.
                        invalid_edition=False
                        try:
                            SignalJournal(self.db).decision(symbol,"PENDING_REVALIDATION",
                                "PENDING_H1_EVIDENCE_UNAVAILABLE",int(time.time()*1000),
                                (signal_payload or {}).get("signal_id",campaign.current_signal_id))
                        except Exception:
                            pass
                elif (status in {"NEW","PENDING_NEW"} and executed<=0 and not invalid_edition and conditional
                        and profile!=TC2 and structural_fractal((signal_payload or {}).get("signal_type"),profile)):
                    closed=closed_strategy_frame(fetch_klines(self.client,symbol,campaign.execution_timeframe,limit=220),
                        campaign.execution_timeframe,int(time.time()*1000)+int(getattr(self.client,"time_offset_ms",0)))
                    indicators=calculate_indicators(closed,canonical_indicator_config_from_env())
                    history_error=closed_h1_history_blocker(wave_bars_from_dataframe(closed),int(time.time()*1000)+int(getattr(self.client,"time_offset_ms",0)))
                    setups=extract_profile_signals(symbol,indicators,profile=profile,
                        side="LONG" if campaign.side=="BUY" else "SHORT",timeframe=campaign.execution_timeframe,tick_size=self._tick(symbol))
                    invalid_edition=not bool(history_error) and not any(s.signal_type.value==(signal_payload or {}).get("signal_type") and
                        math.isclose(s.trigger_price,float((signal_payload or {}).get("trigger_price",0)),rel_tol=1e-12) for s in setups)
                if structural_event is not None and invalid_edition:
                    campaign.tags["tc2_structural_invalidation"] = {
                        "client_order_id": cid, "signal_id": signal_id,
                        "state": "INVALIDATED", "known_at_ms": structural_event.known_at,
                        "basis": structural_event.basis,
                    }
                    # Persist the formation fact before the irreversible exchange mutation.
                    # The reservation remains held until signed order reconciliation.
                    with self.db.transaction():
                        self.db.set_campaign_signal_state(signal_id, SignalState.INVALIDATED.value)
                        self.db.save_campaign(campaign)
                    structurally_invalidated = True
                if profile != TC2 and status in {"NEW","PENDING_NEW"} and executed<=0 and campaign.tags.get("trade_mode")=="CORRECTION":
                    proof=correction_entry_context(self.scanner.wave_hierarchy(symbol),campaign.side,
                        signal_at_ms,campaign.current_signal_type)
                    prior=campaign.tags.get("correction_context",{})
                    mark=float(self.client.ticker_price(symbol).get("price",0) or 0)
                    invalid_correction=(not proof["allowed"] or proof.get("parent_scenario_id")!=prior.get("parent_scenario_id")
                                        or not correction_price_allowed(proof,mark))
                if (
                    status in {"NEW", "PENDING_NEW"}
                    and executed <= 0
                    and (outside_entry_time or invalid_correction or invalid_edition or expires_at_ms>0 and int(time.time()*1000)>=expires_at_ms)
                ):
                    cancel_reason="H1_PARENT_STRUCTURAL_INVALIDATION" if structurally_invalidated else "WILLIAMS_SOURCE_OBSERVATION_ONLY" if new_exposure_blocker(profile) else "ENTRY_TIME_POLICY_BLOCKED" if outside_entry_time else "CORRECTION_CONTEXT_INVALIDATED" if invalid_correction else (pending_invalidation_reason or "FORMATION_INVALIDATED") if invalid_edition else "SIGNAL_EXPIRED"
                    order_id = order.get("orderId")
                    if order_id is None:
                        self._set_pending_signal_state(campaign, SignalState.RECONCILE_REQUIRED)
                        self._set_state(symbol, "RECONCILE_REQUIRED")
                        raise RuntimeError("expired pending order has no exchange orderId")
                    try:
                        cancel_intent=OrderIntent.new(symbol,campaign.side,"CANCEL",{},client_order_id=cid,
                            purpose="CAMPAIGN_CANCEL_ENTRY",campaign_id=campaign.campaign_id)
                        self._submit(cancel_intent,lambda:self.client.cancel_order(symbol,order_id=order_id))
                        order = self.client.get_order(symbol, orig_client_order_id=cid, conditional=conditional)
                        status = str(order.get("status", "")).upper()
                        receipt = self.db.record_entry_fill_observation(campaign,cid,order,account_id=self._cumulative_observation_identity())
                        self._r96_capture_incremental_financial(campaign,cid,receipt)
                        executed = float(receipt["executedQty"])
                        if status == "FILLED" and executed <= 0:
                            raise RuntimeError("FILLED_WITHOUT_VERIFIED_EXECUTION_QUANTITY")
                        if status not in {"CANCELED", "EXPIRED", "EXPIRED_IN_MATCH", "FILLED"}:
                            raise RuntimeError("expired entry cancellation has no terminal exchange confirmation")
                        try:SignalJournal(self.db).order(symbol,(signal_payload or {}).get("signal_id",campaign.current_signal_id),order,int(time.time()*1000),cancel_reason)
                        except Exception:pass
                    except Exception as exc:
                        self._set_pending_signal_state(campaign, SignalState.RECONCILE_REQUIRED)
                        self._set_state(symbol, "RECONCILE_REQUIRED")
                        raise RuntimeError(
                            f"{symbol}: expired conditional order cancellation ambiguous: {exc}"
                        ) from exc
                    if executed <= 0:
                        final_signal_state = (SignalState.INVALIDATED if structurally_invalidated else
                            SignalState.CANCELLED if profile == TC2 else SignalState.EXPIRED)
                        self._retire_confirmed_unfilled_entry(campaign,cid,receipt,signal_id,final_signal_state)
                        results.append({
                            "symbol": symbol,
                            "campaign_id": campaign.campaign_id,
                            "state": campaign.state.value,
                            "reason": cancel_reason,
                            "order_status": "CANCELLED",
                        })
                        continue
                avg = float(order.get("avgPrice", 0) or 0)
                if status in {"NEW", "PENDING_NEW"} and executed <= 0:
                    results.append({"symbol": symbol, "state": "ENTRY_PENDING", "order_status": status})
                    continue
                if executed > 0 and avg <= 0:
                    # The conditional parent id is not a matching-engine trade id.
                    # A partial/paginated trade response cannot shrink the known fill.
                    actual_id=order.get("actualOrderId") or order.get("orderId")
                    rows = self.client.my_trades(symbol, order_id=actual_id, limit=1000)
                    with localcontext() as ctx:
                        ctx.prec=1000
                        number=self.db._bounded_quote_decimal
                        identities=[str(r.get("id", "")) for r in rows]
                        trades=[(number(r["qty"],positive=True),number(r["price"],positive=True)) for r in rows]
                        qty_sum=sum((q for q,_ in trades),Decimal(0))
                        if (not identities or "" in identities or len(identities)!=len(set(identities))
                                or qty_sum!=Decimal(receipt["executedQty"])):
                            raise RuntimeError("ENTRY_FILL_PRICE_TRADE_LEDGER_UNPROVEN")
                        avg=float(sum((q*p for q,p in trades),Decimal(0))/qty_sum)

                if executed > 0:
                    # A conditional order may partially fill and remain open.
                    # Cancel the remainder before adopting the fill, otherwise
                    # the same signal could add quantity later outside the durable
                    # campaign reservation.
                    if status == "PARTIALLY_FILLED" and order.get("orderId") is not None:
                        try:
                            self._cancel(symbol, order.get("orderId"), "CAMPAIGN_PARTIAL_REMAINDER_CANCEL")
                            order = self.client.get_order(symbol, orig_client_order_id=cid, conditional=conditional)
                            status = str(order.get("status", "")).upper()
                            receipt = self.db.record_entry_fill_observation(campaign,cid,order,account_id=self._cumulative_observation_identity())
                            self._r96_capture_incremental_financial(campaign,cid,receipt)
                            if status not in {"CANCELED", "EXPIRED", "FILLED", "EXPIRED_IN_MATCH"}:
                                raise RuntimeError("partial entry remainder is still active/unknown after cancel")
                            executed = float(receipt["executedQty"])
                            avg = float(receipt["avgPrice"])
                        except Exception as exc:
                            self._set_state(symbol, "RECONCILE_REQUIRED")
                            raise RuntimeError(
                                f"{symbol}: partial conditional order cancellation ambiguous: {exc}"
                            ) from exc

                    execution_price=avg
                    position = self._position(symbol)
                    signed_qty=self._signed_position_qty(position)
                    pos_qty=abs(signed_qty)
                    avg = float(position.get("entryPrice", avg) or avg)
                    if (not math.isfinite(signed_qty) or not math.isfinite(avg) or avg<=0
                            or position.get("positionSide","BOTH")!="BOTH"
                            or (signed_qty>0 and campaign.side!="BUY")
                            or (signed_qty<0 and campaign.side!="SELL")):
                        raise RuntimeError("ENTRY_FILL_POSITION_IDENTITY_UNPROVEN")
                    if pos_qty <= 0:
                        self._set_state(symbol, "RECONCILE_REQUIRED")
                        raise RuntimeError("order shows execution but Futures position is flat")

                    purpose_row = self.db.conn.execute(
                        "SELECT purpose,signal_id FROM campaign_orders WHERE client_order_id=? ORDER BY id DESC LIMIT 1",
                        (cid,),
                    ).fetchone()
                    purpose = str(purpose_row["purpose"] if purpose_row else "ENTRY").upper()
                    signal_id = str(purpose_row["signal_id"] if purpose_row else campaign.current_signal_id)

                    self._set_pending_signal_state(
                        campaign, SignalState.FILLED, filled_quantity=executed
                    )
                    is_addition_fill=purpose == "ADD_ON" or campaign.state == CampaignState.ADD_ON_PENDING
                    if is_addition_fill:
                        expected_delta = float(executed)
                        old_qty = float(campaign.position_qty)
                        actual_delta = max(0.0, pos_qty - old_qty)
                        if actual_delta <= 0 or not math.isclose(actual_delta, expected_delta, rel_tol=1e-12, abs_tol=1e-12):
                            self._set_state(symbol, "RECONCILE_REQUIRED")
                            raise RuntimeError(
                                f"{symbol}: add-on fill/position mismatch: executed={expected_delta:.12g} "
                                f"old={old_qty:.12g} actual_delta={actual_delta:.12g}"
                            )
                        if campaign.state == CampaignState.ADD_ON_PENDING:
                            campaign.transition(CampaignState.POSITION_EXPANDING, reason="add-on conditional order filled")
                        old_qty = float(campaign.position_qty)
                        position_avg = float(position.get("entryPrice", 0) or 0)
                        if position_avg > 0:
                            campaign.average_entry_price = position_avg
                        else:
                            campaign.average_entry_price = (
                                (float(campaign.average_entry_price) * old_qty)
                                + (float(avg) * float(executed))
                            ) / max(old_qty + float(executed), 1e-12)
                        campaign.position_qty = pos_qty
                        pyramid=campaign.tags.get("tc2_reverse_pyramid")
                        if pyramid is not None:
                            # Preserve the actual partial fill. The next admission
                            # will reject it instead of inventing a full tranche.
                            pyramid.setdefault("completed_quantities",[]).append(str(executed))
                        campaign.additions += 1
                        campaign.tranche_index = min(4, campaign.tranche_index + 1)
                        campaign.open_risk_quote += float(campaign.pending_risk_quote or 0)
                        campaign.pending_risk_quote = 0.0
                        campaign.capital_reserved_quote = 0.0
                        # The add-on increased exposure: resize the single
                        # reduce-only protective order before exposing the
                        # campaign as fully open again.
                        try:
                            protective_id = str(campaign.tags.get("protective_order_id", "") or "")
                            if protective_id and protective_id != "0":
                                # Quantity changed even when the structural stop price
                                # stays unchanged; replace the stop new-first so the
                                # enlarged campaign is fully protected.
                                self._replace_protection(
                                    campaign,
                                    float(campaign.current_stop_price),
                                    allow_same_price=True,
                                )
                            else:
                                self._protect(campaign)
                        except Exception as exc:
                            result = self._fail_safe_flatten(
                                campaign, "PROTECTION_FAILURE_AFTER_ADD_ON"
                            )
                            results.append({
                                "symbol": symbol,
                                "campaign_id": campaign.campaign_id,
                                "state": campaign.state.value,
                                "reason": "PROTECTION_FAILURE_AFTER_ADD_ON",
                                "error": str(exc),
                                "flatten": result,
                            })
                            continue
                        trade = self.db.open_trade(symbol)
                        if trade is not None:
                            self.db.update_trade_position(
                                trade["id"],
                                campaign.position_qty,
                                campaign.average_entry_price,
                            )
                        if self._liquidation_status(campaign, position) == "UNSAFE":
                            result = self._fail_safe_flatten(
                                campaign, "LIQUIDATION_GUARD_ADD_ON"
                            )
                            results.append({
                                "symbol": symbol,
                                "campaign_id": campaign.campaign_id,
                                "state": campaign.state.value,
                                "reason": "LIQUIDATION_GUARD_ADD_ON",
                                "flatten": result,
                            })
                            continue
                        self.db.set_campaign_signal_state(signal_id, SignalState.FILLED.value)
                        campaign.transition(CampaignState.TREND_ACTIVE, reason="add-on filled and fully reprotected")
                    else:
                        if not math.isclose(pos_qty, float(executed), rel_tol=1e-12, abs_tol=1e-12):
                            self._set_state(symbol, "RECONCILE_REQUIRED")
                            raise RuntimeError(
                                f"{symbol}: initial fill/position mismatch: executed={float(executed):.12g} "
                                f"position={pos_qty:.12g}"
                            )
                        if campaign.state == CampaignState.ENTRY_PENDING:
                            campaign.transition(CampaignState.ENTRY_TRIGGERED, reason="entry conditional order filled")
                        stop = float(campaign.initial_stop_price)
                        campaign.position_qty = pos_qty
                        campaign.average_entry_price = avg
                        pyramid=campaign.tags.get("tc2_reverse_pyramid")
                        if pyramid is not None:
                            pyramid["unit_quantity"]=str(executed)
                        campaign.tags.setdefault("position_open_observed_at_ms", int(time.time()*1000))
                        campaign.current_stop_price = stop
                        campaign.open_risk_quote = float(campaign.pending_risk_quote or 0)
                        campaign.pending_risk_quote = 0.0
                        campaign.capital_reserved_quote = 0.0
                        campaign.transition(CampaignState.OPEN_INITIAL, reason="initial entry filled")
                        self.db.set_campaign_signal_state(signal_id, SignalState.FILLED.value)
                        self._record_trade_if_missing(campaign, order, avg, pos_qty)
                        if self._liquidation_status(campaign, position) == "UNSAFE":
                            result = self._fail_safe_flatten(
                                campaign, "LIQUIDATION_GUARD_ENTRY"
                            )
                            results.append({
                                "symbol": symbol,
                                "campaign_id": campaign.campaign_id,
                                "state": campaign.state.value,
                                "reason": "LIQUIDATION_GUARD_ENTRY",
                                "flatten": result,
                            })
                            continue
                        try:
                            self._protect(campaign)
                        except Exception as exc:
                            result = self._fail_safe_flatten(
                                campaign, "PROTECTION_FAILURE_AFTER_ENTRY"
                            )
                            results.append({
                                "symbol": symbol,
                                "campaign_id": campaign.campaign_id,
                                "state": campaign.state.value,
                                "reason": "PROTECTION_FAILURE_AFTER_ENTRY",
                                "error": str(exc),
                                "flatten": result,
                            })
                            continue

                    self._record_course_entry_stage_fill(campaign,order,position,cid,addition=is_addition_fill)
                    components=campaign.tags.setdefault("verified_entry_risk_components",[])
                    if not any(fill["client_id"]==cid for fill in components):
                        components.append({"client_id":cid,"quantity":executed,"price":execution_price,
                            "stop":float(campaign.tags.get("pending_order_stop",campaign.initial_stop_price)),
                            "equity":float(campaign.tags.get("pending_risk_equity") or 0)})
                    campaign.tags["entry_fill_finalize"]={"client_id":cid,"receipt":receipt}
                    try:
                        exact,measured,_=self._measured_open_risk(campaign)
                        campaign.tags["actual_risk_audit"]={"status":"PENDING","measured_quote":measured,
                            "measured_exact_quote":str(exact),"reason":"ACCOUNT_AUDIT_PENDING"}
                    except (ArithmeticError, ValueError, TypeError, RuntimeError):
                        campaign.tags["actual_risk_audit"]={"status":"PENDING","reason":"ACTUAL_RISK_MEASUREMENT_UNPROVEN"}
                    with self.db.transaction():
                        self.db.save_campaign(campaign)
                        self._set_state(symbol,"RECONCILE_REQUIRED")
                    self._audit_confirmed_futures_risk(campaign,final_client_id=cid,
                        liquidation_status=self._liquidation_status(campaign,position))
                    results.append({"symbol": symbol, "campaign_id": campaign.campaign_id, "state": self.state(symbol), "filled_quantity": executed})
                    continue

                if status in {"CANCELED", "CANCELLED", "EXPIRED", "EXPIRED_IN_MATCH", "REJECTED"}:
                    final_signal_state = SignalState.INVALIDATED if structurally_invalidated else SignalState.CANCELLED
                    self._retire_confirmed_unfilled_entry(campaign,cid,receipt,signal_id,final_signal_state)
                    results.append({"symbol": symbol, "campaign_id": campaign.campaign_id, "state": campaign.state.value, "order_status": status})
                    continue

                self._set_pending_signal_state(campaign, SignalState.RECONCILE_REQUIRED)
                self._set_state(symbol, "RECONCILE_REQUIRED")
                results.append({"symbol": symbol, "state": "RECONCILE_REQUIRED", "order_status": status})
            except Exception as exc:
                self._set_state(symbol, "RECONCILE_REQUIRED")
                results.append({"symbol": symbol, "state": "RECONCILE_REQUIRED", "error": str(exc)})
        return results

    def _strict_exit_financial_page(self,campaign,order):
        from futures_entry_financial import canonical_exit_receipt
        account=self._financial_account_identity()
        rows=self.client.raw_entry_trades(campaign.symbol,order.get("actualOrderId") or order.get("orderId"))
        proof=self.db.record_exit_financial_page(campaign,order,account,rows)
        # Do not consume a page against a changed signed terminal receipt.
        latest=self.client.get_order(campaign.symbol,orig_client_order_id=order["clientOrderId"],
            conditional=str(order.get("orderId","")).startswith("algo:"))
        try: same=canonical_exit_receipt(latest)==proof["receipt"]
        except (KeyError,ValueError,TypeError,ArithmeticError):same=False
        if not same:
            # Keep the new receipt as conflicting evidence even if the earlier
            # page is still the only known set of individual fills.
            self.db.record_exit_financial_page(campaign,latest,account,rows)
            raise RuntimeError("EXIT_TRADE_TERMINAL_RECEIPT_CHANGED")
        return proof

    def recheck_retired_exit_financial(self,campaign_id,client_id):
        """Explicit read-only exchange recheck of an already posted exit.

        Local evidence may change, but this never submits an order or posts PnL
        a second time. Scheduling and historical coverage are separate concerns.
        """
        row=self.db.conn.execute("SELECT * FROM exit_financial_state WHERE campaign_id=? AND client_id=?",
            (campaign_id,client_id)).fetchone()
        if row is None or not row["applied"]:
            raise RuntimeError("EXIT_TRADE_RETIRED_RECEIPT_MISSING")
        campaign=self.engine.load_campaign(campaign_id)
        receipt=json.loads(row["receipt_json"])
        if campaign is None or row["account_id"]!=self._financial_account_identity():
            raise RuntimeError("ENTRY_TRADE_ACCOUNT_OR_OWNER_CHANGED")
        order=self.client.get_order(campaign.symbol,orig_client_order_id=client_id,
            conditional=str(receipt["orderId"]).startswith("algo:"))
        return self._strict_exit_financial_page(campaign,order)

    def recheck_retired_entry_financial(self,campaign_id,client_id):
        """Re-read a retired entry without opening/releasing a campaign."""
        archived=self.db.conn.execute("SELECT * FROM retired_entry_orders WHERE campaign_id=? AND client_id=?",(campaign_id,client_id)).fetchone()
        campaign=self.engine.load_campaign(campaign_id)
        account=self._financial_account_identity()
        if archived is None or campaign is None or archived["account_id"]!=account:
            raise RuntimeError("RETIRED_ENTRY_ACCOUNT_OR_OWNER_CHANGED")
        frozen=json.loads(archived["receipt_json"])
        conditional=str(frozen["orderId"]).startswith("algo:")
        order=self.client.get_order(campaign.symbol,orig_client_order_id=client_id,conditional=conditional)
        receipt=self.db.compare_retired_entry_receipt(campaign,client_id,account,order)
        if Decimal(receipt["executedQty"])==0:return receipt
        rows=self.client.raw_entry_trades(campaign.symbol,receipt.get("actualOrderId") or receipt["orderId"])
        proof=self.db.verify_retired_entry_trade_page(campaign,client_id,account,receipt,rows)
        latest=self.client.get_order(campaign.symbol,orig_client_order_id=client_id,conditional=conditional)
        self.db.compare_retired_entry_receipt(campaign,client_id,account,latest)
        return proof

    @serialized_campaign_operation
    def poll_retired_financial_receipts(self):
        """Bounded automatic read-only polling, after active STOP management.

        At most one receipt per cycle. The writer fence is committed first;
        network calls are outside SQLite. Expired leases are retried, never
        treated as success. No order mutation or retroactive financial posting.
        """
        if self.dry_run:return None
        claim=self.db.claim_retired_financial_recheck(int(time.time()*1000))
        if claim is None:return None
        reason=""
        try:
            check=self.recheck_retired_entry_financial if claim["kind"]=="ENTRY" else self.recheck_retired_exit_financial
            check(claim["campaign_id"],claim["client_id"])
        except Exception as exc:
            # Preserve stable diagnostic category without serializing potentially
            # sensitive network payloads. Raw financial conflicts are kept by
            # the underlying immutable ledger methods.
            reason="RETIRED_RECHECK_UNVERIFIED:"+type(exc).__name__
        committed=self.db.finish_retired_financial_recheck(claim,int(time.time()*1000),reason)
        return {"kind":claim["kind"],"campaign_id":claim["campaign_id"],"client_id":claim["client_id"],
                "reason":reason,"committed":committed}

    def _finalize_confirmed_exchange_exit(self, campaign, orders, *, exit_reason=None):
        """Finalize a flat campaign only when a bot-owned exit fill is proven."""
        filled = []
        for o in (orders or []):
            if str(o.get("status", "")).upper() not in {"FILLED", "CANCELED", "CANCELLED", "EXPIRED", "EXPIRED_IN_MATCH"}:
                continue
            try:
                quantity = float(o.get("executedQty", "nan"))
            except (TypeError, ValueError, OverflowError):
                continue
            if (o.get("symbol") != campaign.symbol or
                    o.get("side") != ("SELL" if campaign.side == "BUY" else "BUY") or
                    not math.isfinite(quantity) or quantity <= 0 or
                    not math.isclose(quantity, campaign.position_qty, rel_tol=1e-12, abs_tol=1e-12)):
                continue
            cid = str(o.get("clientOrderId", ""))
            if not cid.startswith(("WILLF_STOP_", "WILLF_EXIT_")):
                continue
            # Prefix alone is not sufficient proof; tie the exchange order
            # to this exact campaign using the durable campaign_orders ledger.
            row = self.db.conn.execute(
                "SELECT campaign_id,purpose,order_id FROM campaign_orders "
                "WHERE client_order_id=? ORDER BY id DESC LIMIT 1",
                (cid,),
            ).fetchone()
            if not row or str(row["campaign_id"]) != str(campaign.campaign_id):
                continue
            if str(row["purpose"]).upper() not in {"PROTECTION", "CAMPAIGN_TRAIL", "CAMPAIGN_EXIT"}:
                continue
            if row["order_id"] is not None and o.get("orderId") is not None:
                if str(row["order_id"]) != str(o.get("orderId")):
                    continue
            filled.append(o)
        if not filled:
            return False
        order = max(
            filled,
            key=lambda o: int(o.get("updateTime", o.get("time", o.get("transactTime", 0))) or 0),
        )
        # Exact signed flat and complete trade receipt are distinct requirements.
        # Never substitute the live ticker or infer realized PnL from prices.
        try:
            if self._signed_position_qty(self._position(campaign.symbol))!=0:
                raise RuntimeError("EXIT_POSITION_NOT_FLAT")
            proof=self._strict_exit_financial_page(campaign,order)
            totals=proof["totals"]
            managed_qty=float(totals["quantity"])
            exit_price=float(Decimal(totals["notional"])/Decimal(totals["quantity"]))
            pnl=float(totals["realized_pnl"])
            fees=float(totals["commissions"].get("USDT","0"))
            if not all(math.isfinite(x) for x in (managed_qty,exit_price,pnl,fees)) or exit_price<=0:
                raise RuntimeError("EXIT_TRADE_LEGACY_PROJECTION_UNPROVEN")
            self._cleanup_campaign_protection(campaign)
            flat_observation=self._position(campaign.symbol)
            flat_observed_at_ms=int(time.time()*1000)
            if self._signed_position_qty(flat_observation)!=0:
                raise RuntimeError("EXIT_POSITION_CHANGED_DURING_CLEANUP")
            with self.db.transaction():
                self.db.consume_exit_financial_page(campaign,proof)
                current=self.db.get_campaign(campaign.campaign_id)
                if current is None or int(current["state_revision"])!=campaign.state_revision:
                    raise RuntimeError("EXIT_CAMPAIGN_REVISION_CHANGED")
                recovered_reason=campaign.tags.get("pending_exit_reason")
                reason=exit_reason or ("STOP_FILLED" if str(order.get("clientOrderId", "")).startswith("WILLF_STOP_") else recovered_reason or "CAMPAIGN_EXIT_FILLED")
                trade=self.db.open_trade(campaign.symbol)
                if trade is None:
                    raise RuntimeError("EXIT_OWNED_OPEN_TRADE_MISSING")
                entry=float(campaign.average_entry_price or trade.get("entry_price") or 0)
                if not math.isfinite(entry) or entry<=0:
                    raise RuntimeError("EXIT_ENTRY_PRICE_UNPROVEN")
                all_fees=float(trade.get("fees") or 0)+fees
                self.db.close_trade(trade["id"],datetime.now(timezone.utc).isoformat(),exit_price,pnl,
                    pnl/(entry*managed_qty),reason,fees=all_fees)
                campaign.realized_pnl_quote+=pnl-all_fees
                campaign.position_qty=0.0
                campaign.open_risk_quote=0.0
                campaign.pending_risk_quote=0.0
                campaign.capital_reserved_quote=0.0
                campaign.exit_reason=reason
                campaign.next_action="WAIT"
                campaign.reconciliation_state="CLEAN"
                campaign.state=CampaignState.CLOSED
                campaign.tags["final_exit_price"]=exit_price
                campaign.tags.pop("pending_exit_client_id",None)
                campaign.tags.pop("pending_exit_order_id",None)
                self.db.save_campaign(campaign)
                self.db.state_delete(f"entry_client_order_id:{campaign.symbol}")
                self.db.state_delete(f"exit_client_order_id:{campaign.symbol}")
                self._set_state(campaign.symbol,"FLAT")
                if self.r96_financial_research:
                    self.db.state_set("r96_incremental_research","BLOCK_NEW_RISK")
                    self.db.record_r100_reconciliation_certificate(campaign.campaign_id,flat_observation,flat_observed_at_ms)
        except Exception as exc:
            self._set_state(campaign.symbol,"RECONCILE_REQUIRED")
            self.db.log_event("ERROR","futures_exit_financial_reconciliation",str(exc),{"symbol":campaign.symbol})
            raise
        self._record_ntd_trade_result(campaign)
        self._record_course_flat_handoff(campaign,order)
        return True

    def _cleanup_campaign_protection(self, campaign):
        """Remove even a lost-response stop, using its durable pre-submit owner."""
        owned_ids = {str(row["client_order_id"]) for row in self.db.conn.execute(
            "SELECT client_order_id FROM campaign_orders WHERE campaign_id=? AND purpose IN ('PROTECTION','CAMPAIGN_TRAIL')",
            (campaign.campaign_id,),
        ).fetchall() if row["client_order_id"]}
        for order in self.client.open_orders(campaign.symbol):
            if str(order.get("clientOrderId", "")) not in owned_ids:
                continue
            intent = OrderIntent.new(
                campaign.symbol, "SELL", "CANCEL", {}, purpose="CAMPAIGN_FLAT_CLEANUP",
                campaign_id=campaign.campaign_id, client_order_id=self._client_id("CANCEL"),
            )
            self._submit(intent, lambda order=order: self.client.cancel_order(campaign.symbol, order_id=order["orderId"]))
        if any(str(order.get("clientOrderId", "")) in owned_ids for order in self.client.open_orders(campaign.symbol)):
            raise RuntimeError("campaign protective cleanup is not exchange-confirmed")

    def _protection_matches(self, campaign, order):
        """Require exact durable ownership, trigger, direction and full coverage."""
        def explicit_bool(field, expected):
            value = order.get(field)
            if isinstance(value, bool):
                return value is expected
            if isinstance(value, str):
                return value.strip().lower() == ("true" if expected else "false")
            return False

        if (str(order.get("symbol", "")).upper() != campaign.symbol
                or str(order.get("positionSide") or "").upper() != "BOTH"
                or str(order.get("workingType") or "").upper() != "MARK_PRICE"
                or str(order.get("side", "")).upper() != ("SELL" if campaign.side == "BUY" else "BUY")
                or str(order.get("type", "")).upper() != "STOP_MARKET"
                or str(order.get("status", "")).upper() != "NEW"
                or not explicit_bool("priceProtect", False)):
            return False
        cid = str(order.get("clientOrderId", ""))
        expected = {
            str(campaign.tags.get("protective_order_client_id", "")): campaign.current_stop_price,
            str(campaign.tags.get("pending_protection_client_id", "")): campaign.tags.get("pending_protection_price", 0),
        }
        if not cid or cid not in expected:
            return False
        owner = self.db.conn.execute(
            "SELECT campaign_id,purpose,order_id FROM campaign_orders WHERE client_order_id=? ORDER BY id DESC LIMIT 1",
            (cid,),
        ).fetchone()
        if not owner or str(owner["campaign_id"]) != campaign.campaign_id or str(owner["purpose"]).upper() not in {"PROTECTION", "CAMPAIGN_TRAIL"}:
            return False
        actual_id = str(order.get("orderId", "") or "")
        recorded_id = str(owner["order_id"] or "")
        pending_id = str(campaign.tags.get("pending_protection_order_id", "") or "") if cid == campaign.tags.get("pending_protection_client_id") else ""
        if not actual_id or (recorded_id and actual_id != recorded_id) or (pending_id and actual_id != pending_id):
            return False
        if cid == campaign.tags.get("pending_protection_client_id") and actual_id == str(campaign.tags.get("protective_order_id", "")):
            return False
        try:
            actual_stop = Decimal(str(order.get("stopPrice", "0")))
            expected_stop = Decimal(str(expected[cid]))
            if not actual_stop.is_finite() or actual_stop <= 0 or actual_stop != expected_stop:
                return False
            if explicit_bool("closePosition", True):
                return True
            if not explicit_bool("closePosition", False):
                return False
            quantity = Decimal(str(order.get("origQty", "0")))
            return (explicit_bool("reduceOnly", True)
                    and quantity.is_finite() and quantity >= Decimal(str(campaign.position_qty)))
        except (ValueError, ArithmeticError):
            return False

    @serialized_campaign_operation
    def recover(self):
        results = self._reconcile_pending()
        exit_results = self._reconcile_pending_exits()
        results.extend(exit_results)
        unresolved = self.unresolved_symbols()

        for row in self.db.open_campaigns():
            campaign = self.engine.load_campaign(row["campaign_id"])
            if campaign is None or campaign.position_qty <= 0:
                continue
            if campaign.state in {CampaignState.EXIT_SIGNALLED, CampaignState.EXIT_PENDING}:
                continue
            symbol = campaign.symbol
            position = self._position(symbol)
            qty = abs(self._signed_position_qty(position))
            if qty <= 0:
                orders = self.client.all_orders(symbol, limit=1000)
                try:
                    if self._finalize_confirmed_exchange_exit(campaign, orders):
                        continue
                except Exception as exc:
                    self._set_state(symbol,"RECONCILE_REQUIRED")
                    results.append({"symbol":symbol,"state":"RECONCILE_REQUIRED","error":str(exc)})
                    continue
                campaign.state = CampaignState.RECONCILE_REQUIRED
                self.db.save_campaign(campaign)
                self._set_state(symbol, "RECONCILE_REQUIRED")
                continue
            if not self._position_matches(campaign, position):
                campaign.state = CampaignState.RECONCILE_REQUIRED
                self.db.save_campaign(campaign)
                self._set_state(symbol, "RECONCILE_REQUIRED")
                continue
            try:
                if self._liquidation_status(campaign, position) == "UNSAFE":
                    self._fail_safe_flatten(
                        campaign, "LIQUIDATION_GUARD_RECOVERY"
                    )
                    continue
                orders = self.client.open_orders(symbol)
                managed = [
                    o for o in orders
                    if self._protection_matches(campaign, o)
                ]
                unexpected_stops = [o for o in orders
                                    if str(o.get("type", "")).upper() in {"STOP", "STOP_MARKET", "STOP_LOSS"}
                                    and o not in managed]
                if unexpected_stops:
                    raise RuntimeError("unverified/mismatched protective stop; refusing adoption or duplicate protection")
                if len(managed) == 0:
                    self._protect(campaign)
                elif len(managed) > 1:
                    self._set_state(symbol, "RECONCILE_REQUIRED")
                    continue
                else:
                    campaign.tags["protective_order_id"] = str(managed[0].get("orderId", ""))
                    campaign.tags["protective_order_client_id"] = str(managed[0].get("clientOrderId", ""))
                    campaign.current_stop_price = float(managed[0].get("stopPrice", campaign.current_stop_price) or campaign.current_stop_price)
                    campaign.tags.pop("pending_protection_client_id", None)
                    campaign.tags.pop("pending_protection_price", None)
                    campaign.tags.pop("pending_protection_order_id", None)
                # Never infer an initial unit or a completed addition merely
                # from a target-shaped position. Exact signed fill receipts are
                # recorded in _reconcile_pending after protection succeeds.
                if campaign.tags.get("strategy_profile")==COURSE:
                    plan=campaign.tags.get("course_plan") or {}
                    addition=bool(campaign.tags.get("course_pending_add_quantity"))
                    if addition or campaign.tags.get("course_initial_quantity") and not plan.get("unit_is_actual"):
                        cid=campaign.tags.get("course_pending_add_client_id" if addition else "course_initial_client_id",
                            campaign.tags.get("pending_order_client_id",""))
                        try:
                            order=self.client.get_order(symbol,orig_client_order_id=cid,
                                conditional=campaign.tags.get("pending_order_type","STOP_MARKET")!="MARKET")
                            self._record_course_entry_stage_fill(campaign,order,position,cid,addition=addition)
                        except Exception:campaign.tags["course_quantity_blocker"]="COURSE_SIGNED_STAGE_FILL_UNAVAILABLE"
                fill_latch=self.db.state_get("entry_fill_audit:"+symbol)
                if fill_latch is not None or self.db.state_get("entry_fill_conflict:"+symbol) is not None:
                    if fill_latch is not None and (campaign.tags.get("entry_fill_finalize") or {}).get("client_id")==fill_latch:
                        # Reobserve the exact owned terminal order after STOP
                        # recovery, then retry only the final audit transaction.
                        order=self.client.get_order(symbol,orig_client_order_id=fill_latch,
                            conditional=campaign.tags.get("pending_order_type","STOP_MARKET")!="MARKET")
                        receipt=self.db.record_entry_fill_observation(campaign,fill_latch,order,account_id=self._cumulative_observation_identity())
                        self._resume_protected_entry_audit(campaign,fill_latch,receipt)
                        continue
                    # Generic protection repair is permitted, but cannot certify
                    # a disputed entry observation or consume its pending pointer.
                    campaign.reconciliation_state="REQUIRED"
                    campaign.health="RED"
                    with self.db.transaction():
                        self.db.save_campaign(campaign)
                        self._set_state(symbol,"RECONCILE_REQUIRED")
                    continue
                self._audit_confirmed_futures_risk(campaign,liquidation_status=self._liquidation_status(campaign,position))
            except Exception as exc:
                self._set_state(symbol, "RECONCILE_REQUIRED")
                self.db.log_event("ERROR", "futures_recovery_error", str(exc), {"symbol": symbol})
        return {
            "ok": not self.unresolved_symbols()
            and not self._pending_entries()
            and not self._pending_exits(),
            "results": results,
            "open_positions": len(self.open_positions()),
            "unresolved_symbols": self.unresolved_symbols(),
            "pending_entries": self._pending_entries(),
        }

    def _trail(self, campaign):
        if self.dry_run:
            return {"state": campaign.state.value, "current_stop": campaign.current_stop_price, "dry_run": True}
        symbol = campaign.symbol
        frame = fetch_klines(self.client, symbol, campaign.execution_timeframe, limit=80)
        if len(frame) < 20:
            return {"state": campaign.state.value, "action": "WAIT_HISTORY"}
        closed = closed_strategy_frame(frame,campaign.execution_timeframe,
            int(time.time()*1000)+int(getattr(self.client,"time_offset_ms",0)))
        window = max(3, min(5, int(os.getenv("CAMPAIGN_TRAIL_BARS", "5"))))
        tick = self._tick(symbol)
        try:
            current_price = float(self.client.ticker_price(symbol)["price"])
            if not math.isfinite(current_price) or current_price <= 0:
                raise RuntimeError("Invalid market price; retain confirmed protection")

            # NTD and Course exits remain source-specific. TC2 ch11-12
            # permits a qualified contrary Wise-Man STOP breakout exit;
            # a bare wave correction hypothesis remains NON-authoritative.
            profile = getattr(campaign,"tags",{}).get("strategy_profile",TC2)
            ntd_profile = profile == "NTD_FIVE_DIMENSIONS"
            tags = getattr(campaign,"tags",{})
            if tags.get("trade_mode") == "CORRECTION":
                proof = tags.get("correction_context",{})
                bounds_valid = correction_bounds_valid(proof)
                if not bounds_valid and profile != TC2:
                    raise RuntimeError("CORRECTION_PROOF_MISSING; retain exchange protection")
                if bounds_valid and not correction_price_allowed(proof,current_price):
                    tags["course_boundary_advisory" if profile==COURSE else "tc2_correction_boundary_advisory"] = {
                        "policy": "TC2_OPPOSITE_BOOK_TRIGGER_REQUIRED", "mark_price": current_price,
                        "observed_at_ms": int(time.time()*1000), "market_close_authorized": False}
                    if hasattr(self, "db"):
                        self.db.save_campaign(campaign)
            if profile==COURSE:
                plan=tags.get("course_plan")
                if plan and hasattr(self,"scanner"):
                    try:proof=self._course_trim_plan(campaign)
                    except Exception as exc:proof={"status":"BLOCKED","reason":"COURSE_TRIM_SOURCE_UNAVAILABLE","error":type(exc).__name__}
                    tags["course_stage_admission"]=proof;self.db.save_campaign(campaign)
                    if proof.get("status")=="OBSERVED_SOURCE_PINNED_REDUCTION":
                        stage=proof["stage"];reduction=proof["reduction_quantity"]
                        if 0<reduction<campaign.position_qty:
                            tags["pending_course_stage"]=stage;self.db.save_campaign(campaign)
                            return self._exit_market(campaign,"COURSE_STAGE_TRIM",partial_quantity=reduction)
                if plan and plan.get("stage") in {"W3","W5","A_ENTRY","A_REDUCE","C_ADD"}:
                    try:terminal=self._course_exit_observation(campaign)
                    except Exception as exc:terminal={"status":"BLOCKED","blocker":"COURSE_EXIT_SOURCE_UNAVAILABLE","error":type(exc).__name__}
                    tags["course_terminal_admission"]=terminal;self.db.save_campaign(campaign)
                    if terminal.get("status")=="OBSERVED_COURSE_SOURCE_RULE":
                        try:return self._exit_market(campaign,terminal["reason"])
                        except RuntimeError as rejection:
                            if campaign.state in {CampaignState.EXIT_PENDING,CampaignState.EXIT_SIGNALLED}:raise
                            tags["course_terminal_admission"]={"status":"BLOCKED","blocker":str(rejection)}
                            self.db.save_campaign(campaign)
                higher=closed_strategy_frame(fetch_klines(self.client,symbol,"6h",limit=80),"6h",
                    int(time.time()*1000)+int(getattr(self.client,"time_offset_ms",0)))
                airbag=course_airbag_stop("LONG" if campaign.side=="BUY" else "SHORT",wave_bars_from_dataframe(higher),tick)
                structural=course_two_fractal_stop("LONG" if campaign.side=="BUY" else "SHORT",wave_bars_from_dataframe(closed),tick)
                if airbag and (current_price<=airbag if campaign.side=="BUY" else current_price>=airbag):
                    return self._exit_market(campaign,"COURSE_HIGHER_FRAME_AIRBAG_TRIGGERED")
                opposing=self._triggered_opposite_from_history(campaign,closed,tick,current_price)
                if opposing is not None:return self._exit_market(campaign,"COURSE_OPPOSITE_FORMATION_TRIGGERED")
                usable=[p for p in (airbag,structural) if p is not None and (
                    campaign.current_stop_price<p<current_price-max(2*tick,current_price*.00025) if campaign.side=="BUY"
                    else current_price+max(2*tick,current_price*.00025)<p<campaign.current_stop_price)]
                proposed=(max(usable) if campaign.side=="BUY" else min(usable)) if usable else None
                if proposed:self._replace_protection(campaign,proposed)
                return {"state":campaign.state.value,"current_stop":campaign.current_stop_price,"proposal":proposed,
                        "action":"COURSE_AIRBAG_AND_TWO_FRACTAL_STOP"}
            if not ntd_profile:
                try:
                    opposing = self._triggered_opposite_from_history(campaign,closed,tick,current_price)
                except Exception as advisory_error:
                    if profile != TC2:
                        raise
                    opposing = None
                    tags["tc2_opposition_advisory_error"] = type(advisory_error).__name__
                if opposing is not None and profile==TC2:
                    evidence=tags.get("last_opposition_evidence") or {}
                    event=evidence.get("event") or {}
                    now=int(time.time()*1000)+int(getattr(self.client,"time_offset_ms",0))
                    trigger=float(getattr(opposing,"trigger_price",0) or 0)
                    active=(getattr(opposing,"strategy_profile",TC2)==TC2 and
                        getattr(opposing,"role",None)==SignalRole.ENTRY and
                        getattr(getattr(opposing,"signal_type",None),"value","") in
                            ("REVERSAL","SUPER_AO","FRACTAL") and
                        event.get("state")=="TRIGGERED" and
                        evidence.get("signal_id")==opposing.signal_id and
                        (current_price<=trigger if campaign.side=="BUY" else current_price>=trigger))
                    profit_blocker=tc2_opposite_exit_profit_blocker(
                        campaign.side,getattr(campaign,"average_entry_price",None),
                        current_price,
                        2*float(os.getenv("FEE_BUFFER_PER_SIDE_PCT","0.001"))+
                        float(os.getenv("RISK_SLIPPAGE_BUFFER_PCT","0.0015")),tick)
                    if active and profit_blocker is None:
                        reason="OPPOSITE_WILLIAMS_LEVEL_TRIGGERED"
                        if hasattr(self,"scanner"):
                            try:
                                report=self.scanner.wave_hierarchy(symbol)
                                ctx=correction_entry_context(report,opposing.side,
                                    opposing.signal_bar_time_ms,opposing.signal_type.value)
                                tags["tc2_opposing_correction_observation"] = dict(ctx, observation_only=True)
                            except Exception as exc:
                                tags["tc2_opposing_correction_observation"] = {"reason": "ANALYSIS_FAILED", "error_type": type(exc).__name__}
                        tags["tc2_book_exit_proof"]={
                            "reason":reason,"symbol":symbol,"observed_at_ms":now,
                            "opened_at_ms":int(tags.get("position_open_observed_at_ms",0) or 0),
                            "strategy_profile":TC2,
                            "direction":"SHORT" if campaign.side=="BUY" else "LONG",
                            "signal_id":opposing.signal_id,"trigger":trigger,
                            "trigger_price_basis":"CONTRACT_PRICE",
                            "contract_price":current_price,"event":event}
                        if hasattr(self,"db"):
                            self.db.save_campaign(campaign)
                        return self._exit_market(campaign,reason)
                    tags["tc2_opposing_signal_advisory"]={
                        "policy":"TC2_PROTECTED_CAMPAIGN_OPPOSITION_IS_ADVISORY_WHEN_LOSING",
                        "profit_exit_blocker":profit_blocker,
                        "signal_id":str(getattr(opposing,"signal_id","")),
                        "observed_at_ms":now,"market_close_authorized":False}
                    if hasattr(self,"db"):
                        self.db.save_campaign(campaign)
                elif opposing is not None and profile!=TC2 and strategy_market_close_allowed(profile):
                    reason="OPPOSITE_WILLIAMS_LEVEL_TRIGGERED"
                    if hasattr(self,"scanner"):
                        report=self.scanner.wave_hierarchy(symbol)
                        ctx=correction_entry_context(report,opposing.side,
                            opposing.signal_bar_time_ms,opposing.signal_type.value)
                        if ctx["allowed"]:
                            reason="OPPOSITE_WILLIAMS_TRIGGER_IN_HIGHER_CORRECTION"
                    return self._exit_market(campaign,reason)
                proposal = plan_williams_stop(campaign.side,campaign.current_stop_price,
                    float(getattr(campaign,"average_entry_price",0) or 0),
                    getattr(campaign,"initial_stop_price",None),current_price,tick,
                    int(tags.get("position_open_observed_at_ms",0) or 0),wave_bars_from_dataframe(closed),
                    window=window,fee_allowance=2*float(os.getenv("FEE_BUFFER_PER_SIDE_PCT","0.001"))+
                        float(os.getenv("RISK_SLIPPAGE_BUFFER_PCT","0.0015")))
                if proposal is not None:
                    self._replace_protection(campaign,proposal["stop"])
                    if hasattr(campaign,"tags"):
                        campaign.tags["last_stop_proposal_reason"] = proposal["reason"]
                        if hasattr(self,"db"):
                            self.db.save_campaign(campaign)
                return {"state":campaign.state.value,"current_stop":campaign.current_stop_price,
                        "proposal":proposal,"action":"TRAIL" if proposal else "HOLD_NO_TIGHTER_SAFE_STOP"}

            indicator_frame=calculate_indicators(closed,canonical_indicator_config_from_env())
            def values(name):
                column=next((x for x in (name+"_current",name+"_shifted",name) if x in indicator_frame),None)
                return [float(v) for v in indicator_frame[column]] if column else [float("nan")]*len(closed)
            management=ntd_management_plan("LONG" if campaign.side=="BUY" else "SHORT",wave_bars_from_dataframe(closed),
                values("teeth"),values("lips"),values("ao"),values("ac"),tick,
                int(tags.get("position_open_observed_at_ms",0) or 0),tags.get("edition_management",{}))
            tags["edition_management"]=management["state"]
            if management["state"].get("zone_active_at"):
                tags["ntd_five_colour_trail_active"]=True
            if hasattr(self,"db") and hasattr(campaign,"campaign_id"):self.db.save_campaign(campaign)
            if management["exit_reason"]:return self._exit_market(campaign,management["exit_reason"])
            opposing=self._triggered_opposite_from_history(campaign,closed,tick,current_price)
            if opposing is not None and tc2_opposite_exit_profit_blocker(campaign.side,
                    campaign.average_entry_price,current_price,tick=tick) is None:
                return self._exit_market(campaign,"NTD_OPPOSITE_SIGNAL_TRIGGERED")
            proposed=management["stop"]
            if proposed is not None:
                if (current_price<=proposed if campaign.side=="BUY" else current_price>=proposed):
                    return self._exit_market(campaign,"NTD_FIVE_ZONE_PROTECTION_CROSSED")
                if (proposed>campaign.current_stop_price if campaign.side=="BUY" else proposed<campaign.current_stop_price):
                    self._replace_protection(campaign,proposed)
        except Exception as exc:
            self._set_state(symbol, "RECONCILE_REQUIRED")
            self.db.log_event("ERROR", "futures_trailing_error", str(exc), {"symbol": symbol})
            raise
        return {"state": campaign.state.value, "current_stop": campaign.current_stop_price}

    def _triggered_opposite_from_history(self,campaign,closed,tick,mark):
        opened = int(getattr(campaign,"tags",{}).get("position_open_observed_at_ms",0) or 0)
        interval = campaign.execution_timeframe
        if opened <= 0 or interval not in FRAME_MS or len(closed)<45:
            return None
        now = int(time.time()*1000)+int(getattr(self.client,"time_offset_ms",0))
        closed=closed_strategy_frame(closed,interval,now)
        opposite = "LONG" if campaign.side=="SELL" else "SHORT"
        profile=getattr(campaign,"tags",{}).get("strategy_profile",TC2)
        # The source pinned at entry owns management even in unified scan mode.
        exit_profile=profile
        extract = extract_long_signal_specs if opposite=="LONG" else extract_short_signal_specs
        candidates={}
        for omitted in range(min(5,len(closed)-45)+1):
            prefix = closed if omitted==0 else closed.iloc[:-omitted]
            ind = calculate_indicators(prefix,canonical_indicator_config_from_env())
            signals=(extract(campaign.symbol,ind,timeframe=interval,tick_size=tick) if exit_profile==TC2 else
                extract_profile_signals(campaign.symbol,ind,profile=exit_profile,side=opposite,timeframe=interval,tick_size=tick,exit_mode=True))
            for signal in signals:
                if signal.role != SignalRole.ENTRY or (signal.strategy_profile==NTD and signal.signal_type!=SignalType.FRACTAL):
                    continue  # NTD dimensions add; exits use management or a real external opposite fractal.
                candidates[signal.signal_id]=signal
        assessment=assess_scenario_opposition("SHORT" if campaign.side=="SELL" else "LONG",opened,
            [ScenarioSignal(s.signal_id,"LONG" if s.side=="BUY" else "SHORT",s.strategy_profile,
                s.execution_semantics,s.signal_bar_time_ms,s.trigger_price,
                s.invalidation_price if s.invalidation_price>0 else None,s.expires_at_ms or now+FRAME_MS[interval])
                for s in candidates.values()],wave_bars_from_dataframe(closed),mark,now,FRAME_MS[interval])
        if assessment["uncertain"]:
            # A same-bar trigger/invalidation or a gap cannot justify closing
            # a verified protected campaign. Keep broker STOP live.
            campaign.tags["tc2_opposition_advisory_error" if profile==TC2 else "source_opposition_advisory_error"]="AMBIGUOUS_OR_MISSING_H1_HISTORY"
            return None
        evidence=assessment["opposition"]
        if evidence is None:
            return None
        source,event=evidence
        campaign.tags["last_opposition_evidence"]={"signal_id":source.id,"direction":source.direction,
            "strategy_profile":source.profile,"event":event.to_dict()}
        return candidates[source.id]

    def manage_open_positions(self):
        """Protection and triggered exits keep running independently of scanner admission."""
        if self.dry_run:
            return
        for row in list(self.db.open_campaigns()):
            campaign = self.engine.load_campaign(row["campaign_id"])
            if campaign is None or campaign.position_qty<=0 or campaign.state not in {
                CampaignState.OPEN_INITIAL,CampaignState.TREND_ACTIVE
            }:
                continue
            try:
                self._trail(campaign)
            except Exception as exc:
                self.db.log_event("ERROR","futures_independent_management_failed",str(exc),{"symbol":campaign.symbol})

    def process(self):
        if self.preflight_report is None:
            self.setup()
        elif not self.recovered:
            self.recover()
            self.recovered = True

        # Position protection and pending exits do not depend on scanner success.
        self.recover()
        self.manage_open_positions()
        if not self.dry_run:
            self.poll_retired_financial_receipts()
        # DRY_RUN suppresses order mutations, not market-data collection.
        # Always scan first so Testnet diagnostics can prove the configured
        # universe and strategy pipeline are operational without placing orders.
        candidates = self.scanner.scan()
        for symbol,report in getattr(self.scanner,"wave_reports",{}).items():
            key = "wave_hierarchy:"+symbol
            proof = report.to_dict()
            previous = self.db.state_get(key)
            encoded = json.dumps(proof,sort_keys=True)
            if previous != encoded:
                revision_key = "wave_revisions:"+symbol
                history = json.loads(self.db.state_get(revision_key,"[]"))
                summary = {"as_of":report.as_of,"scenarios":[{"id":s.scenario_id,"status":s.status,
                    "w4_zero":s.w4_zero,"last_confirmed_leg":s.label,"active_label":s.active_label} for s in report.scenarios],"links":report.links}
                with self.db.transaction():
                    self.db.state_set(key,encoded)
                    self.db.state_set(revision_key,json.dumps((history+[summary])[-32:]))
        scan_status = getattr(self.scanner, "last_scan_status", {})
        try:
            scan_status["entry_time_policy"]=self.config.entry_time_policy.to_dict()
            scan_status["decision_traces"]=self.decision_trace_snapshot()
        except Exception:pass
        if scan_status.get("state") != "COMPLETE":
            self.db.log_event(
                "ERROR",
                "futures_scanner_blocked",
                str(scan_status.get("reason") or "FUTURES_SCANNER_NOT_COMPLETE"),
                scan_status,
            )
            return []
        if self.dry_run:
            self.db.log_event(
                "INFO",
                "futures_dry_run_cycle",
                "DRY_RUN=true; scanner completed; no strategy orders or exits submitted",
                scan_status,
            )
            return candidates
        by_symbol = {}
        for c in candidates:
            by_symbol.setdefault(c.symbol, []).append(c)

        pending_symbols = {s for s, _ in self._pending_entries()}

        for row in list(self.db.open_campaigns()):
            campaign = self.engine.load_campaign(row["campaign_id"])
            if campaign is None or campaign.position_qty <= 0:
                continue
            symbol = campaign.symbol
            symbol_candidates = by_symbol.get(symbol, [])
            # manage_open_positions() evaluates causal, source-owned opposition.
            # A scanner candidate or a current quote alone is not an exit event.

            eligible = []
            # TC2 campaign management admits later valid same-direction Wise-Men
            # signals as additions. A reversal add may be disabled explicitly as
            # a risk overlay, but must not be silently excluded by default.
            allow_reversal = _env_bool("CAMPAIGN_ALLOW_REVERSAL_ADD", True)
            for candidate in symbol_candidates:
                signals = list(getattr(candidate, "all_signals", ()) or ())
                if not signals:
                    signals = [candidate.signal]
                for signal in signals:
                    if signal.side != campaign.side:
                        continue
                    if signal.strategy_profile!=campaign.tags.get("strategy_profile",TC2):
                        continue
                    if not addition_signal_time_allowed(signal,campaign):
                        continue
                    if signal.execution_semantics=="MARKET_ON_CLOSE":
                        try:
                            close_reason=market_on_close_reason(signal.signal_bar_time_ms,FRAME_MS.get(signal.timeframe,0),
                                int(time.time()*1000)+int(getattr(self.client,"time_offset_ms",0)),signal.trigger_price,
                                float(self.client.ticker_price(symbol).get("price",0) or 0))
                        except (ValueError,TypeError,RuntimeError):continue
                        if close_reason is not None:continue
                    if self.db.state_get(f"campaign_signal_admitted:{campaign.campaign_id}:{signal.signal_id}") is not None:continue
                    if signal.signal_type == SignalType.REVERSAL and not allow_reversal:
                        continue
                    eligible.append(signal)

            if eligible and symbol not in pending_symbols:
                signal = min(eligible, key=lambda s: (s.execution_semantics!="MARKET_ON_CLOSE",s.signal_bar_time_ms, s.created_at_ms))
                try:
                    result = self._arm_add_on(campaign, signal)
                    campaign.tags["last_signal_time_ms"] = max(int(campaign.tags.get("last_signal_time_ms",0)),signal.signal_bar_time_ms)
                    self.db.save_campaign(campaign)
                except Exception as exc:
                    self.db.log_event("WARNING", "futures_add_on_blocked", str(exc), {"symbol": symbol})

        active_symbols = {str(r["symbol"]).upper() for r in self.db.open_trades()}
        active_campaign_count = active_campaign_slot_count(active_symbols, pending_symbols)
        initial_selection = {symbol: _select_tc2_initial_candidate(rows)
                             for symbol, rows in by_symbol.items()}
        for candidate in candidates:
            selected, selection_reason = initial_selection[candidate.symbol]
            selection_block = (selection_reason or "EARLIER_OR_HIGHER_RANKED_TC2_ENTRY_SELECTED"
                               if candidate.signal.strategy_profile == TC2 and candidate is not selected else "")
            skip_reason=(selection_block if selection_block else
                "SYMBOL_RESERVED_BY_POSITION" if candidate.symbol in active_symbols else
                "POSITION_LIMIT" if active_campaign_count>=self.max_open_positions else
                "SYMBOL_RESERVED_BY_PENDING_ORDER" if candidate.symbol in pending_symbols or candidate.symbol in self._locks else
                "EXCHANGE_RECONCILIATION_REQUIRED" if self.unresolved_symbols() else "")
            if skip_reason:
                try:SignalJournal(self.db).decision(candidate.symbol,"PAIR_GATE",skip_reason,int(time.time()*1000),candidate.signal.signal_id)
                except Exception:pass
            if selection_block:
                continue
            if candidate.symbol in active_symbols:
                continue
            if candidate.signal.strategy_profile==NTD and self._ntd_reentry_source(candidate.signal):
                valid=[s for s in candidate.all_signals if self._ntd_reentry_source(s) and (
                    s.execution_semantics=="STOP_ENTRY" or market_on_close_reason(s.signal_bar_time_ms,FRAME_MS.get(s.timeframe,0),
                    int(time.time()*1000),s.trigger_price,float(self.client.ticker_price(s.symbol).get("price",0) or 0)) is None)]
                if valid:candidate=__import__("dataclasses").replace(candidate,signal=min(valid,key=lambda s:s.signal_bar_time_ms))
            if candidate.signal.role != SignalRole.ENTRY and not (candidate.signal.strategy_profile==NTD and self._ntd_reentry_source(candidate.signal)):
                continue
            if active_campaign_count >= self.max_open_positions:
                break
            if candidate.symbol in pending_symbols or candidate.symbol in self._locks:
                continue
            if self.unresolved_symbols():
                break
            self._locks.add(candidate.symbol)
            try:
                self._arm_entry(candidate)
            except Exception as exc:
                self.db.log_event("WARNING", "futures_entry_blocked", str(exc), {"symbol": candidate.symbol})
            finally:
                self._locks.discard(candidate.symbol)
                # Do not mark a symbol active merely because an arm attempt
                # failed; recovery/pending state is the authoritative source.
                if self.db.open_trade(candidate.symbol) is not None:
                    active_symbols.add(candidate.symbol)
                if any(s == candidate.symbol for s, _ in self._pending_entries()):
                    pending_symbols.add(candidate.symbol)
                active_campaign_count = active_campaign_slot_count(active_symbols, pending_symbols)

        self.recover()

    def manual_sell(self, symbol):
        symbol = str(symbol).upper()
        if self.preflight_report is None:
            self.setup()
        if self.dry_run:
            return {"sold": False, "symbol": symbol, "reason": "DRY_RUN=true; manual exit blocked"}
        campaign = self._active_campaign(symbol)
        if campaign is None:
            self.recover()
            return {"sold": False, "symbol": symbol, "reason": "managed Futures campaign not found"}
        try:
            return {"sold": True, **self._exit_market(campaign, "MANUAL_EXIT")}
        except Exception as exc:
            self._set_state(symbol, "RECONCILE_REQUIRED")
            return {"sold": False, "symbol": symbol, "state": "RECONCILE_REQUIRED", "error": str(exc)}

    def portfolio_equity(self):
        return self._equity()
