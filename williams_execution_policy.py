"""Release execution policy, separate from book signal detection.

Only TC2 may create NEW exchange exposure. NTD and Course remain independent
read-only signal observers. Previously filled NTD/Course campaigns retain
their original source and source-authenticated risk-reducing management:
the new-exposure restriction must never remove protective stops or prevent
authorized risk reduction.
"""
from williams_edition_rules import TC2, NTD, COURSE
from williams_course_exit import BOOK_EXIT_REASONS as COURSE_BOOK_EXIT_REASONS
from williams_symbol_policy import symbol_policy_snapshot

EXECUTION_PROFILE = TC2
EXECUTION_PROFILES = (TC2,)
# Existing NTD-owned campaigns still require source-specific price, profit and
# protective-stop checks even while NEW NTD orders are never admitted.
# Do not use this tuple for new-risk authorization.
OWNED_LIFECYCLE_PROFILES = (TC2, NTD)
OBSERVER_PROFILES = (NTD, COURSE)
EXECUTION_POLICY = "TC2_ONLY_NEW_EXPOSURE_V3"


def new_exposure_blocker(source):
    return None if source in EXECUTION_PROFILES else "WILLIAMS_SOURCE_OBSERVATION_ONLY"


def execution_policy_snapshot():
    return {"mode": EXECUTION_POLICY, "execution_profile": EXECUTION_PROFILE,
            "execution_profiles": list(EXECUTION_PROFILES),
            "observer_profiles": list(OBSERVER_PROFILES), "one_campaign_per_symbol": True,
            "symbols": symbol_policy_snapshot(),
            "legacy_management": "PINNED_SOURCE_VALIDATED_CYCLE_REQUIRED_FOR_ADDITIONS"}


def structural_fractal(signal_type, source=TC2):
    family = getattr(signal_type, "value", signal_type)
    return source in {TC2, NTD} and str(family).removeprefix("SHORT_").removeprefix("LONG_") == "FRACTAL"


def signal_age_ttl_disabled(signal_type, source=TC2):
    """True only for TC2's removed project age veto.

    NTD fractals have their separate source-backed structural lifecycle;
    preserve an explicitly stored legacy expiry when one is present.
    """
    return source == TC2


def h1_signal_expiry(signal_at, signal_type, source=TC2):
    """Return zero when causal level evidence, not age, owns signal validity.

    TC2 STOP signals remain eligible until trigger, structural invalidation or
    confirmed replacement. This is the project lifecycle contract, not a claim
    that every family has an author-prescribed numerical expiry.
    """
    return 0 if (signal_age_ttl_disabled(signal_type, source) or structural_fractal(signal_type, source)) else int(signal_at) + 5 * 3_600_000


def closed_h1_history_blocker(bars, now):
    if len(bars)<45 or any(b.t<=0 or b.t+3_600_000>now for b in bars):
        return "CLOSED_H1_HISTORY_NOT_PROVEN"
    if any(b.t-a.t!=3_600_000 for a,b in zip(bars,bars[1:])):
        return "H1_HISTORY_GAP"
    if any(b.t % 3_600_000 != 0 for b in bars):
        return "H1_OFF_UTC_INTERVAL_GRID"
    return None if 0<=now-(bars[-1].t+3_600_000)<3_600_000 else "H1_SNAPSHOT_STALE"


def strategy_market_close_allowed(source):
    """TC2 ch11-12 authorizes EXIT on a real opposite Wise-Man breakout.

    NTD/Course retain source-specific rules. Reopening the reverse side needs
    a fresh entry/risk/exchange gate after exchange-confirmed FLAT.
    """
    return source in (TC2, NTD, COURSE)


def tc2_opposite_exit_profit_blocker(side, entry_price, current_mark,
                                     cost_buffer=0.0035, tick=0.0):
    """Opposite Wise-Man setup is not an instruction to realize a loss.

    TC2 ch12 mainly exits using trailing structural STOP; NTD ch9 warns that
    opposite-direction signals are its LEAST favored profit-taking method.
    Source policy: a TC2 contrary signal may authorize optional reduce-only
    MARKET exit only if gross mark-to-entry return exceeds a *conservative*
    fee+slippage reserve. It does not constrain the existing protective SL,
    an operator close, or confirmed liquidation remediation. A positive mark
    is not a guaranteed positive fill (latency, funding, actual commission).
    """
    from math import isfinite
    try:
        entry,mark,cost,minimum_tick=(float(v) for v in
            (entry_price,current_mark,cost_buffer,tick))
    except (TypeError,ValueError,OverflowError):
        return "TC2_OPPOSITE_EXIT_PROFIT_EVIDENCE_UNVERIFIED"
    if (side not in ("BUY","SELL") or
            not all(isfinite(v) for v in (entry,mark,cost,minimum_tick)) or
            entry<=0 or mark<=0 or cost<0 or minimum_tick<0):
        return "TC2_OPPOSITE_EXIT_PROFIT_EVIDENCE_UNVERIFIED"
    gross=((mark-entry) if side=="BUY" else (entry-mark))/entry
    return (None if gross>cost+minimum_tick/entry
            else "TC2_OPPOSITE_EXIT_NOT_PROFITABLE_AFTER_COST_RESERVE")


