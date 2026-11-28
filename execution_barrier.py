"""P0 serialized execution barrier for Williams."""
from __future__ import annotations

import time
import uuid
from dataclasses import dataclass
from typing import Any, Callable, Mapping

from market_context import ContextCache, MarketStateSnapshot
from futures_half_margin import ExposureNotSubmittedError


@dataclass(frozen=True)
class OrderIntent:
    intent_id: str
    symbol: str
    side: str
    order_type: str
    required_context_versions: Mapping[str, int]
    hypothesis_id: str = ""
    invalidation_level: float = 0.0
    quantity: str = ""
    quote_order_quantity: str = ""
    client_order_id: str = ""
    purpose: str = "ENTRY"
    permission_interval: str = ""
    campaign_id: str = ""
    signal_id: str = ""
    risk_quote: float = 0.0
    capital_reserved_quote: float = 0.0
    created_at_ms: int = 0
    max_age_ms: int = 15_000

    @classmethod
    def new(
        cls,
        symbol: str,
        side: str,
        order_type: str,
        required_context_versions: Mapping[str, int],
        **kwargs: Any,
    ) -> "OrderIntent":
        return cls(
            intent_id=uuid.uuid4().hex,
            symbol=symbol.upper(),
            side=side.upper(),
            order_type=order_type.upper(),
            required_context_versions=dict(required_context_versions),
            created_at_ms=int(time.time() * 1000),
            **kwargs,
        )


@dataclass(frozen=True)
class ExecutionResult:
    intent_id: str
    accepted: bool
    response: Any = None
    reason: str = ""