def tc2_opposite_exit_evidence_blocker(tags, reason, now, current_side, symbol, *, live_contract=None):
    """Final reason+evidence fence, prior to any mutation/entry cancellation.

    Trading Chaos 2 ch11-12: only a causally triggered opposite Wise-Man
    STOP may close TC2. A generic contrary hypothesis or risk-mode flag cannot.
    """
    if market_exit_blocker(TC2, reason):
        return "TC2_EXIT_REASON_NOT_BOOK_APPROVED"
    proof = (tags or {}).get("tc2_book_exit_proof") or {}
    try:
        observed = int(proof.get("observed_at_ms", 0))
        opened = int(proof.get("opened_at_ms", 0))
        known = int((proof.get("event") or {}).get("known_at_ms", 0))
        trigger = float(proof.get("trigger", 0))
        contract = float(proof.get("contract_price", 0))
        checked_now = int(now)
        direction = str(proof.get("direction", ""))
        signal_id = str(proof.get("signal_id", ""))
    except (TypeError, ValueError, OverflowError):
        return "TC2_EXIT_BOOK_EVIDENCE_MALFORMED"
    from math import isfinite
    last = (tags or {}).get("last_opposition_evidence") or {}
    if (proof.get("trigger_price_basis") != "CONTRACT_PRICE"
            or proof.get("reason") != reason
            or proof.get("symbol") != symbol
            or last.get("signal_id") != signal_id
            or (last.get("event") or {}) != (proof.get("event") or {})
            or proof.get("strategy_profile") != TC2
            or proof.get("event", {}).get("state") != "TRIGGERED"
            or not signal_id or opened <= 0 or known <= opened
            or observed < known or checked_now < observed
            or checked_now-observed > 120_000
            or not isfinite(trigger) or trigger <= 0
            or not isfinite(contract) or contract <= 0
            or not ((current_side == "BUY" and direction == "SHORT" and contract <= trigger)
                or (current_side == "SELL" and direction == "LONG" and contract >= trigger))):
        return "TC2_EXIT_BOOK_OPPOSITE_TRIGGER_UNVERIFIED"
    # H1 candles and book breakouts share CONTRACT_PRICE. MARK_PRICE belongs
    # to protective stops and the separate profitability/risk check.
    try:
        actual_contract = float(live_contract) if live_contract is not None else contract
    except (TypeError, ValueError, OverflowError):
        return "TC2_EXIT_LIVE_CONTRACT_UNVERIFIED"
    if not isfinite(actual_contract) or actual_contract <= 0:
        return "TC2_EXIT_LIVE_CONTRACT_UNVERIFIED"
    if not ((current_side == "BUY" and direction == "SHORT" and actual_contract <= trigger)
            or (current_side == "SELL" and direction == "LONG" and actual_contract >= trigger)):
        return "TC2_EXIT_LIVE_CONTRACT_NO_LONGER_TRIGGERED"
    return None


def market_exit_blocker(source, reason, *, risk_emergency=False):
    """Final TC2 close gate, independent of the scanner's current hypothesis.

    A risk emergency is an explicit call from the revalidated safety path; the
    live ownership/side/quantity checks in _exit_market remain mandatory.
    """
    if reason in ("MANUAL_EXIT", "KILL_SWITCH") or risk_emergency:
        return None
    if source == TC2:
        return (None if reason in {
            "OPPOSITE_WILLIAMS_LEVEL_TRIGGERED",
            "OPPOSITE_WILLIAMS_TRIGGER_IN_HIGHER_CORRECTION",
        } else "TC2_EXIT_REQUIRES_BOOK_OPPOSITE_TRIGGER")
    if source == NTD:
        return None if reason in {
            "TEETH_CLOSE_EXIT", "LIPS_CLOSE_EXIT", "NTD_FIVE_ZONE_PROTECTION_CROSSED",
            "NTD_OPPOSITE_SIGNAL_TRIGGERED", "OPPOSITE_WILLIAMS_LEVEL_TRIGGERED",
            "OPPOSITE_WILLIAMS_TRIGGER_IN_HIGHER_CORRECTION",
        } else "NTD_EXIT_REQUIRES_OWN_BOOK_RULE"
    if source == COURSE:
        return None if reason in COURSE_BOOK_EXIT_REASONS else "COURSE_EXIT_REQUIRES_OWN_BOOK_RULE"
    return "EXIT_STRATEGY_OWNER_UNVERIFIED"