class ExecutionBarrier:
    """The final, serialized admission point before Binance REST.

    Context reads, dependency validation, exchange-specific preflight and the
    actual POST happen while the shared execution lock is held. No blind retry
    is performed by this layer.
    """

    def __init__(self, context_cache: ContextCache, db=None) -> None:
        self.context_cache = context_cache
        self.db = db

    def _persist(self, intent: OrderIntent, status: str, reason: str = "") -> bool:
        """Persist execution state and report failure to the caller.

        A pre-submit intent is a hard safety prerequisite, not best-effort
        telemetry. Missing storage, a missing persistence API, or any database
        exception must prevent the exchange mutation.
        """
        if self.db is None:
            return False
        save = getattr(self.db, "save_execution_intent", None)
        if not callable(save):
            return False
        try:
            result = save(intent, status, reason)
            return result is not False
        except Exception:
            return False

    def _record(self, level: str, event: str, intent: OrderIntent, message: str, raw=None) -> None:
        if self.db is not None and hasattr(self.db, "log_event"):
            try:
                self.db.log_event(level, event, message, raw or {"intent_id": intent.intent_id})
            except Exception:
                pass

    def _validate(self, intent: OrderIntent, snapshot: MarketStateSnapshot, *, allow_flat_cleanup: bool = False,
                  allow_recovery_management: bool = False) -> str:
        if intent.created_at_ms:
            age = int(time.time() * 1000) - intent.created_at_ms
            if age < 0:
                return f"intent timestamp is in the future age={age}ms"
            if age > intent.max_age_ms:
                return f"stale intent age={age}ms"

        # Campaign orders may be armed from a freshly constructed signal before
        # the context service has assigned persistent versions.  They still
        # require at least one live snapshot; the campaign pre-submit validator
        # is responsible for the exact strategy/risk re-check.
        if not intent.required_context_versions:
            if not intent.purpose.upper().startswith("CAMPAIGN_"):
                return "missing required_context_versions"
        for tf, required in intent.required_context_versions.items():
            ctx = snapshot.context(intent.symbol, tf)
            if ctx is None:
                return f"missing context {intent.symbol} {tf}"
            if int(ctx.version) != int(required):
                return f"stale context {tf}: required={required} current={ctx.version}"

        direction = "long" if intent.side == "BUY" else "short" if intent.side == "SELL" else ""
        if not direction:
            return f"unsupported side {intent.side}"

        # All declared TFs are version dependencies, but the permission
        # decision belongs to one operative/entry timeframe. Higher TFs provide
        # structural context and must not be required to emit a duplicate trigger.
        if intent.purpose.upper() == "ENTRY":
            permission_tf = (intent.permission_interval or "").lower()
            permission_ctx = snapshot.context(intent.symbol, permission_tf) if permission_tf else None
            if permission_ctx is None:
                return f"missing permission context {intent.symbol} {permission_tf}"
            if direction == "long" and not permission_ctx.allow_long:
                return f"context {permission_tf} does not allow LONG"
            if direction == "short" and not permission_ctx.allow_short:
                return f"context {permission_tf} does not allow SHORT"

        if self.db is not None:
            # Campaign state is authoritative in the campaigns row. Do not rely
            # on a bot_state mirror that may be stale or absent.
            if intent.campaign_id and hasattr(self.db, "get_campaign"):
                campaign = self.db.get_campaign(intent.campaign_id)
                if campaign is None:
                    return "campaign_not_found"
                campaign_state = str(campaign.get("state", "")).upper()
                if campaign_state == "RECONCILE_REQUIRED" and not (allow_flat_cleanup or allow_recovery_management):
                    return "campaign_reconcile_required"

            # Position/reconciliation state is symbol-scoped. The historical
            # global key could incorrectly block or admit another symbol.
            if hasattr(self.db, "state_get"):
                reduces_risk = intent.order_type == "CANCEL" or intent.purpose in {
                    "CAMPAIGN_EXIT", "CAMPAIGN_PROTECTION", "CAMPAIGN_TRAIL", "CAMPAIGN_FLAT_CLEANUP"
                }
                if not reduces_risk:
                    for flag in ("kill_switch_latched", "entry_admission_paused"):
                        if str(self.db.state_get(flag, "false")).strip().lower() not in {"false", "0", ""}:
                            return flag
                symbol_state = str(
                    self.db.state_get(f"position_state:{intent.symbol}", "FLAT")
                ).upper()
                if symbol_state == "RECONCILE_REQUIRED" and not (allow_flat_cleanup or allow_recovery_management):
                    return "RECONCILE_REQUIRED"

        return ""

    def execute(
        self,
        intent: OrderIntent,
        submit: Callable[[], Any],
        *,
        pre_submit_checks: Callable[[MarketStateSnapshot], None] | None = None,
    ) -> ExecutionResult:
        with self.context_cache.execution_lock:
            if not self._persist(intent, "PENDING"):
                reason = "durable_intent_persistence_failed; exchange mutation blocked"
                self._record("ERROR", "execution_blocked", intent, reason)
                return ExecutionResult(intent.intent_id, False, reason=reason)
            if self.db is not None and hasattr(self.db, "save_execution_event"):
                try:
                    self.db.save_execution_event(intent.intent_id, "ADMISSION_STARTED", dict(intent.required_context_versions))
                except Exception:
                    pass
            snapshot = self.context_cache.snapshot()
            flat_cleanup = (
                intent.purpose == "CAMPAIGN_FLAT_CLEANUP" and intent.order_type == "CANCEL"
                and bool(intent.campaign_id) and pre_submit_checks is not None
            )
            recovery_management = bool(intent.campaign_id) and pre_submit_checks is not None and (
                (intent.purpose == "CAMPAIGN_EXIT" and intent.order_type == "MARKET") or
                (intent.purpose in {"CAMPAIGN_PROTECTION", "CAMPAIGN_TRAIL"} and intent.order_type == "STOP_MARKET") or
                (intent.purpose == "CAMPAIGN_CANCEL_ENTRY" and intent.order_type == "CANCEL")
            )
            reason = self._validate(intent, snapshot, allow_flat_cleanup=flat_cleanup,
                allow_recovery_management=recovery_management)
            if reason:
                self._persist(intent, "BLOCKED", reason)
                self._record("WARNING", "execution_blocked", intent, reason)
                return ExecutionResult(intent.intent_id, False, reason=reason)

            if pre_submit_checks is not None:
                try:
                    pre_submit_checks(snapshot)
                except Exception as exc:
                    reason = f"pre_submit_check_failed: {type(exc).__name__}: {exc}"
                    self._persist(intent, "BLOCKED", reason)
                    self._record("WARNING", "execution_blocked", intent, reason)
                    return ExecutionResult(intent.intent_id, False, reason=reason)

            # Network preflight can outlast an operator PAUSE/KILL request.
            # Re-read the durable controls immediately before the exchange mutation.
            reason = self._validate(intent, self.context_cache.snapshot(), allow_flat_cleanup=flat_cleanup,
                allow_recovery_management=recovery_management)
            if reason:
                self._persist(intent, "BLOCKED", reason)
                self._record("WARNING", "execution_blocked", intent, reason)
                return ExecutionResult(intent.intent_id, False, reason=reason)

            self._record(
                "INFO",
                "execution_admitted",
                intent,
                "Final P0 validation passed; submitting to Binance",
                {
                    "intent_id": intent.intent_id,
                    "symbol": intent.symbol,
                    "side": intent.side,
                    "required_context_versions": dict(intent.required_context_versions),
                    "hypothesis_id": intent.hypothesis_id,
                    "purpose": intent.purpose,
                    "client_order_id": intent.client_order_id,
                },
            )
            # A committed dispatch marker is required before any exposure
            # transport. Recovery must query the original client order ID.
            if intent.purpose in {"CAMPAIGN_ENTRY","CAMPAIGN_ADD_ON"} and not self._persist(intent,"DISPATCHING"):
                reason = "durable_dispatch_claim_failed; exchange mutation blocked"
                self._record("ERROR","execution_blocked",intent,reason)
                return ExecutionResult(intent.intent_id,False,reason=reason)
            try:
                response = submit()
            except ExposureNotSubmittedError as exc:
                reason = "exposure_not_submitted: " + str(exc)
                self._persist(intent, "BLOCKED", reason)
                self._record("WARNING", "execution_blocked", intent, reason)
                return ExecutionResult(intent.intent_id, False, reason=reason)
            except Exception as exc:
                self._persist(intent, "AMBIGUOUS", f"{type(exc).__name__}: {exc}")
                self._record(
                    "ERROR",
                    "execution_ambiguous",
                    intent,
                    "Binance submission failed or timed out; reconciliation required",
                    {"error": f"{type(exc).__name__}: {exc}"},
                )
                raise

            status_persisted = self._persist(intent, "SUBMITTED")
            if not status_persisted:
                self._record(
                    "CRITICAL", "execution_reconcile_required", intent,
                    "Exchange submit returned but SUBMITTED status could not be persisted; reconcile exchange state before any retry",
                )
            if self.db is not None and hasattr(self.db, "save_execution_event"):
                try:
                    self.db.save_execution_event(intent.intent_id, "BINANCE_SUBMITTED", {"symbol": intent.symbol, "side": intent.side})
                except Exception:
                    pass
            self._record("INFO", "execution_submitted", intent, "Binance accepted request", {
                "intent_id": intent.intent_id,
            })
            return ExecutionResult(
                intent.intent_id,
                True,
                response=response,
                reason="" if status_persisted else "submitted_but_durable_status_persistence_failed_reconcile_required",
            )
