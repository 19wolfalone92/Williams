@file:Suppress("UseKtx")
// Synchronous SharedPreferences commits here are deliberate: these writes mirror
// fail-closed recovery/kill/daily-loss safety latches and must finish before the
// runtime acknowledges a safety transition. Durable authority remains SQLite.
@file:android.annotation.SuppressLint("ApplySharedPref")
package com.williamsbot

import android.annotation.SuppressLint
import android.content.Context
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLDecoder
import java.math.BigDecimal
import java.net.URLEncoder
import java.util.Locale
import java.util.ArrayDeque
import java.util.Calendar
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.floor
import kotlin.math.ceil

object StandaloneRuntime {
    @SuppressLint("StaticFieldLeak")
    @Volatile private var server: StandaloneServer? = null

    /** No initialization, HTTP, SQLite, or exchange door on the service guard. */
    internal fun backgroundSnapshot():BackgroundRuntimeSnapshot = server?.backgroundSnapshot() ?: BackgroundRuntimeSnapshot()

    @Synchronized
    fun start(context: Context) {
        if (server == null) {
            server = StandaloneServer(context.applicationContext)
        }
    }

    /** Dispatch cockpit commands directly to the local engine; no remote backend or open loopback port. */
    fun request(context: Context, method: String, path: String, body: String? = null): String {
        start(context)
        return requireNotNull(server).dispatch(method, path, body.orEmpty())
    }

    /**
     * Full diagnostics are a large mutable JSON tree (26+ MB in November's
     * incident). Do not serialize them to a String merely to immediately
     * parse that String in the same process: Android OOM originated at
     * StandaloneServer.route /api/v1/diagnostics during that conversion.
     * The UI writes the original object directly to a streaming ZIP.
     */
    fun diagnosticsReport(context: Context): JSONObject {
        start(context)
        return requireNotNull(server).diagnosticsReport()
    }

    /** In-process bounded cockpit JSON: avoid String serialization + reparsing OOM. */
    fun cockpitSnapshot(
        context: Context,
        includeDecisionTraces: Boolean,
        selectedSymbol: String?,
        includeTradeHistory: Boolean = true
    ): JSONObject {
        start(context)
        return requireNotNull(server).cockpitSnapshot(
            includeDecisionTraces, selectedSymbol, includeTradeHistory)
    }

    fun autostart(context: Context) {
        start(context)
        server?.autostart()
    }

    /** Configure credentials in the exact Keystore-backed store consumed by NativeEngine. */
    fun configureCredentials(context: Context, apiKey: String, apiSecret: String): JSONObject {
        start(context)
        return server!!.configureCredentials(apiKey, apiSecret)
    }

    fun clearCredentials(context: Context): JSONObject {
        start(context)
        return server!!.clearCredentials()
    }

    fun status(context: Context, fast: Boolean = false): JSONObject {
        start(context)
        return server!!.status(fast = fast)
    }

    fun startTrading() {
        server?.startTrading()
    }

    fun stopTrading() {
        server?.stopTrading()
    }

    fun stop(): Boolean {
        // Keep the process singleton: an overlapping UI start must never create a
        // second NativeEngine while an old server still has a running worker.
        return server?.stop() ?: true
    }

    /** Foreground-service watchdog only: no network call or fresh worker here. */
    fun requestStalledWorkerRecovery(): String =
        server?.requestStalledWorkerRecovery() ?: "NO_RUNTIME_SERVER"
}

/**
 * Risk reservations are fractions of account equity, not price-distance percentages.
 * An absent/invalid reservation is unknown exposure and therefore consumes the
 * entire campaign budget until exchange reconciliation restores the persisted value.
 */
/**
 * Seed SMMA with the first-period simple average, matching the canonical Python
 * indicator implementation. Unwarmed values are null rather than guessed.
 */
internal fun cockpitTraceSymbols(primarySymbol: String, selectedSymbol: String?): Set<String> {
    val approved = BinanceUsdMFuturesTestnetAdapter.APPROVED_SYMBOLS
    return listOfNotNull(primarySymbol, selectedSymbol).filter { it in approved }.toSet()
}

internal fun smmaSeededValues(values: List<Double>, period: Int): List<Double?> {
    require(period > 0) { "SMMA period must be positive" }
    val output = MutableList<Double?>(values.size) { null }
    if (values.size < period || values.take(period).any { !it.isFinite() }) return output
    var seed = 0.0
    for (i in 0 until period) seed += values[i]
    if (!seed.isFinite()) return output
    output[period - 1] = seed / period
    for (i in period until values.size) {
        val previous = output[i - 1] ?: continue
        if (!values[i].isFinite()) continue
        output[i] = ((previous * (period - 1) + values[i]) / period).takeIf { it.isFinite() }
    }
    return output
}

/** Chart alignment: value drawn at t was computed at t-displacement.
 * The known tail beyond the last price is display evidence, never future OHLC. */
internal fun shiftAlligatorForDisplay(raw: List<Double?>, displacement: Int): List<Double?> {
    require(displacement >= 0) { "Alligator displacement must be non-negative" }
    return List(raw.size) { displayIndex ->
        val sourceIndex = displayIndex - displacement
        if (sourceIndex >= 0) raw.getOrNull(sourceIndex) else null
    }
}

/** Awesome Oscillator: SMA(5, median price) minus SMA(34, median price). */
internal fun awesomeOscillatorAt(medianPrices: List<Double>, index: Int): Double {
    return exactMedianAoAt(medianPrices,index)
}

/** Accelerator Oscillator: AO minus the five-bar simple average of AO. */
internal fun acceleratorOscillatorAt(aoValues: List<Double>, index: Int): Double {
    if (index < 4 || index >= aoValues.size) return Double.NaN
    val window = aoValues.subList(index - 4, index + 1)
    if (window.any { !it.isFinite() }) return Double.NaN
    return aoValues[index] - window.average()
}

internal data class StartupHistoryPolicy(
    val requestedCount: Int,
    val minimumCount: Int
)

/**
 * Each startup timeframe has its own real data requirement. H1 is the strategy
 * decision series; D1/H4/M15 are context/monitoring series and must not
 * prevent H1 startup by demanding the same history depth.
 */
internal fun startupHistoryPolicy(
    frame: String,
    h1RequestedCount: Int = WILLIAMS_ALLIGATOR_WARMUP_BARS,
    h1MinimumCount: Int = 150
): StartupHistoryPolicy = when (frame) {
    "1h" -> StartupHistoryPolicy(h1RequestedCount, h1MinimumCount)
    "4h" -> StartupHistoryPolicy(WILLIAMS_ALLIGATOR_WARMUP_BARS, 45)
    "6h" -> StartupHistoryPolicy(240, 140)
    "1d" -> StartupHistoryPolicy(WILLIAMS_ALLIGATOR_WARMUP_BARS, 45)
    "15m" -> StartupHistoryPolicy(160, 45) // M15 remains diagnostic/monitoring, never an entry confirmation.
    else -> StartupHistoryPolicy(h1RequestedCount, h1MinimumCount)
}

internal fun futuresAccountEquity(
    totalMarginBalance: Double?,
    totalWalletBalance: Double?,
    totalUnrealizedProfit: Double?
): Double? {
    val value = totalMarginBalance
        ?: if (totalWalletBalance != null && totalUnrealizedProfit != null) {
            totalWalletBalance + totalUnrealizedProfit
        } else {
            return null
        }
    // Zero is a valid, known balance on a fresh/empty Demo account. Unknown is null;
    // non-finite and negative values remain invalid. The order gate separately requires
    // strictly positive available USDT and equity before any mutation can be attempted.
    return value.takeIf { it.isFinite() && it >= 0.0 }
}

internal data class FuturesAccountSnapshot(
    val availableUsdt: Double,
    val walletUsdt: Double,
    val equityUsdt: Double,
    val unrealizedPnlUsdt: Double?
)

/** Parse both numeric JSON values and numeric strings from the official USD-M account shape. */
internal fun parseFuturesAccountSnapshot(account: JSONObject): FuturesAccountSnapshot? {
    val usdt = (account.optJSONArray("assets") ?: JSONArray()).let { assets ->
        (0 until assets.length()).asSequence()
            .mapNotNull { assets.optJSONObject(it) }
            .firstOrNull { it.optString("asset").equals("USDT", ignoreCase = true) }
    }
    fun number(objectValue: JSONObject?, key: String): Double? {
        val raw = objectValue?.opt(key) ?: return null
        val parsed = when (raw) {
            is Number -> raw.toDouble()
            is String -> raw.trim().toDoubleOrNull()
            else -> null
        }
        return parsed?.takeIf { it.isFinite() }
    }
    fun rootOrUsdt(rootKey: String, assetKey: String): Double? =
        number(account, rootKey) ?: number(usdt, assetKey)

    val available = rootOrUsdt("availableBalance", "availableBalance")
        ?.takeIf { it >= 0.0 } ?: return null
    val wallet = rootOrUsdt("totalWalletBalance", "walletBalance")
        ?.takeIf { it >= 0.0 } ?: return null
    val unrealized = rootOrUsdt("totalUnrealizedProfit", "unrealizedProfit")
    val margin = rootOrUsdt("totalMarginBalance", "marginBalance")
    val equity = futuresAccountEquity(margin, wallet, unrealized) ?: return null
    return FuturesAccountSnapshot(
        availableUsdt = available,
        walletUsdt = wallet,
        equityUsdt = equity,
        unrealizedPnlUsdt = unrealized
    )
}

internal fun futuresAccountFundedForEntry(
    availableUsdt: Double?,
    equity: Double?
): Boolean =
    availableUsdt != null && availableUsdt.isFinite() && availableUsdt > 0.0 &&
        equity != null && equity.isFinite() && equity > 0.0

/** Reject future-dated and genuinely stale signal bars using Binance server time. */
internal fun isSignalFresh(
    signalBarTimeMs: Long,
    exchangeNowMs: Long,
    maximumAgeMs: Long
): Boolean {
    if (signalBarTimeMs <= 0L || exchangeNowMs < signalBarTimeMs || maximumAgeMs < 0L) return false
    return exchangeNowMs - signalBarTimeMs <= maximumAgeMs
}

/**
 * Diagnostic snapshots are observational, not a trading authorization.
 * A signed account-wide reconciliation temporarily reports RECONCILE_REQUIRED;
 * returning to a protected/flat state is a normal completed supervision
 * cycle. Mark the mixed-time snapshot NOT_VERIFIED (not a new runtime fault),
 * while ALL diagnostic execution permission stays false. Other transitions,
 * including unknown result, unprotected position or unknown order, remain WARN.
 */
internal fun diagnosticCoordinatorTransitionSeverity(
    snapshotState: String, endState: String,
    snapshotReconciliationRunning: Boolean, snapshotBlocker: String
): String = when {
    snapshotState == endState -> "PASS"
    snapshotState == "RECONCILE_REQUIRED" && snapshotReconciliationRunning &&
        snapshotBlocker == "exchange_reconciliation_in_progress" &&
        endState in setOf("OPEN_PROTECTED","READY") -> "NOT_VERIFIED"
    else -> "WARNING"
}

/**
 * Auto-run means keep the on-device monitor alive. The Kill Switch forbids order
 * mutations through Execution Gate; it does not forbid safe diagnostics/reconciliation.
 */
@Suppress("UNUSED_PARAMETER")
internal fun runtimeRecoveryContract(
    autoRunRequested: Boolean,
    running: Boolean,
    workerAlive: Boolean,
    killLatched: Boolean
): Boolean =
    running == workerAlive &&
        (!autoRunRequested || (running && workerAlive))

/**
 * Cross-check independent readiness claims before diagnostics report an overall state.
 * A mismatch is evidence of an inconsistent snapshot, never permission to enable execution.
 */
internal fun diagnosticConsistencyFindings(
    coordinatorState: String,
    coordinatorReady: Boolean,
    coordinatorBlocker: String,
    runtimeState: String,
    runtimeReconcileRequired: Boolean,
    executionEnabled: Boolean,
    dailyRiskBaselineSource: String,
    reconciliationRunning: Boolean,
    topLevelRuntimeState: String = runtimeState,
    exchangeClockFresh: Boolean = true
): List<String> = buildList {
    // Only an exchange reconciliation currently holding the coordinator in
    // RECONCILE_REQUIRED/in-progress can legitimately outrun the local FSM.
    // Another coincident task must not hide an unrelated coordinator failure.
    val transientReconciliation = reconciliationRunning &&
        coordinatorState == "RECONCILE_REQUIRED" &&
        coordinatorBlocker == "exchange_reconciliation_in_progress"
    if (!transientReconciliation && topLevelRuntimeState.isNotBlank() &&
        runtimeState.isNotBlank() && topLevelRuntimeState != runtimeState) {
        add("RUNTIME_STATE_MISMATCH: status.state=$topLevelRuntimeState but execution_state_contract.state=$runtimeState")
    }
    if (coordinatorState == "RECONCILE_REQUIRED" && !transientReconciliation && runtimeState != "RECONCILE_REQUIRED") {
        add("STATE_MISMATCH: coordinator requires reconciliation but runtime state is $runtimeState")
    }
    if (coordinatorState == "RECONCILE_REQUIRED" && !transientReconciliation && !runtimeReconcileRequired) {
        add("RECONCILE_LATCH_MISMATCH: coordinator requires reconciliation but runtime reconcile_required is false")
    }
    if (!coordinatorReady && executionEnabled) {
        add("GATE_CONTRADICTION: execution enabled while campaign coordinator is not ready")
    }
    if (coordinatorState == "RECONCILE_REQUIRED" &&
        coordinatorBlocker == "exchange_reconciliation_in_progress" && !reconciliationRunning) {
        add("RECONCILIATION_STALE_BLOCKER: coordinator reports reconciliation in progress but no reconciliation task is running")
    }
    if (runtimeReconcileRequired && executionEnabled) {
        add("SAFETY_CONTRADICTION: execution enabled while reconcile_required is latched")
    }
    if (!exchangeClockFresh) {
        add("EXCHANGE_CLOCK_STALE: cached exchange time is too old to verify the UTC-day risk baseline")
        if (executionEnabled) add("CLOCK_UNSAFE_EXECUTION: new entries enabled despite stale Binance time")
    } else if (dailyRiskBaselineSource.isBlank() ||
        dailyRiskBaselineSource.equals("UNKNOWN", ignoreCase = true) ||
        dailyRiskBaselineSource.equals("null", ignoreCase = true)) {
        add("RISK_BASELINE_UNKNOWN: UTC daily-risk baseline source is not established")
        if (executionEnabled) {
            add("RISK_BASELINE_UNSAFE_EXECUTION: execution is enabled without a known UTC daily-risk baseline")
        }
    }
}

internal fun authoritativeRuntimeDisplayState(
    campaignMode: Boolean, running: Boolean, paused: Boolean, killLatched: Boolean,
    coordinatorState: String, fallbackState: String
): String = when {
    !campaignMode -> fallbackState
    killLatched -> "KILL_SWITCH_LATCHED"
    !running -> "STOPPED"
    // DIAG12: PAUSED is an operator new-entry preference, not an
    // exchange reconciliation outcome. Never hide a real signed Binance
    // mismatch behind PAUSED while coordinator remains RECONCILE_REQUIRED.
    coordinatorState == "RECONCILE_REQUIRED" || fallbackState == "RECONCILE_REQUIRED" ->
        "RECONCILE_REQUIRED"
    paused -> "PAUSED"
    coordinatorState == "READY" -> "READY_FLAT"
    coordinatorState == "OPEN_PROTECTED" -> "OPEN"
    coordinatorState == "ENTRY_PENDING" -> "ENTRY_PENDING"
    coordinatorState == "EXIT_PENDING" -> "EXIT_PENDING"
    else -> "RECONCILE_REQUIRED"
}

/** Diagnostic severity must not call a stopped monitor healthy just because both flags are false. */
internal fun runtimeLifecycleSeverity(
    autoRunRequested: Boolean,
    running: Boolean,
    workerAlive: Boolean
): String = when {
    running && workerAlive -> "PASS"
    running != workerAlive -> "FAIL"
    autoRunRequested -> "FAIL"
    else -> "WARN"
}

/** History is healthy when ready or actively loading; idle empty history is never a PASS. */
internal fun historyLifecycleSeverity(
    autoRunRequested: Boolean,
    running: Boolean,
    historyReady: Boolean,
    warmupRunning: Boolean,
    activeTasks: Int
): String = when {
    historyReady -> "PASS"
    running && warmupRunning && activeTasks > 0 -> "PASS"
    autoRunRequested && running -> "FAIL"
    else -> "WARN"
}

/** Only the result produced by the currently connected private-stream generation may clear its sync latch. */
internal fun mayCommitUserStreamSync(
    connected: Boolean,
    reconciliationPending: Boolean,
    attemptGeneration: Long,
    currentGeneration: Long
): Boolean = connected && !reconciliationPending && attemptGeneration == currentGeneration

/** 
 * A burst of private Binance events must not spin forever inside the same
 * reconciliation worker. After two complete signed snapshots, reschedule a
 * new attempt on the normal worker tick and RETAIN sync_required=true.
 * A bounded retry is never proof that new orders or STOPs are safe.
 */
internal fun privateStreamReconciliationMayRepeat(
    pending:Boolean,
    passes:Int,
    maximumPasses:Int=2
):Boolean = pending && passes>0 && maximumPasses>0 && passes<maximumPasses

/** A completed signed account audit can expose a genuine risk/owner blocker.
 * Receiving that snapshot synchronizes DATA; it never grants order authority.
 * Transport/identity/partial-audit failures must retain the WS resync latch. */
/**
 * Read-only signed *forensic* GETs are P1. A partial signed account snapshot,
 * outstanding WS generation, STOP/position operation or coordinator not READY
 * always wins. This helper never grants order authorization.
 */
internal fun readOnlySignedForensicsMustDefer(
    accountReconciliationRunning: Boolean,
    privateReconciliationRunning: Boolean,
    positionManagementRunning: Boolean,
    privateStreamSyncRequired: Boolean,
    runtimeReconcileRequired: Boolean,
    coordinatorState: String
): Boolean = accountReconciliationRunning || privateReconciliationRunning ||
    positionManagementRunning || privateStreamSyncRequired || runtimeReconcileRequired ||
    coordinatorState != "READY"

internal fun futuresSignedSnapshotComplete(result: JSONObject): Boolean =
    result.optBoolean("exchange_snapshot_complete", false) &&
        result.optJSONArray("exchange_protection_observations") != null &&
        result.optInt("positions_checked", -1) >= 0

/** A reconciliation worker is unhealthy if its start time is unknown, in the future, or over the deadline. */
internal fun reconciliationTaskLifecycleHealthy(
    running: Boolean,
    startedAtMs: Long,
    nowMs: Long,
    maximumDurationMs: Long = 300_000L
): Boolean {
    if (!running) return true
    if (maximumDurationMs <= 0L || startedAtMs <= 0L || nowMs < startedAtMs) return false
    return nowMs - startedAtMs <= maximumDurationMs
}

/** A finished signed REST reconcile may be logically valid but far too slow
 * for a 90-second entry-freshness fence. Report its duration independently of
 * the in-flight watchdog; do NOT invalidate Binance proof or relaunch orders. */
internal fun completedFuturesReconciliationTooSlow(
    running: Boolean, startedAtMs: Long, finishedAtMs: Long,
    maxDurationMs: Long = 300_000L
): Boolean = !running && startedAtMs > 0L && finishedAtMs >= startedAtMs &&
    maxDurationMs > 0L && finishedAtMs - startedAtMs > maxDurationMs

/** The WS remains UNSYNCED and execution remains blocked while signed REST
 * reconciliation is in progress. Distinguish a pending healthy worker (WARN)
 * from an absent, disconnected, failed, or >300s stalled reconciliation (FAIL).
 * This helper classifies diagnostic severity ONLY, never entry eligibility. */
internal fun privateUserStreamSyncFailureSeverity(
    connected: Boolean,
    syncRequired: Boolean,
    reconciliationRunning: Boolean,
    reconciliationStartedAtMs: Long,
    nowMs: Long,
    lastFailure: String?
): String {
    if (connected && syncRequired && reconciliationRunning &&
        lastFailure.isNullOrBlank() &&
        reconciliationTaskLifecycleHealthy(true, reconciliationStartedAtMs, nowMs))
        return "WARNING"
    return "FAIL"
}


/** Independent authenticated display evidence is permitted to VETO new risk,
 * never to grant it. Requires a working full-position STOP for every signed
 * live row; a stored campaign's PROTECTED label does not qualify.
 * Empty rows mean flat only after the caller's successful bracketed signed GET. */
internal fun signedFuturesPositionStopDisplayHasUnverifiedExposure(rows: JSONArray): Boolean =
    (0 until rows.length()).any { index ->
        val row = rows.optJSONObject(index) ?: return@any true
        val quantity = row.optString("positionAmt").toDoubleOrNull()
        if(quantity == null || !quantity.isFinite() || quantity == 0.0) return@any true
        val verified = row.optString("stop_verification_status") in
            setOf("OWNED_STOP_SEEN","EXTERNAL_PROTECTED","NATIVE_REPLACEMENT_PROTECTION_SEEN")
        val stop = row.optString("stop").toDoubleOrNull()
        !verified || stop == null || !stop.isFinite() || stop <= 0.0
    }

/** Private-stream readiness is based on successful exchange reconciliation, not event traffic. */
internal fun userStreamSyncIsFresh(
    connected: Boolean,
    syncRequired: Boolean,
    lastSuccessfulSyncMs: Long,
    nowMs: Long
): Boolean =
    connected && !syncRequired && lastSuccessfulSyncMs > 0L &&
        nowMs >= lastSuccessfulSyncMs

/** Display-only lifecycle diagnosis. No timeout here cancels an unknown
 * exchange mutation or authorizes a second concurrent REST reconciliation. */
internal fun privateStreamReconcileDiagnosticState(
    connected: Boolean, syncRequired: Boolean, running: Boolean,
    startedAtMs: Long, lastVerifiedSyncMs: Long, nowMs: Long
): String = when {
    running && !reconciliationTaskLifecycleHealthy(true,startedAtMs,nowMs) ->
        "STALLED_IN_FLIGHT_NO_NEW_ENTRY_AUTHORITY"
    running -> "SIGNED_RECONCILIATION_IN_FLIGHT"
    userStreamSyncIsFresh(connected,syncRequired,lastVerifiedSyncMs,nowMs) ->
        "CURRENT_SOCKET_SYNC_PROVED"
    !connected -> "PRIVATE_SOCKET_DISCONNECTED"
    else -> "PRIVATE_SOCKET_NOT_SIGNED_SYNCED"
}

/** A connected private WebSocket is not sufficient to submit NEW exposure. The
 * periodic signed account/position/STOP reconciliation must also have succeeded
 * recently. A stalled worker or a deferred lock must not indefinitely reuse
 * a once-valid REST snapshot. This fence does NOT prevent safety management.
 */
internal fun signedFuturesReconciliationFresh(
    lastSuccessfulAtMs: Long, nowMs: Long, maximumAgeMs: Long = 90_000L
): Boolean = lastSuccessfulAtMs > 0L && nowMs >= lastSuccessfulAtMs &&
    maximumAgeMs > 0L && nowMs - lastSuccessfulAtMs <= maximumAgeMs

/**
 * A slow successful signed sweep must not instantly schedule the next full
 * sweep solely because its first GET was >3s ago. For READY/OPEN_PROTECTED,
 * periodic cadence starts at successful completion instead.
 *
 * This is BACKGROUND scheduling only: signed risk-admission freshness retains
 * its original first-GET timestamp, and urgent private WS updates bypass the
 * caller's defer branch. Pending-fill/exit and unsafe states remain aggressive.
 */
internal fun shouldDeferNativeFuturesPeriodicReconciliation(
    state: NativeFuturesCampaignCoordinator.State,
    signedSnapshotStartedAtMs: Long,
    lastSuccessfulCompletedAtMs: Long,
    nowMs: Long,
    minimumIntervalMs: Long
): Boolean {
    if (minimumIntervalMs <= 0L ||
        !signedFuturesReconciliationFresh(signedSnapshotStartedAtMs, nowMs)
    ) return false
    val anchor = when (state) {
        NativeFuturesCampaignCoordinator.State.READY,
        NativeFuturesCampaignCoordinator.State.OPEN_PROTECTED -> lastSuccessfulCompletedAtMs
        else -> signedSnapshotStartedAtMs
    }
    return anchor > 0L && nowMs >= anchor && nowMs - anchor < minimumIntervalMs
}

/**
 * A read-only scanner may identify a valid H1 setup near the 90s signed REST
 * expiry. Reserve enough time for the final network/H1/STOP checks by asking
 * for a NEW signed account-wide reconciliation in advance, never by extending
 * the 90s admission TTL. An invalid/future timestamp is always a refresh need.
 * Only a real candidate calls this; background H1 browsing does not.
 */
internal fun entrySignedProofNeedsRefresh(
    lastSuccessfulAtMs: Long,
    nowMs: Long,
    minimumRemainingMs: Long = 45_000L
): Boolean = lastSuccessfulAtMs <= 0L || nowMs < lastSuccessfulAtMs ||
    !signedFuturesReconciliationFresh(lastSuccessfulAtMs, nowMs) ||
    90_000L - (nowMs - lastSuccessfulAtMs) <= minimumRemainingMs

/**
 * Final signed admission must retain at least twenty seconds for the
 * coordinator's own signed position/STOP checks before any ENTRY intent.
 * Never confuse "not yet expired" with "enough time left to submit safely".
 * The adapter's independent 90-second hard limit is unchanged.
 */
internal fun entrySignedProofHasPreIntentHeadroom(
    lastSuccessfulAtMs: Long, nowMs: Long
): Boolean = signedFuturesReconciliationFresh(lastSuccessfulAtMs, nowMs, 70_000L)

/** Prefer a live WS quote, then a fresh Futures REST ticker, then the last closed candle. */
internal fun dashboardPrice(
    livePrice: Double?,
    restPrice: Double?,
    lastClosedPrice: Double?,
    livePriceFresh: Boolean,
    restTickerFresh: Boolean
): Double? {
    fun valid(value: Double?): Double? =
        value?.takeIf { it.isFinite() && it > 0.0 }
    return (if (livePriceFresh) valid(livePrice) else null)
        ?: (if (restTickerFresh) valid(restPrice) else null)
        ?: valid(lastClosedPrice)
}

internal fun scannerReadinessState(
    running: Boolean,
    paused: Boolean,
    reconcileRequired: Boolean,
    killLatched: Boolean,
    historyReady: Boolean,
    accountReady: Boolean,
    marketDataFresh: Boolean
): String = when {
    !running -> "STOPPED"
    paused -> "PAUSED"
    reconcileRequired -> "BLOCKED_RECONCILE"
    killLatched -> "BLOCKED_KILL"
    !historyReady -> "WAITING_FOR_HISTORY"
    !accountReady -> "BLOCKED_ACCOUNT"
    !marketDataFresh -> "WAITING_FOR_MARKET_DATA"
    else -> "RUNNABLE"
}

/**
 * Recover missing UTC risk evidence even if a previous failed preflight
 * put new entries on PAUSE. This schedules only the risk/reconciliation check:
 * it NEVER resumes execution and never clears the operator pause or a safety latch.
 * The executor remains fail-closed until a durable valid baseline is confirmed.
 */
internal fun shouldRetryDailyRiskBaseline(
    running: Boolean,
    @Suppress("UNUSED_PARAMETER") paused: Boolean,
    killLatched: Boolean,
    @Suppress("UNUSED_PARAMETER") reconcileRequired: Boolean,
    accountReady: Boolean,
    @Suppress("UNUSED_PARAMETER") userStreamConnected: Boolean,
    @Suppress("UNUSED_PARAMETER") userStreamSyncRequired: Boolean,
    baselineReady: Boolean
): Boolean = running && !killLatched && accountReady && !baselineReady

/**
 * Read-only discovery has fewer prerequisites than order execution. A pause,
 * kill switch, or unresolved exchange position must not stop H1 diagnostics;
 * the independent Execution Gate still blocks every new order mutation.
 */
/**
 * A live runtime with verified history and a failed H1 scan is a functional
 * failure, not a yellow warning. An incomplete startup is still a warning.
 */
internal fun scannerFailureSeverity(
    running: Boolean, historyReady: Boolean,
    scanning: Boolean, scannerState: String
): String = if (running && historyReady && !scanning && scannerState == "FAILED") {
    "FAIL"
} else {
    "WARN"
}

/** Source location is necessary to distinguish failed H1 fetch from TC2 rule bugs. */
internal fun h1ScannerExceptionDetail(stage: String, failure: Throwable): String {
    val root = generateSequence(failure) { it.cause }.last()
    val source = root.stackTrace.firstOrNull { it.className.startsWith("com.williamsbot.") }
    val at = source?.let { "${it.fileName}:${it.lineNumber}" } ?: "SOURCE_NOT_CAPTURED"
    val detail = safeDiagnosticText(root.message.orEmpty()).take(220)
    return "$stage: ${root.javaClass.simpleName} @ $at: $detail"
}

internal fun scannerDataReadinessState(
    running: Boolean,
    historyReady: Boolean,
    @Suppress("UNUSED_PARAMETER") marketDataFresh: Boolean
): String = when {
    !running -> "STOPPED"
    !historyReady -> "WAITING_FOR_HISTORY"
    // A stale/absent ticker quote may NEVER prevent read-only H1 analysis.
    // Quote/market freshness is still an independent new-entry execution gate.
    else -> "RUNNABLE"
}

/** The runtime worker runs every second for recovery, but a completed 10-pair
 * H1 REST scan must not be repeated every single second. Market WebSockets
 * and stop/position reconciliation remain independently scheduled.
 */
/**
 * Periodic signed Futures reconciliation must not be started by an H1 scan.
 * On a verified flat account, the private user stream handles exchange events,
 * with a 45-second independent REST fallback. Open exposure is monitored
 * frequently. A running signed reconciliation wins the account-wide slot;
 * a read-only scan must NEVER starve signed position/STOP supervision.
 */
@Suppress("UNUSED_PARAMETER") // scanning stays in the public contract; P0 cannot be gated by a P1 scan.
internal fun shouldScheduleIndependentFuturesMonitor(
    nowMs: Long,
    lastSuccessfulMs: Long,
    lastAttemptMs: Long,
    coordinatorState: String,
    scanning: Boolean,
    reconciliationActive: Boolean,
    safetyLatchUnresolved: Boolean = false
): Boolean {
    // Safety P0 must outrank read-only H1 scanning. Previously a long scan
    // could suppress ALL account-wide signed REST reconciliation until it
    // finished, leaving even an OPEN_PROTECTED position unsupervised and a flat
    // account's <=90s entry proof stale for minutes. The separate in-flight
    // fence prevents overlapping signed reconciliations. Scan observations
    // remain read-only and can be rechecked after the fresh safety snapshot.
    if (nowMs <= 0L || reconciliationActive) return false
    val interval = if (safetyLatchUnresolved) 2_500L else when (coordinatorState) {
        "READY" -> 45_000L
        "OPEN_PROTECTED" -> 3_000L
        "ENTRY_PENDING" -> 2_500L
        "EXIT_PENDING" -> 1_500L
        else -> 5_000L
    }
    if (lastAttemptMs > 0L && nowMs >= lastAttemptMs &&
        nowMs - lastAttemptMs < maxOf(2_000L, interval)) return false
    return lastSuccessfulMs <= 0L || nowMs < lastSuccessfulMs ||
        nowMs - lastSuccessfulMs >= interval
}

internal fun shouldScheduleReadOnlyScan(nowMs:Long,lastCompletedMs:Long,minimumMs:Long=30_000L):Boolean =
    nowMs>0 && minimumMs>0 &&
        (lastCompletedMs==0L ||
            nowMs>=lastCompletedMs && nowMs-lastCompletedMs>=minimumMs)

/** Execution blockers remain visible after a successful read-only market scan. */
internal fun scannerExecutionBlocker(
    paused: Boolean,
    reconcileRequired: Boolean,
    killLatched: Boolean,
    accountReady: Boolean,
    marketDataFresh: Boolean,
    coordinatorState: String,
    coordinatorReadyForEntry:Boolean=false
): String? = when {
    killLatched -> "BLOCKED_KILL"
    reconcileRequired -> "BLOCKED_FUTURES_RECONCILIATION"
    coordinatorState.uppercase(Locale.US) in setOf(
        "UNINITIALIZED", "RECONCILE_REQUIRED", "POSITION_UNPROTECTED",
        "EXIT_PENDING"
    ) -> "BLOCKED_FUTURES_RECONCILIATION"
    // ENTRY_PENDING is normal for a known, reconciled STOP_ENTRY on a
    // different pair. The Futures coordinator must explicitly authorize
    // another symbol; unresolved or partially filled states still block.
    coordinatorState.uppercase(Locale.US)=="ENTRY_PENDING" && !coordinatorReadyForEntry ->
        "BLOCKED_FUTURES_RECONCILIATION"
    paused -> "PAUSED"
    !accountReady -> "BLOCKED_ACCOUNT"
    !marketDataFresh -> "WAITING_FOR_MARKET_DATA"
    else -> null
}

/** A failed H1 analysis is local to that symbol, not an account-wide safety latch. */
internal fun scannerSymbolIsolationBlockers(
    approvedSymbols: Collection<String>,
    analyzedSymbols: Collection<String>,
    symbolErrors: Map<String, String>
): Map<String, String> {
    val analyzed = analyzedSymbols.toSet()
    return approvedSymbols.distinct().mapNotNull { symbol ->
        if (symbol in analyzed) null
        else symbol to ("SYMBOL_SCAN_INCOMPLETE: " +
            (symbolErrors[symbol]?.takeIf { it.isNotBlank() } ?: "NO_ANALYSIS_RESULT"))
    }.toMap()
}

/** Only the selected contract's exact, current, durable H1 input can satisfy
 * the automatic entry history gate. A completed analysis alone is insufficient. */
internal fun scannerCandidateHistoryVerified(
    candidate: List<CandleN>,
    durable: List<CandleN>,
    continuous: Boolean,
    current: Boolean,
    revisionMatches: Boolean
): Boolean =
    continuous && current && revisionMatches && candidate.size >= 150 &&
        candidate.all { it.exchangeClosed && validNativeCandle(it) } &&
        candidate.zipWithNext().all { (a,b) -> b.t-a.t == 3_600_000L } &&
        candidate == durable.takeLast(candidate.size)

/** START is the safe entry point for authoritative reconciliation. */
internal fun runtimeStartButtonEnabled(
    binanceConfigured: Boolean,
    running: Boolean,
    killLatched: Boolean
): Boolean {
    // START also brings up read-only market/history feeds and safe reconciliation.
    // A kill latch blocks order mutations, not the operator's ability to diagnose it.
    return binanceConfigured && !running
}

/**
 * Permit a throttled retry when a connected private stream remains unsynchronized.
 * This schedules reconciliation only; it never clears the safety barrier itself.
 */
/** A private-stream REST sync may defer behind another account-wide reconciliation.
 * Deferred never means exchange-verified; caller retains the sync-required latch.
 * Startup and operator recovery deliberately require a strict lock wait.
 */
internal fun deferrableFuturesReconciliation(purpose: String): Boolean =
    purpose == "POSITION_MANAGEMENT_RECONCILIATION" ||
    purpose == "USER_STREAM_RECONCILIATION" ||
    purpose == "WILLIAMS_PRE_ENTRY_SIGNED_REFRESH"

/** A private WS reconnect MUST eventually get an account-wide signed snapshot.
 * Position management may run every 2.5s while orphaned exposure is present;
 * a zero-timeout user-stream lock can then collide forever and show connected
 * WebSocket with last_successful_rest_sync_ms=0. Wait on the dedicated WS worker
 * for at most 15s, WITHOUT skipping the durable execution door. Maintenance
 * ticks stay nonblocking and all mutation/entry gates remain unchanged. */
internal fun futuresReconciliationLockBudgetMs(purpose:String,maximumWaitMs:Long):Long = when(purpose) {
    "POSITION_MANAGEMENT_RECONCILIATION",
    "WILLIAMS_PRE_ENTRY_SIGNED_REFRESH" -> 0L
    "USER_STREAM_RECONCILIATION" -> minOf(15_000L,maximumWaitMs.coerceAtLeast(0L))
    else -> maximumWaitMs.coerceAtLeast(0L)
}

/** Read-only last-known signed positions fallback. The caller MUST set
 * positions_snapshot_ok=false; these rows do not prove a current position,
 * a working STOP, available risk budget or that the account is flat.
 */
/**
 * Stop movement is permitted only with fresh, quantity+side-matched signed
 * exchange evidence (the caller performs that match before invoking this).
 * An operator-approved, STOP-only observation is distinct from strategy
 * ownership. Arbitrary 'external stop exists' does not authorize trailing.
 */
internal fun williamsObservedStopCanTrail(observation: JSONObject?): Boolean {
    if (observation == null || !observation.optBoolean("automatic_trailing_authorized",false)) return false
    return when (observation.optString("stop_proof")) {
        "OWNED_STOP_SEEN" ->
            observation.optBoolean("strategy_ownership_verified",false) &&
                observation.optString("management_mode") == "STRATEGY_OWNED"
        "EXTERNAL_PROTECTED" ->
            !observation.optBoolean("strategy_ownership_verified",false) &&
                observation.optString("management_mode") in setOf("OPERATOR_APPROVED_STOP_ONLY", "AUTO_VERIFIED_STOP_ONLY")
        else -> false
    }
}

internal fun lastKnownFuturesPositionsForDisplay(
    envelope: Pair<String, Long>?, refreshError: String?
): Triple<JSONArray, String, Long> {
    val rows = envelope?.let { JSONArray(it.first) } ?: JSONArray()
    val error = refreshError ?: if (envelope == null)
        "Exchange position snapshot is loading; no cached snapshot yet"
    else "Showing a stale cached Futures position snapshot while refresh runs"
    return Triple(rows, error, envelope?.second ?: 0L)
}

/**
 * A private Futures trade event is a hint to reconcile immediately, never
 * evidence that an entry belongs to us or that a protective STOP exists.
 * Signed account/position/algo reconciliation remains authoritative.
 */
internal fun privateFuturesFillDemandsImmediateReconcile(event: JSONObject): Boolean {
    if (event.optString("e") == "TRADE_LITE") {
        // Binance publishes TRADE_LITE before the heavier order update.
        // This is a lower-latency wake-up only: quantity and client identity
        // must still be independently confirmed by signed REST.
        if (event.optString("s").isBlank()) return false
        return event.optString("l").toBigDecimalOrNull()?.signum() == 1
    }
    if (event.optString("e") != "ORDER_TRADE_UPDATE") return false
    val order = event.optJSONObject("o") ?: return false
    val status = order.optString("X").uppercase(Locale.US)
    if (status != "FILLED" && status != "PARTIALLY_FILLED") return false
    if (order.optString("s").isBlank()) return false
    val totalExecuted = order.optString("z").toBigDecimalOrNull() ?: return false
    return totalExecuted.signum() > 0
}

internal fun shouldRetryUserStreamReconciliation(
    connected: Boolean,
    syncRequired: Boolean,
    reconciliationRunning: Boolean,
    lastAttemptMs: Long,
    nowMs: Long,
    minIntervalMs: Long = 10_000L
): Boolean {
    if (!connected || !syncRequired || reconciliationRunning || minIntervalMs < 0L || nowMs < 0L) return false
    if (lastAttemptMs <= 0L) return true
    return nowMs >= lastAttemptMs && nowMs - lastAttemptMs >= minIntervalMs
}

/** Detect a socket that is open but has stopped delivering events or has a stalled handshake. */
internal fun streamNeedsReconnect(
    socketPresent: Boolean,
    lastEventMs: Long,
    startedAtMs: Long,
    nowMs: Long,
    maxIdleMs: Long = 45_000L
): Boolean {
    if (!socketPresent || maxIdleMs <= 0L) return false
    val referenceMs = if (lastEventMs > 0L) lastEventMs else startedAtMs
    return referenceMs > 0L && nowMs >= referenceMs && nowMs - referenceMs > maxIdleMs
}

/**
 * Keep read-only market discovery alive on an unfunded Demo account or when an
 * account refresh is temporarily unknown. A confirmed risk breach that latches
 * PAUSE/KILL must stop scanning for entries and invoke position management.
 */
/**
 * Recovery may release only the pause produced by temporary UTC baseline
 * uncertainty. An operator pause, kill, disabled runtime or outstanding
 * exchange reconciliation remains authoritative.
 */
/**
 * An expired conditional H1 entry does not become immortal just because
 * Binance reports TRIGGERING/TRIGGERED. Request a cancel but never assume
 * terminal state until exact exchange order and position proof are reconciled.
 */
internal fun expiredTriggeringEntryNeedsExchangeCancel(
    expired:Boolean, orderStatus:String, accountPositionKnownFlat:Boolean,
    explicitOperatorOrder:Boolean
):Boolean = expired && accountPositionKnownFlat && !explicitOperatorOrder &&
    orderStatus.uppercase(Locale.US) in setOf("TRIGGERING","TRIGGERED")

internal fun canReleaseVerifiedUtcRiskPause(
    baselineAndPnlVerified:Boolean,
    wasRiskAutoPaused:Boolean,
    runtimeRunning:Boolean,
    operatorPaused:Boolean,
    killLatched:Boolean,
    reconcileRequired:Boolean,
    testnetOverrideActive:Boolean
):Boolean = baselineAndPnlVerified && wasRiskAutoPaused &&
    runtimeRunning && !operatorPaused && !killLatched &&
    !reconcileRequired && !testnetOverrideActive

internal fun dailyRiskBlocksScanner(
    accountFunded: Boolean,
    dailyRiskAllowed: Boolean,
    paused: Boolean,
    killLatched: Boolean
): Boolean = accountFunded && !dailyRiskAllowed && (paused || killLatched)

internal fun conservativeRiskReservation(storedRiskPct: Double, maxTotalRiskPct: Double): Double {
    if (!maxTotalRiskPct.isFinite() || maxTotalRiskPct <= 0.0) return 1.0
    if (!storedRiskPct.isFinite() || storedRiskPct <= 0.0) return maxTotalRiskPct
    return minOf(storedRiskPct, maxTotalRiskPct)
}

/**
 * A new daily-loss baseline is trustworthy only when there is no exchange exposure,
 * pending execution, or trading PnL from earlier in this UTC day. Otherwise resetting
 * it to current equity could erase an already-incurred daily loss.
 */
internal fun canInitializeDailyRiskBaseline(
    hasOpenPosition: Boolean,
    hasActiveExecution: Boolean,
    hasTradingIncome: Boolean
): Boolean = !hasOpenPosition && !hasActiveExecution && !hasTradingIncome

internal fun unfilledPendingIntentsAllowFlatDailyBaseline(
    intents: JSONArray,
    exchangeNowMs: Long,
    maximumReconciliationAgeMs: Long = 30_000L
): Boolean {
    if (exchangeNowMs <= 0L || maximumReconciliationAgeMs <= 0L) return false
    for (i in 0 until intents.length()) {
        val intent = intents.optJSONObject(i) ?: return false
        if (!isEntryCampaignReserved(intent,intents)) continue
        if (intent.optString("intent_role", "ENTRY") != "ENTRY" ||
            campaignLifecycleStatus(intent) != "ENTRY_PENDING"
        ) return false
        if (exchangeOrderStatus(intent) !in setOf("NEW", "PENDING", "WORKING", "ACCEPTED"))
            return false
        val confirmedAt = intent.optLong("last_reconciled_ms", 0L)
        if (confirmedAt <= 0L || confirmedAt > exchangeNowMs ||
            exchangeNowMs - confirmedAt > maximumReconciliationAgeMs
        ) return false
        val quantity = intent.optString("executed_qty").toBigDecimalOrNull() ?: return false
        val actual = intent.optString("actual_entry_executed_qty", "0").toBigDecimalOrNull()
            ?: return false
        if (quantity.signum() != 0 || actual.signum() != 0) return false
    }
    return true
}

/** Read-only validation: entry readiness needs a durable UTC-day risk baseline and provenance. */
internal fun futuresDailyRiskBaselineEstablished(baselineValue: String?, source: String?): Boolean {
    val baseline = baselineValue?.toDoubleOrNull()
    val label = source?.trim().orEmpty()
    return baseline != null && baseline.isFinite() && baseline > 0.0 &&
        label.isNotBlank() && !label.equals("UNKNOWN", ignoreCase = true) &&
        !label.equals("null", ignoreCase = true)
}

/** Missing provenance may be repaired only when the already-persisted baseline is valid. */
internal fun canRepairDailyRiskBaselineSource(
    baselineValue: String?,
    source: String?
): Boolean {
    val baseline = baselineValue?.toDoubleOrNull()
    val sourceMissing = source.isNullOrBlank() ||
        source.equals("UNKNOWN", ignoreCase = true) ||
        source.equals("null", ignoreCase = true)
    return sourceMissing && baseline != null && baseline.isFinite() && baseline > 0.0
}

// Rebuild a missing UTC daily equity baseline from the complete USD-M Futures
// income history. Transfers are neutral capital movements; trading income and
// unrealized PnL are removed from current equity to reconstruct the day's starting
// trading equity. A full 1000-row response is treated as possibly truncated.
private val FUTURES_CAPITAL_FLOW_TYPES = setOf(
    "TRANSFER", "INTERNAL_TRANSFER", "DEPOSIT", "WITHDRAW",
    "WELCOME_BONUS", "BONUS", "AUTO_EXCHANGE",
    "COIN_SWAP_DEPOSIT", "COIN_SWAP_WITHDRAW",
    "CROSS_COLLATERAL_TRANSFER", "PORTFOLIO_MARGIN_TRANSFER"
)

internal data class FuturesDailyIncomeSummary(
    val totalIncomeUsdt: Double,
    val tradingIncomeUsdt: Double,
    val capitalFlowUsdt: Double,
    val hasTradingActivity: Boolean
)

internal fun summarizeFuturesDailyIncome(
    incomeRows: JSONArray,
    maximumRows: Int = Int.MAX_VALUE
): FuturesDailyIncomeSummary? {
    if (maximumRows <= 0 || incomeRows.length() >= maximumRows) return null
    var total = 0.0
    var trading = 0.0
    var capitalFlow = 0.0
    var hasTradingActivity = false
    for (index in 0 until incomeRows.length()) {
        val row = incomeRows.optJSONObject(index) ?: return null
        val type = row.optString("incomeType").trim().uppercase(Locale.US)
        val amount = when (val raw = row.opt("income")) {
            is Number -> raw.toDouble()
            is String -> raw.trim().toDoubleOrNull()
            else -> null
        } ?: return null
        if (type.isBlank() || !amount.isFinite()) return null
        total += amount
        if (type in FUTURES_CAPITAL_FLOW_TYPES) {
            capitalFlow += amount
        } else {
            trading += amount
            hasTradingActivity = true
        }
        if (!total.isFinite() || !trading.isFinite() || !capitalFlow.isFinite()) return null
    }
    return FuturesDailyIncomeSummary(total, trading, capitalFlow, hasTradingActivity)
}

internal fun reconstructFuturesDailyRiskBaseline(
    currentEquityUsdt: Double,
    unrealizedPnlUsdt: Double?,
    incomeRows: JSONArray,
    maximumRows: Int = Int.MAX_VALUE
): Double? {
    if (!currentEquityUsdt.isFinite() || currentEquityUsdt <= 0.0 ||
        unrealizedPnlUsdt == null || !unrealizedPnlUsdt.isFinite()
    ) return null
    val summary = summarizeFuturesDailyIncome(incomeRows, maximumRows) ?: return null
    // Equity includes both trading results and capital movements. Remove all Futures
    // income-ledger movements plus current unrealized PnL to recover the day baseline.
    val baseline = currentEquityUsdt - summary.totalIncomeUsdt - unrealizedPnlUsdt
    return baseline.takeIf { it.isFinite() && it > 0.0 }
}

internal data class FuturesDailyBaselineDecision(
    val baselineEquityUsdt: Double,
    val source: String
)

/**
 * Never replace a missing daily baseline with current equity if the exchange reports
 * income rows or an open/unknown exposure. Capital transfers must be removed from
 * reconstructed starting equity even when there is no trading income today.
 */
internal fun selectFuturesDailyBaseline(
    currentEquityUsdt: Double,
    unrealizedPnlUsdt: Double?,
    incomeRows: JSONArray,
    hasOpenOrUnknownPositionOrPendingExecution: Boolean
): FuturesDailyBaselineDecision? {
    if (!currentEquityUsdt.isFinite() || currentEquityUsdt <= 0.0) return null
    // Existing risk policy uses opening wallet balance (equity excluding unrealized)
    // and counts current unrealized PnL in full. It is not a midnight mark-to-market
    // equity calculation. A complete income ledger permits wallet reconstruction
    // even with exposure; never substitute the current equity when evidence is absent.
    val summary = summarizeFuturesDailyIncome(incomeRows) ?: return null
    if (incomeRows.length() > 0) {
        val reconstructed = reconstructFuturesDailyRiskBaseline(
            currentEquityUsdt = currentEquityUsdt,
            unrealizedPnlUsdt = unrealizedPnlUsdt,
            incomeRows = incomeRows
        ) ?: return null
        return FuturesDailyBaselineDecision(
            baselineEquityUsdt = reconstructed,
            source = if (summary.hasTradingActivity) {
                "RECONSTRUCTED_FROM_FUTURES_INCOME"
            } else {
                "RECONSTRUCTED_FROM_CAPITAL_FLOW_LEDGER"
            }
        )
    }
    if (hasOpenOrUnknownPositionOrPendingExecution) return null
    return FuturesDailyBaselineDecision(currentEquityUsdt, "INITIAL_FLAT_SNAPSHOT")
}

internal data class ForcedH1EntryLevels(
    val triggerPrice: Double,
    val protectiveStop: Double
)

/** User-directed test entry levels, derived only from closed H1 structure. */
internal fun forcedH1EntryLevels(
    direction: String,
    highs: List<Double>,
    lows: List<Double>,
    tickSize: Double
): ForcedH1EntryLevels? {
    val side = direction.trim().uppercase(Locale.US)
    if (side != "LONG" && side != "SHORT") return null
    if (tickSize <= 0.0 || !tickSize.isFinite() ||
        highs.size < 5 || lows.size < 5 ||
        highs.takeLast(5).any { !it.isFinite() || it <= 0.0 } ||
        lows.takeLast(5).any { !it.isFinite() || it <= 0.0 }
    ) return null

    val breakoutHigh = highs.takeLast(3).maxOrNull() ?: return null
    val breakoutLow = lows.takeLast(3).minOrNull() ?: return null
    val structureHigh = highs.takeLast(5).maxOrNull() ?: return null
    val structureLow = lows.takeLast(5).minOrNull() ?: return null
    fun roundDown(value: Double): Double = floor(value / tickSize + 1e-12) * tickSize
    fun roundUp(value: Double): Double = ceil(value / tickSize - 1e-12) * tickSize

    val levels = if (side == "LONG") {
        ForcedH1EntryLevels(
            triggerPrice = roundUp(breakoutHigh + tickSize),
            protectiveStop = roundDown(structureLow - tickSize)
        )
    } else {
        ForcedH1EntryLevels(
            triggerPrice = roundDown(breakoutLow - tickSize),
            protectiveStop = roundUp(structureHigh + tickSize)
        )
    }
    if (!levels.triggerPrice.isFinite() || !levels.protectiveStop.isFinite() ||
        levels.triggerPrice <= 0.0 || levels.protectiveStop <= 0.0 ||
        (side == "LONG" && levels.protectiveStop >= levels.triggerPrice) ||
        (side == "SHORT" && levels.protectiveStop <= levels.triggerPrice)
    ) return null
    return levels
}

/** Resolve only explicit strategy signal types; unknown types must never default to LONG. */
internal fun isCampaignAddOnSignalForDirection(signalType: String, positionSignalType: String): Boolean {
    val signal = signalType.trim().uppercase(Locale.US)
    val position = positionSignalType.trim().uppercase(Locale.US)
    val signalIsShort = signal.startsWith("SHORT_")
    val positionIsShort = position.startsWith("SHORT_")
    val family = if (signalIsShort) signal.removePrefix("SHORT_") else signal
    // Unknown position direction must not inherit the LONG default.
    if (position.isBlank() || (!positionIsShort && position !in setOf("REVERSAL", "SUPER_AO", "FRACTAL") && !position.startsWith("LONG_"))) {
        return false
    }
    return signalIsShort == positionIsShort && family in setOf("SUPER_AO", "FRACTAL")
}

/** Resolve only explicit strategy signal types; unknown types must never default to LONG. */
internal fun campaignSignalDirection(signalType: String): String? {
    val type = signalType.trim().uppercase(Locale.US)
    val family=type.removePrefix("SHORT_").removePrefix("LONG_")
    if(type in setOf("LONG_BREAKOUT","SHORT_BREAKOUT")) return if(type.startsWith("SHORT_")) "SHORT" else "LONG"
    if(family !in setOf("REVERSAL","SUPER_AO","FRACTAL","AO_SAUCER","AO_ZERO_LINE","AO_TWIN_PEAKS",
        "AC_SIGNAL","ZONE_ADD_ON","BALANCE_LINE","COURSE_HUMP","COURSE_THUMB","COURSE_SQUAT")) return null
    return if(type.startsWith("SHORT_")) "SHORT" else "LONG"
}

/** 0 means the direction is vetoed, 1 is an allowed reversal, 2 is aligned H4 context. */
internal fun directionalSignalContextRank(
    signalType: String,
    d1Bull: Boolean,
    d1Bear: Boolean,
    h4Bull: Boolean,
    h4Bear: Boolean
): Int {
    val type = signalType.trim().uppercase(Locale.US)
    val direction = campaignSignalDirection(type) ?: return 0
    val isLong = direction == "LONG"
    val isShort = direction == "SHORT"
    val isReversal = type == "REVERSAL" || type.endsWith("_REVERSAL")
    // TC2 ch9: WM1 is explicitly counter-trend; D1 is not its validity test.
    if (isReversal) return 1
    if (isLong && d1Bear || isShort && d1Bull) return 0
    val h4Aligned = if (isLong) h4Bull else h4Bear
    return when {
        h4Aligned -> 2
        isReversal -> 1
        else -> 0
    }
}


/** Rebuild the in-memory circuit breaker from the durable UTC baseline after process restart. */
internal fun observeFuturesEquityFromPersistedBaseline(
    breaker: EquityCircuitBreaker,
    dailyBaseline: Double,
    equity: Double,
    nowMs: Long
): EquityCircuitBreaker.Snapshot {
    breaker.observe(dailyBaseline, nowMs)
    return breaker.observe(equity, nowMs)
}

internal fun closedCandleFingerprint(candles: List<CandleN>): String {
    val digest = java.security.MessageDigest.getInstance("SHA-256")
    val bytes = java.nio.ByteBuffer.allocate(48)
    for (candle in candles) {
        bytes.clear()
        bytes.putLong(candle.t)
        bytes.putLong(candle.o.toBits())
        bytes.putLong(candle.h.toBits())
        bytes.putLong(candle.l.toBits())
        bytes.putLong(candle.c.toBits())
        bytes.putLong(candle.v.toBits())
        digest.update(bytes.array())
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

internal data class CandleN(
    val t: Long,
    val o: Double,
    val h: Double,
    val l: Double,
    val c: Double,
    val v: Double,
    val exchangeClosed: Boolean = true // REST/history defaults; WS must provide k.x
)

internal fun validNativeCandle(c:CandleN):Boolean = c.t>=0 &&
    listOf(c.o,c.h,c.l,c.c,c.v).all { it.isFinite() } && minOf(c.o,c.l,c.c)>0 &&
    c.h>=maxOf(c.o,c.l,c.c) && c.l<=minOf(c.o,c.c) && c.v>=0

internal fun upsertNativeCandleObservation(candles:MutableList<CandleN>,incoming:CandleN):Boolean {
    if (!validNativeCandle(incoming)) return false
    val existing=candles.indexOfLast { it.t==incoming.t }
    if (existing>=0) {
        if (candles[existing].exchangeClosed && !incoming.exchangeClosed) return false
        candles[existing]=incoming
    } else {
        val after=candles.indexOfFirst { it.t>incoming.t }
        if (after<0) candles.add(incoming) else candles.add(after,incoming)
    }
    while (candles.size>600) candles.removeAt(0)
    return true
}

internal fun closedNativeStrategyCandles(candles:List<CandleN>,clockClosed:(CandleN)->Boolean):List<CandleN> =
    candles.filter { it.exchangeClosed && clockClosed(it) }

private data class WaveInfo(
    val position: Int,
    val phase: String,
    val confidence: Double,
    val exhaustionRisk: Double,
    val direction: String,
    val path: String,
    val alligatorBullish: Boolean,
    val alligatorBearish: Boolean,
    val aoPositive: Boolean,
    val aoBearishDivergence: Boolean = false,
    val aoBullishDivergence: Boolean = false,
    val currentLegPct: Double,
    val entryFrame: String = "",
    val entryWave: Int = 0,
    val parentFrame: String = "",
    val parentWave: Int = 0,
    val entryConfidence: Double = 0.0,
    val nestedW3ParentW5: Boolean = false,
    val countertrendCorrectionImpulse: Boolean = false
)

private data class PositionState(
    val symbol: String,
    var qty: Double,
    var entry: Double,
    var stop: Double,
    var take: Double,
    var riskPct: Double,
    var ocoListClientId: String = "",
    var ocoListId: String = "",
    var entryOrderId: String = "",
    var entryClientOrderId: String = "",
    var openedAt: Long = 0L,
    var campaignId: String = "",
    var signalId: String = "",
    var signalType: String = "",
    var campaignState: String = "OPEN_INITIAL",
    var stopSource: String = "INITIAL_SIGNAL",
    var additions: Int = 0,
    var protectiveOrderId: String = ""
)

private data class PendingEntry(
    val symbol: String,
    val clientOrderId: String,
    val notional: Double,
    val stopDistance: Double,
    val triggerPrice: Double = 0.0,
    val protectivePrice: Double = 0.0,
    val riskReservedPct: Double = 0.0,
    val capitalReservedQuote: Double = 0.0,
    val campaignId: String = "",
    val signalId: String = "",
    val signalType: String = "REVERSAL"
)

private data class ExecutionResult(
    val symbol: String,
    val success: Boolean,
    val error: String? = null
)

private data class SymbolRules(
    val step: Double,
    val tick: Double,
    val decimals: Int,
    val minQty: Double,
    val maxQty: Double,
    val marketStep: Double,
    val marketMinQty: Double,
    val marketMaxQty: Double,
    val minPrice: Double,
    val maxPrice: Double,
    val minNotional: Double,
    val maxNotional: Double,
    val quoteOrderQtyMarketAllowed: Boolean,
    val ocoAllowed: Boolean,
    val percentUp: Double,
    val percentDown: Double,
    val bidPercentUp: Double,
    val bidPercentDown: Double,
    val askPercentUp: Double,
    val askPercentDown: Double,
    val avgPriceMins: Int,
    val maxNumOrders: Int,
    val maxNumAlgoOrders: Int,
    val maxNumOrderLists: Int,
    val maxPosition: Double
)

private data class TradeFlowSample(
    val timeMs: Long,
    val quoteVolume: Double,
    val aggressiveBuy: Boolean
)

/**
 * SHORT TC2 signals mirror LONG geometry. Older WM3 signals contain an
 * empty setup context; blindly calling JSONObject("") crashed ALL ten H1
 * scanner workers whenever a confirmed SHORT fractal was discovered.
 *
 * A documented legacy WM3 omission may be represented explicitly, whereas
 * absent WM1/WM2 evidence or malformed nonempty JSON must remain fail-closed.
 */
internal fun reflectedTc2SetupContext(
    signalType: String,
    originalContext: String,
    reflection: Double
): String {
    require(reflection.isFinite() && reflection > 0.0) { "TC2_SHORT_REFLECTION_INVALID" }
    val context = if (originalContext.isBlank()) {
        check(signalType == "FRACTAL") { "TC2_SOURCE_CONTEXT_MISSING:$signalType" }
        JSONObject().put("wise_man", "WM3")
            .put("legacy_source_context_missing", true)
    } else {
        JSONObject(originalContext)
    }
    context.optJSONObject("angulation")?.let { proof ->
        for (key in listOf("price_slope", "jaw_slope", "teeth_slope",
            "departure_price_slope","departure_jaw_slope","departure_teeth_slope")) {
            if (!proof.isNull(key) && proof.has(key)) proof.put(key, -proof.getDouble(key))
        }
        if(proof.has("price_edge")) proof.put("price_edge","LOW")
    }
    // SHORT uses a reflected price/AO sequence. Convert BOTH colour and
    // its diagnostic reason back into actual exchange-candle coordinates.
    // TC2 PDF125 EXPECTS, rather than requires, green on bearish WM1.
    if (signalType=="REVERSAL") {
        if (context.has("wm1_ao_color")) {
            val color=context.optString("wm1_ao_color")
            context.put("wm1_ao_color",when(color) {
                "RED" -> "GREEN"; "GREEN" -> "RED"; else -> color
            })
        }
        if (context.has("wm1_ao_context_status")) {
            val status=context.optString("wm1_ao_context_status")
            context.put("wm1_ao_context_status",when(status) {
                "WM1_AO_NOT_RED" -> "WM1_AO_NOT_GREEN"
                "WM1_AO_NOT_GREEN" -> "WM1_AO_NOT_RED"
                else -> status
            })
        }
    }
    if (context.has("risk_stop_at_price") && !context.isNull("risk_stop_at_price")) {
        val originalStop = context.getDouble("risk_stop_at_price")
        require(originalStop.isFinite()) { "TC2_SHORT_CONTEXT_STOP_INVALID" }
        context.put("risk_stop_at_price", reflection - originalStop)
    }
    return context.toString()
}

private data class CampaignSignalN(
    val signalId: String,
    val type: String,
    val role: String,
    val signalBarTimeMs: Long,
    val triggerPrice: Double,
    val protectivePrice: Double,
    val teethAtDetection: Double,
    val invalidationPrice: Double,
    val reason: String,
    val strategyProfile:String=williamsTc2Profile,
    val executionSemantics:String="STOP_ENTRY",
    val setupContext:String="",
    val formationAtMs:Long=signalBarTimeMs
)

private data class BaseAnalysis(
    val symbol: String,
    val candles: List<CandleN>,
    val score: Double,
    val signal: Boolean,
    val htfCandidate: Boolean,
    val wave: WaveInfo,
    val atrPct: Double,
    val riskPct: Double,
    val riskReward: Double,
    val spreadPct: Double,
    val breakoutDistancePct: Double,
    val obi: Double? = null,
    val tradeFlowImbalance: Double? = null,
    val reason: String,
    val campaignSignals: List<CampaignSignalN> = emptyList(),
    val campaignReady: Boolean = false,
    val waveHierarchy: WilliamsWaveHierarchy? = null
)

/**
 * Retain only the small fields read by CockpitDiagnosticScreen after ZIP export.
 * Never copy or stringify signal_decision_history, settings, strategy journals,
 * or observer archive here. The complete evidence remains in the exported ZIP.
 */
internal fun williamsDiagnosticUiSnapshot(report: JSONObject): JSONObject {
    val runtime = report.optJSONObject("status")?.optJSONObject("android_runtime")
    return JSONObject()
        .put("created_at_ms", report.optLong("created_at_ms"))
        .put("status", JSONObject().put("android_runtime", runtime ?: JSONObject()))
        .put("unified_strategy_evidence", report.optJSONObject("unified_strategy_evidence") ?: JSONObject())
        .put("tests", report.optJSONArray("tests") ?: JSONArray())
        .put("diagnostic_triage", report.optJSONObject("diagnostic_triage") ?: JSONObject())
        // 22 compact core summaries; never attach their underlying full
        // market timelines, decision histories or order payloads to Compose.
        .put("diagnostic_chain_audit", report.optJSONObject("diagnostic_chain_audit") ?: JSONObject())
        .put("diagnostic_chain_comparison", report.optJSONObject("diagnostic_chain_comparison") ?: JSONObject())
        .put("futures_fill_stop_timing", report.optJSONObject("futures_fill_stop_timing") ?: JSONObject())
        .put("tc2_recent_exit_forensics", report.optJSONObject("tc2_recent_exit_forensics") ?: JSONObject())
        .put("tc2_book_exit_hierarchy", report.optJSONObject("tc2_book_exit_hierarchy") ?: JSONObject())
        .put("four_book_full_chapter_coverage", report.optJSONObject("four_book_full_chapter_coverage") ?: JSONObject())
        .put("book_causal_understanding", report.optJSONObject("book_causal_understanding") ?: JSONObject())
        .put("signed_position_stop_join", report.optJSONObject("signed_position_stop_join") ?: JSONObject())
        .put("runtime_resource_diagnostics", report.optJSONObject("runtime_resource_diagnostics") ?: JSONObject())
        .put("diagnostic_comparison", report.optJSONObject("diagnostic_comparison") ?: JSONObject())
        .put("diagnostic_summary", report.optJSONObject("diagnostic_summary") ?: JSONObject())
        .put("event_timeline", report.optJSONArray("event_timeline") ?: JSONArray())
        .put("execution_gate", report.optJSONObject("execution_gate") ?: JSONObject())
}

private class StandaloneServer(private val context: Context) {
    // in-process Futures Runtime API; no remote execution dependency; no loopback listener.
    private val prefs = EncryptedSharedPreferences.create(
        context,
        "williams_native_secure",
        MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build(),
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
    )

    private val executionStore = FuturesExecutionStore(context).also {
        it.migrateLegacyState(
            prefs,
            listOf(
                "futures_campaign_intents_v2",
                "positions_json",
                "pending_entries_json",
                "futures_daily_loss_pct",
                "futures_daily_pnl_usdt",
                "reconcile_required",
                "kill_latched"
            ) + prefs.all.keys.filter { it.startsWith("futures_day_start_equity_") }
        )
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false)
        .pingInterval(30, TimeUnit.SECONDS)
        .build()

    private val historyStore = MarketHistoryStore(context)
    private val auditStore = TradingAuditStore(context)
    private val stateMachine = TradingStateMachine(
        onTransition = { from, to, reason ->
            auditStore.recordState(from, to, reason)
        }
    )

    @Volatile private var engine: NativeEngine? = null

    fun backgroundSnapshot():BackgroundRuntimeSnapshot = engine?.backgroundSnapshot() ?: BackgroundRuntimeSnapshot(
        autoRunRequested=runCatching { prefs.getBoolean("auto_run",false) }.getOrDefault(false))

    fun stop(): Boolean = engine?.stop()?.optBoolean("stopped", false) ?: true

    fun requestStalledWorkerRecovery(): String =
        engine?.requestStalledWorkerRecovery() ?: "NO_NATIVE_ENGINE"

    fun autostart() {
        if (
            prefs.getBoolean("auto_run", false)
        ) {
            e().start()
        }
    }

    fun configureCredentials(apiKey: String, apiSecret: String): JSONObject =
        e().configure(apiKey, apiSecret)

    fun clearCredentials(): JSONObject = e().clear()

    fun status(fast: Boolean = false): JSONObject = e().status(fast = fast)

    fun diagnosticsReport(): JSONObject = e().diagnostics()

    fun cockpitSnapshot(
        includeDecisionTraces: Boolean,
        selectedSymbol: String?,
        includeTradeHistory: Boolean = true
    ): JSONObject =
        e().cockpit(includeDecisionTraces = includeDecisionTraces,
            selectedSymbol = selectedSymbol, includeTradeHistory = includeTradeHistory)

    /** Explicitly incomplete, bounded response for the legacy String transport. */
    fun briefDiagnostics(): JSONObject {
        // Only state+execution_enabled are used below; do not build 15 per-symbol
        // decision traces and parse the complete signed intent journal.
        val snapshot = e().status(fast = true, includeDecisionTraces = false)
        return JSONObject()
            .put("schema", "WILLIAMS_DIAGNOSTICS_STRING_API_V1")
            .put("full_report", false)
            .put("created_at_ms", System.currentTimeMillis())
            .put("message", "Полная диагностика доступна через экран приложения и экспорт ZIP")
            .put("status", JSONObject()
                .put("state", snapshot.optString("state"))
                .put("execution_enabled", snapshot.optBoolean("execution_enabled")))
    }

    fun startTrading() {
        e().start()
    }

    fun stopTrading() {
        e().stop()
    }

    @Synchronized
    private fun e(): NativeEngine {
        if (engine == null) {
            engine = NativeEngine(context, prefs, client, executionStore)
        }
        return engine!!
    }

    fun dispatch(method: String, target: String, body: String): String =
        route(method, target, body)

    private fun route(
        method: String,
        target: String,
        body: String
    ): String {
        val queryIndex = target.indexOf('?')
        val path = if (queryIndex < 0) {
            target
        } else {
            target.substring(0, queryIndex)
        }

        val params = if (queryIndex < 0) {
            emptyMap()
        } else {
            target
                .substring(queryIndex + 1)
                .split("&")
                .filter { it.contains("=") }
                .associate {
                    val item = it.split("=", limit = 2)
                    URLDecoder.decode(item[0], "UTF-8") to
                        URLDecoder.decode(item[1], "UTF-8")
                }
        }

        val x = e()

        return when {
            method == "GET" && path == "/api/v1/health" ->
                x.health().toString()

            // Fast status is for credentials/UI acknowledgement; it must not
            // round-trip the separate 15-symbol decision history as a String.
            method == "GET" && path == "/api/v1/status" -> {
                val fast = params["fast"].equals("true", true)
                x.status(fast = fast, includeDecisionTraces = !fast).toString()
            }

            // An operator reopening a STOPPED application requests read-only
            // SQLite candle delta catch-up. This route cannot start trading.
            method == "POST" && path == "/api/v1/history/foreground-catchup" ->
                x.requestForegroundReadOnlyHistoryCatchup().toString()

            method == "GET" && path == "/api/v1/market/indicators" ->
                x.indicators(params["symbol"], params["interval"]).toString()

            method == "GET" && path == "/api/v1/market/quote" ->
                x.marketQuote(params["symbol"]).toString()

            method == "GET" && path == "/api/v1/market/klines" ->
                x.klines(
                    requestedSymbol = params["symbol"],
                    requestedInterval = params["interval"],
                    requestedEndTime = params["until"]?.toLongOrNull(),
                    requestedBars = params["bars"]?.toIntOrNull() ?: 120
                ).toString()

            method == "GET" && path == "/api/v1/market/tickers" ->
                x.marketTickers().toString()

            method == "GET" && path == "/api/v1/scanner" ->
                x.scanner(
                    refresh = params["refresh"].equals("true", true)
                ).toString()

            // A screen REFRESH previously serialized multi-megabyte 15-pair
            // decision traces just to DISCARD the response before a compact
            // cockpit snapshot. Same read-only trigger, bounded ACK instead.
            method == "POST" && path == "/api/v1/scanner/refresh" ->
                x.requestScanCompact().toString()

            method == "GET" && path == "/api/v1/portfolio" ->
                x.portfolio().toString()

            method == "GET" && path == "/api/v1/trades" ->
                x.trades().toString()

            method == "GET" && path == "/api/v1/trade-stats" ->
                x.tradeStats().toString()

            method == "GET" && path == "/api/v1/logs" ->
                x.logs().toString()

            method == "GET" && path == "/api/v1/settings" ->
                x.settings().toString()

            // Legacy String transport must never serialize the full 15-symbol trace.
            // An actual OutOfMemoryError was observed at this route.
            method == "GET" && path == "/api/v1/cockpit" ->
                x.cockpit(includeDecisionTraces = false).toString()

            method == "POST" && path == "/api/v1/ui/event" ->
                x.uiEvent(JSONObject(body)).toString()

            method == "POST" && path == "/api/v1/control/block" ->
                x.blockNewEntries().toString()

            method == "POST" && path == "/api/v1/control/shutdown" ->
                x.stop().toString()

            // Only the in-process JSONObject API supports the full ZIP report.
            // Returning a 26+ MB String on this legacy string API caused a
            // confirmed Android OutOfMemoryError. Do not re-enable it.
            method == "GET" && path == "/api/v1/diagnostics" ->
                briefDiagnostics().toString()

            method == "POST" && path == "/api/v1/config/binance" ->
                x.configure(JSONObject(body)).toString()

            method == "POST" && path == "/api/v1/config/futures-leverage" ->
                x.configureFuturesLeverage(JSONObject(body)).toString()

            method == "DELETE" && path == "/api/v1/config/binance" ->
                x.clear().toString()

            method == "POST" && path == "/api/v1/control/start" ->
                x.start().toString()

            method == "POST" && path == "/api/v1/control/stop" ->
                x.stopNewEntries().toString()

            method == "POST" && path == "/api/v1/control/pause" ->
                x.pause().toString()

            method == "POST" && path == "/api/v1/control/resume" ->
                x.resume().toString()

            // Legacy endpoint remains recognisable to old installed UIs,
            // but NEVER dispatches a trading mutation. Do not silently
            // substitute an automatic order or weaken the execution gate.
            method == "POST" && path in setOf(
                "/api/v1/control/testnet-force-mode",
                "/api/v1/control/testnet-force-entry"
            ) -> JSONObject().put("accepted", false).put("enabled", false)
                .put("error", "OPERATOR_FORCED_TRADING_REMOVED")
                .put("message", "Ручные принудительные входы удалены. Обычные входы только по подтверждённым правилам Вильямса.")
                .toString()

            method == "POST" &&
                path == "/api/v1/control/recover" ->
                x.recover().toString()

            method == "POST" &&
                path == "/api/v1/control/kill" ->
                x.kill().toString()

            method == "POST" &&
                path == "/api/v1/control/kill/reset" ->
                x.resetKillSwitch().toString()

            method == "GET" &&
                path == "/api/v1/history/status" ->
                x.historyStatus().toString()

            method == "POST" &&
                path == "/api/v1/control/self-heal" ->
                x.selfHeal().toString()

            method == "POST" &&
                path == "/api/v1/control/sell" ->
                x.sell(
                    params["symbol"]
                        ?: error("symbol is required")
                ).toString()

            method == "POST" && path == "/api/v1/control/positions/supervise" ->
                x.approveExistingPositionSupervision(JSONObject(body)).toString()

            else ->
                JSONObject().put("error", "Not found").toString()
        }
    }
}

private class NativeEngine(
    private val context: Context,
    private val prefs: android.content.SharedPreferences,
    private val http: OkHttpClient,
    private val executionStore: FuturesExecutionStore
) {
    private val baseUrl = "https://demo-fapi.binance.com"
    // The diagnostic 12 archive records repeated "sent ping but didn't
    // receive pong within 30000ms" while Binance's actual market stream
    // was needed for trading. Use payload freshness + bounded reconnect
    // for PUBLIC market streams instead of the client's active 30s PING.
    // Keep the existing 30s PING on the private USER stream and REST client;
    // fresh public market and bookTicker data remain mandatory to enter.
    private val publicMarketWebSocketClient = http.newBuilder()
        .pingInterval(0, TimeUnit.SECONDS).build()
    // All REST transport in this Android runtime is anchored to USD-M Futures Testnet.
    // Spot-shaped signed routes are rejected; legacy public reads are translated only
    // to their Futures market-data equivalents by getBody().
    // One governor is shared by public market reads, signed account/order REST,
    // and diagnostics so all Futures requests respect the same IP rate bucket.
    private val rateGuard = BinanceRateGuard()
    private val futuresMarketData = BinanceUsdMFuturesMarketData(http, rateGuard)
    // Runtime execution is routed through the local USD-M Futures adapter/coordinator below.
    // Legacy signed transport was removed; account/order mutations use the Futures adapter/coordinator.
    private val futuresExecutionAdapterReady = true
    @Volatile private var futuresLeverageSettings = prefs.getString("futures_leverage_settings_v1", null)?.let {
        FuturesLeverageSettings.fromJson(JSONObject(it))
    } ?: FuturesLeverageSettings()
    // Futures is 24/7 by operator contract. Legacy saved windows cannot
    // silently block admission or cancel an otherwise valid pending entry.
    private val entryTimePolicy=WilliamsEntryTimePolicy()
    @Volatile private var williamsProfile=williamsRestoredExecutionSelection(
        prefs.getString("williams_strategy_profile_v1",null),prefs.getString("williams_execution_policy_v2",null))
    @Volatile private var futuresExchangeInfoCache: Pair<Long, JSONObject>? = null
    private val futuresCampaignCoordinator by lazy {
        NativeFuturesCampaignCoordinator(executionStore) {
            BinanceUsdMFuturesTestnetAdapter(key(), secret(), http, rateGuard,
                beforeExposureMutation = {
                    executionDoorBlocker(running, paused, reconcileRequired, killLatched)?.let { error(it) }
                    check(RuntimeServiceState.active) { "Runtime service is not active before Futures exposure mutation" }
                    check(privateEventInboxReadyForExposure()) {
                        "PRIVATE_FUTURES_EVENT_INBOX_NOT_DRAINED_OR_VERIFIED"
                    }
                },
                beforeExposureTransport = {
                    executionDoorBlocker(running, paused, reconcileRequired, killLatched)?.let { error(it) }
                    check(privateEventInboxReadyForExposure()) {
                        "PRIVATE_FUTURES_EVENT_INBOX_NOT_DRAINED_OR_VERIFIED"
                    }
                    futuresExposureTransportBlocker(
                        RuntimeServiceState.active, RuntimeServiceState.monitorHeartbeatStale,
                        userStreamConnected, userStreamSyncRequired,
                        lastRestReconcileMs, System.currentTimeMillis()
                    )?.let { error(it) }
                })
        }.also { coordinator ->
            coordinator.requireM15FractalForAutomatedEntries = false
            coordinator.m15EntryVerifier = null
            coordinator.requireBookH1ProofForAutomatedEntries = true
            coordinator.bookH1EntryVerifier = { plan -> verifyBookH1PlanBeforeSubmit(plan) }
            coordinator.requireTc2SourceReceipt = true
            coordinator.tc2SourceReceiptVerifier = { plan ->
                verifyBookH1PlanBeforeSubmit(plan) ?: error("TC2_CANONICAL_ADMISSION:RECEIPT_REQUIRED")
            }
            coordinator.bookNtdExitVerifier = { owner,reason -> verifyNtdExitBeforeSubmit(owner,reason) }
            coordinator.bookCourseTrimVerifier = { owner,quantity -> verifyCourseTrimBeforeSubmit(owner,quantity) }
            coordinator.bookCourseExitVerifier = { owner,reason -> verifyCourseExitBeforeSubmit(owner,reason) }
            coordinator.setEditionSelectionProvider { williamsProfile }
            coordinator.setEntryTimePolicyProvider { entryTimePolicy }
            coordinator.setEntryPassportAuditSink { event -> auditStore.recordEntryPassportEvent(event) }
            coordinator.setObservationSink { snapshot ->
                auditStore.recordCampaignSnapshot(snapshot)
                runCatching { WilliamsSignalJournal(executionStore).orders(snapshot,System.currentTimeMillis()) }
            }
            coordinator.setStructuralStopRecoveryProvider { symbol, direction, mark, quantity, entry ->
                recoverMissingStructuralStop(symbol, direction, mark, quantity, entry)
            }
        }
    }
    private val historyStore = MarketHistoryStore(context)
    private val auditStore = TradingAuditStore(context)
    // Research-only history, strictly separate from exchange intent storage.
    private val observerPaperArchive = WilliamsObserverPaperArchive(context)
    private val executionAccumulator = ExecutionAccumulator()
    private val stateMachine = TradingStateMachine(
        onTransition = { from, to, reason ->
            auditStore.recordState(from, to, reason)
        }
    )
    private val tradingEventLoop = TradingEventLoop()
    // Only one actor drain is queued; the SQLite inbox, not an unbounded RAM queue, owns events.
    private val privateEventDrainScheduled = AtomicBoolean(false)
    private val privateEventReceiveGeneration = AtomicLong(0L)
    // Monitoring-worker monotonic timestamp; bounded retry for a durable
    // inbox whose wake-up was rejected by the finite financial actor queue.
    private var lastDurableInboxDrainRetryElapsedMs = 0L
    private val executionGate = ExecutionGate()
    private val executionExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "williams-execution-io").apply { isDaemon = true }
    }
    
    private val primarySymbol = "BTCUSDT"
    private val interval = "1h"

    // This on-device USD-M Futures Runtime scans the approved fifteen-contract universe.
    // The remote backend is optional and is not in the order-execution path.
    // Chart, execution adapter, and scanner share the same approved universe.
    private val coreSymbols = APPROVED_FUTURES_SYMBOLS
    private val analysisFrames = listOf("1m", "3m", "5m", "15m", "30m", "1h", "2h", "4h", "6h", "8h", "12h", "1d", "3d", "1w", "1M")
    // Startup only needs the frames that directly participate in execution.
    // The complete 15-TF matrix is analysis metadata, not a startup blocker.
    // Prime H1 for all approved symbols before optional context/chart frames.
    // Missing H4/D1/H6/M15 never turns off read-only H1 market analysis.
    private val startupFrames = listOf("1h", "4h", "1d", "6h", "15m", "5m")
    // Prioritize analysis horizons. Full exchange history of minute-by-minute
    // bars for fifteen pairs can consume gigabytes and is NOT safe to force on mobile.
    // 1m/3m/5m remain persisted on demand as bounded chart/monitoring history.
    private val durableBackfillFrames = listOf(
        "1h", "4h", "6h", "1d", "1w", "1M",
        "15m", "5m", "30m", "2h", "8h", "12h", "3d"
    )
    // The H1 decision engine needs the full 150-candle working set. Higher-timeframe
    // context has explicit lower minimums in the entry contract; requiring 150 D1
    // candles during startup can deadlock scanning on a fresh Futures Demo market.
    private val startupHistoryLimit = WILLIAMS_ALLIGATOR_WARMUP_BARS
    private val minStartupHistoryCandles = 150

    private fun startupHistoryLimit(frame: String): Int =
        startupHistoryPolicy(frame, startupHistoryLimit, minStartupHistoryCandles).requestedCount

    private fun minStartupHistoryCandles(frame: String): Int =
        startupHistoryPolicy(frame, startupHistoryLimit, minStartupHistoryCandles).minimumCount
    private val maxScanSymbols = coreSymbols.size
    private val waveTopN = 5
    // The 256 MiB Java heap exhausted during a ten-symbol parallel wave scan.
    // Bound both concurrency and stale queued completions; keep all symbols
    // and the existing 60s time/TC2 decision policies unchanged.
    private val scanParallelism = scannerAnalysisParallelism(
        Runtime.getRuntime().maxMemory(),maxScanSymbols)
    private val scanExecutor = java.util.concurrent.ThreadPoolExecutor(
        scanParallelism,scanParallelism,0L,TimeUnit.MILLISECONDS,
        java.util.concurrent.ArrayBlockingQueue<Runnable>(maxScanSymbols*2),
        java.util.concurrent.ThreadPoolExecutor.AbortPolicy()
    )
    // Research HTTP/SQLite/wave analysis must NEVER delay a signed reduce-only
    // exit or exchange STOP management on the position-management thread.
    // A stock single-thread executor has an UNBOUNDED queue. A backlog of
    // high-frame history/3-frame wave research on 10 pairs must never grow
    // unchecked in Android RAM or starve the real STOP/exit engine.
    private val tc2ExitResearchExecutor = java.util.concurrent.ThreadPoolExecutor(
        1,1,0L,java.util.concurrent.TimeUnit.MILLISECONDS,
        java.util.concurrent.ArrayBlockingQueue<Runnable>(16),
        java.util.concurrent.ThreadFactory { runnable ->
            Thread(runnable, "williams-tc2-exit-research").apply { isDaemon = true }
        },
        java.util.concurrent.ThreadPoolExecutor.AbortPolicy()
    )
    private val tc2ExitResearchEnqueued =
        java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    // Scheduled scanner shadow history is noncritical and independently bounded;
    // it must not crowd out the existing TC2 open-position exit observer queue.
    private val scannerShadowResearchExecutor = java.util.concurrent.ThreadPoolExecutor(
        1, 1, 0L, TimeUnit.MILLISECONDS,
        java.util.concurrent.ArrayBlockingQueue<Runnable>(maxScanSymbols),
        java.util.concurrent.ThreadFactory { task ->
            Thread(task, "williams-scanner-shadow").apply { isDaemon = true }
        },
        java.util.concurrent.ThreadPoolExecutor.AbortPolicy()
    )
    private val historyBackfillExecutor = java.util.concurrent.ThreadPoolExecutor(
        6,6,0L,TimeUnit.MILLISECONDS,java.util.concurrent.ArrayBlockingQueue<Runnable>(90),
        java.util.concurrent.ThreadFactory { runnable ->
            Thread(runnable,"williams-history-backfill").apply { isDaemon=true; priority=Thread.NORM_PRIORITY-1 }
        },java.util.concurrent.ThreadPoolExecutor.AbortPolicy()
    )
    // Market WebSocket callbacks must stay lightweight. Indicator/Williams
    // calculations are deliberately moved off the OkHttp WebSocket callback
    // thread so a burst of kline events cannot delay depth/aggTrade handling.
    private val indicatorExecutor = Executors.newFixedThreadPool(2)
    // One pending indicator rebuild per 15-symbol/15-frame key, not one
    // multikilobyte closure per incoming WebSocket kline update. Closed-bar
    // SQLite persistence below is deliberately NOT coalesced or dropped.
    private val indicatorGeneration = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val indicatorRebuildPending = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val candleCache = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, List<CandleN>>>()
    private val liveCandleCache = java.util.concurrent.ConcurrentHashMap<String, MutableList<CandleN>>()
    private val indicatorSnapshots = java.util.concurrent.ConcurrentHashMap<String, JSONObject>()
    // Keep last trade distinct from bid/ask midpoint: the chart LIVE line should
    // follow the traded price first, then the live Futures bookTicker, then REST.
    private val lastTradePrices = java.util.concurrent.ConcurrentHashMap<String, Double>()
    private val lastTradeUpdatedAtMs = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val livePrices = java.util.concurrent.ConcurrentHashMap<String, Double>()
    private val livePriceUpdatedAtMs = java.util.concurrent.ConcurrentHashMap<String, Long>()
    // Chart fallback is rate-limited per symbol when the live Futures public streams are stale.
    private val chartRestQuoteCache = java.util.concurrent.ConcurrentHashMap<String, Pair<Double, Long>>()
    private val tradeFlow = java.util.concurrent.ConcurrentHashMap<String, ArrayDeque<TradeFlowSample>>()
    private val lastUserEventTimeByType = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private var marketSocket: WebSocket? = null
    private var publicSocket: WebSocket? = null
    private val orderBookCache = OrderBookCache()
    // One depth snapshot fetch per symbol at a time. A burst of invalid
    // delta update IDs must not spawn unlimited HTTP threads on Android.
    private val depthResyncInFlight = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    @Volatile private var marketSocketConnected = false
    @Volatile private var marketSocketLastEventMs = 0L
    @Volatile private var marketSocketStartedMs = 0L
    @Volatile private var marketReconnectRequested = false
    @Volatile private var publicSocketConnected = false
    @Volatile private var publicSocketLastEventMs = 0L
    @Volatile private var publicSocketStartedMs = 0L
    @Volatile private var publicReconnectRequested = false
    @Volatile private var deepHistoryBackfillRunning = false
    @Volatile private var deepHistoryPairsComplete = 0
    @Volatile private var deepHistoryLastError: String? = null
    @Volatile private var deepHistoryStorageLow = false
    @Volatile private var deepHistoryLastStartMs = 0L
    @Volatile private var historyWarmupRunning = false
    @Volatile private var historyReady = false // All approved H1 decision sets ready.
    @Volatile private var readOnlyH1Ready = false // At least one valid H1 working set.
    @Volatile private var h1HistoryReadyCount = 0
    @Volatile private var optionalContextHistoryReady = false
    @Volatile private var historyWarmupLastStartedMs = 0L
    private val historyWarmupRetryIntervalMs = 60_000L
    @Volatile private var scannerMarketMetadataWarning:String? = null
    private val activeHistoryTasks = java.util.concurrent.ConcurrentHashMap.newKeySet<java.util.concurrent.Future<Boolean>>()
    @Volatile private var historyState = "IDLE"
    @Volatile private var historyLastError: String? = null

    private val scanCacheTtlMs = 12_000L
    private val scanUniverseCacheTtlMs = 15_000L
    @Volatile private var cachedScanUniverse: Triple<List<String>, Map<String, Double>, Map<String, Double>>? = null
    @Volatile private var scanUniverseCacheAtMs = 0L
    private val dailyRiskCheckLock = Any()
    private val waveHierarchyCache = java.util.concurrent.ConcurrentHashMap<String, WilliamsWaveHierarchy>()
    // Best-effort finer candles are fetched only to improve local wave context,
    // never on the scan/Execution Door thread.
    private val adaptiveWaveContextCache =
        java.util.concurrent.ConcurrentHashMap<String, Pair<Long, JSONObject>>()
    // One rate-limited research download queue. Never occupy scanner warmup
    // or existing-position reconciliation executors with deep child history.
    private val adaptiveWaveFetchExecutor = java.util.concurrent.ThreadPoolExecutor(
        1,1,0L,TimeUnit.MILLISECONDS,java.util.concurrent.ArrayBlockingQueue<Runnable>(15),
        java.util.concurrent.ThreadFactory { runnable ->
            Thread(runnable,"williams-adaptive-child-wave").apply { isDaemon=true; priority=Thread.NORM_PRIORITY-2 }
        },java.util.concurrent.ThreadPoolExecutor.AbortPolicy()
    )
    private val adaptiveWaveFetchAttemptMs =
        java.util.concurrent.ConcurrentHashMap<String, Long>()
    @Volatile private var adaptiveWaveFetchLastError: String? = null
    private val deviceWaveReplayExecutor=Executors.newSingleThreadScheduledExecutor { task->
        Thread(task,"williams-historical-wave-replay").apply {
            isDaemon=true;priority=Thread.NORM_PRIORITY-2
        }
    }
    @Volatile private var deviceWaveReplayTask:java.util.concurrent.ScheduledFuture<*>?=null
    @Volatile private var deviceWaveReplayState="IDLE"
    @Volatile private var deviceWaveReplayLastError:String?=null
    private var deviceWaveReplayNextPair=0
    private val dailyRiskPreflightLock = Any()
    @Volatile private var dailyRiskPreflightRunning = false
    @Volatile private var lastDailyRiskPreflightAtMs = 0L
    @Volatile private var lastScanDailyRiskCheckAtMs = 0L
    @Volatile private var lastScanDailyRiskCheckAllowed = false
    @Volatile private var lastNativeManagementAttemptMs = 0L
    @Volatile private var nativeManagementPostReconcile = false
    @Volatile private var lastProtectionSupervisorAttemptMs = 0L
    @Volatile private var lastProtectedRiskCapManagementAtMs = 0L
    @Volatile private var lastExternalStopManagementAtMs = 0L
    private val deepWatchTopN = 10
    private val scannerUniverseLabel = "USD_M_FUTURES_TESTNET_15"

    @Volatile
    private var running = false

    @Volatile
    private var paused = prefs.getBoolean("operator_entries_paused", false)

    // Legacy forced-direction orders must still be RECOVERED from the
    // exchange journal, but no new operator override can ever be armed.
    @Volatile
    private var forceTestnetMode = false

    @Volatile
    private var nativeManagementRunning = false

    @Volatile
    private var scanning = false

    @Volatile
    private var lastError: String? = null

    @Volatile
    private var lastScanAt = 0L

    private val protectionSupervisor=FuturesProtectionSupervisor(
        active={ generation -> running && generation==runtimeGeneration },
        tick={ generation -> protectionSupervisorTick(generation) },
        failure={ failure -> lastError="PROTECTION_SUPERVISOR: "+safeDiagnosticText(failure.message.orEmpty()) }
    )
    @Volatile private var worker: Thread? = null
    @Volatile private var lastWorkerLoopElapsedMs=0L
    // Once per generation. A stalled old worker must terminate before recovery
    // can create another worker on the same Binance Futures account.
    @Volatile private var staleWorkerRecoverySignalledGeneration=-1L

    /**
     * Called only by the foreground service's dedicated lifecycle executor.
     * A prolonged worker stall with no active financial operations may be
     * interrupted cooperatively. This does NOT create a replacement thread.
     * The exiting worker's existing recovery code first reconciles Binance.
     */
    @Synchronized
    fun requestStalledWorkerRecovery():String {
        val current=backgroundSnapshot()
        val now=android.os.SystemClock.elapsedRealtime()
        val owned=worker ?: return "NO_OWNED_WORKER"
        val busy=executionGate.isReserved(FUTURES_EXECUTION_DOOR_KEY) ||
            futuresReconciliationRunning || futuresStreamReconcileRunning ||
            nativeManagementRunning
        if (!BackgroundRuntimePolicy.mayInterruptStaleWorker(
                current,now,mutationInFlight=executionGate.isReserved(FUTURES_EXECUTION_DOOR_KEY),
                reconciliationInFlight=futuresReconciliationRunning || futuresStreamReconcileRunning,
                managementInFlight=nativeManagementRunning,
                signalledForGeneration=staleWorkerRecoverySignalledGeneration==current.generation
            )) return if (busy) "DEFERRED_EXCHANGE_SAFETY_WORK"
                else "NOT_ELIGIBLE_OR_ALREADY_SIGNALLED"
        if (owned !== worker || !owned.isAlive || current.generation != runtimeGeneration)
            return "WORKER_CHANGED"
        // Fail closed *before* signalling a potentially blocked worker. A failed
        // durable write is never permission to restart or duplicate orders.
        reconcileRequired=true
        if (!persistSafetyFlag("reconcile_required",true))
            return "RECONCILE_FENCE_PERSIST_FAILED"
        // Recheck after disk I/O: a protection mutation may have acquired the
        // execution door in the meantime. Leave the durable fence intact.
        if (executionGate.isReserved(FUTURES_EXECUTION_DOOR_KEY) ||
            futuresReconciliationRunning || futuresStreamReconcileRunning ||
            nativeManagementRunning) return "DEFERRED_EXCHANGE_SAFETY_WORK"
        if (owned !== worker || !owned.isAlive || current.generation != runtimeGeneration)
            return "WORKER_CHANGED_AFTER_FENCE"
        staleWorkerRecoverySignalledGeneration=current.generation
        scannerState="BLOCKED_RUNTIME_RECOVERY"
        scannerError="Stalled worker recovery requested; Binance reconciliation required"
        lastError=scannerError
        owned.interrupt()
        return "COOPERATIVE_INTERRUPT_SENT"
    }

    fun backgroundSnapshot():BackgroundRuntimeSnapshot = BackgroundRuntimeSnapshot(
        runCatching { prefs.getBoolean("auto_run",false) }.getOrDefault(false),running,
        worker?.isAlive==true,runtimeGeneration,lastWorkerLoopElapsedMs)
    // Scanner and position manager execute on different threads. Shadow
    // A/B journal read-modify-write must never lose an observed exit record.
    private val tc2ExitShadowLock=Any()
    private var scanSymbols = mutableListOf<String>()
    private var candidates = JSONArray()
    private var primaryCandles = emptyList<CandleN>()
    private var lastScanDurationMs = 0L
    private var lastSymbolsScanned = 0
    // Concurrent campaigns may span the approved Futures universe. One campaign per symbol,
    // unresolved intents occupying slots, and the 0.6% aggregate risk cap remain mandatory.
    private val maxOpenPositions: Int
        get() = MAX_FUTURES_CAMPAIGNS
    private val campaignEngineEnabled: Boolean
        get() = true
    private val campaignExecutionTimeframe: String
        get() = "1h"
    private val campaignRiskLimitPct = 0.006
    // User-approved daily entry halt. The separate 5% emergency equity kill
    // switch stays independent and must not replace this tighter risk gate.
    private val futuresDailyLossLimitPct = 0.03
    private val campaignInitialRiskPct = 0.002
    private val campaignAddRiskCapPct = 0.002
    private val campaignTrailBars: Int
        get() = prefs.getInt("campaign_trail_bars", 5).coerceIn(3, 5)
    private val maxTotalRiskPct = 0.006
    private val maxRiskPerTradePct = 0.0025
    private val maxSpreadPct = 0.0015
    private val maxSlippagePct = 0.0015
    private val equityCircuitBreaker = EquityCircuitBreaker(maxDrawdownPct = 0.05)
    @Volatile private var circuitBreakerTripInProgress = false
    private val feeBufferPerSidePct = 0.001
    @Volatile private var lastOrder: JSONObject? = null
    @Volatile private var reconcileRequired = false
    @Volatile private var killLatched = false
    @Volatile private var userStreamConnected = false
    @Volatile private var userStreamConnectionGeneration = 0L
    @Volatile private var userStreamSyncRequired = true
    @Volatile private var userStreamLastError: String? = null
    // All account-wide Futures snapshots share one lock, including startup, user-stream,
    // position-management, recovery and self-heal callers. The durable Execution Door
    // serializes mutations, but without this lock concurrent reconciliation requests can
    // race their coordinator snapshots and incorrectly latch RECONCILE_REQUIRED.
    private val futuresReconciliationLock = java.util.concurrent.locks.ReentrantLock(true)
    @Volatile private var futuresReconciliationRunning = false
    @Volatile private var futuresStreamReconcileRunning = false
    @Volatile private var futuresStreamReconcilePending = false
    @Volatile private var lastUserStreamReconcileAttemptMs = 0L
    @Volatile private var userStreamReconcileStartedAtMs = 0L
    @Volatile private var userStreamReconcileFinishedAtMs = 0L
    @Volatile private var userStreamReconcileFailure: String? = null
    // Read-only phase instrumentation; only matching signed REST generation clears sync.
    @Volatile private var userStreamReconcilePhase = "NOT_STARTED"
    @Volatile private var lastUserEventMs = 0L
    @Volatile private var lastUserStreamSyncAtMs = 0L
    // GET-only forensic data: never used by the Execution Door, position
    // ownership, STOP replacement, reconciliation or order admission.
    @Volatile private var signedFillAuditJson = """{"state":"NOT_REQUESTED"}"""
    @Volatile private var signedFillAuditRunning = false
    @Volatile private var signedFillAuditLastAttemptMs = 0L
    @Volatile private var signedFillAuditCursor = 0
    @Volatile private var manualPriceProtectedStopHandoffCursor = 0
    @Volatile private var liveUsdtBalance = 0.0
    @Volatile private var liveUsdtBalanceKnown = false
    @Volatile private var futuresAccountSnapshotUpdatedAtMs = 0L
    @Volatile private var futuresAccountSnapshotRefreshRunning = false
    @Volatile private var futuresAccountSnapshotLastAttemptMs = 0L
    @Volatile private var futuresAccountSnapshotRefreshError: String? = null
    // Publish bytes and their confirmation time together; a later refresh cannot relabel old rows as fresh.
    @Volatile private var cachedFuturesPositionEnvelope: FuturesPositionDisplayEnvelope? = null
    // Negative signed evidence only. Never grants a new-entry permission:
    // one unverified live position blocks NEW exposure until a later complete
    // signed position/STOP display read proves all current positions protected.
    @Volatile private var signedStopDisplayUnverified = false
    // An in-flight display REST read must not republish a pre-mutation STOP
    // snapshot after an exchange-confirmed structural stop replacement.
    @Volatile private var futuresPositionSnapshotEpoch = 0L
    @Volatile private var futuresPositionSnapshotRefreshRunning = false
    @Volatile private var futuresPositionSnapshotLastAttemptMs = 0L
    @Volatile private var futuresPositionSnapshotRefreshError: String? = null
    // Authoritative Futures account equity (totalMarginBalance, with wallet+UPnL fallback).
    // Never synthesize equity by adding position notional to free balance.
    @Volatile private var liveFuturesEquity = 0.0
    @Volatile private var restMarketReady = false
    @Volatile private var restAccountReady = false
    @Volatile private var restLastSuccessMs = 0L
    @Volatile private var restLastLatencyMs = 0L
    @Volatile private var restLastError: String? = null
    @Volatile private var restAccountLastError: String? = null
    @Volatile private var restLastTickerPrice = 0.0
    @Volatile private var restProbeRunning = false
    private var restProbeThread: Thread? = null
    private var exchangeClockProbeThread: Thread? = null
    @Volatile private var lastRestReconcileMs = 0L
    @Volatile private var lastReconciliationAttemptAtMs = 0L
    @Volatile private var lastReconciliationCompletedAtMs = 0L
    @Volatile private var lastSuccessfulReconciliationCompletedAtMs = 0L
    @Volatile private var lastReconciliationResult = "NEVER_RUN"
    @Volatile private var lastReconciliationLockWaitMs = 0L
    @Volatile private var lastReconciliationLockWaitFailure: String? = null
    @Volatile private var runtimeGeneration = 0L
    @Volatile private var lastSelfHealMs = 0L
    @Volatile private var selfHealCount = 0
    @Volatile private var workerRecoveryWindowStartedMs = 0L
    @Volatile private var workerRecoveryAttemptsInWindow = 0

    @Volatile private var scannerState = "NOT_RUN"
    // Re-evaluate confirmed H1 candidates immediately after a coincident
    // exchange reconciliation, without waiting for another 30-second scan.
    @Volatile private var scanRetryAfterReconciliation = false
    @Volatile private var scannerError: String? = null
    @Volatile private var lastScannerSymbolErrors = JSONObject()
    @Volatile private var scanRunId = ""
    @Volatile private var scanStartedAt = 0L
    @Volatile private var scanLastProgressAt = 0L
    @Volatile private var scanProgressSymbols = 0

    private val positions = mutableMapOf<String, PositionState>()
    private val pendingEntries = mutableMapOf<String, PendingEntry>()

    private val userStream = BinanceUserDataStream(
        http = http,
        endpoint = "wss://demo-fstream.binance.com/private/ws",
        apiKeyProvider = { key() },
        onConnection = { connected, error ->
            synchronized(this) {
                // Change generation under the same monitor used by the reconciliation
                // worker so a prior socket's REST snapshot cannot certify a new session.
                userStreamConnectionGeneration += 1L
                userStreamConnected = connected
                userStreamSyncRequired = true
                userStreamLastError = if (connected) null else error?.takeUnless { it == "stopped" }
                if (connected) {
                    lastUserStreamSyncAtMs = 0L
                    if (lastError?.startsWith("user ws: ") == true) lastError = null
                } else if (!error.equals("stopped")) {
                    if (!killLatched) lastError = "user ws: " + (error ?: "disconnected")
                }
            }
            if (connected) scheduleFuturesStreamReconciliation("user stream connected", force = true)
        },
        onEvent = { event ->
            handleUserEvent(event)
        }
    )

    init {
        loadPersistedState()
        // Migrate installations left in legacy forced-direction mode.
        // DO NOT silently resume automatic entries after removing the UI:
        // pause, retain every existing position/STOP and require an explicit
        // operator START/RESUME after exchange reconciliation.
        if (prefs.getBoolean("force_testnet_mode", false) ||
            executionStore.readState("futures_testnet_force_mode") == "true") {
            paused = true
            val preferencesCleared = prefs.edit()
                .putBoolean("force_testnet_mode", false)
                .putBoolean("operator_entries_paused", true)
                .putBoolean("auto_run", false).commit()
            val databaseCleared =
                executionStore.writeState("futures_testnet_force_mode", "false")
            if (!preferencesCleared || !databaseCleared) {
                reconcileRequired = true
                persistSafetyFlag("reconcile_required", true)
                lastError = "LEGACY_FORCED_MODE_MIGRATION_UNVERIFIED"
            }
            runCatching { auditStore.recordCockpitEvent(
                "OPERATOR_DIRECTION_MODE_REMOVED", state="PAUSED",
                detail="Old forced override disabled; existing Binance orders must be reconciled before restart."
            ) }
        }
        startRestDataProbe()
        restoreExecutionAccumulators()
        // SQLite is authoritative for the execution-door lease. SharedPreferences
        // mirrors it for backward compatibility, but must not hide a stale SQLite lease.
        val interruptedGateSymbol =
            (prefs.getString("execution_gate_symbol", "") ?: "")
                .ifBlank { executionStore.readState("execution_gate_symbol").orEmpty() }
        if (interruptedGateSymbol.isNotBlank()) {
            // An interrupted financial mutation must fence EVERY new entry,
            // but must not silently opt the operator out of read-only market
            // supervision after reboot. The exchange owns the truth and safe
            // START will reconcile open positions/STOPs before any new risk.
            reconcileRequired = true
            persistSafetyFlag("reconcile_required", true)
            lastError =
                "Execution gate interrupted for " + interruptedGateSymbol +
                    "; REST reconciliation required; background monitoring opt-in retained"
        }
        stateMachine.force(
            when {
                killLatched -> TradingState.KILL_SWITCH_LATCHED
                reconcileRequired -> TradingState.RECONCILE_REQUIRED
                pendingEntries.isNotEmpty() -> TradingState.ENTRY_PENDING
                positions.isEmpty() -> TradingState.STOPPED
                positions.values.all {
                    it.ocoListId.isNotBlank() ||
                        it.ocoListClientId.isNotBlank() ||
                        it.protectiveOrderId.isNotBlank()
                } -> TradingState.PROTECTED
                else -> TradingState.OPEN_UNPROTECTED
            },
            "restore persisted trading state"
        )
    }

    private fun restoreExecutionAccumulators() {
        // A Binance order ID is scoped to its SYMBOL; the previous global
        // order-id set combined unrelated BTC/ETH fills after reboot and
        // silently damaged position fee/VWAP reconstruction.
        val identities=positionList().mapNotNull { position ->
            if(position.entryOrderId.isBlank() || position.symbol.isBlank()) null
            else position.symbol to position.entryOrderId
        }.distinct()
        identities.forEach { (symbol,orderId) ->
            executionAccumulator.restore(
                orderId,
                auditStore.executionEvents(orderId,symbol),
                symbol
            )
        }
    }

    private fun key(): String =
        prefs.getString("api_key", "") ?: ""

    private fun secret(): String =
        prefs.getString("api_secret", "") ?: ""

    private fun positionList(): List<PositionState> =
        synchronized(positions) { positions.values.toList() }

    private fun updateCachedFuturesAccount(account: JSONObject): Boolean {
        // A single tested parser is used by startup, diagnostics, risk and entry sizing.
        // Never substitute Spot balances, another asset, or position notional for USDT.
        val parsed = parseFuturesAccountSnapshot(account)
        if (parsed == null) {
            val usdtPresent = (account.optJSONArray("assets") ?: JSONArray()).let { assets ->
                (0 until assets.length()).any { i ->
                    assets.optJSONObject(i)?.optString("asset").equals("USDT", ignoreCase = true)
                }
            }
            liveUsdtBalanceKnown = false
            restAccountReady = false
            liveFuturesEquity = 0.0
            restAccountLastError = "Futures account missing valid USDT available balance/wallet/equity fields; rootKeys=" +
                account.keys().asSequence().toList().sorted().joinToString(",") +
                "; usdtAssetPresent=" + usdtPresent
            return false
        }

        liveUsdtBalance = parsed.availableUsdt
        liveUsdtBalanceKnown = true
        liveFuturesEquity = parsed.equityUsdt
        futuresAccountSnapshotUpdatedAtMs = System.currentTimeMillis()
        futuresAccountSnapshotRefreshError = null
        restAccountReady = true
        restAccountLastError = null
        return true
    }

    private fun reservedRiskPct(): Double {
        val openRisk = positionList().sumOf {
            conservativeRiskReservation(it.riskPct, maxTotalRiskPct)
        }
        val pendingRisk = if (campaignEngineEnabled) {
            synchronized(pendingEntries) {
                pendingEntries.values.sumOf {
                    conservativeRiskReservation(it.riskReservedPct, maxTotalRiskPct)
                }
            }
        } else {
            0.0
        }
        return (openRisk + pendingRisk).coerceAtMost(maxTotalRiskPct)
    }

    private fun marketDataFresh(maxAgeMs: Long = 30_000L): Boolean =
        restMarketReady &&
            restLastSuccessMs > 0L &&
            System.currentTimeMillis() - restLastSuccessMs <= maxAgeMs

    private fun marketWebSocketFresh(maxAgeMs: Long = 30_000L): Boolean =
        marketSocketConnected &&
            marketSocketLastEventMs > 0L &&
            System.currentTimeMillis() - marketSocketLastEventMs <= maxAgeMs

    private fun publicWebSocketFresh(maxAgeMs: Long = 30_000L): Boolean =
        publicSocketConnected &&
            publicSocketLastEventMs > 0L &&
            System.currentTimeMillis() - publicSocketLastEventMs <= maxAgeMs

    private fun accountFundedForEntry(): Boolean =
        restAccountReady && futuresAccountFundedForEntry(liveUsdtBalance, liveFuturesEquity)

    /**
     * Runtime readiness and the campaign coordinator must agree. The coordinator
     * owns the exchange-side campaign lifecycle; a healthy socket/account alone
     * must never make the outer gate report execution-ready while it is reconciling.
     */
    private fun campaignCoordinatorReadyForEntry(): Boolean = runCatching {
        val status = futuresCampaignCoordinator.status()
        status.optBoolean("ready_for_new_entry", false) &&
            status.optString("state") in setOf("READY", "OPEN_PROTECTED", "ENTRY_PENDING")
    }.getOrDefault(false)

    /**
     * ENTRY_PENDING can still admit another symbol only when the coordinator has
     * reconciled the existing pending order(s) and confirms admission is safe.
     * Generic state-machine executionAllowed() stays restrictive for other callers.
     */
    private fun futuresFsmAllowsEntry(): Boolean =
        stateMachine.executionAllowed() ||
            (stateMachine.state == TradingState.ENTRY_PENDING && campaignCoordinatorReadyForEntry())

    // The loss-streak UTC day must follow Binance Futures server time, not
    // the Android timezone or an ahead-of-server handset clock (-1021).
    // A stale clock fails closed for NEW entries, without stopping H1 analysis.
    private fun futuresLossStreakGuard(): FuturesLossStreakDecision {
        if (!futuresMarketData.clockSnapshot().optBoolean("fresh", false)) {
            return FuturesLossStreakDecision(false, 0, false, null, "FUTURES_LOSS_STREAK_UTC_CLOCK_UNVERIFIED")
        }
        val journal = TradeJournal.tradesForRisk(prefs)
            ?: return FuturesLossStreakDecision(false, 0, false, null, "FUTURES_LOSS_STREAK_JOURNAL_UNVERIFIED")
        val now = futuresMarketData.cachedExchangeNowMs()
        val coordinatorIntents = runCatching { futuresCampaignCoordinator.intentsSnapshot() }.getOrNull()
            ?: return FuturesLossStreakDecision(false, 0, false, null, "FUTURES_LOSS_STREAK_INTENTS_UNVERIFIED")
        val backlog = futuresUnjournalledClosedCampaignBlocker(coordinatorIntents, journal, now)
        if (backlog != null) return FuturesLossStreakDecision(false, 0, false, null, backlog)
        return evaluateFuturesLossStreak(tradeRows = journal, nowMs = now)
    }

    private fun dailyEntryHalt(
        nowMs:Long=futuresMarketData.cachedExchangeNowMs(),
        clockFresh:Boolean=futuresMarketData.clockSnapshot().optBoolean("fresh",false)
    ):FuturesDailyEntryHaltDecision = evaluateFuturesDailyEntryHalt(
        executionStore.readState("futures_daily_entry_halt_utc_day_start_ms"),nowMs,clockFresh)

    /** Read-only SQLite/clock check: never perform signed REST I/O on the Android UI. */
    private fun dailyRiskBaselineReady(): Boolean {
        if (!futuresMarketData.clockSnapshot().optBoolean("fresh", false)) return false
        val utc = Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC"))
        utc.timeInMillis = futuresMarketData.cachedExchangeNowMs()
        utc.set(Calendar.HOUR_OF_DAY, 0)
        utc.set(Calendar.MINUTE, 0)
        utc.set(Calendar.SECOND, 0)
        utc.set(Calendar.MILLISECOND, 0)
        val dayStart = utc.timeInMillis
        val fingerprint = runCatching { futuresApiKeyFingerprint(key()) }.getOrNull() ?: return false
        return futuresDailyRiskModelBSnapshotEstablished(
            executionStore.readState("futures_daily_risk_model_b_snapshot_" + dayStart),
            fingerprint,
            dayStart
        )
    }

    /** Read the current credential's durable inbox; missing/unreadable evidence blocks new risk. */
    private fun privateEventInboxReadyForExposure(): Boolean {
        val fingerprint = runCatching { futuresApiKeyFingerprint(key()) }.getOrNull() ?: return false
        val snapshot = runCatching {
            auditStore.privateUserEventInboxSnapshot(fingerprint)
        }.getOrNull() ?: return false
        return privateUserEventInboxAllowsExposure(snapshot)
    }

    // Keep the original conservative gate for non-scanner mutation paths.
    private fun executionReady(): Boolean = executionReadyWithHistory(historyReady)

    private fun executionReadyWithHistory(historyConfirmed:Boolean): Boolean =
        futuresExecutionAdapterReady &&
            privateEventInboxReadyForExposure() &&
            RuntimeServiceState.active &&
            !RuntimeServiceState.monitorHeartbeatStale &&
            campaignCoordinatorReadyForEntry() &&
            running &&
            !paused &&
            !reconcileRequired &&
            !killLatched &&
            marketDataFresh() &&
            marketWebSocketFresh() &&
            publicWebSocketFresh() &&
            userStreamConnected &&
            !userStreamSyncRequired &&
            signedFuturesReconciliationFresh(lastRestReconcileMs, System.currentTimeMillis()) &&
            !signedStopDisplayUnverified &&
            restAccountReady &&
            accountFundedForEntry() &&
            dailyRiskBaselineReady() &&
            dailyEntryHalt().allowNewEntries &&
            historyConfirmed &&
            futuresFsmAllowsEntry() &&
            futuresLossStreakGuard().allowNewEntries &&
            !equityCircuitBreaker.isTripped()

    private fun executionBlockers(): List<String> =
        buildList {
            if (!futuresExecutionAdapterReady) add("futures_execution_adapter_disabled")
            if (!RuntimeServiceState.active) add("foreground_service_not_confirmed")
            if (RuntimeServiceState.monitorHeartbeatStale) add("runtime_worker_heartbeat_stale")
            if (!campaignCoordinatorReadyForEntry()) {
                val coordinator = runCatching { futuresCampaignCoordinator.status() }.getOrNull()
                add("futures_campaign_coordinator_not_ready:" +
                    (coordinator?.optString("state")?.takeIf { it.isNotBlank() } ?: "unknown") +
                    ":" + (coordinator?.optString("blocker")?.takeIf { it.isNotBlank() && it != "null" } ?: "reconciliation_required"))
            }
            if (!running) add("runtime_not_running")
            if (paused) add("paused")
            if (reconcileRequired) add("reconcile_required")
            if (killLatched) add("kill_switch_latched")
            if (!marketDataFresh()) add("rest_market_stale_or_not_ready")
            if (!marketWebSocketFresh()) add("market_websocket_disconnected_or_stale")
            if (!publicWebSocketFresh()) add("public_depth_or_bookticker_stream_disconnected_or_stale")
            if (!userStreamConnected || userStreamSyncRequired) add("futures_user_stream_disconnected_or_unsynchronized")
            if (!privateEventInboxReadyForExposure()) add("private_futures_event_inbox_pending_or_unverified")
            if (!signedFuturesReconciliationFresh(lastRestReconcileMs, System.currentTimeMillis()))
                add("signed_futures_account_position_stop_reconciliation_stale_or_unknown")
            if (signedStopDisplayUnverified)
                add("signed_binance_display_detected_unverified_protection_new_entries_frozen")
            if (!restAccountReady) add("rest_account_not_ready")
            else if (!accountFundedForEntry()) add("futures_account_unfunded_or_zero_usdt")
            if (!dailyRiskBaselineReady()) add("futures_daily_risk_baseline_unverified")
            dailyEntryHalt().reason?.let { add(it) }
            if (!historyReady) add("history_not_ready")
            if (!futuresFsmAllowsEntry()) add("fsm_not_execution_allowed")
            val lossStreak = futuresLossStreakGuard()
            if (!lossStreak.available) add(lossStreak.reason ?: "futures_loss_streak_unknown")
            else if (!lossStreak.allowNewEntries) add(lossStreak.reason ?: "futures_consecutive_loss_guard")
            if (equityCircuitBreaker.isTripped()) add("equity_circuit_breaker")
        }

    private fun stateName(): String =
        when (stateMachine.state) {
            TradingState.KILL_SWITCH_LATCHED -> "KILL_SWITCH_LATCHED"
            TradingState.RECONCILE_REQUIRED,
            TradingState.SYNC_REQUIRED -> "RECONCILE_REQUIRED"
            TradingState.ENTRY_PENDING -> "ENTRY_PENDING"
            TradingState.OPEN_UNPROTECTED,
            TradingState.PROTECTED,
            TradingState.EXIT_PENDING -> "OPEN"
            TradingState.READY_FLAT -> "READY_FLAT"
            TradingState.STOPPED -> "STOPPED"
            TradingState.INITIALIZING -> "INITIALIZING"
        }

    private fun savePersistedState() {
        val pos = JSONArray()
        positionList().forEach {
            pos.put(
                JSONObject()
                    .put("symbol", it.symbol)
                    .put("qty", it.qty)
                    .put("entry", it.entry)
                    .put("stop", it.stop)
                    .put("take", it.take)
                    .put("risk_pct", it.riskPct)
                    .put("oco_list_client_id", it.ocoListClientId)
                    .put("oco_list_id", it.ocoListId)
                    .put("entry_order_id", it.entryOrderId)
                    .put("entry_client_order_id", it.entryClientOrderId)
                    .put("opened_at", it.openedAt)
                    .put("campaign_id", it.campaignId)
                    .put("signal_id", it.signalId)
                    .put("signal_type", it.signalType)
                    .put("campaign_state", it.campaignState)
                    .put("stop_source", it.stopSource)
                    .put("additions", it.additions)
                    .put("protective_order_id", it.protectiveOrderId)
            )
        }

        val pending = JSONArray()
        synchronized(pendingEntries) {
            pendingEntries.values.forEach {
                pending.put(
                    JSONObject()
                        .put("symbol", it.symbol)
                        .put("client_order_id", it.clientOrderId)
                        .put("notional", it.notional)
                        .put("stop_distance", it.stopDistance)
                        .put("trigger_price", it.triggerPrice)
                        .put("protective_price", it.protectivePrice)
                        .put("risk_reserved_pct", it.riskReservedPct)
                        .put("capital_reserved_quote", it.capitalReservedQuote)
                        .put("campaign_id", it.campaignId)
                        .put("signal_id", it.signalId)
                        .put("signal_type", it.signalType)
                )
            }
        }

        check(executionStore.writeRuntimeState(pos.toString(), pending.toString())) {
            "SQLite commit failed while persisting Futures positions and pending entries"
        }
    }

    private fun loadPersistedState() {
        var persistedStateCorrupt = false
        synchronized(positions) {
            positions.clear()
            runCatching {
                val array = JSONArray(executionStore.readState("positions_json") ?: "[]")
                for (i in 0 until array.length()) {
                    val item = array.getJSONObject(i)
                    val symbol = item.optString("symbol").uppercase()
                    if (symbol.isBlank()) continue
                    positions[symbol] = PositionState(
                        symbol = symbol,
                        qty = item.optDouble("qty", 0.0),
                        entry = item.optDouble("entry", 0.0),
                        stop = item.optDouble("stop", 0.0),
                        take = item.optDouble("take", 0.0),
                        riskPct = item.optDouble("risk_pct", 0.0),
                        ocoListClientId = item.optString(
                            "oco_list_client_id"
                        ),
                        ocoListId = item.optString("oco_list_id"),
                        entryOrderId = item.optString("entry_order_id"),
                        entryClientOrderId = item.optString(
                            "entry_client_order_id"
                        ),
                        openedAt = item.optLong("opened_at", 0L),
                        campaignId = item.optString("campaign_id", ""),
                        signalId = item.optString("signal_id", ""),
                        signalType = item.optString("signal_type", ""),
                        campaignState = item.optString("campaign_state", "OPEN_INITIAL"),
                        stopSource = item.optString("stop_source", "INITIAL_SIGNAL"),
                        additions = item.optInt("additions", 0),
                        protectiveOrderId = item.optString("protective_order_id", "")
                    )
                }
            }.onFailure { failure ->
                persistedStateCorrupt = true
                lastError = "Persisted Futures positions are unreadable: " +
                    (failure.message ?: failure.javaClass.simpleName)
            }
        }

        synchronized(pendingEntries) {
            pendingEntries.clear()
            runCatching {
                val array = JSONArray(executionStore.readState("pending_entries_json") ?: "[]")
                for (i in 0 until array.length()) {
                    val item = array.getJSONObject(i)
                    val symbol = item.optString("symbol").uppercase()
                    if (symbol.isBlank()) continue
                    pendingEntries[symbol] = PendingEntry(
                        symbol = symbol,
                        clientOrderId = item.optString(
                            "client_order_id"
                        ),
                        notional = item.optDouble(
                            "notional",
                            0.0
                        ),
                        stopDistance = item.optDouble(
                            "stop_distance",
                            0.02
                        ),
                        triggerPrice = item.optDouble("trigger_price", 0.0),
                        protectivePrice = item.optDouble("protective_price", 0.0),
                        riskReservedPct = item.optDouble("risk_reserved_pct", 0.0),
                        capitalReservedQuote = item.optDouble("capital_reserved_quote", 0.0),
                        campaignId = item.optString("campaign_id", ""),
                        signalId = item.optString("signal_id", ""),
                        signalType = item.optString("signal_type", "REVERSAL")
                    )
                }
            }.onFailure { failure ->
                persistedStateCorrupt = true
                lastError = "Persisted Futures pending entries are unreadable: " +
                    (failure.message ?: failure.javaClass.simpleName)
            }
        }

        reconcileRequired =
            (executionStore.readState("reconcile_required")?.toBooleanStrictOrNull()
                ?: prefs.getBoolean("reconcile_required", false))
        killLatched =
            (executionStore.readState("kill_latched")?.toBooleanStrictOrNull()
                ?: prefs.getBoolean("kill_latched", false))
        if (persistedStateCorrupt) {
            reconcileRequired = true
            persistSafetyFlag("reconcile_required", true)
            stateMachine.force(
                TradingState.RECONCILE_REQUIRED,
                lastError ?: "Persisted Futures state is corrupt"
            )
        }
    }

    /**
     * Journal safety latches in SQLite before mirroring compatibility preferences.
     * A failed SQLite write always leaves the runtime fail-closed in memory.
     */
    private fun persistSafetyFlag(key: String, value: Boolean): Boolean {
        val durable = executionStore.writeState(key, value.toString())
        runCatching { prefs.edit().putBoolean(key, value).commit() }
        if (!durable) {
            lastError = "SQLite safety-latch write failed for $key=$value"
            if (key == "reconcile_required") reconcileRequired = true
            if (key == "kill_latched") killLatched = true
            return false
        }
        return true
    }

    private fun setReconcileRequired(reason: String) {
        // An UNKNOWN exchange outcome blocks order mutations but must not tear down
        // the monitor needed to reconcile that outcome. Stopping here used to kill
        // market/history/user streams and reset auto-run on the exact failure that
        // required fresh exchange evidence.
        reconcileRequired = true
        persistSafetyFlag("reconcile_required", true)
        val blocker = "RECONCILE_REQUIRED: " + reason
        scannerState = "BLOCKED_FUTURES_RECONCILIATION"
        scannerError = blocker
        lastError = blocker
        stateMachine.force(
            if (killLatched) TradingState.KILL_SWITCH_LATCHED else TradingState.RECONCILE_REQUIRED,
            blocker
        )
    }

    private fun clearReconcileRequired() {
        if (!persistSafetyFlag("reconcile_required", false)) return
        reconcileRequired = false
        if (!killLatched && pendingEntries.isEmpty() && positions.isEmpty()) {
            stateMachine.force(
                TradingState.READY_FLAT,
                "reconciliation cleared"
            )
        }
    }

    fun health(): JSONObject {
        val coordinator = runCatching { futuresCampaignCoordinator.status() }.getOrElse {
            JSONObject().put("state", "RECONCILE_REQUIRED").put("blocker", it.message)
        }
        val displayState = authoritativeRuntimeDisplayState(campaignEngineEnabled, running, paused,
            killLatched, coordinator.optString("state"), stateName())
        val activeReconciliation = futuresReconciliationRunning || coordinator.optBoolean("reconciliation_running", false)
        val enabled = executionReady() && !activeReconciliation && coordinator.optBoolean("ready_for_new_entry", false)
        return JSONObject()
            .put("ok", running && !reconcileRequired && !killLatched &&
                coordinator.optString("state") in setOf("READY", "OPEN_PROTECTED", "ENTRY_PENDING"))
            .put("execution_ready", enabled)
            .put("automatic_entry_common_gate_ready", executionReadyWithHistory(readOnlyH1Ready) && !activeReconciliation)
            .put("automatic_entry_history_scope","EXACT_DURABLE_H1_PER_CANDIDATE")
            .put("service", "williams-native")
            .put("version", BuildConfig.VERSION_NAME)
            .put("standalone", true)
            .put("websocket", marketSocketConnected)
            .put("market_stream_last_event_ms", marketSocketLastEventMs)
            .put("public_websocket", publicSocketConnected)
            .put("public_stream_last_event_ms", publicSocketLastEventMs)
            .put("user_stream_connected", userStreamConnected)
            .put("user_stream_sync_required", userStreamSyncRequired)
            .put("user_stream_connection_generation", userStreamConnectionGeneration)
            .put("user_stream_last_event_ms", lastUserEventMs)
            .put("user_stream_last_successful_sync_ms", lastUserStreamSyncAtMs)
            .put("user_stream_last_error", userStreamLastError ?: JSONObject.NULL)
            .put("user_stream_reconcile_running", futuresStreamReconcileRunning)
            .put("user_stream_reconcile_started_at_ms", userStreamReconcileStartedAtMs)
            .put("user_stream_reconcile_finished_at_ms", userStreamReconcileFinishedAtMs)
            .put("user_stream_reconcile_duration_ms", if (userStreamReconcileStartedAtMs > 0L) ((if (futuresStreamReconcileRunning) System.currentTimeMillis() else userStreamReconcileFinishedAtMs) - userStreamReconcileStartedAtMs).coerceAtLeast(0L) else JSONObject.NULL)
            .put("user_stream_reconcile_failure", userStreamReconcileFailure ?: JSONObject.NULL)
            .put("user_stream_reconcile_phase", userStreamReconcilePhase)
            .put("user_stream_reconcile_diagnostic_state", privateStreamReconcileDiagnosticState(
                userStreamConnected,userStreamSyncRequired,futuresStreamReconcileRunning,
                userStreamReconcileStartedAtMs,lastUserStreamSyncAtMs,System.currentTimeMillis()))
            .put("user_stream_signed_account_snapshot_at_ms", lastRestReconcileMs)
            .put("user_stream_reconcile_pending_events", futuresStreamReconcilePending)
            .put("signed_stop_display_unverified", signedStopDisplayUnverified)
            .put("fsm_state", stateMachine.state.name)
            .put("history_warmup_running", historyWarmupRunning)
            .put("history_ready", historyReady)
            .put("l2", orderBookCache.status())
            .put("android_runtime", AndroidRuntimeHealth.snapshot(context))
            .put("history", historyStore.status(coreSymbols, analysisFrames))
            .put("rate_limits", rateGuard.snapshot())
            .put("core_symbols", JSONArray(coreSymbols))
            .put("analysis_timeframes", JSONArray(analysisFrames))
            .put(
                "execution_enabled",
                enabled
            )
            .put("state", displayState)
            .put("open_positions", positionList().size)
            .put("max_open_positions", maxOpenPositions)
            .put("reserved_risk_pct", reservedRiskPct())
            .put("circuit_breaker_tripped", equityCircuitBreaker.isTripped())
            .put("managed_equity", estimateManagedEquity())
            .put("max_total_risk_pct", maxTotalRiskPct)
            .put("max_risk_per_trade_pct", maxRiskPerTradePct)
            .put("reconcile_required", reconcileRequired)
            .put("futures_coordinator_state", coordinator.optString("state"))
            .put("futures_coordinator_blocker", coordinator.opt("blocker") ?: JSONObject.NULL)
            .put("futures_reconciliation_in_progress", activeReconciliation)
            .put("last_reconciliation_attempt_at_ms", lastReconciliationAttemptAtMs)
            .put("last_reconciliation_completed_at_ms", lastReconciliationCompletedAtMs)
            .put("last_successful_reconciliation_completed_at_ms", lastSuccessfulReconciliationCompletedAtMs)
            .put("last_reconciliation_result", lastReconciliationResult)
            .put("last_reconciliation_lock_wait_ms", lastReconciliationLockWaitMs)
            .put("last_reconciliation_lock_wait_failure", lastReconciliationLockWaitFailure ?: JSONObject.NULL)
            .put("last_rest_reconcile_ms", lastRestReconcileMs)
            .put("execution_state_contract", JSONObject()
                .put("version", 1)
                .put("state", displayState)
                .put("execution_enabled", enabled)
                .put("reconciliation_required", reconcileRequired)
                .put("user_stream_sync_required", userStreamSyncRequired)
                .put("kill_switch_latched", killLatched))
            .put(
                "positions",
                JSONArray().apply {
                    positionList().forEach {
                        put(
                            JSONObject()
                                .put("symbol", it.symbol)
                                .put("qty", it.qty)
                                .put("entry", it.entry)
                                .put("stop", it.stop)
                                .put("take", it.take)
                                .put("risk_pct", it.riskPct)
                                .put("oco_list_id", it.ocoListId)
                                .put("oco_list_client_id", it.ocoListClientId)
                                .put("entry_order_id", it.entryOrderId)
                                .put("entry_client_order_id", it.entryClientOrderId)
                                .put("opened_at", it.openedAt)
                        )
                    }
                }
            )
            .put("last_order", lastOrder ?: JSONObject.NULL)
            .put(
                "auth_configured",
                key().isNotBlank() && secret().isNotBlank()
            )
    }

    fun configure(j: JSONObject): JSONObject =
        configure(j.optString("api_key"), j.optString("api_secret"))

    fun configure(apiKey: String, apiSecret: String): JSONObject {
        val newKey = apiKey.trim()
        val newSecret = apiSecret.trim()

        if (running) {
            error(
                "Stop the bot before changing Binance credentials."
            )
        }

        if (
            positions.isNotEmpty() &&
            (newKey != key() || newSecret != secret())
        ) {
            error(
                "Stop/reconcile the bot before changing Binance credentials."
            )
        }

        require(
            newKey.isNotBlank() &&
                newSecret.isNotBlank()
        ) {
            "API Key and API Secret are required"
        }

        val oldKey = key()
        val oldSecret = secret()
        val changed = oldKey != newKey || oldSecret != newSecret
        val existingIdentity = oldKey.isNotBlank() && oldSecret.isNotBlank()

        if (changed) {
            // Never let a missing/unreadable old Keystore value (oldKey="")
            // silently reassign a still-present SQLite financial journal
            // or a durable conditional-entry campaign to another account.
            // Account provenance is NOT recoverable from an empty API key.
            check(!auditStore.hasUnscopedHistoricalFinancialRows()) {
                "CREDENTIAL_ROTATION_ACCOUNT_JOURNAL_UNSCOPED: export and migrate old account financial history before rotating keys"
            }
            check(pendingEntries.isEmpty() && positions.isEmpty()) {
                "CREDENTIAL_ROTATION_LOCAL_EXPOSURE_UNRESOLVED"
            }
            val oldIntents=futuresCampaignCoordinator.intentsSnapshot()
            check((0 until oldIntents.length()).none { index ->
                val row=oldIntents.optJSONObject(index)
                row==null || isEntryCampaignReserved(row,oldIntents)
            }) { "CREDENTIAL_ROTATION_DURABLE_CAMPAIGN_UNRESOLVED" }
        }
        if (changed && existingIdentity) {
            // A local FLAT UI is not evidence the OLD Binance account is
            // safe: an old STOP entry can fill after the key was switched.
            check(!auditStore.hasPendingPrivateUserEvents(futuresApiKeyFingerprint(oldKey))) {
                "CREDENTIAL_ROTATION_PRIVATE_EVENT_INBOX_PENDING"
            }
            // Signed old-account GETs are mandatory, even while the engine
            // is stopped. Check BOTH sides of open-order snapshots to catch
            // a conditional order filling during the proof window.
            val oldAdapter=BinanceUsdMFuturesTestnetAdapter(oldKey,oldSecret,http)
            oldAdapter.serverTime()
            oldAdapter.requireOneWayMode()
            val first=oldAdapter.positions()
            val standard=oldAdapter.allOpenOrders()
            val conditional=oldAdapter.allOpenAlgoOrders()
            val second=oldAdapter.positions()
            check(futuresOldAccountHasNoExposure(first,standard,conditional,second)) {
                "CREDENTIAL_ROTATION_OLD_BINANCE_ACCOUNT_NOT_SIGNED_FLAT"
            }
        }

        // Existing working identity must never be silently replaced by a
        // possibly incorrect or offline key. With an EMPTY vault, however,
        // the operator must be able to save a new encrypted credential even
        // when Binance is temporarily unreachable after phone reboot.
        var account: JSONObject? = null
        var validationError: String? = null
        try {
            val futures = BinanceUsdMFuturesTestnetAdapter(newKey, newSecret, http)
            futures.serverTime()
            account = futures.account()
            futures.requireOneWayMode()
        } catch (x: Exception) {
            validationError = safeDiagnosticText(x.message ?: x.javaClass.simpleName)
            if (existingIdentity && changed) {
                throw IllegalStateException(
                    "Existing Binance credentials kept; replacement could not be verified. " +
                        "Futures Demo: $validationError", x
                )
            }
        }

        // A single durable commit replaces the asynchronous apply()/rollback
        // race, where a failed REST request could erase freshly typed keys.
        check(prefs.edit().putString("api_key", newKey)
            .putString("api_secret", newSecret).commit()) {
            "Encrypted Binance credentials could not be written to device storage"
        }
        val persisted = key() == newKey && secret() == newSecret
        check(persisted) {
            "Encrypted Binance credentials did not survive immediate read-back"
        }
        if (validationError != null) {
            restAccountReady = false
            restAccountLastError = "Credentials stored; exchange verification pending: $validationError"
            // New exposure remains blocked until signed account and position
            // reconciliation succeeds. Do not erase the only saved credentials.
            reconcileRequired = true
            check(persistSafetyFlag("reconcile_required", true)) {
                "Credentials saved but SQLite reconciliation fence could not be written"
            }
        } else {
            val authenticatedAccount = checkNotNull(account)
            if (!updateCachedFuturesAccount(authenticatedAccount)) {
                // A malformed/temporarily incomplete signed account response
                // is a failed TRADING preflight, not evidence that encrypted
                // credential persistence failed after a verified commit.
                validationError = "Signed Futures account balances are incomplete"
                restAccountReady = false
                reconcileRequired = true
                persistSafetyFlag("reconcile_required", true)
            } else {
                restLastError = null
            }
        }
        return JSONObject()
            .put("configured", true)
            .put("saved_to_encrypted_storage", true)
            .put("testnet", true)
            .put("standalone", true)
            .put("account_type", "USD_M_FUTURES")
            .put("validation", if (validationError == null)
                "FUTURES_CREDENTIALS_AND_ONE_WAY_MODE_PASS"
                else "PENDING_EXCHANGE_VERIFICATION")
            .put("validation_detail", validationError ?: JSONObject.NULL)
            .put("read_back_verified", persisted)
            .put("execution_enabled", false)
            .put("execution_blocker", if (validationError == null)
                "start_required_for_local_Futures_reconciliation_and_scanner"
                else "CREDENTIALS_SAVED_BUT_EXCHANGE_RECONCILIATION_REQUIRED")
    }

    @Synchronized
    fun clear(): JSONObject {
        check(!running) { "Stop the Futures runtime before deleting credentials" }
        val oldKey=key()
        val oldSecret=secret()
        check(oldKey.isBlank()==oldSecret.isBlank()) {
            "CREDENTIAL_CLEAR_KEYSTORE_IDENTITY_INCOMPLETE"
        }
        // No local state or cached UI can assert that an old Binance STOP
        // entry, position or private fill has disappeared. Loss of the old key
        // MUST NOT silently delete a reserved durable campaign identity.
        check(pendingEntries.isEmpty() && positions.isEmpty()) {
            "CREDENTIAL_CLEAR_LOCAL_POSITION_OR_ORDER_UNRESOLVED"
        }
        val intents=futuresCampaignCoordinator.intentsSnapshot()
        check((0 until intents.length()).none { i ->
            val row=intents.optJSONObject(i)
            row==null || isEntryCampaignReserved(row,intents)
        }) { "CREDENTIAL_CLEAR_DURABLE_CAMPAIGN_UNRESOLVED" }

        fun verifyOldAccountFlat() {
            if(oldKey.isBlank()) {
                check(intents.length()==0 && !auditStore.hasUnscopedHistoricalFinancialRows()) {
                    "CREDENTIAL_CLEAR_MISSING_OLD_KEY_WITH_UNSCOPED_HISTORY"
                }
                return
            }
            check(!auditStore.hasPendingPrivateUserEvents(futuresApiKeyFingerprint(oldKey))) {
                "CREDENTIAL_CLEAR_PRIVATE_INBOX_PENDING"
            }
            val adapter=BinanceUsdMFuturesTestnetAdapter(oldKey,oldSecret,http)
            adapter.serverTime()
            adapter.requireOneWayMode()
            val before=adapter.positions()
            val standard=adapter.allOpenOrders()
            val conditional=adapter.allOpenAlgoOrders()
            val after=adapter.positions()
            check(futuresOldAccountHasNoExposure(before,standard,conditional,after)) {
                "CREDENTIAL_CLEAR_OLD_ACCOUNT_NOT_SIGNED_FLAT"
            }
        }
        verifyOldAccountFlat()
        // The old clear() IGNORED the returned stopped=false and wiped the
        // last usable API key even after uncertain order cancellation.
        val stopped=stop()
        check(stopped.optBoolean("stopped",false)) {
            "CREDENTIAL_CLEAR_RUNTIME_STOP_UNVERIFIED: "+stopped.optString("reason")
        }
        // Binance conditional entries can fill during shutdown: require a
        // second independent signed account-wide proof after stop() as well.
        verifyOldAccountFlat()
        // Keep terminal financial campaign history and v8 execution rows as
        // forensic evidence. Clearing credentials is not consent to delete
        // signed fill/STOP ledger identities.
        check(executionStore.writeRuntimeState("[]", "[]")) {
            "SQLite clear failed; persisted Futures state was preserved"
        }
        check(prefs.edit().remove("api_key").remove("api_secret")
            .remove("positions_json").remove("pending_entries_json")
            .remove("futures_campaign_intents_v2")
            .putBoolean("auto_run", false).commit()) {
            "CREDENTIAL_CLEAR_ENCRYPTED_PREFERENCES_COMMIT_FAILED"
        }
        candidates = JSONArray()
        primaryCandles = emptyList()
        scanSymbols = mutableListOf()
        cachedFuturesPositionEnvelope = null
        futuresPositionSnapshotLastAttemptMs = 0L
        futuresPositionSnapshotRefreshError = null
        liveUsdtBalance = 0.0
        liveUsdtBalanceKnown = false
        liveFuturesEquity = 0.0
        restAccountReady = false
        restAccountLastError = null
        futuresAccountSnapshotUpdatedAtMs = 0L
        futuresAccountSnapshotLastAttemptMs = 0L
        futuresAccountSnapshotRefreshError = null
        historyReady = false
        historyWarmupRunning = false
        historyState = "IDLE"
        historyLastError = null
        lastError = null
        clearReconcileRequired()
        return JSONObject().put("configured", false).put("cleared", true)
    }

    @Synchronized
    fun start(): JSONObject {
        require(key().isNotBlank() && secret().isNotBlank()) {
            "Configure Binance USD-M Futures Testnet credentials first"
        }
        if (running && worker?.isAlive==true) return JSONObject().put("started", false).put("reason", "already_running")
        if(running) {
            // This synchronized start cannot race another start's initialization.
            // A dead worker cannot be accepted as an already-running monitor.
            running=false
            ++runtimeGeneration
        }

        // Reconciliation is allowed to run under a persisted kill latch because it
        // only queries exchange state and performs explicitly owned protection cleanup.
        // A failed reconciliation must block entries, not prevent read-only market
        // streams and history from starting; otherwise the operator cannot diagnose or
        // repair the state that caused the latch.
        var startupBlocker: String? = null
        val reconciliationAttempt = runCatching {
            reconcileFuturesThroughDoor(
                "STARTUP_RECONCILIATION",
                allowStopped = true,
                allowKillLatched = true
            )
        }
        val reconciliation = reconciliationAttempt.getOrNull()
        if (reconciliation == null || !reconciliation.optBoolean("ok", false)) {
            reconcileRequired = true
            val persisted = persistSafetyFlag("reconcile_required", true)
            val failure = when {
                reconciliationAttempt.isFailure -> reconciliationAttempt.exceptionOrNull()?.message
                    ?: reconciliationAttempt.exceptionOrNull()?.javaClass?.simpleName
                    ?: "Futures reconciliation threw an unknown exception"
                reconciliation != null -> reconciliation.optString("blocker", "Futures reconciliation failed")
                    .ifBlank { "Futures reconciliation failed" }
                else -> "Futures reconciliation returned no result"
            }
            startupBlocker = if (persisted) failure
                else "$failure; additionally failed to persist reconciliation safety latch"
            lastError = startupBlocker
            scannerState = "BLOCKED_FUTURES_RECONCILIATION"
            scannerError = startupBlocker
            stateMachine.force(
                if (killLatched) TradingState.KILL_SWITCH_LATCHED else TradingState.RECONCILE_REQUIRED,
                startupBlocker ?: failure
            )
        } else if (!persistSafetyFlag("reconcile_required", false)) {
            reconcileRequired = true
            val blocker = "SQLite could not persist the cleared reconciliation latch"
            startupBlocker = blocker
            lastError = blocker
            scannerState = "BLOCKED_FUTURES_RECONCILIATION"
            scannerError = blocker
            stateMachine.force(
                if (killLatched) TradingState.KILL_SWITCH_LATCHED else TradingState.RECONCILE_REQUIRED,
                blocker
            )
        } else {
            reconcileRequired = false
        }

        // Account failure also blocks execution, but must not strand local history
        // warmup or market streams. Keep the runtime in safe-monitoring mode so the
        // cockpit can display the actual REST/account error and recovery can retry.
        try {
            val account = futuresCampaignCoordinator.accountSnapshot()
            if (!updateCachedFuturesAccount(account)) {
                restAccountReady = false
                val reason = restAccountLastError
                    ?: "Futures account balance/equity fields failed validation"
                startupBlocker = startupBlocker ?: reason
                scannerState = "BLOCKED_ACCOUNT"
                scannerError = reason
                lastError = reason
            }
        } catch (x: Exception) {
            restAccountReady = false
            restAccountLastError = x.message ?: x.javaClass.simpleName
            val reason = "Futures account request failed before Runtime start: $restAccountLastError"
            startupBlocker = startupBlocker ?: reason
            scannerState = "BLOCKED_ACCOUNT"
            scannerError = reason
            lastError = reason
        }

        // Explicit START persists the user's request to keep local monitoring alive.
        // The independent kill/reconciliation/account gates remain authoritative and
        // no failed startup check is interpreted as permission to place an entry.
        if (!prefs.edit().putBoolean("auto_run", true).commit()) {
            prefs.edit().putBoolean("auto_run", false).commit()
            val blocker = "Could not persist the explicit Runtime auto-run preference"
            lastError = blocker
            scannerState = "FAILED"
            scannerError = blocker
            stateMachine.force(TradingState.RECONCILE_REQUIRED, blocker)
            throw IllegalStateException(blocker)
        }
        stateMachine.force(
            when {
                killLatched -> TradingState.KILL_SWITCH_LATCHED
                reconcileRequired -> TradingState.RECONCILE_REQUIRED
                else -> when (futuresCampaignCoordinator.state) {
                    NativeFuturesCampaignCoordinator.State.ENTRY_PENDING -> TradingState.ENTRY_PENDING
                    NativeFuturesCampaignCoordinator.State.OPEN_PROTECTED -> TradingState.PROTECTED
                    NativeFuturesCampaignCoordinator.State.POSITION_UNPROTECTED,
                    NativeFuturesCampaignCoordinator.State.RECONCILE_REQUIRED -> TradingState.RECONCILE_REQUIRED
                    else -> TradingState.READY_FLAT
                }
            },
            startupBlocker ?: if (killLatched) {
                "Kill switch latched; runtime started for safe monitoring only"
            } else if (reconcileRequired) {
                "Futures reconciliation unresolved; runtime started for safe monitoring only"
            } else {
                "USD-M Futures account reconciliation checked on Android"
            }
        )
        val generation = ++runtimeGeneration
        running = true
        startDeviceWaveReplay(generation)
        // Independent reconciliation/account gates block entries. Only an explicit
        // kill latch needs to force the pause flag during safe monitoring.
        paused = killLatched || prefs.getBoolean("operator_entries_paused", false) ||
            prefs.getBoolean("risk_daily_baseline_auto_paused", false)
        // The Futures Demo market stream is a live execution prerequisite. REST remains
        // authoritative for recovery and account/position reconciliation.
        marketSocket?.close(1000, "Restart USD-M Futures market stream")
        marketSocket = null
        marketSocketConnected = false
        marketSocketLastEventMs = 0L
        marketSocketStartedMs = 0L
        marketReconnectRequested = false
        publicSocket?.close(1000, "Restart USD-M Futures public stream")
        publicSocket = null
        publicSocketConnected = false
        publicSocketLastEventMs = 0L
        publicSocketStartedMs = 0L
        publicReconnectRequested = false
        startMarketDataStream()
        startPublicDataStream()
        // Restart the Futures private event stream; its onConnection callback
        // reconciles open orders, positions and protection before entries are unlocked.
        userStream.stop()
        userStreamConnected = false
        userStreamSyncRequired = true
        userStream.start()
        historyReady = false
        readOnlyH1Ready = false
        h1HistoryReadyCount = 0
        optionalContextHistoryReady = false
        historyState = "LOADING"
        historyLastError = null
        scannerState = "WAITING_FOR_HISTORY"
        scannerError = null
        scanRunId = ""
        scanRetryAfterReconciliation = false
        scanProgressSymbols = 0
        warmCoreHistoryAsync(generation)

        lastWorkerLoopElapsedMs=0L
        worker = Thread {
            try {
                while (running && generation == runtimeGeneration) {
                    lastWorkerLoopElapsedMs=android.os.SystemClock.elapsedRealtime()
                    try {
                        repairStaleMarketStreams()
                        // If the bounded financial actor rejected a wake-up, SQLite
                        // still contains the pending event. Do not depend on a
                        // FUTURE private WS message to resume that durable work.
                        // Read-only retry runs at most once per ten seconds and
                        // never makes an unsigned order-state assertion.
                        val elapsedForInbox = android.os.SystemClock.elapsedRealtime()
                        if (shouldRetryDurablePrivateInboxDrain(
                                active = running,
                                drainScheduled = privateEventDrainScheduled.get(),
                                nowElapsedMs = elapsedForInbox,
                                lastAttemptElapsedMs = lastDurableInboxDrainRetryElapsedMs
                            )) {
                            lastDurableInboxDrainRetryElapsedMs = elapsedForInbox
                            val fingerprint = runCatching { futuresApiKeyFingerprint(key()) }.getOrNull()
                            if (fingerprint != null) {
                                val pending = runCatching {
                                    auditStore.hasPendingPrivateUserEvents(fingerprint)
                                }.getOrNull()
                                if (pending == true) schedulePrivateEventDrain()
                                if (pending == null) {
                                    userStreamSyncRequired = true
                                    setReconcileRequired("PRIVATE_INBOX_PENDING_CHECK_FAILED")
                                }
                            }
                        }
                        // A connected private stream can still be unsynchronized after a
                        // transient REST/Execution-Door failure. Retry reconciliation with
                        // bounded backoff instead of leaving the runtime permanently blocked
                        // until another socket reconnect happens. The gate remains fail-closed.
                        if (userStreamConnected && userStreamSyncRequired && !futuresStreamReconcileRunning) {
                            scheduleFuturesStreamReconciliation("automatic sync retry")
                        }

                        // Establish the UTC daily-loss baseline independently of signals.
                        // Never serialize H1 discovery/UI behind signed account/income requests.
                        // Missing provenance blocks new entries, not existing-position management.
                        if (shouldRetryDailyRiskBaseline(
                                running = running,
                                paused = paused,
                                killLatched = killLatched,
                                reconcileRequired = reconcileRequired,
                                accountReady = restAccountReady,
                                userStreamConnected = userStreamConnected,
                                userStreamSyncRequired = userStreamSyncRequired,
                                baselineReady = dailyRiskBaselineReady()
                            )) {
                            scheduleDailyRiskBaselinePreflight()
                        }

                        if (!historyReady && !historyWarmupRunning &&
                            System.currentTimeMillis()-historyWarmupLastStartedMs >= historyWarmupRetryIntervalMs) {
                            warmCoreHistoryAsync(generation)
                        }
                        // The H1 read-only scanner works as soon as ONE
                        // decision frame is ready. Each automatic entry still
                        // needs its own exact, current durable H1 evidence and
                        // all account-wide financial/transport safety gates.
                        if(readOnlyH1Ready) {
                            schedulePersistentHistoryBackfill(generation)
                            requestScan()
                        } else {
                            scannerState = "WAITING_FOR_HISTORY"
                            scannerError = historyLastError ?: "Waiting for the first closed H1 working set"
                        }
                        // Protection scheduling is owned by the independent P0 lane.
                    } catch (x: Exception) {
                        lastError = x.javaClass.simpleName + ": " + (x.message ?: "")
                    }
                    try { Thread.sleep(1_000L) } catch (_: InterruptedException) { break }
                }
            } finally {
                if (running && generation == runtimeGeneration) {
                    lastWorkerLoopElapsedMs=0L
                    running = false
                    protectionSupervisor.stop()
                    scannerState = "FAILED"
                    scannerError = "Runtime worker exited unexpectedly"
                    lastError = "Runtime worker exited unexpectedly; scheduling safe recovery"
                    stateMachine.force(TradingState.STOPPED, lastError ?: "Runtime worker exited unexpectedly")
                    scheduleUnexpectedWorkerRecovery(generation, lastError ?: "Runtime worker exited unexpectedly")
                }
            }
        }.apply {
            isDaemon = true
            name = "williams-futures-native-engine"
            start()
        }
        lastProtectionSupervisorAttemptMs=0L
        protectionSupervisor.start(generation)
        // A newly started monitoring worker proves the Android runtime can
        // initialize again. Execution gates remain separate and fail-closed.
        RuntimeServiceState.refreshLease?.invoke()
        RuntimeStartupEvidence.clear(context)
        // Resume any private events that were durably received before a prior
        // process death. The user stream remains unsynchronized until signed REST.
        schedulePrivateEventDrain()
        return JSONObject()
            .put("started", true)
            .put("exchange", "BINANCE_USDM_FUTURES_TESTNET")
            .put("execution_mode", "AUTONOMOUS_ANDROID")
            .put("timeframe", "1h")
            .put("direction_support", JSONArray().put("LONG").put("SHORT"))
            .put(
                "startup_state",
                if (killLatched || reconcileRequired || !restAccountReady) {
                    "SAFE_MONITORING_BLOCKED"
                } else {
                    "LOADING_CLOSED_FUTURES_HISTORY"
                }
            )
            .put("startup_blocker", startupBlocker ?: JSONObject.NULL)
            .put("kill_switch_latched", killLatched)
            .put("futures_reconciliation", reconciliation ?: JSONObject().put("ok", false).put("blocker", startupBlocker ?: "no result"))
            .put("execution_ready", executionReady())
            .put("execution_blockers", JSONArray(executionBlockers()))
            .put("interval_seconds", 10)
    }

    fun blockNewEntries(): JSONObject {
        killLatched = true
        paused = true
        check(persistSafetyFlag("kill_latched", true)) { "Cannot persist emergency entry block; entries remain blocked in memory" }
        val result = stopNewEntries()
        runCatching { auditStore.recordCockpitEvent("CONTROL", state = "EMERGENCY_ENTRY_BLOCK", detail = "Existing positions remain managed; explicit reset required") }
        return result.put("kill_switch_latched", true).put("reason", "Новые входы аварийно заблокированы. Сопровождение открытых позиций сохранено.")
    }

    fun stopNewEntries(): JSONObject {
        paused = true
        check(prefs.edit().putBoolean("operator_entries_paused", true).commit()) {
            "Cannot persist new-entry pause; monitoring continues"
        }
        val cancellation = if (key().isNotBlank() && secret().isNotBlank()) runCatching {
            withCampaignMutation("FUTURES_ACCOUNT", "OPERATOR_SUSPEND_ENTRIES",
                allowPaused = true, allowStopped = true, allowKillLatched = true,
                allowReconcileRequired = true, waitForDoorMs = 50_000L) {
                futuresCampaignCoordinator.cancelPendingEntries("OPERATOR_SUSPEND_ENTRIES")
            }
        }.getOrElse { JSONObject().put("ok", false).put("error", safeDiagnosticText(it.message.orEmpty())) }
        else JSONObject().put("ok", false).put("error", "Credentials unavailable")
        if (!cancellation.optBoolean("ok")) {
            reconcileRequired = true
            persistSafetyFlag("reconcile_required", true)
        }
        runCatching { auditStore.recordCockpitEvent("CONTROL", state = "ENTRIES_SUSPENDED",
            detail = "Pending cancellation confirmed=" + cancellation.optBoolean("ok") + "; monitoring_running=" + running) }
        return JSONObject().put("stopped", false).put("paused", true).put("monitoring_running", running)
            .put("pending_cancellation_confirmed", cancellation.optBoolean("ok"))
            .put("reason", "Новые входы остановлены; сопровождение позиций продолжается")
    }

    fun stop(): JSONObject {
        paused = true
        check(prefs.edit().putBoolean("operator_entries_paused", true).commit()) { "Cannot persist shutdown entry fence" }
        val cancellation = if (key().isNotBlank() && secret().isNotBlank()) {
            runCatching {
                withCampaignMutation(symbol = "FUTURES_ACCOUNT", purpose = "RUNTIME_STOP_CANCEL_PENDING",
                    allowPaused = true, allowStopped = true, allowKillLatched = true,
                    allowReconcileRequired = true, waitForDoorMs = 50_000L) {
                    val result = futuresCampaignCoordinator.cancelPendingEntries("RUNTIME_STOP")
                    val positions = futuresCampaignCoordinator.positionsSnapshot()
                    val intents = futuresCampaignCoordinator.intentsSnapshot()
                    val safe = canShutdownFuturesRuntime(result.optBoolean("ok"), positions, intents)
                    if (safe) {
                        // Fence queued mutations before releasing the account-wide door.
                        running = false
                        ++runtimeGeneration
                    }
                    result.put("flat_confirmed", safe)
                }
            }.getOrElse { JSONObject().put("ok", false).put("error", safeDiagnosticText(it.message.orEmpty())) }
        } else {
            val localEmpty = runCatching { futuresCampaignCoordinator.intentsSnapshot().length() == 0 }.getOrDefault(false)
            JSONObject().put("ok", localEmpty).put("flat_confirmed", localEmpty)
        }
        if (!cancellation.optBoolean("ok") || !cancellation.optBoolean("flat_confirmed")) {
            runCatching { auditStore.recordCockpitEvent("CONTROL", state = "SHUTDOWN_REFUSED", detail = "Position or pending order exists, or Binance state is unknown; monitoring preserved") }
            return JSONObject().put("stopped", false).put("monitoring_running", running)
                .put("reason", "Полное выключение запрещено: есть позиция, ожидающая заявка или состояние Binance неизвестно. Сопровождение сохранено.")
        }
        ++runtimeGeneration
        running = false
        protectionSupervisor.stop()
        deviceWaveReplayTask?.cancel(false)
        deviceWaveReplayState="STOPPED"
        paused = false
        runCatching { auditStore.recordCockpitEvent("CONTROL", state = "SHUTDOWN_CONFIRMED", detail = "Pending entries canceled and account flat confirmed after cancellation") }
        marketSocket?.close(1000, "Williams stopped")
        marketSocket = null
        marketSocketConnected = false
        marketSocketLastEventMs = 0L
        marketSocketStartedMs = 0L
        marketReconnectRequested = false
        publicSocket?.close(1000, "Williams stopped")
        publicSocket = null
        publicSocketConnected = false
        publicSocketLastEventMs = 0L
        publicSocketStartedMs = 0L
        publicReconnectRequested = false
        userStream.stop()
        userStreamConnected = false
        userStreamSyncRequired = true
        if (!prefs.edit().putBoolean("auto_run", false).commit()) {
            lastError = "Runtime stopped locally, but auto-run OFF could not be committed to preferences"
            persistSafetyFlag("reconcile_required", true)
            reconcileRequired = true
        }
        worker?.interrupt()
        worker = null
        scanning = false
        scannerState = "STOPPED"
        scannerError = null
        historyReady = false
        readOnlyH1Ready = false
        h1HistoryReadyCount = 0
        optionalContextHistoryReady = false
        historyState = "STOPPED"
        historyLastError = null
        activeHistoryTasks.forEach { it.cancel(true) }
        activeHistoryTasks.clear()
        historyBackfillExecutor.purge()
        adaptiveWaveFetchExecutor.queue.clear()

        RuntimeServiceState.refreshLease?.invoke()
        return JSONObject().put("stopped", true).put("state", "STOPPED")
            .put("pending_entry_cancellation", cancellation)
            .put("reconcile_required", reconcileRequired)
            .put("warning", lastError ?: JSONObject.NULL)
    }

    @Synchronized
    fun kill(): JSONObject {
        killLatched = true
        paused = true
        running = false
        deviceWaveReplayTask?.cancel(false)
        deviceWaveReplayState="STOPPED"
        val killLatchPersisted = persistSafetyFlag("kill_latched", true)
        if (!killLatchPersisted) {
            reconcileRequired = true
            persistSafetyFlag("reconcile_required", true)
        }
        prefs.edit().putBoolean("auto_run", false).commit()
        worker?.interrupt()
        worker = null
        marketSocket?.close(1000, "USD-M Futures kill switch")
        marketSocket = null
        marketSocketConnected = false
        publicSocket?.close(1000, "USD-M Futures kill switch")
        publicSocket = null
        publicSocketConnected = false
        userStream.stop()
        userStreamConnected = false
        userStreamSyncRequired = true

        val errors = mutableListOf<String>()
        if (!killLatchPersisted) {
            errors += "kill-switch latch could not be durably confirmed in SQLite"
        }

        // Classify exposure before canceling intents. Terminal campaign history must
        // never be revived as ownership evidence for an unrelated/manual live position.
        val ownershipReconciliation = runCatching {
            reconcileFuturesThroughDoor(
                "KILL_SWITCH_PRE_CLOSE_RECONCILIATION",
                allowStopped = true,
                allowKillLatched = true
            )
        }.getOrElse {
                JSONObject().put("ok", false).put("error", it.message ?: it.javaClass.simpleName)
            }
        val ownershipVerified = ownershipReconciliation.optBoolean("ok", false)
        if (!ownershipVerified) {
            errors += "pre-close Futures ownership/protection reconciliation failed; no position is auto-closed: " +
                ownershipReconciliation.optString(
                    "blocker",
                    ownershipReconciliation.optString("error", "unknown exchange state")
                )
            reconcileRequired = true
            persistSafetyFlag("reconcile_required", true)
        }

        val cancellation = runCatching {
            withCampaignMutation(
                symbol = "FUTURES_ACCOUNT",
                purpose = "KILL_SWITCH_CANCEL_PENDING",
                allowPaused = true,
                allowStopped = true,
                allowKillLatched = true,
                allowReconcileRequired = true,
                waitForDoorMs = 50_000L
            ) {
                futuresCampaignCoordinator.cancelPendingEntries("KILL_SWITCH")
            }
        }.getOrElse {
            JSONObject().put("ok", false).put("error", it.message ?: it.javaClass.simpleName)
        }
        if (!cancellation.optBoolean("ok", false)) {
            errors += "pending entry cancellation unresolved: " +
                cancellation.optString("blocker", cancellation.optString("error", "unknown exchange state"))
            reconcileRequired = true
            persistSafetyFlag("reconcile_required", true)
        }

        val rows = runCatching { futuresCampaignCoordinator.positionsSnapshot() }.getOrElse {
            errors += "Futures position query: " + (it.message ?: it.javaClass.simpleName)
            JSONArray()
        }
        for (i in 0 until rows.length()) {
            val row = rows.optJSONObject(i)
                ?: throw IllegalStateException("Malformed Binance Futures position row during kill switch")
            val symbol = row.optString("symbol").uppercase(Locale.US)
            if (symbol !in coreSymbols) continue
            val signedQty = row.optString("positionAmt").toDoubleOrNull()
                ?: throw IllegalStateException("Malformed Binance Futures position amount for $symbol during kill switch")
            if (signedQty == 0.0) continue
            val direction = if (signedQty > 0.0) NativeFuturesCampaignCoordinator.Direction.LONG
                else NativeFuturesCampaignCoordinator.Direction.SHORT
            if (!ownershipVerified ||
                !futuresCampaignCoordinator.isManagedOpenPosition(symbol, direction)
            ) {
                errors += "$symbol: live Futures position has no confirmed active Williams campaign/protective stop; position left untouched"
                reconcileRequired = true
                persistSafetyFlag("reconcile_required", true)
                continue
            }
            try {
                val rules = symbolFilters(symbol)
                val exchangeQtyText = row.optString("positionAmt")
                val closeQty = fullMarketCloseQuantity(exchangeQtyText, rules)
                val cid = ("W2K_" + symbol.take(8) + "_" + System.nanoTime().toString(16).takeLast(12)).take(36)
                val result = withCampaignMutation(
                    symbol = symbol,
                    purpose = "KILL_SWITCH_CLOSE",
                    allowPaused = true,
                    allowStopped = true,
                    allowKillLatched = true,
                    allowReconcileRequired = ownershipVerified,
                    waitForDoorMs = 10_000L
                ) {
                    futuresCampaignCoordinator.closePosition(
                        symbol, direction, closeQty, cid, "KILL_SWITCH"
                    )
                }
                if (!result.optBoolean("ok", false)) errors += "$symbol: " + result.optString("blocker", result.optString("error"))
            } catch (x: Exception) {
                errors += "$symbol: " + (x.message ?: x.javaClass.simpleName)
            }
        }
        val reconciliation = runCatching {
            reconcileFuturesThroughDoor(
                "KILL_SWITCH_FINAL_RECONCILIATION",
                allowStopped = true,
                allowKillLatched = true
            )
        }.getOrElse {
            JSONObject().put("ok", false).put("error", it.message ?: it.javaClass.simpleName)
        }
        // P0: KILL shuts down new risk, but it must NOT shut down the only
        // Android REST/WS STOP supervisor if any live position or conditional
        // order remains, or Binance's signed read is unavailable. Previous
        // code stopped the worker and auto-run BEFORE attempting the close:
        // an unowned position survived while no monitor could recover its SL.
        // Only two independent signed flat snapshots AND empty standard/algo
        // order books permit monitoring to remain fully stopped.
        val flatProof=runCatching {
            futuresCampaignCoordinator.signedFlatForMonitoringShutdown()
        }
        val signedFlat=flatProof.getOrDefault(false)
        var monitoringResumed=false
        if(!signedFlat) {
            reconcileRequired=true
            persistSafetyFlag("reconcile_required",true)
            val restore=runCatching {
                // START under a persisted kill latch is MONITOR-ONLY. It
                // restores account-wide signed reconciliation, private WS
                // and Foreground Service lease while entries stay forbidden.
                start()
            }
            monitoringResumed=restore.getOrNull()?.optBoolean("started",false)==true ||
                running && worker?.isAlive==true
            if(!monitoringResumed) {
                errors += "KILL_MONITOR_RECOVERY_FAILED: " +
                    safeDiagnosticText(restore.exceptionOrNull()?.message
                        ?: "monitor worker could not be confirmed")
            }
            errors += "KILL_EXCHANGE_NOT_SIGNED_FLAT: kill latched, new entries blocked; " +
                "live position/STOP monitoring " +
                if(monitoringResumed) "resumed" else "NOT VERIFIED"
        }
        stateMachine.force(TradingState.KILL_SWITCH_LATCHED,
            if(signedFlat) "USD-M Futures kill switch; signed-flat account, monitoring stopped"
            else "USD-M Futures kill switch; exchange exposure unresolved, monitor-only runtime")
        val success = errors.isEmpty() && reconciliation.optBoolean("ok", false) && signedFlat
        lastError = if (success) "KILL_SWITCH: signed-flat Futures account; trading remains latched OFF"
            else "KILL_SWITCH: unresolved exchange close/reconciliation; " +
                if(monitoringResumed) "STOP supervision monitor-only" else "signed safety monitoring NOT VERIFIED"
        return JSONObject().put("killed", true).put("latched", true)
            .put("exchange", "BINANCE_USDM_FUTURES_TESTNET").put("state", "KILL_SWITCH_LATCHED")
            .put("signed_flat_confirmed",signedFlat)
            .put("monitoring_running",running && worker?.isAlive==true)
            .put("monitoring_resumed_after_unresolved_exposure",monitoringResumed)
            .put("errors", JSONArray(errors)).put("ownership_reconciliation", ownershipReconciliation)
            .put("pending_entry_cancellation", cancellation)
            .put("futures_reconciliation", reconciliation)
    }

    fun resetKillSwitch(): JSONObject {
        require(!running) {
            "Stop the bot before resetting the kill switch."
        }
        val recovery = recover()
        require(recovery.optBoolean("recovered", false) && !reconcileRequired) {
            "Futures exchange reconciliation is still required."
        }
        val positions = futuresCampaignCoordinator.positionsSnapshot()
        val hasOpenPosition = (0 until positions.length()).any { i ->
            val row = positions.optJSONObject(i)
                ?: throw IllegalStateException("Malformed Binance Futures position row during kill-switch reset")
            val amount = row.optString("positionAmt").toDoubleOrNull()
                ?: throw IllegalStateException("Malformed Binance Futures position amount during kill-switch reset")
            kotlin.math.abs(amount) > 0.0
        }
        require(!hasOpenPosition) {
            "Kill switch reset refused: Binance Futures still reports an open position."
        }
        val intents = futuresCampaignCoordinator.intentsSnapshot()
        val hasPendingOrder = (0 until intents.length()).any { i ->
            val row = intents.optJSONObject(i) ?: return@any true
            isEntryCampaignReserved(row,intents) ||
                row.optString("exchange_status").uppercase(Locale.US) in setOf(
                    "SUBMISSION_UNKNOWN", "CANCEL_SUBMISSION_UNKNOWN", "EXIT_PENDING",
                    "EXIT_TERMINAL_POSITION_OPEN"
                )
        }
        require(!hasPendingOrder && futuresCampaignCoordinator.state == NativeFuturesCampaignCoordinator.State.READY) {
            "Kill switch reset refused: pending or unresolved Futures intent remains."
        }
        check(persistSafetyFlag("kill_latched", false)) {
            "SQLite could not persist kill-switch reset; kill switch remains latched"
        }
        killLatched = false
        paused = false
        stateMachine.force(TradingState.READY_FLAT, "Futures account flat and kill switch reset")
        lastError = null
        return JSONObject()
            .put("reset", true)
            .put("state", stateName())
    }

    fun pause(): JSONObject {
        paused = true
        check(prefs.edit().putBoolean("operator_entries_paused", true).commit()) { "Pause persistence failed" }
        runCatching { auditStore.recordCockpitEvent("CONTROL", state = "SEARCH_PAUSED", detail = "Position management remains active; resting entries remain on Binance") }
        return JSONObject().put("paused", true)
    }

    fun resume(): JSONObject {
        check(prefs.edit().putBoolean("operator_entries_paused", false).commit()) { "Resume persistence failed" }
        paused = false
        runCatching { auditStore.recordCockpitEvent("CONTROL", state = "SEARCH_RESUMED") }
        return JSONObject().put("resumed", true)
    }

    /** Explicit operator exit; still uses the Futures Execution Door and exchange confirmation. */
    @Synchronized
    fun sell(symbol: String): JSONObject = sellFuturesPosition(symbol)

    fun approveExistingPositionSupervision(payload:JSONObject):JSONObject {
        val symbol=payload.getString("symbol").uppercase(Locale.US)
        val result=withCampaignMutation(
            symbol,"OPERATOR_APPROVE_EXISTING_STOP_ONLY",
            allowPaused=true,allowStopped=true,allowKillLatched=true,
            allowReconcileRequired=true,waitForDoorMs=15_000L
        ) {
            futuresCampaignCoordinator.approveOperatorStopSupervision(
                symbol,payload.getString("quantity"),payload.getString("entry_price"),
                payload.getString("stop"),payload.getString("confirmation"))
        }
        if(result.optBoolean("ok")) {
            runCatching { auditStore.recordCockpitEvent(
                "OPERATOR_SUPERVISION_APPROVED",symbol,state="STOP_ONLY",
                detail="Original book ENTRY not restored; no entry, addition or market exit authorized."
            ) }
            scheduleNativePositionManagement()
        }
        return result
    }

    // Manual forced trading removed. Old W2E_ / operator intents are
    // deliberately still recognised during reconciliation/recovery.

    @Synchronized
    fun recover(): JSONObject {
        require(key().isNotBlank() && secret().isNotBlank()) {
            "Configure Binance USD-M Futures Testnet credentials first"
        }
        val reconciliationAttempt = runCatching {
            reconcileFuturesThroughDoor(
                "RECOVERY_RECONCILIATION",
                allowStopped = true,
                allowKillLatched = true
            )
        }
        val result = reconciliationAttempt.getOrNull()
        if (result == null) {
            reconcileRequired = true
            val persisted = persistSafetyFlag("reconcile_required", true)
            // Recovery transport failed: preserve the explicit monitor auto-run
            // preference. The durable reconcile latch keeps exposure CLOSED,
            // but shutting off account/STOP supervision here is unsafe.
            val reason = reconciliationAttempt.exceptionOrNull()?.message
                ?: reconciliationAttempt.exceptionOrNull()?.javaClass?.simpleName
                ?: "Futures reconciliation returned no result"
            lastError = if (persisted) "Futures reconciliation failed: $reason"
                else "Futures reconciliation failed: $reason; safety latch persistence failed"
            scannerState = "BLOCKED_FUTURES_RECONCILIATION"
            scannerError = lastError
            stateMachine.force(TradingState.RECONCILE_REQUIRED, lastError ?: reason)
            return JSONObject().put("recovered", false)
                .put("exchange", "BINANCE_USDM_FUTURES_TESTNET")
                .put("execution_enabled", false)
                .put("blocker", lastError ?: reason)
                .put("futures_reconciliation", JSONObject().put("ok", false).put("blocker", lastError ?: reason))
                .put("state", "RECONCILE_REQUIRED")
        }
        val ok = result.optBoolean("ok", false)
        reconcileRequired = !ok
        if (!persistSafetyFlag("reconcile_required", !ok)) {
            // Persistence failure is itself a reconciliation blocker. Never let
            // an in-memory success reopen the gate if the durable latch was not saved.
            reconcileRequired = true
            val blocker = "SQLite could not persist recovery reconciliation state"
            lastError = blocker
            stateMachine.force(TradingState.RECONCILE_REQUIRED, blocker)
            return JSONObject().put("recovered", false)
                .put("exchange", "BINANCE_USDM_FUTURES_TESTNET")
                .put("execution_enabled", false)
                .put("blocker", blocker)
                .put("futures_reconciliation", result)
                .put("state", futuresCampaignCoordinator.state.name)
        }
        if (ok) {
            when (futuresCampaignCoordinator.state) {
                NativeFuturesCampaignCoordinator.State.OPEN_PROTECTED ->
                    stateMachine.force(TradingState.PROTECTED, "Futures positions protected by exchange")
                NativeFuturesCampaignCoordinator.State.ENTRY_PENDING ->
                    stateMachine.force(TradingState.ENTRY_PENDING, "Futures pending entry reconciled")
                NativeFuturesCampaignCoordinator.State.POSITION_UNPROTECTED,
                NativeFuturesCampaignCoordinator.State.RECONCILE_REQUIRED ->
                    stateMachine.force(TradingState.RECONCILE_REQUIRED, "Futures protection/reconciliation unresolved")
                else -> stateMachine.force(TradingState.READY_FLAT, "Futures account reconciled")
            }
        } else {
            stateMachine.force(TradingState.RECONCILE_REQUIRED, result.optString("blocker", "Futures reconciliation failed"))
        }
        return JSONObject().put("recovered", ok).put("exchange", "BINANCE_USDM_FUTURES_TESTNET")
            .put("execution_enabled", ok && futuresCampaignCoordinator.status().optBoolean("ready_for_new_entry", false))
            .put("futures_reconciliation", result).put("state", futuresCampaignCoordinator.state.name)
    }

    private fun getBody(path: String): String {
        // Public market data is strictly allow-listed and always goes to USD-M Futures Demo.
        // Spot-shaped aliases are rejected instead of silently translated.
        val futuresPath = normalizeFuturesPublicPath(path)
        val requestUrl = "https://demo-fapi.binance.com" + futuresPath
        // GET market-data calls are idempotent. Testnet can transiently return
        // 5xx/502 responses, so retry only safe reads; never retry mutations.
        var lastCode = 0
        var lastBody = "{}"
        val delays = longArrayOf(500L, 1000L, 2000L)
        repeat(3) { attempt ->
            try {
                rateGuard.beforeRequest()
                val request = Request.Builder()
                    .url(requestUrl)
                    .get()
                    .build()
                http.newCall(request).execute().use { response ->
                    rateGuard.observe(response.headers, response.code)
                    lastCode = response.code
                    lastBody = response.body?.string() ?: "{}"
                    if (response.isSuccessful) return lastBody
                    if (response.code in setOf(500, 502, 503, 504) && attempt < 2) {
                        Thread.sleep(delays[attempt])
                        return@use
                    }
                }
            } catch (x: java.io.IOException) {
                lastBody = x.message ?: x.javaClass.simpleName
                if (attempt < 2) {
                    Thread.sleep(delays[attempt])
                    return@repeat
                }
            } catch (x: InterruptedException) {
                Thread.currentThread().interrupt()
                throw x
            }
        }
        if (lastCode > 0) {
            error("Binance Futures REST HTTP " + lastCode + ": " + lastBody)
        }
        error("Binance Futures REST transport failed after 3 attempts: " + lastBody)
    }

    private fun wsStreamUrl(): String =
        // Market endpoint carries regular feeds only; depth/bookTicker use /public.
        "wss://demo-fstream.binance.com/market/stream?streams=" +
            coreSymbols.flatMap { symbol ->
                startupFrames.map { frame ->
                    symbol.lowercase(Locale.US) + "@kline_" + frame
                } + listOf(symbol.lowercase(Locale.US) + "@aggTrade")
            }.joinToString("/")

    private fun publicStreamUrl(): String =
        "wss://demo-fstream.binance.com/public/stream?streams=" +
            coreSymbols.flatMap { symbol ->
                listOf(
                    symbol.lowercase(Locale.US) + "@bookTicker",
                    symbol.lowercase(Locale.US) + "@depth@100ms"
                )
            }.joinToString("/")

    @Synchronized
    private fun startMarketDataStream() {
        if (marketSocket != null) return
        marketSocketLastEventMs = 0L
        marketSocketStartedMs = System.currentTimeMillis()
        marketReconnectRequested = false
        val request = Request.Builder().url(wsStreamUrl()).build()
        marketSocket = publicMarketWebSocketClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (marketSocket !== webSocket) {
                    webSocket.close(1000, "superseded market stream")
                    return
                }
                marketSocketConnected = true
                marketSocketStartedMs = System.currentTimeMillis()
                lastError = null
                scheduleMarketReconnect(webSocket)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (marketSocket !== webSocket) return
                marketSocketLastEventMs = System.currentTimeMillis()
                runCatching { consumeMarketStream(JSONObject(text), publicStream = false) }
                    .onFailure { lastError = "WS market: " + (it.message ?: it.javaClass.simpleName) }
                runCatching {
                    val data = JSONObject(text).optJSONObject("data")
                    if (data?.optString("e") == "serverShutdown" && marketSocket === webSocket) {
                        marketSocketConnected = false
                        webSocket.close(1000, "serverShutdown")
                    }
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                if (marketSocket === webSocket) marketSocketConnected = false
                webSocket.close(code, reason)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (marketSocket === webSocket) {
                    marketSocketConnected = false
                    marketSocket = null
                    marketSocketLastEventMs = 0L
                    marketSocketStartedMs = 0L
                    marketReconnectRequested = false
                    if (running) scheduleReconnect("williams-market-reconnect", 1500L) { startMarketDataStream() }
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (marketSocket === webSocket) {
                    marketSocketConnected = false
                    marketSocket = null
                    marketSocketLastEventMs = 0L
                    marketSocketStartedMs = 0L
                    marketReconnectRequested = false
                    lastError = "WS market: " + (t.message ?: t.javaClass.simpleName)
                    if (running) scheduleReconnect("williams-market-retry", 2500L) { startMarketDataStream() }
                }
            }
        })
    }

    @Synchronized
    private fun startPublicDataStream() {
        if (publicSocket != null) return
        publicSocketLastEventMs = 0L
        publicSocketStartedMs = System.currentTimeMillis()
        publicReconnectRequested = false
        val request = Request.Builder().url(publicStreamUrl()).build()
        publicSocket = publicMarketWebSocketClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (publicSocket !== webSocket) {
                    webSocket.close(1000, "superseded public stream")
                    return
                }
                publicSocketConnected = true
                publicSocketStartedMs = System.currentTimeMillis()
                Thread {
                    warmOrderBookSnapshots()
                }.apply {
                    isDaemon = true
                    name = "williams-l2-bootstrap"
                    start()
                }
                scheduleMarketReconnect(webSocket, publicStream = true)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (publicSocket !== webSocket) return
                publicSocketLastEventMs = System.currentTimeMillis()
                runCatching { consumeMarketStream(JSONObject(text), publicStream = true) }
                    .onFailure { lastError = "WS public: " + (it.message ?: it.javaClass.simpleName) }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                if (publicSocket === webSocket) publicSocketConnected = false
                webSocket.close(code, reason)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (publicSocket === webSocket) {
                    publicSocketConnected = false
                    publicSocket = null
                    publicSocketLastEventMs = 0L
                    publicSocketStartedMs = 0L
                    publicReconnectRequested = false
                    if (running) scheduleReconnect("williams-public-reconnect", 1500L) { startPublicDataStream() }
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (publicSocket === webSocket) {
                    publicSocketConnected = false
                    publicSocket = null
                    publicSocketLastEventMs = 0L
                    publicSocketStartedMs = 0L
                    publicReconnectRequested = false
                    lastError = "WS public: " + (t.message ?: t.javaClass.simpleName)
                    if (running) scheduleReconnect("williams-public-retry", 2500L) { startPublicDataStream() }
                }
            }
        })
    }

    private fun scheduleUnexpectedWorkerRecovery(expectedGeneration: Long, reason: String) {
        // Kill Switch blocks trading, not recovery of the monitor itself.
        if (!prefs.getBoolean("auto_run", false)) return
        Thread {
            try {
                Thread.sleep(1_500L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return@Thread
            }
            if (expectedGeneration != runtimeGeneration || running ||
                !prefs.getBoolean("auto_run", false)
            ) return@Thread

            val nowMs = System.currentTimeMillis()
            val allowed = synchronized(this) {
                if (workerRecoveryWindowStartedMs == 0L ||
                    nowMs - workerRecoveryWindowStartedMs >= 15L * 60L * 1000L ||
                    nowMs < workerRecoveryWindowStartedMs
                ) {
                    workerRecoveryWindowStartedMs = nowMs
                    workerRecoveryAttemptsInWindow = 0
                }
                if (workerRecoveryAttemptsInWindow >= 3) false
                else {
                    workerRecoveryAttemptsInWindow++
                    true
                }
            }
            if (!allowed) {
                // A temporary network/Android service failure must not erase
                // the user's explicit reboot auto-run opt-in. Recovery stays
                // fail-closed and requires a subsequent explicit START or boot.
                reconcileRequired = true
                persistSafetyFlag("reconcile_required", true)
                scannerState = "BLOCKED_RUNTIME_RECOVERY"
                scannerError = "Automatic recovery limited after three failures in 15 minutes; " +
                    "auto-run preference preserved; use START to retry safe Binance reconciliation"
                lastError = scannerError
                RuntimeServiceState.lastError = scannerError
                return@Thread
            }

            lastSelfHealMs = nowMs
            selfHealCount++
            val attempted = runCatching { start() }
            val response = attempted.getOrNull()
            val blocker = when {
                attempted.isFailure -> attempted.exceptionOrNull()?.message
                    ?: attempted.exceptionOrNull()?.javaClass?.simpleName
                response?.optBoolean("started", false) == true -> null
                response?.optString("reason") == "already_running" -> null
                else -> response?.optString("blocker")
                    ?: response?.optJSONObject("futures_reconciliation")?.optString("blocker")
                    ?: response?.optString("state")
                    ?: "Safe Runtime restart was rejected"
            }
            if (blocker != null) {
                reconcileRequired = true
                persistSafetyFlag("reconcile_required", true)
                scannerState = "BLOCKED_RUNTIME_RECOVERY"
                scannerError = blocker
                lastError = "Runtime recovery blocked (" + reason + "): " + blocker
                RuntimeServiceState.lastError = safeDiagnosticText(lastError.orEmpty())
            }
        }.apply {
            isDaemon = true
            name = "williams-futures-runtime-recovery"
            start()
        }
    }

    private fun scheduleReconnect(name: String, delayMs: Long, action: () -> Unit) {
        Thread {
            try {
                Thread.sleep(delayMs)
                if (running) action()
            } catch (_: InterruptedException) {
            }
        }.apply {
            isDaemon = true
            this.name = name
            start()
        }
    }

    private fun scheduleMarketReconnect(webSocket: WebSocket, publicStream: Boolean = false) {
        Thread {
            try {
                Thread.sleep(23L * 60L * 60L * 1000L)
                if (running && (if (publicStream) publicSocket === webSocket else marketSocket === webSocket)) {
                    webSocket.close(1000, "planned_24h_reconnect")
                }
            } catch (_: InterruptedException) {
            }
        }.apply {
            isDaemon = true
            name = if (publicStream) "williams-public-planned-reconnect" else "williams-market-planned-reconnect"
            start()
        }
    }

    @Synchronized
    private fun repairStaleMarketStreams() {
        if (!running) return
        val nowMs = System.currentTimeMillis()

        val observedMarket = marketSocket
        if (streamNeedsReconnect(
                socketPresent = observedMarket != null,
                lastEventMs = marketSocketLastEventMs,
                startedAtMs = marketSocketStartedMs,
                nowMs = nowMs
            ) && !marketReconnectRequested
        ) {
            marketReconnectRequested = true
            observedMarket?.close(1001, "stale USD-M Futures market stream")
            scheduleReconnect("williams-market-stale-reconnect", 1_000L) {
                synchronized(this) {
                    if (marketSocket === observedMarket) {
                        marketSocket = null
                        marketSocketConnected = false
                        marketSocketLastEventMs = 0L
                        marketSocketStartedMs = 0L
                        startMarketDataStream()
                    }
                    marketReconnectRequested = false
                }
            }
        }

        val observedPublic = publicSocket
        if (streamNeedsReconnect(
                socketPresent = observedPublic != null,
                lastEventMs = publicSocketLastEventMs,
                startedAtMs = publicSocketStartedMs,
                nowMs = nowMs
            ) && !publicReconnectRequested
        ) {
            publicReconnectRequested = true
            observedPublic?.close(1001, "stale USD-M Futures public stream")
            scheduleReconnect("williams-public-stale-reconnect", 1_000L) {
                synchronized(this) {
                    if (publicSocket === observedPublic) {
                        publicSocket = null
                        publicSocketConnected = false
                        publicSocketLastEventMs = 0L
                        publicSocketStartedMs = 0L
                        startPublicDataStream()
                    }
                    publicReconnectRequested = false
                }
            }
        }
    }

    private fun consumeMarketStream(envelope: JSONObject, publicStream: Boolean = false) {
        val eventAt = System.currentTimeMillis()
        if (publicStream) publicSocketLastEventMs = eventAt else marketSocketLastEventMs = eventAt
        val data = envelope.optJSONObject("data") ?: return
        when (data.optString("e")) {
            "depthUpdate" -> consumeDepthUpdate(data)
            "aggTrade" -> consumeAggTrade(data)
            "kline" -> consumeKlineStream(envelope)
            "bookTicker" -> {
                val symbol = data.optString("s").uppercase(Locale.US)
                if (symbol !in coreSymbols) return
                val bid = data.optString("b").toDoubleOrNull() ?: return
                val ask = data.optString("a").toDoubleOrNull() ?: return
                if (bid <= 0.0 || ask < bid) return
                livePrices[symbol] = (bid + ask) / 2.0
                livePriceUpdatedAtMs[symbol] = eventAt
            }
        }
    }

    private fun warmOrderBookSnapshots() {
        for (symbol in coreSymbols) {
            runCatching { syncOrderBookSnapshot(symbol) }
                .onFailure { lastError = "L2 snapshot $symbol: " + (it.message ?: it.javaClass.simpleName) }
        }
    }

    private fun syncOrderBookSnapshot(symbol: String) {
        val book = JSONObject(
            getBody("/fapi/v1/depth?symbol=" + symbol + "&limit=100")
        )
        orderBookCache.seed(symbol, book)
    }

    private fun consumeAggTrade(data: JSONObject) {
        val symbol = data.optString("s").uppercase(Locale.US)
        if (symbol !in coreSymbols) return
        val price = data.optString("p").toDoubleOrNull() ?: return
        if (!price.isFinite() || price <= 0.0) return
        val receivedAtMs = System.currentTimeMillis()
        lastTradePrices[symbol] = price
        lastTradeUpdatedAtMs[symbol] = receivedAtMs
        val qty = data.optString("q").toDoubleOrNull() ?: return
        // Stream recency uses local receive time. Exchange trade timestamps can be
        // offset from the phone clock and must not prematurely expire the 5s flow window.
        val time = receivedAtMs
        val quote = price * qty
        if (quote <= 0.0) return
        val queue = tradeFlow.computeIfAbsent(symbol) { ArrayDeque() }
        synchronized(queue) {
            queue.addLast(
                TradeFlowSample(
                    timeMs = time,
                    quoteVolume = quote,
                    // Binance m=true means the buyer was the maker, so the
                    // aggressive side was the seller.
                    aggressiveBuy = !data.optBoolean("m", false)
                )
            )
            val cutoff = time - 5000L
            while (queue.isNotEmpty()) {
                val first = queue.peekFirst() ?: break
                if (first.timeMs >= cutoff) break
                queue.removeFirst()
            }
            while (queue.size > 2000) queue.removeFirst()
        }
    }

    private fun tradeFlowImbalance(symbol: String): Double? {
        val queue = tradeFlow[symbol.uppercase()] ?: return null
        val now = System.currentTimeMillis()
        var buy = 0.0
        var sell = 0.0
        synchronized(queue) {
            while (queue.isNotEmpty()) {
                val first = queue.peekFirst() ?: break
                if (first.timeMs >= now - 5000L) break
                queue.removeFirst()
            }
            queue.forEach {
                if (it.aggressiveBuy) buy += it.quoteVolume else sell += it.quoteVolume
            }
        }
        val total = buy + sell
        return if (total > 0.0) (buy - sell) / total else null
    }

    private fun consumeDepthUpdate(data: JSONObject) {
        val symbol = data.optString("s").uppercase(Locale.US)
        if (symbol !in coreSymbols) return
        val first = data.optLong("U", -1L)
        val last = data.optLong("u", -1L)
        if (first < 0L || last < 0L) return
        val ok = orderBookCache.apply(
            symbol = symbol,
            firstUpdateId = first,
            finalUpdateId = last,
            bids = data.optJSONArray("b") ?: JSONArray(),
            asks = data.optJSONArray("a") ?: JSONArray()
        )
        if (!ok && depthResyncInFlight.add(symbol)) {
            // Depth is an OBSERVER input and never proves the position/STOP.
            // A singleflight reset allows a later genuine gap to retry after
            // this worker completes; no exchange event or financial order lost.
            try {
                Thread {
                    try {
                        runCatching { syncOrderBookSnapshot(symbol) }
                            .onFailure {
                                lastError = "L2 resync $symbol: " +
                                    (it.message ?: it.javaClass.simpleName)
                            }
                    } finally {
                        depthResyncInFlight.remove(symbol)
                    }
                }.apply {
                    isDaemon = true
                    name = "williams-l2-resync-$symbol"
                    start()
                }
            } catch (failure: Exception) {
                depthResyncInFlight.remove(symbol)
                lastError = "L2 resync worker unavailable: " +
                    (failure.message ?: failure.javaClass.simpleName)
            }
        }
    }

    /**
     * Coalesce high-frequency forming-kline indicator work to the latest snapshot.
     * Generation is incremented while the per-key candle list is locked. A stale
     * same-candle (same open time) analysis cannot overwrite a more recent update.
     * The final generation check + re-enqueue closes the dequeue/update race.
     * This is READ-ONLY: closed H1 persistence and order admission are unchanged.
     */
    private fun scheduleIndicatorRebuild(
        key: String, symbol: String, frame: String, list: MutableList<CandleN>
    ) {
        if (!indicatorRebuildPending.add(key)) return
        try {
            indicatorExecutor.execute {
                var capturedGeneration = -1L
                try {
                    // Bound one worker's CPU budget during a busy exchange burst;
                    // remaining changes are requeued after releasing this key.
                    for (pass in 0 until 2) {
                        val snapshot = synchronized(list) {
                            capturedGeneration = indicatorGeneration[key] ?: 0L
                            // Never evaluate a forming WS candle. The 5m, 15m,
                            // 1h etc. indicator state changes only on a close.
                            list.filter { it.exchangeClosed }
                        }
                        runCatching {
                            val verifiedNow = futuresMarketData.exchangeNowMs()
                            val closed = closedNativeStrategyCandles(snapshot) {
                                futuresMarketData.isKlineOpenTimeClosed(it.t, frame, verifiedNow)
                            }
                            val calculated = cachedClosedIndicatorSnapshot(closed, symbol, frame)
                            if (indicatorGeneration[key] == capturedGeneration) {
                                indicatorSnapshots[key] = calculated
                            }
                        }.onFailure { failure ->
                            lastError = "indicator analysis: " +
                                (failure.message ?: failure.javaClass.simpleName)
                        }
                        if (indicatorGeneration[key] == capturedGeneration) break
                    }
                } finally {
                    indicatorRebuildPending.remove(key)
                    if (indicatorGeneration[key] != capturedGeneration) {
                        scheduleIndicatorRebuild(key, symbol, frame, list)
                    }
                }
            }
        } catch (failure: java.util.concurrent.RejectedExecutionException) {
            indicatorRebuildPending.remove(key)
            lastError = "indicator worker unavailable; read-only cache refresh deferred"
        }
    }

    private fun consumeKlineStream(envelope: JSONObject) {
        val data = envelope.optJSONObject("data") ?: return
        if (data.optString("e") != "kline") return
        val k = data.optJSONObject("k") ?: return
        val symbol = k.optString("s").uppercase(Locale.US)
        val frame = k.optString("i")
        if (symbol !in coreSymbols || frame !in analysisFrames) return
        // The live quote is supplied independently by @aggTrade/bookTicker.
        // Forming x=false OHLCV is never eligible for Williams calculations.
        // Do not parse/allocate/cache it on every websocket tick.
        if (!k.optBoolean("x",false)) return

        val candle = CandleN(
            k.optLong("t"),
            k.optString("o").toDoubleOrNull() ?: return,
            k.optString("h").toDoubleOrNull() ?: return,
            k.optString("l").toDoubleOrNull() ?: return,
            k.optString("c").toDoubleOrNull() ?: return,
            k.optString("v").toDoubleOrNull() ?: return,
            exchangeClosed=k.optBoolean("x",false)
        )
        if (!validNativeCandle(candle) || !futuresMarketData.nativeKlineOpenAligned(candle.t,frame) ||
            futuresMarketData.klineCloseTimeMs(candle.t, frame)!=k.optLong("T")) {
            lastError="INVALID_MARKET_KLINE: $symbol $frame; observation ignored"
            return
        }
        val key = symbol + ":" + frame
        val list = liveCandleCache.computeIfAbsent(key) { mutableListOf() }
        synchronized(list) {
            val previous = list.lastOrNull { it.t == candle.t }
            if (!upsertNativeCandleObservation(list,candle)) return
            // Forming x=false WS messages may arrive several times PER SECOND.
            // They update only raw market observation/price, not AO/AC/
            // Alligator/fractal/wave or SQLite. A duplicate final close is
            // likewise harmless; corrections to closed OHLCV are not ignored.
            if (!candle.exchangeClosed || previous == candle) return
            candleCache[key] = System.currentTimeMillis() to list.toList()
            indicatorGeneration.compute(key) { _, prior -> (prior ?: 0L) + 1L }
            val closedCandle = MarketHistoryStore.Candle(
                openTime = candle.t,
                closeTime = k.optLong("T"),
                open = candle.o,
                high = candle.h,
                low = candle.l,
                close = candle.c,
                volume = candle.v
            )
            try {
                indicatorExecutor.execute {
                    runCatching {
                        // Commit the completed candle BEFORE publishing its
                        // derived values. A process killed mid-calculation can
                        // recover the exact OHLCV from SQLite on restart.
                        historyStore.upsertBatch(symbol,frame,listOf(closedCandle))
                        scheduleIndicatorRebuild(key,symbol,frame,list)
                    }.onFailure {
                        lastError = "history update: " +
                            (it.message ?: it.javaClass.simpleName)
                    }
                }
            } catch (rejected: java.util.concurrent.RejectedExecutionException) {
                lastError = "closed candle storage worker busy: $symbol/$frame; " +
                    "SQLite catch-up required before strategy eligibility"
                // Do not let a dropped asynchronous persistence event authorize
                // new risk; the startup/periodic REST catch-up must fill the gap.
            }
        }
    }

    /**
     * Read-only closed-candle indicator state lives beside durable OHLCV in
     * SQLite. A restart restores this derived snapshot without recalculation,
     * while a new closed candle or any corrected historical row increments the
     * source revision transactionally and forces a re-evaluation.
     *
     * Only small indicator summaries are persisted; full multi-year OHLCV
     * stays disk-backed, not in Android's 256 MiB Java heap.
     */
    private val liveChartMath=IncrementalWilliamsMath()

    private fun cachedClosedIndicatorSnapshot(
        candles:List<CandleN>,symbol:String,frame:String
    ):JSONObject {
        val closed=candles.filter { it.exchangeClosed }
        if(closed.size<40 || !cachedFixedFrameKlinesValid(closed,frame)) return JSONObject().put("symbol",symbol)
            .put("interval",frame).put("ready",false).put("reason","INSUFFICIENT_OR_GAPPED_CLOSED_HISTORY")
        val first=closed.first().t
        val last=closed.last().t
        val revision=historyStore.indicatorCacheRevision(symbol,frame)
        // A revision alone cannot identify an already captured in-memory list.
        // Hash the actual immutable closed input, including OHLCV corrections.
        val fingerprint=closedCandleFingerprint(closed)
        historyStore.loadClosedIndicatorSnapshot(
            symbol,frame,first,last,closed.size,fingerprint
        )?.let { return it }
        val calculated=buildIndicatorSnapshot(closed,symbol,frame)
        // Only save when the entire latest input is actually durable and its
        // source revision has not changed under the computation. Otherwise
        // return it for display but never certify a reusable disk snapshot.
        if(historyStore.newest(symbol,frame)==last) {
            historyStore.saveClosedIndicatorSnapshot(
                symbol,frame,first,last,closed.size,revision,fingerprint,calculated
            )
        }
        return calculated
    }


    private fun memoizedChartIndicatorSnapshot(
        candles:List<CandleN>,symbol:String,frame:String,
        mathPoints:List<WilliamsMathPoint>,sourceRevision:Long,
        seedRevision:Long,seedOpenMs:Long
    ):JSONObject {
        // The caller captured a continuous, durable closed-candle window.
        // Do not re-read the exchange clock or independently filter the points:
        // offline display and the accumulator must refer to the same input.
        val closed=candles
        if(closed.size<40 || mathPoints.size!=closed.size)
            return JSONObject().put("symbol",symbol).put("interval",frame).put("ready",false)
        val key="chart-indicator-v4|"+symbol+"|"+frame+"|"+closed.first().t+
            "|"+closed.last().t+"|"+closed.size+"|"+sourceRevision+
            "|"+seedRevision+"|"+seedOpenMs
        val alignedPoints=mathPoints
        val payload=try {
            chartIndicatorMemo.getOrCompute(key) {
                buildIndicatorSnapshot(closed,symbol,frame,alignedPoints).toString()
            }
        } catch(_:java.util.concurrent.RejectedExecutionException) {
            return JSONObject().put("symbol",symbol).put("interval",frame)
                .put("ready",false).put("error","CHART_INDICATOR_MEMO_BUSY")
        }
        return JSONObject(payload)
    }

    private fun buildIndicatorSnapshot(
        candles: List<CandleN>, symbol: String, frame: String,
        mathPoints:List<WilliamsMathPoint>?=null
    ): JSONObject {
        if (candles.size < 40) return JSONObject().put("symbol", symbol).put("interval", frame).put("ready", false)
        val i = candles.lastIndex
        val points=mathPoints?.takeIf { it.size==candles.size }
        val incrementalReady=points!=null &&
            points[i].ao.isFinite() && points[i].ac.isFinite() &&
            points[i].jaw?.isFinite()==true && points[i].teeth?.isFinite()==true &&
            points[i].lips?.isFinite()==true &&
            points[i-1].ao.isFinite() && points[i-1].ac.isFinite()
        val fullAlligator=if(incrementalReady) null else Triple(
            williamsAlligatorLine(candles,13,8),
            williamsAlligatorLine(candles,8,5),
            williamsAlligatorLine(candles,5,3)
        )
        val jawNow = if(incrementalReady) points!![i].jaw!! else fullAlligator!!.first.getOrNull(i) ?: 0.0
        val teethNow = if(incrementalReady) points!![i].teeth!! else fullAlligator!!.second.getOrNull(i) ?: 0.0
        val lipsNow = if(incrementalReady) points!![i].lips!! else fullAlligator!!.third.getOrNull(i) ?: 0.0
        val aoNow = if(incrementalReady) points!![i].ao else ao(candles, i)
        val aoPrev = if(incrementalReady) points!![i-1].ao else ao(candles, i-1)
        val acNow = if(incrementalReady) points!![i].ac else
            exactAcAt(candles,i)
        val acPrev = if(incrementalReady) points!![i-1].ac else
            exactAcAt(candles,i-1)
        val greenZone = aoNow > aoPrev && acNow > acPrev
        val redZone = aoNow < aoPrev && acNow < acPrev
        val range = max(1e-12, candles[i].h - candles[i].l)
        val mfiProxy = range / max(candles[i].v, 1e-12)
        val previousRange = max(1e-12, candles[i - 1].h - candles[i - 1].l)
        val previousMfiProxy = previousRange / max(candles[i - 1].v, 1e-12)
        val mfiUp = mfiProxy > previousMfiProxy
        val upFractal = latestConfirmedUpFractal(candles, i)
        val downFractal = if (i >= 4 && isDownFractal(candles, i - 2)) i - 2 else null
        return JSONObject()
            .put("symbol", symbol).put("interval", frame).put("ready", true)
            .put("candle_count", candles.size)
            .put("time", candles[i].t).put("price", candles[i].c)
            .put("jaw", jawNow).put("teeth", teethNow).put("lips", lipsNow)
            .put("alligator_bullish", lipsNow > teethNow && teethNow > jawNow)
            .put("ao", aoNow).put("ao_previous", aoPrev)
            .put("ao_cross_up", aoPrev <= 0.0 && aoNow > 0.0)
            .put("ac", acNow).put("ac_positive", acNow > 0.0)
            .put("zone", when { greenZone -> "GREEN"; redZone -> "RED"; else -> "GRAY" })
            .put("green_zone", greenZone)
            .put("red_zone", redZone)
            .put("mfi_proxy", mfiProxy)
            .put("mfi_up", mfiUp)
            .put("fractal_up_index", upFractal ?: JSONObject.NULL)
            .put("fractal_down_index", downFractal ?: JSONObject.NULL)
            .put("ao_bullish_divergence", aoBullishDivergence(candles))
            .put("ao_bearish_divergence", aoBearishDivergence(candles))
            .put("wave", waveInfo(candles, frame).path)
    }

    // Stopped/force-closed Android process does not lose downloaded candles.
    // A user who reopens the UI before opting to run the FGS can still
    // resume all PREVIOUSLY SAVED timeframes without starting Binance orders.
    @Volatile private var foregroundHistoryCatchupActive=false
    @Volatile private var foregroundHistoryCatchupStartedAtMs=0L
    @Volatile private var foregroundHistoryCatchupPairs=0
    @Volatile private var foregroundHistoryCatchupError:String?=null

    fun requestForegroundReadOnlyHistoryCatchup():JSONObject {
        val now=System.currentTimeMillis()
        val start=synchronized(this) {
            if(running || historyWarmupRunning || foregroundHistoryCatchupActive ||
                (foregroundHistoryCatchupStartedAtMs>0L &&
                    now-foregroundHistoryCatchupStartedAtMs<60_000L)) false
            else {
                foregroundHistoryCatchupActive=true
                foregroundHistoryCatchupStartedAtMs=now
                foregroundHistoryCatchupPairs=0
                foregroundHistoryCatchupError=null
                true
            }
        }
        if(start) {
            val generation=runtimeGeneration
            Thread {
                try {
                    for(symbol in coreSymbols) {
                        // Service-started financial supervision always takes
                        // priority over an optional foreground catch-up.
                        if(running || generation!=runtimeGeneration ||
                            Thread.currentThread().isInterrupted) break
                        for(frame in analysisFrames) {
                            if(running || generation!=runtimeGeneration ||
                                Thread.currentThread().isInterrupted) break
                            if(futuresReconciliationRunning ||
                                futuresStreamReconcileRunning || nativeManagementRunning) break
                            try {
                                val savedCount=historyStore.count(symbol,frame)
                                // Every frame already downloaded is durable;
                                // only the essential H1/H4/D1/M15/M5 etc. are
                                // initially seeded across all 15 markets.
                                if(savedCount==0L && frame !in startupFrames) continue
                                val closed=fetchCandles(symbol,frame,
                                    startupHistoryLimit(frame))
                                if(closed.size>=40) {
                                    cachedClosedIndicatorSnapshot(closed,symbol,frame)
                                }
                            } catch(failure:Exception) {
                                // A failed public clock/REST GET is NOT evidence
                                // of recovered candles, and never clears the
                                // exchange reconciliation or STOP protection gate.
                                foregroundHistoryCatchupError=symbol+":"+frame+":"+
                                    (failure.message ?: failure.javaClass.simpleName)
                            }
                            try { Thread.sleep(120L) } catch (_:InterruptedException) {
                                Thread.currentThread().interrupt()
                                return@Thread
                            }
                        }
                        foregroundHistoryCatchupPairs++
                    }
                } finally {
                    foregroundHistoryCatchupActive=false
                }
            }.apply {
                isDaemon=true
                name="williams-foreground-readonly-history-catchup"
                start()
            }
        }
        return JSONObject().put("started",start)
            .put("read_only",true).put("can_place_orders",false)
            .put("can_confirm_stop",false)
            .put("source","PERSISTED_SQLITE_CLOSED_BARS_ONLY")
            .put("active",foregroundHistoryCatchupActive)
            .put("completed_symbol_count",foregroundHistoryCatchupPairs)
    }

    private fun warmCoreHistoryAsync(generation: Long = runtimeGeneration) {
        if (historyWarmupRunning || !running || generation != runtimeGeneration) return
        if(historyWarmupLastStartedMs>0 &&
            System.currentTimeMillis()-historyWarmupLastStartedMs<historyWarmupRetryIntervalMs) return
        historyWarmupLastStartedMs=System.currentTimeMillis()
        historyWarmupRunning = true
        historyBackfillExecutor.purge()
        // A retry for optional D1/H4/M15 frames must not revoke a previously
        // verified H1 readiness signal or terminate working read-only charts.
        historyState = if(historyReady) "H1_READY_CONTEXT_LOADING" else "LOADING"
        historyLastError = null

        Thread {
            val tasks = mutableListOf<Pair<String, java.util.concurrent.Future<Boolean>>>()
            try {
                for (frame in startupFrames) {
                    for (symbol in coreSymbols) {
                        if (!running || generation != runtimeGeneration) return@Thread
                        val label = symbol + ":" + frame
                        val future = historyBackfillExecutor.submit(Callable {
                            if (!running || generation != runtimeGeneration) return@Callable false
                            var recent = emptyList<CandleN>()
                            var failure: Throwable? = null
                            // The H1 loader owns its one bounded recovery read. Optional
                            // context retains the existing startup retry policy.
                            val attempts = if (frame == "1h") 1 else 3
                            for (attempt in 0 until attempts) {
                                val requiredCount = minStartupHistoryCandles(frame)
                                val requestedCount = startupHistoryLimit(frame)
                                val result = runCatching {
                                    if (frame == "1h") loadScannerH1History(
                                        fetch = { rawLimit -> fetchCandles(symbol, frame, requestedCount, rawLimit) },
                                        now = { futuresMarketData.exchangeNowMs() }
                                    ) else fetchCandles(symbol, frame, requestedCount)
                                }
                                if (result.isSuccess) {
                                    recent = result.getOrDefault(emptyList())
                                    if (recent.size >= requiredCount) break
                                    failure = IllegalStateException(
                                        "received " + recent.size + " closed candles; need " + requiredCount
                                    )
                                } else {
                                    failure = result.exceptionOrNull()
                                }
                                if (attempt + 1 < attempts) {
                                    try { Thread.sleep(500L * (attempt + 1)) }
                                    catch (_: InterruptedException) {
                                        Thread.currentThread().interrupt()
                                        return@Callable false
                                    }
                                }
                            }

                            if (!running || generation != runtimeGeneration) return@Callable false
                            val requiredCount = minStartupHistoryCandles(frame)
                            val requestedCount = startupHistoryLimit(frame)
                            val persistedCount = historyStore.count(symbol, frame).toInt()
                            val ok = recent.size >= requiredCount &&
                                persistedCount >= requiredCount
                            if (ok) {
                                val cacheKey = symbol + ":" + frame
                                liveCandleCache[cacheKey] =
                                    recent.takeLast(requestedCount).toMutableList()
                                candleCache[symbol + ":" + frame + ":" + requestedCount] =
                                    System.currentTimeMillis() to recent
                                indicatorSnapshots[cacheKey] =
                                    cachedClosedIndicatorSnapshot(recent, symbol, frame)
                            } else {
                                historyLastError = label + " " +
                                    (failure?.message
                                        ?: "persisted=" + persistedCount + ", received=" + recent.size)
                            }
                            ok
                        })
                        activeHistoryTasks.add(future)
                        tasks += label to future
                    }
                }

                var allReady = true
                var h1ReadyNow = 0
                var h1TasksResolved = 0
                val deadline = System.currentTimeMillis() + 90_000L
                tasks.forEach { (label, future) ->
                    val ok = runCatching {
                        val remaining = (deadline - System.currentTimeMillis()).coerceAtLeast(1_000L)
                        future.get(remaining, TimeUnit.MILLISECONDS)
                    }.getOrElse {
                        future.cancel(true)
                        historyLastError = label + " task timeout/error: " +
                            (it.message ?: it.javaClass.simpleName)
                        false
                    }
                    activeHistoryTasks.remove(future)
                    if(label.endsWith(":1h")) {
                        h1TasksResolved++
                        if(ok) h1ReadyNow++
                        h1HistoryReadyCount=h1ReadyNow
                        // Wait until the whole approved H1 warmup group
                        // settles. Starting a ten-way REST scan after the
                        // FIRST symbol finished caused a thundering herd that
                        // could starve the remaining H1 startup workers.
                        if(h1TasksResolved==coreSymbols.size) {
                            if(h1ReadyNow>0) readOnlyH1Ready=true
                            if(h1ReadyNow==coreSymbols.size) {
                                historyReady=true
                                historyState="H1_READY_CONTEXT_LOADING"
                            }
                        }
                    } else if (!ok) allReady = false
                    if (!ok) allReady = false
                }
                if (System.currentTimeMillis() >= deadline && !allReady) {
                    tasks.forEach { (_, future) -> if (!future.isDone) future.cancel(true) }
                }

                if (generation != runtimeGeneration || !running) return@Thread

                historyReady = h1ReadyNow==coreSymbols.size
                optionalContextHistoryReady=allReady
                historyState = when {
                    allReady && historyReady -> "READY"
                    historyReady -> "H1_READY_CONTEXT_PARTIAL"
                    readOnlyH1Ready -> "PARTIAL_H1_SCANNING_AVAILABLE"
                    else -> "WAITING_RETRY"
                }
                if (historyReady) schedulePersistentHistoryBackfill(generation)
            } catch (x: Exception) {
                if (generation == runtimeGeneration) {
                    historyReady = false
                    historyState = "WAITING_RETRY"
                    historyLastError = x.message ?: x.javaClass.simpleName
                    lastError = "history warmup: " + historyLastError
                }
            } finally {
                tasks.forEach { (_, future) ->
                    if(!future.isDone) future.cancel(true)
                    activeHistoryTasks.remove(future)
                }
                historyBackfillExecutor.purge()
                if (generation == runtimeGeneration) {
                    historyWarmupRunning = false
                }
            }
        }.apply {
            isDaemon = true
            name = "williams-recent-history"
            start()
        }
    }

    /**
     * The phone owns an append-only SQLite kline history. Fetch the exchange's
     * earliest available bar for the selected Williams analysis frames in
     * small restartable batches. A network outage cannot erase progress.
     *
     * One background worker + inter-pair pauses avoid a 10×15 REST stampede.
     * Existing H1 read-only scans and protective orders are never delayed on
     * exhaustive archival downloads.
     */
    private fun archiveWorkAllowed():Boolean = running && !nativeManagementRunning &&
        !futuresReconciliationRunning && !futuresStreamReconcileRunning &&
        !privateEventDrainScheduled.get()

    @Synchronized
    private fun schedulePersistentHistoryBackfill(generation: Long) {
        if (!running || !readOnlyH1Ready || deepHistoryBackfillRunning ||
            generation != runtimeGeneration) return
        val now = System.currentTimeMillis()
        if (deepHistoryLastStartMs > 0L && now - deepHistoryLastStartMs < 60_000L) return
        deepHistoryBackfillRunning = true
        deepHistoryLastStartMs = now
        Thread {
            try {
                while (running && generation == runtimeGeneration &&
                    !Thread.currentThread().isInterrupted) {
                    var incomplete = 0
                    var successes = 0
                    var processed = 0
                    deepHistoryLastError = null
                    archivePass@ for (frame in durableBackfillFrames) {
                        for (symbol in coreSymbols) {
                            if (!running || generation != runtimeGeneration ||
                                Thread.currentThread().isInterrupted) return@Thread
                            if(!archiveWorkAllowed()) {
                                incomplete+=durableBackfillFrames.size*coreSymbols.size-processed
                                break@archivePass
                            }
                            processed++
                            // Leave room for the Futures journal, SQLite WAL and Android.
                            val freeBytes = runCatching {
                                android.os.StatFs(context.filesDir.path).availableBytes
                            }.getOrDefault(0L)
                            if (freeBytes < 512L * 1024L * 1024L) {
                                deepHistoryStorageLow = true
                                deepHistoryLastError = "LOW_DEVICE_STORAGE: historical download paused; existing database preserved"
                                return@Thread
                            }
                            deepHistoryStorageLow = false
                            val result = runCatching {
                                fetchFullHistory(symbol, frame, 4)
                                // Bounded audit discovers pre-upgrade gaps even when the
                                // newest timestamp is already current. Late WS closes
                                // cannot hide missing earlier bars.
                                historyStore.auditHistoryGapPage(symbol,frame)
                                repairKnownHistoryGap(symbol,frame)
                            }
                            if (result.isFailure) {
                                deepHistoryLastError = symbol + ":" + frame + " " +
                                    (result.exceptionOrNull()?.message ?: "history error")
                                incomplete++
                            } else {
                                successes++
                                // An archive may be complete backwards (reached
                                // earliest Binance history) yet lag thousands
                                // of newer bars after an extended offline
                                // period. Keep the 30s bounded catch-up cycle
                                // until BOTH ends are current; do not sleep
                                // five minutes with 4000+ missed M5 candles.
                                val completeBackward=historyStore.isComplete(symbol,frame)
                                val newest=historyStore.newest(symbol,frame)
                                val currentTail=runCatching {
                                    futuresMarketData.isLastClosedCandleCurrent(
                                        newest,frame,futuresMarketData.exchangeNowMs())
                                }.getOrDefault(false)
                                if (!completeBackward || !currentTail ||
                                    !historyStore.historyContinuityAudited(symbol,frame)) incomplete++
                            }
                            // Allow new-order protection, scanning and foreground UI
                            // to consume exchange-rate and device I/O budgets first.
                            try { Thread.sleep(200L) } catch (_: InterruptedException) {
                                Thread.currentThread().interrupt()
                                return@Thread
                            }
                        }
                    }
                    deepHistoryPairsComplete = durableBackfillFrames.size * coreSymbols.size - incomplete
                    // Once all backfill cursors reach the exchange beginning, the
                    // same job periodically catches up missed newer candles.
                    val intervalMs = if (incomplete == 0) {
                        // M5 is the shortest fully persisted analytical frame:
                        // schedule the next catch-up just after its UTC close,
                        // not one H1 hour later. The worker checks each saved
                        // (symbol,frame) cursor before any exchange REST GET.
                        val verifiedNow=runCatching {
                            futuresMarketData.exchangeNowMs()
                        }.getOrDefault(0L)
                        nextClosedCandleSyncDelayMs(verifiedNow,"5m")
                    } else 30_000L
                    try { Thread.sleep(intervalMs) } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return@Thread
                    }
                }
            } finally {
                deepHistoryBackfillRunning = false
            }
        }.apply {
            isDaemon = true
            name = "williams-durable-history-sync"
            start()
        }
    }

    private fun candleSeriesCurrent(candles: List<CandleN>, frame: String, nowMs: Long = futuresMarketData.exchangeNowMs()): Boolean {
        val last = candles.lastOrNull() ?: return false
        // CandleN.t is the candle open time. Use native exchange boundaries so a
        // 28/29/31-day month cannot leave the chart/history cache stale for days.
        return futuresMarketData.isLastClosedCandleCurrent(last.t, frame, nowMs)
    }

    /** Cached candle COUNT and freshness are not proof of continuous H1/M15 data.
     * Do not let a 160-row SQLite series with one missing interval bypass REST
     * repair merely because its last bar is fresh. No speculative gap filling.
     */
    private fun cachedFixedFrameKlinesValid(candles: List<CandleN>, frame: String): Boolean {
        if (candles.isEmpty()) return false
        val ohlcvValid = candles.all { bar ->
            bar.o.isFinite() && bar.h.isFinite() && bar.l.isFinite() &&
                bar.c.isFinite() && bar.v.isFinite() && bar.o > 0.0 &&
                bar.l > 0.0 && bar.h >= maxOf(bar.o, bar.c, bar.l) &&
                bar.l <= minOf(bar.o, bar.c, bar.h) && bar.v >= 0.0
        }
        if (!ohlcvValid) return false
        return futuresMarketData.nativeCandleTimelineContiguous(candles.map { it.t }, frame)
    }

    /**
     * Restart/back-online recovery: request ONLY candles newer than the
     * persisted cursor. A gap of >150 bars must not be "healed" by fetching
     * just the newest 150 and silently skipping months of missed history.
     * Each page is checked for exact native UTC continuity before atomic
     * SQLite commit. Stale exchange UTC or a partial page remains NOT_READY;
     * the next warmup/scan retries from the durable cursor.
     *
     * Does not touch Binance orders, private streams, STOP, or risk gates.
     */
    private fun catchUpNativeClosedCandles(
        symbol:String,frame:String,fromOpenMs:Long,maxPages:Int=4
    ):Boolean {
        if(fromOpenMs<=0L) return false
        var cursor=fromOpenMs
        for(page in 0 until maxPages.coerceIn(1,8)) {
            val verifiedNow=futuresMarketData.exchangeNowMs()
            if(futuresMarketData.isLastClosedCandleCurrent(cursor,frame,verifiedNow))
                return true
            val rows=futuresMarketData.klines(symbol,frame,1000,startTime=cursor+1L)
            val batch=ArrayList<MarketHistoryStore.Candle>(rows.length())
            var expected=futuresMarketData.klineCloseTimeMs(cursor,frame)+1L
            for(i in 0 until rows.length()) {
                val row=rows.getJSONArray(i)
                val opened=row.getLong(0)
                val close=row.getLong(6)
                if(!futuresMarketData.isCandleClosed(close,verifiedNow)) break
                check(opened==expected) {
                    "HISTORY_CATCHUP_GAP: $symbol/$frame expected=$expected got=$opened; " +
                        "old SQLite cursor preserved"
                }
                val candle=CandleN(opened,row.getString(1).toDouble(),
                    row.getString(2).toDouble(),row.getString(3).toDouble(),
                    row.getString(4).toDouble(),row.getString(5).toDouble())
                require(validNativeCandle(candle)) {
                    "HISTORY_CATCHUP_INVALID_OHLCV: $symbol/$frame $opened"
                }
                batch+=MarketHistoryStore.Candle(
                    opened,candle.o,candle.h,candle.l,candle.c,candle.v,close)
                expected=futuresMarketData.klineCloseTimeMs(opened,frame)+1L
            }
            if(batch.isEmpty()) return false
            historyStore.upsertBatch(symbol,frame,batch,missingOnly=true)
            cursor=batch.last().openTime
        }
        return futuresMarketData.isLastClosedCandleCurrent(
            cursor,frame,futuresMarketData.exchangeNowMs())
    }

    // One durable source per symbol/frame; RAM observations are never a
    // substitute for a newer SQLite correction or an uncommitted WS event.
    private data class WorkingHistory(val revision:Long,val requested:Int,
        val continuous:Boolean,val candles:List<CandleN>)
    private val workingHistory = java.util.concurrent.ConcurrentHashMap<String,WorkingHistory>()

    private fun durableWorkingHistory(symbol:String,frame:String,limit:Int):WorkingHistory {
        val key="$symbol:$frame"
        val revision=historyStore.indicatorCacheRevision(symbol,frame)
        val cached=workingHistory[key]
        if(cached!=null && cached.revision==revision && cached.requested>=limit && cached.continuous) return cached
        val snapshot=historyStore.loadRecentSnapshot(symbol,frame,limit)
        val result=WorkingHistory(snapshot.revision,limit,snapshot.continuous,
            java.util.Collections.unmodifiableList(snapshot.candles.map {
                CandleN(it.openTime,it.open,it.high,it.low,it.close,it.volume)
            }))
        workingHistory.compute(key) { _,old ->
            if(old!=null && (old.revision>result.revision ||
                old.revision==result.revision && old.requested>result.requested)) old else result
        }
        return result
    }

    private fun fetchCandles(
        symbol: String,
        frame: String,
        limit: Int = 150,
        scannerRawLimit: Int? = null
    ): List<CandleN> {
        require(scannerRawLimit == null || (frame == "1h" && scannerRawLimit in 1..1000))
        val normalizedSymbol = symbol.uppercase(Locale.US)
        require(normalizedSymbol in coreSymbols && frame in analysisFrames && limit in 1..1000)
        // Alligator-consuming H1/H4/D1 calculations need a converged closed-bar seed.
        // This only expands the data window; entry admission separately checks readiness.
        val effectiveLimit = if (frame in setOf("1h", "4h", "1d"))
            maxOf(limit, WILLIAMS_ALLIGATOR_WARMUP_BARS) else limit
        val liveKey = normalizedSymbol + ":" + frame
        val cacheKey = liveKey + ":" + effectiveLimit
        var durable=durableWorkingHistory(normalizedSymbol,frame,effectiveLimit)
        val exchangeNowMs=futuresMarketData.exchangeNowMs()
        if(durable.candles.isNotEmpty() &&
            !candleSeriesCurrent(durable.candles,frame,exchangeNowMs)) {
            check(catchUpNativeClosedCandles(normalizedSymbol,frame,durable.candles.last().t)) {
                if (scannerRawLimit != null) "H1_SNAPSHOT_STALE: HISTORY_CATCHUP_IN_PROGRESS_OR_UNVERIFIED: $normalizedSymbol/$frame"
                else "HISTORY_CATCHUP_IN_PROGRESS_OR_UNVERIFIED: $normalizedSymbol/$frame"
            }
            durable=durableWorkingHistory(normalizedSymbol,frame,effectiveLimit)
        }
        val live=durable.candles.takeLast(effectiveLimit)
        val closed = closedNativeStrategyCandles(live) {
            futuresMarketData.isKlineOpenTimeClosed(it.t, frame, exchangeNowMs)
        }
        if(durable.continuous && closed.size>=effectiveLimit &&
            candleSeriesCurrent(closed,frame,exchangeNowMs) &&
            historyStore.indicatorCacheRevision(normalizedSymbol,frame)==durable.revision) {
            return closed
        }
        val now=System.currentTimeMillis()

        // Binance REST has a limited set of native intervals. Build the
        // execution timeframes synthetically only when necessary.
        val nativeFrames = setOf(
            "1m", "3m", "5m", "15m", "30m", "1h",
            "2h", "4h", "6h", "8h", "12h", "1d",
            "3d", "1w", "1M"
        )
        val sourceFrame = when {
            frame in nativeFrames -> frame
            frame.endsWith("s") -> "1m"
            frame.endsWith("h") -> "1h"
            else -> "1m"
        }

        val sourceLimit = scannerRawLimit ?: if (frame == sourceFrame) {
            // Binance's newest native kline may still be FORMING and is never
            // accepted as a closed bar. Request two extra so a 160-closed-bar
            // M15 audit does not remain 159 new + one stale, gapped SQLite bar.
            (effectiveLimit + 2).coerceAtMost(1000)
        } else {
            (
                effectiveLimit *
                    (
                        frameSeconds(frame).coerceAtLeast(60L) /
                            frameSeconds(sourceFrame).coerceAtLeast(60L)
                    ).toInt() + 20
                ).coerceAtMost(1000)
        }

        val requestRevision=historyStore.indicatorCacheRevision(normalizedSymbol,frame)
        val body = futuresMarketData.klines(
            normalizedSymbol,
            sourceFrame,
            sourceLimit
        ).toString()
        val array = JSONArray(body)
        val source = ArrayList<CandleN>(array.length())
        val sourcePersistent = ArrayList<MarketHistoryStore.Candle>(array.length())
        val fetchedAt = futuresMarketData.exchangeNowMs()

        for (i in 0 until array.length()) {
            val row = array.getJSONArray(i)
            val openTime = row.getLong(0)
            val closeTime = row.getLong(6)
            // Persist only closed candles. The forming candle belongs to the
            // websocket/live cache and must never make history look complete.
            if (closeTime >= fetchedAt) continue

            val open = row.getString(1).toDouble()
            val high = row.getString(2).toDouble()
            val low = row.getString(3).toDouble()
            val close = row.getString(4).toDouble()
            val volume = row.getString(5).toDouble()

            source += CandleN(
                openTime,
                open,
                high,
                low,
                close,
                volume
            )

            if (frame == sourceFrame) {
                sourcePersistent += MarketHistoryStore.Candle(
                    openTime = openTime,
                    closeTime = closeTime,
                    open = open,
                    high = high,
                    low = low,
                    close = close,
                    volume = volume
                )
            }
        }

        // Never persist or accept an incomplete REST series as healed history.
        // A short outage leaves the old SQLite evidence intact for diagnosis.
        if (source.isNotEmpty() && !cachedFixedFrameKlinesValid(source, sourceFrame)) {
            val reason = if (scannerRawLimit == null) "FUTURES_NATIVE_CANDLE_SEQUENCE_GAPPED_OR_INVALID"
                else if (source.any { !validNativeCandle(it) }) "H1_OHLC_UNVERIFIED" else "H1_HISTORY_GAP"
            throw IllegalStateException("$reason: $normalizedSymbol/$sourceFrame")
        }

        // This is the missing persistence step diagnosed by the Log branch:
        // REST-fetched candles must enter the same SQLite store used by
        // history/status/diagnostics, not remain only in RAM.
        if (sourcePersistent.isNotEmpty()) {
            historyStore.upsertBatch(
                normalizedSymbol,
                frame,
                sourcePersistent,
                complete = false,
                expectedRevision = requestRevision
            )
        }

        val result = if (frame == sourceFrame) {
            source.takeLast(effectiveLimit)
        } else {
            aggregateCandles(
                source,
                frameSeconds(frame) * 1000L,
                effectiveLimit
            )
        }

        if (frame != sourceFrame && result.isNotEmpty()) {
            val bucketMs = frameSeconds(frame) * 1000L
            historyStore.upsertBatch(
                normalizedSymbol,
                frame,
                result.map {
                    MarketHistoryStore.Candle(
                        openTime = it.t,
                        closeTime = it.t + bucketMs - 1L,
                        open = it.o,
                        high = it.h,
                        low = it.l,
                        close = it.c,
                        volume = it.v
                    )
                },
                complete = false
            )
        }

        // Re-read the committed rows rather than publish a REST response
        // which raced a WS correction. Legacy synthetic frames are not eligible.
        val committed=durableWorkingHistory(normalizedSymbol,frame,effectiveLimit)
        val finalNow=futuresMarketData.exchangeNowMs()
        val verified=committed.candles.takeLast(effectiveLimit)
        if (scannerRawLimit != null) {
            check(historyStore.indicatorCacheRevision(normalizedSymbol,frame)==committed.revision) {
                "H1_HISTORY_UNVERIFIED: revision changed during read"
            }
            // Return a short, committed prefix only to the readiness loader, never directly to analysis.
            if (verified.isNotEmpty()) {
                check(verified.all { validNativeCandle(it) }) { "H1_OHLC_UNVERIFIED" }
                check(committed.continuous && cachedFixedFrameKlinesValid(verified,frame)) { "H1_HISTORY_GAP" }
                check(candleSeriesCurrent(verified,frame,finalNow)) { "H1_SNAPSHOT_STALE" }
            }
        } else {
            check(committed.continuous && cachedFixedFrameKlinesValid(verified,frame) &&
                candleSeriesCurrent(verified,frame,finalNow) &&
                historyStore.indicatorCacheRevision(normalizedSymbol,frame)==committed.revision) {
                "HISTORY_DURABLE_WORKING_SET_NOT_CURRENT: $normalizedSymbol/$frame"
            }
        }
        if(result.isNotEmpty()) candleCache[cacheKey]=now to verified
        return verified
    }

    private fun aggregateCandles(
        source: List<CandleN>,
        bucketMs: Long,
        limit: Int
    ): List<CandleN> {
        if (source.isEmpty() || bucketMs <= 0L) return emptyList()

        val out = ArrayList<CandleN>()
        var bucketStart = -1L
        var open = 0.0
        var high = 0.0
        var low = 0.0
        var close = 0.0
        var volume = 0.0

        fun flush() {
            if (bucketStart >= 0L) {
                out.add(CandleN(bucketStart, open, high, low, close, volume))
            }
        }

        for (c in source) {
            val b = (c.t / bucketMs) * bucketMs
            if (b != bucketStart) {
                flush()
                bucketStart = b
                open = c.o
                high = c.h
                low = c.l
                close = c.c
                volume = c.v
            } else {
                high = max(high, c.h)
                low = min(low, c.l)
                close = c.c
                volume += c.v
            }
        }
        flush()

        val exchangeNowMs = futuresMarketData.exchangeNowMs()
        return out
            .filter { it.t + bucketMs <= exchangeNowMs }
            .takeLast(limit)
    }

    /**
     * Persist an exchange-history slice. Backwards sync always starts BEFORE
     * SQLite's oldest saved bar, so restarts never download the same six pages.
     * Once the exchange beginning was reached, only fetch missing new bars.
     *
     * Return only the small working set, never all historical rows in RAM.
     */
    private val historyGapRetryAfter = java.util.concurrent.ConcurrentHashMap<String,Long>()

    /** Repair one bounded missing range, independently of the newest cursor.
     * REST proof must contain the actual missing rows; an empty response
     * leaves the range registered. This worker has no order permissions. */
    private fun repairKnownHistoryGap(symbol:String,frame:String) {
        if(!archiveWorkAllowed()) return
        val gap=historyStore.firstMissingRange(symbol,frame) ?: return
        val key="$symbol:$frame"
        val nowElapsed=android.os.SystemClock.elapsedRealtime()
        if(nowElapsed < (historyGapRetryAfter[key] ?: 0L)) return
        try {
            val verifiedNow=futuresMarketData.exchangeNowMs()
            var endExclusive=gap.startMs
            var requested=0
            while(endExclusive<gap.endExclusiveMs && requested<500) {
                val close=nativeHistoryCloseMs(endExclusive,frame)
                    ?: error("HISTORY_GAP_OFF_GRID: $symbol/$frame")
                check(close<verifiedNow && close<Long.MAX_VALUE)
                endExclusive=close+1L
                requested++
            }
            check(requested>0 && endExclusive<=gap.endExclusiveMs)
            val rows=futuresMarketData.klines(symbol,frame,requested,
                startTime=gap.startMs,endTime=endExclusive-1L)
            val batch=ArrayList<MarketHistoryStore.Candle>(rows.length())
            var expected=gap.startMs
            for(i in 0 until rows.length()) {
                val r=rows.getJSONArray(i)
                val opened=r.getLong(0)
                val closed=r.getLong(6)
                check(opened==expected && opened<endExclusive &&
                    nativeHistoryCloseMs(opened,frame)==closed && closed<verifiedNow) {
                    "HISTORY_GAP_REPAIR_NONCONTIGUOUS: $symbol/$frame expected=$expected got=$opened"
                }
                batch+=MarketHistoryStore.Candle(opened,r.getString(1).toDouble(),
                    r.getString(2).toDouble(),r.getString(3).toDouble(),
                    r.getString(4).toDouble(),r.getString(5).toDouble(),closed)
                expected=closed+1L
            }
            check(batch.isNotEmpty()) { "HISTORY_GAP_UNAVAILABLE: $symbol/$frame" }
            historyStore.upsertBatch(symbol,frame,batch,missingOnly=true)
            historyGapRetryAfter.remove(key)
        } catch(failure:Exception) {
            // Old listing/venue gaps may never be fillable. Keep proof of the
            // gap and do not repeatedly hammer the public API for it.
            historyGapRetryAfter[key]=nowElapsed+300_000L
            historyStore.setError(symbol,frame,failure.message ?: failure.javaClass.simpleName)
            throw failure
        }
    }

    private fun fetchFullHistory(
        symbol: String,
        frame: String = "1h",
        maxPages: Int = 4
    ) {
        val normalizedSymbol = symbol.uppercase(Locale.US)
        val pageLimit = maxPages.coerceIn(1, 8)
        try {
            if (!historyStore.isComplete(normalizedSymbol, frame)) {
                val previousOldest = historyStore.oldest(normalizedSymbol, frame)
                var endTime = if (previousOldest > 0L) previousOldest - 1L
                    else futuresMarketData.exchangeNowMs()
                for (page in 0 until pageLimit) {
                    if (!archiveWorkAllowed() || Thread.currentThread().isInterrupted) break
                    val array = futuresMarketData.klines(
                        normalizedSymbol, frame, 1000, endTime = endTime
                    )
                    if (array.length() == 0) {
                        // No known candles means unavailable history, not a verified
                        // exchange beginning. Do not mark an empty database complete.
                        if (historyStore.count(normalizedSymbol, frame) > 0L)
                            historyStore.markComplete(normalizedSymbol, frame)
                        break
                    }
                    val exchangeNowMs = futuresMarketData.exchangeNowMs()
                    val batch = ArrayList<MarketHistoryStore.Candle>(array.length())
                    var oldestPageTime = Long.MAX_VALUE
                    for (i in 0 until array.length()) {
                        val row = array.getJSONArray(i)
                        val openTime = row.getLong(0)
                        val closeTime = row.getLong(6)
                        if (openTime <= 0L || openTime > endTime) {
                            throw IllegalStateException("Historical USD-M Futures pagination did not move backwards")
                        }
                        oldestPageTime = minOf(oldestPageTime, openTime)
                        if (!futuresMarketData.isCandleClosed(closeTime, exchangeNowMs)) continue
                        batch += MarketHistoryStore.Candle(
                            openTime, row.getString(1).toDouble(), row.getString(2).toDouble(),
                            row.getString(3).toDouble(), row.getString(4).toDouble(),
                            row.getString(5).toDouble(), closeTime
                        )
                    }
                    if (batch.isNotEmpty()) {
                        historyStore.upsertBatch(normalizedSymbol, frame, batch,missingOnly=true)
                    }
                    if (oldestPageTime <= 0L || oldestPageTime >= endTime) {
                        throw IllegalStateException("Historical pagination failed to advance")
                    }
                    if (array.length() < 1000) {
                        historyStore.markComplete(normalizedSymbol, frame)
                        break
                    }
                    endTime = oldestPageTime - 1L
                }
            } else {
                // Catch up any number of closed bars missed while the phone was
                // offline. A three-bar tail request missed gaps longer than 3 bars.
                var newest = historyStore.newest(normalizedSymbol, frame)
                if (newest <= 0L) throw IllegalStateException("Complete history has no persisted candles")
                // At startup the full-history worker iterates 180 approved
                // symbol/frame pairs. All 180 pairs in the operator ZIP were
                // already complete, yet the old code performed at least one
                // unnecessary Binance kline GET per pair, colliding with H1
                // scanning and the independent public-time freshness budget.
                // Do not download a tail until its NEXT candle has actually
                // CLOSED according to freshly verified Binance server UTC.
                // Incomplete history always takes the other paginated path.
                val nowForTail = futuresMarketData.exchangeNowMs()
                if (futuresMarketData.isLastClosedCandleCurrent(newest, frame, nowForTail)) {
                    return
                }
                for (page in 0 until pageLimit) {
                    if (!archiveWorkAllowed() || Thread.currentThread().isInterrupted) break
                    val array = futuresMarketData.klines(
                        normalizedSymbol, frame, 1000, startTime = newest + 1L
                    )
                    if (array.length() == 0) break
                    val now = futuresMarketData.exchangeNowMs()
                    val batch = ArrayList<MarketHistoryStore.Candle>(array.length())
                    var expectedOpen=futuresMarketData.klineCloseTimeMs(newest,frame)+1L
                    for (i in 0 until array.length()) {
                        val row = array.getJSONArray(i)
                        val opened = row.getLong(0)
                        val closed = row.getLong(6)
                        if (opened <= newest) continue
                        if (!futuresMarketData.isCandleClosed(closed, now)) break
                        check(opened==expectedOpen) {
                            "PERSISTENT_HISTORY_INCREMENT_GAP: $normalizedSymbol/$frame " +
                                "expected=$expectedOpen got=$opened"
                        }
                        val parsed=CandleN(opened,row.getString(1).toDouble(),
                            row.getString(2).toDouble(),row.getString(3).toDouble(),
                            row.getString(4).toDouble(),row.getString(5).toDouble())
                        require(validNativeCandle(parsed)) {
                            "PERSISTENT_HISTORY_INCREMENT_INVALID_OHLCV: $normalizedSymbol/$frame"
                        }
                        batch += MarketHistoryStore.Candle(
                            opened,parsed.o,parsed.h,parsed.l,parsed.c,parsed.v,closed
                        )
                        expectedOpen=futuresMarketData.klineCloseTimeMs(opened,frame)+1L
                    }
                    if (batch.isEmpty()) break
                    historyStore.upsertBatch(normalizedSymbol, frame, batch,missingOnly=true)
                    val next = batch.last().openTime
                    if (next <= newest) throw IllegalStateException("History incremental cursor stalled")
                    newest = next
                    if (array.length() < 1000) break
                }
            }
        } catch (failure: Exception) {
            historyStore.setError(normalizedSymbol, frame, failure.message ?: failure.javaClass.simpleName)
            throw failure
        }

    }

    @Synchronized
    private fun loadUniverse(): Triple<List<String>, Map<String, Double>, Map<String, Double>> {
        val nowMs = System.currentTimeMillis()
        val cached = cachedScanUniverse
        val cachedAt = scanUniverseCacheAtMs
        if (cached != null && cachedAt > 0L && nowMs >= cachedAt &&
            nowMs - cachedAt < scanUniverseCacheTtlMs
        ) {
            // Liquidity/24h volume is a coarse scan preselection only. The entry
            // path independently obtains a fresh Futures top-of-book before mutation.
            return Triple(cached.first.toList(), HashMap(cached.second), HashMap(cached.third))
        }

        // Volume and public bid/ask are OPTIONAL read-only ranking context.
        // Previously one missing contract or a short-lived 24h ticker outage
        // threw here and cancelled analysis of ALL approved H1 charts. Unknown
        // spreads remain -1 (never executable) and final live top-of-book,
        // account and spread preflights must still pass independently.
        val volumes = HashMap<String, Double>()
        val volumeError=runCatching { futuresMarketData.ticker24h() }
        val volumeRows=volumeError.getOrNull()
        if(volumeRows!=null) for(i in 0 until volumeRows.length()) {
            val item=volumeRows.optJSONObject(i) ?: continue
            val symbol=item.optString("symbol").uppercase(Locale.US)
            val volume=item.optString("quoteVolume").toDoubleOrNull()
            if(symbol in coreSymbols && volume!=null && volume.isFinite() && volume>0)
                volumes[symbol]=volume
        }
        val spreads = HashMap<String, Double>()
        val bookError=runCatching { futuresMarketData.bookTickers() }
        val bookRows=bookError.getOrNull()
        if(bookRows!=null) for(i in 0 until bookRows.length()) {
            val item=bookRows.optJSONObject(i) ?: continue
            val symbol=item.optString("symbol").uppercase(Locale.US)
            if(symbol !in coreSymbols) continue
            val bid=item.optString("bidPrice").toDoubleOrNull()
            val ask=item.optString("askPrice").toDoubleOrNull()
            if(bid!=null && ask!=null && bid.isFinite() && ask.isFinite() &&
                bid>0 && ask>=bid) spreads[symbol]=(ask-bid)/bid
        }
        val missingSpreads=coreSymbols.filter { spreads[it]==null }
        val missingVolumes=coreSymbols.filter { volumes[it]==null }
        scannerMarketMetadataWarning=if(missingSpreads.isEmpty() && missingVolumes.isEmpty()) null else
            "READ_ONLY_MARKET_METADATA_PARTIAL: unknown_spread=" + missingSpreads.joinToString(",") +
            "; unknown_volume=" + missingVolumes.joinToString(",") +
            "; volume_error=" + (volumeError.exceptionOrNull()?.javaClass?.simpleName ?: "none") +
            "; book_error=" + (bookError.exceptionOrNull()?.javaClass?.simpleName ?: "none")
        val snapshot = Triple(coreSymbols.toList(), volumes.toMap(), spreads.toMap())
        cachedScanUniverse = snapshot
        scanUniverseCacheAtMs = nowMs
        return Triple(snapshot.first.toList(), HashMap(snapshot.second), HashMap(snapshot.third))
    }

    private fun markScanProgress() {
        synchronized(this) {
            scanProgressSymbols += 1
            scanLastProgressAt = System.currentTimeMillis()
        }
    }

    private fun requestScan() {
        // The scanner uses REST market data/history; WS remains an execution prerequisite.
        // Gate failures are surfaced as actionable states rather than silent early returns.
        // Do not pass hard-coded "safe" values into the scanner gate. The scanner
        // must reflect the real runtime safety latches and the authoritative Futures
        // coordinator; otherwise a manual scan can appear RUNNING during reconciliation.
        val gateState = scannerDataReadinessState(
            running = running,
            historyReady = readOnlyH1Ready,
            marketDataFresh = marketDataFresh()
        )
        if (gateState != "RUNNABLE") {
            scannerState = gateState
            scannerError = when (gateState) {
                "STOPPED" -> "Runtime is stopped; press START after Futures credentials are configured"
                "WAITING_FOR_HISTORY" -> historyLastError ?: "Waiting for the first verified closed H1 working set"
                "WAITING_FOR_MARKET_DATA" -> restLastError ?: "Futures REST market data is stale or unavailable"
                else -> "Read-only scanner data gate is not ready: " + gateState
            }
            return
        }

        // An unsigned Binance /time pulse is independent of H1 discovery.
        // Do not fan out fifteen 1h REST tasks against an expired UTC anchor.
        // A stale clock cannot validate candle closure or authorize entries.
        if (!futuresMarketData.clockSnapshot().optBoolean("fresh", false)) {
            scannerState = "WAITING_FOR_EXCHANGE_CLOCK"
            scannerError = "Binance UTC is not verified; independent 5s clock probe is retrying. H1 analysis deferred, entries blocked."
            return
        }

        synchronized(this) {
            val retryAfterVerifiedReconciliation = scanRetryAfterReconciliation &&
                !futuresReconciliationRunning &&
                futuresCampaignCoordinator.state != NativeFuturesCampaignCoordinator.State.RECONCILE_REQUIRED
            if (scanning || (!retryAfterVerifiedReconciliation &&
                !shouldScheduleReadOnlyScan(System.currentTimeMillis(),lastScanAt))) return
            scanRetryAfterReconciliation = false
            scanning = true
            scannerError = null
            scanRunId = "scan-" + System.currentTimeMillis()
            scanStartedAt = System.currentTimeMillis()
            scanLastProgressAt = scanStartedAt
            scanProgressSymbols = 0
            scannerState = "RUNNING"
        }

        Thread {
            val startedAt = System.currentTimeMillis()
            try {
                performScan()
                // End-state publication belongs to the synchronized finally
                // block. Publishing READY while scanning=true produced a real
                // exported diagnostic contradiction (2026-11-04: READY, 10/10,
                // scanning=true) even though the completed cached scan was healthy.
            } catch (x: Exception) {
                scannerState = "FAILED"
                scannerError = x.javaClass.simpleName + ": " + (x.message ?: "")
                lastError = scannerError
            } finally {
                synchronized(this) {
                    val finishedAt = System.currentTimeMillis()
                    lastScanDurationMs = finishedAt - startedAt
                    lastScanAt = finishedAt
                    scanLastProgressAt = finishedAt
                    scanning = false
                    // The campaign scanner may deliberately finish as
                    // PARTIAL_BLOCKED, FAILED or READY_BLOCKED. Preserve it.
                    if (scannerState == "RUNNING") scannerState = "READY"
                    if (scannerState == "READY") {
                        scannerError = null
                        lastError = null
                    }
                }
            }
        }.also {
            it.isDaemon = true
            it.name = "williams-scanner"
            it.start()
        }
    }

    private fun campaignPendingRiskPct(): Double =
        synchronized(pendingEntries) {
            pendingEntries.values.sumOf {
                conservativeRiskReservation(it.riskReservedPct, maxTotalRiskPct)
            }.coerceAtMost(maxTotalRiskPct)
        }

    private fun campaignRiskUsedPct(): Double =
        (
            positionList().sumOf {
                conservativeRiskReservation(it.riskPct, maxTotalRiskPct)
            } + campaignPendingRiskPct()
        ).coerceAtMost(maxTotalRiskPct)

    private fun campaignRemainingRiskPct(equity: Double): Double =
        if (equity <= 0.0) 0.0
        else (maxTotalRiskPct - campaignRiskUsedPct()).coerceAtLeast(0.0)

    // Retired Spot balance/order-capacity helpers removed; Futures limits come from exchangeInfo.
    
    /**
     * One account-wide Execution Door for every runtime-issued Futures mutation.
     * Safety/recovery actions may explicitly opt into paused/stopped/reconcile states;
     * ordinary entries never can. The lease is committed to SQLite and mirrored to
     * encrypted preferences before network I/O. An unresolved lease fails closed.
     */
    private fun withCampaignMutation(
        symbol: String,
        purpose: String,
        allowPaused: Boolean = false,
        allowStopped: Boolean = false,
        allowKillLatched: Boolean = false,
        allowReconcileRequired: Boolean = false,
        waitForDoorMs: Long = 0L,
        block: () -> JSONObject
    ): JSONObject {
        executionDoorBlocker(
            running = running,
            paused = paused,
            reconcileRequired = reconcileRequired,
            killLatched = killLatched,
            allowPaused = allowPaused,
            allowStopped = allowStopped,
            allowKillLatched = allowKillLatched,
            allowReconcileRequired = allowReconcileRequired
        )?.let { error(it) }

        // Mutations are serialized account-wide through one durable Execution Door.
        // This serialization does not limit the number of distinct-symbol open campaigns.
        val reservationKey = FUTURES_EXECUTION_DOOR_KEY
        val priority = executionPriorityForPurpose(purpose)
        val admission = try {
            executionGate.reserve(reservationKey, priority, waitForDoorMs.coerceAtLeast(0L))
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            error("Interrupted while waiting for the Futures Execution Door")
        }
        require(admission == ExecutionAdmission.ACQUIRED) {
            "Futures Execution Door is already reserved by another mutation: " +
                admission.name + "; priority=" + priority.name + "; purpose=" + purpose
        }
        executionDoorBlocker(running, paused, reconcileRequired, killLatched,
            allowPaused, allowStopped, allowKillLatched, allowReconcileRequired)?.let {
            executionGate.release(reservationKey)
            error(it)
        }

        val leasePersisted = runCatching {
            executionStore.writeExecutionGate(symbol, purpose) &&
                prefs.edit()
                    .putString("execution_gate_symbol", symbol)
                    .putString("execution_gate_purpose", purpose)
                    .commit()
        }.getOrDefault(false)
        // No exchange I/O has started. Publish the recovery fence BEFORE any
        // release, including when the SQLite write or mirror commit throws.
        if (!leasePersisted) {
            reconcileRequired = true
            val finalization = finalizeExecutionDoorLease(
                requiresReconciliation = true,
                persistReconciliation = { persistSafetyFlag("reconcile_required", true) },
                clearSqliteLease = { executionStore.writeExecutionGate("", "") },
                clearPreferenceLease = { prefs.edit().remove("execution_gate_symbol").remove("execution_gate_purpose").commit() }
            )
            val blocker = "Futures Execution Door lease could not be committed; exchange mutation blocked: " + finalization.name
            lastError = blocker
            scannerError = blocker
            stateMachine.force(TradingState.RECONCILE_REQUIRED, blocker)
            if (finalization == ExecutionLeaseFinalization.RELEASE_ALLOWED)
                executionGate.release(reservationKey)
            error(blocker)
        }

        var unresolvedOutcome = false
        try {
            val result = block()
            // A coordinator safe_preflight_rejection is emitted only before the
            // intent is journaled and before any exchange order mutation. Do not
            // poison the account-wide reconciliation latch for a rejected candidate
            // (e.g. a filter/slot/risk failure); still fail closed on every ambiguous
            // or post-mutation error.
            val safePreflightRejection = result.optBoolean("safe_rejection", false) &&
                !result.optBoolean("mutation_attempted", true)
            val reportedFailure = !safePreflightRejection && (
                (result.has("ok") && !result.optBoolean("ok", false)) ||
                    (result.has("accepted") && !result.optBoolean("accepted", false))
                )
            if (reportedFailure) {
                unresolvedOutcome = true
                reconcileRequired = true
                persistSafetyFlag("reconcile_required", true)
                val blocker = "Futures mutation returned an unresolved/non-success result ($purpose): " +
                    result.optString("blocker", result.optString("error", result.optString("state", "not_ok")))
                lastError = blocker
                scannerError = blocker
                stateMachine.force(
                    if (killLatched) TradingState.KILL_SWITCH_LATCHED
                    else TradingState.RECONCILE_REQUIRED,
                    blocker
                )
            }
            return result
        } catch (failure: Throwable) {
            unresolvedOutcome = true
            // An exception after a mutation request may mean Binance accepted it but
            // the response was lost. Do not reopen the execution path until exchange
            // state has been reconciled, even if the caller forgets to latch the error.
            reconcileRequired = true
            persistSafetyFlag("reconcile_required", true)
            val blocker = "Futures mutation outcome requires reconciliation ($purpose): " +
                (failure.message ?: failure.javaClass.simpleName)
            lastError = blocker
            scannerError = blocker
            stateMachine.force(
                if (killLatched) TradingState.KILL_SWITCH_LATCHED
                else TradingState.RECONCILE_REQUIRED,
                blocker
            )
            throw failure
        } finally {
            // Unknown outcomes must leave a durable reconcile fence before
            // erasing the only durable indication of an in-flight mutation.
            // The reservation is never released on timeout or failed disk I/O.
            val finalization = finalizeExecutionDoorLease(
                requiresReconciliation = unresolvedOutcome || reconcileRequired,
                persistReconciliation = { persistSafetyFlag("reconcile_required", true) },
                clearSqliteLease = { executionStore.writeExecutionGate("", "") },
                clearPreferenceLease = { prefs.edit().remove("execution_gate_symbol").remove("execution_gate_purpose").commit() }
            )
            if (finalization != ExecutionLeaseFinalization.RELEASE_ALLOWED) {
                reconcileRequired = true
                persistSafetyFlag("reconcile_required", true)
                val blocker = "Futures Execution Door lease could not be cleared durably after mutation: " + finalization.name
                lastError = blocker
                scannerError = blocker
                stateMachine.force(TradingState.RECONCILE_REQUIRED, blocker)
                throw IllegalStateException(blocker)
            }
            executionGate.release(reservationKey)
        }
    }

    /**
     * Reconciliation can place, replace, or cancel protective algo orders. It therefore
     * belongs behind the same durable account-wide Execution Door as entries/exits.
     */
    private fun reconcileFuturesThroughDoor(
        purpose: String,
        allowStopped: Boolean = false,
        allowKillLatched: Boolean = false,
        waitForDoorMs: Long = 50_000L,
        expectedRuntimeGeneration:Long?=null
    ): JSONObject {
        fun currentGeneration()=expectedRuntimeGeneration==null ||
            (running && expectedRuntimeGeneration==runtimeGeneration)
        fun obsolete()=JSONObject().put("ok",false).put("safe_rejection",true)
            .put("mutation_attempted",false).put("stale_generation",true)
            .put("blocker","PROTECTION_SUPERVISOR_GENERATION_CHANGED")
        if(!currentGeneration()) return obsolete()
        // Bound lock acquisition so a stalled account-wide reconciliation cannot strand
        // queued private-stream work indefinitely. Unknown exchange state remains blocked.
        val waitStartedAtMs = System.currentTimeMillis()
        // Periodic management stays opportunistic; a private-stream sync waits
        // fairly for a bounded window to avoid starvation from fast maintenance.
        // An overlap still cannot grant new trading authority or create two workers.
        // Kill, startup, and explicit operator recovery remain strict.
        val deferrable = deferrableFuturesReconciliation(purpose)
        val lockAcquired = try {
            futuresReconciliationLock.tryLock(
                futuresReconciliationLockBudgetMs(purpose,waitForDoorMs),
                TimeUnit.MILLISECONDS
            )
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            lastReconciliationLockWaitFailure = "Interrupted while waiting for the account-wide reconciliation lock"
            false
        }
        lastReconciliationLockWaitMs = (System.currentTimeMillis() - waitStartedAtMs).coerceAtLeast(0L)
        if (!lockAcquired && deferrable &&
            !Thread.currentThread().isInterrupted && futuresReconciliationRunning) {
            // The owner continues to hold the Execution Door. No new entry is
            // enabled here; the periodic monitor rechecks on the next tick.
            return JSONObject().put("ok", false)
                .put("deferred_to_active_reconciliation", true)
                .put("blocker", "exchange_reconciliation_in_progress")
        }
        if (!lockAcquired) {
            if(!currentGeneration()) return obsolete()
            val baseReason = if (Thread.currentThread().isInterrupted) {
                "Futures reconciliation ($purpose) was interrupted while waiting for the account-wide reconciliation lock"
            } else {
                "Futures reconciliation ($purpose) timed out after ${lastReconciliationLockWaitMs}ms waiting for the account-wide reconciliation lock"
            }
            reconcileRequired = true
            val latchPersisted = persistSafetyFlag("reconcile_required", true)
            val reason = if (latchPersisted) baseReason
                else "$baseReason; SQLite failed to persist the reconciliation safety latch"
            lastReconciliationLockWaitFailure = reason
            lastReconciliationAttemptAtMs = waitStartedAtMs
            lastReconciliationCompletedAtMs = System.currentTimeMillis()
            lastReconciliationResult = "BLOCKED_LOCK: $reason"
            lastError = reason
            stateMachine.force(TradingState.RECONCILE_REQUIRED, reason)
            // Do not enter the coordinator monitor here: the lock owner may still be
            // inside reconcile(), so recording a blocker there could recreate the hang.
            return JSONObject()
                .put("ok", false)
                .put("engine", "USD_M_FUTURES_TESTNET")
                .put("state", "RECONCILE_REQUIRED")
                .put("blocker", reason)
                .put("lock_wait_ms", lastReconciliationLockWaitMs)
        }
        futuresReconciliationRunning = true
        lastReconciliationAttemptAtMs = System.currentTimeMillis()
        lastReconciliationResult = "RUNNING"
        lastReconciliationLockWaitFailure = null
        try {
            if(!currentGeneration()) return obsolete()
            // The Door may reject before invoking the lambda (e.g. reservation timeout,
            // interrupted wait, or failed durable lease). Record that concrete blocker in
            // the coordinator; otherwise its previous "exchange_reconciliation_in_progress"
            // text survives even though no reconciliation task is running.
            val result = try {
                withCampaignMutation(
                    symbol = "FUTURES_ACCOUNT",
                    purpose = purpose,
                    allowPaused = true,
                    allowStopped = allowStopped,
                    allowKillLatched = allowKillLatched,
                    allowReconcileRequired = true,
                    waitForDoorMs = waitForDoorMs
                ) {
                    if(!currentGeneration()) obsolete() else futuresCampaignCoordinator.reconcile()
                }
            } catch (failure: Exception) {
                if(!currentGeneration()) return obsolete()
                val reason = "Execution Door prevented Futures reconciliation ($purpose): " +
                    (failure.message ?: failure.javaClass.simpleName)
                val blocked = futuresCampaignCoordinator.recordReconciliationBlocker(reason)
                lastError = reason
                blocked
            }
            // The reconciliation Door has been released. Each verified safety
            // exit gets its own durable Door and stable id; the original blocked
            // result remains blocked until a subsequent fresh snapshot is safe.
            if(result.optBoolean("stale_generation") || !currentGeneration()) return result
            val requiredExits = result.optJSONArray("required_safety_exits") ?: JSONArray()
            val safetyExitResults = JSONArray()
            for (index in 0 until requiredExits.length()) {
                if(!currentGeneration()) return result
                val request = requiredExits.getJSONObject(index)
                val outcome = runCatching {
                    val unprotected = request.optString("reason") == "UNPROTECTED_POSITION_GUARD"
                    withCampaignMutation(symbol = request.getString("symbol"),
                        purpose = if(unprotected) "UNPROTECTED_POSITION_GUARD_EXIT" else "LIQUIDATION_GUARD_EXIT",
                        allowPaused = true, allowStopped = true, allowKillLatched = true,
                        allowReconcileRequired = true, waitForDoorMs = waitForDoorMs
                    ) {
                        if(!currentGeneration()) obsolete()
                        else if(unprotected) futuresCampaignCoordinator.executeRequiredUnprotectedSafetyExit(request)
                        else futuresCampaignCoordinator.executeRequiredSafetyExit(request)
                    }
                }.getOrElse { JSONObject().put("ok", false).put("blocker", it.message ?: it.javaClass.simpleName) }
                safetyExitResults.put(JSONObject().put("symbol", request.optString("symbol")).put("result", outcome))
            }
            if (safetyExitResults.length() > 0) result.put("safety_exit_results", safetyExitResults)
            // P0: do not leave the user's priceProtect=true Binance Demo STOP
            // permanently outside management. Under the SAME account-wide
            // reconciliation lock, migrate at most one verified manual STOP
            // per tick. The dedicated handoff places and confirms the NEW
            // MARK_PRICE stop BEFORE considering cancellation of the old
            // reduce-only stop. Unknown mutations persist and are queried
            // rather than blindly retried. This never grants new entries.
            val pendingManualHandoffs = runCatching {
                futuresCampaignCoordinator.manualPriceProtectedStopHandoffCandidates()
            }.getOrDefault(emptyList())
            if (pendingManualHandoffs.isNotEmpty()) {
                val handoffResults = JSONArray()
                // A permanently blocked manual STOP on alphabetically first
                // symbol must not starve other live signed positions forever.
                val selected = synchronized(this) {
                    val choice=nextFuturesManualHandoffCandidate(
                        pendingManualHandoffs,manualPriceProtectedStopHandoffCursor)
                    manualPriceProtectedStopHandoffCursor=choice.second
                    listOfNotNull(choice.first)
                }
                for (symbol in selected) {
                    if(!currentGeneration()) return result
                    val observation = runCatching {
                        withCampaignMutation(symbol = symbol,
                            purpose = "SIGNED_MANUAL_PRICE_PROTECTED_STOP_HANDOFF",
                            allowPaused = true, allowStopped = true,
                            allowKillLatched = true, allowReconcileRequired = true,
                            waitForDoorMs = waitForDoorMs
                        ) {
                            if(!currentGeneration()) obsolete()
                            else futuresCampaignCoordinator.handoffManualPriceProtectedStop(
                                symbol,futuresApiKeyFingerprint(key()))
                        }
                    }.getOrElse { failure ->
                        JSONObject().put("status","HANDOFF_RECONCILIATION_REQUIRED")
                            .put("mutation_attempted",JSONObject.NULL)
                            .put("error",safeDiagnosticText(
                                failure.message ?: failure.javaClass.simpleName))
                    }
                    handoffResults.put(JSONObject().put("symbol",symbol)
                        .put("result",observation))
                    runCatching { auditStore.recordCockpitEvent(
                        "SIGNED_STOP_HANDOFF",symbol,state=observation.optString("status"),
                        detail="Standalone signed Demo STOP handoff; new entries remain blocked"
                    ) }
                }
                result.put("manual_price_protected_stop_handoffs",handoffResults)
            }
            // The account Door is released, but this reconciliation still owns
            // futuresReconciliationLock. Run approved stop-only maintenance here:
            // a periodic management tick can be coalesced behind a continuous
            // private-stream reconciliation and never reach its failure branch.
            // Neither the reconciliation result nor entry authority is relaxed.
            if(!currentGeneration()) return result
            runOperatorStopSupervisionIfDue(expectedRuntimeGeneration)
            if(!currentGeneration()) return result
            // Diagnostics 24: maintenance reconciliation repeats every ~6-7s.
            // Clearing the read-only signed position cache on EVERY result
            // (including blocked/unowned-stop results) made the Active screen
            // alternate between real positions and an empty loading state.
            // Keep last-known rows for display, including during failed/ongoing
            // REST refresh. The fast-status path marks them UNVERIFIED as soon
            // as their 15s signed-snapshot freshness window expires. It also
            // schedules another signed refresh. This display cache is NEVER an
            // execution admission, stop-proof, ownership or FLAT confirmation.
            // Explicit credential reset and acknowledged stop replacement still
            // clear or invalidate the cache through their own separate paths.
            if (result.optBoolean("ok", false)) {
                // Completion time must not make an old account/position snapshot
                // look fresh after slow history queries or STOP maintenance.
                lastRestReconcileMs = result.optLong("exchange_snapshot_started_at_ms", 0L)
                lastSuccessfulReconciliationCompletedAtMs = System.currentTimeMillis()
                lastReconciliationResult = "SUCCESS"
            } else {
                lastReconciliationResult = "BLOCKED: " +
                    result.optString("blocker", result.optString("error", "unknown"))
            }
            runCatching { auditStore.recordReconciliationObservation(
                purpose, result.optString("state"), result.optBoolean("ok"),
                result.optString("blocker")) }
            return result
        } finally {
            lastReconciliationCompletedAtMs = System.currentTimeMillis()
            if (lastReconciliationResult == "RUNNING") {
                lastReconciliationResult = "INTERRUPTED_OR_ABORTED"
            }
            futuresReconciliationRunning = false
            futuresReconciliationLock.unlock()
        }
    }

    private fun requireSuccessfulFuturesReconciliation(purpose: String) {
        val result = reconcileFuturesThroughDoor(
            purpose,
            allowStopped = true,
            allowKillLatched = true
        )
        if (result.optBoolean("ok", false)) return
        val blocker = result.optString("blocker", result.optString("error", "Futures reconciliation failed"))
        reconcileRequired = true
        persistSafetyFlag("reconcile_required", true)
        lastError = blocker
        scannerError = blocker
        stateMachine.force(TradingState.RECONCILE_REQUIRED, blocker)
        throw IllegalStateException(blocker)
    }

    private fun campaignEntryCandidate(candidate: BaseAnalysis): CampaignSignalN? =
        williamsPendingStopHeads(candidate.campaignSignals.filter {
            williamsVerifiedNewRiskSource(it.strategyProfile) &&
            williamsProfileAllowsSource(williamsProfile,it.strategyProfile) && it.role=="ENTRY" },
            { campaignSignalDirection(it.type).orEmpty() }, { it.triggerPrice }, { it.signalId })
            .minByOrNull { it.signalBarTimeMs }

    // Legacy Spot-era campaign submission/management/recovery implementation removed.
    // Entry, trailing protection, and exits are owned by NativeFuturesCampaignCoordinator.

    /**
     * At most one preflight at a time, one attempt per minute while unverified.
     * The existing daily-loss function remains the authoritative fail-closed gate.
     */
    private fun scheduleDailyRiskBaselinePreflight() {
        val now = System.currentTimeMillis()
        synchronized(dailyRiskPreflightLock) {
            if (dailyRiskPreflightRunning ||
                (lastDailyRiskPreflightAtMs > 0L && now - lastDailyRiskPreflightAtMs < 60_000L)
            ) return
            dailyRiskPreflightRunning = true
            lastDailyRiskPreflightAtMs = now
        }
        Thread {
            try {
                runCatching { checkFuturesDailyLoss() }.onFailure { failure ->
                    lastError = "FUTURES_DAILY_RISK_PREFLIGHT_FAILED: " +
                        (failure.message ?: failure.javaClass.simpleName) +
                        "; new Futures entries remain blocked"
                }
            } finally {
                synchronized(dailyRiskPreflightLock) { dailyRiskPreflightRunning = false }
            }
        }.apply {
            isDaemon = true
            name = "williams-futures-daily-risk-preflight"
            start()
        }
    }

    private fun checkFuturesDailyLoss(): Boolean =
        synchronized(dailyRiskCheckLock) { checkFuturesDailyLossUnderLock() }

    private fun checkFuturesDailyLossUnderLock(): Boolean {
        val snapshotWindowStartMs = try {
            futuresMarketData.exchangeNowMs()
        } catch (failure: Exception) {
            lastError = "FUTURES_DAILY_UTC_CLOCK_UNKNOWN: " + (failure.message ?: failure.javaClass.simpleName)
            return false
        }
        val account = try {
            futuresCampaignCoordinator.accountSnapshot(requireCollateralMode = true)
        } catch (failure: Exception) {
            restAccountReady = false
            restAccountLastError = failure.message ?: failure.javaClass.simpleName
            lastError = "FUTURES_ACCOUNT_REFRESH_FAILED: " + restAccountLastError
            return false
        }
        val accountWindowEndMs = try {
            futuresMarketData.exchangeNowMs()
        } catch (failure: Exception) {
            lastError = "FUTURES_DAILY_UTC_CLOCK_UNKNOWN: " + (failure.message ?: failure.javaClass.simpleName)
            return false
        }
        if (!updateCachedFuturesAccount(account)) {
            lastError = "FUTURES_ACCOUNT_INVALID: " +
                (restAccountLastError ?: "account balance/equity fields failed validation")
            return false
        }
        val accountSnapshot = parseFuturesDailyRiskAccountB(account) ?: run {
            lastError = "FUTURES_DAILY_MODEL_B_ACCOUNT_EQUITY_INVALID"
            return false
        }
        val currentWallet = accountSnapshot.walletUsdt
        val currentEquity = accountSnapshot.equityUsdt
        val utc = Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC"))
        utc.timeInMillis = accountWindowEndMs
        utc.set(Calendar.HOUR_OF_DAY, 0)
        utc.set(Calendar.MINUTE, 0)
        utc.set(Calendar.SECOND, 0)
        utc.set(Calendar.MILLISECOND, 0)
        val utcDayStartMs = utc.timeInMillis
        if (snapshotWindowStartMs < utcDayStartMs || accountWindowEndMs < snapshotWindowStartMs) {
            lastError = "FUTURES_DAILY_BASELINE_UNKNOWN: account snapshot crossed or preceded UTC midnight; retry required"
            return false
        }
        val accountFingerprint = runCatching { futuresApiKeyFingerprint(key()) }
            .getOrNull()?.takeIf { it.isNotBlank() } ?: run {
                lastError = "FUTURES_DAILY_BASELINE_UNKNOWN: account identity fingerprint unavailable"
                return false
            }
        val snapshotKey = "futures_daily_risk_model_b_snapshot_" + utcDayStartMs
        var snapshotRaw = executionStore.readState(snapshotKey)
        var snapshot: JSONObject? = null
        if (!snapshotRaw.isNullOrBlank()) {
            if (!futuresDailyRiskModelBSnapshotEstablished(
                    snapshotRaw, accountFingerprint, utcDayStartMs
                )
            ) {
                paused = true
                prefs.edit().putBoolean("risk_daily_baseline_auto_paused", true).commit()
                lastError = "FUTURES_DAILY_BASELINE_UNKNOWN: persisted Model B baseline is invalid or belongs to another account"
                return false
            }
            snapshot = runCatching { JSONObject(snapshotRaw) }.getOrNull() ?: run {
                lastError = "FUTURES_DAILY_BASELINE_UNKNOWN: persisted Model B snapshot JSON is malformed"
                return false
            }
        }

        var snapshotWindowEndMs = accountWindowEndMs
        var currentPositions: JSONArray? = null
        if (snapshot == null) {
            currentPositions = try {
                futuresCampaignCoordinator.positionsSnapshot()
            } catch (failure: Exception) {
                paused = true
                prefs.edit().putBoolean("risk_daily_baseline_auto_paused", true).commit()
                lastError = "FUTURES_DAILY_BASELINE_UNKNOWN: position history snapshot unavailable: " +
                    (failure.message ?: failure.javaClass.simpleName)
                return false
            }
            snapshotWindowEndMs = try {
                futuresMarketData.exchangeNowMs()
            } catch (failure: Exception) {
                lastError = "FUTURES_DAILY_BASELINE_UNKNOWN: exchange clock lost during position snapshot"
                return false
            }
        }
        if (snapshotWindowEndMs < utcDayStartMs || snapshotWindowEndMs >= utcDayStartMs + 86_400_000L ||
            snapshotWindowEndMs < snapshotWindowStartMs) {
            lastError = "FUTURES_DAILY_BASELINE_UNKNOWN: invalid account/position observation window"
            return false
        }

        val incomeRows = try {
            futuresCampaignCoordinator.incomeHistory(utcDayStartMs, snapshotWindowEndMs)
        } catch (failure: Exception) {
            paused = true
            prefs.edit().putBoolean("risk_daily_baseline_auto_paused", true).commit()
            lastError = "FUTURES_DAILY_INCOME_UNKNOWN: complete UTC-day income history unavailable: " +
                (failure.message ?: failure.javaClass.simpleName)
            return false
        }
        val income = summarizeFuturesDailyIncomeModelB(
            incomeRows, utcDayStartMs, snapshotWindowStartMs, snapshotWindowEndMs
        ) ?: run {
            paused = true
            prefs.edit().putBoolean("risk_daily_baseline_auto_paused", true).commit()
            lastError = "FUTURES_DAILY_INCOME_UNKNOWN: unclassified, non-USDT, duplicate, or snapshot-overlapping income row"
            return false
        }

        if (snapshot == null) {
            val positions = currentPositions ?: run {
                lastError = "FUTURES_DAILY_BASELINE_UNKNOWN: current positions are unavailable"
                return false
            }
            val positionsBySymbol = linkedMapOf<String, JSONObject>()
            for (index in 0 until positions.length()) {
                val row = positions.optJSONObject(index) ?: run {
                    lastError = "FUTURES_DAILY_BASELINE_UNKNOWN: malformed position row"
                    return false
                }
                val symbol = row.optString("symbol").trim().uppercase(Locale.US)
                if (symbol.isBlank() || positionsBySymbol.put(symbol, row) != null) {
                    lastError = "FUTURES_DAILY_BASELINE_UNKNOWN: missing or duplicate position symbol"
                    return false
                }
            }
            val symbols = linkedSetOf(
                "BTCUSDT", "ETHUSDT", "BNBUSDT", "SOLUSDT", "XRPUSDT",
                "DOGEUSDT", "ADAUSDT", "LINKUSDT", "AVAXUSDT", "LTCUSDT",
                "SUIUSDT", "NEARUSDT", "DOTUSDT", "TRXUSDT", "BCHUSDT"
            )
            symbols.addAll(positionsBySymbol.keys)
            symbols.addAll(income.symbols)
            val tradesBySymbol = linkedMapOf<String, JSONArray>()
            val markPrices = linkedMapOf<String, BigDecimal>()
            for (symbol in symbols.sorted()) {
                val trades = try {
                    futuresCampaignCoordinator.completeUserTrades(
                        symbol, utcDayStartMs, snapshotWindowEndMs
                    )
                } catch (failure: Exception) {
                    paused = true
                    prefs.edit().putBoolean("risk_daily_baseline_auto_paused", true).commit()
                    lastError = "FUTURES_DAILY_BASELINE_UNKNOWN: complete " + symbol +
                        " fill history unavailable: " + (failure.message ?: failure.javaClass.simpleName)
                    return false
                }
                tradesBySymbol[symbol] = trades
                val currentPosition = positionsBySymbol[symbol]
                val currentQuantity = currentPosition?.optString("positionAmt")
                    ?.toBigDecimalOrNull() ?: BigDecimal.ZERO
                val currentEntry = currentPosition?.optString("entryPrice")
                    ?.toBigDecimalOrNull() ?: BigDecimal.ZERO
                val midnightPosition = reverseFuturesPositionAtMidnightB(
                    symbol = symbol,
                    currentQuantity = currentQuantity,
                    currentEntryPrice = currentEntry,
                    trades = trades,
                    utcDayStartMs = utcDayStartMs,
                    snapshotWindowStartMs = snapshotWindowStartMs,
                    snapshotWindowEndMs = snapshotWindowEndMs
                ) ?: run {
                    paused = true
                    prefs.edit().putBoolean("risk_daily_baseline_auto_paused", true).commit()
                    lastError = "FUTURES_DAILY_BASELINE_UNKNOWN: cannot reconstruct " + symbol +
                        " position immediately before UTC midnight"
                    return false
                }
                if (midnightPosition.quantity.compareTo(BigDecimal.ZERO) != 0) {
                    val mark = try {
                        futuresCampaignCoordinator.markPriceAtUtcDayStart(symbol, utcDayStartMs)
                    } catch (failure: Exception) {
                        paused = true
                        prefs.edit().putBoolean("risk_daily_baseline_auto_paused", true).commit()
                        lastError = "FUTURES_DAILY_BASELINE_UNKNOWN: exact historical Mark Price unavailable for " +
                            symbol + ": " + (failure.message ?: failure.javaClass.simpleName)
                        return false
                    }
                    markPrices[symbol] = mark
                }
            }
            val baseline = reconstructFuturesDailyRiskBaselineB(
                currentWalletUsdt = currentWallet,
                income = income,
                currentPositions = positions,
                tradesBySymbol = tradesBySymbol,
                markPrices = markPrices,
                symbols = symbols,
                utcDayStartMs = utcDayStartMs,
                snapshotWindowStartMs = snapshotWindowStartMs,
                snapshotWindowEndMs = snapshotWindowEndMs
            ) ?: run {
                paused = true
                prefs.edit().putBoolean("risk_daily_baseline_auto_paused", true).commit()
                lastError = "FUTURES_DAILY_BASELINE_UNKNOWN: complete Model B midnight equity reconstruction failed"
                return false
            }
            var tradeRows = 0
            tradesBySymbol.values.forEach { tradeRows += it.length() }
            snapshot = JSONObject()
                .put("schema_version", FUTURES_DAILY_RISK_MODEL_VERSION)
                .put("utc_day_start_ms", utcDayStartMs)
                .put("account_fingerprint", accountFingerprint)
                .put("wallet_balance_at_midnight_usdt", baseline.walletBalanceUsdt.toPlainString())
                .put("unrealized_pnl_at_midnight_usdt", baseline.unrealizedPnlUsdt.toPlainString())
                .put("equity_at_midnight_usdt", baseline.equityUsdt.toPlainString())
                .put("source", "BINANCE_INCOME_USER_TRADES_MARK_PRICE_1M")
                .put("complete", true)
                .put("observed_window_start_ms", snapshotWindowStartMs)
                .put("observed_window_end_ms", snapshotWindowEndMs)
                .put("income_rows", income.rowCount)
                .put("trade_rows", tradeRows)
                .put("positions_at_midnight", baseline.positionsAtMidnight)
            snapshotRaw = snapshot.toString()
            if (!futuresDailyRiskModelBSnapshotEstablished(
                    snapshotRaw, accountFingerprint, utcDayStartMs
                ) || !executionStore.writeState(snapshotKey, snapshotRaw!!)
            ) {
                paused = true
                prefs.edit().putBoolean("risk_daily_baseline_auto_paused", true).commit()
                lastError = "FUTURES_DAILY_BASELINE_PERSIST_FAILED: complete Model B snapshot was not durably committed"
                return false
            }
        }

        val baselineEquity = snapshot?.optString("equity_at_midnight_usdt")
            ?.toBigDecimalOrNull() ?: run {
            paused = true
            prefs.edit().putBoolean("risk_daily_baseline_auto_paused", true).commit()
            lastError = "FUTURES_DAILY_BASELINE_UNKNOWN: persisted E0 is malformed"
            return false
        }
        val calculation = calculateFuturesDailyRiskModelB(
            startEquityUsdt = baselineEquity,
            currentEquityUsdt = currentEquity,
            netExternalFlowsUsdt = income.capitalFlowUsdt
        ) ?: run {
            paused = true
            prefs.edit().putBoolean("risk_daily_baseline_auto_paused", true).commit()
            lastError = "FUTURES_DAILY_PNL_INVALID: Model B inputs are incomplete or E0 is not positive"
            return false
        }
        val exchangeNowMs = accountWindowEndMs
        val dailyHaltKey = "futures_daily_entry_halt_utc_day_start_ms"
        val lossFraction = calculation.lossPct.movePointLeft(2)
        val riskMetricsSaved = executionStore.writeDailyRiskMetrics(
            lossFraction.toPlainString(), calculation.dailyPnlUsdt.toPlainString(),
            income.capitalFlowUsdt.toPlainString()
        )
        if (!riskMetricsSaved) {
            paused = true
            prefs.edit().putBoolean("risk_daily_baseline_auto_paused", true).commit()
            lastError = "FUTURES_DAILY_PNL_PERSIST_FAILED: SQLite could not commit Model B risk metrics"
        }
        // A recovered current balance cannot disprove a prior intraday breach.
        // Preserve both legacy and Model B daily latches until the next UTC day.
        val dailyHaltSaved = !calculation.entryBlocked ||
            executionStore.writeState(dailyHaltKey, utcDayStartMs.toString())
        if (!dailyHaltSaved) {
            paused = true
            prefs.edit().putBoolean("risk_daily_baseline_auto_paused", true).commit()
            lastError = "FUTURES_DAILY_ENTRY_HALT_PERSIST_FAILED: 3% Model B limit could not be committed"
        }

        val baselineDouble = baselineEquity.toDouble()
        val breakerEquity = calculation.riskAdjustedEquityUsdt.max(BigDecimal.ZERO).toDouble()
        if (!baselineDouble.isFinite() || baselineDouble <= 0.0 || !breakerEquity.isFinite()) {
            lastError = "FUTURES_DAILY_BREAKER_EQUITY_INVALID"
            return false
        }
        if (equityCircuitBreaker.observeVerifiedModelB(
                baselineDouble, breakerEquity, calculation.emergencyBreakerTripped, exchangeNowMs
            ).tripped
        ) {
            if (!killLatched && !circuitBreakerTripInProgress) {
                circuitBreakerTripInProgress = true
                paused = true
                val killLatchPersisted = persistSafetyFlag("kill_latched", true)
                killLatched = true
                if (!killLatchPersisted) {
                    reconcileRequired = true
                    persistSafetyFlag("reconcile_required", true)
                }
                stateMachine.force(
                    TradingState.KILL_SWITCH_LATCHED,
                    "5% Futures equity circuit breaker tripped"
                )
                prefs.edit().putBoolean("auto_run", false).commit()
                lastError = "AUTOMATIC FUTURES EQUITY CIRCUIT BREAKER: daily drawdown " +
                    "%.2f%% reached; kill switch engaged".format(Locale.US, calculation.lossPct.toDouble())
                Thread {
                    try {
                        kill()
                    } finally {
                        circuitBreakerTripInProgress = false
                    }
                }.apply {
                    isDaemon = true
                    name = "williams-futures-equity-circuit-breaker"
                    start()
                }
            }
            return false
        }

        if (!riskMetricsSaved || !dailyHaltSaved) return false
        val halt = dailyEntryHalt(exchangeNowMs, true)
        if (!halt.allowNewEntries) {
            lastError = "FUTURES_DAILY_LOSS_LIMIT: 3% Model B limit reached; new entries blocked"
            if (!halt.available) lastError = halt.reason
            runCatching {
                withCampaignMutation(
                    symbol = "FUTURES_ACCOUNT",
                    purpose = "DAILY_LOSS_CANCEL_PENDING",
                    allowPaused = true,
                    allowReconcileRequired = true,
                    waitForDoorMs = 50_000L
                ) {
                    futuresCampaignCoordinator.cancelPendingEntries("DAILY_LOSS_LIMIT")
                }
            }
            return false
        }
        if (lastError?.startsWith("FUTURES_DAILY_LOSS_LIMIT:") == true) lastError = null
        val recoverablePause = prefs.getBoolean("risk_daily_baseline_auto_paused", false) ||
            lastError?.startsWith("FUTURES_DAILY_BASELINE_UNKNOWN") == true
        if (canReleaseVerifiedUtcRiskPause(
                baselineAndPnlVerified = true,
                wasRiskAutoPaused = recoverablePause,
                runtimeRunning = running,
                operatorPaused = prefs.getBoolean("operator_entries_paused", false),
                killLatched = killLatched,
                reconcileRequired = reconcileRequired,
                testnetOverrideActive = forceTestnetMode
            )
        ) {
            if (prefs.edit().putBoolean("risk_daily_baseline_auto_paused", false).commit()) {
                paused = false
                if (lastError?.startsWith("FUTURES_DAILY_BASELINE_UNKNOWN") == true) lastError = null
            }
        }
        return true
    }

    private fun dailyRiskBaselineSource(fast: Boolean = false): String = runCatching {
        if (fast && !futuresMarketData.clockSnapshot().optBoolean("fresh")) return@runCatching "UNKNOWN"
        val now = if (fast) futuresMarketData.cachedExchangeNowMs() else futuresMarketData.exchangeNowMs()
        val utc = Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC"))
        utc.timeInMillis = now
        utc.set(Calendar.HOUR_OF_DAY, 0)
        utc.set(Calendar.MINUTE, 0)
        utc.set(Calendar.SECOND, 0)
        utc.set(Calendar.MILLISECOND, 0)
        val dayStart = utc.timeInMillis
        val fingerprint = futuresApiKeyFingerprint(key())
        val snapshot = executionStore.readState("futures_daily_risk_model_b_snapshot_" + dayStart)
        if (futuresDailyRiskModelBSnapshotEstablished(snapshot, fingerprint, dayStart)) {
            JSONObject(snapshot!!).optString("source", "UNKNOWN")
        } else "UNKNOWN"
    }.getOrDefault("UNKNOWN")

    /**
     * Signed account requests are network-bound. Fast dashboard polling must not block
     * on them; refresh asynchronously and expose freshness/error diagnostics instead.
     * Entry/risk authorization still uses the coordinator's direct exchange snapshot.
     */
    private fun refreshFuturesAccountSnapshotIfNeeded(maxAgeMs: Long = 15_000L) {
        if (key().isBlank() || secret().isBlank()) return
        // DIAG20: this opportunistic UI-only signed ACCOUNT GET must not
        // race the real P0 REST/private-stream/position-management sweeps.
        // A deferred display snapshot never certifies a fresh account.
        if (!optionalFuturesDisplayReadAllowed(futuresReconciliationRunning,
                futuresStreamReconcileRunning, nativeManagementRunning)) return
        val nowMs = System.currentTimeMillis()
        val age = nowMs - futuresAccountSnapshotUpdatedAtMs
        if (futuresAccountSnapshotUpdatedAtMs > 0L && age in 0..maxAgeMs) return
        val start = synchronized(this) {
            val last = futuresAccountSnapshotLastAttemptMs
            val retryAllowed = last <= 0L || nowMs < last || nowMs - last >= maxAgeMs
            if (!futuresAccountSnapshotRefreshRunning && retryAllowed) {
                futuresAccountSnapshotRefreshRunning = true
                futuresAccountSnapshotLastAttemptMs = nowMs
                true
            } else false
        }
        if (!start) return
        val generationAtStart = runtimeGeneration
        val apiKeyAtStart = key()
        Thread {
            try {
                val account = futuresCampaignCoordinator.accountSnapshot()
                // A credentials reset/reconfiguration may race this background request.
                // Never publish a snapshot fetched under a previous credential set.
                if (generationAtStart != runtimeGeneration || apiKeyAtStart != key()) {
                    return@Thread
                }
                check(updateCachedFuturesAccount(account)) {
                    restAccountLastError ?: "Futures account payload failed validation"
                }
                futuresAccountSnapshotRefreshError = null
            } catch (failure: Exception) {
                val reason = failure.message ?: failure.javaClass.simpleName
                futuresAccountSnapshotRefreshError = reason
                restAccountReady = false
                restAccountLastError = reason
                reconcileRequired = true
                persistSafetyFlag("reconcile_required", true)
                lastError = "Futures account snapshot refresh failed; trading blocked: " + reason
                stateMachine.force(TradingState.RECONCILE_REQUIRED, lastError ?: reason)
            } finally {
                synchronized(this) { futuresAccountSnapshotRefreshRunning = false }
            }
        }.apply {
            isDaemon = true
            name = "williams-futures-account-snapshot"
            start()
        }
    }

    /**
     * The dashboard polls fast status together with tickers/scanner. Do not make every
     * UI refresh wait on a signed position REST call: serve a bounded-age snapshot and
     * refresh it on a worker. Trading/reconciliation mutations still query Binance
     * directly through the coordinator and never trust this display cache.
     */
    private fun fastFuturesPositionsSnapshot(): Triple<JSONArray, String?, Long> {
        val nowMs = System.currentTimeMillis()
        val envelope = cachedFuturesPositionEnvelope
        val cachedAt = envelope?.observedAtMs ?: 0L
        if (envelope != null && CockpitDiagnostics.fresh(cachedAt, nowMs, 15_000L)) {
            return Triple(JSONArray(envelope.positionsJson), futuresPositionSnapshotRefreshError, cachedAt)
        }

        val shouldRefresh = synchronized(this) {
            // The optional cockpit reader previously competed with signed P0
            // reconciliations and then could fail its own strict 15s freshness
            // window, leaving the phone apparently frozen. Defer and retain
            // old values with their original (STALE) timestamp, never invent
            // protected/flat state.
            val canRead = optionalFuturesDisplayReadAllowed(
                futuresReconciliationRunning, futuresStreamReconcileRunning,
                nativeManagementRunning)
            val lastAttempt = futuresPositionSnapshotLastAttemptMs
            val retryAllowed = lastAttempt <= 0L || nowMs < lastAttempt || nowMs - lastAttempt >= 15_000L
            if (canRead && !futuresPositionSnapshotRefreshRunning && retryAllowed &&
                key().isNotBlank() && secret().isNotBlank()
            ) {
                futuresPositionSnapshotRefreshRunning = true
                futuresPositionSnapshotLastAttemptMs = nowMs
                true
            } else false
        }
        if (shouldRefresh) {
            val generationAtStart = runtimeGeneration
            val apiKeyAtStart = key()
            val epochAtStart = futuresPositionSnapshotEpoch
            Thread {
                try {
                    futuresPositionSnapshot()
                    futuresPositionSnapshotRefreshError = null
                } catch (failure: Exception) {
                    if (generationAtStart != runtimeGeneration || apiKeyAtStart != key() ||
                        epochAtStart != futuresPositionSnapshotEpoch) return@Thread
                    val reason = failure.message ?: failure.javaClass.simpleName
                    futuresPositionSnapshotRefreshError = reason
                    reconcileRequired = true
                    persistSafetyFlag("reconcile_required", true)
                    lastError = "Fast-status Futures position refresh failed; trading blocked: " + reason
                    stateMachine.force(TradingState.RECONCILE_REQUIRED, lastError ?: reason)
                } finally {
                    synchronized(this) { futuresPositionSnapshotRefreshRunning = false }
                }
            }.apply {
                isDaemon = true
                name = "williams-futures-position-snapshot"
                start()
            }
        }

        // In-flight refresh is not a verified FLAT. A previously signed row
        // remains visible as LAST KNOWN, but snapshot_ok stays false.
        return lastKnownFuturesPositionsForDisplay(
            cachedFuturesPositionEnvelope?.let { it.positionsJson to it.observedAtMs },
            futuresPositionSnapshotRefreshError
        )
    }

    private fun futuresPositionSnapshot(): JSONArray =
        JSONArray(futuresPositionDisplaySnapshot().positionsJson)

    private fun futuresPositionDisplaySnapshot(): FuturesPositionDisplayEnvelope {
        val snapshotEpoch = futuresPositionSnapshotEpoch
        val generationAtStart = runtimeGeneration
        val apiKeyAtStart = key()
        val out = JSONArray()
        if (key().isBlank() || secret().isBlank()) return FuturesPositionDisplayEnvelope("[]",0L,"[]")
        val signedSnapshot = futuresCampaignCoordinator.protectionDisplaySnapshot()
        val positions = signedSnapshot.positions
        val intents = runCatching { futuresCampaignCoordinator.intentsSnapshot() }.getOrDefault(JSONArray())
        // The persisted campaign STOP is only a planned value. A refreshed
        // signed Binance protection observation is separate and authoritative
        // even when a 4.52 upgrade lost the original local campaign journal.
        val observedStops = signedSnapshot.observations
        val snapshotAt = System.currentTimeMillis()
        for (i in 0 until positions.length()) {
            val row = positions.optJSONObject(i)
                ?: throw IllegalStateException("Malformed Binance Futures position row in position snapshot")
            val symbol = row.optString("symbol").uppercase(Locale.US)
            val signedQty = row.optString("positionAmt").toDoubleOrNull()
                ?: throw IllegalStateException("Malformed Futures position amount for $symbol")
            if (signedQty == 0.0) continue
            val unmanagedPosition = symbol !in coreSymbols
            val direction = if (signedQty > 0.0) "LONG" else "SHORT"
            val intentIndex = if (unmanagedPosition) null else latestEntryIntentIndex(intents, symbol)
            val intent = intentIndex?.let { intents.optJSONObject(it) }
                ?.takeIf {
                    it.optString("direction").equals(direction, ignoreCase = true) &&
                        campaignLifecycleStatus(it) == "OPEN_PROTECTED"
                }
            val entry = row.optString("entryPrice").toDoubleOrNull() ?: 0.0
            val mark = row.optString("markPrice").toDoubleOrNull()
                ?: if (unmanagedPosition) 0.0
                else runCatching { futuresMarketData.markPrice(symbol) }.getOrDefault(0.0)
            val qty = kotlin.math.abs(signedQty)
            val pnl = row.optString("unRealizedProfit").toDoubleOrNull() ?: 0.0
            val exchangeObservation=(0 until observedStops.length()).mapNotNull {
                observedStops.optJSONObject(it)
            }.singleOrNull { proof ->
                val observedAt=proof.optLong("observed_at_ms")
                val signedProof=proof.optString("quantity").toBigDecimalOrNull()
                val signedLive=row.optString("positionAmt").toBigDecimalOrNull()
                proof.optString("symbol")==symbol && proof.optString("direction")==direction &&
                    signedProof!=null && signedLive!=null && signedProof.compareTo(signedLive)==0 &&
                    CockpitDiagnostics.fresh(observedAt,snapshotAt,CockpitDiagnostics.POSITION_TTL_MS)
            }
            val exchangeStop=exchangeObservation?.takeIf { proof ->
                proof.optString("stop_proof") in setOf("OWNED_STOP_SEEN","EXTERNAL_PROTECTED",
                    "NATIVE_REPLACEMENT_PROTECTION_SEEN")
            }
            // Do not mistake old journal stop level for an exchange-confirmed
            // working protective order. Unmanaged symbols remain observe-only.
            val stopProof=if(unmanagedPosition) "UNMANAGED_POSITION"
                else exchangeStop?.optString("stop_proof") ?: "UNVERIFIED_OR_STALE"
            val observedStopPrice=if(unmanagedPosition) exchangeObservation?.optString("observed_stop")
                else exchangeStop?.optString("stop")
            val stop=observedStopPrice?.toDoubleOrNull()
                ?.takeIf { it.isFinite() && it>0.0 } ?: JSONObject.NULL
            out.put(JSONObject()
                .put("symbol", symbol).put("direction", direction).put("side", direction)
                .put("positionAmt", signedQty).put("qty", qty).put("entry", entry).put("entryPrice", entry)
                .put("mark_price", mark).put("stop", stop)
                .put("stop_verification_status",stopProof)
                .put("stop_confirmed_at_ms",exchangeObservation?.optLong("observed_at_ms") ?: JSONObject.NULL)
                // An explicitly operator-approved stop-only supervisor is a
                // separate, limited authority from strategy campaign ownership.
                // It can trail an exchange-verified STOP without adding risk.
                .put("stop_can_be_auto_trailed",!unmanagedPosition && williamsObservedStopCanTrail(exchangeStop))
                .put("stop_management_mode",if(unmanagedPosition) "OBSERVE_ONLY"
                    else exchangeStop?.optString("management_mode") ?: "UNVERIFIED")
                .put("supervisor_state",if(unmanagedPosition)
                    FuturesProtectionSupervisorState.RECOVERY_REQUIRED.name
                    else exchangeObservation?.optString("supervisor_state")
                        ?: FuturesProtectionSupervisorState.PROTECTION_UNKNOWN.name)
                .put("unmanaged_position",unmanagedPosition)
                .put("origin",if(unmanagedPosition) "UNVERIFIED_EXTERNAL_OR_LEGACY" else JSONObject.NULL)
                .put("strategy_ownership_verified",!unmanagedPosition && (exchangeStop?.optBoolean(
                    "strategy_ownership_verified",false) ?: false))
                // An unowned / operator-supervised position has no trusted
                // initial campaign risk. Null is UNKNOWN, never 0% risk.
                .put("risk_pct", if(intent?.optBoolean("strategy_ownership_verified",false)==true)
                    intent.optDouble("risk_pct", Double.NaN).takeIf { it.isFinite() && it>0 }
                        ?: JSONObject.NULL
                    else JSONObject.NULL)
                .put("unrealized_pnl_usdt", pnl).put("margin_type", row.optString("marginType"))
                .put("leverage", row.optString("leverage")).put("exchange_confirmed", true))
        }
        check(CockpitDiagnostics.fresh(signedSnapshot.observedAtMs,System.currentTimeMillis(),
            CockpitDiagnostics.POSITION_TTL_MS)) { "Signed Futures display snapshot expired during normalization" }
        val envelope = FuturesPositionDisplayEnvelope(
            out.toString(), signedSnapshot.observedAtMs, observedStops.toString())
        synchronized(this) {
            check(generationAtStart == runtimeGeneration && apiKeyAtStart == key()) {
                "Credentials changed during signed Futures display refresh"
            }
            check(futuresPositionSnapshotEpoch == snapshotEpoch) {
                "Futures STOP changed during display refresh; newer exchange evidence is required"
            }
            if ((cachedFuturesPositionEnvelope?.observedAtMs ?: 0L) <= envelope.observedAtMs) {
                cachedFuturesPositionEnvelope = envelope
                signedStopDisplayUnverified = signedFuturesPositionStopDisplayHasUnverifiedExposure(out)
            }
            futuresPositionSnapshotRefreshError = null
        }
        return envelope
    }

    private fun sellFuturesPosition(symbolInput: String): JSONObject {
        val symbol = symbolInput.trim().uppercase(Locale.US)
        require(symbol in coreSymbols) { "Symbol is outside the approved Futures universe: " + symbol }
        val rows = futuresCampaignCoordinator.positionsSnapshot()
        val row = (0 until rows.length()).map { index ->
            rows.optJSONObject(index)
                ?: throw IllegalStateException("Malformed Binance Futures position row during manual exit")
        }.firstOrNull { candidate ->
            val amount = candidate.optString("positionAmt").toDoubleOrNull()
                ?: throw IllegalStateException("Malformed Binance Futures position amount during manual exit")
            candidate.optString("symbol") == symbol && kotlin.math.abs(amount) > 0.0
        } ?: run {
            val rec = reconcileFuturesThroughDoor(
                "MANUAL_EXIT_POSITION_NOT_FOUND_RECONCILIATION",
                allowStopped = true,
                allowKillLatched = true
            )
            return JSONObject().put("sold", false).put("symbol", symbol)
                .put("reason", "exchange_position_not_found").put("reconciliation", rec)
        }
        val signedQty = row.optString("positionAmt").toDouble()
        val direction = if (signedQty > 0.0) NativeFuturesCampaignCoordinator.Direction.LONG
            else NativeFuturesCampaignCoordinator.Direction.SHORT
        val rules = symbolFilters(symbol)
        val closeQty = fullMarketCloseQuantity(row.optString("positionAmt"), rules)
        val clientId = ("W2X_" + symbol.take(8) + "_" + System.nanoTime().toString(16).takeLast(12)).take(36)
        val result = withCampaignMutation(
            symbol = symbol,
            purpose = "MANUAL_FUTURES_EXIT",
            allowPaused = true,
            allowStopped = true,
            allowKillLatched = true,
            // Closing exposure is an explicitly requested risk-reducing mutation.
            // It must pass the Execution Door even while new entries are blocked
            // by reconciliation; the coordinator still verifies live side and size.
            allowReconcileRequired = true
        ) {
            futuresCampaignCoordinator.closePosition(
                symbol, direction, closeQty, clientId, "MANUAL_EXIT"
            )
        }
        if (!result.optBoolean("ok", false)) lastError = result.optString("blocker", result.optString("error"))
        val flatConfirmed = result.optBoolean("flat_confirmed", false)
        return JSONObject()
            // "sold" describes actual exchange exposure, not whether orphan-stop
            // cleanup finished. Keep reconciliation latched via ok=false while
            // still reporting a confirmed flat position truthfully to the UI.
            .put("sold", result.optBoolean("ok", false) || flatConfirmed)
            .put("flat_confirmed", result.optBoolean("flat_confirmed", result.optBoolean("ok", false)))
            .put("reconcile_required", !result.optBoolean("ok", false))
            .put("symbol", symbol)
            .put("direction_closed", direction.name).put("exchange", "BINANCE_USDM_FUTURES_TESTNET")
            .put("result", result)
    }

    /**
     * Fetch a campaign's account-specific Futures fills without exceeding Binance's
     * seven-day query window. Saturated 1000-row windows are bisected instead of
     * silently treating truncated history as complete.
     */
    private fun loadFuturesTradeRows(
        symbol: String,
        startTimeMs: Long,
        endTimeMs: Long,
        depth: Int = 0
    ): List<JSONObject>? {
        if (startTimeMs < 0L || endTimeMs < startTimeMs || depth > 40) return null
        val maxWindowMs = 7L * 24L * 60L * 60L * 1000L
        if (endTimeMs - startTimeMs > maxWindowMs) {
            val splitEnd = startTimeMs + maxWindowMs
            val left = loadFuturesTradeRows(symbol, startTimeMs, splitEnd, depth + 1) ?: return null
            val right = loadFuturesTradeRows(symbol, splitEnd + 1L, endTimeMs, depth + 1) ?: return null
            return left + right
        }
        val rows = runCatching {
            futuresCampaignCoordinator.userTrades(symbol, startTimeMs, endTimeMs, 1000)
        }.getOrNull() ?: return null
        if (rows.length() < 1000) {
            return (0 until rows.length()).map { i -> rows.optJSONObject(i) ?: return null }
        }
        // A full page may be truncated. Split by inclusive timestamps and verify each
        // child window, rather than publishing potentially partial trade statistics.
        if (startTimeMs >= endTimeMs) return null
        val midpoint = startTimeMs + (endTimeMs - startTimeMs) / 2L
        val left = loadFuturesTradeRows(symbol, startTimeMs, midpoint, depth + 1) ?: return null
        val right = loadFuturesTradeRows(symbol, midpoint + 1L, endTimeMs, depth + 1) ?: return null
        return left + right
    }

    /**
     * Native Futures campaigns are not legacy TradeJournal entries. On every confirmed
     * reconciliation, backfill closed campaigns from Binance userTrades and write an
     * idempotent journal record. Incomplete exchange history/fee conversion stays
     * explicitly marked and never enters aggregate net-PnL statistics as if exact.
     */
    private fun journalClosedNativeFuturesTrades() {
        val nowMs = System.currentTimeMillis()
        val intents = futuresCampaignCoordinator.intentsSnapshot()
        for (i in 0 until intents.length()) {
            val intent = intents.optJSONObject(i) ?: continue
            if (intent.optString("intent_role", "ENTRY") != "ENTRY") continue
            if (campaignLifecycleStatus(intent) != "CLOSED_OR_STOPPED") continue
            val clientId = intent.optString("client_id")
            if (clientId.isBlank()) continue
            val journalStatus = intent.optString("trade_journal_status")
            if (journalStatus == "RECORDED" || journalStatus == "NO_FILLED_TRADES") continue
            val lastAttempt = intent.optLong("trade_journal_updated_at_ms", 0L)
            if (journalStatus == "RETRY" && lastAttempt > 0L &&
                nowMs >= lastAttempt && nowMs - lastAttempt < 60_000L
            ) continue

            val fillObservedAt = maxOf(
                intent.optLong("position_open_observed_at_ms", 0L),
                intent.optLong("fill_observed_at_ms", 0L)
            )
            val hasObservedPosition = intent.optDouble("actual_entry_price", 0.0) > 0.0
            val exchangeEntryStatus = exchangeOrderStatus(intent).uppercase(Locale.US)
            val definitivelyUnfilledTerminal = exchangeEntryStatus in setOf(
                "CANCELED", "CANCELLED", "EXPIRED", "EXPIRED_IN_MATCH", "REJECTED"
            )
            if (fillObservedAt <= 0L && !hasObservedPosition && definitivelyUnfilledTerminal) {
                // Only a clearly terminal, never-filled order is skipped. Older durable
                // campaigns with no fill timestamp are still reconstructed from exchange
                // history rather than being incorrectly discarded.
                futuresCampaignCoordinator.markTradeJournalStatus(
                    clientId, "NO_FILLED_TRADES", "Exchange entry was terminal without an observed fill"
                )
                continue
            }
            val startTime = intent.optLong("created_at_ms", 0L).takeIf { it > 0L }
                ?: fillObservedAt
            if (startTime <= 0L) {
                futuresCampaignCoordinator.markTradeJournalStatus(
                    clientId, "RETRY", "Campaign has no trustworthy order/fill start timestamp"
                )
                continue
            }
            val closedAt = maxOf(
                intent.optLong("closed_observed_at_ms", 0L),
                intent.optLong("confirmed_flat_at_ms", 0L)
            )
            if (closedAt < startTime || closedAt <= 0L) {
                futuresCampaignCoordinator.markTradeJournalStatus(
                    clientId, "RETRY", "Closed campaign is missing a valid timestamp range"
                )
                continue
            }
            val symbol = intent.optString("symbol").uppercase(Locale.US)
            val direction = intent.optString("direction").uppercase(Locale.US)
            if (symbol !in coreSymbols || direction !in setOf("LONG", "SHORT")) {
                futuresCampaignCoordinator.markTradeJournalStatus(
                    clientId, "RETRY", "Persisted campaign symbol/direction is invalid"
                )
                continue
            }
            try {
                val fills = loadFuturesTradeRows(symbol, startTime, closedAt)
                if (fills == null) {
                    futuresCampaignCoordinator.markTradeJournalStatus(
                        clientId, "RETRY", "Binance userTrades history was unavailable or remained saturated"
                    )
                    continue
                }
                val fillArray = JSONArray().apply { fills.forEach { put(it) } }
                val riskBudget = intent.optDouble("risk_estimated_all_in_loss_usdt", Double.NaN)
                val summaryRiskBudget = intent.optDouble("risk_budget_usdt", Double.NaN)
                // Include scale-in quantity conservatively against the original structural
                // stop. A trailing stop must not shrink the campaign's recorded initial risk.
                val initialStop = intent.optString("initial_protective_stop")
                    .toDoubleOrNull()
                    ?: intent.optString("protective_stop").toDoubleOrNull()
                val summaryProbe = summarizeFuturesCampaignTrades(
                    symbol, direction, startTime, closedAt, fillArray,
                    initialRiskUsdt = listOf(riskBudget, summaryRiskBudget, 1.0)
                        .first { it.isFinite() && it > 0.0 }
                )
                if (summaryProbe == null) {
                    futuresCampaignCoordinator.markTradeJournalStatus(
                        clientId, "RETRY",
                        "Exchange fills did not prove matching opening/closing quantities and realized PnL"
                    )
                    continue
                }
                val reconstructedStructuralRisk = initialStop?.takeIf {
                    hasValidStructuralStop(direction, summaryProbe.entryPrice.toString(), it.toString())
                }?.let {
                    kotlin.math.abs(summaryProbe.entryPrice - it) * summaryProbe.quantity +
                        summaryProbe.notionalUsdt * (2.0 * feeBufferPerSidePct + maxSlippagePct)
                }?.takeIf { it.isFinite() && it > 0.0 } ?: 0.0
                val initialRisk = maxOf(
                    riskBudget.takeIf { it.isFinite() && it > 0.0 } ?: 0.0,
                    summaryRiskBudget.takeIf { it.isFinite() && it > 0.0 } ?: 0.0,
                    reconstructedStructuralRisk
                )
                if (!initialRisk.isFinite() || initialRisk <= 0.0) {
                    futuresCampaignCoordinator.markTradeJournalStatus(
                        clientId, "RETRY", "Initial campaign risk could not be reconstructed"
                    )
                    continue
                }
                val summary = summarizeFuturesCampaignTrades(
                    symbol, direction, startTime, closedAt, fillArray, initialRisk
                )
                if (summary == null) {
                    futuresCampaignCoordinator.markTradeJournalStatus(
                        clientId, "RETRY", "Exchange trade statistics failed risk-qualified revalidation"
                    )
                    continue
                }
                val trigger = intent.optString("entry_price").toDoubleOrNull()
                    ?.takeIf { it.isFinite() && it > 0.0 } ?: summary.entryPrice
                val entrySlippagePct = if (direction == "LONG") {
                    (summary.entryPrice - trigger) / trigger
                } else {
                    (trigger - summary.entryPrice) / trigger
                }
                // An exit order on the SAME symbol is not necessarily this
                // campaign's exit: an old closed owner may overlap with a new
                // independent owner. Match the exact entry-client ID and full
                // closing (not a partial Course trim) before using its reason.
                val exitIntent = (0 until intents.length()).mapNotNull { j -> intents.optJSONObject(j) }
                    .lastOrNull {
                        it.optString("intent_role") == "EXIT" &&
                            it.optString("symbol").equals(symbol, true) &&
                            it.optString("entry_client_id") == clientId &&
                            !it.optBoolean("partial_reduction", false) &&
                            it.optString("exchange_status").equals("EXIT_CONFIRMED", true) &&
                            it.optLong("created_at_ms", 0L) in startTime..closedAt
                    }
                // This is strictly an explanatory, read-only audit of a
                // confirmed-flat historical campaign. Missing ALGO_UPDATE,
                // missing child order IDs, or multi-order exits stay UNKNOWN;
                // do not infer STOP_FILLED merely from time/price proximity.
                val stopAttribution = runCatching {
                    val privateEvents = auditStore.recentPrivateAlgoExitEvents(symbol, closedAt)
                        ?: JSONArray()
                    verifiedNativeStopExitAttribution(
                        intent, fillArray, privateEvents, startTime, closedAt)
                }.getOrElse { error ->
                    JSONObject().put("schema", "WILLIAMS_SIGNED_EXIT_ATTRIBUTION_V1")
                        .put("status", "NOT_VERIFIED")
                        .put("reason", "PRIVATE_STOP_PROOF_UNAVAILABLE:" + error.javaClass.simpleName)
                        .put("can_place_orders", false)
                }
                val reason = exitIntent?.optString("reason")?.takeIf { it.isNotBlank() }
                    ?: intent.optString("close_reason").takeIf { it.isNotBlank() }
                    ?: if(stopAttribution.optString("status") == "VERIFIED_OWNED_PROTECTIVE_STOP_FILLED")
                        "VERIFIED_PROTECTIVE_STOP_FILLED" else "EXCHANGE_RECONCILED_CLOSE"
                TradeJournal.recordExchangeCompleted(
                    prefs = prefs,
                    id = "FUTURES:" + clientId,
                    symbol = symbol,
                    direction = direction,
                    entryPrice = summary.entryPrice,
                    exitPrice = summary.exitPrice,
                    qty = summary.quantity,
                    grossPnlUsdt = summary.grossPnlUsdt,
                    feeUsdt = summary.feeUsdt,
                    feeKnown = summary.feeKnown,
                    initialRiskUsdt = initialRisk,
                    openedAtMs = summary.openedAtMs,
                    closedAtMs = summary.closedAtMs,
                    reason = reason,
                    entrySnapshot = JSONObject(intent.toString()),
                    entrySlippagePct = entrySlippagePct,
                    fillCount = summary.fillCount,
                    exitAttribution = stopAttribution
                )
                futuresCampaignCoordinator.recordVerifiedCampaignResult(clientId,summary.netPnlUsdt,summary.feeKnown,summary.fillCount)
                futuresCampaignCoordinator.markTradeJournalStatus(
                    clientId, "RECORDED",
                    "source=Binance userTrades; fills=${summary.fillCount}; fees_known=${summary.feeKnown}"
                )
            } catch (failure: Exception) {
                futuresCampaignCoordinator.markTradeJournalStatus(
                    clientId, "RETRY",
                    failure.message ?: failure.javaClass.simpleName
                )
            }
        }
    }

    private fun manageNativeFuturesPositions(): Boolean {
        val nowMs = System.currentTimeMillis()
        val priorState = futuresCampaignCoordinator.state
        val minimumReconcileIntervalMs = when (priorState) {
            NativeFuturesCampaignCoordinator.State.READY -> 10_000L
            NativeFuturesCampaignCoordinator.State.OPEN_PROTECTED -> 3_000L
            NativeFuturesCampaignCoordinator.State.ENTRY_PENDING -> 2_500L
            NativeFuturesCampaignCoordinator.State.EXIT_PENDING -> 1_500L
            NativeFuturesCampaignCoordinator.State.POSITION_UNPROTECTED,
            NativeFuturesCampaignCoordinator.State.RECONCILE_REQUIRED,
            NativeFuturesCampaignCoordinator.State.UNINITIALIZED -> 0L
        }
        val lastSuccessfulReconcile = lastRestReconcileMs
        val privateStreamSynchronized = userStreamConnected && !userStreamSyncRequired
        if (!reconcileRequired && privateStreamSynchronized &&
            shouldDeferNativeFuturesPeriodicReconciliation(
                priorState, lastSuccessfulReconcile,
                lastSuccessfulReconciliationCompletedAtMs, nowMs,
                minimumReconcileIntervalMs
            )
        ) {
            // PRIVATE_WS_FILL_URGENT and other WS updates set syncRequired, bypassing
            // this fallback. A slow protected-state reconciliation no longer
            // immediately self-repeats solely because its first GET was >3s ago.
            // Signed risk-admission freshness still starts at the first GET.
            nativeManagementPostReconcile=true
            runCatching { journalClosedNativeFuturesTrades() }
            return true
        }
        val lastAttempt = lastNativeManagementAttemptMs
        if (lastAttempt > 0L && nowMs >= lastAttempt && nowMs - lastAttempt < 2_000L) {
            // Bound retries after transient exchange/door failures without pretending
            // the failure was cleared. A reconciliation latch still blocks all entries.
            return !reconcileRequired
        }
        lastNativeManagementAttemptMs = nowMs

        val reconciliation = reconcileFuturesThroughDoor(
            "POSITION_MANAGEMENT_RECONCILIATION",
            allowStopped = true,
            allowKillLatched = true
        )
        if (reconciliation.optBoolean("deferred_to_active_reconciliation", false)) {
            // Coalesced behind an authoritative in-flight signed reconciliation:
            // do NOT create a false 50-second lock timeout or latch. The owner
            // still fences all new entries until its exchange proof is complete.
            return true
        }
        if (!reconciliation.optBoolean("ok", false)) {
            scannerError = reconciliation.optString("blocker", "Futures reconciliation failed")
            // Fence all new entries BEFORE deciding whether a zero-fill pending
            // order can be canceled to restore the exact 0.60% portfolio ceiling.
            reconcileRequired = true
            persistSafetyFlag("reconcile_required", true)
            stateMachine.force(TradingState.RECONCILE_REQUIRED, scannerError ?: "Futures reconciliation failed")
            nativeManagementPostReconcile=true
            val riskManagementNowMs = System.currentTimeMillis()
            val riskManagementLastMs = lastProtectedRiskCapManagementAtMs
            if (reconciliation.optBoolean("protected_over_cap_management_allowed", false) &&
                (riskManagementLastMs <= 0L || riskManagementNowMs - riskManagementLastMs >= 30_000L)
            ) {
                // Limit repeated signed Futures requests while a hard risk cap
                // is exceeded; preserve 24/7 exits and confirmed stop protection.
                lastProtectedRiskCapManagementAtMs = riskManagementNowMs
                // A failed risk-cap reconciliation is NOT a trading authorization.
                // Retain the durable latch and permit only confirmed risk-reducing
                // exits / stop improvements. New entries and add-ons remain forbidden.
                val riskManagement = runCatching {
                    manageVerifiedNativePositions(
                        futuresCampaignCoordinator.positionsSnapshot(),
                        futuresCampaignCoordinator.intentsSnapshot(),
                        riskOnly = true
                    )
                }
                riskManagement.onFailure { failure ->
                    lastError = "PROTECTED_RISK_CAP_MANAGEMENT_FAILED: " +
                        (failure.message ?: failure.javaClass.simpleName)
                    runCatching { auditStore.recordCockpitEvent(
                        "RISK_CAP_MANAGEMENT", state = "BLOCKED",
                        detail = lastError.orEmpty()
                    ) }
                }
            }
            // An unrelated orphan/manual algo must not freeze stop tightening
            // of a DIFFERENT fully identified live TC2 campaign. Coordinator
            // grants a 30-second, per-symbol, non-exposure risk-only scope,
            // verified by BOTH durable fill ownership and live protective stop.
            val isolated=reconciliation.optJSONArray("verified_external_stop_management_symbols")
                ?: JSONArray()
            if(isolated.length()>0) {
                val now=System.currentTimeMillis()
                if(lastExternalStopManagementAtMs<=0L ||
                    now-lastExternalStopManagementAtMs>=10_000L) {
                    lastExternalStopManagementAtMs=now
                    val authorized=(0 until isolated.length()).map {
                        isolated.optString(it)
                    }.filter { it.isNotBlank() }.toSet()
                    runCatching {
                        manageVerifiedNativePositions(
                            futuresCampaignCoordinator.positionsSnapshot(),
                            futuresCampaignCoordinator.intentsSnapshot(),
                            riskOnly=true,eligibleSymbols=authorized
                        )
                    }.onFailure { error ->
                        runCatching { auditStore.recordCockpitEvent(
                            "EXTERNAL_ORDER_ISOLATED_TRAIL",state="BLOCKED",
                            detail=error.message ?: error.javaClass.simpleName
                        ) }
                        lastError="OWNED_STOP_TRAILING_UNAVAILABLE: "+
                            (error.message ?: error.javaClass.simpleName)
                    }
                }
            }
            if (scannerError?.startsWith("ACTUAL_FUTURES_RISK_EXCEEDS_PORTFOLIO_CAP:")==true) {
                val candidate=runCatching {
                    proposePendingRiskRemediation(
                        scannerError.orEmpty(),
                        futuresCampaignCoordinator.positionsSnapshot(),
                        futuresCampaignCoordinator.riskRemediationSnapshot(),
                        reconciliation.optString("continuous_risk_equity_usdt").toBigDecimalOrNull()?.takeIf {
                            val observed = reconciliation.optLong("continuous_risk_observed_at_ms", 0L)
                            val now = System.currentTimeMillis()
                            reconciliation.optBoolean("exchange_snapshot_complete") && observed > 0L &&
                                now >= observed && now - observed <= 30_000L
                        }
                    )
                }.getOrNull()
                if(candidate!=null) {
                    val cancel=runCatching {
                        withCampaignMutation(
                            symbol=candidate.symbol,
                            purpose="ACTUAL_RISK_OVER_CAP_CANCEL_UNFILLED_PENDING",
                            allowPaused=true, allowStopped=true, allowKillLatched=true,
                            allowReconcileRequired=true
                        ) {
                            // The coordinator verifies the exact exchange order status,
                            // refreshes positions after cancellation and persists the
                            // terminal status. UNKNOWN or partial fills stay latched.
                            futuresCampaignCoordinator.cancelPendingEntries(
                                "ACTUAL_RISK_PORTFOLIO_CAP_RECOVERY",candidate.symbol)
                        }
                    }.getOrNull()
                    if(cancel?.optBoolean("ok")==true &&
                        !cancel.optBoolean("positions_require_reconciliation",true)) {
                        runCatching { auditStore.recordCockpitEvent("RISK_REMEDIATION",
                            candidate.symbol,state="PENDING_CANCEL_CONFIRMED",
                            detail="actual open risk=${candidate.measuredOpenRiskPct}; " +
                                "risk including pending=${candidate.totalWithPendingRiskPct}; " +
                                "Binance reconciliation still required; no new order") }
                    } else {
                        lastError="RISK_REMEDIATION_UNRESOLVED: pending entry cancellation " +
                            "not exchange-confirmed; do not bypass reconciliation"
                    }
                    // Even successful cancellation MUST NOT enable new entries
                    // until the next authoritative full Binance reconciliation.
                }
            }
            return false
        }
        // Never reopen entries if SQLite cannot confirm that the reconciliation
        // latch was cleared. Persist first, then update the in-memory authority.
        if (!persistSafetyFlag("reconcile_required", false)) {
            reconcileRequired = true
            val blocker = "SQLite could not persist cleared Futures reconciliation state"
            lastError = blocker
            scannerError = blocker
            stateMachine.force(TradingState.RECONCILE_REQUIRED, blocker)
            return false
        }
        reconcileRequired = false
        if (killLatched) {
            stateMachine.force(TradingState.KILL_SWITCH_LATCHED, "Kill switch remains latched; managing exposure without new entries")
        } else {
            when (futuresCampaignCoordinator.state) {
                NativeFuturesCampaignCoordinator.State.OPEN_PROTECTED ->
                    stateMachine.force(TradingState.PROTECTED, "Exchange confirms Futures position protected")
                NativeFuturesCampaignCoordinator.State.ENTRY_PENDING ->
                    stateMachine.force(TradingState.ENTRY_PENDING, "Futures entry intent pending exchange fill")
                NativeFuturesCampaignCoordinator.State.READY ->
                    stateMachine.force(TradingState.READY_FLAT, "Futures account reconciled and flat")
                NativeFuturesCampaignCoordinator.State.POSITION_UNPROTECTED,
                NativeFuturesCampaignCoordinator.State.RECONCILE_REQUIRED -> {
                    reconcileRequired = true
                    persistSafetyFlag("reconcile_required", true)
                    stateMachine.force(TradingState.RECONCILE_REQUIRED, futuresCampaignCoordinator.lastBlocker ?: "Futures protection missing")
                    return false
                }
                NativeFuturesCampaignCoordinator.State.EXIT_PENDING,
                NativeFuturesCampaignCoordinator.State.UNINITIALIZED -> {
                    reconcileRequired = true
                    persistSafetyFlag("reconcile_required", true)
                    stateMachine.force(TradingState.RECONCILE_REQUIRED, "Futures coordinator not in a tradable reconciled state")
                    return false
                }
            }
        }
        nativeManagementPostReconcile=true
        runCatching { journalClosedNativeFuturesTrades() }
            .onFailure { lastError = "Futures trade audit backfill failed: " + (it.message ?: it.javaClass.simpleName) }
        val positions = futuresCampaignCoordinator.positionsSnapshot()
        val intents = futuresCampaignCoordinator.intentsSnapshot()
        // Source-specific expiry remains for observer families. TC2 pending
        // entries are governed by the causal trigger/invalidation lifecycle.
        // A correction additionally needs its original parent to remain valid before fill.
        for (i in 0 until intents.length()) {
            val pending=intents.optJSONObject(i) ?: continue
            if (pending.optString("intent_role","ENTRY") !in setOf("ENTRY","ADD_ON") || campaignLifecycleStatus(pending)!="ENTRY_PENDING") continue
            val symbol=pending.optString("symbol")
            val signalAt=pending.optLong("signal_bar_time_ms",0L)
            val profile=pending.optString("strategy_profile",williamsTc2Profile)
            val ageTtlDisabled=williamsSignalAgeTtlDisabled(pending.optString("signal_type"),profile)
            val expires=if(ageTtlDisabled) 0L else pending.optLong("signal_expires_at_ms",
                if(signalAt>0) signalAt+18_000_000L else 0L)
            val expired=expires>0 && futuresMarketData.exchangeNowMs()>=expires
            var invalidCorrection=false
            var invalidEdition=williamsNewExposureBlocker(profile)!=null
            // Re-anchor a still-unfilled conditional TC2 entry only after a newer
            // eligible WM3 was confirmed on closed H1 bars. Never reprice an order
            // directly on Binance; cancel its exact client id first.
            val exchangeRowsValid = (0 until positions.length()).all { index ->
                val row=positions.optJSONObject(index) ?: return@all false
                val qty=row.optString("positionAmt").toDoubleOrNull()
                qty!=null && qty.isFinite() && (row.optString("symbol")!=symbol || qty==0.0)
            }
            if (expiredTriggeringEntryNeedsExchangeCancel(
                    expired=expired,
                    orderStatus=exchangeOrderStatus(pending),
                    accountPositionKnownFlat=exchangeRowsValid,
                    explicitOperatorOrder=pending.optString("signal_type")=="OPERATOR_FORCED_DIRECTION"
                )) {
                // Earlier book/M15 branches did 'continue' on TRIGGERING,
                // leaving day-old expired orders blocking every new entry.
                // This is an informed exchange cancellation attempt, never a
                // local pretend reset of entry/fill or of the UTC risk baseline.
                val result=withCampaignMutation(
                    symbol,"EXPIRED_H1_TRIGGERING_CANCEL_RECONCILE",
                    allowPaused=true
                ) {
                    try {
                        futuresCampaignCoordinator.cancelPendingEntries(
                            "H1_SIGNAL_EXPIRED",symbol)
                    } finally {
                        reconcileRequired=true
                        check(persistSafetyFlag("reconcile_required",true)) {
                            "EXPIRED_H1_TRIGGERING_CANCEL_RECONCILIATION_FENCE_FAILED"
                        }
                    }
                }
                if (!result.optBoolean("ok",false))
                    lastError="EXPIRED_H1_TRIGGERING_CANCEL_NOT_CONFIRMED: "+
                        symbol+": "+result.optString("blocker")
                return false // Force fresh exchange position/fill/stop reconciliation.
            }
            if(pending.optString("intent_role","ENTRY")=="ENTRY" && exchangeRowsValid &&
                pending.optString("client_id").startsWith("W2E_") && pending.optString("signal_type")!="OPERATOR_FORCED_DIRECTION") {
                if(exchangeOrderStatus(pending) in setOf("TRIGGERING","TRIGGERED")) continue
                if(manageM15PendingEntry(pending)) return false
                continue // H1-only re-anchoring must never replace a junior-confirmed order.
            }
            // A book-H1 conditional entry is rechecked while waiting, because
            // Binance executes conditional stops asynchronously. In particular,
            // the WM3 fractal must still break on the correct side of Teeth.
            val bookAddition=pending.optString("intent_role")=="ADD_ON" &&
                williamsVerifiedNewRiskSource(profile) && pending.optString("entry_client_id").isNotBlank() &&
                pending.optString("client_id").startsWith("W2A_")
            if(((pending.optString("intent_role","ENTRY")=="ENTRY" && exchangeRowsValid &&
                    pending.optString("client_id").startsWith("W2H_")) || bookAddition) && !invalidEdition &&
                pending.optString("signal_type")!="OPERATOR_FORCED_DIRECTION") {
                if(exchangeOrderStatus(pending) in setOf("TRIGGERING","TRIGGERED")) continue
                val bookInvalidation=runCatching {
                    val now=futuresMarketData.exchangeNowMs()
                    val tick=symbolFilters(symbol).tick
                    val setup=runCatching { JSONObject(pending.optString("setup_context")) }.getOrDefault(JSONObject())
                    val parentId=pending.optString("signal_id")
                    val price=pending.optString("entry_price").toDoubleOrNull() ?: Double.NaN
                    val stop=pending.optString("protective_stop").toDoubleOrNull() ?: Double.NaN
                    val proofError=williamsBookH1ProofBlocker(setup.toString(),
                        pending.optString("direction"),parentId,pending.optString("signal_type"),
                        pending.optString("strategy_profile",williamsTc2Profile),price,stop,now,
                        pending.optString("entry_client_id"),pending.optString("reentry_owner_id"),
                        pending.optString("execution_semantics","STOP_ENTRY"),pending.optDouble("reference_close",0.0),
                        allowLegacyTc2PendingAgeProof=true)
                    if(proofError!=null) proofError
                    else {
                        val h1=fetchCandles(symbol,"1h",220)
                        if(profile==williamsTc2Profile) {
                            // A missing emission is not proof that a signed
                            // resting order lost its structural basis. Use
                            // the original immutable levels and causal H1 path.
                            val closed=h1.filter { it.t>0 && it.t+WILLIAMS_H1_MS<=now }
                            val waveBars=closed.map { WilliamsWaveBar(it.t,it.o,it.h,it.l,it.c,it.v) }
                            val direction=pending.optString("direction")
                            val event=pendingTc2LevelEvent(direction,signalAt,price,stop,
                                futuresMarketData.price(symbol),waveBars,now,
                                if(pending.optString("intent_role","ENTRY")=="ENTRY" && exchangeRowsValid)
                                    pending.optString("signal_type") else "")
                            if(event.state=="WAITING" && !canonicalAlligatorWarmupReady(closed.size)) null
                            else {
                                val teeth=if(event.state=="WAITING") williamsBookH1ActivationTeeth(waveBars,now) else Double.NaN
                                pendingTc2CancelReason(event,pending.optString("signal_type"),direction,price,teeth)
                            }
                        } else {
                        val valid=h1ContextCampaignSignals(symbol,h1,tick).any {
                            it.signalId==parentId && it.type==pending.optString("signal_type") &&
                            it.strategyProfile==profile && williamsBookSignalRoleAllowed(profile,it.type,it.role,
                                pending.optString("entry_client_id"),pending.optString("reentry_owner_id"))
                        }
                        if(!valid) h1ParentRejectionReason(symbol,parentId,"H1_BOOK_PARENT_INVALIDATED")
                        else {
                            val closed=h1.filter { it.t>0 && it.t+WILLIAMS_H1_MS<=now }
                            val waveBars=closed.map { WilliamsWaveBar(it.t,it.o,it.h,it.l,it.c,it.v) }
                            // Wave hypotheses cannot invalidate a resting book order.
                            // The separately verified source parent and current Teeth remain mandatory.
                            val teeth=williamsBookH1ActivationTeeth(waveBars,now)
                            williamsBookFractalTeethBlocker(pending.optString("signal_type"),
                                pending.optString("direction"),price,teeth,tick)
                        }
                        }
                    }
                }.getOrElse { failure ->
                    lastError="H1_BOOK_PENDING_REVALIDATION_UNAVAILABLE: "+symbol+": "+(failure.message ?: failure.javaClass.simpleName)
                    null // Never cancel an order on an uncertain network/market snapshot.
                }
                if(bookInvalidation!=null) {
                    val result=withCampaignMutation(symbol,"H1_BOOK_PENDING_INVALIDATED_CANCEL",allowPaused=true) {
                        try { futuresCampaignCoordinator.cancelPendingEntries(bookInvalidation,symbol) }
                        finally {
                            reconcileRequired=true
                            check(persistSafetyFlag("reconcile_required",true)) {
                                "H1_BOOK_CANCEL_RECONCILIATION_FENCE_FAILED"
                            }
                        }
                    }
                    if(!result.optBoolean("ok",false))
                        lastError="H1_BOOK_PENDING_CANCEL_UNRESOLVED: "+symbol+": "+result.optString("blocker")
                    return false // Reconcile fills and position ownership before further entry.
                }
            }
            if (profile==williamsTc2Profile && pending.optString("intent_role","ENTRY")=="ENTRY" &&
                exchangeRowsValid) {
                // If H1 refresh fails, do not interrupt the protective-stop
                // management of other already-open Futures positions.
                val next=runCatching {
                    val now=futuresMarketData.exchangeNowMs()
                    val tick=symbolFilters(symbol).tick
                    val bars=fetchCandles(symbol,"1h",220)
                        .filter { it.t>0L && it.t+3_600_000L<=now }
                    if(!canonicalAlligatorWarmupReady(bars.size)) {
                        runCatching { auditStore.recordCockpitEvent("FRACTAL_REANCHOR",symbol,
                            state="WARMUP_INSUFFICIENT_RETAINED",
                            detail="closed_h1_bars=${bars.size}; required=$WILLIAMS_ALLIGATOR_WARMUP_BARS") }
                        return@runCatching null
                    }
                    val newFractals=editionCampaignSignals(symbol,bars,"1h",tick,williamsTc2Profile)
                    val proposal=confirmedBetterFractal(pending,JSONArray().apply {
                        newFractals.forEach { signal ->
                            put(JSONObject().put("signal_id",signal.signalId).put("type",signal.type)
                                .put("role",signal.role).put("strategy_profile",signal.strategyProfile)
                                .put("execution_semantics",signal.executionSemantics)
                                .put("signal_bar_time_ms",signal.signalBarTimeMs)
                                .put("formation_at_ms",signal.formationAtMs)
                                .put("trigger_price",signal.triggerPrice)
                                .put("protective_price",signal.protectivePrice))
                        }
                    },futuresMarketData.price(symbol),tick,now)
                    if(proposal==null) null else {
                        val closed=bars.map { WilliamsWaveBar(it.t,it.o,it.h,it.l,it.c,it.v) }
                        val raw=futuresMarketData.klines(symbol,"1h",2)
                        val recent=(0 until raw.length()).map { idx ->
                            val row=raw.getJSONArray(idx)
                            WilliamsWaveBar(row.getLong(0),row.getDouble(1),row.getDouble(2),
                                row.getDouble(3),row.getDouble(4),row.getDouble(5))
                        }
                        val preflightNow=futuresMarketData.exchangeNowMs()
                        val contract=futuresMarketData.price(symbol)
                        val blocker=tc2ReanchorMarketBlocker(pending,proposal,contract,closed,recent,tick,preflightNow)
                        if(blocker!=null || paused || killLatched || forceTestnetMode ||
                            !entryTimePolicy.allows(preflightNow) ||
                            williamsH1ParentAlreadyFilled(intents,proposal.optString("signal_id"),
                                proposal.optString("type"),proposal.optLong("signal_bar_time_ms"))) {
                            runCatching { auditStore.recordCockpitEvent("FRACTAL_REANCHOR",symbol,
                                pending.optString("direction"),"PRE_CANCEL_REJECTED_OLD_RETAINED",
                                blocker ?: "ENTRY_POLICY_OR_OWNERSHIP_NOT_READY") }
                            null
                        } else {
                            // Preview the same scanner risk/quantity contract with
                            // the old reservation removed only hypothetically.
                            // The real reservation remains until terminal cancel.
                            val rules=symbolFilters(symbol)
                            val account=parseFuturesAccountSnapshot(futuresCampaignCoordinator.accountSnapshot())
                            val otherRisk=(0 until intents.length()).mapNotNull { intents.optJSONObject(it) }
                                .filter { it.optString("client_id")!=pending.optString("client_id") &&
                                    it.optString("intent_role","ENTRY")=="ENTRY" && isEntryCampaignReserved(it,intents) }
                                .sumOf { conservativeRiskReservation(futuresCampaignReservedRisk(it,intents),maxTotalRiskPct) }
                            val initialCap=williamsTc2InitialUnitRisk(campaignInitialRiskPct,campaignRiskLimitPct,maxRiskPerTradePct)
                            val riskPct=min(initialCap,min(maxRiskPerTradePct,maxTotalRiskPct-otherRisk))
                            val long=pending.optString("direction")=="LONG"
                            val trigger=if(long) normalizeTriggerPrice(proposal.optDouble("trigger_price"),rules.tick)
                                else normalizePrice(proposal.optDouble("trigger_price"),rules.tick)
                            val stop=if(long) normalizePrice(proposal.optDouble("protective_price"),rules.tick)
                                else normalizeTriggerPrice(proposal.optDouble("protective_price"),rules.tick)
                            val lev=futuresLeverageSettings.forSymbol(symbol)
                            val effectiveLoss=abs(trigger-stop)/trigger+2.0*feeBufferPerSidePct+maxSlippagePct
                            val step=ExecutionMath.commonQuantityStep(rules.step,rules.marketStep)
                            val marketLotEnabled=rules.marketStep.isFinite() && rules.marketStep>0.0
                            val qtyMin=if(marketLotEnabled) max(rules.minQty,rules.marketMinQty) else rules.minQty
                            val qtyMax=if(marketLotEnabled) min(rules.maxQty,rules.marketMaxQty) else rules.maxQty
                            val notional=if(account!=null && riskPct>0 && effectiveLoss.isFinite() && effectiveLoss>0)
                                min(account.equityUsdt*0.25,min(account.availableUsdt*lev*0.95,
                                    account.equityUsdt*riskPct/effectiveLoss)) else 0.0
                            val qty=if(notional>0 && trigger>0 && step>0) floorStep(notional/trigger,step) else 0.0
                            val sizeOk=account!=null && qty.isFinite() && qty>=qtyMin && qty<=qtyMax &&
                                qty>0 && qty*trigger>=rules.minNotional && qty*trigger<=rules.maxNotional &&
                                ExecutionMath.isMultiple(qty,rules.step) &&
                                (!marketLotEnabled || ExecutionMath.isMultiple(qty,rules.marketStep)) &&
                                assessFuturesEntryRisk(pending.optString("direction"),fmtQty(qty,rules.decimals),
                                    fmtPrice(trigger,rules.tick),fmtPrice(stop,rules.tick),
                                    account.equityUsdt,account.availableUsdt,riskPct,
                                    feeBufferPerSidePct,maxSlippagePct,lev.toDouble()).blocker==null
                            // This conservative preview does not credit released
                            // margin until the exchange proves cancellation.
                            if(!sizeOk) {
                                runCatching { auditStore.recordCockpitEvent("FRACTAL_REANCHOR",symbol,
                                    pending.optString("direction"),"PRE_CANCEL_REJECTED_OLD_RETAINED",
                                    "REPLACEMENT_RISK_OR_EXCHANGE_SIZE_NOT_PROVEN") }
                                null
                            } else proposal to preflightNow
                        }
                    }
                }.getOrElse { failure ->
                    lastError="FRACTAL_REANCHOR_PREFLIGHT_UNAVAILABLE: "+symbol+": "+
                        safeDiagnosticText(failure.message ?: failure.javaClass.simpleName)
                    null
                }
                if(next!=null) {
                    val (replacement,now)=next
                    val oldClientId=pending.optString("client_id")
                    val lock=JSONObject(replacement.toString()).put("symbol",symbol)
                        .put("direction",pending.optString("direction"))
                        .put("recorded_at_ms",now).put("old_client_id",oldClientId)
                        .put("phase","CANCEL_REQUESTED")
                    val cancel=withCampaignMutation(symbol,"TC2_FRACTAL_REANCHOR_CANCEL",allowPaused=true) {
                        check(executionStore.writeState("tc2_fractal_reanchor_$symbol",lock.toString())) {
                            "Cannot durably record reanchor request before cancellation"
                        }
                        // Fence concurrent scanners BEFORE releasing the durable
                        // Mutation Door. A freshly canceled old order must not
                        // be immediately resubmitted between DELETE and journaling.
                        try {
                            futuresCampaignCoordinator.cancelPendingEntries("NEWER_CONFIRMED_TC2_FRACTAL",symbol)
                        } finally {
                            reconcileRequired=true
                            check(persistSafetyFlag("reconcile_required",true)) {
                                "Cannot persist reconciliation fence for fractal cancel"
                            }
                        }
                    }
                    // Require an exact terminal old order, fresh flat exchange
                    // position, and no unresolved cancellation or partial fill.
                    val after=futuresCampaignCoordinator.intentsSnapshot()
                    val prior=(0 until after.length()).mapNotNull { after.optJSONObject(it) }
                        .singleOrNull { it.optString("client_id")==oldClientId }
                    val cancelled=cancel.optBoolean("ok") &&
                        !cancel.optBoolean("positions_require_reconciliation",true) &&
                        prior!=null &&
                        exchangeOrderStatus(prior) in ENTRY_ORDER_TERMINAL_STATUSES &&
                        campaignLifecycleStatus(prior)=="CLOSED_OR_STOPPED"
                    reconcileRequired=true
                    check(persistSafetyFlag("reconcile_required",true)) {
                        "Failed to persist reconciliation latch after fractal cancellation"
                    }
                    if(!cancelled) {
                        lastError="FRACTAL_REANCHOR_CANCEL_UNRESOLVED: $symbol/$oldClientId"
                        return false
                    }
                    lock.put("phase","CANCEL_CONFIRMED")
                    check(executionStore.writeState("tc2_fractal_reanchor_$symbol",lock.toString())) {
                        "Cannot durably record target fractal after cancel; no replacement order"
                    }
                    runCatching { auditStore.recordCockpitEvent("FRACTAL_REANCHOR",symbol,
                        pending.optString("direction"),"CANCEL_CONFIRMED",
                        "old=$oldClientId; new_signal="+replacement.optString("signal_id")+
                            "; from="+pending.optString("entry_price")+
                            "; to="+replacement.optDouble("trigger_price")+
                            "; fresh full risk sizing after next exchange reconciliation") }
                    return false // No second mutation before fresh position reconciliation.
                }
            }
            if(profile!=williamsTc2Profile && !invalidEdition && pending.optString("kind")!="MARKET") {
                val current=editionCampaignSignals(symbol,fetchCandles(symbol,"1h",220),"1h",symbolFilters(symbol).tick,profile)
                val expected=pending.optString("entry_price").toDoubleOrNull()
                invalidEdition=current.none { it.type==pending.optString("signal_type") &&
                    expected!=null && abs(it.triggerPrice-expected)<=symbolFilters(symbol).tick*.1 }
            }
            if (profile!=williamsTc2Profile && pending.optString("trade_mode")=="CORRECTION") {
                val prior=runCatching { JSONObject(pending.optString("wave_context_at_entry")) }.getOrNull()
                val current=williamsCorrectionEntryContext(waveHierarchyFor(symbol),pending.optString("direction"),
                    signalAt,pending.optString("signal_type"))
                invalidCorrection=!current.allowed || current.parentId!=prior?.optString("parent_scenario_id") ||
                    !williamsCorrectionPriceAllowed(current.toJson(),futuresMarketData.markPrice(symbol))
            }
            if (expired || invalidCorrection || invalidEdition) {
                val reason=if(williamsNewExposureBlocker(profile)!=null) "WILLIAMS_SOURCE_OBSERVATION_ONLY" else if (expired) "H1_SIGNAL_EXPIRED" else if(invalidEdition) "EDITION_FORMATION_INVALIDATED" else "CORRECTION_PARENT_INVALIDATED"
                val result=withCampaignMutation(symbol,"WILLIAMS_INVALIDATED_ENTRY_CANCEL",allowPaused=true) {
                    futuresCampaignCoordinator.cancelPendingEntries(reason,symbol)
                }
                if (!result.optBoolean("ok",false)) throw IllegalStateException(result.optString("blocker"))
                reconcileRequired=true
                persistSafetyFlag("reconcile_required",true)
                return false // force a fresh position/intent snapshot after a possible racing fill
            }
        }
        manageVerifiedNativePositions(positions, intents, riskOnly = false)
        if(processNativeTc2Reversals()) return false
        return true
    }

    /** Resume a durable opposite-Wise-Man handoff after close/restart. All
     * normal runtime, session, daily, portfolio and exchange risk doors apply. */
    private fun processNativeTc2Reversals():Boolean {
        if(forceTestnetMode || !executionReady() || !williamsProfileAllowsSource(williamsProfile,williamsTc2Profile)) return false
        val now=futuresMarketData.exchangeNowMs()
        if(!entryTimePolicy.allows(now)) return false
        val ledger=futuresCampaignCoordinator.intentsSnapshot()
        for(i in 0 until ledger.length()) {
            val owner=ledger.optJSONObject(i) ?: continue
            if(owner.optString("intent_role","ENTRY")!="ENTRY") continue
            val c=williamsTc2ReversalCandidate(ledger,owner.optString("client_id"),now) ?: continue
            val symbol=c.getString("symbol")
            try {
                if(!checkFuturesDailyLoss() || !executionReady()) return false
                val positions=futuresCampaignCoordinator.positionsSnapshot()
                val openSymbols=(0 until positions.length()).map { index ->
                    val p=positions.optJSONObject(index) ?: error("TC2_REVERSAL_POSITION_SNAPSHOT_MALFORMED")
                    val qty=p.optString("positionAmt").toBigDecimalOrNull() ?: error("TC2_REVERSAL_POSITION_QUANTITY_UNKNOWN")
                    p.optString("symbol").takeIf { qty.signum()!=0 }
                }.filterNotNull()
                val slot=futuresPositionSlotBlocker(symbol,openSymbols,ledger,maxOpenPositions)
                if(slot!=null) { rejectDecision(symbol,slot);continue }
                val side=c.getString("direction")
                val direction=NativeFuturesCampaignCoordinator.Direction.valueOf(side)
                val rules=symbolFilters(symbol)
                val trigger=c.getDouble("trigger")
                // Budget at the adverse end of the permitted trigger deviation,
                // rather than reusing the old campaign's risk or quantity.
                val entry=if(side=="LONG") normalizePrice(trigger*(1+maxSlippagePct),rules.tick)
                    else normalizeTriggerPrice(trigger*(1-maxSlippagePct),rules.tick)
                val stop=if(side=="LONG") normalizePrice(c.getDouble("protective_stop"),rules.tick)
                    else normalizeTriggerPrice(c.getDouble("protective_stop"),rules.tick)
                val contract=futuresMarketData.price(symbol)
                val mark=futuresMarketData.markPrice(symbol)
                val (bid,ask)=futuresMarketData.topOfBook(symbol)
                if((ask-bid)/bid !in 0.0..maxSpreadPct ||
                    (if(side=="LONG") ask>entry else bid<entry)) {
                    rejectDecision(symbol,"TC2_REVERSAL_EXECUTABLE_QUOTE_OUTSIDE_RISK_BOUND");continue
                }
                val blocker=williamsTc2ReversalEntryBlocker(ledger,c.getString("owner_id"),symbol,side,
                    c.getString("signal_id"),c.getString("signal_type"),c.getLong("signal_bar_time_ms"),
                    c.getString("client_id"),entry,stop,now,contract,mark,rules.tick)
                if(blocker!=null) { rejectDecision(symbol,blocker);continue }
                val account=parseFuturesAccountSnapshot(futuresCampaignCoordinator.accountSnapshot())
                    ?: error("TC2_REVERSAL_ACCOUNT_UNVERIFIED")
                check(futuresAccountFundedForEntry(account.availableUsdt,account.equityUsdt)) { "TC2_REVERSAL_FUNDS_UNVERIFIED" }
                val riskUsed=(0 until ledger.length()).mapNotNull { ledger.optJSONObject(it) }.sumOf {
                    if(it.optString("intent_role","ENTRY")=="ENTRY" && isEntryCampaignReserved(it,ledger))
                        conservativeRiskReservation(futuresCampaignReservedRisk(it,ledger),maxTotalRiskPct) else 0.0
                }
                val cap=williamsTc2InitialUnitRisk(campaignInitialRiskPct,campaignRiskLimitPct,maxRiskPerTradePct)
                val riskPct=min(cap,min(maxRiskPerTradePct,maxTotalRiskPct-riskUsed))
                check(riskPct>0) { "TC2_REVERSAL_PORTFOLIO_RISK_EXHAUSTED" }
                val leverage=futuresLeverageSettings.forSymbol(symbol)
                val loss=abs(entry-stop)/entry+2*feeBufferPerSidePct+maxSlippagePct
                val notional=min(account.equityUsdt*.25,min(account.availableUsdt*leverage*.95,account.equityUsdt*riskPct/loss))
                val step=ExecutionMath.commonQuantityStep(rules.step,rules.marketStep)
                val qty=floorStep(notional/entry,step)
                val marketLot=rules.marketStep.isFinite() && rules.marketStep>0
                check(qty.isFinite() && qty>=maxOf(rules.minQty,if(marketLot) rules.marketMinQty else rules.minQty) &&
                    qty<=minOf(rules.maxQty,if(marketLot) rules.marketMaxQty else rules.maxQty) &&
                    ExecutionMath.isMultiple(qty,rules.step) && (!marketLot || ExecutionMath.isMultiple(qty,rules.marketStep)) &&
                    qty*entry>=rules.minNotional && qty*entry<=rules.maxNotional) { "TC2_REVERSAL_QUANTITY_FILTER_BLOCKED" }
                val plan=NativeFuturesCampaignCoordinator.EntryPlan(symbol,direction,
                    NativeFuturesCampaignCoordinator.EntryKind.MARKET,fmtQty(qty,rules.decimals),fmtPrice(entry,rules.tick),
                    fmtPrice(stop,rules.tick),c.getString("client_id"),riskPct,
                    signalType=c.getString("signal_type"),signalBarTimeMs=c.getLong("signal_bar_time_ms"),
                    signalReason="TC2 book reversal after confirmed reduce-only flat",leverage=leverage,
                    strategyProfile=williamsTc2Profile,executionSemantics=WILLIAMS_TC2_REVERSAL,
                    setupContext=JSONObject().put("tc2_book_reversal",c)
                        .put("tc2_reverse_pyramid",JSONObject().put("policy",WILLIAMS_TC2_PYRAMID_POLICY)).toString(),
                    signalId=c.getString("signal_id"),reversalOwnerId=c.getString("owner_id"))
                // TC2 reversal is a distinct NEW exposure, despite being
                // derived from a previously protected and now-flat campaign.
                // Renew expiring signed STOP/account proof outside the Door.
                if (!refreshSignedProofForEntryIfNeeded(symbol,"TC2_REVERSAL_PREFLIGHT")) continue
                if (!executionReady()) {
                    rejectDecision(symbol,"TC2_REVERSAL_SIGNED_ACCOUNT_GATE_CHANGED")
                    continue
                }
                val before=futuresCampaignCoordinator.intentsSnapshot().length()
                val result=withCampaignMutation(symbol,"TC2_CONFIRMED_FLAT_REVERSE_ENTRY") {
                    // This is a read-only admission veto, not a failed POST.
                    // Never create an UNKNOWN order intent just because a
                    // private WS, session clock or risk gate changed mid-scan.
                    val finalReadiness=runCatching {
                        executionReady() && !forceTestnetMode &&
                            entryTimePolicy.allows(futuresMarketData.exchangeNowMs())
                    }.getOrDefault(false)
                    if (!finalReadiness)
                        return@withCampaignMutation JSONObject()
                            .put("accepted",false).put("safe_rejection",true)
                            .put("mutation_attempted",false).put("order_mutation_attempted",false)
                            .put("blocker","TC2_REVERSAL_RUNTIME_CHANGED_BEFORE_SUBMISSION")
                    if (!entrySignedProofHasPreIntentHeadroom(lastRestReconcileMs,System.currentTimeMillis()))
                        return@withCampaignMutation JSONObject()
                            .put("accepted",false).put("safe_rejection",true)
                            .put("mutation_attempted",false).put("order_mutation_attempted",false)
                            .put("entry_signed_refresh_required",true)
                            .put("blocker","TC2_REVERSAL_SIGNED_HEADROOM_UNSAFE_BEFORE_INTENT")
                    // A coordinator exception can mean Binance saw a MARKET
                    // POST. Keep it outside any preflight catch: fail closed.
                    futuresCampaignCoordinator.submitPendingEntry(plan)
                }
                if (result.optBoolean("entry_signed_refresh_required",false))
                    refreshSignedProofForEntryIfNeeded(symbol,"TC2_REVERSAL_AFTER_SAFE_DEFER")
                lastOrder=result
                if(result.optBoolean("accepted")) {
                    lastRestReconcileMs=0L
                    stateMachine.force(TradingState.ENTRY_PENDING,"TC2 reversal fill/protection reconciliation")
                } else rejectDecision(symbol,result.optString("blocker","TC2_REVERSAL_REJECTED"))
                if(futuresCampaignCoordinator.state==NativeFuturesCampaignCoordinator.State.RECONCILE_REQUIRED) {
                    reconcileRequired=true;persistSafetyFlag("reconcile_required",true)
                }
                return result.optBoolean("accepted") || futuresCampaignCoordinator.intentsSnapshot().length()!=before
            } catch(failure:Exception) {
                lastError="TC2_REVERSAL_REQUIRES_REVALIDATION: $symbol: "+(failure.message ?: failure.javaClass.simpleName)
                rejectDecision(symbol,lastError ?: "TC2_REVERSAL_BLOCKED")
            }
        }
        return false
    }

    /** Cancel first; a replacement is sized only after a fresh complete exchange reconciliation. */
    private fun manageM15PendingEntry(pending:JSONObject):Boolean {
        val symbol=pending.getString("symbol")
        val now=futuresMarketData.exchangeNowMs()
        val setup=runCatching { JSONObject(pending.optString("setup_context")) }.getOrDefault(JSONObject())
        val old=setup.optJSONObject("mtf_entry")?.let { williamsM15EntryFromJson(it) }
        // A 4.35 M15 order is not a valid 4.36 book-native entry. Cancel only
        // a proven ZERO-FILL pending order, then reconcile before new admission.
        // TRIGGERING/TRIGGERED/fills are handled by the ordinary recovery path.
        var reason="LEGACY_M15_ENTRY_POLICY_MIGRATED_TO_BOOK_H1"
        var replacement:WilliamsM15Entry?=null
        if(old!=null) {
            reason=williamsMtfProofBlocker(setup.toString(),pending.optString("direction"),pending.optString("signal_id"),
                pending.optString("entry_price").toDoubleOrNull() ?: Double.NaN,
                pending.optString("protective_stop").toDoubleOrNull() ?: Double.NaN,now).orEmpty()
        }
        if(old!=null && reason.isEmpty()) {
            // A history/network failure must not prevent management of other protected symbols.
            val assessment=runCatching {
                val h1=fetchCandles(symbol,"1h",220)
                val parents=h1ContextCampaignSignals(symbol,h1,symbolFilters(symbol).tick)
                val m15=fetchCandles(symbol,"15m",220).filter { it.t>0 && it.t+WILLIAMS_M15_MS<=now }
                val bars=m15.map { WilliamsWaveBar(it.t,it.o,it.h,it.l,it.c,it.v) }
                val teeth=williamsAlligatorLine(m15,8,5).map { it ?: Double.NaN }
                val mark=futuresMarketData.markPrice(symbol)
                val invalid=if(parents.none { it.signalId==old.parent.signalId })
                    h1ParentRejectionReason(symbol,old.parent.signalId,"H1_PARENT_NO_LONGER_VALID")
                    else williamsPendingM15Invalidation(old,bars,teeth,mark,now).orEmpty()
                val next=selectWilliamsH1M15Entry(old.parent,bars,teeth,old.tick,mark,now).entry
                val closer=next!=null && next.pivotAt>old.pivotAt &&
                    (if(old.parent.direction=="LONG") next.trigger<old.trigger-old.tick*.1 else next.trigger>old.trigger+old.tick*.1)
                Triple(invalid,if(closer) next else null,closer)
            }.getOrElse { failure ->
                rejectDecision(symbol,"M15_PENDING_REVALIDATION_UNAVAILABLE: "+failure.javaClass.simpleName)
                return false
            }
            reason=assessment.first
            replacement=assessment.second
            if(reason.isEmpty() && replacement==null) return false
            if(reason.isEmpty()) reason="NEWER_CLOSER_M15_FRACTAL"
        }
        val oldId=pending.getString("client_id")
        // Persist the replacement fence before canceling. Crash/retry cannot return to the old level.
        val fence=JSONObject().put("parent_id",old?.parent?.signalId ?: pending.optString("signal_id"))
            .put("pivot_at_ms",replacement?.pivotAt ?: -1L)
            .put("expires_at_ms",old?.parent?.expiresAt ?: now+5*WILLIAMS_H1_MS)
            .put("reason",reason).put("old_client_id",oldId)
        if(old!=null) check(executionStore.writeState("mtf_reanchor_"+symbol,fence.toString())) { "M15_CANCEL_FENCE_NOT_DURABLE" }
        val result=withCampaignMutation(symbol,"M15_PENDING_ENTRY_CANCEL",allowPaused=true) {
            try { futuresCampaignCoordinator.cancelPendingEntries(reason,symbol) }
            finally {
                reconcileRequired=true
                check(persistSafetyFlag("reconcile_required",true)) { "M15_CANCEL_RECONCILIATION_FENCE_FAILED" }
            }
        }
        val after=futuresCampaignCoordinator.intentsSnapshot()
        val prior=(0 until after.length()).mapNotNull { after.optJSONObject(it) }.singleOrNull { it.optString("client_id")==oldId }
        check(result.optBoolean("ok") && prior!=null && campaignLifecycleStatus(prior)=="CLOSED_OR_STOPPED" &&
            exchangeOrderStatus(prior) in ENTRY_ORDER_TERMINAL_STATUSES) { "M15_CANCEL_UNRESOLVED: replacement forbidden" }
        // Invalid/expired parent has no replacement. Retain a finite fence against rearming it;
        // a different/newer parent is allowed after the old one has expired/invalidated.
        if(replacement==null) check(executionStore.writeState("mtf_reanchor_"+symbol,"")) { "Cannot retire invalid M15 target" }
        auditStore.recordCockpitEvent("M15_ENTRY_CANCEL",symbol,pending.optString("direction"),"CANCEL_CONFIRMED",reason)
        return true
    }

    private var lastOperatorSupervisionAttemptMs:Long=0L
    private val operatorSupervisionReviewInFlight=AtomicBoolean(false)
    @Volatile private var autonomousOrphanAnalysisRunning=false
    @Volatile private var autonomousOrphanAnalysisStartedAtMs=0L
    @Volatile private var autonomousRecoveredCandidateCursor=0

    /**
     * User-authorized on-device Demo recovery: analyse current signed Binance
     * exposure against closed H1/H4 and TC2 first, then require the coordinator
     * to independently verify exact position/STOP twice >=30s apart.
     * The result is STOP-ONLY supervision, NEVER strategy ownership.
     *
     * Review/admission may be deferred during bad data; existing Binance STOP
     * is left unchanged. This method can never open/close/add/reverse trades.
     */
    private fun analyzeAndEnrollAutonomousRecoveredStops() {
        if(!autonomousStopOnlyRecoveryMonitorAllowed(
                running,userStreamConnected,userStreamSyncRequired,
                campaignEngineEnabled,killLatched)) return
        val source=futuresCampaignCoordinator.status()
        val signedProofs=CockpitDiagnostics.rows(source.optJSONArray("exchange_protection_observations"))
        if(signedProofs.isEmpty()) return
        val now=System.currentTimeMillis()
        val signedPositions=futuresCampaignCoordinator.positionsSnapshot()
        val existing=futuresCampaignCoordinator.operatorSupervisionsSnapshot()
        val candidates=CockpitDiagnostics.rows(signedPositions).filter { row ->
            row.optString("symbol") in coreSymbols &&
                CockpitDiagnostics.rows(existing).none {
                    it.optString("symbol")==row.optString("symbol") &&
                        it.optString("state") in setOf("ACTIVE","REPLACEMENT_UNRESOLVED")
                }
        }
        if(candidates.isEmpty()) return
        // Fair rotation: one malformed/no-history symbol must not starve the
        // other orphan positions; bound signed GET and book reviews per sweep.
        val offset=autonomousRecoveredCandidateCursor%candidates.size
        val selected=(0 until minOf(2,candidates.size)).map {
            candidates[(offset+it)%candidates.size]
        }
        autonomousRecoveredCandidateCursor=(offset+selected.size)%candidates.size
        for(pos in selected) {
            val symbol=pos.optString("symbol")
            if(symbol !in coreSymbols ||
                CockpitDiagnostics.rows(existing).any { it.optString("symbol")==symbol &&
                    it.optString("state") in setOf("ACTIVE","REPLACEMENT_UNRESOLVED") }) continue
            val quantity=pos.optString("positionAmt").toBigDecimalOrNull() ?: continue
            if(quantity.signum()==0) continue
            val direction=if(quantity.signum()>0) "LONG" else "SHORT"
            val proof=signedProofs.singleOrNull {
                it.optString("symbol")==symbol && it.optString("direction")==direction
            } ?: continue
            if(autonomousRecoveredStopCandidateBlocker(pos,proof,now)!=null) continue
            val stop=proof.optString("stop").toDoubleOrNull() ?: continue
            val entry=pos.optString("entryPrice").toDoubleOrNull() ?: continue
            if(!stop.isFinite() || stop<=0.0 || !entry.isFinite() || entry<=0.0) continue
            var recoveryStage="FETCH_SIGNED_H1_CANDLES"
            runCatching {
                val h1=fetchCandles(symbol,"1h",180)
                recoveryStage="FETCH_SIGNED_H4_CANDLES"
                val h4=fetchCandles(symbol,"4h",80)
                require(h1.size>=45 && h4.size>=45) {
                    "Book wave/Alligator evidence requires 45 H1/H4 candles"
                }
                val h1Wave=h1.map { WilliamsWaveBar(it.t,it.o,it.h,it.l,it.c,it.v) }
                val h4Wave=h4.map { WilliamsWaveBar(it.t,it.o,it.h,it.l,it.c,it.v) }
                recoveryStage="CHECK_CLOSED_H1_HISTORY"
                val exchangeNow=futuresMarketData.exchangeNowMs()
                require(williamsClosedH1HistoryBlocker(h1Wave,exchangeNow)==null) {
                    "H1 closed-candle source not independently verified"
                }
                recoveryStage="REVIEW_CLOSED_H1_H4_TC2_STOP"
                val mark=futuresMarketData.markPrice(symbol)
                val tick=symbolFilters(symbol).tick
                val review=reviewWilliamsTc2StopTightening(
                    direction=direction,oldStop=stop,entry=entry,initialStop=stop,
                    mark=mark,tick=tick,
                    openedAtMs=now,asOfMs=exchangeNow,
                    h1Input=h1Wave,h4Input=h4Wave,
                    feeAndSlippagePct=2.0*feeBufferPerSidePct+maxSlippagePct
                )
                // All initial analysis, including a WAIT / no-proposal decision,
                // must be durably auditable before optional future STOP trailing.
                val evidence=review.evidence
                    .put("autonomous_orphan_mode","AUTO_VERIFIED_STOP_ONLY")
                    .put("strategy_ownership_verified",false)
                    .put("no_add_close_reverse",true)
                recoveryStage="PERSIST_AUTO_RECOVERY_H1_H4_REVIEW"
                val evidenceId=auditStore.recordStopTrailDecision(
                    symbol,direction,"AUTO_RECOVERY:"+symbol,
                    "CLOSED_H1_H4_REVIEW_BEFORE_ADOPTION",evidence)
                check(evidenceId>0L) { "Book analysis audit not durable" }
                recoveryStage="TWO_SIGNED_POSITION_STOP_SNAPSHOTS"
                val result=futuresCampaignCoordinator.enrollAutonomousRecoveredStopOnly(
                    symbol,direction,quantity.abs().toPlainString(),
                    pos.optString("entryPrice"),proof.optString("stop")
                )
                if(result.optString("status")=="AUTONOMOUS_STOP_ONLY_ACTIVATED") {
                    auditStore.recordCockpitEvent("AUTO_RECOVERED_STOP_ONLY",symbol,direction,
                        "TWO_SIGNED_PROOFS_H1_H4_ANALYZED",
                        "SL retained; no new position, no market close, no strategy ownership; evidence="+evidenceId)
                }
            }.onFailure {
                val detail="AUTONOMOUS_ORPHAN_ANALYSIS_BLOCKED "+symbol+
                    "; stage="+recoveryStage+"; type="+it.javaClass.simpleName+": "+
                    safeDiagnosticText(it.message ?: "stage failed")
                lastError=detail
                runCatching { auditStore.recordCockpitEvent("AUTO_RECOVERY",symbol,direction,
                    "NOT_AUTHORIZED",detail) }
            }
        }
    }

    private fun scheduleAutonomousOrphanAnalysis() {
        val now=System.currentTimeMillis()
        if(!autonomousStopOnlyRecoveryMonitorAllowed(
                running,userStreamConnected,userStreamSyncRequired,
                campaignEngineEnabled,killLatched)) return
        synchronized(this) {
            if(autonomousOrphanAnalysisRunning ||
                now-autonomousOrphanAnalysisStartedAtMs<30_000L) return
            autonomousOrphanAnalysisRunning=true
            autonomousOrphanAnalysisStartedAtMs=now
        }
        // Signed reads + H1/H4 analysis MUST NOT execute while holding the
        // account-wide futuresReconciliationLock; private-stream/fill/STOP
        // reconciliation must remain available every few seconds.
        Thread({
            try {
                analyzeAndEnrollAutonomousRecoveredStops()
            } catch(failure:Exception) {
                lastError="AUTONOMOUS_RECOVERY_ANALYSIS_UNAVAILABLE: "+
                    (failure.message ?: failure.javaClass.simpleName)
            } finally {
                autonomousOrphanAnalysisRunning=false
            }
        },"williams-recovery-book-analysis").apply { isDaemon=true; start() }
    }

    private fun runOperatorStopSupervisionIfDue(expectedGeneration:Long?=null) {
        if(expectedGeneration!=null && (!running || expectedGeneration!=runtimeGeneration)) return
        val now=System.currentTimeMillis()
        if(lastOperatorSupervisionAttemptMs>0L &&
            now>=lastOperatorSupervisionAttemptMs && now-lastOperatorSupervisionAttemptMs<10_000L) return
        lastOperatorSupervisionAttemptMs=now
        // Never block this signed reconciliation's account lock on H1/H4
        // downloads or the independent two-snapshot adoption preflight.
        scheduleAutonomousOrphanAnalysis()
        if(futuresCampaignCoordinator.operatorSupervisionsSnapshot().length()==0) return
        // One failed maintenance observation must not erase the signed account
        // reconciliation result. Every mutation still acquires its own Door.
        // Resolve uncertain replacements in the safety lane before optional
        // review. Fetching H1/H4 must not hold the reconciliation lock.
        manageOperatorSupervisedPositions(recoveryOnly=true,expectedGeneration=expectedGeneration)
        val generation=expectedGeneration ?: runtimeGeneration
        if(!running || !operatorSupervisionReviewInFlight.compareAndSet(false,true)) return
        try {
            Thread {
                try {
                    if(running && generation==runtimeGeneration) {
                        manageOperatorSupervisedPositions(recoveryOnly=false,expectedGeneration=generation)
                        if(running && generation==runtimeGeneration)
                            futuresCampaignCoordinator.refreshOperatorClosedTradeHistory()
                    }
                } catch(failure:Exception) {
                    lastError="OPERATOR_STOP_SUPERVISION_BLOCKED: "+(failure.message ?: failure.javaClass.simpleName)
                } finally { operatorSupervisionReviewInFlight.set(false) }
            }.apply { isDaemon=true; name="williams-stop-structure-review"; start() }
        } catch(failure:Exception) {
            operatorSupervisionReviewInFlight.set(false)
            lastError="OPERATOR_STOP_SUPERVISION_START_FAILED: "+(failure.message ?: failure.javaClass.simpleName)
        }
    }

    private fun manageOperatorSupervisedPositions(recoveryOnly:Boolean,expectedGeneration:Long?=null) {
        fun currentGeneration()=expectedGeneration==null || (running && expectedGeneration==runtimeGeneration)
        val records=futuresCampaignCoordinator.operatorSupervisionsSnapshot()
        for(i in 0 until records.length()) {
            if(!currentGeneration()) return
            val record=records.optJSONObject(i) ?: continue
            val symbol=record.optString("symbol")
            if(symbol !in coreSymbols) continue
            if(record.optString("state")=="REPLACEMENT_UNRESOLVED") {
                if(!recoveryOnly) continue
                runCatching {
                    val result=withCampaignMutation(
                        symbol,"OPERATOR_STOP_ACK_RECOVERY",
                        allowPaused=true,allowStopped=true,allowKillLatched=true,
                        allowReconcileRequired=true,waitForDoorMs=15_000L
                    ) {
                        if(!currentGeneration()) JSONObject().put("ok",false)
                            .put("safe_rejection",true).put("mutation_attempted",false)
                            .put("blocker","PROTECTION_RECOVERY_GENERATION_CHANGED")
                        else futuresCampaignCoordinator.recoverOperatorSupervisedStop(symbol)
                    }
                    if(!result.optBoolean("ok")) {
                        lastError="STOP_REPLACEMENT_UNRESOLVED "+symbol+": "+
                            result.optString("blocker","Binance proof incomplete")
                    }
                    futuresCampaignCoordinator.recordOperatorSupervisionObservation(symbol,
                        if(result.optBoolean("ok")) "RECOVERED" else "BLOCKED",
                        result.optString("blocker",result.optString("reason","Replacement confirmed by Binance")))
                }.onFailure { lastError="STOP_RECOVERY_BLOCKED "+symbol+": "+
                    (it.message ?: it.javaClass.simpleName)
                    runCatching { futuresCampaignCoordinator.recordOperatorSupervisionObservation(
                        symbol,"BLOCKED",lastError.orEmpty()) }
                }
                continue
            }
            if(recoveryOnly || record.optString("state")!="ACTIVE") continue
            runCatching {
                val direction=NativeFuturesCampaignCoordinator.Direction.valueOf(record.getString("direction"))
                val bars=fetchCandles(symbol,"1h",180)
                require(bars.size>=45) { "Need 45 H1 candles before supervised trailing" }
                val rules=symbolFilters(symbol)
                val mark=futuresMarketData.markPrice(symbol)
                val review=reviewWilliamsTc2StopTightening(
                    direction=direction.name,
                    oldStop=record.getDouble("stop"),
                    entry=record.getDouble("entry_price"),
                    initialStop=record.optDouble("initial_stop",record.getDouble("stop")),
                    mark=mark,tick=rules.tick,
                    openedAtMs=record.optLong("approved_at_ms",0L),
                    asOfMs=futuresMarketData.exchangeNowMs(),
                    h1Input=bars.map { WilliamsWaveBar(it.t,it.o,it.h,it.l,it.c,it.v) },
                    h4Input=fetchCandles(symbol,"4h",50).map {
                        WilliamsWaveBar(it.t,it.o,it.h,it.l,it.c,it.v)
                    },
                    feeAndSlippagePct=2.0*feeBufferPerSidePct+maxSlippagePct
                )
                if(!currentGeneration()) return
                val plan=review.proposal
                val trailClientId=if(plan!=null) ("W2T_"+symbol.take(8)+"_"+
                    System.nanoTime().toString(36).takeLast(14)).take(36) else null
                val submittedStop=plan?.let { fmtPrice(it.stop,rules.tick) }
                if(trailClientId!=null)
                    review.evidence.put("proposed_binance_protection_client_id",trailClientId)
                        .put("submitted_stop_price",submittedStop)
                val supervisionId="SUPERVISION:"+symbol+":"+record.optLong("approved_at_ms",0L)
                // Append the complete decision before any optional Binance mutation.
                // If SQLite is not durable, voluntary trailing must NOT proceed.
                val decisionAuditId=if(plan!=null)
                    auditStore.recordStopTrailDecision(symbol,direction.name,supervisionId,
                        "PROPOSED_BEFORE_MUTATION",review.evidence)
                    else runCatching {
                        auditStore.recordStopTrailDecision(symbol,direction.name,supervisionId,
                            "REVIEW_DEFERRED",review.evidence)
                    }.getOrDefault(0L)
                val awaitingFirstClose=bars.last().t+WILLIAMS_H1_MS<=record.optLong("approved_at_ms",0L)
                futuresCampaignCoordinator.recordOperatorSupervisionObservation(symbol,
                    if(plan!=null) "STOP_PROPOSED" else if(awaitingFirstClose)
                        "WAITING_FOR_FIRST_CLOSED_H1" else "WAITING_FOR_STRUCTURE",
                    plan?.reason ?: if(awaitingFirstClose)
                        "No H1 candle has closed after operator approval; existing protection retained"
                        else review.blocker,
                    bars.last().t+WILLIAMS_H1_MS,plan?.stop)
                if(plan!=null) {
                    val clientId=trailClientId ?: error("MISSING_STOP_TRAIL_CLIENT_ID")
                    val outcome=try {
                        withCampaignMutation(
                            symbol,"OPERATOR_EXISTING_STOP_ONLY_TRAIL",
                            allowPaused=true,allowStopped=false,allowKillLatched=true,
                            allowReconcileRequired=true,waitForDoorMs=15_000L
                        ) {
                            if(!currentGeneration()) JSONObject().put("ok",false)
                                .put("safe_rejection",true).put("mutation_attempted",false)
                                .put("blocker","PROTECTION_REVIEW_GENERATION_CHANGED")
                            else futuresCampaignCoordinator.trailOperatorSupervisedStop(
                                symbol,direction,submittedStop ?: error("NO_SUBMITTED_STOP"),clientId)
                        }
                    } catch(failure:Exception) {
                        runCatching {
                            auditStore.recordStopTrailDecision(symbol,direction.name,supervisionId,
                                "EXCHANGE_EXCEPTION_UNVERIFIED",review.evidence,
                                JSONObject().put("error_type",failure.javaClass.simpleName)
                                    .put("retry_authorized",false))
                        }
                        throw failure
                    }
                    // The exchange response is evidence only when the coordinator
                    // has verified it. Never retry an ambiguous mutation for audit.
                    runCatching {
                        auditStore.recordStopTrailDecision(symbol,direction.name,supervisionId,
                            if(outcome.optBoolean("ok")) "EXCHANGE_RESPONSE_OK"
                            else "EXCHANGE_NOT_CONFIRMED",review.evidence,outcome)
                    }.onFailure {
                        lastError="POST_STOP_AUDIT_FAILED "+symbol+": "+
                            (it.message ?: it.javaClass.simpleName)
                    }
                    check(outcome.optBoolean("ok")) {
                        outcome.optString("blocker","Operator stop replacement unresolved")
                    }
                    auditStore.recordCockpitEvent("OPERATOR_PROTECTION_TRAILED",
                        symbol,state="EXCHANGE_CONFIRMED",
                        detail="TC2 H1/H4 stop reviewed; new_stop="+plan.stop+
                            "; decision_audit_id="+decisionAuditId+
                            "; full source candles and Binance outcome in SQLite; no book ownership claimed")
                    futuresCampaignCoordinator.recordOperatorSupervisionObservation(
                        symbol,"TRAILED",plan.reason,bars.last().t+WILLIAMS_H1_MS,plan.stop)
                }
            }.onFailure {
                val blocker="OPERATOR_STOP_SUPERVISION_BLOCKED "+symbol+": "+
                    (it.message ?: it.javaClass.simpleName)
                lastError=blocker
                runCatching { futuresCampaignCoordinator.recordOperatorSupervisionObservation(
                    symbol,"BLOCKED",blocker) }
                runCatching { auditStore.recordCockpitEvent(
                    "OPERATOR_STOP_SUPERVISION",symbol,state="BLOCKED",detail=blocker) }
            }
        }
    }

    /** The Execution Door has already persisted the unresolved-outcome latch.
     * Publish confirmed reduction separately; never clear that latch or retry. */
    private fun recordRuntimeReductionPendingSettlement(
        result:JSONObject,symbol:String,direction:String,clientId:String,quantity:String,
        positionBefore:String,partial:Boolean
    ):Boolean {
        if (!reconcileRequired) return false
        val detail=runtimeConfirmedReductionPendingSettlement(result,symbol,direction,clientId,quantity,positionBefore,partial)
            ?: return false
        lastError="RECONCILE_REQUIRED: "+detail
        runCatching { auditStore.recordCockpitEvent(
            "POSITION_MANAGEMENT_SYMBOL",symbol=symbol,direction=direction,
            state="REDUCTION_CONFIRMED_SETTLEMENT_PENDING",detail=detail
        ) }.onFailure { lastError="REDUCTION_SUPERVISION_AUDIT_FAILED; "+detail }
        return true
    }

    private fun manageVerifiedNativePositions(
        positions: JSONArray,
        intents: JSONArray,
        riskOnly: Boolean,
        eligibleSymbols: Set<String>? = null
    ) {
        val symbolFailures = linkedMapOf<String,String>()
        for (i in 0 until positions.length()) {
            val row = positions.optJSONObject(i)
                ?: throw IllegalStateException("Malformed Binance Futures position row during structural exit evaluation")
            val symbol = row.optString("symbol").uppercase(Locale.US)
            if (symbol !in coreSymbols || (eligibleSymbols!=null && symbol !in eligibleSymbols)) continue
            try {
            val signedQty = row.optString("positionAmt").toDoubleOrNull()
                ?: throw IllegalStateException("Malformed Binance Futures position amount for $symbol during structural exit evaluation")
            if (signedQty == 0.0) continue
            val direction = if (signedQty > 0.0) NativeFuturesCampaignCoordinator.Direction.LONG
                else NativeFuturesCampaignCoordinator.Direction.SHORT
            val dir = direction.name
            val candles = fetchCandles(symbol, "1h", 180)
            if (candles.size < 45) throw IllegalStateException(symbol + " needs at least 45 closed H1 candles")
            val rules = symbolFilters(symbol)
            val mark = futuresMarketData.markPrice(symbol)
            val intentIndex = latestEntryIntentIndex(intents, symbol)
            val intent = intentIndex?.let { intents.optJSONObject(it) }
                ?.takeIf { it.optString("direction").equals(dir, ignoreCase = true) &&
                    campaignLifecycleStatus(it) == "OPEN_PROTECTED" }
                ?: throw IllegalStateException(symbol + " has no latest exchange-confirmed protected campaign")
            val openedAt = intent.optLong("position_open_observed_at_ms",0L)
            require(mark.isFinite() && mark > 0) { "Invalid mark during Williams management" }
            val correctionProof = if (intent.optString("trade_mode") == "CORRECTION") {
                val proof = runCatching { JSONObject(intent.optString("wave_context_at_entry")) }.getOrNull()
                if(intent.optString("strategy_profile",williamsTc2Profile)!=williamsTc2Profile)
                    require(proof!=null && williamsCorrectionBoundsValid(proof)) { "Correction proof invalid; retain confirmed protection" }
                proof?.takeIf { williamsCorrectionBoundsValid(it) }
            } else null
            val boundaryExit = correctionProof != null && !williamsCorrectionPriceAllowed(correctionProof,mark)
            val profile=intent.optString("strategy_profile",williamsTc2Profile)
            // Only TC2's exchange-protected structural trailing may operate
            // in a partially reconciled account. Course/NTD exits have their
            // own authorization lifecycle and are NOT generic risk-only stops.
            if(eligibleSymbols!=null && profile!=williamsTc2Profile) continue
            require(profile in williamsEditionProfiles) { "Unknown durable strategy profile; retain protection" }
            val bars=candles.map { WilliamsWaveBar(it.t,it.o,it.h,it.l,it.c,it.v) }
            require(williamsClosedH1HistoryBlocker(bars,futuresMarketData.exchangeNowMs())==null) {
                "SOURCE_MANAGEMENT_CLOSED_H1_HISTORY_UNVERIFIED"
            }
            var editionExit="";var editionStop:Double?=null
            if(profile==williamsNtdProfile) {
                val oscillatorPoints=exactCandleOscillators(candles)
                val aos=oscillatorPoints.map { it.ao }
                val acs=oscillatorPoints.map { it.ac }
                val management=williamsNtdManagementPlan(dir,bars,
                    williamsAlligatorLine(candles,8,5).map { it ?: Double.NaN },
                    williamsAlligatorLine(candles,5,3).map { it ?: Double.NaN },aos,acs,rules.tick,openedAt,
                    intent.optJSONObject("edition_management") ?: JSONObject())
                val oldBookEvidence=intent.optJSONObject("edition_management")
                    ?.optString("zone_book_evidence").orEmpty()
                val newBookEvidence=management.state.optString("zone_book_evidence")
                if(newBookEvidence!=oldBookEvidence && newBookEvidence in setOf(
                    "HISTORICAL_BOOK_STOP_TOUCHED_RECONCILE_EXCHANGE",
                    "NTD_ZONE_HISTORY_WINDOW_UNVERIFIED",
                    "NTD_REPLAY_CONFLICTS_WITH_PERSISTED_STOP",
                    "NTD_BOOK_PRICE_OFF_EXCHANGE_TICK_GRID",
                    "NTD_H1_HISTORY_GAP"
                )) {
                    // Historical OHLC may prove a BOOK stop *could* have
                    // triggered, but it is NOT a signed Binance fill. Alert
                    // instead of inventing a retrospective market exit.
                    runCatching { auditStore.recordCockpitEvent(
                        "NTD_BOOK_EXIT_EVIDENCE_QUARANTINED",symbol=symbol,direction=dir,
                        state="EXISTING_BINANCE_STOP_RETAINED",
                        detail="reason="+newBookEvidence+
                            "; position and exchange order require signed reconciliation"
                    ) }.onFailure { lastError="NTD_BOOK_EXIT_AUDIT_FAILED "+symbol+": "+
                        (it.message ?: it.javaClass.simpleName) }
                }
                futuresCampaignCoordinator.saveManagementState(symbol,intent.getString("client_id"),management.state)
                intent.put("edition_management",management.state)
                editionExit=management.exitReason;editionStop=management.stop
                if(editionStop!=null && (if(dir=="LONG") mark<=editionStop else mark>=editionStop))
                    editionExit="NTD_FIVE_ZONE_PROTECTION_CROSSED"
            } else if(profile==williamsCourseProfile) {
                val management=JSONObject((intent.optJSONObject("edition_management") ?: JSONObject()).toString())
                // Only coordinator reconciliation can publish an exact signed
                // stage receipt. A target-shaped position or partial initial
                // fill must never manufacture a unit or advance this stage.
                futuresCampaignCoordinator.saveManagementState(symbol,intent.getString("client_id"),management)
                intent.put("edition_management",management)
                if(management.has("course_unit_quantity")) {
                    val proof=runCatching { courseTrimPlan(intent) }.getOrElse { JSONObject().put("status","BLOCKED")
                        .put("reason","COURSE_TRIM_SOURCE_UNAVAILABLE").put("error",it.javaClass.simpleName) }
                    management.put("course_stage_admission",proof)
                    futuresCampaignCoordinator.saveManagementState(symbol,intent.getString("client_id"),management)
                    if(proof.optString("status")=="OBSERVED_SOURCE_PINNED_REDUCTION") {
                        val stage=proof.getString("stage")
                        val reduction=proof.getDouble("reduction_quantity")
                        if(reduction>0 && reduction<abs(signedQty)) {
                            val seed=intent.getString("client_id")+":"+stage+":"+candles.last().t+":"+abs(signedQty)
                            val digest=java.security.MessageDigest.getInstance("SHA-256").digest(seed.toByteArray()).joinToString("") { "%02x".format(it) }.take(20)
                            val cid="W2R_${symbol.take(7)}_$digest"
                            management.put("course_pending_stage",stage).put("course_pending_target",abs(signedQty)-reduction)
                                .put("course_pending_client_id",cid).put("course_pending_quantity",proof.getJSONObject("exact_quantity"))
                            futuresCampaignCoordinator.saveManagementState(symbol,intent.getString("client_id"),management)
                            val trimmed=withCampaignMutation(symbol,"COURSE_STAGE_REDUCTION",allowPaused=true, allowReconcileRequired=riskOnly) {
                                futuresCampaignCoordinator.closePosition(symbol,direction,fmtQty(reduction,rules.decimals),cid,"COURSE_STAGE_TRIM",partialReduction=true)
                            }
                            if(!trimmed.optBoolean("ok",false) && !recordRuntimeReductionPendingSettlement(
                                    trimmed,symbol,dir,cid,fmtQty(reduction,rules.decimals),row.optString("positionAmt"),partial=true))
                                throw IllegalStateException(trimmed.optString("blocker","Course reduction requires reconciliation"))
                            continue
                        }
                    }
                }
                if(management.optString("course_stage") in setOf("W3","W5","A_ENTRY","A_REDUCE","C_ADD")) {
                    val terminal=runCatching { courseExitObservation(intent) }.getOrElse {
                        JSONObject().put("status","BLOCKED").put("blocker","COURSE_EXIT_SOURCE_UNAVAILABLE") }
                    management.put("course_terminal_admission",terminal)
                    futuresCampaignCoordinator.saveManagementState(symbol,intent.getString("client_id"),management)
                    if(terminal.optString("status")=="OBSERVED_COURSE_SOURCE_RULE") editionExit=terminal.getString("reason")
                }
                val higher=fetchCandles(symbol,"6h",100).map { WilliamsWaveBar(it.t,it.o,it.h,it.l,it.c,it.v) }
                val checked=closedWilliamsWaveBars(higher,"6h",futuresMarketData.exchangeNowMs())
                val airbag=williamsCourseAirbagStop(dir,checked,rules.tick)
                val courseContract=futuresMarketData.price(symbol)
                if(airbag!=null && (if(dir=="LONG") courseContract<=airbag else courseContract>=airbag)) editionExit="COURSE_HIGHER_FRAME_AIRBAG_TRIGGERED"
                val old=intent.getString("protective_stop").toDouble()
                val candidates=listOfNotNull(airbag,williamsCourseTwoFractalStop(dir,bars,rules.tick)).filter {
                    if(dir=="LONG") it>old && it<mark else it<old && it>mark
                }
                editionStop=if(dir=="LONG") candidates.maxOrNull() else candidates.minOrNull()
            }
            // TC2 ch11-12 (gold reversal, PDF154-157): a genuinely TRIGGERED
            // opposite WM1/WM2/WM3 entry signal can close the older campaign.
            // It must be the SAME TC2 source, after our entry, with causal H1
            // evidence and price still across its breakout trigger. A correction
            // wave hypothesis ALONE never orders a TC2 market exit. The broker
            // protection remains armed until the reduce-only exit is confirmed.
            val opposing = if(profile==williamsTc2Profile) {
                runCatching { triggeredOpposingSignal(symbol,direction,candles,rules.tick,futuresMarketData.price(symbol),openedAt,profile) }
                    .onFailure { lastError="TC2_OPPOSITION_EVIDENCE_UNAVAILABLE: $symbol: "+
                        (it.message ?: it.javaClass.simpleName) }.getOrNull()
            } else runCatching { triggeredOpposingSignal(symbol,direction,candles,rules.tick,futuresMarketData.price(symbol),openedAt,profile) }
                .onFailure { lastError="SOURCE_OPPOSITION_EVIDENCE_UNAVAILABLE: $symbol: "+(it.message ?: it.javaClass.simpleName) }.getOrNull()
            if(profile in setOf(williamsTc2Profile,williamsCourseProfile) && boundaryExit) {
                val management=JSONObject((intent.optJSONObject("edition_management") ?: JSONObject()).toString())
                    .put(if(profile==williamsCourseProfile) "course_boundary_advisory" else "tc2_correction_boundary_advisory",JSONObject()
                        .put("policy",if(profile==williamsCourseProfile) "COURSE_SOURCE_PRICE_RULE_REQUIRED" else "TC2_OPPOSITE_BOOK_TRIGGER_REQUIRED")
                        .put("observed_at_ms",futuresMarketData.exchangeNowMs())
                        .put("mark_price",mark).put("market_close_authorized",false))
                futuresCampaignCoordinator.saveManagementState(symbol,intent.getString("client_id"),management)
            }
            val tc2TriggerNow = opposing!=null &&
                opposing.strategyProfile==williamsTc2Profile &&
                opposing.role=="ENTRY" && opposing.executionSemantics=="STOP_ENTRY" &&
                opposing.type.removePrefix("SHORT_") in setOf("REVERSAL","SUPER_AO","FRACTAL") &&
                campaignSignalDirection(opposing.type)!=dir &&
                (executionStore.readState("decision_h1_opposition_"+symbol)?.let {
                    val quote=JSONObject(it).optDouble("contract_price",Double.NaN)
                    quote.isFinite() && quote>0 &&
                        (if(dir=="LONG") quote<=opposing.triggerPrice else quote>=opposing.triggerPrice)
                }==true)
            val exchangeEntryForExit=row.optString("entryPrice").toDoubleOrNull() ?: Double.NaN
            // TC2 ch.12 (PDF pp.153-165) authorizes an opposite Wise Man
            // breakout even if the old campaign is not profitable. The
            // project's positive-after-cost overlay is NOT a TC2 exit rule.
            // Keep it for independent non-TC2 research profiles only.
            val oppositeProfitBlocker=if(profile in williamsSourceProfiles &&
                profile!=williamsTc2Profile)
                williamsTc2OppositeExitProfitBlocker(dir,exchangeEntryForExit,mark,
                    2.0*feeBufferPerSidePct+maxSlippagePct,rules.tick) else null
            val actionableOpposing = opposing?.takeIf {
                williamsOpposingSignalCanMarketClose(profile) &&
                    oppositeProfitBlocker==null &&
                    (profile!=williamsTc2Profile ||
                        (!riskOnly && eligibleSymbols==null && tc2TriggerNow &&
                            oppositeProfitBlocker==null))
            }
            val courseReason=if(profile==williamsCourseProfile) {
                if(editionExit.isNotEmpty()) editionExit else if(actionableOpposing!=null) "COURSE_OPPOSITE_FORMATION_TRIGGERED" else null
            } else null
            val courseProof=if(courseReason!=null) runCatching { courseExitSourceProof(intent,courseReason) }.onFailure {
                val management=JSONObject((intent.optJSONObject("edition_management") ?: JSONObject()).toString())
                    .put("course_exit_advisory",JSONObject().put("reason",courseReason).put("blocker",it.message ?: it.javaClass.simpleName)
                        .put("market_close_authorized",false))
                futuresCampaignCoordinator.saveManagementState(symbol,intent.getString("client_id"),management)
                intent.put("edition_management",management)
            }.getOrNull() else null
            if(profile==williamsTc2Profile && opposing!=null && actionableOpposing==null) {
                val management=JSONObject((intent.optJSONObject("edition_management") ?: JSONObject()).toString())
                    .put("tc2_opposing_signal_advisory",JSONObject()
                        .put("policy","TC2_OPPOSITE_BOOK_TRIGGER_REQUIRED")
                        .put("signal_id",opposing.signalId).put("source",opposing.strategyProfile)
                        .put("observed_at_ms",futuresMarketData.exchangeNowMs())
                        .put("profit_exit_blocker",oppositeProfitBlocker ?: JSONObject.NULL)
                        .put("policy_note","OPPOSITE_EXIT_REQUIRES_AUTHENTICATED_TRIGGER_NOT_PROFIT")
                        .put("market_close_authorized",false))
                futuresCampaignCoordinator.saveManagementState(symbol,intent.getString("client_id"),management)
            }
            if(profile==williamsTc2Profile && actionableOpposing!=null && tc2TriggerNow) {
                // Capture the causal decision BEFORE reducing the position,
                // but do NOT fetch H4/D1 or write research SQLite on the
                // time-critical signed exit / STOP management thread.
                val signalId=actionableOpposing.signalId
                val ownerId=intent.optString("client_id")
                val sampledAt=futuresMarketData.exchangeNowMs()
                val sampledContract=runCatching { futuresMarketData.price(symbol) }
                    .getOrDefault(Double.NaN)
                val sampledStop=intent.optString("protective_stop").toDoubleOrNull()
                    ?: Double.NaN
                val sampledEntry=exchangeEntryForExit
                val sampledQty=kotlin.math.abs(signedQty)
                val sampledH1=bars.toList()
                val sampleKey=symbol+":"+ownerId+":"+signalId
                if(tc2ExitResearchEnqueued.add(sampleKey)) {
                    runCatching {
                        tc2ExitResearchExecutor.execute {
                            val completed=runCatching {
                                // Read candles later but FILTER them to the
                                // immutable exchange decision timestamp. No
                                // future candle may rewrite the earlier regime.
                                val sources=linkedMapOf("1h" to sampledH1)
                                for(frame in listOf("4h","1d")) sources[frame]=
                                    runCatching {
                                        fetchCandles(symbol,frame,180).map {
                                            WilliamsWaveBar(it.t,it.o,it.h,it.l,it.c,it.v)
                                        }
                                    }.getOrDefault(emptyList())
                                val context=williamsTc2SeniorExitContext(dir,sampledAt,
                                    sources,signalId)
                                val candidate=Tc2ExitShadowCandidate(ownerId,signalId,dir,
                                    sampledAt,sampledEntry,sampledContract,sampledStop,
                                    sampledQty,context)
                                synchronized(tc2ExitShadowLock) {
                                    val journalKey="tc2_exit_shadow_ab_"+symbol
                                    val old=executionStore.readState(journalKey)
                                        ?.let { JSONObject(it) }
                                    val next=williamsTc2ExitShadowAdvance(old,symbol,
                                        sampledAt,sampledH1,candidate)
                                    check(executionStore.writeState(journalKey,next.toString())) {
                                        "TC2_SHADOW_EXIT_JOURNAL_NOT_DURABLE" }
                                    check(executionStore.writeState("tc2_exit_regime_"+symbol,
                                        context.toString())) { "TC2_EXIT_CONTEXT_NOT_DURABLE" }
                                }
                            }
                            if(completed.isFailure) {
                                // Allow retry on the next management pass, if
                                // there still is an owned open campaign.
                                tc2ExitResearchEnqueued.remove(sampleKey)
                                runCatching { auditStore.recordCockpitEvent(
                                    "TC2_EXIT_REGIME_SHADOW",symbol=symbol,
                                    state="RESEARCH_UNAVAILABLE",
                                    detail=completed.exceptionOrNull()?.javaClass?.simpleName
                                        ?: "UNAVAILABLE") }
                            }
                        }
                    }.onFailure {
                        tc2ExitResearchEnqueued.remove(sampleKey)
                        runCatching { auditStore.recordCockpitEvent(
                            "TC2_EXIT_REGIME_SHADOW",symbol=symbol,
                            state="RESEARCH_SCHEDULING_UNAVAILABLE",
                            detail=it.javaClass.simpleName) }
                    }
                }
            }
            if (williamsStrategyCanMarketClose(profile) &&
                (profile!=williamsCourseProfile || courseProof!=null) &&
                (actionableOpposing != null ||
                    profile!=williamsTc2Profile && editionExit.isNotEmpty())) {
                val correction = if (actionableOpposing != null) runCatching { williamsCorrectionEntryContext(waveHierarchyFor(symbol),
                    if (dir == "LONG") "SHORT" else "LONG",actionableOpposing.signalBarTimeMs,actionableOpposing.type) }.getOrDefault(WilliamsCorrectionContext()) else WilliamsCorrectionContext()
                val exitReason = if(profile==williamsCourseProfile) courseReason!! else if(profile!=williamsTc2Profile && editionExit.isNotEmpty()) editionExit
                    else if (correction.allowed) "OPPOSITE_WILLIAMS_TRIGGER_IN_HIGHER_CORRECTION"
                    else "OPPOSITE_WILLIAMS_LEVEL_TRIGGERED"
                val decision = if(profile==williamsTc2Profile)
                    JSONObject(executionStore.readState("decision_h1_opposition_"+symbol).orEmpty()) else JSONObject()
                val proofAt = if(profile==williamsTc2Profile)
                    decision.optLong("observed_at_ms") else futuresMarketData.exchangeNowMs()
                val management=JSONObject((intent.optJSONObject("edition_management") ?: JSONObject()).toString())
                management.put("exit_evidence",(courseProof?.let { JSONObject(it.toString()) } ?: JSONObject()).put("reason",exitReason)
                    .put("signal_id",actionableOpposing?.signalId ?: JSONObject.NULL)
                    .put("observed_at_ms",proofAt).put("edition_exit",editionExit)
                    .put("correction_boundary_broken",boundaryExit).put("higher_correction",correction.toJson())
                    .put("opposition_check",if(actionableOpposing!=null)
                        JSONObject(executionStore.readState("decision_h1_opposition_"+symbol).orEmpty()) else JSONObject.NULL)
                    .put("reverse_candidate",if(profile==williamsTc2Profile && actionableOpposing!=null) JSONObject()
                        .put("symbol",symbol).put("direction",campaignSignalDirection(actionableOpposing.type))
                        .put("signal_id",actionableOpposing.signalId).put("signal_type",actionableOpposing.type)
                        .put("strategy_profile",profile).put("execution_semantics",actionableOpposing.executionSemantics)
                        .put("signal_bar_time_ms",actionableOpposing.signalBarTimeMs)
                        .put("trigger",actionableOpposing.triggerPrice).put("protective_stop",actionableOpposing.protectivePrice)
                        else JSONObject.NULL))
                futuresCampaignCoordinator.saveManagementState(symbol,intent.getString("client_id"),management)
                val closeQty = fullMarketCloseQuantity(row.optString("positionAmt"),rules)
                val clientId = ("W2O_"+symbol.take(8)+"_"+System.nanoTime().toString(16).takeLast(12)).take(36)
                val result = withCampaignMutation(symbol,"TRIGGERED_WILLIAMS_EXIT",allowPaused=true, allowReconcileRequired=riskOnly) {
                    futuresCampaignCoordinator.closePosition(symbol,direction,closeQty,clientId,exitReason)
                }
                if (!result.optBoolean("ok",false) && !recordRuntimeReductionPendingSettlement(
                        result,symbol,dir,clientId,closeQty,row.optString("positionAmt"),partial=false))
                    throw IllegalStateException(result.optString("blocker",result.optString("error")))
                continue
            }
            val oldStop = intent.optString("protective_stop").toDoubleOrNull()
                ?: throw IllegalStateException(symbol + " structural stop is missing")
            val originalStop = intent.optString("initial_protective_stop").toDoubleOrNull()
            val actualEntry = row.optString("entryPrice").toDoubleOrNull()
                ?: throw IllegalStateException(symbol + " Binance entry price is missing for trailing")
            val tc2Review = if(profile==williamsTc2Profile) reviewWilliamsTc2StopTightening(
                direction=dir,oldStop=oldStop,entry=actualEntry,initialStop=originalStop,
                mark=mark,tick=rules.tick,
                openedAtMs=intent.optLong("position_open_observed_at_ms",0L),
                asOfMs=futuresMarketData.exchangeNowMs(),
                h1Input=bars,
                h4Input=fetchCandles(symbol,"4h",50).map {
                    WilliamsWaveBar(it.t,it.o,it.h,it.l,it.c,it.v)
                },
                feeAndSlippagePct=2.0*feeBufferPerSidePct+maxSlippagePct,
                campaignQuantity=kotlin.math.abs(signedQty)
            ) else null
            val plan = if(profile!=williamsTc2Profile) editionStop?.takeIf {
                if(dir=="LONG") it>oldStop && it<mark else it<oldStop && it>mark
            }?.let { FuturesStopTrailProposal(it,"${profile}_PROTECTION") } else tc2Review?.proposal
            if(tc2Review!=null && plan==null &&
                tc2Review.blocker !in setOf("NO_NEW_CONFIRMED_H1_PROTECTION_STRUCTURE")) {
                runCatching { auditStore.recordCockpitEvent(
                    "TC2_STOP_REVIEW_DEFERRED",symbol= symbol,direction=dir,
                    state="EXISTING_BINANCE_STOP_RETAINED",
                    detail="blocker="+tc2Review.blocker+
                        "; complete H1/H4 evidence stored as a structured stop decision"
                ) }
                runCatching {
                    auditStore.recordStopTrailDecision(symbol,dir,intent.optString("client_id"),
                        "REVIEW_DEFERRED",tc2Review.evidence)
                }.onFailure { lastError="DEFERRED_STOP_AUDIT_FAILED "+symbol+": "+
                    (it.message ?: it.javaClass.simpleName) }
            }
            if (plan != null) {
                // Bind the forensic PREPARED receipt to the very same client ID
                // the coordinator will persist before Binance network I/O.
                val clientId = ("W2T_" + symbol.take(8) + "_" +
                    System.nanoTime().toString(36).takeLast(14)).take(36)
                val submittedStop=fmtPrice(plan.stop,rules.tick)
                tc2Review?.evidence?.put("proposed_binance_protection_client_id",clientId)
                    ?.put("previous_binance_protection_client_id",intent.optString("protection_client_id"))
                    ?.put("submitted_stop_price",submittedStop)
                val decisionAuditId=if(tc2Review!=null) {
                    // Fail closed when forensic decision write is unavailable:
                    // no optional STOP swap without complete pre-mutation evidence.
                    auditStore.recordStopTrailDecision(symbol,dir,intent.getString("client_id"),
                        "PROPOSED_BEFORE_MUTATION",tc2Review.evidence)
                } else 0L
                // Distinct structural H1/fractal improvements require unique Binance
                // algo IDs; a timestamp alone cannot identify replacements.
                val result = try {
                    withCampaignMutation(
                        symbol = symbol,
                        purpose = "WILLIAMS_STRUCTURAL_STOP_TRAIL",
                        allowPaused = true, allowReconcileRequired = riskOnly
                    ) {
                        futuresCampaignCoordinator.trailProtectiveStop(
                            symbol, direction, submittedStop, clientId, reason = plan.reason
                        )
                    }
                } catch(failure:Exception) {
                    if(tc2Review!=null) runCatching {
                        auditStore.recordStopTrailDecision(symbol,dir,intent.getString("client_id"),
                            "EXCHANGE_EXCEPTION_UNVERIFIED",tc2Review.evidence,
                            JSONObject().put("error_type",failure.javaClass.simpleName)
                                .put("retry_authorized",false))
                    }
                    throw failure
                }
                if(tc2Review!=null) runCatching {
                    auditStore.recordStopTrailDecision(symbol,dir,intent.getString("client_id"),
                        if(result.optBoolean("ok",false)) "EXCHANGE_RESPONSE_OK"
                        else "EXCHANGE_NOT_CONFIRMED",tc2Review.evidence,result)
                }.onFailure { lastError="POST_STOP_AUDIT_FAILED "+symbol+": "+
                    (it.message ?: it.javaClass.simpleName) }
                if (!result.optBoolean("ok", false)) {
                    throw IllegalStateException(result.optString("blocker", result.optString("error")))
                }
                synchronized(this) {
                    futuresPositionSnapshotEpoch++
                    cachedFuturesPositionEnvelope = null
                    futuresPositionSnapshotLastAttemptMs = 0L
                }
                runCatching {
                    auditStore.recordCockpitEvent(
                        "PROTECTION_TRAILED", symbol = symbol, direction = dir,
                        state = "OPEN_PROTECTED",
                        detail = "${plan.reason}; previous=$oldStop; new=${plan.stop}; mark=$mark; entry=$actualEntry; "+
                            if(tc2Review!=null) "decision_audit_id=$decisionAuditId; full evidence in SQLite"
                            else "non_TC2_management"
                    )
                }
            }
            } catch (failure: Exception) {
                // A single symbol's analysis/read failure must not abort STOP
                // supervision for other independently signed positions.
                // Preserve cancellation semantics; never swallow interruption.
                if (failure is InterruptedException || Thread.currentThread().isInterrupted) throw failure
                val detail = ("POSITION_MANAGEMENT_SYMBOL_FAILED: " + symbol + ": " +
                    (failure.message ?: failure.javaClass.simpleName)).take(500)
                symbolFailures[symbol] = detail
                runCatching {
                    auditStore.recordCockpitEvent(
                        "POSITION_MANAGEMENT_SYMBOL", symbol = symbol,
                        state = "BLOCKED", detail = detail
                    )
                }
                continue
            }
        }
        if (symbolFailures.isNotEmpty()) {
            lastError = "POSITION_MANAGEMENT_SYMBOL_FAILURES: " +
                symbolFailures.values.joinToString(" | ")
        }
    }

    private fun submitNativeFuturesAddition(candidate:BaseAnalysis,owner:JSONObject) {
        val symbol=candidate.symbol;val profile=owner.optString("strategy_profile",williamsTc2Profile)
        // A verified old NTD/Course owner can retain exchange protection and
        // recovery, but observation-only sources must not create add-on risk.
        if(!williamsVerifiedNewRiskSource(profile)) {
            rejectDecision(symbol,"SOURCE_OBSERVATION_ONLY: source lifecycle not enabled")
            return
        }
        if(!williamsProfileAllowsSource(williamsProfile,profile) || !executionReady()) return
        val all=futuresCampaignCoordinator.intentsSnapshot()
        val parentId=owner.getString("client_id")
        val children=(0 until all.length()).mapNotNull { all.optJSONObject(it) }
            .filter { it.optString("intent_role")=="ADD_ON" && it.optString("entry_client_id")==parentId }
        if(children.any { futuresAddonBlocksNewAddition(it) }) return
        val latest=maxOf(owner.optLong("signal_bar_time_ms"),children.maxOfOrNull { it.optLong("signal_bar_time_ms") } ?: 0L)
        val now=futuresMarketData.exchangeNowMs();val direction=owner.getString("direction")
        fun additionClientId(signal:CampaignSignalN):String {
            val digest=java.security.MessageDigest.getInstance("SHA-256").digest(signal.signalId.toByteArray())
                .joinToString("") { "%02x".format(it) }.take(20)
            return "W2A_${symbol.take(7)}_$digest"
        }
        val rules=symbolFilters(symbol);val mark=futuresMarketData.markPrice(symbol)
        val contractPrice=futuresMarketData.price(symbol)
        val signal=candidate.campaignSignals.filter { it.strategyProfile==profile &&
            campaignSignalDirection(it.type)==direction && williamsAdditionTimeEligible(profile,it.signalBarTimeMs,it.type,
                owner.optLong("signal_bar_time_ms"),owner.optString("signal_type"),latest) &&
            williamsH1SignalTimeEligible(it.signalBarTimeMs,it.type,it.strategyProfile,now) &&
            (it.executionSemantics!="MARKET_ON_CLOSE" || williamsMarketOnCloseReason(it.signalBarTimeMs,3_600_000L,now,it.triggerPrice,mark)==null) &&
            children.none { child -> child.optString("client_id")==additionClientId(it) } }
            .minWithOrNull(compareBy<CampaignSignalN> { it.executionSemantics!="MARKET_ON_CLOSE" }.thenBy { it.signalBarTimeMs }) ?: return
        // Provisional correction classification is observational only.
        val market=signal.executionSemantics=="MARKET_ON_CLOSE"
        if(market && (profile!=williamsNtdProfile || signal.type.removePrefix("SHORT_")!="ZONE_ADD_ON" ||
            williamsMarketOnCloseReason(signal.signalBarTimeMs,3_600_000L,now,signal.triggerPrice,mark)!=null)) return
        val price=if(market) williamsNtdCloseEntryBound(direction,signal.triggerPrice,rules.tick) ?: return
            else signal.triggerPrice
        val stop=owner.getString("protective_stop").toDouble()
        if((if(direction=="LONG") stop>=price || !market && price<=contractPrice else stop<=price || !market && price>=contractPrice)) return
        if(profile in williamsExecutionProfiles) {
            williamsTc2ProfitBlocker(direction,owner.optString("actual_entry_price").toDoubleOrNull() ?: Double.NaN,mark,price)
                ?.let { return rejectDecision(symbol,it) }
        }
        // TC2 ch10/12 explicitly permits a countertrend WM1 followed by
        // H1 Super AO and H1 fractal add-ons before the D1/H4 Alligators turn.
        // A blanket D1/H4 veto here was silently suppressing a valid textbook
        // addition to an already owned/protected TC2 campaign. NTD/Course
        // legacy campaigns retain their existing separate higher-TF policy.
        if (williamsAdditionRequiresHigherFrameTrendVeto(profile)) {
            val d1=waveInfo(fetchCandles(symbol,"1d",90),"1d")
            val h4=waveInfo(fetchCandles(symbol,"4h",120),"4h")
            if(direction=="LONG" && (d1.alligatorBearish || h4.alligatorBearish) ||
                direction=="SHORT" && (d1.alligatorBullish || h4.alligatorBullish)) return
        }
        val reserved=(0 until all.length()).mapNotNull { all.optJSONObject(it) }.filter {
            it.optString("intent_role","ENTRY")=="ENTRY" && isEntryCampaignReserved(it,all)
        }.sumOf { futuresCampaignReservedRisk(it,all) }
        val risk=minOf(campaignAddRiskCapPct,maxRiskPerTradePct,maxTotalRiskPct-reserved,
            campaignRiskLimitPct-futuresCampaignReservedRisk(owner,all))
        if(risk<=0) return
        val account=parseFuturesAccountSnapshot(futuresCampaignCoordinator.accountSnapshot()) ?: return
        val leverage=owner.optInt("requested_leverage",0)
        if(leverage !in 1..125 || !futuresAccountFundedForEntry(account.availableUsdt,account.equityUsdt)) return
        val loss=abs(price-stop)/price+2*feeBufferPerSidePct+maxSlippagePct
        val notional=minOf(account.equityUsdt*.25,account.availableUsdt*leverage*.95,account.equityUsdt*risk/loss)
        val step=ExecutionMath.commonQuantityStep(rules.step,rules.marketStep)
        var quantity=floorStep(notional/price,step)
        val setup=runCatching { JSONObject(signal.setupContext) }.getOrDefault(JSONObject())
        if(profile==williamsTc2Profile && williamsTc2PyramidPolicy(owner)!=null) {
            val tranche=williamsTc2NextTranche(owner,all)
            tranche.blocker?.let { return rejectDecision(symbol,it) }
            val required=tranche.quantity!!
            if(required>quantity.toBigDecimal()) return rejectDecision(symbol,"TC2_PYRAMID_TRANCHE_EXCEEDS_RISK_OR_MARGIN_CAP")
            quantity=required.toDouble()
            setup.put("tc2_reverse_pyramid",JSONObject().put("policy",WILLIAMS_TC2_PYRAMID_POLICY)
                .put("tranche_number",tranche.number).put("entry_client_id",parentId)
                .put("quantity",required.toPlainString()))
        }
        val courseManagement=owner.optJSONObject("edition_management")
        if(profile==williamsCourseProfile && courseManagement?.has("course_unit_quantity")==true) {
            if(courseManagement.has("course_quantity_blocker")) return rejectDecision(symbol,"COURSE_PREVIOUS_EXACT_STAGE_FILL_UNVERIFIED")
            val context=williamsCourseActiveContext(waveHierarchyFor(symbol),direction,courseManagement.getLong("course_origin_at")) ?: return
            val targetStage=williamsCourseNextStage(courseManagement.getString("course_stage"),context.getString("phase"),true,
                context.optDouble("w3_to_w1_ratio",Double.NaN)) ?: return
            val exact=williamsCourseStageQuantity(courseManagement.opt("course_unit_quantity"),courseManagement.getString("course_stage"),
                targetStage,owner.getString("confirmed_position_qty"),rules.step,rules.marketStep,quantity,
                context.optDouble("w3_to_w1_ratio",Double.NaN))
            if(exact.optString("status")!="EXACT_COURSE_QUANTITY") return rejectDecision(symbol,exact.getString("reason"))
            if(exact.getString("action")!="ADD") return rejectDecision(symbol,"COURSE_ADDITION_MUST_INCREASE_OWNED_STAGE")
            quantity=exact.getString("quantity").toDouble()
            setup.put("course_target_stage",targetStage).put("course_target_quantity",exact.getString("target_quantity"))
                .put("course_exact_quantity",exact)
        }
        if(!quantity.isFinite() || quantity<=0) return
        if(profile in williamsExecutionProfiles) setup.put("book_h1_entry",williamsBookH1Proof(
            signal.signalId,direction,signal.type,profile,signal.signalBarTimeMs,
            (if(market) signal.triggerPrice else fmtPrice(price,rules.tick).toDouble()),
            (if(direction=="LONG") normalizePrice(signal.protectivePrice,rules.tick)
                else normalizeTriggerPrice(signal.protectivePrice,rules.tick)),
            rules.tick,parentId,stop,signal.executionSemantics,if(market) signal.triggerPrice else 0.0))
        val clientId=additionClientId(signal)
        if((0 until all.length()).any { all.optJSONObject(it)?.optString("client_id")==clientId }) return
        val plan=NativeFuturesCampaignCoordinator.EntryPlan(symbol,
            NativeFuturesCampaignCoordinator.Direction.valueOf(direction),
            if(market) NativeFuturesCampaignCoordinator.EntryKind.MARKET else NativeFuturesCampaignCoordinator.EntryKind.STOP,
            fmtQty(quantity,rules.decimals),fmtPrice(price,rules.tick),owner.getString("protective_stop"),clientId,risk,
            signalType=signal.type,signalBarTimeMs=signal.signalBarTimeMs,signalReason=signal.reason,leverage=leverage,
            strategyProfile=profile,entryClientId=parentId,executionSemantics=signal.executionSemantics,
            referenceClose=if(market) signal.triggerPrice else 0.0,setupContext=setup.toString(),signalId=signal.signalId)
        // Add-ons increase exposure too: require current signed account/STOP
        // evidence OUTSIDE the durable mutation Door, not an old H1 snapshot.
        if (!refreshSignedProofForEntryIfNeeded(symbol,"ADD_ON_PREFLIGHT")) return
        if (!executionReady()) return rejectDecision(symbol,
            "ADD_ON_SIGNED_ACCOUNT_OR_STOP_GATE_CHANGED")
        // Normal signal invalidation is not an unknown Binance mutation.
        // Use a no-mutation rejection for deterministic read-only vetoes;
        // network/SQLite exceptions and uncertain POST outcomes remain latched.
        fun safeAddOnReadOnlyVeto(reason: String): JSONObject = JSONObject()
            .put("accepted",false).put("safe_rejection",true)
            .put("mutation_attempted",false).put("order_mutation_attempted",false)
            .put("blocker",reason)
        val addResult=withCampaignMutation(symbol,"WILLIAMS_CAMPAIGN_ADDITION") {
            val submitNow=futuresMarketData.exchangeNowMs()
            if (!williamsProfileAllowsSource(williamsProfile,profile))
                return@withCampaignMutation safeAddOnReadOnlyVeto("ADDITION_SOURCE_PROFILE_CHANGED_BEFORE_SUBMISSION")
            if (!entryTimePolicy.allows(submitNow))
                return@withCampaignMutation safeAddOnReadOnlyVeto("ENTRY_TIME_POLICY_BLOCKED_BEFORE_ADDITION")
            check(checkFuturesDailyLoss()) { "DAILY_LOSS_OR_EQUITY_BASELINE_BLOCKED_BEFORE_ADDITION: "+lastError }
            val currentH1=fetchCandles(symbol,"1h",220)
            if(!canonicalAlligatorWarmupReady(currentH1.size))
                return@withCampaignMutation safeAddOnReadOnlyVeto("H1_ALLIGATOR_WARMUP_INSUFFICIENT")
            val fresh=editionCampaignSignals(symbol,currentH1,"1h",rules.tick,profile)
            if (fresh.none { it.signalId==signal.signalId && it.triggerPrice==signal.triggerPrice })
                return@withCampaignMutation safeAddOnReadOnlyVeto("ADDITION_H1_FORMATION_INVALIDATED_BEFORE_POST")
            val closedAddH1=currentH1.filter { it.t>0 && it.t+WILLIAMS_H1_MS<=submitNow }
                .map { WilliamsWaveBar(it.t,it.o,it.h,it.l,it.c,it.v) }
            val addHistoryError=williamsClosedH1HistoryBlocker(closedAddH1,submitNow)
            if(addHistoryError!=null || !validWilliamsEditionBars(closedAddH1))
                return@withCampaignMutation safeAddOnReadOnlyVeto(addHistoryError ?: "H1_OHLC_UNVERIFIED")
            if(!market) {
                val current=futuresMarketData.price(symbol)
                if (!(if(direction=="LONG") current<price else current>price))
                    return@withCampaignMutation safeAddOnReadOnlyVeto("ADDITION_H1_TRIGGER_ALREADY_CONSUMED")
            }
            // Final H1/sizing checks can consume the original signed TTL.
            // No entry-intent audit or Binance POST if less than 20s remains.
            if (!entrySignedProofHasPreIntentHeadroom(lastRestReconcileMs,System.currentTimeMillis())) {
                return@withCampaignMutation JSONObject()
                    .put("accepted",false).put("safe_rejection",true)
                    .put("mutation_attempted",false).put("order_mutation_attempted",false)
                    .put("entry_signed_refresh_required",true)
                    .put("blocker","ADD_ON_SIGNED_PROOF_HEADROOM_UNSAFE_BEFORE_INTENT")
            }
            futuresCampaignCoordinator.submitPendingEntry(plan)
        }
        lastOrder=addResult
        if (addResult.optBoolean("entry_signed_refresh_required",false)) {
            // Door is now released. Reconcile the actual account, then perform
            // a fresh full H1 scan; never reuse the old add-on signal.
            if (refreshSignedProofForEntryIfNeeded(symbol,"ADD_ON_AFTER_SAFE_DEFER"))
                scanRetryAfterReconciliation=true
        }
        if (addResult.optBoolean("accepted",false)) {
            // A truly accepted add-on must block any further exposure until
            // signed position/entry/STOP reconciliation completes.
            lastRestReconcileMs=0L
            reconcileRequired=true
            persistSafetyFlag("reconcile_required",true)
        } else {
            // The mutation wrapper already latches unresolved/uncertain
            // outcomes. A proven zero-mutation safe rejection must NOT poison
            // the already protected parent with an artificial safety latch.
            rejectDecision(symbol,addResult.optString("blocker","ADD_ON_UNVERIFIED"))
        }
    }

    /**
     * Renew only expiring/expired signed account evidence for a confirmed
     * candidate. Never do this INSIDE withCampaignMutation: a full account-wide
     * reconciliation may itself replace/cancel a protective STOP and must own
     * that Execution Door alone. Connection/paused/kill barriers are immutable.
     */
    private fun refreshSignedProofForEntryIfNeeded(symbol: String, stage: String): Boolean {
        if (!entrySignedProofNeedsRefresh(lastRestReconcileMs,System.currentTimeMillis()))
            return true
        if (!running || paused || reconcileRequired || killLatched ||
            !userStreamConnected || userStreamSyncRequired) {
            rejectDecision(symbol,"PRE_ENTRY_SIGNED_REFRESH_UNAVAILABLE_$stage: runtime/private-stream safety blocker")
            return false
        }
        if (futuresReconciliationRunning || futuresStreamReconcileRunning) {
            // The already-in-flight owner has sole mutation authority. Once
            // it completes, re-read the H1 signal from fresh closed bars.
            scanRetryAfterReconciliation = true
            rejectDecision(symbol,"PRE_ENTRY_SIGNED_REFRESH_DEFERRED_$stage: signed REST already running")
            return false
        }
        val result=runCatching {
            reconcileFuturesThroughDoor("WILLIAMS_PRE_ENTRY_SIGNED_REFRESH")
        }.getOrElse { failure ->
            rejectDecision(symbol,"PRE_ENTRY_SIGNED_REFRESH_FAILED_$stage: "+
                (failure.message ?: failure.javaClass.simpleName))
            return false
        }
        if (!result.optBoolean("ok",false)) {
            if (result.optBoolean("deferred_to_active_reconciliation",false))
                scanRetryAfterReconciliation = true
            rejectDecision(symbol,"PRE_ENTRY_SIGNED_REFRESH_BLOCKED_$stage: "+
                result.optString("blocker","no fresh signed account/STOP proof"))
            return false
        }
        val fresh=signedFuturesReconciliationFresh(lastRestReconcileMs,System.currentTimeMillis())
        if (!fresh || !userStreamConnected || userStreamSyncRequired) {
            rejectDecision(symbol,"PRE_ENTRY_SIGNED_REFRESH_NOT_CURRENT_$stage: socket generation or signed baseline changed")
            return false
        }
        // Success is only proof of completed reconciliation. It NEVER waives
        // the final native coordinator, risk, STOP, price or transport checks.
        runCatching { auditStore.recordCockpitEvent(
            "ENTRY_PREFLIGHT",symbol,state="SIGNED_RECONCILED",
            detail="stage=$stage; exchange_snapshot_started_at_ms=$lastRestReconcileMs; no entry authority assumed"
        ) }
        return true
    }

    private fun candidateHistoryCurrent(candidate:BaseAnalysis):Boolean = runCatching {
        if (!futuresMarketData.clockSnapshot().optBoolean("fresh",false)) return@runCatching false
        val now=futuresMarketData.cachedExchangeNowMs()
        if(!canonicalAlligatorWarmupReady(candidate.candles.size)) return@runCatching false
        val durable=durableWorkingHistory(candidate.symbol,"1h",WILLIAMS_ALLIGATOR_WARMUP_BARS)
        if(!canonicalAlligatorWarmupReady(durable.candles.size)) return@runCatching false
        scannerCandidateHistoryVerified(candidate.candles,durable.candles,durable.continuous,
            candleSeriesCurrent(durable.candles,"1h",now),
            historyStore.indicatorCacheRevision(candidate.symbol,"1h")==durable.revision)
    }.getOrDefault(false)

    private fun executionReadyForCandidate(candidate:BaseAnalysis):Boolean =
        executionReadyWithHistory(candidateHistoryCurrent(candidate))

    private fun submitNativeFuturesCampaignEntry(candidate: BaseAnalysis) {
        try { submitNativeFuturesCampaignEntryChecked(candidate) } catch(failure:Exception) {
            rejectDecision(candidate.symbol,failure.message ?: failure.javaClass.simpleName)
            throw failure
        }
    }
    private fun submitNativeFuturesCampaignEntryChecked(candidate: BaseAnalysis) {
        val symbol=candidate.symbol
        // The operator-directed mode suppresses automatic direction selection even
        // when this scan began before the mode was armed.
        if (forceTestnetMode) return rejectDecision(symbol,"OPERATOR_DIRECTION_MODE_ACTIVE")
        // Explicit user policy gates new exposure only; ALWAYS is the default.
        // Position protection/management and explicit exits remain active 24/7.
        if (!candidate.campaignReady) return rejectDecision(symbol,"H1_CANDIDATE_NOT_READY: "+candidate.reason)
        // During a long scan signed REST can age beyond 90s. A real TC2
        // candidate must be given a fresh account/STOP reconciliation before
        // rejecting it as stale; all existing admission checks still apply.
        if (!refreshSignedProofForEntryIfNeeded(symbol,"CANDIDATE")) return
        if (!executionReadyForCandidate(candidate)) return rejectDecision(symbol,
            "RUNTIME_OR_CAMPAIGN_NOT_READY: running=$running; paused=$paused; reconcile=$reconcileRequired; "+candidate.reason)
        val sessionClockMs = runCatching { futuresMarketData.exchangeNowMs() }.getOrElse { failure ->
            lastError = "FUTURES_SESSION_CLOCK_UNAVAILABLE: " +
                (failure.message ?: failure.javaClass.simpleName)
            return rejectDecision(symbol,lastError ?: "ENTRY_GATE_BLOCKED")
        }
        if (!entryTimePolicy.allows(sessionClockMs)) {
            lastError = "ENTRY_TIME_POLICY_BLOCKED: "+entryTimePolicy.toJson()+"; protection and exits remain active"
            return rejectDecision(symbol,lastError ?: "ENTRY_GATE_BLOCKED")
        }

        // Re-check daily equity immediately before the exchange mutation. If the account
        // or loss baseline becomes unknown at this point, fail closed for this entry.
        val dailyLossAllowsEntry = runCatching { checkFuturesDailyLoss() }.getOrElse { failure ->
            paused = true
            // Unknown risk information blocks entries, NOT the read-only
            // and protective monitor. Keep the user's auto-run opt-in intact.
            prefs.edit().putBoolean("risk_daily_baseline_auto_paused", true).commit()
            lastError = "FUTURES_DAILY_LOSS_CHECK_FAILED: " +
                (failure.message ?: failure.javaClass.simpleName)
            false
        }
        if (!dailyLossAllowsEntry) return rejectDecision(symbol,"DAILY_LOSS_OR_EQUITY_BASELINE_BLOCKED: "+lastError)
        if (!executionReadyForCandidate(candidate) || !candidate.campaignReady) return rejectDecision(symbol,"RUNTIME_OR_CAMPAIGN_NOT_READY: running=$running; paused=$paused; reconcile=$reconcileRequired; "+candidate.reason)
        // TC2 submits deferred STOP_MARKET entries: the exchange executes
        // only after its future CONTRACT_PRICE breakout. Present bid/ask cannot
        // predict that future book and must not veto the H1 STOP placement.
        // Immediate MARKET entries remain subject to executable quote checks
        // after the selected signal has been classified below.
        val existing=futuresCampaignCoordinator.intentsSnapshot()
        val owned=latestEntryIntentIndex(existing,symbol)?.let { existing.optJSONObject(it) }
        if(owned!=null && campaignLifecycleStatus(owned)=="OPEN_PROTECTED") {
            submitNativeFuturesAddition(candidate,owned)
            return
        }
        if(williamsProfile!=williamsUnifiedProfile && !williamsVerifiedNewRiskSource(williamsProfile)) {
            return rejectDecision(symbol,"SOURCE_OBSERVATION_ONLY: selected source lifecycle not enabled")
        }
        // Keep both directional hypotheses until D1/H4 context is known. Picking
        // the newest signal before applying the directional macro veto caused a
        // valid opposite-side alternative to be discarded prematurely.
        val contextNow = futuresMarketData.exchangeNowMs()
        fun profitReentry(signal:CampaignSignalN)=signal.strategyProfile==williamsNtdProfile &&
            williamsNtdReentryEligible(owned,symbol,campaignSignalDirection(signal.type).orEmpty(),signal.signalBarTimeMs)
        val freshSignals = candidate.campaignSignals.filter {
            williamsVerifiedNewRiskSource(it.strategyProfile) &&
                williamsProfileAllowsSource(williamsProfile,it.strategyProfile) &&
                (it.role=="ENTRY" || profitReentry(it)) &&
                (it.executionSemantics=="STOP_ENTRY" || profitReentry(it) && it.executionSemantics=="MARKET_ON_CLOSE" &&
                    williamsMarketOnCloseReason(it.signalBarTimeMs,3_600_000L,contextNow,it.triggerPrice,futuresMarketData.markPrice(symbol))==null) &&
                williamsH1SignalTimeEligible(it.signalBarTimeMs,it.type,it.strategyProfile,contextNow) &&
                !williamsH1ParentAlreadyFilled(existing,it.signalId,it.type,it.signalBarTimeMs) &&
                    williamsTc2TerminalSignalBlocker(existing,it.signalId)==null
        }
        if (freshSignals.isEmpty()) {
            lastError = "WILLIAMS_NO_ELIGIBLE_H1_FORMATION: $symbol"
            return rejectDecision(symbol,lastError ?: "ENTRY_GATE_BLOCKED")
        }

        // Project D1/H4 risk/context policy; execution uses the native H1 book trigger.
        val d1BarMs = frameSeconds("1d") * 1000L
        val h4BarMs = frameSeconds("4h") * 1000L
        val d1 = runCatching { fetchCandles(symbol,"1d",90) }.getOrDefault(emptyList())
            .filter { it.t>0L && it.t+d1BarMs<=contextNow }
        val h4 = runCatching { fetchCandles(symbol,"4h",120) }.getOrDefault(emptyList())
            .filter { it.t>0L && it.t+h4BarMs<=contextNow }
        fun htfProven(bars:List<CandleN>,frameMs:Long):Boolean =
            bars.size>=45 && bars.zipWithNext().all { (a,b) -> b.t-a.t==frameMs } &&
                contextNow-(bars.last().t+frameMs) in 0 until frameMs
        val d1Proven=htfProven(d1,d1BarMs)
        val h4Proven=htfProven(h4,h4BarMs)
        if((!d1Proven || !h4Proven) && freshSignals.any {
            williamsInitialHigherFrameHistoryRequired(it.strategyProfile)
        }) return rejectDecision(symbol,"HTF_HISTORY_UNVERIFIED_FOR_LEGACY_SOURCE: D1=$d1Proven; H4=$h4Proven")
        // An unverified higher timeframe must NEVER be silently interpreted
        // as neutral/confirmed market structure. The H1 TC2 source requires
        // no independent D1/H4 confirmation; mark both observations UNKNOWN.
        val d1Line=if(d1Proven) alligator(d1,d1.lastIndex) else null
        val h4Line=if(h4Proven) alligator(h4,h4.lastIndex) else null
        val d1Bull=d1Line!=null && d1Line.lips>d1Line.teeth && d1Line.teeth>d1Line.jaw &&
            d1.last().c>d1Line.lips && ao(d1,d1.lastIndex)>0.0
        val d1Bear=d1Line!=null && d1Line.lips<d1Line.teeth && d1Line.teeth<d1Line.jaw &&
            d1.last().c<d1Line.lips && ao(d1,d1.lastIndex)<0.0
        val h4Bull=h4Line!=null && h4Line.lips>h4Line.teeth && h4Line.teeth>h4Line.jaw &&
            h4.last().c>h4Line.lips && ao(h4,h4.lastIndex)>0.0
        val h4Bear=h4Line!=null && h4Line.lips<h4Line.teeth && h4Line.teeth<h4Line.jaw &&
            h4.last().c<h4Line.lips && ao(h4,h4.lastIndex)<0.0
        fun htfEvidence(frame:String,bars:List<CandleN>,line:TripleValues?,proven:Boolean):JSONObject =
            JSONObject().put("frame",frame).put("status",if(proven && line!=null) "PROVEN_CONTEXT" else "UNKNOWN")
                .put("closed_bar_count",bars.size).apply {
                    if(proven && line!=null) {
                        put("bar_time_ms",bars.last().t).put("close",bars.last().c)
                        put("ao",ao(bars,bars.lastIndex)).put("jaw",line.jaw)
                            .put("teeth",line.teeth).put("lips",line.lips)
                    } else {
                        put("reason","MISSING_GAPPED_OR_STALE_HTF_HISTORY")
                    }
                }
        check(executionStore.writeState("decision_context_"+symbol,JSONObject()
            .put("observed_at_ms",contextNow)
            .put("d1",htfEvidence("1d",d1,d1Line,d1Proven))
            .put("h4",htfEvidence("4h",h4,h4Line,h4Proven))
            .put("d1_bull",if(d1Proven) d1Bull else JSONObject.NULL)
            .put("d1_bear",if(d1Proven) d1Bear else JSONObject.NULL)
            .put("h4_bull",if(h4Proven) h4Bull else JSONObject.NULL)
            .put("h4_bear",if(h4Proven) h4Bear else JSONObject.NULL).toString())) {
            "H1_CONTEXT_EVIDENCE_NOT_DURABLE"
        }
        // Apply D1/H4 context before choosing between fresh confirmed H1 hypotheses.
        // H4-aligned context ranks before a reversal; signal recency breaks ties.
        val lastH1Index = candidate.candles.lastIndex
        val lastClosedAo = ao(candidate.candles, lastH1Index)
        val lastClosedAc = exactAcAt(candidate.candles,lastH1Index)
        fun nativeRank(type: String): Double = nativeDirectionalHeuristicRank(
            signalType = type,
            waveDirection = candidate.wave.direction,
            wavePosition = candidate.wave.position,
            exhaustionRisk = candidate.wave.exhaustionRisk,
            bullishAlligator = candidate.wave.alligatorBullish,
            bearishAlligator = candidate.wave.alligatorBearish,
            ao = lastClosedAo, ac = lastClosedAc,
            bearishDivergence = candidate.wave.aoBearishDivergence,
            bullishDivergence = candidate.wave.aoBullishDivergence
        )
        val hierarchy = runCatching { waveHierarchyFor(symbol) }.getOrNull()
        val corrections = freshSignals.associate { signal -> signal.signalId to runCatching {
            hierarchy?.let { williamsCorrectionEntryContext(it,
                campaignSignalDirection(signal.type).orEmpty(),signal.signalBarTimeMs,signal.type) }
                ?: WilliamsCorrectionContext()
        }.getOrDefault(WilliamsCorrectionContext()) }
        // TC2 chapter 12 explicitly accepts any of WM1, WM2, WM3 as the
        // first presenting H1 entry. Older D1/H4 blanket trend veto wrongly
        // blocked initial H1 Super AO/fractal when a higher timeframe had not
        // yet turned. Keep D1/H4 as context/ranking evidence, not mandatory
        // confirmation. Final H1 proof, ownership, stop and risk gates remain.
        fun contextRank(signal: CampaignSignalN): Int = williamsBookInitialContextRank(
            signal.strategyProfile,signal.type,d1Bull,d1Bear,h4Bull,h4Bear,
            signal.strategyProfile!=williamsTc2Profile && corrections[signal.signalId]?.allowed == true)
        // Retain full correction evidence without turning its provisional price
        // grammar or observer failure into authorization or refusal of new exposure.
        val congestionBars=candidate.candles.map { WilliamsWaveBar(it.t,it.o,it.h,it.l,it.c,it.v) }
        runCatching {
            val observations=JSONArray(freshSignals.map { signal ->
                JSONObject().put("signal_id",signal.signalId)
                    .put("report",williamsTc2CongestionObservation(congestionBars,contextNow,
                        signal.type,campaignSignalDirection(signal.type).orEmpty(),signal.triggerPrice))
                    .put("new_tc2_entry_blocker",JSONObject.NULL)
            })
            executionStore.writeState("decision_tc2_congestion_"+symbol,JSONObject()
                .put("as_of",contextNow).put("policy",WILLIAMS_TC2_CONGESTION_OBSERVATION_POLICY)
                .put("signals",observations).toString())
        }
        val allowedSignals = freshSignals.filter { signal -> contextRank(signal)>0 }
        // Opposite hypotheses compete by their known H1 time and context.
        // Do not block an earlier valid TC2 signal because a later opposite
        // signal exists. Re-anchor ownership still pins a replacement.
        val storedReanchor = executionStore.readState("tc2_fractal_reanchor_$symbol")
            ?.let { runCatching { JSONObject(it) }.getOrNull() }
        // A crash between CANCEL and its terminal journal write must never
        // turn a replacement hint into new-order authority. Resolve the exact
        // old client id against the freshly reconciled coordinator first.
        if(storedReanchor?.optString("phase")=="CANCEL_REQUESTED") {
            val old=(0 until existing.length()).mapNotNull { existing.optJSONObject(it) }
                .singleOrNull { it.optString("client_id")==storedReanchor.optString("old_client_id") }
            if(old==null || exchangeOrderStatus(old) !in setOf("CANCELED","CANCELLED","EXPIRED","EXPIRED_IN_MATCH","REJECTED") ||
                old.optString("cancel_reconciled_status")!=exchangeOrderStatus(old) ||
                old.optString("position_observed_after_cancel").toBigDecimalOrNull()?.signum()!=0 ||
                old.optLong("fill_observed_at_ms",0L)>0L ||
                campaignLifecycleStatus(old)!="CLOSED_OR_STOPPED")
                return rejectDecision(symbol,"FRACTAL_REANCHOR_OLD_CANCEL_UNCONFIRMED")
            storedReanchor.put("phase","CANCEL_CONFIRMED")
            check(executionStore.writeState("tc2_fractal_reanchor_$symbol",storedReanchor.toString())) {
                "FRACTAL_REANCHOR_CANCEL_RECOVERY_NOT_DURABLE"
            }
        }
        val reanchorLock = if(storedReanchor?.optString("phase")=="CANCEL_CONFIRMED") {
            val direction=storedReanchor.optString("direction")
            val signalAt=storedReanchor.optLong("signal_bar_time_ms")
            val reanchorCandidates=JSONArray(candidate.campaignSignals.map { candidateSignal ->
                JSONObject().put("signal_id",candidateSignal.signalId)
                    .put("type",candidateSignal.type)
                    .put("strategy_profile",candidateSignal.strategyProfile)
                    .put("role",candidateSignal.role)
                    .put("execution_semantics",candidateSignal.executionSemantics)
                    .put("signal_bar_time_ms",candidateSignal.signalBarTimeMs)
                    .put("formation_at_ms",candidateSignal.formationAtMs)
                    .put("trigger_price",candidateSignal.triggerPrice)
                    .put("protective_price",candidateSignal.protectivePrice)
            })
            val newerConfirmed=latestConfirmedTc2FractalId(
                direction,signalAt,reanchorCandidates,contextNow
            )
            val closedH1=candidate.candles.filter {
                it.t>0L && it.t+WILLIAMS_H1_MS<=contextNow
            }.map { WilliamsWaveBar(it.t,it.o,it.h,it.l,it.c,it.v) }
            val retirement=tc2ReanchorTargetRetirementReason(
                direction,storedReanchor.optString("signal_id"),signalAt,
                storedReanchor.optDouble("trigger_price",Double.NaN),
                storedReanchor.optDouble("protective_price",Double.NaN),
                closedH1,contextNow,newerConfirmed
            )
            if(retirement!=null) {
                check(executionStore.writeState("tc2_fractal_reanchor_$symbol","")) {
                    "FRACTAL_REANCHOR_TARGET_RETIREMENT_NOT_DURABLE"
                }
                runCatching {
                    auditStore.recordCockpitEvent(
                        "FRACTAL_REANCHOR",symbol,direction,"TARGET_RETIRED",retirement
                    )
                }
                null
            } else storedReanchor
        } else storedReanchor
        // A previously confirmed cancellation pins the next attempt to its
        // exact new fractal. It must never fall back to a stale higher WM1/WM2.
        val selectableSignals = if (reanchorLock!=null) {
            allowedSignals.filter { signal ->
                signal.type in setOf("FRACTAL","SHORT_FRACTAL") &&
                    signal.strategyProfile==williamsTc2Profile &&
                    reanchorLock.optString("direction")==
                        campaignSignalDirection(signal.type) &&
                    reanchorLock.optString("signal_id")==signal.signalId &&
                    reanchorLock.optLong("recorded_at_ms") in 1L..contextNow
            }
        } else allowedSignals
        if(reanchorLock!=null && selectableSignals.isEmpty()) {
            return rejectDecision(symbol,"FRACTAL_REANCHOR_TARGET_NOT_CURRENTLY_VALID: no fallback to old level")
        }
        // Retired M15 cancel fences must not veto H1 book entries. The
        // separate TC2 H1 re-anchor fence still protects replacement orders.
        // Only one STOP is submitted. The same-direction nearest level is
        // the first attainable boundary; retain the complete source pool for
        // audit and subsequent re-anchor. Opposite-direction selection still
        // uses the legacy single-order arbitration; no atomic OCO is claimed.
        val directionHeads=williamsPendingStopHeads(selectableSignals,
            { campaignSignalDirection(it.type).orEmpty() }, { it.triggerPrice }, { it.signalId })
        val selection = williamsSelectChronologicalEntry(
            directionHeads, { it.signalBarTimeMs }, { contextRank(it) },
            { nativeRank(it.type) }, { campaignSignalDirection(it.type).orEmpty() }, { it.signalId })
        val baseline = selection.first ?: run {
            lastError = selection.second.ifBlank { "WILLIAMS_NO_BOOK_ELIGIBLE_H1_SIGNAL" }
            return rejectDecision(symbol,lastError ?: "ENTRY_GATE_BLOCKED")
        }
        // TC2 H1 WM3: a newer CONFIRMED same-side fractal supersedes an
        // older pivot. Previous code preferred the oldest pending fractal and
        // only re-anchored when the new trigger was still beyond current price.
        // If the newer breakout had already happened, that condition silently
        // resurrected the OLD BNBUSDT 670.53 level (diag #13, 2026-11-12).
        // The new level must instead be examined by the existing closed+RAW
        // H1 trigger-consumption door. If already crossed, REJECT the entry;
        // never fall back to the older level or open a MARKET order.
        val latestFractalId = if(reanchorLock==null &&
            baseline.strategyProfile==williamsTc2Profile &&
            baseline.type.removePrefix("SHORT_").removePrefix("LONG_")=="FRACTAL") {
            latestConfirmedTc2FractalId(campaignSignalDirection(baseline.type).orEmpty(),
                baseline.signalBarTimeMs,JSONArray(candidate.campaignSignals.filter { possible ->
                    possible.strategyProfile==williamsTc2Profile &&
                        possible.role=="ENTRY" && possible.executionSemantics=="STOP_ENTRY" &&
                        williamsProfileAllowsSource(williamsProfile,possible.strategyProfile) &&
                        williamsH1SignalTimeEligible(possible.signalBarTimeMs,possible.type,
                            possible.strategyProfile,contextNow)
                }.map { candidateSignal ->
                    JSONObject().put("signal_id",candidateSignal.signalId)
                        .put("type",candidateSignal.type)
                        .put("strategy_profile",candidateSignal.strategyProfile)
                        .put("role",candidateSignal.role)
                        .put("execution_semantics",candidateSignal.executionSemantics)
                        .put("signal_bar_time_ms",candidateSignal.signalBarTimeMs)
                        .put("formation_at_ms",candidateSignal.formationAtMs)
                        .put("trigger_price",candidateSignal.triggerPrice)
                        .put("protective_price",candidateSignal.protectivePrice)
                }),contextNow)
        } else null
        val newestFractal = latestFractalId?.let { id ->
            selectableSignals.singleOrNull { it.signalId==id }
        }
        if(latestFractalId!=null && newestFractal==null) {
            return rejectDecision(symbol,
                "TC2_NEWER_CONFIRMED_WM3_INELIGIBLE_NO_OLD_FALLBACK: "+
                "H1_ADMISSION_NOT_PROVEN")
        }
        val signal = newestFractal ?: baseline
        if(newestFractal!=null) runCatching { auditStore.recordCockpitEvent(
            "FRACTAL_REANCHOR",symbol,campaignSignalDirection(signal.type).orEmpty(),"NO_EXISTING_ORDER",
            "old="+baseline.signalId+" @"+baseline.triggerPrice+
                "; newest confirmed WM3="+signal.signalId+" @"+signal.triggerPrice+
                "; raw H1 breakout-consumption preflight required; never rearm after breakout") }
        val correction = corrections[signal.signalId] ?: WilliamsCorrectionContext()
        val direction = when (campaignSignalDirection(signal.type)) {
            "LONG" -> NativeFuturesCampaignCoordinator.Direction.LONG
            "SHORT" -> NativeFuturesCampaignCoordinator.Direction.SHORT
            else -> {
                lastError = "WILLIAMS_SIGNAL_DIRECTION_UNKNOWN: refusing to default an unknown signal to LONG for $symbol"
                return
            }
        }

        // The selected book source and closed H1 bars authorize the entry.
        // No M15 candle, fractal or M15 re-anchor is required.
        val entries = futuresCampaignCoordinator.intentsSnapshot()
        if(williamsH1ParentAlreadyFilled(entries,signal.signalId,signal.type,signal.signalBarTimeMs))
            return rejectDecision(symbol,"H1_PARENT_ALREADY_FILLED: no repeated initial entry")
        val retryGeneration=williamsBookH1RetryGeneration(entries,signal.signalId)
            ?: return rejectDecision(symbol,"H1_PRIOR_ATTEMPT_FILL_OR_CANCELLATION_UNVERIFIED")
        val clientId = williamsBookH1ClientId(symbol,signal.signalId,retryGeneration)
        if ((0 until entries.length()).any { entries.optJSONObject(it)?.optString("client_id") == clientId })
            return rejectDecision(symbol,"FORMATION_ALREADY_ADMITTED: "+clientId)
        val currentH1=fetchCandles(symbol,"1h",220)
        if(williamsBookH1TriggerConsumed(direction.name,signal.signalBarTimeMs,signal.triggerPrice,
                contextNow,currentH1.map { WilliamsWaveBar(it.t,it.o,it.h,it.l,it.c,it.v) }))
            return rejectDecision(symbol,"H1_BOOK_TRIGGER_ALREADY_CONSUMED: no late return to old breakout")
        val closedH1=currentH1.filter { it.t>0 && it.t+WILLIAMS_H1_MS<=contextNow }
        val h1Teeth=williamsBookH1ActivationTeeth(closedH1.map { WilliamsWaveBar(it.t,it.o,it.h,it.l,it.c,it.v) },contextNow)
        williamsBookFractalTeethBlocker(signal.type,direction.name,signal.triggerPrice,h1Teeth,symbolFilters(symbol).tick)?.let {
            return rejectDecision(symbol,it)
        }

        val exchangePositions = futuresCampaignCoordinator.positionsSnapshot()
        val openPositions = (0 until exchangePositions.length()).map { index ->
            val row = exchangePositions.optJSONObject(index)
                ?: throw IllegalStateException("Malformed Binance Futures position row during entry scan")
            val amount = row.optString("positionAmt").toDoubleOrNull()
                ?: throw IllegalStateException("Malformed Binance Futures position amount during entry scan")
            row to amount
        }.filter { (_, amount) -> kotlin.math.abs(amount) > 0.0 }.map { it.first }
        val slotBlocker = futuresPositionSlotBlocker(
            symbol = symbol,
            openPositionSymbols = openPositions.map { it.optString("symbol") },
            intents = entries,
            maxPositions = maxOpenPositions
        )
        if (slotBlocker != null) {
            lastError = slotBlocker
            return rejectDecision(symbol,lastError ?: "ENTRY_GATE_BLOCKED")
        }

        val riskUsed = (0 until entries.length()).mapNotNull { entries.optJSONObject(it) }.sumOf { intent ->
            if (intent.optString("intent_role", "ENTRY") == "ENTRY" && isEntryCampaignReserved(intent,entries)) {
                // Missing/corrupt risk is not zero risk. Reserve the full portfolio cap
                // conservatively so a damaged journal can never authorize excess exposure.
                conservativeRiskReservation(
                    futuresCampaignReservedRisk(intent,entries),
                    maxTotalRiskPct
                )
            } else 0.0
        }.coerceAtMost(maxTotalRiskPct)
        val initialCap=if(signal.strategyProfile==williamsTc2Profile)
            williamsTc2InitialUnitRisk(campaignInitialRiskPct,campaignRiskLimitPct,maxRiskPerTradePct)
            else campaignInitialRiskPct
        val riskPct = min(initialCap, min(maxRiskPerTradePct, maxTotalRiskPct - riskUsed))
        if (riskPct <= 0.0) return rejectDecision(symbol,"PORTFOLIO_RISK_EXHAUSTED: used=$riskUsed; limit=$maxTotalRiskPct")
        val account = futuresCampaignCoordinator.accountSnapshot()
        val parsedAccount = parseFuturesAccountSnapshot(account) ?: run {
            updateCachedFuturesAccount(account)
            lastError = restAccountLastError ?: "Futures account snapshot is invalid"
            return rejectDecision(symbol,lastError ?: "ENTRY_GATE_BLOCKED")
        }
        val equity = parsedAccount.equityUsdt
        val available = parsedAccount.availableUsdt
        if (!futuresAccountFundedForEntry(available, equity)) return rejectDecision(symbol,"ACCOUNT_FUNDS_NOT_PROVEN")
        val mark = futuresMarketData.markPrice(symbol)
        val rules = symbolFilters(symbol)
        val contractPrice = futuresMarketData.price(symbol)
        // TC2 WM1 / WM2 / WM3 and NTD / Course preserve their H1 book
        // signal bar trigger, independent of any junior execution fractal.
        val marketReentry=profitReentry(signal) && signal.executionSemantics=="MARKET_ON_CLOSE"
        // Only an immediate MARKET execution can be priced against the live
        // bid/ask. For conditional STOP_MARKET the trigger is future last
        // CONTRACT_PRICE; risk/fees/slippage are reserved independently.
        if(marketReentry) {
            val quote = runCatching { futuresMarketData.topOfBook(symbol) }.getOrElse { failure ->
                lastError = "FUTURES_ENTRY_TOP_OF_BOOK_FAILED: $symbol: " +
                    (failure.message ?: failure.javaClass.simpleName)
                return rejectDecision(symbol,lastError ?: "ENTRY_GATE_BLOCKED")
            }
            val blocker = futuresEntryQuoteBlocker(
                NativeFuturesCampaignCoordinator.EntryKind.MARKET,quote.first,quote.second,maxSpreadPct)
            if(blocker!=null) return rejectDecision(symbol,blocker)
        }
        val reference=signal.triggerPrice
        val trigger = if(marketReentry) williamsNtdCloseEntryBound(direction.name,reference,rules.tick)
            ?: return rejectDecision(symbol,"NTD_CLOSE_BOUND_UNVERIFIED")
            else if (direction == NativeFuturesCampaignCoordinator.Direction.LONG)
                normalizeTriggerPrice(reference, rules.tick) else normalizePrice(reference, rules.tick)
        var stop = if (direction == NativeFuturesCampaignCoordinator.Direction.LONG)
            normalizePrice(signal.protectivePrice, rules.tick) else normalizeTriggerPrice(signal.protectivePrice, rules.tick)
        if(signal.strategyProfile==williamsCourseProfile) {
            val higher=closedWilliamsWaveBars(fetchCandles(symbol,"6h",100).map { WilliamsWaveBar(it.t,it.o,it.h,it.l,it.c,it.v) },"6h",contextNow)
            val airbag=williamsCourseAirbagStop(direction.name,higher,rules.tick) ?: return rejectDecision(symbol,"REQUIRED_ENTRY_EVIDENCE_UNAVAILABLE")
            val combined=williamsCourseInitialProtection(direction.name,stop,airbag,trigger)
                ?: return rejectDecision(symbol,"COURSE_FORMATION_OR_AIRBAG_ALREADY_INVALIDATED")
            stop=if(direction.name=="LONG") normalizePrice(combined,rules.tick)
                else normalizeTriggerPrice(combined,rules.tick)
        }
        if (trigger <= 0.0 || stop <= 0.0) return rejectDecision(symbol,"INVALID_TRIGGER_OR_STOP")
        if (direction == NativeFuturesCampaignCoordinator.Direction.LONG) {
            if (!marketReentry && trigger <= contractPrice || stop >= trigger) return rejectDecision(symbol,"LONG_TRIGGER_CONSUMED_OR_STOP_INVALID: contract=$contractPrice; trigger=$trigger; stop=$stop")
        } else {
            if (!marketReentry && trigger >= contractPrice || stop <= trigger) return rejectDecision(symbol,"SHORT_TRIGGER_CONSUMED_OR_STOP_INVALID: contract=$contractPrice; trigger=$trigger; stop=$stop")
        }
        val stopFraction = kotlin.math.abs(trigger - stop) / trigger
        if (!stopFraction.isFinite() || stopFraction <= 0.0) return rejectDecision(symbol,"INVALID_STRUCTURAL_RISK_DISTANCE")
        val effectiveLoss = stopFraction + 2.0 * feeBufferPerSidePct + maxSlippagePct
        val maxRiskQuote = equity * riskPct
        val entryLeverage = futuresLeverageSettings.forSymbol(symbol)
        val notional = min(equity * 0.25, min(available * entryLeverage * 0.95, maxRiskQuote / effectiveLoss))
        // STOP_MARKET entries become market executions when triggered. Size them
        // to the common exact increment of LOT_SIZE and MARKET_LOT_SIZE; using
        // LOT_SIZE alone can leave a perfectly valid pending order that Binance
        // rejects or cannot execute when its trigger fires.
        val marketLotEnabled = rules.marketStep.isFinite() && rules.marketStep > 0.0
        val quantityStep = ExecutionMath.commonQuantityStep(rules.step, rules.marketStep)
        val minQuantity = if (marketLotEnabled) max(rules.minQty, rules.marketMinQty) else rules.minQty
        val maxQuantity = if (marketLotEnabled) min(rules.maxQty, rules.marketMaxQty) else rules.maxQty
        var qty = floorStep(notional / trigger, quantityStep)
        val courseInitial=if(signal.strategyProfile==williamsCourseProfile) {
            val context=hierarchy?.let { williamsCourseActiveContext(it,direction.name) }
            if(context?.optString("phase")!="W1") return rejectDecision(symbol,"COURSE_INITIAL_PARENT_CHILD_DEGREE_UNPROVEN")
            val exact=williamsCourseInitialQuantity(qty,rules.step,rules.marketStep)
            if(exact.optString("status")!="EXACT_COURSE_QUANTITY") return rejectDecision(symbol,exact.getString("reason"))
            qty=exact.getString("quantity").toDouble()
            exact
        } else null
        if (!qty.isFinite() || qty < minQuantity || qty > maxQuantity ||
            !ExecutionMath.isMultiple(qty, rules.step) ||
            (marketLotEnabled && !ExecutionMath.isMultiple(qty, rules.marketStep)) ||
            qty * trigger < rules.minNotional || qty * trigger > rules.maxNotional) {
            lastError = "FUTURES_QUANTITY_FILTER_BLOCKED: $symbol quantity does not satisfy LOT_SIZE and MARKET_LOT_SIZE"
            return rejectDecision(symbol,lastError ?: "ENTRY_GATE_BLOCKED")
        }

        val plan = NativeFuturesCampaignCoordinator.EntryPlan(
            symbol = symbol,
            direction = direction,
            kind = if(marketReentry) NativeFuturesCampaignCoordinator.EntryKind.MARKET else NativeFuturesCampaignCoordinator.EntryKind.STOP,
            quantity = fmtQty(qty, rules.decimals),
            entryPrice = fmtPrice(trigger, rules.tick),
            protectiveStop = fmtPrice(stop, rules.tick),
            clientId = clientId,
            riskPct = riskPct,
            signalType = signal.type,
            signalId = signal.signalId,
            reentryOwnerId=if(profitReentry(signal)) owned!!.getString("client_id") else "",
            referenceClose=if(marketReentry) signal.triggerPrice else 0.0,
            leverage = entryLeverage,
            // Only this book-native initial TC2 admission may lower the
            // configured leverage to preserve its actual structural STOP.
            // Add-ons, reversals and manual/observer sources are not opted in.
            allowSafeLeverageFallback = signal.strategyProfile == williamsTc2Profile,
            signalBarTimeMs = signal.signalBarTimeMs,
            signalReason = "BOOK H1 "+signal.reason+"; "+direction.name+
                " stop-entry at H1 signal trigger (no M15 confirmation)",
            tradeMode = if (signal.strategyProfile!=williamsTc2Profile && correction.allowed) "CORRECTION" else "TREND",
            waveContext = if (correction.allowed) correction.toJson().put("observation_only",signal.strategyProfile==williamsTc2Profile).toString() else "",
            strategyProfile=signal.strategyProfile,executionSemantics=signal.executionSemantics,
            setupContext=(runCatching { JSONObject(signal.setupContext) }.getOrDefault(JSONObject()).apply {
                put("parent_execution_semantics",signal.executionSemantics)
                if(signal.strategyProfile==williamsTc2Profile)
                    put("tc2_reverse_pyramid",JSONObject().put("policy",WILLIAMS_TC2_PYRAMID_POLICY))
                put("book_h1_entry",williamsBookH1Proof(signal.signalId,direction.name,
                    signal.type,signal.strategyProfile,signal.signalBarTimeMs,
                    (if(marketReentry) reference else trigger),stop,rules.tick,
                    executionSemantics=signal.executionSemantics,referenceClose=if(marketReentry) reference else 0.0,
                    reentryOwnerId=if(profitReentry(signal)) owned!!.getString("client_id") else ""))
                if(signal.strategyProfile==williamsCourseProfile) {
                    put("course_exact_quantity",courseInitial)
                    hierarchy?.let { williamsCourseActiveContext(it,direction.name) }?.let { context ->
                        put("course_origin_at",context.getLong("origin_at")).put("course_initial_stage",context.getString("phase"))
                        if(!context.isNull("w3_to_w1_ratio")) put("course_w3_to_w1_ratio",context.getDouble("w3_to_w1_ratio"))
                    }
                }
            }).toString()
        )
        runCatching { auditStore.recordCockpitEvent("SIGNAL_RISK", symbol, direction.name, signal.type,
            "${signal.reason}; H1 bar=${signal.signalBarTimeMs}; trigger=$trigger; stop=$stop; qty=$qty; reserved_risk=$riskPct") }
        // Expensive wave, leverage, daily risk and order-filter checks may have
        // consumed most of the original REST freshness budget. Refresh before
        // reserving the durable entry Door, never while a lease is held.
        if (!refreshSignedProofForEntryIfNeeded(symbol,"FINAL_PREFLIGHT")) return
        if (!executionReadyForCandidate(candidate)) return rejectDecision(symbol,
            "PRE_ENTRY_SIGNED_REFRESH_CHANGED_ACCOUNT_OR_EXECUTION_GATE")
        val result = withCampaignMutation(
            symbol = symbol,
            purpose = "WILLIAMS_PENDING_ENTRY"
        ) {
            // This try contains ONLY read-only final signal/market validation.
            // A normal stale H1 signal or a failed read must not be mistaken
            // for an UNKNOWN Binance order mutation by withCampaignMutation.
            // Never catch the coordinator POST below: it may have reached Binance.
            try {
            // A scan may have started just before an operator enabled manual direction.
            // Reject the automatic entry safely instead of trading the opposite side.
            if (forceTestnetMode) {
                return@withCampaignMutation JSONObject()
                    .put("accepted", false)
                    .put("safe_rejection", true)
                    .put("mutation_attempted", false)
                    .put("blocker", "TESTNET_FORCE_MODE_ACTIVE: automatic entries suspended")
            }
            // Revalidate the H1 scenario at the last possible point before mutation.
            // A queued/stale candidate must never survive a slow scan or a door wait.
            require(williamsProfileAllowsSource(williamsProfile,signal.strategyProfile)) {
                "Williams source is no longer enabled after analysis"
            }
            val submitNow = futuresMarketData.exchangeNowMs()
            if (!entryTimePolicy.allows(submitNow)) {
                return@withCampaignMutation JSONObject()
                    .put("accepted", false)
                    .put("safe_rejection", true)
                    .put("mutation_attempted", false)
                    .put("blocker", "ENTRY_TIME_POLICY_BLOCKED: "+entryTimePolicy.toJson()+"")
            }
            require(williamsH1SignalTimeEligible(signal.signalBarTimeMs,signal.type,signal.strategyProfile,submitNow)) {
                "STALE_H1_SCENARIO: signal expired before Futures submission"
            }
            val verifiedParents=h1ContextCampaignSignals(symbol,fetchCandles(symbol,"1h",220),rules.tick)
            check(verifiedParents.any { it.signalId==signal.signalId && it.type==signal.type &&
                abs(it.triggerPrice-signal.triggerPrice)<=rules.tick*.1 &&
                abs(it.protectivePrice-signal.protectivePrice)<=rules.tick*.1 }) {
                "H1_BOOK_SIGNAL_NO_LONGER_VALID: no Futures order submitted"
            }
            val submitH1=fetchCandles(symbol,"1h",220)
            check(marketReentry || !williamsBookH1TriggerConsumed(direction.name,signal.signalBarTimeMs,trigger,
                submitNow,submitH1.map { WilliamsWaveBar(it.t,it.o,it.h,it.l,it.c,it.v) })) {
                "H1_BOOK_BREAKOUT_ALREADY_CONSUMED_BEFORE_SUBMISSION"
            }
            // Regression from 2026-10-25 15:00:00 UTC: Binance can still
            // return the PREVIOUS H1 forming/closed bar during the first
            // milliseconds of a new hour. The final coordinator verifier
            // correctly refuses this, but without a preflight the coordinator
            // has already persisted an ENTRY_PENDING / SUBMISSION_UNKNOWN
            // intent and then latches RECONCILE_REQUIRED even though NO
            // exchange entry request was sent. Check the same raw current bar
            // BEFORE creating an intent or changing exchange leverage.
            // This veto is never permission to bypass the final H1 verifier.
            if (!marketReentry) {
                val rawH1Result=runCatching { futuresMarketData.klines(symbol,"1h",2) }
                val rawH1=rawH1Result.getOrNull()
                val recentBars=runCatching {
                    (0 until (rawH1?.length() ?: 0)).map { idx ->
                        val row=rawH1!!.getJSONArray(idx)
                        WilliamsWaveBar(row.getLong(0),row.getDouble(1),row.getDouble(2),
                            row.getDouble(3),row.getDouble(4),row.getDouble(5))
                    }
                }.getOrDefault(emptyList())
                val gateAt=futuresMarketData.exchangeNowMs()
                val rawBlocker=williamsBookH1ObservedBreakoutBlocker(direction.name,
                    signal.signalBarTimeMs,trigger,gateAt,
                    submitH1.map { WilliamsWaveBar(it.t,it.o,it.h,it.l,it.c,it.v) },recentBars)
                if (rawBlocker!=null) {
                    return@withCampaignMutation JSONObject()
                        .put("accepted",false).put("safe_rejection",true)
                        .put("mutation_attempted",false).put("order_mutation_attempted",false)
                        .put("blocker",if(rawBlocker=="H1_CURRENT_BAR_OBSERVATION_UNVERIFIED")
                            "H1_CURRENT_BAR_NOT_PUBLISHED_YET_DEFER_ENTRY" else rawBlocker)
                        .put("raw_h1_fetch_error",rawH1Result.exceptionOrNull()?.javaClass?.simpleName ?: JSONObject.NULL)
                }
            }
            val submitH1Closed=submitH1.filter { it.t>0 && it.t+WILLIAMS_H1_MS<=submitNow }
            val submitTeeth=williamsBookH1ActivationTeeth(submitH1Closed.map { WilliamsWaveBar(it.t,it.o,it.h,it.l,it.c,it.v) },submitNow)
            check(williamsBookFractalTeethBlocker(signal.type,direction.name,trigger,submitTeeth,rules.tick)==null) {
                "H1_FRACTAL_TEETH_INVALID_BEFORE_SUBMISSION"
            }
            if (signal.strategyProfile!=williamsTc2Profile && correction.allowed) {
                val currentCorrection = williamsCorrectionEntryContext(waveHierarchyFor(symbol,refresh=true),
                    direction.name,signal.signalBarTimeMs,signal.type)
                require(currentCorrection.allowed && currentCorrection.parentId == correction.parentId) {
                    "CORRECTION_CONTEXT_INVALIDATED: parent proof changed before exchange submission"
                }
                val live = futuresMarketData.markPrice(symbol)
                require(williamsCorrectionPriceAllowed(currentCorrection.toJson(),live)) {
                    "CORRECTION_PARENT_PRICE_INVALIDATED: mark crossed parent boundary"
                }
            }
            // Revalidate the H1 trade-price trigger against CONTRACT_PRICE
            // after network/door waits. Never convert a consumed stop-entry into a late
            // entry at the current market price.
            val submitMark = futuresMarketData.markPrice(symbol)
            val submitContractPrice = futuresMarketData.price(symbol)
            require(
                if(marketReentry) williamsMarketOnCloseReason(signal.signalBarTimeMs,3_600_000L,submitNow,signal.triggerPrice,submitMark)==null
                else if (direction == NativeFuturesCampaignCoordinator.Direction.LONG) submitContractPrice < trigger
                else submitContractPrice > trigger
            ) {
                "H1_BOOK_TRIGGER_ALREADY_CROSSED: $symbol contract=$submitContractPrice trigger=$trigger; pending entry not submitted"
            }
            check(williamsBookH1ProofBlocker(plan.setupContext,direction.name,signal.signalId,
                signal.type,signal.strategyProfile,trigger,stop,submitNow)==null) {
                "H1_BOOK_PROOF_INVALID_BEFORE_SUBMISSION"
            }
            // Fresh CLOSED H1 integrity is mandatory independently of analytics.
            if(signal.strategyProfile==williamsTc2Profile) {
                val finalH1AsOf=futuresMarketData.exchangeNowMs()
                val finalBars=submitH1Closed.map { WilliamsWaveBar(it.t,it.o,it.h,it.l,it.c,it.v) }
                val historyError=williamsClosedH1HistoryBlocker(finalBars,finalH1AsOf)
                if(historyError!=null || !validWilliamsEditionBars(finalBars)) {
                    return@withCampaignMutation JSONObject()
                        .put("accepted",false).put("safe_rejection",true)
                        .put("mutation_attempted",false).put("order_mutation_attempted",false)
                        .put("blocker",historyError ?: "H1_OHLC_UNVERIFIED")
                }
            }
            // Re-check the selected contract's exact durable H1 input and all
            // shared financial gates after the read-only preflight. A corrected
            // bar or an hourly rollover invalidates the candidate, not its peers.
            check(executionReadyForCandidate(candidate)) {
                "H1_CANDIDATE_OR_SHARED_GATE_CHANGED_BEFORE_SUBMISSION"
            }
            // The coordinator still performs signed position/STOP and transport
            // checks. Reject BEFORE writing an ENTRY intent if fewer than 20s
            // remain on the 90s account snapshot; the old check allowed a
            // 89.999s-old snapshot, causing another ghost REJECTED/UNKNOWN
            // intent when coordinator reads crossed the strict 90s boundary.
            // Release the Door, refresh signed proof and re-scan H1; never
            // reuse the old price trigger, extend TTL or weaken final STOP/risk.
            if (!entrySignedProofHasPreIntentHeadroom(lastRestReconcileMs,System.currentTimeMillis())) {
                return@withCampaignMutation JSONObject()
                    .put("accepted",false).put("safe_rejection",true)
                    .put("mutation_attempted",false)
                    .put("order_mutation_attempted",false)
                    .put("entry_signed_refresh_required",true)
                    .put("blocker","SIGNED_RECONCILIATION_HEADROOM_UNSAFE_DURING_H1_PREFLIGHT")
            }
            } catch (preflightFailure: Exception) {
                // No new ENTRY intent or Binance POST was attempted in this
                // try. Keep the existing signed STOP, daily-risk and transport
                // fences; treat the candidate as rejected, not the account.
                return@withCampaignMutation JSONObject()
                    .put("accepted",false).put("safe_rejection",true)
                    .put("mutation_attempted",false).put("order_mutation_attempted",false)
                    .put("blocker","H1_FINAL_READ_ONLY_PREFLIGHT_UNVERIFIED: " +
                        safeDiagnosticText(preflightFailure.message ?: preflightFailure.javaClass.simpleName))
            }
            // EXCHANGE MUTATION CAN BEGIN HERE. Never downgrade an exception
            // from the coordinator to a preflight safe rejection.
            futuresCampaignCoordinator.submitPendingEntry(plan)
        }
        if (result.optBoolean("entry_signed_refresh_required",false)) {
            // The lease has been released in withCampaignMutation's finally.
            // A successful signed refresh only requests an early NEW H1 scan.
            // The old candidate is not submitted, preventing look-ahead or a
            // consumed STOP level from being traded after a network delay.
            if (refreshSignedProofForEntryIfNeeded(symbol,"AFTER_SAFE_DEFER")) {
                scanRetryAfterReconciliation = true
            }
        }
        if(!result.optBoolean("accepted",false)) rejectDecision(symbol,result.optString("blocker","EXECUTION_DOOR_REJECTED"))
        runCatching { auditStore.recordCockpitEvent("ORDER_RESPONSE", symbol, direction.name,
            if (result.optBoolean("accepted")) "ACCEPTED" else "UNCONFIRMED_OR_REJECTED", detail = result.optString("blocker", result.optString("error"))) }
        lastOrder = result
        if (!result.optBoolean("accepted", false)) {
            lastError = result.optString("blocker", result.optString("error"))
            if (futuresCampaignCoordinator.state == NativeFuturesCampaignCoordinator.State.RECONCILE_REQUIRED) {
                reconcileRequired = true
                persistSafetyFlag("reconcile_required", true)
                stateMachine.force(TradingState.RECONCILE_REQUIRED, lastError ?: "Futures submission unresolved")
            }
        } else {
            check(executionStore.writeState("mtf_reanchor_"+symbol,"")) { "Cannot retire migrated legacy M15 fence" }
            // A successfully persisted new Futures intent supersedes the
            // one-shot re-anchor hint; its own client id remains authoritative.
            if(reanchorLock!=null && signal.signalId==reanchorLock.optString("signal_id")) {
                check(executionStore.writeState("tc2_fractal_reanchor_$symbol","")) {
                    "Failed to clear consumed fractal replacement hint"
                }
            }
            // Force the next management pass to reconcile the new client id with
            // Binance before another symbol can be admitted. A fresh POST response
            // alone must not let the scanner skip position/protection reconciliation.
            lastRestReconcileMs = 0L
            stateMachine.force(TradingState.ENTRY_PENDING, "Futures conditional entry submitted; waiting for exchange fill/reconciliation")
        }
    }

    private fun scanDailyRiskAllowsEntry(): Boolean {
        val nowMs = System.currentTimeMillis()
        synchronized(this) {
            val checkedAt = lastScanDailyRiskCheckAtMs
            if (checkedAt > 0L && nowMs >= checkedAt && nowMs - checkedAt < 5_000L) {
                return lastScanDailyRiskCheckAllowed
            }
            // Reserve the refresh slot before network I/O; entry submission has its own fresh check.
            lastScanDailyRiskCheckAtMs = nowMs
        }
        val allowed = runCatching { checkFuturesDailyLoss() }.getOrElse { failure ->
            lastError = "FUTURES_DAILY_LOSS_CHECK_FAILED: " +
                (failure.message ?: failure.javaClass.simpleName)
            false
        }
        synchronized(this) {
            lastScanDailyRiskCheckAllowed = allowed
            lastScanDailyRiskCheckAtMs = System.currentTimeMillis()
        }
        return allowed
    }

    /** Periodic signed reconciliation does not wait for the scanner worker
     * or the post-reconciliation analytics phase of position management. */
    private fun protectionSupervisorTick(generation:Long) {
        if(!running || generation!=runtimeGeneration) return
        val now=System.currentTimeMillis()
        if(!shouldScheduleIndependentFuturesMonitor(
                nowMs=now,lastSuccessfulMs=lastRestReconcileMs,
                lastAttemptMs=maxOf(lastNativeManagementAttemptMs,lastProtectionSupervisorAttemptMs),
                coordinatorState=futuresCampaignCoordinator.state.name,scanning=scanning,
                reconciliationActive=futuresReconciliationRunning || futuresStreamReconcileRunning,
                safetyLatchUnresolved=reconcileRequired)) return
        if(!nativeManagementRunning) {
            scheduleNativePositionManagement()
            return
        }
        if(!nativeManagementPostReconcile || !running || generation!=runtimeGeneration) return
        lastProtectionSupervisorAttemptMs=now
        reconcileFuturesThroughDoor("POSITION_MANAGEMENT_RECONCILIATION",allowKillLatched=true,
            expectedRuntimeGeneration=generation)
    }

    private fun scheduleNativePositionManagement() {
        synchronized(this) {
            if (nativeManagementRunning) return
            nativeManagementPostReconcile=false
            nativeManagementRunning = true
        }
        Thread {
            try {
                val managementOk = runCatching { manageNativeFuturesPositions() }.getOrElse { failure ->
                    lastError = "Futures position monitor: " +
                        (failure.message ?: failure.javaClass.simpleName)
                    false
                }
                nativeManagementPostReconcile=true
                runCatching { cancelPendingEntriesOutsideWilliamsSession() }
                    .onFailure { failure ->
                        lastError = lastError ?: "Futures pending-entry monitor: " +
                            (failure.message ?: failure.javaClass.simpleName)
                    }
                if (!managementOk) {
                    scannerError = scannerError
                        ?: futuresCampaignCoordinator.lastBlocker
                        ?: "Futures position reconciliation/protection incomplete"
                }
            } finally {
                synchronized(this) {
                    nativeManagementPostReconcile=false
                    nativeManagementRunning = false
                }
            }
        }.apply {
            isDaemon = true
            name = "williams-futures-position-management"
            start()
        }
    }

    private fun performCampaignScan() {
        if (!running) {
            scannerState = "STOPPED"
            scannerError = "Runtime is stopped"
            return
        }

        // Read-only H1 discovery NEVER starts a signed account-wide reconciliation.
        // Scheduling management here put the coordinator into RECONCILE_REQUIRED
        // during every scan and suppressed otherwise-valid TC2 entries.
        val universe = loadUniverse()
        scanSymbols = universe.first.toMutableList()
        val volumes = universe.second
        val spreads = universe.third
        val symbolErrors = java.util.concurrent.ConcurrentHashMap<String, String>()
        val completedScans = ExecutorCompletionService<BaseAnalysis?>(scanExecutor)
        val futures = scanSymbols.map { symbol ->
            completedScans.submit(Callable<BaseAnalysis?> {
                var stage = "FETCH_H1_CLOSED_CANDLES"
                try {
                    val candles = loadScannerH1History(
                        fetch = { rawLimit -> fetchCandles(symbol, "1h", WILLIAMS_ALLIGATOR_WARMUP_BARS, rawLimit) },
                        now = { futuresMarketData.exchangeNowMs() }
                    )
                    // Observer-only historic TC2 exit study must not consume
                    // the 60s H1 scanner budget or block trade admission on
                    // SQLite/network. Reuse the already fetched immutable bars.
                    // This bounded research queue may reject a sample safely;
                    // it has NO permission to alter orders or risk gates.
                    val shadowKey = "SCANNER_SHADOW:" + symbol
                    if (tc2ExitResearchEnqueued.add(shadowKey)) {
                        runCatching {
                            scannerShadowResearchExecutor.execute {
                                try {
                                    runCatching {
                                        val now = futuresMarketData.exchangeNowMs()
                                        val lastClosed = candles.lastOrNull {
                                            it.t + WILLIAMS_H1_MS <= now
                                        }?.let { it.t + WILLIAMS_H1_MS } ?: 0L
                                        if (lastClosed > 0L) synchronized(tc2ExitShadowLock) {
                                            val key = "tc2_exit_shadow_ab_" + symbol
                                            val oldShadow = executionStore.readState(key)
                                                ?.let { JSONObject(it) }
                                            if (oldShadow != null &&
                                                lastClosed > oldShadow.optLong("as_of_ms", 0L)) {
                                                val next = williamsTc2ExitShadowAdvance(
                                                    oldShadow, symbol, lastClosed,
                                                    candles.map {
                                                        WilliamsWaveBar(it.t,it.o,it.h,it.l,it.c,it.v)
                                                    })
                                                check(executionStore.writeState(key, next.toString())) {
                                                    "TC2_SHADOW_REPLAY_DURABILITY_FAILED"
                                                }
                                            }
                                        }
                                    }.onFailure { error ->
                                        runCatching { auditStore.recordCockpitEvent(
                                            "TC2_EXIT_SHADOW_REPLAY", symbol=symbol,
                                            state="RESEARCH_UNAVAILABLE",
                                            detail=error.javaClass.simpleName) }
                                    }
                                } finally {
                                    tc2ExitResearchEnqueued.remove(shadowKey)
                                }
                            }
                        }.onFailure {
                            tc2ExitResearchEnqueued.remove(shadowKey)
                            runCatching { auditStore.recordCockpitEvent(
                                "TC2_EXIT_SHADOW_REPLAY", symbol=symbol,
                                state="RESEARCH_SCHEDULING_UNAVAILABLE",
                                detail=it.javaClass.simpleName) }
                        }
                    }
                    stage = "ANALYSE_TC2_NTD_COURSE_H1"
                    val result = analyseBase(symbol, candles, spreads[symbol] ?: -1.0, volumes[symbol] ?: 0.0)
                    markScanProgress()
                    result
                } catch (x: Exception) {
                    markScanProgress()
                    val detail = h1ScannerExceptionDetail(stage, x)
                    symbolErrors[symbol] = if (stage == "FETCH_H1_CLOSED_CANDLES" &&
                        scannerH1FailureReason(x) == "HISTORY_FETCH_FAILED") "HISTORY_FETCH_FAILED: $detail"
                    else detail
                    null
                }
            })
        }
        // A sequential Future.get waited on an unlucky slow symbol FIRST,
        // hiding other finished results for the full 60-second deadline.
        // Consume actual task completions: deterministic ranking below is
        // unchanged; no unfinished candle can ever become a signal.
        val completed = collectReadOnlyScannerCompletions(
            completedScans, futures, System.nanoTime() + TimeUnit.SECONDS.toNanos(60L)
        )
        val ranked = completed.values.toMutableList()
        val perSymbolScanBlockers = scannerSymbolIsolationBlockers(
            coreSymbols, ranked.map { it.symbol }, symbolErrors
        )
        if (completed.timedOut) scannerError = scannerError
            ?: "Futures H1 scan exceeded its shared 60s deadline; " +
                (futures.size - completed.completedCount) + " symbol tasks unfinished"
        if (completed.failedCount > 0) scannerError = scannerError
            ?: "Futures H1 scan had " + completed.failedCount + " failed analysis tasks"

        candidates = JSONArray().apply {
            ranked.sortedWith(compareByDescending<BaseAnalysis> { it.campaignReady }
                .thenByDescending { it.score }.thenBy { it.wave.exhaustionRisk }
                .thenBy { it.spreadPct.takeIf { spread -> spread.isFinite() && spread >= 0.0 }
                    ?: Double.POSITIVE_INFINITY })
                .take(20).forEach { analysis ->
                    val row=toJson(analysis)
                    val h1=analysis.candles.map { WilliamsWaveBar(it.t,it.o,it.h,it.l,it.c,it.v) }
                    // Every scanned Futures symbol receives the same read-only
                    // regime diagnostics, including symbols without an entry.
                    // This is NOT a claim about exchange-owned positions.
                    val assessment=williamsTc2CongestionObservation(h1,System.currentTimeMillis(),
                        "FRACTAL","LONG",h1.lastOrNull()?.c ?: Double.NaN)
                    row.put("h1_correction_regime",assessment.put("entry_relevant",false)
                        .put("blocked",false))
                    row.put("h1_correction_signal_checks",JSONArray(
                        analysis.campaignSignals.filter { it.strategyProfile==williamsTc2Profile &&
                            it.role=="ENTRY" }.map { signal ->
                            JSONObject().put("signal_id",signal.signalId)
                                .put("classification",williamsTc2CongestionObservation(h1,
                                    System.currentTimeMillis(),signal.type,
                                    campaignSignalDirection(signal.type).orEmpty(),signal.triggerPrice))
                        }))
                    put(row)
                }
        }
        lastSymbolsScanned = ranked.size
        lastScannerSymbolErrors = JSONObject().apply {
            symbolErrors.toSortedMap().forEach { (symbol,reason) -> put(symbol,reason) }
            perSymbolScanBlockers.forEach { (symbol,reason) ->
                if (!has(symbol)) put(symbol,reason)
            }
        }
        lastScanAt = System.currentTimeMillis()
        scanRunId = "futures-" + lastScanAt
        runCatching { PositionsWidgetProvider.refresh(context) }
        // Avoid an eleventh SQLite/REST H1 read when the primary symbol's
        // validated closed candles already came back from this very scan.
        // Revalidate the last closed-bar boundary to preserve correctness
        // if an hourly close occurred during the 60-second fan-out.
        runCatching {
            val primary = ranked.firstOrNull { it.symbol == primarySymbol }?.candles
            primaryCandles = if (primary != null && primary.size >= 150 &&
                runCatching { candleSeriesCurrent(primary, "1h", futuresMarketData.exchangeNowMs()) }
                    .getOrDefault(false)
            ) primary.takeLast(150) else fetchCandles(primarySymbol, "1h", 150)
        }

        // Never overwrite a safety blocker with READY merely because market data was
        // scanned. Market-analysis success and permission to execute are separate facts.
        val coordinatorStateForCompletion = runCatching {
            futuresCampaignCoordinator.status().optString("state", "RECONCILE_REQUIRED")
                .uppercase(Locale.US)
        }.getOrDefault("RECONCILE_REQUIRED")
        val completeScan = perSymbolScanBlockers.isEmpty()
        val executionBlocker = scannerExecutionBlocker(
            paused = paused,
            reconcileRequired = reconcileRequired,
            killLatched = killLatched,
            accountReady = restAccountReady,
            // Shared account/REST freshness is global. Missing optional 24h
            // volume or coarse book metadata is symbol-local and must not
            // suppress otherwise-valid H1 analysis on the other contracts.
            // Each selected candidate still passes final exchange filters,
            // risk checks and the execution coordinator before any mutation.
            marketDataFresh = marketDataFresh(),
            coordinatorState = coordinatorStateForCompletion,
            coordinatorReadyForEntry = campaignCoordinatorReadyForEntry()
        )
        val missing = perSymbolScanBlockers.keys
        // A complete outage of the shared public UTC clock is a transient
        // market-data dependency, not proof all 15 independent analyzers are
        // broken. Never mark this as READY or use stale H1 signals.
        val clockUnavailable = scannerAllSymbolClockOutage(coreSymbols.size, ranked.size, symbolErrors)
        if (clockUnavailable) scanRetryAfterReconciliation = true
        // A valid read-only scan can overlap an unrelated Binance recovery
        // and be temporarily blocked by the coordinator's in-flight marker.
        // Preserve the entry fence, but recheck promptly after it finishes.
        if (executionBlocker == "BLOCKED_FUTURES_RECONCILIATION" &&
            futuresReconciliationRunning && !reconcileRequired) {
            scanRetryAfterReconciliation = true
        }
        scannerState = when {
            clockUnavailable -> "WAITING_FOR_EXCHANGE_CLOCK"
            !completeScan && ranked.isEmpty() -> "FAILED"
            !completeScan && executionBlocker != null -> "PARTIAL_BLOCKED"
            !completeScan -> "PARTIAL"
            executionBlocker != null -> "READY_BLOCKED"
            else -> "READY"
        }
        scannerError = when {
            clockUnavailable -> "Binance public UTC clock expired while scanning all approved H1 series; " +
                "the independent bounded probe will retry. All entries remain blocked."
            !completeScan && symbolErrors.isNotEmpty() ->
                "Не удалось завершить H1-анализ: " + symbolErrors.entries
                    .sortedBy { it.key }.take(3)
                    .joinToString("; ") { it.key + ": " + it.value } +
                    (if (symbolErrors.size>3) "; и ещё " + (symbolErrors.size-3) + " пар" else "")
            !completeScan && ranked.isEmpty() ->
                "Сканер не завершил анализ ни одной пары: " + missing.joinToString(",")
            executionBlocker != null -> {
                when (executionBlocker) {
                    "BLOCKED_KILL" -> "Kill switch is latched; read-only market scan completed, new entries remain disabled"
                    "BLOCKED_FUTURES_RECONCILIATION" -> futuresCampaignCoordinator.lastBlocker
                        ?: lastError
                        ?: "Futures positions/orders/protection reconciliation is required"
                    "PAUSED" -> lastError ?: "Runtime is paused; read-only market scan completed"
                    "BLOCKED_ACCOUNT" -> restAccountLastError ?: "Futures account snapshot is not ready; entries remain disabled"
                    "WAITING_FOR_MARKET_DATA" ->
                        restLastError ?: "Shared Futures REST market data is stale; entries remain disabled"
                    else -> executionBlocker
                }
            }
            !completeScan -> "Futures H1 scan incomplete. Missing: " + missing.joinToString(",")
            else -> null
        }
        if (forceTestnetMode) {
            scannerState = if (completeScan) "READY_BLOCKED" else "PARTIAL_BLOCKED"
            scannerError = "TESTNET_FORCE_MODE_ACTIVE: automatic entries suspended; select an explicit LONG/SHORT H1 entry in Cockpit"
            return
        }
        if (clockUnavailable) {
            coreSymbols.forEach { rejectDecision(it,"EXCHANGE_CLOCK_UNVERIFIED: shared Binance UTC unavailable") }
            return
        }
        if (executionBlocker != null) {
            coreSymbols.forEach { rejectDecision(it,executionBlocker) }
            return
        }
        // A failed/unfinished symbol remains blocked on its own. Valid symbols
        // continue through the same account-wide risk, reconciliation and
        // exchange-side preflights; partial analysis is not an account-wide veto.
        perSymbolScanBlockers.forEach { (symbol,reason) -> rejectDecision(symbol,reason) }
        if (ranked.isEmpty()) {
            scannerError = scannerError
                ?: "No approved symbol completed a valid H1 analysis; no entry candidates are available"
            return
        }
        if (!restAccountReady || !marketDataFresh()) {
            coreSymbols.forEach { rejectDecision(it,"ACCOUNT_OR_MARKET_DATA_NOT_READY") }
            return
        }
        if (futuresCampaignCoordinator.state !in setOf(
                NativeFuturesCampaignCoordinator.State.READY,
                NativeFuturesCampaignCoordinator.State.OPEN_PROTECTED,
                NativeFuturesCampaignCoordinator.State.ENTRY_PENDING
            ) || !campaignCoordinatorReadyForEntry()
        ) return
        // Fetch the exchange snapshot exactly once. The previous implementation
        // performed a signed REST request for every array element while iterating;
        // this multiplied latency and rate-limit usage by the account's row count.
        val livePositionSnapshot = futuresCampaignCoordinator.positionsSnapshot()
        val openSymbols = mutableSetOf<String>()
        for (index in 0 until livePositionSnapshot.length()) {
            val row = livePositionSnapshot.optJSONObject(index)
                ?: throw IllegalStateException("Malformed Futures position snapshot row at index $index")
            val amount = row.optString("positionAmt").toDoubleOrNull()
                ?: throw IllegalStateException("Malformed Futures position amount for " + row.optString("symbol"))
            require(amount.isFinite()) {
                "Non-finite Futures position amount for " + row.optString("symbol")
            }
            if (amount == 0.0) continue
            val symbol = row.optString("symbol").uppercase(Locale.US)
            require(symbol in coreSymbols) {
                "Unapproved live Futures position $symbol detected during scan; reconciliation required"
            }
            openSymbols.add(symbol)
        }
        // A pending conditional order reserves its symbol before a position appears
        // in positionRisk. Excluding these symbols here lets the next scan consider
        // other contracts instead of repeatedly hitting the same occupied slot.
        val existingCampaignIntents = futuresCampaignCoordinator.intentsSnapshot()
        for (index in 0 until existingCampaignIntents.length()) {
            val intent = existingCampaignIntents.optJSONObject(index) ?: continue
            if (intent.optString("intent_role", "ENTRY") != "ENTRY" || !isEntryCampaignReserved(intent,existingCampaignIntents)) continue
            val reservedSymbol = intent.optString("symbol").uppercase(Locale.US)
            if (reservedSymbol in coreSymbols) openSymbols.add(reservedSymbol)
        }
        ranked.filter { it.symbol in openSymbols }.forEach { rejectDecision(it.symbol,"SYMBOL_RESERVED_BY_POSITION_OR_PENDING_ORDER") }
        for (candidate in ranked
            .filter { it.campaignReady && it.symbol !in openSymbols && it.symbol !in perSymbolScanBlockers }
            .sortedWith(compareByDescending<BaseAnalysis> { it.score }.thenBy { it.wave.exhaustionRisk })
        ) {
            val intentsBefore = futuresCampaignCoordinator.intentsSnapshot().length()
            val attempt = runCatching { submitNativeFuturesCampaignEntry(candidate) }
            val afterSnapshot = runCatching { futuresCampaignCoordinator.intentsSnapshot().length() }
            if (afterSnapshot.isFailure) {
                scannerError = "ENTRY_INTENT_STATE_UNVERIFIED: " +
                    (afterSnapshot.exceptionOrNull()?.message ?: "snapshot unavailable")
                break
            }
            val intentsAfter = afterSnapshot.getOrThrow()
            if (futuresCampaignCoordinator.state == NativeFuturesCampaignCoordinator.State.RECONCILE_REQUIRED ||
                !executionReadyWithHistory(readOnlyH1Ready) || intentsAfter > intentsBefore
            ) break
            // An exception is not proof of zero mutation, even if the intent
            // count is unchanged. Stop this pass on uncertainty. Ordinary
            // explicit preflight rejections return normally and may try peers.
            if (attempt.isFailure) {
                scannerError = "ENTRY_ATTEMPT_UNCERTAIN: " +
                    (attempt.exceptionOrNull()?.message ?: "entry attempt failed")
                break
            }
        }
    }

    private fun cancelPendingEntriesOutsideWilliamsSession() {
        val exchangeNow = runCatching { futuresMarketData.exchangeNowMs() }.getOrElse { failure ->
            lastError = "FUTURES_SESSION_CLOCK_UNAVAILABLE_FOR_PENDING_CANCEL: " +
                (failure.message ?: failure.javaClass.simpleName)
            return
        }
        if (entryTimePolicy.allows(exchangeNow)) return

        val intents = runCatching { futuresCampaignCoordinator.intentsSnapshot() }.getOrElse { failure ->
            lastError = "FUTURES_PENDING_ENTRY_SNAPSHOT_FAILED: " +
                (failure.message ?: failure.javaClass.simpleName)
            return
        }
        val pendingStatuses = setOf(
            "NEW", "PENDING", "WORKING", "PARTIALLY_FILLED",
            "SUBMISSION_UNKNOWN", "CANCEL_SUBMISSION_UNKNOWN", "ACCEPTED", "TRIGGERED"
        )
        val hasPendingEntry = (0 until intents.length()).any { i ->
            val intent = intents.optJSONObject(i) ?: return@any true
            intent.optString("intent_role", "ENTRY") in setOf("ENTRY","ADD_ON") &&
                campaignLifecycleStatus(intent) == "ENTRY_PENDING" &&
                exchangeOrderStatus(intent).uppercase(Locale.US) in pendingStatuses
        }
        if (!hasPendingEntry) return

        val result = runCatching {
            withCampaignMutation(
                symbol = "FUTURES_ACCOUNT",
                purpose = "OUT_OF_SESSION_CANCEL_PENDING_ENTRIES",
                allowPaused = true,
                allowStopped = true,
                allowKillLatched = true,
                allowReconcileRequired = true,
                waitForDoorMs = 50_000L
            ) {
                futuresCampaignCoordinator.cancelPendingEntries("OUTSIDE_CONFIGURED_ENTRY_TIME")
            }
        }.getOrElse { failure ->
            JSONObject().put("ok", false).put("error", failure.message ?: failure.javaClass.simpleName)
        }
        if (!result.optBoolean("ok", false)) {
            lastError = "OUT_OF_SESSION_PENDING_CANCEL_UNRESOLVED: " +
                result.optString("blocker", result.optString("error", "unknown Futures cancellation state"))
            scannerError = lastError
        }
    }

    /** Canonical scanner entrypoint; legacy Spot-era scan/entry code has been removed. */
    private fun performScan() {
        performCampaignScan()
    }

    /**
     * Retired Spot-era order entry. All new entries must go through the Futures
     * CampaignEngine, Execution Door, risk reservation, and USD-M Futures adapter.
     */
    private fun submitOrderIntent(@Suppress("UNUSED_PARAMETER") candidate: BaseAnalysis) {
        error("Legacy order-intent execution is disabled; CampaignEngine is canonical")
    }

    // Retired Spot OCO trailing/market-exit path removed. Futures position management
    // is handled by manageNativeFuturesPositions() through the Execution Door.

    private fun recordCompletedTrade(
        stored: PositionState,
        exitPrice: Double,
        reason: String,
        raw: JSONObject?
    ) {
        val closedAt = System.currentTimeMillis()
        val (feeUsdt, feeKnown) =
            auditStore.estimateFeesUsdt(
                symbol = stored.symbol,
                openedAt = stored.openedAt,
                closedAt = closedAt,
                exitPrice = exitPrice
            )
        // Legacy PositionState carries the original entry signal type, allowing the
        // journal to distinguish a SELL-opened SHORT from a BUY-opened LONG.
        val direction = if (stored.signalType.startsWith("SHORT_", ignoreCase = true) ||
            stored.signalType.contains("_SHORT", ignoreCase = true)
        ) "SHORT" else "LONG"
        val estimatedInitialRisk = (stored.entry * stored.qty * stored.riskPct)
            .takeIf { it.isFinite() && it > 0.0 }
            ?: (kotlin.math.abs(stored.entry - stored.stop) * stored.qty)
        val metrics = calculateDirectionalTradeMetrics(
            direction = direction,
            entryPrice = stored.entry,
            exitPrice = exitPrice,
            quantity = stored.qty,
            feeUsdt = feeUsdt,
            initialRiskUsdt = estimatedInitialRisk
        )
        val gross = metrics.grossPnlUsdt
        val net = metrics.netPnlUsdt
        val rMultiple = metrics.rMultiple
        val outcome = metrics.outcome
        auditStore.recordTrade(
            tradeId =
                "T:" + stored.symbol + ":" +
                    stored.openedAt + ":" +
                    stored.entryOrderId,
            symbol = stored.symbol,
            entryPrice = stored.entry,
            exitPrice = exitPrice,
            qty = stored.qty,
            notionalUsdt = stored.entry * stored.qty,
            grossPnl = gross,
            netPnl = net,
            rMultiple = rMultiple,
            openedAt = stored.openedAt,
            closedAt = closedAt,
            outcome = outcome,
            reason = reason,
            rawJson = raw?.toString(),
            feeUsdt = feeUsdt,
            feeKnown = feeKnown,
            side = if (direction == "SHORT") "SELL" else "BUY"
        )
    }

    private fun scheduleFuturesStreamReconciliation(reason: String, force: Boolean = false) {
        synchronized(this) {
            userStreamSyncRequired = true
            lastUserStreamSyncAtMs = 0L
            if (futuresStreamReconcileRunning) {
                futuresStreamReconcilePending = true
                return
            }
            val nowMs = System.currentTimeMillis()
            if (!force && !shouldRetryUserStreamReconciliation(
                    connected = userStreamConnected,
                    syncRequired = userStreamSyncRequired,
                    reconciliationRunning = futuresStreamReconcileRunning,
                    lastAttemptMs = lastUserStreamReconcileAttemptMs,
                    nowMs = nowMs
                )) return
            lastUserStreamReconcileAttemptMs = nowMs
            userStreamReconcileStartedAtMs = nowMs
            userStreamReconcilePhase = "QUEUED"
            userStreamReconcileFailure = null
            futuresStreamReconcileRunning = true
            futuresStreamReconcilePending = false
        }
        Thread {
            try {
                var reconciliationPasses=0
                while (true) {
                    reconciliationPasses++
                    val connectionGenerationForAttempt = synchronized(this) {
                        futuresStreamReconcilePending = false
                        userStreamConnectionGeneration
                    }
                    userStreamReconcilePhase = "WAITING_FOR_SIGNED_ACCOUNT_RECONCILIATION"
                    val result = reconcileFuturesThroughDoor(
                        "USER_STREAM_RECONCILIATION",
                        allowStopped = true,
                        allowKillLatched = true
                    )
                    if (result.optBoolean("deferred_to_active_reconciliation", false)) {
                        // No signed REST proof was taken. Surface lock contention
                        // to diagnostics, but do not call it a Binance auth error
                        // or persist a new kill/reconcile latch. The normal
                        // monitoring worker will retry after its bounded backoff.
                        userStreamReconcileFailure =
                            "PRIVATE_SIGNED_REST_SYNC_DEFERRED_ACCOUNT_LOCK; RETRY_PENDING"
                        userStreamReconcilePhase = "ACCOUNT_LOCK_DEFERRED_NO_SIGNED_PROOF"
                        break
                    }
                    userStreamReconcilePhase = "SIGNED_SNAPSHOT_RETURNED_NEEDS_VALIDATION"
                    check(futuresSignedSnapshotComplete(result)) {
                        result.optString("blocker", "Futures reconciliation returned not-ok")
                    }
                    val repeat = synchronized(this) {
                        if (futuresStreamReconcilePending) {
                            // A concurrent fill/STOP update invalidates this
                            // snapshot for the current live stream. Bound replay
                            // to avoid a hot loop that starves periodic position
                            // management and Android liveness checks.
                            userStreamSyncRequired = true
                            if(privateStreamReconciliationMayRepeat(true,reconciliationPasses)) {
                                true
                            } else {
                                userStreamReconcileFailure =
                                    "PRIVATE_STREAM_EVENTS_ARRIVED_DURING_SIGNED_SYNC; BOUNDED_RETRY_PENDING"
                                userStreamReconcilePhase = "PRIVATE_EVENTS_BOUNDED_RETRY_REQUIRED"
                                false
                            }
                        } else if (!mayCommitUserStreamSync(
                                connected = userStreamConnected,
                                reconciliationPending = futuresStreamReconcilePending,
                                attemptGeneration = connectionGenerationForAttempt,
                                currentGeneration = userStreamConnectionGeneration
                            )
                        ) {
                            // This attempt may finish just as the socket changes. Never let
                            // an old-session REST snapshot clear the current session's latch.
                            userStreamSyncRequired = true
                            userStreamReconcilePhase = "SOCKET_GENERATION_CHANGED_NO_SYNC_PROOF"
                            false
                        } else {
                            userStreamSyncRequired = false
                            lastUserStreamSyncAtMs = System.currentTimeMillis()
                            userStreamReconcilePhase = "CURRENT_SOCKET_SIGNED_SYNC_PROVEN"
                            false
                        }
                    }
                    if (!repeat) break
                }
            } catch (failure: Exception) {
                val failureReason = "Futures user-stream reconciliation failed (" + reason + "): " +
                    (failure.message ?: failure.javaClass.simpleName)
                // Publish the actual failure to diagnostics before changing the safety latch.
                // Previously this path set the global blocker but left user_stream_last_error
                // null, hiding the cause of a permanently blocked private-stream sync.
                userStreamReconcileFailure = failureReason
                userStreamReconcilePhase = "FAILED_SIGNED_RECONCILIATION"
                userStreamLastError = failureReason
                lastError = failureReason
                setReconcileRequired(failureReason)
            } finally {
                synchronized(this) {
                    futuresStreamReconcileRunning = false
                    futuresStreamReconcilePending = false
                    userStreamReconcileFinishedAtMs = System.currentTimeMillis()
                }
            }
        }.apply {
            isDaemon = true
            name = "williams-futures-stream-reconcile"
            start()
        }
    }

    /**
     * The callback does only three things: immediately revoke entry freshness,
     * durably append the raw event, and wake the single serialized inbox drainer.
     * No order mutation or protection decision is authorized by a WS payload.
     */
    private fun handleUserEvent(event: JSONObject) {
        if (event.optString("e") in setOf("ORDER_TRADE_UPDATE", "ACCOUNT_UPDATE", "ALGO_UPDATE",
                "ACCOUNT_CONFIG_UPDATE", "CONDITIONAL_ORDER_TRIGGER_REJECT",
                "TRADE_LITE", "MARGIN_CALL", "STRATEGY_UPDATE", "GRID_UPDATE",
                "listenKeyExpired", "serverShutdown")) {
            synchronized(this) {
                userStreamSyncRequired = true
                lastUserStreamSyncAtMs = 0L
                if (futuresStreamReconcileRunning) futuresStreamReconcilePending = true
            }
        }
        val accountFingerprint = runCatching { futuresApiKeyFingerprint(key()) }.getOrElse { failure ->
            val reason = "Private Futures event cannot be account-pinned: " +
                safeDiagnosticText(failure.message ?: failure.javaClass.simpleName)
            userStreamSyncRequired = true
            lastUserStreamSyncAtMs = 0L
            userStreamLastError = reason
            setReconcileRequired(reason)
            scheduleFuturesStreamReconciliation("PRIVATE_EVENT_ACCOUNT_IDENTITY_FAILURE", force = true)
            return
        }
        try {
            // Write-ahead receipt: if this fails, do not pretend the event entered
            // the serialized pipeline. Keep the stream unsynchronized and reconcile.
            auditStore.enqueuePrivateUserEvent(event, accountFingerprint)
        } catch (failure: Exception) {
            val reason = "Private Futures event inbox persistence failed: " +
                safeDiagnosticText(failure.message ?: failure.javaClass.simpleName)
            userStreamSyncRequired = true
            lastUserStreamSyncAtMs = 0L
            userStreamLastError = reason
            setReconcileRequired(reason)
            scheduleFuturesStreamReconciliation("PRIVATE_EVENT_INBOX_WRITE_FAILURE", force = true)
            return
        }
        privateEventReceiveGeneration.incrementAndGet()

        // Signed REST reconciliation is requested immediately for all private
        // account/position/order/protection changes, before the serialized actor
        // can be delayed by a preceding backlog. WS is only a wake-up, never proof.
        when {
            privateFuturesFillDemandsImmediateReconcile(event) ->
                scheduleFuturesStreamReconciliation("PRIVATE_WS_FILL_URGENT", force = true)
            privateFuturesStateEventDemandsImmediateReconcile(event) ->
                scheduleFuturesStreamReconciliation("PRIVATE_WS_STATE_URGENT", force = true)
        }
        schedulePrivateEventDrain()
    }

    private fun schedulePrivateEventDrain() {
        val accountFingerprint = runCatching { futuresApiKeyFingerprint(key()) }.getOrElse { failure ->
            userStreamSyncRequired = true
            userStreamLastError = "Private event replay account identity unavailable: " +
                safeDiagnosticText(failure.message ?: failure.javaClass.simpleName)
            setReconcileRequired(userStreamLastError ?: "PRIVATE_EVENT_ACCOUNT_IDENTITY_FAILURE")
            return
        }
        if (!privateEventDrainScheduled.compareAndSet(false, true)) return
        val generationAtStart = privateEventReceiveGeneration.get()
        try {
            tradingEventLoop.post {
                var failed = false
                try {
                    // Process one bounded batch per actor turn. If more events
                    // remain, the finally block re-posts one drain at the tail
                    // of the serialized queue, allowing other actor work to run.
                    val batch = auditStore.pendingPrivateUserEvents(accountFingerprint, 64)
                    for (record in batch) {
                        try {
                            val event = JSONObject(record.rawJson)
                            // An event replayed after process death has no surviving
                            // urgent worker. Recreate the fill wake-up before applying it.
                            when {
                                privateFuturesFillDemandsImmediateReconcile(event) ->
                                    scheduleFuturesStreamReconciliation("PRIVATE_WS_FILL_DURABLE_REPLAY", force = true)
                                privateFuturesStateEventDemandsImmediateReconcile(event) ->
                                    scheduleFuturesStreamReconciliation("PRIVATE_WS_STATE_DURABLE_REPLAY", force = true)
                            }
                            handleUserEventSerialized(event)
                            auditStore.completePrivateUserEvent(record.eventId, accountFingerprint)
                        } catch (failure: Exception) {
                            failed = true
                            runCatching {
                                auditStore.failPrivateUserEvent(
                                    record.eventId, accountFingerprint,
                                    failure.message ?: failure.javaClass.simpleName
                                )
                            }
                            throw failure
                        }
                    }
                } catch (failure: Exception) {
                    val reason = "Private Futures durable event replay failed: " +
                        safeDiagnosticText(failure.message ?: failure.javaClass.simpleName)
                    userStreamSyncRequired = true
                    lastUserStreamSyncAtMs = 0L
                    userStreamLastError = reason
                    setReconcileRequired(reason)
                    scheduleFuturesStreamReconciliation("PRIVATE_EVENT_REPLAY_FAILURE", force = true)
                } finally {
                    privateEventDrainScheduled.set(false)
                    val pendingCheck = runCatching {
                        auditStore.hasPendingPrivateUserEvents(accountFingerprint)
                    }.getOrNull()
                    val currentGeneration = privateEventReceiveGeneration.get()
                    if (pendingCheck == null) {
                        // A failed inbox read is NOT equivalent to an empty inbox.
                        // Latch reconciliation and do not spin on a broken SQLite read.
                        val reason = "Private Futures durable inbox pending-state read failed"
                        userStreamSyncRequired = true
                        lastUserStreamSyncAtMs = 0L
                        userStreamLastError = reason
                        setReconcileRequired(reason)
                        scheduleFuturesStreamReconciliation("PRIVATE_EVENT_INBOX_READ_FAILURE", force = true)
                    } else if (privateEventDrainMayReschedule(
                            pendingCheck, failed, generationAtStart, currentGeneration
                        )) {
                        // One batch per actor turn. Requeue at the tail so other
                        // serialized work can run before the next bounded batch.
                        schedulePrivateEventDrain()
                    }
                }
            }
        } catch (failure: Exception) {
            privateEventDrainScheduled.set(false)
            val reason = "Private Futures event actor rejected inbox wake-up: " +
                safeDiagnosticText(failure.message ?: failure.javaClass.simpleName)
            userStreamSyncRequired = true
            userStreamLastError = reason
            setReconcileRequired(reason)
            scheduleFuturesStreamReconciliation("PRIVATE_EVENT_ACTOR_REJECTED", force = true)
        }
    }

    private fun handleUserEventSerialized(event: JSONObject) {
        lastUserEventMs = System.currentTimeMillis()
        auditStore.recordUserEvent(event, rawEventAlreadyPersisted = true)
        executionAccumulator.accept(event)

        val eventType = event.optString("e", "unknown")
        if (eventType in setOf("ORDER_TRADE_UPDATE", "ALGO_UPDATE", "CONDITIONAL_ORDER_TRIGGER_REJECT")) {
            val order = event.optJSONObject("o") ?: event
            runCatching { auditStore.recordCockpitEvent("USER_WS", symbol = order.optString("s"),
                state = eventType, detail = "status=" + order.optString("X") + "; executed_qty=" + order.optString("z")) }
        }
        val eventTime = event.optLong("E", 0L)
        if (eventTime > 0L) {
            val previous = lastUserEventTimeByType[eventType]
            if (previous != null && eventTime < previous) {
                userStreamSyncRequired = true
                lastUserStreamSyncAtMs = 0L
                lastError = "user ws: out-of-order $eventType event; REST resync required"
                scheduleFuturesStreamReconciliation("PRIVATE_EVENT_OUT_OF_ORDER", force = true)
                return
            }
            lastUserEventTimeByType[eventType] =
                max(previous ?: 0L, eventTime)
        }

        when (eventType) {
            "ORDER_TRADE_UPDATE", "ACCOUNT_UPDATE", "ALGO_UPDATE",
            "ACCOUNT_CONFIG_UPDATE", "CONDITIONAL_ORDER_TRIGGER_REJECT",
            "TRADE_LITE", "MARGIN_CALL", "STRATEGY_UPDATE", "GRID_UPDATE" -> {
                // Every execution/account/protection update already requested
                // signed reconciliation in the WebSocket callback (or durable replay).
                // Keep this serialized actor for journal/order projection only.
                if (!privateFuturesStateEventDemandsImmediateReconcile(event)) {
                    scheduleFuturesStreamReconciliation(eventType)
                }
                return
            }
            "listenKeyExpired" -> {
                // Binance sends this event before the private connection may close.
                // Do not stop the entire Android runtime: the stream worker creates a
                // fresh listenKey, reconnects, and the onOpen reconciliation keeps the
                // Execution Gate closed until REST confirms orders, positions and stops.
                userStreamSyncRequired = true
                userStreamLastError = "Futures listenKey expired; reconnecting and reconciling"
                lastError = userStreamLastError
                return
            }
            "executionReport" -> {
                val side = event.optString("S").uppercase(Locale.US)
                val status = event.optString("X").uppercase(Locale.US)
                val execution = event.optString("x").uppercase(Locale.US)
                val clientId = event.optString("c")
                val symbol = event.optString("s").uppercase(Locale.US)

                lastOrder = JSONObject()
                    .put("symbol", symbol)
                    .put("side", side)
                    .put("type", event.optString("o"))
                    .put("orderId", event.optString("i"))
                    .put("orderListId", event.optString("g"))
                    .put("clientOrderId", clientId)
                    .put("executionType", execution)
                    .put("status", status)
                    .put("rejectReason", event.optString("r"))
                    .put("lastQty", event.optString("l"))
                    .put("lastPrice", event.optString("L"))
                    .put("executedQty", event.optString("z"))
                    .put("quoteQty", event.optString("Z"))
                    .put("commission", event.optString("n"))
                    .put("commissionAsset", event.optString("N"))
                    .put("eventTime", eventTime)
                    .put("transactionTime", event.optLong("T"))
                    .put("executionAccumulator", executionAccumulator.snapshot(event.optString("i"))?.let { acc ->
                        JSONObject()
                            .put("executedQty", acc.executedQty.toPlainString())
                            .put("executedQuote", acc.executedQuote.toPlainString())
                            .put("vwap", acc.vwap.toPlainString())
                            .put("feeUsdt", acc.feeUsdt.toPlainString())
                            .put("feeKnown", acc.feeKnown)
                            .put("fills", acc.fills)
                    })

                if (
                    campaignEngineEnabled &&
                    (
                        clientId.startsWith("W5E_") ||
                            clientId.startsWith("W5S_") ||
                            clientId.startsWith("W5X_")
                    )
                ) {
                    Thread {
                        runCatching {
                            Thread.sleep(120L)
                            requireSuccessfulFuturesReconciliation("FUTURES_CAMPAIGN_EVENT_RECONCILIATION")
                        }.onFailure {
                            if (!killLatched) {
                                setReconcileRequired(
                                    "campaign executionReport reconciliation failed: " +
                                        (it.message ?: it.javaClass.simpleName)
                                )
                            }
                        }
                    }.apply {
                        isDaemon = true
                        name = "williams-campaign-execution-reconcile"
                        start()
                    }
                    return
                }

                when {
                    clientId.startsWith("W4B_") &&
                        status == "NEW" ->
                        stateMachine.transition(
                            TradingState.ENTRY_PENDING,
                            "BUY NEW"
                        )

                    clientId.startsWith("W4B_") &&
                        status == "PARTIALLY_FILLED" ->
                        stateMachine.transition(
                            TradingState.ENTRY_PENDING,
                            "BUY PARTIALLY_FILLED"
                        )

                    clientId.startsWith("W4B_") &&
                        status == "FILLED" ->
                        stateMachine.transition(
                            TradingState.OPEN_UNPROTECTED,
                            "BUY FILLED"
                        )

                    clientId.startsWith("W4B_") &&
                        status in setOf(
                            "CANCELED",
                            "REJECTED",
                            "EXPIRED"
                        ) &&
                        positions[symbol] == null ->
                        stateMachine.transition(
                            TradingState.READY_FLAT,
                            "BUY terminal $status"
                        )

                    side == "SELL" &&
                        status in setOf(
                            "NEW",
                            "PARTIALLY_FILLED"
                        ) ->
                        stateMachine.transition(
                            TradingState.EXIT_PENDING,
                            "SELL $status"
                        )
                }

                if (
                    status in setOf(
                        "FILLED",
                        "CANCELED",
                        "REJECTED",
                        "EXPIRED"
                    ) || execution == "TRADE"
                ) {
                    Thread {
                        runCatching {
                            Thread.sleep(120L)
                            recoverPendingEntries()
                            reconcilePositionsWithExchange()
                        }.onFailure {
                            if (!killLatched) {
                                setReconcileRequired(
                                    "executionReport reconciliation failed: " +
                                        (it.message ?: it.javaClass.simpleName)
                                )
                            }
                        }
                    }.apply {
                        isDaemon = true
                        start()
                    }
                }
            }

            "listStatus" -> {
                lastOrder = event
                val listStatusType =
                    event.optString("l").uppercase(Locale.US)
                val listOrderStatus =
                    event.optString("L").uppercase(Locale.US)

                if (
                    listStatusType.contains("EXEC") ||
                    listOrderStatus.contains("EXECUTING")
                ) {
                    stateMachine.transition(
                        TradingState.PROTECTED,
                        "OCO active"
                    )
                }

                if (
                    listStatusType.contains("ALL_DONE") ||
                    listStatusType == "ALL_DONE" ||
                    listOrderStatus.contains("ALL_DONE")
                ) {
                    stateMachine.transition(
                        TradingState.EXIT_PENDING,
                        "OCO completed"
                    )
                }

                Thread {
                    runCatching {
                        Thread.sleep(100L)
                        reconcilePositionsWithExchange()
                    }.onFailure {
                        if (!killLatched) {
                            setReconcileRequired(
                                "OCO event reconciliation failed: " +
                                    (it.message ?: it.javaClass.simpleName)
                            )
                        }
                    }
                }.apply {
                    isDaemon = true
                    start()
                }
            }

            "outboundAccountPosition",
            "balanceUpdate" -> {
                val balances =
                    event.optJSONArray("B")
                        ?: event.optJSONObject("a")
                            ?.optJSONArray("B")
                if (balances != null) {
                    for (i in 0 until balances.length()) {
                        val row = balances.optJSONObject(i) ?: continue
                        if (row.optString("a") == "USDT") {
                            val free =
                                row.optString("f").toDoubleOrNull()
                                    ?: row.optDouble("f", 0.0)
                            val locked =
                                row.optString("l").toDoubleOrNull()
                                    ?: row.optDouble("l", 0.0)
                            liveUsdtBalance = free + locked
                        }
                    }
                }
            }

            "eventStreamTerminated" -> {
                userStreamSyncRequired = true
                lastError =
                    "user ws: event stream terminated; reconnect + REST resync"
            }
        }
    }

    private fun reconcilePosition() {
        reconcilePositionsWithExchange()
    }

    /** Private-stream recovery must reconcile Futures orders/positions through the Execution Door. */
    private fun recoverPendingEntries() {
        requireSuccessfulFuturesReconciliation("USER_STREAM_PENDING_RECOVERY")
    }

    private fun adoptExistingProtection(
        symbol: String,
        qty: Double,
        entry: Double,
        stopDistance: Double,
        oco: JSONObject
    ): Protection {
        val rules = symbolFilters(symbol)
        val normalizedQty = floorStep(qty, rules.step)
        if (normalizedQty < rules.minQty) {
            error("Existing OCO quantity is below Binance minimum")
        }

        val stop = fmtPrice(
            entry * (1.0 - stopDistance),
            rules.tick
        ).toDouble()
        val take = fmtPrice(
            entry * (1.0 + stopDistance * 4.0),
            rules.tick
        ).toDouble()
        if (stop >= entry || take <= entry) {
            error("Invalid adopted OCO prices")
        }

        val listId = oco.optString("orderListId")
            .ifBlank { error("Existing OCO has no orderListId") }
        val clientId = oco.optString("listClientOrderId")
            .ifBlank { error("Existing OCO has no listClientOrderId") }

        return Protection(
            qty = normalizedQty,
            stop = stop,
            take = take,
            riskPct =
                ((entry - stop) / entry).coerceIn(0.0, 1.0) +
                    feeBufferPerSidePct * 2.0 +
                    maxSlippagePct,
            ocoClientId = clientId,
            ocoListId = listId
        )
    }

    @Synchronized
    /** Retired open-order audit delegates to the exchange-authoritative Futures coordinator. */
    private fun auditManagedOpenOrders() {
        requireSuccessfulFuturesReconciliation("LEGACY_OPEN_ORDER_AUDIT")
    }

    /** Exchange reconciliation is exclusively owned by the USD-M Futures coordinator. */
    private fun reconcilePositionsWithExchange() {
        requireSuccessfulFuturesReconciliation("LEGACY_POSITION_RECONCILIATION_REQUEST")
    }

    private fun hasAnyOpenListForSymbol(
        response: JSONObject?,
        symbol: String
    ): Boolean {
        if (response == null) return false
        val rows =
            response.optJSONArray("orderList")
                ?: response.optJSONArray("ordersLists")
                ?: response.optJSONArray("orderLists")
                ?: return false

        for (i in 0 until rows.length()) {
            val row = rows.optJSONObject(i) ?: continue
            if (row.optString("symbol") == symbol) {
                return true
            }
        }
        return false
    }

    private fun openListsContainsListId(
        response: JSONObject?,
        symbol: String,
        listId: String
    ): Boolean {
        if (response == null || listId.isBlank()) return false
        val rows =
            response.optJSONArray("orderList")
                ?: response.optJSONArray("ordersLists")
                ?: response.optJSONArray("orderLists")
                ?: return false

        for (i in 0 until rows.length()) {
            val row = rows.optJSONObject(i) ?: continue
            if (
                row.optString("symbol") == symbol &&
                row.optString("orderListId") == listId
            ) {
                return true
            }
        }
        return false
    }

    private fun openListsContains(
        response: JSONObject?,
        symbol: String,
        clientId: String
    ): Boolean {
        if (response == null) return false
        val rows =
            response.optJSONArray("orderList")
                ?: response.optJSONArray("ordersLists")
                ?: response.optJSONArray("orderLists")
                ?: return false

        for (i in 0 until rows.length()) {
            val row = rows.optJSONObject(i) ?: continue
            if (
                row.optString("symbol") == symbol &&
                row.optString("listClientOrderId") ==
                    clientId
            ) {
                return true
            }
        }
        return false
    }

    private fun recoverMissingStructuralStop(
        symbol: String,
        direction: String,
        markPrice: Double,
        quantity: Double,
        entryPrice: Double
    ): RecoveredStructuralStop? = runCatching {
        require(symbol.uppercase(Locale.US) in coreSymbols)
        require(markPrice.isFinite() && markPrice > 0.0)
        require(quantity.isFinite() && quantity > 0.0)
        require(entryPrice.isFinite() && entryPrice > 0.0)

        val nowMs = futuresMarketData.exchangeNowMs()
        val oneHourMs = frameSeconds("1h") * 1000L
        val closed = fetchCandles(symbol, "1h", 180).filter { candle ->
            futuresMarketData.isCandleOpenTimeClosed(candle.t, oneHourMs, nowMs)
        }
        require(closed.size >= 5) { "Five confirmed H1 bars are required for structural-stop recovery" }
        val latest = closed.last()
        require(nowMs >= latest.t + oneHourMs &&
            nowMs - (latest.t + oneHourMs) <= 2L * oneHourMs
        ) { "Latest closed H1 structure is stale" }

        val rules = symbolFilters(symbol)
        require(rules.tick.isFinite() && rules.tick > 0.0)
        val structure = closed.takeLast(5)
        val rawStop = when (direction.uppercase(Locale.US)) {
            "LONG" -> (structure.minOfOrNull { it.l } ?: return@runCatching null) - rules.tick
            "SHORT" -> (structure.maxOfOrNull { it.h } ?: return@runCatching null) + rules.tick
            else -> return@runCatching null
        }
        val stop = when (direction.uppercase(Locale.US)) {
            "LONG" -> normalizePrice(rawStop, rules.tick)
            "SHORT" -> normalizeTriggerPrice(rawStop, rules.tick)
            else -> return@runCatching null
        }
        require(stop.isFinite() && stop > 0.0 &&
            isProtectiveStopOnCorrectSide(direction, markPrice.toString(), stop.toString())
        ) { "Closed H1 structure cannot produce a stop on the protective side of current Futures mark" }
        if (rules.minPrice > 0.0) require(stop >= rules.minPrice)
        if (rules.maxPrice.isFinite()) require(stop <= rules.maxPrice)

        val account = parseFuturesAccountSnapshot(futuresCampaignCoordinator.accountSnapshot())
            ?: throw IllegalStateException("Futures account equity is unavailable for recovery-risk calculation")
        val riskPct = (kotlin.math.abs(entryPrice - stop) * quantity / account.equityUsdt)
        require(riskPct.isFinite() && riskPct > 0.0) {
            "Recovered structural-stop risk is unknown"
        }
        RecoveredStructuralStop(
            stopPrice = fmtPrice(stop, rules.tick),
            riskPct = riskPct
        )
    }.getOrNull()

    private fun normalizePrice(price: Double, tick: Double): Double {
        if (price <= 0.0 || tick <= 0.0) return price
        // On-grid decimal source values must not lose a whole tick because
        // Double division produces N - 1 ulp (BTC/ETH SHORT WM3 incident).
        return ExecutionMath.floorToStep(price, tick)
    }

    private fun normalizeTriggerPrice(price: Double, tick: Double): Double {
        if (price <= 0.0 || tick <= 0.0) return price
        return ExecutionMath.ceilToStep(price, tick)
    }

    private fun symbolFilters(symbol: String, requireVerifiedTick: Boolean = false): SymbolRules {
        val normalized = symbol.uppercase(Locale.US)
        require(normalized in coreSymbols) { "Symbol is outside the approved Futures universe" }
        val now = System.currentTimeMillis()
        val cached = futuresExchangeInfoCache
        val info = if (cached != null && now - cached.first < 300_000L) cached.second else {
            val loaded = futuresMarketData.exchangeInfo()
            futuresExchangeInfoCache = now to loaded
            loaded
        }
        val row = (info.optJSONArray("symbols") ?: JSONArray()).let { rows ->
            (0 until rows.length()).mapNotNull { rows.optJSONObject(it) }
                .firstOrNull { it.optString("symbol").uppercase(Locale.US) == normalized }
        } ?: throw IllegalStateException("Futures exchangeInfo has no contract $normalized")
        require(row.optString("status").equals("TRADING", true)) { "Futures contract $normalized is not TRADING" }
        val filters = row.optJSONArray("filters") ?: JSONArray()
        var step = 0.000001
        var minQty = 0.0
        var maxQty = Double.POSITIVE_INFINITY
        var marketStep = 0.0
        var marketMinQty = 0.0
        var marketMaxQty = Double.POSITIVE_INFINITY
        var tick = 0.000001
        var verifiedTick = false
        var minPrice = 0.0
        var maxPrice = Double.POSITIVE_INFINITY
        var minNotional = 0.0
        var maxNotional = Double.POSITIVE_INFINITY
        var percentUp = 0.0
        var percentDown = 0.0
        var bidUp = 0.0
        var bidDown = 0.0
        var askUp = 0.0
        var askDown = 0.0
        var avgPriceMins = 0
        var maxNumOrders = Int.MAX_VALUE
        var maxNumAlgoOrders = Int.MAX_VALUE
        var maxNumOrderLists = Int.MAX_VALUE
        var maxPosition = Double.POSITIVE_INFINITY
        for (i in 0 until filters.length()) {
            val f = filters.optJSONObject(i) ?: continue
            when (f.optString("filterType")) {
                "LOT_SIZE" -> {
                    step = f.optString("stepSize").toDoubleOrNull() ?: step
                    minQty = f.optString("minQty").toDoubleOrNull() ?: minQty
                    maxQty = f.optString("maxQty").toDoubleOrNull() ?: maxQty
                }
                "MARKET_LOT_SIZE" -> {
                    marketStep = f.optString("stepSize").toDoubleOrNull() ?: marketStep
                    marketMinQty = f.optString("minQty").toDoubleOrNull() ?: marketMinQty
                    marketMaxQty = f.optString("maxQty").toDoubleOrNull() ?: marketMaxQty
                }
                "PRICE_FILTER" -> {
                    val observedTick = f.optString("tickSize").toDoubleOrNull()
                    verifiedTick = observedTick != null && observedTick.isFinite() && observedTick > 0.0
                    tick = observedTick ?: tick
                    minPrice = f.optString("minPrice").toDoubleOrNull() ?: minPrice
                    maxPrice = f.optString("maxPrice").toDoubleOrNull() ?: maxPrice
                }
                "MIN_NOTIONAL", "NOTIONAL" -> {
                    minNotional = max(minNotional, f.optString("notional", f.optString("minNotional")).toDoubleOrNull() ?: 0.0)
                    maxNotional = min(maxNotional, f.optString("maxNotional").toDoubleOrNull() ?: Double.POSITIVE_INFINITY)
                }
                "PERCENT_PRICE" -> {
                    percentUp = f.optString("multiplierUp").toDoubleOrNull() ?: percentUp
                    percentDown = f.optString("multiplierDown").toDoubleOrNull() ?: percentDown
                    avgPriceMins = f.optInt("avgPriceMins", avgPriceMins)
                }
                "MAX_NUM_ORDERS" -> maxNumOrders = f.optInt("limit", f.optInt("maxNumOrders", maxNumOrders))
                "MAX_NUM_ALGO_ORDERS" -> maxNumAlgoOrders = f.optInt("limit", f.optInt("maxNumAlgoOrders", maxNumAlgoOrders))
                "MAX_POSITION" -> maxPosition = f.optString("maxPosition").toDoubleOrNull() ?: maxPosition
            }
        }
        if (requireVerifiedTick) check(verifiedTick) { "SYMBOL_TICK_UNVERIFIED" }
        require(step > 0.0 && tick > 0.0 && minQty > 0.0) { "Futures contract filters are incomplete for $normalized" }
        val decimals = ExecutionMath.decimalPlacesForIncrement(step)
        return SymbolRules(
            step = step, tick = tick, decimals = decimals, minQty = minQty, maxQty = maxQty,
            marketStep = marketStep, marketMinQty = marketMinQty, marketMaxQty = marketMaxQty,
            minPrice = minPrice, maxPrice = maxPrice, minNotional = minNotional, maxNotional = maxNotional,
            quoteOrderQtyMarketAllowed = false, ocoAllowed = false,
            percentUp = percentUp, percentDown = percentDown, bidPercentUp = bidUp, bidPercentDown = bidDown,
            askPercentUp = askUp, askPercentDown = askDown, avgPriceMins = avgPriceMins,
            maxNumOrders = maxNumOrders, maxNumAlgoOrders = maxNumAlgoOrders,
            maxNumOrderLists = maxNumOrderLists, maxPosition = maxPosition
        )
    }

    private fun floorStep(value: Double, step: Double): Double =
        if (step <= 0.0) value else ExecutionMath.floorToStep(value, step)

    private fun fmtQty(value: Double, decimals: Int): String =
        ExecutionMath.floorToScale(value, decimals)

    /**
     * A full-position market exit must preserve the exchange position amount exactly.
     * Flooring it can leave residual exposure, while the coordinator correctly rejects
     * a requested quantity that differs from live positionRisk. Validate against both
     * LOT_SIZE and MARKET_LOT_SIZE and serialize the original decimal amount unchanged.
     */
    private fun fullMarketCloseQuantity(positionAmount: String, rules: SymbolRules): String =
        ExecutionMath.exactFullMarketCloseQuantity(
            positionAmount = positionAmount,
            lotMinQty = rules.minQty.toString(),
            lotMaxQty = rules.maxQty.takeIf { it.isFinite() }?.toString(),
            lotStep = rules.step.toString(),
            marketMinQty = rules.marketMinQty.toString(),
            marketMaxQty = rules.marketMaxQty.takeIf { it.isFinite() }?.toString(),
            marketStep = rules.marketStep.toString()
        )

    private fun fmtPrice(value: Double, tick: Double): String {
        val rounded = if (tick > 0.0) {
            ExecutionMath.priceToTick(value, tick)
        } else value
        val decimals = ExecutionMath.decimalPlacesForIncrement(tick)
        return ExecutionMath.floorToScale(rounded, decimals)
    }

    private fun validateLimitPrice(
        symbol: String,
        side: String,
        price: Double,
        rules: SymbolRules
    ) {
        require(price > 0.0) { "Price must be positive" }

        if (rules.minPrice > 0.0) {
            require(price >= rules.minPrice) { "Price below Binance minPrice" }
        }
        if (rules.maxPrice.isFinite()) {
            require(price <= rules.maxPrice) { "Price above Binance maxPrice" }
        }

        val refPrice = runCatching {
            JSONObject(
                getBody("/fapi/v1/avgPrice?symbol=" + symbol)
            ).optString("price").toDoubleOrNull()
        }.getOrNull()?.takeIf { it > 0.0 } ?: return

        val lower =
            if (side == "SELL" && rules.askPercentDown > 0.0) {
                refPrice * rules.askPercentDown
            } else if (side == "BUY" && rules.bidPercentDown > 0.0) {
                refPrice * rules.bidPercentDown
            } else if (rules.percentDown > 0.0) {
                refPrice * rules.percentDown
            } else 0.0

        val upper =
            if (side == "SELL" && rules.askPercentUp > 0.0) {
                refPrice * rules.askPercentUp
            } else if (side == "BUY" && rules.bidPercentUp > 0.0) {
                refPrice * rules.bidPercentUp
            } else if (rules.percentUp > 0.0) {
                refPrice * rules.percentUp
            } else Double.POSITIVE_INFINITY

        require(price >= lower && price <= upper) {
            "Price outside Binance percent-price filter"
        }
    }

    private fun checkOcoCapacity(
        @Suppress("UNUSED_PARAMETER") symbol: String,
        @Suppress("UNUSED_PARAMETER") rules: SymbolRules
    ) {
        error("Legacy Spot OCO capacity checks are disabled; Futures coordinator owns order limits")
    }

    private data class Protection(
        val qty: Double,
        val stop: Double,
        val take: Double,
        val riskPct: Double,
        val ocoClientId: String,
        val ocoListId: String
    )

    private fun initialWilliamsStopDistance(candidate: BaseAnalysis): Double {
        val candles = candidate.candles
        if (candles.size < 20) return (candidate.atrPct * 2.0).coerceIn(0.01, 0.08)
        val prices = candles.map { it.c }
        val teeth = alligator(candles, candles.lastIndex).teeth
        var swingLow = Double.POSITIVE_INFINITY
        for (i in max(2, candles.lastIndex - 30)..candles.lastIndex - 2) {
            if (isDownFractal(candles, i)) swingLow = min(swingLow, candles[i].l)
        }
        val reference = prices.last()
        val atr = reference * candidate.atrPct
        val structuralStop = min(
            if (swingLow.isFinite()) swingLow else reference - atr * 2.0,
            teeth
        ) - atr * 0.15
        return ((reference - structuralStop) / reference).coerceIn(0.005, 0.08)
    }

    private fun estimateMarketBuySlippage(
        symbol: String,
        quoteNotional: Double
    ): Pair<Double, Double> {
        require(quoteNotional > 0.0)

        // Prefer the continuously maintained local L2 book. A REST snapshot
        // remains a safety fallback if the stream is not synchronized yet.
        orderBookCache.estimateBuy(symbol, quoteNotional)?.let { return it }

        val book = JSONObject(
            getBody("/fapi/v1/depth?symbol=" + symbol + "&limit=100")
        )
        val asks = book.optJSONArray("asks")
            ?: error("Order book has no asks for $symbol")
        require(asks.length() > 0) { "Order book is empty for $symbol" }

        var remainingQuote = quoteNotional
        var consumedBase = 0.0
        var consumedQuote = 0.0
        var bestAsk = 0.0

        for (i in 0 until asks.length()) {
            val row = asks.optJSONArray(i) ?: continue
            val price = row.optString(0).toDoubleOrNull() ?: continue
            val qty = row.optString(1).toDoubleOrNull() ?: continue
            if (price <= 0.0 || qty <= 0.0) continue
            if (bestAsk <= 0.0) bestAsk = price

            val levelQuote = price * qty
            val usedQuote = min(remainingQuote, levelQuote)
            consumedQuote += usedQuote
            consumedBase += usedQuote / price
            remainingQuote -= usedQuote
            if (remainingQuote <= 1e-9) break
        }

        require(remainingQuote <= 1e-9) {
            "Insufficient visible ask liquidity for $symbol"
        }
        require(bestAsk > 0.0 && consumedBase > 0.0) {
            "Invalid order book for $symbol"
        }

        val vwap = consumedQuote / consumedBase
        val slippage = (vwap / bestAsk - 1.0).coerceAtLeast(0.0)
        return vwap to slippage
    }

    /**
     * UI / legacy callers only receive last confirmed Futures account equity.
     * An unavailable account is 0, not a synthetic free-balance-plus-notional estimate.
     */
    private fun estimateManagedEquity(): Double =
        liveFuturesEquity.takeIf { it.isFinite() && it > 0.0 } ?: 0.0

    /**
     * Retired Spot-era direct execution implementation. Keeping a hard failure at
     * this entry point prevents future callers from bypassing the Futures coordinator.
     */
    private fun executeBuyWithProtection(
        @Suppress("UNUSED_PARAMETER") candidate: BaseAnalysis,
        @Suppress("UNUSED_PARAMETER") gated: Boolean = false
    ) {
        error("Legacy direct BUY execution is disabled; CampaignEngine is canonical")
    }

    private fun createProtection(
        @Suppress("UNUSED_PARAMETER") symbol: String,
        @Suppress("UNUSED_PARAMETER") qty: Double,
        @Suppress("UNUSED_PARAMETER") entry: Double,
        @Suppress("UNUSED_PARAMETER") stopDistance: Double
    ): Protection {
        error("Legacy Spot OCO protection is disabled; use Futures Algo Order protection")
    }

    private fun campaignSignalId(symbol: String, frame: String, type: String, barTimeMs: Long): String =
        symbol.uppercase(Locale.US) + ":" +
            frame.lowercase(Locale.US) + ":" +
            type.uppercase(Locale.US) + ":" +
            barTimeMs

    private fun shiftedSeries(values: List<Double>, shift: Int): List<Double> =
        List(values.size) { i ->
            val source = i - shift
            if (source >= 0) values[source] else Double.NaN
        }

    private data class ClosedEditionKey(val symbol:String,val frame:String,val tick:Double,
        val profile:String,val exitMode:Boolean,val fingerprint:String)
    private val closedEditionMemo=ClosedStructureMemo<ClosedEditionKey,List<CampaignSignalN>>(512)
    private val chartIndicatorMemo=ClosedStructureMemo<String,String>(256)

    private fun editionCampaignSignals(symbol:String,candles:List<CandleN>,frame:String,tick:Double,
        profile:String=williamsUnifiedProfile,exitMode:Boolean=false,
        strictScanner:Boolean=false):List<CampaignSignalN> {
        val bookSeriesBlocker = if(candles.any { !it.exchangeClosed }) "UNCONFIRMED_CLOSED_CANDLE"
            else williamsEditionSignalSeriesBlocker(
                candles.map { WilliamsWaveBar(it.t,it.o,it.h,it.l,it.c,it.v) }, frame
            )
        if(bookSeriesBlocker != null) {
            // A gap across two supposed adjacent AO/fractal confirmation bars
            // cannot become an apparently normal TC2 signal. Invalid history
            // is NOT equivalent to a valid scan with no candidate.
            if(profile==williamsUnifiedProfile && !exitMode) for(source in williamsSourceProfiles) {
                executionStore.writeState("edition_observation_"+symbol+"_"+source,
                    JSONObject().put("profile", source).put("execution_role",
                        if(williamsVerifiedNewRiskSource(source)) "LIVE" else "OBSERVE")
                        .put("state", "HISTORY_INVALID")
                        .put("reason", bookSeriesBlocker)
                        .put("as_of_close_ms", candles.lastOrNull()?.let { it.t+WILLIAMS_H1_MS } ?: 0L)
                        .put("signal_count", 0).put("can_place_orders", false).toString())
            }
            if (strictScanner) error("H1_HISTORY_UNVERIFIED: $bookSeriesBlocker")
            return emptyList()
        }
        if(profile==williamsUnifiedProfile) {
            // One causal H1 snapshot, three independent rule extractors. Preserve
            // each source on its own signal for replay, journal and risk controls.
            return williamsSourceProfiles.flatMap { source ->
                val result=runCatching { editionCampaignSignals(symbol,candles,frame,tick,source,exitMode) }
                if(!exitMode) executionStore.writeState("edition_observation_"+symbol+"_"+source,JSONObject()
                    .put("profile",source).put("execution_role",if(williamsVerifiedNewRiskSource(source)) "LIVE" else "OBSERVE")
                    .put("state",if(result.isFailure) "ANALYSIS_FAILED" else if(result.getOrNull().isNullOrEmpty()) "NO_VALID_FORMATION" else "FORMATION_OBSERVED")
                    .put("error_type",result.exceptionOrNull()?.javaClass?.simpleName ?: JSONObject.NULL)
                    .put("as_of_close_ms",candles.lastOrNull()?.let { it.t+WILLIAMS_H1_MS } ?: 0L)
                    .put("signal_count",result.getOrNull()?.size ?: 0).put("can_place_orders",false).toString())
                // Optional observers may fail without vetoing TC2. A failed TC2
                // extractor, however, must not look like a successful empty scan.
                if (strictScanner && source == williamsTc2Profile) result.getOrThrow()
                else result.getOrDefault(emptyList())
            }.distinctBy { it.signalId }.sortedWith(
                compareBy<CampaignSignalN> { it.signalBarTimeMs }.thenBy { it.signalId })
        }
        // Only the deterministic leaf extraction is cached. The unified
        // wrapper still records source evidence; the caller still checks
        // current quote, expiration, invalidation, ownership and risk.
        val input=candles.toList()
        val key=ClosedEditionKey(symbol,frame,tick,profile,exitMode,closedCandleFingerprint(input))
        return closedEditionMemo.getOrCompute(key) {
            computeClosedEditionSignals(symbol,input,frame,tick,profile,exitMode)
        }
    }

    private fun computeClosedEditionSignals(symbol:String,candles:List<CandleN>,frame:String,
        tick:Double,profile:String,exitMode:Boolean):List<CampaignSignalN> {
        if(profile==williamsTc2Profile) return longCampaignSignals(symbol,candles,frame,tick)+shortCampaignSignals(symbol,candles,frame,tick)
        if(profile !in williamsSourceProfiles || frame!="1h" || candles.size<45) return emptyList()
        val bars=candles.map { WilliamsWaveBar(it.t,it.o,it.h,it.l,it.c,it.v) }
        if(!validWilliamsEditionBars(bars) || bars.zipWithNext().any { (a,b) -> b.t-a.t!=3_600_000L }) return emptyList()
        val jaw=williamsAlligatorLine(candles,13,8).map { it ?: Double.NaN }
        val teeth=williamsAlligatorLine(candles,8,5).map { it ?: Double.NaN }
        val lips=williamsAlligatorLine(candles,5,3).map { it ?: Double.NaN }
        val oscillatorPoints=exactCandleOscillators(candles)
        val aos=oscillatorPoints.map { it.ao }
        val acs=oscillatorPoints.map { it.ac }
        val rhythm=williamsCourseRhythm(bars)
        return listOf("LONG","SHORT").flatMap { side ->
            val direction=if(side=="LONG") "UP" else "DOWN"
            val setups=if(profile==williamsNtdProfile) williamsNtdSetups(side,bars,jaw,teeth,lips,aos,acs,tick,exitMode)
                else listOfNotNull(williamsCourseHumpSetup(side,bars,tick),williamsCourseThumbSetup(side,bars,tick),williamsCourseSquatSetup(side,bars,tick)).filter {
                    exitMode || when(it.kind) {
                        "COURSE_HUMP" -> rhythm.second==direction
                        "COURSE_SQUAT" -> rhythm.first==direction && rhythm.second==direction
                        else -> true
                    }
                }
            setups.filter { (profile==williamsNtdProfile && it.kind=="FRACTAL") ||
                bars.last().t-bars[it.knownIndex].t<18_000_000L }.map { setup ->
                val type=(if(side=="SHORT") "SHORT_" else "")+setup.kind
                val whenMs=bars[setup.knownIndex].t
                val id=if(setup.kind=="BALANCE_LINE") "$profile:$symbol:$frame:$side:BALANCE_LINE:${setup.context.getString("formation_key")}" else profile+":"+campaignSignalId(symbol,frame,type,whenMs)
                CampaignSignalN(id,type,setup.role,whenMs,
                    setup.trigger,setup.stop,teeth.last(),setup.invalidation,profile+": "+setup.kind,
                    profile,setup.executionSemantics,setup.context.toString(),
                    setup.context.optInt("formation_index",setup.context.optInt("base_index",setup.context.optInt("start_index",setup.context.optInt("thumb_index",setup.knownIndex))))
                        .takeIf { it in bars.indices }?.let { bars[it].t } ?: whenMs)
            }
        }.distinctBy { it.signalId }.sortedBy { it.signalBarTimeMs }
    }

    private fun longCampaignSignals(
        symbol: String,
        candles: List<CandleN>,
        frame: String,
        tick: Double,
        // The SHORT scanner reuses mirrored geometry; reflected floating
        // OHLC are not exchange grid prices and must not be grid-validated.
        sourceExchangePrices: Boolean = true,
        sourceAo: DoubleArray? = null
    ): List<CampaignSignalN> {
        if (candles.size < 45 || tick <= 0.0) return emptyList()
        // A mirrored price list is not exact source OHLC. Require its source-derived AO.
        val aos = sourceAo ?: if (sourceExchangePrices) exactAoSeries(candles) else return emptyList()
        if (aos.size != candles.size) return emptyList()

        val jawS = williamsAlligatorLine(candles, 13, 8).map { it ?: Double.NaN }
        val teethS = williamsAlligatorLine(candles, 8, 5).map { it ?: Double.NaN }
        val lipsS = williamsAlligatorLine(candles, 5, 3).map { it ?: Double.NaN }

        fun bullishAlligator(i: Int): Boolean =
            i in candles.indices &&
                jawS[i].isFinite() &&
                teethS[i].isFinite() &&
                lipsS[i].isFinite() &&
                lipsS[i] > teethS[i] &&
                teethS[i] > jawS[i] &&
                candles[i].c > lipsS[i]

        val waveBars = candles.map { WilliamsWaveBar(it.t,it.o,it.h,it.l,it.c,it.v) }
        fun angulationProof(i:Int)=williamsAngulation("LONG",waveBars.take(i+1),
            jawS.take(i+1),teethS.take(i+1),lipsS.take(i+1),
            expectedStepMs=if(frame=="1h") WILLIAMS_H1_MS else null)

        val current = candles.lastIndex
        val out = mutableListOf<CampaignSignalN>()

        // Reject a pending stop-entry if any later closed bar already crossed it.
        // Otherwise a restart/scan gap could resurrect a consumed signal and enter late.
        fun triggerStillPending(signalIndex: Int, trigger: Double): Boolean {
            if (signalIndex !in candles.indices || !trigger.isFinite() || trigger <= 0.0) return false
            if (candles[current].c >= trigger) return false
            for (later in signalIndex + 1..current) {
                if (candles[later].h >= trigger) return false
            }
            return true
        }

        // WM1: bullish reversal bar. It is the context bar; execution waits
        // for a break above its high. Countertrend WM1 is intentionally allowed.
        // Scan all available closed H1 history. Age alone is not structural invalidation.
        val reversalStart = 2
        for (i in candles.lastIndex downTo reversalStart) {
            val priorLow = candles[i - 1].l
            // TC2 PDF125 expects prior-trend AO colour; PDF131 adds that
            // without that momentum context this is NOT a countertrend trade.
            // Conservative source-qualified WM1 gate remains mandatory.
            val wm1AoBlocker=williamsFirstWiseManAoBlocker(
                "LONG",aos[i],aos[i-1])
            if (wm1AoBlocker==null &&
                validWilliamsReversalBar("LONG",waveBars[i],priorLow,
                    listOf(jawS[i],teethS[i],lipsS[i]),angulationProof(i).score)) {
                val levels=if(sourceExchangePrices)
                    exactTc2WiseManPriceBarLevels("LONG",waveBars[i],tick)
                    else Tc2WiseManPriceBarLevels(candles[i].h+tick,candles[i].l-tick,
                        candles[i].h,candles[i].l)
                if(levels==null) continue
                val trigger=levels.trigger
                if (triggerStillPending(i, trigger)) {
                    out += CampaignSignalN(
                        signalId = campaignSignalId(symbol, frame, "REVERSAL", candles[i].t),
                        type = "REVERSAL",
                        role = "ENTRY",
                        signalBarTimeMs = candles[i].t,
                        triggerPrice = trigger,
                        protectivePrice = levels.protective,
                        teethAtDetection = teethS[i].takeIf { it.isFinite() } ?: 0.0,
                        invalidationPrice = levels.protective,
                        reason = "WM1 bullish reversal with mouth-anchored angulation; waiting above signal-bar high",
                        setupContext = JSONObject()
                            .put("angulation",angulationProof(i).toJson())
                            .put("wm1_ao_color",when {
                                !aos[i].isFinite() || !aos[i-1].isFinite() -> "UNAVAILABLE"
                                aos[i]<aos[i-1] -> "RED"
                                aos[i]>aos[i-1] -> "GREEN"
                                else -> "UNCHANGED"
                            })
                            .put("wm1_ao_opposite_color_observed",
                                aos[i].isFinite() && aos[i-1].isFinite() &&
                                aos[i]<aos[i-1])
                            .put("wm1_ao_qualifies_book_countertrend",true)
                            .put("wm1_ao_color_is_mandatory",true)
                            .put("wm1_ao_rule_reference","TC2_PDF125_AND_131_COUNTERTREND_CONTEXT")
                            .put("validity_policy","CAUSAL_TC2_UNTIL_TRIGGER_INVALIDATION_OR_REPLACEMENT")
                            .put("h1_closed_at_ms",candles.last().t+WILLIAMS_H1_MS)
                            .toString()
                    )
                }
                break
            }
        }

        // WM2 (Super AO) is an independent Wise-Man setup. Do not require a
        // WM3/fractal event as a hidden prerequisite: the first presenting Wise-Man
        // may initiate a campaign, while the pending stop entry still needs a valid
        // trigger, risk approval, and exchange-side protection.
        // WM2: the trigger belongs to the third AO rising bar, not the first
        // bar found while walking backward. Super AO is independent of WM3/fractals.
        val streak = williamsTc2ConsecutiveAoRise(candles.lastIndex, 34) { i ->
            aos[i]
        }
        if (streak >= 3) {
            val signalIndex = candles.lastIndex - (streak - 3)
            if (signalIndex in 35..candles.lastIndex) {
                val sourceLevel=if(sourceExchangePrices)
                    exactTc2WiseManPriceBarLevels("LONG",waveBars[signalIndex],tick)
                    else Tc2WiseManPriceBarLevels(candles[signalIndex].h+tick,
                        candles[signalIndex].l-tick,candles[signalIndex].h,candles[signalIndex].l)
                if (sourceLevel!=null) {
                    val trigger=sourceLevel.trigger
                    val structuralStop = williamsTc2SuperAoInitialStop(
                        "LONG",waveBars,signalIndex,tick,
                        sourceExchangePrices=sourceExchangePrices
                    )
                    if (structuralStop != null &&
                        abs(structuralStop-sourceLevel.protective)<=tick*.001 &&
                        structuralStop<trigger && triggerStillPending(signalIndex, trigger)) {
                        out += CampaignSignalN(
                        signalId = campaignSignalId(symbol, frame, "SUPER_AO", candles[signalIndex].t),
                        type = "SUPER_AO",
                        role = "ENTRY",
                        signalBarTimeMs = candles[signalIndex].t,
                        triggerPrice = trigger,
                        protectivePrice = structuralStop,
                        teethAtDetection = teethS[signalIndex].takeIf { it.isFinite() } ?: 0.0,
                        invalidationPrice = structuralStop,
                        reason = "WM2 Super AO: third rising AO bar; initial stop behind its signal price bar",
                        setupContext = JSONObject().put("initial_stop_rule","TC2_SUPER_AO_SIGNAL_BAR")
                            .put("initial_stop_window",1).put("third_ao_bar_at_ms",candles[signalIndex].t)
                            .put("risk_stop_at_price",structuralStop)
                            .put("validity_policy","CAUSAL_TC2_UNTIL_TRIGGER_INVALIDATION_OR_REPLACEMENT")
                            .put("h1_closed_at_ms",candles.last().t+WILLIAMS_H1_MS).toString()
                        )
                    }
                }
            }
        }

        // WM3: most recent confirmed buy fractal. The pivot defines the level, but
        // the signal timestamp is the second right-hand bar close when the
        // five-bar fractal first becomes knowable. Never backdate a decision.
        val fractal = if(sourceExchangePrices)
            selectWilliamsPendingFractal("LONG",waveBars,teethS,tick)
        else selectWilliamsPendingFractal("LONG",waveBars,teethS,tick,
            requireSourceTickGrid=false)
        if (fractal != null) {
            val exact=if(sourceExchangePrices)
                exactTc2LongFractalLevels(waveBars,
                    candles[fractal.center].t,candles[fractal.groupStart].t,
                    candles[fractal.confirmation].t,tick)
                else Tc2LongFractalSourceLevels(fractal.trigger,fractal.protective,
                    waveBars[fractal.center].h,waveBars[fractal.center].l)
            // A mirrored selection or binary rounding is not an authority
            // for an exchange tick; refuse on an actual source disagreement.
            if(exact!=null &&
                (!sourceExchangePrices || (abs(exact.trigger-fractal.trigger)<=tick*.001 &&
                    abs(exact.protective-fractal.protective)<=tick*.001)) &&
                triggerStillPending(fractal.center,exact.trigger)) {
                out += CampaignSignalN(
                    signalId=campaignSignalId(symbol,frame,"FRACTAL",candles[fractal.center].t),
                    type="FRACTAL",role="ENTRY",signalBarTimeMs=candles[fractal.confirmation].t,
                    triggerPrice=exact.trigger,protectivePrice=exact.protective,
                    teethAtDetection=fractal.currentTeeth,invalidationPrice=exact.protective,
                    reason="WM3 eligible confirmed fractal outside Teeth; waiting for actual trigger",
                    setupContext=JSONObject()
                        .put("wise_man","WM3")
                        .put("signal_family","CONFIRMED_FRACTAL")
                        .put("fractal_center_time_ms",candles[fractal.center].t)
                        .put("fractal_group_start_time_ms",candles[fractal.groupStart].t)
                        .put("fractal_confirmation_time_ms",candles[fractal.confirmation].t)
                        .put("teeth_filter_verified",true)
                        .put("validity_policy","CAUSAL_TC2_UNTIL_TRIGGER_INVALIDATION_OR_REPLACEMENT")
                        .put("h1_closed_at_ms",candles.last().t+WILLIAMS_H1_MS)
                        .apply { if(sourceExchangePrices) {
                            put("book_price_source","ORIGINAL_EXCHANGE_OHLC")
                                .put("book_pivot_high",exact.pivotHigh)
                                .put("book_stop_window_low",exact.stopWindowLow)
                                .put("book_tick",tick)
                                .put("book_trigger_exact",exact.trigger)
                                .put("book_protective_exact",exact.protective)
                        } }.toString(),
                    formationAtMs=candles[fractal.center].t)
            }
        }

        // Keep at most one signal per family, ordered by formation time. The
        // campaign engine chooses the earliest still-valid first-entry signal.
        return out.distinctBy { it.signalId }.sortedBy { it.signalBarTimeMs }
    }

    /**
     * Bearish mirror of the confirmed Williams entry families.
     *
     * Reflecting OHLC around a fixed positive constant reverses price direction while
     * preserving candle geometry and indicator ordering. We reuse the same confirmed
     * fractal / AO / Alligator implementation, then map trigger and invalidation levels
     * back to real prices. This is signal generation only: the legacy Spot execution
     * path is deliberately not allowed to submit these or any other orders.
     */
    private fun shortCampaignSignals(
        symbol: String,
        candles: List<CandleN>,
        frame: String,
        tick: Double
    ): List<CampaignSignalN> {
        if (candles.size < 45 || tick <= 0.0) return emptyList()
        val reflection = candles.maxOf { it.h } + candles.minOf { it.l }
        if (!reflection.isFinite() || reflection <= 0.0) return emptyList()
        val reflected = candles.map { candle ->
            CandleN(
                t = candle.t,
                o = reflection - candle.o,
                h = reflection - candle.l,
                l = reflection - candle.h,
                c = reflection - candle.c,
                v = candle.v
            )
        }
        val sourceBars = candles.map { WilliamsWaveBar(it.t,it.o,it.h,it.l,it.c,it.v) }
        // AO(reflected) = -AO(original) mathematically. Never re-round reflected OHLC.
        val mirroredAo = exactAoSeries(candles).also { values ->
            for (i in values.indices) values[i] = -values[i]
        }
        return longCampaignSignals(symbol, reflected, frame, tick,
            sourceExchangePrices=false, sourceAo=mirroredAo).mapNotNull { signal ->
            // Reflection determines the BOOK signal geometry only; the original
            // Binance candle, not a reflected Double, determines monetary ticks.
            val sourceFractal = if (signal.type == "FRACTAL") {
                val proof = runCatching { JSONObject(signal.setupContext) }.getOrNull()
                    ?: return@mapNotNull null
                exactTc2ShortFractalLevels(sourceBars,
                    proof.optLong("fractal_center_time_ms", -1L),
                    proof.optLong("fractal_group_start_time_ms", -1L),
                    proof.optLong("fractal_confirmation_time_ms", -1L), tick)
                    ?: return@mapNotNull null
            } else null
            val sourceBarLevels=if(signal.type in setOf("REVERSAL","SUPER_AO")) {
                // WM1: reversal price bar. WM2: the third directional AO bar.
                // Both are identified by the original closed bar time.
                val originalBar=sourceBars.singleOrNull { it.t==signal.signalBarTimeMs }
                    ?: return@mapNotNull null
                exactTc2WiseManPriceBarLevels("SHORT",originalBar,tick)
                    ?: return@mapNotNull null
            } else null
            if(sourceFractal==null && sourceBarLevels==null)
                return@mapNotNull null
            val sourceTrigger=sourceFractal?.trigger ?: sourceBarLevels!!.trigger
            val sourceStop=sourceFractal?.protective ?: sourceBarLevels!!.protective
            val reflectedTrigger = reflection - signal.triggerPrice
            val reflectedStop = reflection - signal.protectivePrice
            // Reflected prices are only consistency evidence; never the order
            // price. Even WM1/WM2 may be one tick wrong after floating division.
            if(abs(reflectedTrigger-sourceTrigger)>tick*.001 ||
                abs(reflectedStop-sourceStop)>tick*.001)
                return@mapNotNull null
            val trigger=sourceTrigger
            val stop=sourceStop
            // A short entry must trigger below current price and its protective stop
            // must be above entry. Invalid reflected levels are rejected, never guessed.
            val current = candles.last().c
            if (!trigger.isFinite() || !stop.isFinite() ||
                trigger <= 0.0 || stop <= trigger || trigger >= current
            ) return@mapNotNull null
            val sourceContext = JSONObject(reflectedTc2SetupContext(signal.type, signal.setupContext, reflection))
            sourceContext.put("short_price_source","ORIGINAL_EXCHANGE_OHLC")
                .put("book_tick",tick)
                .put("book_trigger_exact",trigger)
                .put("book_protective_exact",stop)
            if(sourceFractal!=null) sourceContext
                .put("book_pivot_low",sourceFractal.pivotLow)
                .put("book_stop_window_high",sourceFractal.stopWindowHigh)
            if(sourceBarLevels!=null) sourceContext
                .put("book_source_bar_high",sourceBarLevels.sourceHigh)
                .put("book_source_bar_low",sourceBarLevels.sourceLow)
                .put("book_source_bar_time_ms",signal.signalBarTimeMs)
                .apply { if(has("risk_stop_at_price")) put("risk_stop_at_price",stop) }
            signal.copy(
                signalId = campaignSignalId(
                    symbol, frame, "SHORT_" + signal.type, signal.formationAtMs
                ),
                type = "SHORT_" + signal.type,
                triggerPrice = trigger,
                protectivePrice = stop,
                teethAtDetection = reflection-signal.teethAtDetection,
                setupContext = sourceContext.toString(),
                invalidationPrice = stop,
                reason = signal.reason.replace("bullish","bearish").replace("above signal-bar high","below signal-bar low")
                    .replace("rising AO","falling AO").replace("above price bar","below price bar")
            )
        }.distinctBy { it.signalId }.sortedBy { it.signalBarTimeMs }
    }

    private fun h1EntryParent(signal:CampaignSignalN)=WilliamsH1Parent(signal.signalId,
        campaignSignalDirection(signal.type).orEmpty(),signal.signalBarTimeMs,signal.triggerPrice,signal.protectivePrice,
        williamsH1SignalExpiry(signal.signalBarTimeMs,signal.type,signal.strategyProfile).takeIf { it>0L } ?: Long.MAX_VALUE)

    /** Reconstruct causal H1 prefixes so crossing the old H1 trigger does not erase the parent
     * while it waits for the next fresh H1 snapshot. Structural invalidation,
     * not age, owns TC2 signal validity. */
    private fun h1ContextCampaignSignals(symbol:String,input:List<CandleN>,tick:Double,
        strictScanner:Boolean=false):List<CampaignSignalN> {
        val now=futuresMarketData.exchangeNowMs()
        if (strictScanner) {
            val blocker = scannerH1HistoryBlocker(input, now)
            check(blocker == null) { blocker.orEmpty() }
        }
        val bars=input.filter { it.t>0 && it.t+WILLIAMS_H1_MS<=now }
        val historyBlocker=williamsClosedH1HistoryBlocker(bars.map { WilliamsWaveBar(it.t,it.o,it.h,it.l,it.c,it.v) },now)
        if (historyBlocker != null) {
            if (strictScanner) error(historyBlocker)
            return emptyList()
        }
        val contractPrice=futuresMarketData.price(symbol)
        val out=mutableListOf<CampaignSignalN>()
        // Preserve the RAW closed-H1 candidates separately from those that
        // survived age, fractal/level, and later-opposition lifecycle checks.
        // A raw formation is never permission to send a Futures order.
        val rawCurrent = mutableListOf<CampaignSignalN>()
        for(omitted in 0..minOf(4,bars.size-45)) {
            val prefix=bars.take(bars.size-omitted)
            val signals=editionCampaignSignals(symbol,prefix,"1h",tick,
                if(omitted==0) williamsUnifiedProfile else williamsExecutionProfile, strictScanner=strictScanner)
            if (omitted == 0) rawCurrent.addAll(signals)
            out+=signals.filter { signal ->
                if(signal.strategyProfile!=williamsTc2Profile || signal.role!="ENTRY") omitted==0 &&
                    (signal.strategyProfile!=williamsNtdProfile || signal.executionSemantics=="MARKET_ON_CLOSE" ||
                        williamsH1ParentInvalidation(h1EntryParent(signal),
                            bars.map { WilliamsWaveBar(it.t,it.o,it.h,it.l,it.c,it.v) },contractPrice,now)==null)
                else williamsH1SignalTimeEligible(signal.signalBarTimeMs,signal.type,signal.strategyProfile,now) &&
                    williamsH1ParentInvalidation(h1EntryParent(signal),
                        bars.map { WilliamsWaveBar(it.t,it.o,it.h,it.l,it.c,it.v) },contractPrice,now,
                        protectiveBoundaryActive=!williamsStructuralFractal(signal.type,signal.strategyProfile))==null
            }
        }
        val oppositeCandidates=h1OppositionCandidates(symbol,bars,tick,williamsProfile)
        val sourceEvidence=oppositeCandidates.map { scenarioSignal(it) }
        val waveBars=bars.map { WilliamsWaveBar(it.t,it.o,it.h,it.l,it.c,it.v) }
        val lifecycle=JSONArray()
        val valid=out.distinctBy { it.signalId }.filter { signal ->
            if(signal.strategyProfile!=williamsExecutionProfile || signal.role!="ENTRY") return@filter true
            val parent=h1EntryParent(signal)
            val assessment=assessWilliamsScenarioOpposition(parent.direction,parent.knownAt,
                sourceEvidence.filter { it.profile==signal.strategyProfile },waveBars,contractPrice,now)
            lifecycle.put(JSONObject().put("parent_id",parent.signalId).put("direction",parent.direction)
                .put("state",if(assessment.blocker==null) "VALID_CONTEXT" else if(assessment.opposition!=null) "REVOKED" else "UNVERIFIED")
                .put("reason",assessment.blocker ?: "NO_LATER_TRIGGERED_OPPOSITION")
                .put("opposition",assessment.opposition?.toJson() ?: JSONObject.NULL)
                .put("uncertain",JSONArray(assessment.uncertain.map { it.toJson() })))
            assessment.blocker==null
        }.sortedBy { it.signalBarTimeMs }
        check(executionStore.writeState("decision_h1_parent_lifecycle_"+symbol,JSONObject()
            .put("observed_at_ms",now).put("trigger_price_basis","CONTRACT_PRICE").put("parents",lifecycle).toString())) { "H1_LIFECYCLE_PROOF_NOT_DURABLE" }
        // Read-only explanation of a genuinely rejected TC2 signal. The raw
        // source count can be nonzero while the qualified H1 trade count is zero
        // (see LTCUSDT diagnostics #17). Never conflate those scopes again.
        val qualifiedIds=valid.filter {
            it.strategyProfile==williamsTc2Profile && it.role=="ENTRY"
        }.map { it.signalId }.toSet()
        val rawTc2=rawCurrent.filter { it.strategyProfile==williamsTc2Profile }
        val decisions=JSONArray()
        for (signal in rawCurrent.takeLast(32)) {
            val isTc2 = signal.strategyProfile==williamsTc2Profile
            val reason = when {
                !isTc2 -> "OBSERVATION_ONLY_DIFFERENT_BOOK_PROFILE"
                signal.role != "ENTRY" -> "ADDITION_REQUIRES_OWNED_CAMPAIGN"
                !williamsH1SignalTimeEligible(signal.signalBarTimeMs,
                    signal.type,signal.strategyProfile,now) -> "H1_SIGNAL_TIME_NOT_ELIGIBLE"
                else -> {
                    val blocker = runCatching { williamsH1ParentInvalidation(
                        h1EntryParent(signal),waveBars,contractPrice,now,
                        protectiveBoundaryActive=!williamsStructuralFractal(signal.type,signal.strategyProfile)) }
                    when {
                        blocker.isFailure -> "PARENT_INVALIDATION_CHECK_UNVERIFIED"
                        blocker.getOrNull()!=null -> "PARENT_INVALIDATED:" +
                            safeDiagnosticText(blocker.getOrNull().orEmpty())
                        signal.signalId !in qualifiedIds ->
                            "H1_OPPOSITION_OR_PARENT_LIFECYCLE_REJECTED"
                        else -> "QUALIFIED_H1_SIGNAL_NOT_ORDER_AUTHORITY"
                    }
                }
            }
            decisions.put(JSONObject()
                .put("signal_id",signal.signalId)
                .put("source",signal.strategyProfile)
                .put("signal_type",signal.type)
                .put("role",signal.role)
                .put("direction",campaignSignalDirection(signal.type) ?: "UNKNOWN")
                .put("signal_bar_time_ms",signal.signalBarTimeMs)
                .put("known_at_ms",signal.signalBarTimeMs+WILLIAMS_H1_MS)
                .put("trigger_price",signal.triggerPrice)
                .put("protective_price",signal.protectivePrice)
                .put("qualified_for_h1_candidate",isTc2 && signal.signalId in qualifiedIds)
                .put("reason",reason)
                .put("can_place_orders",false))
        }
        val funnel=JSONObject()
            .put("schema","WILLIAMS_H1_SOURCE_TO_TRADE_FUNNEL_V1")
            .put("symbol",symbol)
            .put("as_of_close_ms",bars.lastOrNull()?.t?.plus(WILLIAMS_H1_MS) ?: 0L)
            .put("observed_at_ms",now)
            .put("raw_tc2_formations",rawTc2.size)
            .put("qualified_tc2_h1_signals",qualifiedIds.size)
            .put("source_decisions",decisions)
            .put("no_order_without_execution_door",true)
            .put("can_place_orders",false)
        runCatching {
            check(executionStore.writeState("decision_h1_entry_funnel_"+symbol,funnel.toString())) {
                "H1_SOURCE_FUNNEL_OBSERVATION_NOT_DURABLE"
            }
        }.onFailure { lastError="H1 entry funnel observer unavailable: " + it.javaClass.simpleName }
        return valid
    }

    private fun courseTrimPlan(owner:JSONObject):JSONObject {
        val management=owner.optJSONObject("edition_management") ?: JSONObject()
        fun blocked(reason:String)=JSONObject().put("status","BLOCKED").put("reason",reason)
        if(owner.optString("strategy_profile")!=williamsCourseProfile ||
            management.optString("course_unit_basis")!="CONFIRMED_INITIAL_FILL")
            return blocked("COURSE_ACTUAL_UNIT_BASIS_UNVERIFIED")
        val symbol=owner.getString("symbol");val now=futuresMarketData.exchangeNowMs()
        val bars=fetchCandles(symbol,"1h",260).map { WilliamsWaveBar(it.t,it.o,it.h,it.l,it.c,it.v) }
            .filter { it.t+WILLIAMS_H1_MS<=now }
        if(williamsClosedH1HistoryBlocker(bars,now)!=null) return blocked("COURSE_TRIM_H1_HISTORY_UNVERIFIED")
        val proof=williamsCourseTrimProof(waveHierarchyFor(symbol,refresh=true).toJson(),owner.getString("direction"),
            management.optLong("course_origin_at"),management.optString("course_stage"),
            owner.optLong("position_open_observed_at_ms"),now,bars)
        if(proof.optString("status")!="OBSERVED_SOURCE_PINNED_REDUCTION") return proof
        val setup=runCatching { JSONObject(owner.optString("setup_context")) }.getOrDefault(JSONObject())
        val rules=symbolFilters(symbol)
        val exact=williamsCourseStageQuantity(management.opt("course_unit_quantity"),management.optString("course_stage"),
            proof.getString("stage"),owner.optString("confirmed_position_qty"),rules.step,rules.marketStep,
            w3ToW1Ratio=management.optDouble("course_w3_to_w1_ratio",setup.optDouble("course_w3_to_w1_ratio",Double.NaN)))
        if(exact.optString("status")!="EXACT_COURSE_QUANTITY") return blocked(exact.getString("reason"))
        if(exact.getString("action")!="REDUCE") return blocked("COURSE_TRIM_MUST_REDUCE_OWNED_STAGE")
        val profit=williamsTc2OppositeExitProfitBlocker(owner.getString("direction"),
            owner.optString("actual_entry_price").toDoubleOrNull() ?: Double.NaN,futuresMarketData.markPrice(symbol),
            2*feeBufferPerSidePct+maxSlippagePct,rules.tick)
        if(profit!=null) return blocked(profit.replace("TC2_OPPOSITE_EXIT","COURSE_STAGE_TRIM"))
        return proof.put("target_quantity",exact.getString("target_quantity").toDouble())
            .put("reduction_quantity",exact.getString("quantity").toDouble()).put("exact_quantity",exact)
    }

    private fun verifyCourseTrimBeforeSubmit(owner:JSONObject,quantity:String) {
        val proof=courseTrimPlan(owner)
        check(proof.optString("status")=="OBSERVED_SOURCE_PINNED_REDUCTION") { proof.optString("reason","COURSE_SOURCE_TRIM_UNVERIFIED") }
        val management=owner.optJSONObject("edition_management") ?: error("COURSE_MANAGEMENT_MISSING")
        val requested=quantity.toBigDecimalOrNull()
        check(management.optString("course_pending_stage")==proof.getString("stage") && requested!=null &&
            requested.signum()>0 && requested.compareTo(proof.getJSONObject("exact_quantity").getString("quantity").toBigDecimal())==0 &&
            proof.getDouble("target_quantity")>0 && proof.getDouble("target_quantity")<owner.getString("confirmed_position_qty").toDouble()) {
            "COURSE_SOURCE_TRIM_STAGE_OR_QUANTITY_CHANGED"
        }
    }

    private fun courseCorrectionHandoff(owner:JSONObject):JSONObject {
        val management=owner.optJSONObject("edition_management") ?: JSONObject()
        val motiveId=management.optString("course_motive_owner_id")
        val all=futuresCampaignCoordinator.intentsSnapshot()
        val previous=(0 until all.length()).mapNotNull { all.optJSONObject(it) }.singleOrNull {
            it.optString("client_id")==motiveId && it.optString("intent_role","ENTRY")=="ENTRY" }
        val proof=previous?.optJSONObject("edition_management")?.optJSONObject("course_flat_handoff")
        check(previous!=null && campaignLifecycleStatus(previous)=="CLOSED_OR_STOPPED" && previous.optString("symbol")==owner.optString("symbol") &&
            previous.optString("direction")!=owner.optString("direction") && previous.optString("strategy_profile")==williamsCourseProfile &&
            previous.optString("close_reason")=="COURSE_W5_TERMINAL_CONFIRMED" && proof!=null &&
            proof.optString("source")=="SIGNED_FLAT_COURSE_MOTIVE" && proof.optString("motive_campaign_id")==motiveId &&
            proof.optLong("flat_confirmed_at_ms")>0 && proof.optLong("flat_confirmed_at_ms")<owner.optLong("position_open_observed_at_ms") &&
            previous.optString("course_correction_consumed_by")==owner.optString("client_id")) {
            "COURSE_CORRECTION_DURABLE_FLAT_HANDOFF_UNVERIFIED"
        }
        return JSONObject(proof!!.toString()).put("tick",symbolFilters(owner.getString("symbol")).tick)
    }

    private fun courseExitObservation(owner:JSONObject):JSONObject {
        check(owner.optString("strategy_profile")==williamsCourseProfile) { "COURSE_EXIT_OWNER_UNVERIFIED" }
        fun blocked(why:String)=JSONObject().put("status","BLOCKED").put("blocker",why)
        val management=owner.optJSONObject("edition_management") ?: JSONObject()
        if(management.optString("course_unit_basis")!="CONFIRMED_INITIAL_FILL") return blocked("COURSE_ACTUAL_UNIT_BASIS_UNVERIFIED")
        val stage=management.optString("course_stage");val symbol=owner.getString("symbol")
        val correction=if(stage in setOf("A_ENTRY","A_REDUCE","C_ADD")) courseCorrectionHandoff(owner) else JSONObject()
        val setup=runCatching { JSONObject(owner.optString("setup_context")) }.getOrDefault(JSONObject())
        val rules=symbolFilters(symbol)
        williamsCourseOwnedQuantityBlocker(management.opt("course_unit_quantity"),stage,owner.optString("confirmed_position_qty"),
            rules.step,rules.marketStep,management.optDouble("course_w3_to_w1_ratio",setup.optDouble("course_w3_to_w1_ratio",Double.NaN)))
            ?.let { return blocked(it) }
        val now=futuresMarketData.exchangeNowMs()
        val bars=fetchCandles(symbol,"1h",260).map { WilliamsWaveBar(it.t,it.o,it.h,it.l,it.c,it.v) }.filter { it.t+WILLIAMS_H1_MS<=now }
        if(williamsClosedH1HistoryBlocker(bars,now)!=null) return blocked("COURSE_EXIT_H1_HISTORY_UNVERIFIED")
        return williamsCourseExitPlan(waveHierarchyFor(symbol,refresh=true).toJson(),owner.getString("direction"),
            management.optLong("course_origin_at"),stage,owner.optLong("position_open_observed_at_ms"),now,bars,futuresMarketData.price(symbol),correction)
    }

    private fun courseExitSourceProof(owner:JSONObject,reason:String):JSONObject {
        check(owner.optString("strategy_profile")==williamsCourseProfile && reason in williamsCourseBookExitReasons && reason!="COURSE_STAGE_TRIM") {
            "COURSE_EXIT_REQUIRES_OWN_BOOK_RULE"
        }
        val symbol=owner.getString("symbol");val direction=owner.getString("direction")
        val now=futuresMarketData.exchangeNowMs();val tick=symbolFilters(symbol).tick
        val proof=if(reason in williamsCourseTerminalReasons+williamsCourseFailureReasons) {
            courseExitObservation(owner).also {
                check(it.optString("status")=="OBSERVED_COURSE_SOURCE_RULE" && it.optString("reason")==reason) {
                    it.optString("blocker","COURSE_SOURCE_EXIT_NO_LONGER_VALID") }
            }
        } else {
            val candles=fetchCandles(symbol,"1h",260).filter { it.t+WILLIAMS_H1_MS<=now }
            check(williamsClosedH1HistoryBlocker(candles.map { WilliamsWaveBar(it.t,it.o,it.h,it.l,it.c,it.v) },now)==null) { "COURSE_EXIT_H1_HISTORY_UNVERIFIED" }
            val contract=futuresMarketData.price(symbol)
            check(contract.isFinite() && contract>0) { "COURSE_EXIT_LIVE_CONTRACT_UNVERIFIED" }
            if(reason=="COURSE_HIGHER_FRAME_AIRBAG_TRIGGERED") {
                val higher=closedWilliamsWaveBars(fetchCandles(symbol,"6h",80).map { WilliamsWaveBar(it.t,it.o,it.h,it.l,it.c,it.v) },"6h",now)
                check(now-(higher.last().t+21_600_000L) in 0 until 21_600_000L) { "COURSE_AIRBAG_HISTORY_UNVERIFIED" }
                val boundary=williamsCourseAirbagStop(direction,higher,tick) ?: error("COURSE_AIRBAG_HISTORY_UNVERIFIED")
                check(if(direction=="LONG") contract<=boundary else contract>=boundary) { "COURSE_AIRBAG_NO_LONGER_CROSSED" }
                JSONObject().put("rule_id","COURSE:AIRBAG:${higher.last().t}").put("boundary",boundary)
            } else {
                val signal=triggeredOpposingSignal(symbol,NativeFuturesCampaignCoordinator.Direction.valueOf(direction),candles,tick,contract,
                    owner.optLong("position_open_observed_at_ms"),williamsCourseProfile) ?: error("COURSE_OPPOSITE_SOURCE_TRIGGER_UNVERIFIED")
                check(signal.strategyProfile==williamsCourseProfile && signal.role=="ENTRY" && signal.executionSemantics=="STOP_ENTRY" &&
                    campaignSignalDirection(signal.type)!=direction) { "COURSE_OPPOSITE_SOURCE_TRIGGER_UNVERIFIED" }
                JSONObject().put("rule_id","COURSE:OPPOSITION:${signal.signalId}").put("signal_id",signal.signalId).put("boundary",signal.triggerPrice)
            }
        }
        if(reason in williamsCourseTerminalReasons+williamsCourseOppositeReasons) {
            val blocker=williamsTc2OppositeExitProfitBlocker(direction,owner.optString("actual_entry_price").toDoubleOrNull() ?: Double.NaN,
                futuresMarketData.markPrice(symbol),2*feeBufferPerSidePct+maxSlippagePct,tick)
            check(blocker==null) { blocker!!.replace("TC2_OPPOSITE_EXIT","COURSE_DISCRETIONARY_EXIT") }
        }
        return proof.put("reason",reason).put("owner_id",owner.getString("client_id")).put("symbol",symbol).put("side",direction)
            .put("observed_at_ms",now).put("trigger_price_basis","CONTRACT_PRICE")
    }

    private fun verifyCourseExitBeforeSubmit(owner:JSONObject,reason:String) {
        val old=owner.optJSONObject("edition_management")?.optJSONObject("exit_evidence")
        val blocker=williamsCourseExitProofBlocker(old,owner.getString("client_id"),owner.getString("symbol"),owner.getString("direction"),
            reason,owner.optLong("position_open_observed_at_ms"),futuresMarketData.exchangeNowMs())
        check(blocker==null) { blocker!! }
        val fresh=courseExitSourceProof(owner,reason)
        val sameBoundary=old!!.has("boundary")==fresh.has("boundary") &&
            (!old.has("boundary") || old.optDouble("boundary",Double.NaN)==fresh.optDouble("boundary",Double.NaN))
        check(old.optString("rule_id")==fresh.optString("rule_id") && sameBoundary) {
            "COURSE_EXIT_SOURCE_CHANGED_BEFORE_SUBMIT"
        }
    }

    private fun verifyNtdExitBeforeSubmit(owner:JSONObject,reason:String) {
        check(owner.optString("strategy_profile")==williamsNtdProfile && reason in williamsNtdBookExitReasons) {
            "NTD_EXIT_OWNER_OR_RULE_CHANGED"
        }
        val symbol=owner.getString("symbol");val direction=owner.getString("direction")
        val now=futuresMarketData.exchangeNowMs();val tick=symbolFilters(symbol).tick
        val candles=fetchCandles(symbol,"1h",220).filter { it.t>0 && it.t+WILLIAMS_H1_MS<=now }
        val bars=candles.map { WilliamsWaveBar(it.t,it.o,it.h,it.l,it.c,it.v) }
        check(williamsClosedH1HistoryBlocker(bars,now)==null) { "NTD_EXIT_H1_HISTORY_UNVERIFIED" }
        if(reason in setOf("TEETH_CLOSE_EXIT","LIPS_CLOSE_EXIT","NTD_FIVE_ZONE_PROTECTION_CROSSED")) {
            val oscillatorPoints=exactCandleOscillators(candles)
            val aos=oscillatorPoints.map { it.ao }
            val acs=oscillatorPoints.map { it.ac }
            val plan=williamsNtdManagementPlan(direction,bars,
                williamsAlligatorLine(candles,8,5).map { it ?: Double.NaN },
                williamsAlligatorLine(candles,5,3).map { it ?: Double.NaN },aos,acs,tick,
                owner.optLong("position_open_observed_at_ms"),owner.optJSONObject("edition_management") ?: JSONObject())
            if(reason=="NTD_FIVE_ZONE_PROTECTION_CROSSED") {
                val stop=plan.stop ?: error("NTD_ZONE_PROTECTION_NOT_ACTIVE")
                val mark=futuresMarketData.markPrice(symbol)
                check(if(direction=="LONG") mark<=stop else mark>=stop) { "NTD_ZONE_STOP_NO_LONGER_CROSSED" }
            } else check(plan.exitReason==reason) { "NTD_CLOSED_LINE_EXIT_NO_LONGER_VALID" }
        } else {
            val signal=triggeredOpposingSignal(symbol,NativeFuturesCampaignCoordinator.Direction.valueOf(direction),
                candles,tick,futuresMarketData.price(symbol),owner.optLong("position_open_observed_at_ms"),williamsNtdProfile)
                ?: error("NTD_OPPOSITE_TRIGGER_NO_LONGER_VALID")
            val proof=owner.optJSONObject("edition_management")?.optJSONObject("exit_evidence")
            check(signal.strategyProfile==williamsNtdProfile && proof!=null && proof.optString("reason")==reason &&
                proof.optString("signal_id")==signal.signalId) { "NTD_OPPOSITE_SOURCE_PROOF_CHANGED" }
        }
    }

    /** Final non-M15 book-rule check executed by the coordinator AFTER
     * exchange leverage confirmation and immediately BEFORE Binance POST.
     * Historic M15 entry verifier stays available only for recovery.
     */
    /** Bind the exact closed OHLCV used by the final source verifier to the
     * durable revision and the current exchange H1 boundary. No network read
     * is needed in the adapter's last pre-POST fence. */
    private fun captureTc2H1SourceReceipt(
        plan:NativeFuturesCampaignCoordinator.EntryPlan, candles:List<CandleN>, observedAt:Long
    ):Tc2H1SourceReceipt {
        val closed=candles.filter { it.t>0L && it.exchangeClosed && it.t+WILLIAMS_H1_MS<=observedAt }
        check(canonicalAlligatorWarmupReady(closed.size) && closed.size==candles.size &&
            closed.all { validNativeCandle(it) } &&
            williamsClosedH1HistoryBlocker(closed.map { WilliamsWaveBar(it.t,it.o,it.h,it.l,it.c,it.v) },observedAt)==null) {
            "TC2_CANONICAL_ADMISSION:HISTORY_OR_WARMUP_UNVERIFIED"
        }
        val snapshot=durableWorkingHistory(plan.symbol,"1h",closed.size)
        val fingerprint=closedCandleFingerprint(closed)
        check(snapshot.continuous && snapshot.candles.takeLast(closed.size)==closed &&
            historyStore.indicatorCacheRevision(plan.symbol,"1h")==snapshot.revision) {
            "TC2_CANONICAL_ADMISSION:SOURCE_CHANGED_DURING_VERIFICATION"
        }
        val receipt=Tc2H1SourceReceipt(plan,closed.last().t+WILLIAMS_H1_MS,
            snapshot.revision,fingerprint,closed.size,
            currentExchangeMs={
                if(futuresMarketData.clockSnapshot().optBoolean("fresh",false))
                    futuresMarketData.cachedExchangeNowMs() else null
            },
            currentRevision={ historyStore.indicatorCacheRevision(plan.symbol,"1h") },
            currentHistorySha256={
                val current=durableWorkingHistory(plan.symbol,"1h",closed.size)
                if(current.revision!=snapshot.revision || !current.continuous ||
                    current.candles.size<closed.size) null
                else closedCandleFingerprint(current.candles.takeLast(closed.size))
            })
        receipt.blocker(plan)?.let { error(it) }
        return receipt
    }

    private fun verifyBookH1PlanBeforeSubmit(plan:NativeFuturesCampaignCoordinator.EntryPlan):Tc2H1SourceReceipt? {
        check(!forceTestnetMode) { "OPERATOR_DIRECTION_MODE_ACTIVE_BEFORE_SUBMISSION" }
        val now=futuresMarketData.exchangeNowMs()
        val tick=symbolFilters(plan.symbol).tick
        if(plan.reversalOwnerId.isNotBlank()) {
            check(plan.strategyProfile==williamsTc2Profile && williamsProfileAllowsSource(williamsProfile,williamsTc2Profile)) {
                "TC2_REVERSAL_SOURCE_CHANGED"
            }
            val c=williamsTc2ReversalCandidate(futuresCampaignCoordinator.intentsSnapshot(),plan.reversalOwnerId,now,plan.clientId)
                ?: error("TC2_REVERSAL_DURABLE_HANDOFF_UNVERIFIED")
            val bars=fetchCandles(plan.symbol,"1h",220).filter { it.t>0 && it.t+WILLIAMS_H1_MS<=now }
            check(williamsClosedH1HistoryBlocker(bars.map { WilliamsWaveBar(it.t,it.o,it.h,it.l,it.c,it.v) },now)==null) {
                "TC2_REVERSAL_H1_HISTORY_UNVERIFIED"
            }
            val signal=h1OppositionCandidates(plan.symbol,bars,tick,williamsTc2Profile).singleOrNull {
                it.signalId==plan.signalId && it.type==plan.signalType && it.signalBarTimeMs==plan.signalBarTimeMs &&
                    abs(it.triggerPrice-c.getDouble("trigger"))<=tick*.11 &&
                    abs(it.protectivePrice-plan.protectiveStop.toDouble())<=tick*.11
            } ?: error("TC2_REVERSAL_H1_SIGNAL_CHANGED")
            val teeth=williamsBookH1ActivationTeeth(bars.map { WilliamsWaveBar(it.t,it.o,it.h,it.l,it.c,it.v) },now)
            check(williamsBookFractalTeethBlocker(signal.type,plan.direction.name,signal.triggerPrice,teeth,tick)==null) {
                "TC2_REVERSAL_FRACTAL_TEETH_INVALID"
            }
            // Reversal still requires the preceding source and H1 checks.
            check(validWilliamsEditionBars(bars.map { WilliamsWaveBar(it.t,it.o,it.h,it.l,it.c,it.v) })) {
                "H1_OHLC_UNVERIFIED"
            }
            return captureTc2H1SourceReceipt(plan,bars,now)
        }
        val target=plan.entryPrice.toDouble()
        val stop=plan.protectiveStop.toDouble()
        check(williamsProfileAllowsSource(williamsProfile,plan.strategyProfile)) { "H1_BOOK_EDITION_CHANGED" }
        check(williamsBookH1ProofBlocker(plan.setupContext,plan.direction.name,plan.signalId,
            plan.signalType,plan.strategyProfile,target,stop,now,plan.entryClientId,plan.reentryOwnerId,
            plan.executionSemantics,plan.referenceClose)==null) { "H1_BOOK_PROOF_UNVERIFIED" }
        val candles=fetchCandles(plan.symbol,"1h",220)
        val signals=h1ContextCampaignSignals(plan.symbol,candles,tick)
        val actual=signals.singleOrNull { it.signalId==plan.signalId &&
            it.type==plan.signalType && it.strategyProfile==plan.strategyProfile &&
            williamsBookSignalRoleAllowed(it.strategyProfile,it.type,it.role,plan.entryClientId,plan.reentryOwnerId) &&
            campaignSignalDirection(it.type)==plan.direction.name }
            ?: error(h1ParentRejectionReason(plan.symbol,plan.signalId,"H1_BOOK_PARENT_NO_LONGER_VALID"))
        // Source history is required, not a particular wave classification.
        if(plan.strategyProfile==williamsTc2Profile) {
            val closedH1=candles.filter { it.t>0 && it.t+WILLIAMS_H1_MS<=now }
                .map { WilliamsWaveBar(it.t,it.o,it.h,it.l,it.c,it.v) }
            check(canonicalAlligatorWarmupReady(closedH1.size) &&
                williamsClosedH1HistoryBlocker(closedH1,now)==null && validWilliamsEditionBars(closedH1)) {
                "H1_BOOK_HISTORY_OR_OHLC_UNVERIFIED"
            }
            check(actual.signalBarTimeMs==plan.signalBarTimeMs && actual.executionSemantics=="STOP_ENTRY" &&
                plan.executionSemantics=="STOP_ENTRY" && plan.kind==NativeFuturesCampaignCoordinator.EntryKind.STOP &&
                target.isFinite() && stop.isFinite() && target>0.0 && stop>0.0 &&
                ExecutionMath.isMultiple(target,tick) && ExecutionMath.isMultiple(stop,tick)) {
                "TC2_CANONICAL_ADMISSION:IDENTITY_OR_PRICE_GRID"
            }
        }
        if(plan.executionSemantics=="MARKET_ON_CLOSE") {
            check(plan.strategyProfile==williamsNtdProfile && actual.executionSemantics=="MARKET_ON_CLOSE" &&
                abs(actual.triggerPrice-plan.referenceClose)<=tick*.11) { "NTD_CLOSE_EVENT_CHANGED" }
            return null // coordinator independently verifies fresh contract/mark AND executable bid/ask bound
        }
        val expected=if(plan.direction.name=="LONG")
            normalizeTriggerPrice(actual.triggerPrice,tick)
            else normalizePrice(actual.triggerPrice,tick)
        check(abs(expected-target)<=tick*.11) { "H1_BOOK_ENTRY_PRICE_CHANGED" }
        val expectedStop=if(plan.direction.name=="LONG")
            normalizePrice(actual.protectivePrice,tick)
            else normalizeTriggerPrice(actual.protectivePrice,tick)
        if(plan.strategyProfile==williamsTc2Profile) {
            check(fmtPrice(expected,tick).toBigDecimal().compareTo(plan.entryPrice.toBigDecimal())==0) {
                "TC2_CANONICAL_ADMISSION:ENTRY_LEVEL_CHANGED"
            }
            if(plan.entryClientId.isBlank()) check(
                fmtPrice(expectedStop,tick).toBigDecimal().compareTo(plan.protectiveStop.toBigDecimal())==0) {
                "TC2_CANONICAL_ADMISSION:INITIAL_STOP_CHANGED"
            }
        }
        if(plan.entryClientId.isBlank()) check(if(plan.direction.name=="LONG") stop>=expectedStop-tick*.11
              else stop<=expectedStop+tick*.11) { "H1_BOOK_PROTECTIVE_STOP_WIDENED" }
        // fetchCandles deliberately excludes the forming bar. Fetch its raw
        // extremes separately so a breakout followed by an intrahour retreat
        // cannot revive a consumed H1 entry (including a campaign addition).
        val recent=futuresMarketData.klines(plan.symbol,"1h",2)
        val recentBars=(0 until recent.length()).map { index ->
            val row=recent.getJSONArray(index)
            WilliamsWaveBar(row.getLong(0),row.getDouble(1),row.getDouble(2),
                row.getDouble(3),row.getDouble(4),row.getDouble(5))
        }
        val breakoutBlocker=williamsBookH1ObservedBreakoutBlocker(plan.direction.name,
            plan.signalBarTimeMs,target,futuresMarketData.exchangeNowMs(),
            candles.map { WilliamsWaveBar(it.t,it.o,it.h,it.l,it.c,it.v) },recentBars)
        check(breakoutBlocker==null) { breakoutBlocker ?: "H1_BREAKOUT_UNVERIFIED" }
        val closed=candles.filter { it.t>0 && it.t+WILLIAMS_H1_MS<=now }
        val teeth=williamsBookH1ActivationTeeth(closed.map { WilliamsWaveBar(it.t,it.o,it.h,it.l,it.c,it.v) },
            futuresMarketData.exchangeNowMs())
        check(williamsBookFractalTeethBlocker(plan.signalType,plan.direction.name,target,teeth,tick)==null) {
            "H1_BOOK_FRACTAL_NO_LONGER_OUTSIDE_TEETH"
        }
        val contractPrice=futuresMarketData.price(plan.symbol)
        check(if(plan.direction.name=="LONG") contractPrice<target else contractPrice>target) {
            "H1_BOOK_PENDING_BREAKOUT_ALREADY_CROSSED"
        }
        return if(plan.strategyProfile==williamsTc2Profile)
            captureTc2H1SourceReceipt(plan,candles,now) else null
    }

    private fun verifyMtfPlanBeforeSubmit(plan:NativeFuturesCampaignCoordinator.EntryPlan) {
        check(!forceTestnetMode) { "OPERATOR_DIRECTION_MODE_ACTIVE_BEFORE_SUBMISSION" }
        val now=futuresMarketData.exchangeNowMs()
        val evidence=williamsM15EntryFromJson(JSONObject(plan.setupContext).getJSONObject("mtf_entry"))
            ?: error("M15_ENTRY_PROOF_UNREADABLE")
        val parents=h1ContextCampaignSignals(plan.symbol,fetchCandles(plan.symbol,"1h",220),evidence.tick)
        check(parents.any { it.signalId==plan.signalId && campaignSignalDirection(it.type)==plan.direction.name }) {
            h1ParentRejectionReason(plan.symbol,plan.signalId,"H1_PARENT_INVALIDATED_BEFORE_SUBMISSION")
        }
        val candles=fetchCandles(plan.symbol,"15m",220).filter { it.t>0 && it.t+WILLIAMS_M15_MS<=now }
        val fresh=m15EntryDecision(plan.symbol,evidence.parent,candles,evidence.tick,now).entry
            ?: error("M15_ENTRY_NO_LONGER_VALID_BEFORE_SUBMISSION")
        check(fresh.pivotAt==evidence.pivotAt && fresh.confirmedAt==evidence.confirmedAt &&
            abs(fresh.trigger-plan.entryPrice.toDouble())<=evidence.tick*.1 &&
            (if(plan.direction.name=="LONG") plan.protectiveStop.toDouble()>=fresh.stop
                else plan.protectiveStop.toDouble()<=fresh.stop)) { "M15_ENTRY_CHANGED_BEFORE_SUBMISSION" }
    }

    private fun h1ParentRejectionReason(symbol:String,parentId:String,fallback:String):String {
        val rows=runCatching { JSONObject(executionStore.readState("decision_h1_parent_lifecycle_"+symbol).orEmpty())
            .getJSONArray("parents") }.getOrNull() ?: return fallback
        return (0 until rows.length()).mapNotNull { rows.optJSONObject(it) }.firstOrNull {
            it.optString("parent_id")==parentId && it.optString("state")!="VALID_CONTEXT"
        }?.optString("reason")?.takeIf { it.isNotBlank() } ?: fallback
    }

    private fun m15EntryDecision(symbol:String,parent:WilliamsH1Parent,candles:List<CandleN>,tick:Double,now:Long):WilliamsM15Decision {
        val bars=candles.map { WilliamsWaveBar(it.t,it.o,it.h,it.l,it.c,it.v) }
        val teeth=williamsAlligatorLine(candles,8,5).map { it ?: Double.NaN }
        val result=selectWilliamsH1M15Entry(parent,bars,teeth,tick,futuresMarketData.markPrice(symbol),now)
        check(executionStore.writeState("decision_m15_entry_"+symbol,JSONObject()
            .put("mode",WILLIAMS_MTF_ENTRY_MODE).put("observed_at_ms",now).put("parent",parent.toJson())
            .put("reason",result.reason).put("entry",result.entry?.toJson() ?: JSONObject.NULL)
            .put("candles",JSONArray(candles.takeLast(160).map { listOf(it.t,it.o,it.h,it.l,it.c,it.v) }))
            .toString())) { "M15_DECISION_PROOF_NOT_DURABLE" }
        return result
    }

    private data class ClosedBaseKey(val symbol:String,val decisionFrame:String,
        val waveFrame:String,val fingerprint:String)
    private data class ClosedBaseMetrics(val atrPct:Double,val atrAbs:Double,
        val bullish:Boolean,val aoPositive:Boolean,val breakout:Boolean,
        val breakoutDistance:Double,val score:Double,val wave:WaveInfo)
    private val closedBaseMemo=ClosedStructureMemo<ClosedBaseKey,ClosedBaseMetrics>(64)

    private fun closedBaseMetrics(symbol:String,workCandles:List<CandleN>,decisionFrame:String,
        waveFrame:String):ClosedBaseMetrics {
        val key=ClosedBaseKey(symbol,decisionFrame,waveFrame,closedCandleFingerprint(workCandles))
        return closedBaseMemo.getOrCompute(key) {
            val i=workCandles.lastIndex
            val closes = workCandles.map { it.c }
            val atrPct = atrPct(workCandles)
            val atrAbs =
                atrAbs(workCandles)
            val alligator = alligator(workCandles, i)
            val bullish =
                alligator.lips > alligator.teeth &&
                    alligator.teeth > alligator.jaw &&
                    closes[i] > alligator.lips
            val aoValue = ao(workCandles, i)
            val aoPositive = aoValue > 0.0
            val fractalIndex = latestConfirmedUpFractal(workCandles, i)
            val fractalHigh =
                fractalIndex?.let { workCandles[it].h }
            val teethSeries = williamsAlligatorLine(workCandles, 8, 5)
            val fractalTeeth =
                fractalIndex?.let { teethSeries.getOrNull(it) }
            val externalFractal =
                fractalHigh != null &&
                    fractalTeeth != null &&
                    fractalHigh > fractalTeeth
            val breakoutDistance =
                if (fractalHigh != null && fractalHigh > 0.0) {
                    (closes[i] - fractalHigh) / fractalHigh
                } else {
                    0.0
                }
            val breakout =
                fractalHigh?.let { fractal ->
                    externalFractal &&
                        closes[i] > fractal &&
                        breakoutDistance <= 0.05
                } ?: false
            val trendScore = if (bullish) 35.0 else 0.0
            val aoScore =
                when {
                    aoPositive && ao(workCandles, i - 1) <= aoValue -> 20.0
                    aoPositive -> 12.0
                    else -> 0.0
                }
            val breakoutScore =
                if (breakout) 25.0 else if (fractalHigh != null) 8.0 else 0.0
            val atrScore =
                when {
                    atrPct <= 0.0 -> 0.0
                    atrPct <= 0.08 -> (1.0 - atrPct / 0.08) * 10.0
                    else -> 0.0
                }
            ClosedBaseMetrics(atrPct,atrAbs,bullish,aoPositive,breakout,breakoutDistance,
                trendScore+aoScore+breakoutScore+atrScore,waveInfo(workCandles,waveFrame))
        }
    }

    private fun analyseBase(
        symbol: String,
        candles: List<CandleN>,
        spread: Double,
        volume: Double
    ): BaseAnalysis {
        // The caller supplies the decision series: performCampaignScan loads closed H1
        // candles explicitly. Do not silently re-fetch/fall back to another interval here;
        // relabelling M5/M15 candles as H1 would create false causal signals.
        val rawWorkCandles = candles
        // Williams signals and fractals are evaluated only on exchange-confirmed
        // closed bars. A forming H1 candle must never become a decision candle.
        val decisionFrame = if (campaignEngineEnabled) campaignExecutionTimeframe else interval
        val decisionNow = futuresMarketData.exchangeNowMs()
        val workCandles = rawWorkCandles.filter { candle ->
            candle.exchangeClosed &&
                futuresMarketData.isKlineOpenTimeClosed(candle.t,decisionFrame,decisionNow)
        }
        if (campaignEngineEnabled) {
            val blocker = scannerH1HistoryBlocker(workCandles, decisionNow)
            check(blocker == null) { blocker.orEmpty() }
        }
        val i = workCandles.lastIndex
        if (i < 40) {
            return BaseAnalysis(
                symbol = symbol,
                candles = workCandles,
                score = 0.0,
                signal = false,
                htfCandidate = false,
                wave = neutralWave(workCandles),
                atrPct = 0.0,
                riskPct = 0.0,
                riskReward = 0.0,
                spreadPct = spread,
                breakoutDistancePct = 0.0,
                obi = null,
                tradeFlowImbalance = null,
                reason = "Недостаточно свечей: " + workCandles.size + "/40"
            )
        }

        val closedMetrics=closedBaseMetrics(symbol,workCandles,decisionFrame,campaignExecutionTimeframe)
        val atrPct=closedMetrics.atrPct
        val atrAbs=closedMetrics.atrAbs
        val bullish=closedMetrics.bullish
        val aoPositive=closedMetrics.aoPositive
        val breakout=closedMetrics.breakout
        val breakoutDistance=closedMetrics.breakoutDistance
        val preliminaryWave=closedMetrics.wave

        val campaignTick = if (campaignEngineEnabled) symbolFilters(symbol, requireVerifiedTick = true).tick else 0.0
        val campaignSignals = if (campaignEngineEnabled && campaignTick > 0.0) {
            // Build both directional hypotheses from the same exchange-confirmed
            // closed H1 series. Candidates reach execution only through the native
            // Futures coordinator after context, risk, and reconciliation gates pass.
            h1ContextCampaignSignals(symbol,workCandles,campaignTick, strictScanner=true)
        } else {
            emptyList()
        }

        val volumeScore =
            when {
                volume >= 100_000_000.0 -> 5.0
                volume >= 10_000_000.0 -> 3.0
                else -> 1.0
            }

        var score = closedMetrics.score + volumeScore

        var strictSignal =
            if (campaignEngineEnabled) {
                campaignSignals.any { williamsVerifiedNewRiskSource(it.strategyProfile) && williamsProfileAllowsSource(williamsProfile,it.strategyProfile) } &&
                    atrPct in 0.0..0.08
            } else {
                bullish &&
                    aoPositive &&
                    breakout &&
                    atrPct in 0.0..0.08
            }

        if (preliminaryWave.position == 3) {
            score += 5.0
        } else if (preliminaryWave.position == 5) {
            score -= 8.0
        }
        if (preliminaryWave.aoBearishDivergence) {
            score -= 12.0
        }

        val obi = orderBookCache.imbalance(symbol)
        val flowImbalance = tradeFlowImbalance(symbol)
        if (obi != null) {
            score += (obi * 5.0).coerceIn(-5.0, 5.0)
            if (strictSignal && obi <= -0.80) strictSignal = false
        }
        if (flowImbalance != null) {
            score += (flowImbalance * 4.0).coerceIn(-4.0, 4.0)
        }

        score = score.coerceIn(0.0, 100.0)

        val riskPct =
            min(0.08, max(0.0, atrPct * 2.0))

        val rrValue =
            if (atrAbs > 0.0) 2.0 else 0.0

        val reason =
            when {
                campaignEngineEnabled && campaignSignals.isNotEmpty() ->
                    "Williams campaign: " +
                        campaignSignals.joinToString("+") { it.type } +
                        "; conditional entry"
                strictSignal ->
                    "Alligator + AO + подтверждённый Fractal breakout"
                preliminaryWave.position == 5 ->
                    "Wave 5: повышенный риск истощения"
                bullish && aoPositive ->
                    "Бычья пасть + положительный AO; ждём breakout"
                else ->
                    "Наблюдение: структура ещё не готова"
            }

        return BaseAnalysis(
            symbol = symbol,
            candles = workCandles,
            score = score,
            signal = strictSignal,
            htfCandidate = bullish && aoPositive,
            wave = preliminaryWave,
            atrPct = atrPct,
            riskPct = riskPct,
            riskReward = rrValue,
            spreadPct = spread,
            breakoutDistancePct = breakoutDistance,
            obi = obi,
            tradeFlowImbalance = flowImbalance,
            reason = reason,
            campaignSignals = campaignSignals,
            campaignReady = campaignEngineEnabled && campaignSignals.any {
                williamsVerifiedNewRiskSource(it.strategyProfile) && williamsProfileAllowsSource(williamsProfile,it.strategyProfile) }
        )
    }

    /**
     * Demand-load only a bounded REAL Binance child window if the observed
     * cycle would otherwise have fewer than ~100 bars on the parent frame.
     * Background-only, rate-limited; never grants entry/exit permission.
     */
    private fun requestMissingAdaptiveWaveFrames(
        symbol: String, report: JSONObject, cutoff: Long
    ) {
        if(!running) return
        val rows=report.optJSONArray("hypotheses") ?: return
        val allowed=setOf("30m","15m","5m","3m","1m")
        var queued=0
        for(i in rows.length()-1 downTo 0) {
            if(queued>=1) break
            val evidence=rows.optJSONObject(i) ?: continue
            val scale=evidence.optJSONObject("scale") ?: continue
            if(scale.optString("status")=="BOOK_WINDOW_OBSERVED") continue
            val frame=scale.optString("wanted_frame")
            val ms=williamsWaveFrames[frame] ?: continue
            if(frame !in allowed) continue
            val start=evidence.optLong("wave_start_ms",0L)
            val end=evidence.optLong("wave_end_ms",0L)
            if(start<=0L || end<=start || end>cutoff ||
                (end-start)/ms !in 40L..900L) continue
            val key=symbol+":"+frame+":"+(start/(15L*60L*1000L))
            val now=System.currentTimeMillis()
            val last=adaptiveWaveFetchAttemptMs[key] ?: 0L
            if(last>0L && now-last<15L*60L*1000L) continue
            adaptiveWaveFetchAttemptMs.entries.removeIf { now-it.value>=15L*60L*1000L }
            if(adaptiveWaveFetchAttemptMs.size>=512) return
            if(adaptiveWaveFetchAttemptMs.putIfAbsent(key,now)!=null) continue
            val generation=runtimeGeneration
            queued++
            try { adaptiveWaveFetchExecutor.execute {
                if(!running || generation!=runtimeGeneration || !archiveWorkAllowed()) {
                    adaptiveWaveFetchAttemptMs.remove(key,now)
                    return@execute
                }
                runCatching {
                    val free=runCatching {
                        android.os.StatFs(context.filesDir.path).availableBytes
                    }.getOrDefault(0L)
                    if(free<512L*1024L*1024L)
                        throw IllegalStateException("WAVE_CHILD_DISK_BUDGET")
                    val from=(start-40L*ms).coerceAtLeast(0L)
                    val lastClosed=futuresMarketData.exchangeNowMs()
                    val until=minOf(lastClosed-ms,end+ms)
                    if(until<=from) return@runCatching
                    val array=futuresMarketData.klines(symbol,frame,1000,
                        startTime=from,endTime=until)
                    val batch=ArrayList<MarketHistoryStore.Candle>()
                    var lastOpen=Long.MIN_VALUE
                    for(j in 0 until array.length()) {
                        val row=array.getJSONArray(j)
                        val opened=row.getLong(0);val closed=row.getLong(6)
                        if(opened<=lastOpen || opened<from ||
                            opened>until)
                            throw IllegalStateException("WAVE_CHILD_INVALID_ORDER")
                        lastOpen=opened
                        if(!futuresMarketData.isCandleClosed(closed,lastClosed)) continue
                        batch+=MarketHistoryStore.Candle(opened,
                            row.getString(1).toDouble(),row.getString(2).toDouble(),
                            row.getString(3).toDouble(),row.getString(4).toDouble(),
                            row.getString(5).toDouble(),closed)
                    }
                    if(batch.isNotEmpty()) {
                        historyStore.upsertBatch(symbol,frame,batch,missingOnly=true)
                        // Wave report is recalculated at next 15m closure. It
                        // never sees exchange data not yet closed at that time.
                        adaptiveWaveContextCache.remove(symbol)
                        waveHierarchyCache.remove(symbol)
                    }
                }.onFailure { e ->
                    adaptiveWaveFetchLastError=frame+":"+
                        (e.message ?: e.javaClass.simpleName)
                }
            } } catch(rejected:java.util.concurrent.RejectedExecutionException) {
                adaptiveWaveFetchAttemptMs.remove(key,now)
                adaptiveWaveFetchLastError="WAVE_CHILD_QUEUE_FULL"
            }
        }
    }

    /** Bounded lower-priority slices replay the durable H1 decision timeline.
     * Scanner, Execution Door, reconciliation and stop ownership are not involved.
     */
    private fun startDeviceWaveReplay(generation:Long) {
        deviceWaveReplayTask?.cancel(false)
        val archiveFrames=listOf("1w","1d","12h","8h","6h","4h","2h","1h","30m","15m")
        fun active()=running && generation==runtimeGeneration && !Thread.currentThread().isInterrupted
        deviceWaveReplayTask=deviceWaveReplayExecutor.scheduleWithFixedDelay({
            if(!active()) return@scheduleWithFixedDelay
            if(nativeManagementRunning || futuresReconciliationRunning || futuresStreamReconcileRunning) {
                deviceWaveReplayState="WAITING_RUNTIME_PRIORITY"
                return@scheduleWithFixedDelay
            }
            val symbol=coreSymbols[deviceWaveReplayNextPair]
            deviceWaveReplayNextPair=(deviceWaveReplayNextPair+1)%coreSymbols.size
            runCatching {
                if(!historyStore.waveArchiveReady(symbol,archiveFrames)) {
                    deviceWaveReplayState="WAITING_FULL_ARCHIVE"
                    historyStore.waveReplayStatusUpdate(symbol,"WAITING_FULL_ARCHIVE")
                    return@runCatching
                }
                val free=android.os.StatFs(context.filesDir.path).availableBytes
                if(free<512L*1024*1024) {
                    deviceWaveReplayState="WAITING_DEVICE_STORAGE"
                    historyStore.waveReplayStatusUpdate(symbol,"WAITING_DEVICE_STORAGE")
                    return@runCatching
                }
                var cursor=historyStore.prepareWaveReplay(symbol)
                val through=futuresMarketData.exchangeNowMs()/3_600_000L*3_600_000L
                val closes=historyStore.waveClockPage(symbol,cursor.lastClosedMs,through)
                if(closes.isEmpty()) {
                    // 'archive ready' with six years of H1 bars but zero replay
                    // steps is NOT a successful catch-up. Never silently report
                    // zero processed candles as a completed historical audit.
                    if(cursor.processed==0L) {
                        throw IllegalStateException(
                            "FULL_H1_ARCHIVE_HAS_NO_REPLAY_CLOCK: $symbol; " +
                            "verify SQLite candle timestamps and rawQuery numeric binding"
                        )
                    }
                    deviceWaveReplayState="CAUGHT_UP_AVAILABLE_H1"
                    historyStore.waveReplayStatusUpdate(symbol,"CAUGHT_UP_AVAILABLE_H1")
                    return@runCatching
                }
                val started=System.nanoTime()
                for(asOf in closes) {
                    if(!active() || System.nanoTime()-started>350_000_000L) break
                    if(nativeManagementRunning || futuresReconciliationRunning || futuresStreamReconcileRunning) {
                        deviceWaveReplayState="WAITING_RUNTIME_PRIORITY"
                        break
                    }
                    val revision=historyStore.waveSourceRevision(symbol)
                    val history=linkedMapOf<String,List<WilliamsWaveBar>>()
                    for(frame in williamsWaveFrames.keys) {
                        val ms=williamsWaveFrames.getValue(frame)
                        val rows=historyStore.loadRecent(symbol,frame,deviceWaveReplayLimit,beforeMs=asOf-ms)
                            .filter { it.closeTime<asOf }.map { WilliamsWaveBar(it.openTime,it.open,it.high,it.low,it.close,it.volume) }
                        if(rows.isNotEmpty()) history[frame]=rows
                    }
                    // The bounded tail of a short TF may not reach an older
                    // parent. Read its exact missing window from SQLite only.
                    val probe=buildAdaptiveHistoricalWaveReport(history,asOf).getJSONArray("hypotheses")
                    val loaded=mutableSetOf<String>()
                    for(i in 0 until probe.length()) {
                        val row=probe.getJSONObject(i);val scale=row.getJSONObject("scale")
                        if(scale.optString("status")=="BOOK_WINDOW_OBSERVED") continue
                        val frame=scale.optString("wanted_frame");val ms=williamsWaveFrames[frame]?:continue
                        val start=row.getLong("wave_start_ms");val end=row.getLong("wave_end_ms")
                        val key="$frame:$start:$end"
                        if(!loaded.add(key) || (end-start)/ms !in 40L..450L ||
                            verifiedAdaptiveWaveWindow(history[frame].orEmpty(),frame,start,end,asOf,true).isNotEmpty()) continue
                        val extra=historyStore.waveTargetWindow(symbol,frame,start,end,asOf).map {
                            WilliamsWaveBar(it.openTime,it.open,it.high,it.low,it.close,it.volume)
                        }
                        history[frame]=(history[frame].orEmpty()+extra).associateBy { it.t }.values.sortedBy { it.t }
                    }
                    if(!active()) break
                    val step=buildDeviceWaveReplayStep(cursor,history,asOf)
                    if(!active()) break
                    if(!historyStore.commitWaveReplay(symbol,cursor,revision,step)) {
                        deviceWaveReplayState="SOURCE_CHANGED_RETRY"
                        break
                    }
                    cursor=step.cursor
                    deviceWaveReplayState="REPLAYING_H1_ARCHIVE"
                    deviceWaveReplayLastError=null
                }
            }.onFailure { e->
                deviceWaveReplayState="ANALYSIS_REPLAY_ERROR"
                deviceWaveReplayLastError=safeDiagnosticText(e.message?:e.javaClass.simpleName)
                runCatching { historyStore.waveReplayStatusUpdate(symbol,"ANALYSIS_REPLAY_ERROR",deviceWaveReplayLastError) }
            }
            if(!running) deviceWaveReplayState="STOPPED"
        },1L,1L,java.util.concurrent.TimeUnit.SECONDS)
    }

    private fun waveHierarchyFor(symbol: String, refresh: Boolean = false): WilliamsWaveHierarchy {
        val now = futuresMarketData.exchangeNowMs()
        val cutoff = now / 900_000L * 900_000L
        waveHierarchyCache[symbol]?.takeIf { it.asOf == cutoff && !refresh }?.let { return it }
        val frames = linkedMapOf<String, List<WilliamsWaveBar>>()
        // H6 is additional stand-alone market context; it cannot form a
        // geometrically nested H6 -> H4 parent due the 6h/4h bar alignment.
        for (frame in (williamsRequiredWaveFrames + "6h").distinct()) {
            frames[frame] = runCatching { fetchCandles(symbol, frame, 240) }
                .getOrDefault(emptyList()).map { WilliamsWaveBar(it.t,it.o,it.h,it.l,it.c,it.v) }
        }
        var report = buildWilliamsWaveHierarchy(frames, cutoff)
        for (recommended in suggestedWilliamsAnalyticalFrames(report)) {
            if (recommended in frames) continue
            frames[recommended] = runCatching { fetchCandles(symbol,recommended,240) }
                .getOrDefault(emptyList()).map { WilliamsWaveBar(it.t,it.o,it.h,it.l,it.c,it.v) }
        }
        report = buildWilliamsWaveHierarchy(frames,cutoff)

        // A separate observational pass reads the device's deep SQLite
        // archive, not only the old 240 recent bars. It explicitly resolves
        // H1 inside H4 inside D1 and attempts genuinely finer real candles
        // to reach the approximate 100-140-bar analysis resolution.
        // Never allow a history/cache failure to alter the execution hierarchy.
        val adaptive = runCatching {
            val hourlyCutoff=cutoff/3_600_000L*3_600_000L
            adaptiveWaveContextCache[symbol]
                ?.takeIf { it.first==hourlyCutoff }?.second?.let { return@runCatching JSONObject(it.toString()) }
            val historicalFrames = listOf(
                "1w","1d","12h","8h","6h","4h","2h","1h",
                "30m","15m","5m","3m","1m"
            )
            val history = historicalFrames.associateWith { frame ->
                // Deep history remains fully durable in SQLite; the current
                // wave engine examines 1800 recent closed bars per degree.
                // Scanning 6000*13 rows per symbol would risk stalling
                // the read-only scanner on resource-constrained devices.
                historyStore.loadRecent(symbol,frame,1800,
                    beforeMs=hourlyCutoff-williamsWaveFrames.getValue(frame)).map {
                    WilliamsWaveBar(it.openTime,it.open,it.high,it.low,it.close,it.volume)
                }
            }
            val contextReport=buildAdaptiveHistoricalWaveReport(history,hourlyCutoff)
            adaptiveWaveContextCache[symbol]=hourlyCutoff to JSONObject(contextReport.toString())
            requestMissingAdaptiveWaveFrames(symbol,contextReport,hourlyCutoff)
            contextReport
        }.getOrElse { error ->
            JSONObject().put("schema","ADAPTIVE_WILLIAMS_WAVE_HISTORY_V1")
                .put("status","HISTORY_UNVERIFIED")
                .put("error_type",error.javaClass.simpleName)
                .put("can_place_orders",false)
        }
        report=report.copy(adaptiveHistory=adaptive)

        val previous = executionStore.readState("wave_hierarchy_" + symbol)
        val proof = report.toJson().toString()
        if (previous != proof) {
            val revisions = runCatching { JSONArray(executionStore.readState("wave_revisions_" + symbol) ?: "[]") }
                .getOrDefault(JSONArray())
            val summary = JSONObject().put("as_of",cutoff)
                .put("scenarios",JSONArray(report.scenarios.map { JSONObject().put("id",it.id).put("status",it.status)
                    .put("label",it.label).put("active_label",it.activeLabel).put("w4_zero",it.w4Zero) }))
                .put("links",JSONArray(report.links.map { it.toJson() }))
            val bounded = JSONArray()
            for (i in maxOf(0,revisions.length()-31) until revisions.length()) bounded.put(revisions.get(i))
            bounded.put(summary)
            if (!executionStore.writeState("wave_hierarchy_"+symbol,proof) ||
                !executionStore.writeState("wave_revisions_"+symbol,bounded.toString())) {
                report = report.copy(frameErrors=report.frameErrors + ("PERSISTENCE" to "WAVE_PROOF_NOT_DURABLE"))
            }
        }
        waveHierarchyCache[symbol] = report
        return report
    }

    private fun triggeredOpposingSignal(
        symbol: String, direction: NativeFuturesCampaignCoordinator.Direction,
        candles: List<CandleN>, tick: Double, contractPrice: Double, openedAt: Long, profile:String=williamsTc2Profile
    ): CampaignSignalN? {
        if(openedAt<=0L) return null
        val now = futuresMarketData.exchangeNowMs()
        val closed=candles.filter { it.t>0 && it.t+WILLIAMS_H1_MS<=now }
        val candidates=h1OppositionCandidates(symbol,closed,tick,profile)
        val assessment=assessWilliamsScenarioOpposition(direction.name,openedAt,candidates.map { scenarioSignal(it) },
            closed.map { WilliamsWaveBar(it.t,it.o,it.h,it.l,it.c,it.v) },contractPrice,now)
        // An H1 price level may have triggered while the Android process
        // was offline, then been invalidated by a subsequent CLOSED H1 bar.
        // The generic first-terminal-event record is correct for canceling
        // pending entries, but is NOT fresh authority to exit the old trade.
        // This is a source/price-integrity gate, NOT a speculative wave veto.
        val rawOpposition=assessment.opposition
        val freshProof=if(profile==williamsTc2Profile && rawOpposition!=null)
            tc2OppositeExitLifecycle(rawOpposition.signal,rawOpposition.event,
                closed.map { WilliamsWaveBar(it.t,it.o,it.h,it.l,it.c,it.v) },now)
            else null
        val evidence=rawOpposition?.takeIf { freshProof?.valid!=false }
        check(executionStore.writeState("decision_h1_opposition_"+symbol,JSONObject()
            .put("observed_at_ms",now).put("scope_started_at_ms",openedAt).put("direction",direction.name)
            .put("trigger_price_basis","CONTRACT_PRICE").put("contract_price",contractPrice)
            .put("opposition",evidence?.toJson() ?: JSONObject.NULL)
            .put("opposition_revalidation",freshProof?.toJson() ?: JSONObject.NULL)
            .put("stale_opposition_observed",if(freshProof?.valid==false)
                rawOpposition?.toJson() ?: JSONObject.NULL else JSONObject.NULL)
            .put("uncertain",JSONArray(assessment.uncertain.map { it.toJson() })).toString())) {
                "H1_EXIT_PROOF_NOT_DURABLE" }
        if(assessment.uncertain.isNotEmpty() || freshProof?.valid==false) return null
        return candidates.firstOrNull { it.signalId==evidence?.signal?.id }
    }

    private fun scenarioSignal(signal:CampaignSignalN)=WilliamsScenarioSignal(signal.signalId,
        campaignSignalDirection(signal.type).orEmpty(),signal.strategyProfile,signal.executionSemantics,
        signal.signalBarTimeMs,signal.triggerPrice,signal.invalidationPrice.takeIf { it.isFinite() && it>0 },
        williamsH1SignalExpiry(signal.signalBarTimeMs,signal.type,signal.strategyProfile).takeIf { it>0L } ?: Long.MAX_VALUE)

    private fun h1OppositionCandidates(symbol:String,candles:List<CandleN>,tick:Double,profile:String):List<CampaignSignalN> {
        if(candles.size<45) return emptyList()
        val out=mutableListOf<CampaignSignalN>()
        // Reconstruct only causal prefixes. This also catches a valid level
        // crossed in a completed H1 bar while the app/scanner was offline.
        for (omitted in 0..minOf(5,candles.size-45)) {
            val prefix = candles.take(candles.size-omitted)
            out+=editionCampaignSignals(symbol,prefix,"1h",tick,profile,exitMode=true)
                .filter { it.role=="ENTRY" && (it.strategyProfile!=williamsNtdProfile ||
                    it.type.removePrefix("SHORT_")=="FRACTAL") }
        }
        return out.distinctBy { it.signalId }
    }

    private fun enrichWithMtf(baseCandidate: BaseAnalysis): BaseAnalysis {
        val symbol = baseCandidate.symbol
        val hierarchy = waveHierarchyFor(symbol)
        val setup = baseCandidate.wave
        val primaryDecisionSignal = campaignEntryCandidate(baseCandidate)
        val shortSetup = primaryDecisionSignal?.type?.startsWith("SHORT_", ignoreCase = true) == true
        val decisionDirection = if (primaryDecisionSignal == null) setup.direction else if (shortSetup) "DOWN" else "UP"
        val htf4h = runCatching { waveInfo(fetchCandles(symbol,"4h",150),"4h") }.getOrNull()
        val htf1d = runCatching { waveInfo(fetchCandles(symbol,"1d",150),"1d") }.getOrNull()
        val htfConfirmed = htf4h != null && if (shortSetup) htf4h.alligatorBearish && !htf4h.aoPositive
            else htf4h.alligatorBullish && htf4h.aoPositive
        val dailyAligned = htf1d != null && if (shortSetup) htf1d.alligatorBearish && !htf1d.aoPositive
            else htf1d.alligatorBullish && htf1d.aoPositive
        val viable = hierarchy.scenarios.filter { it.status == "PROVISIONAL" }.associateBy { it.id }
        val decision = viable.values.filter { it.frame == "1h" }.maxByOrNull { it.anchors.size }
        val parent = hierarchy.links.filter { it.child == decision?.id }.mapNotNull { viable[it.parent] }
            .minByOrNull { williamsWaveFrames.getValue(it.frame) }
        val nestedW3ParentW5 = hierarchy.links.any { link ->
            val p = viable[link.parent]; val c = viable[link.child]
            p?.activeLabel == "W5" && c?.activeLabel == "W3" && p.direction == decisionDirection &&
                c.direction == decisionDirection && link.relationship == "ALIGNED"
        }
        val countertrendCorrectionImpulse = hierarchy.links.any { link ->
            viable[link.parent]?.activeLabel in listOf("W2","W4","A","C") && link.relationship == "ALIGNED"
        }
        val lateSenior = viable.values.any { it.frame in listOf("6h","1d") &&
            it.direction == decisionDirection && it.activeLabel in listOf("W5","A","B","C") }
        val exhaustion = if (nestedW3ParentW5 || lateSenior || setup.position==5)
            maxOf(65.0,setup.exhaustionRisk) else setup.exhaustionRisk
        val bonus = (if (htfConfirmed) 8.0 else 0.0) + (if (dailyAligned) 4.0 else 0.0) -
            (if (nestedW3ParentW5 || lateSenior) 12.0 else 0.0)
        // H1 is the sole signal authority. M15 never manufactures an entry.
        // Its contained structure validates the separately labelled correction
        // mode in submitNativeFuturesCampaignEntry; it does not veto TREND entries.
        val finalSignal = if (campaignEngineEnabled) {
            // Liquidity is a last-moment exchange gate, not an H1 structural
            // signal attribute. A cached scanner book quote cannot erase TC2.
            primaryDecisionSignal != null && baseCandidate.atrPct in 0.0..0.08
        } else baseCandidate.signal
        var score = (baseCandidate.score+bonus).coerceIn(0.0,100.0)
        if (!finalSignal && baseCandidate.signal) score=minOf(score,84.0)
        val path = williamsRequiredWaveFrames.joinToString(" ; ") { frame ->
            val labels = viable.values.filter { it.frame==frame }.map { it.label+"→"+it.activeLabel }.distinct()
            frame+":"+(if (labels.isEmpty()) "?" else labels.joinToString("|"))
        }
        return baseCandidate.copy(score=score,signal=finalSignal,htfCandidate=htfConfirmed,
            wave=setup.copy(exhaustionRisk=exhaustion,path=path,entryFrame=campaignExecutionTimeframe,
                entryWave=setup.position,parentFrame=parent?.frame ?: "",parentWave=parent?.activeLabel?.removePrefix("W")?.toIntOrNull() ?: 0,
                entryConfidence=setup.confidence,nestedW3ParentW5=nestedW3ParentW5,
                countertrendCorrectionImpulse=countertrendCorrectionImpulse),
            reason=if (finalSignal && campaignEngineEnabled) "H1 Williams conditional candidate; context, wave correction mode, risk and exchange proof checked before submission"
                else baseCandidate.reason,
            campaignReady=campaignEngineEnabled && finalSignal,waveHierarchy=hierarchy)
    }

    private fun decisionTraceSnapshot(fullHistory:Boolean=false, selectedSymbols:Set<String>?=null):JSONObject {
        val journal=runCatching { futuresCampaignCoordinator.intentsSnapshot() }
        val intents=journal.getOrDefault(JSONArray())
        val audit=runCatching { auditStore.latestEntryPassportEvents() }
        val passportNow=futuresMarketData.cachedExchangeNowMs()
        val passportClockFresh=futuresMarketData.clockSnapshot().optBoolean("fresh",false)
        return JSONObject().apply { BinanceUsdMFuturesTestnetAdapter.APPROVED_SYMBOLS
            .filter { selectedSymbols == null || it in selectedSymbols }.forEach { symbol ->
            val trace=runCatching { JSONObject(executionStore.readState("decision_trace_"+symbol).orEmpty()) }
                .getOrDefault(JSONObject().put("symbol",symbol).put("state","NOT_ANALYSED"))
            val execution=runCatching { JSONObject(executionStore.readState("decision_execution_"+symbol).orEmpty()) }.getOrNull()
            execution?.let { trace.put("execution",it) }
            runCatching { JSONObject(executionStore.readState("decision_runtime_"+symbol).orEmpty()) }.getOrNull()
                ?.let { trace.put("runtime_preflight",it) }
            trace.put("order_chain_state",if(journal.isSuccess) "JOURNAL_SNAPSHOT" else "UNAVAILABLE_RECONCILE_REQUIRED")
            runCatching { JSONObject(executionStore.readState("decision_context_"+symbol).orEmpty()) }.getOrNull()
                ?.let { trace.put("admission_context",it) }
            runCatching { JSONObject(executionStore.readState("decision_m15_entry_"+symbol).orEmpty()) }.getOrNull()
                ?.let { trace.put("mtf_entry",it) }
            runCatching { JSONObject(executionStore.readState("decision_h1_parent_lifecycle_"+symbol).orEmpty()) }.getOrNull()
                ?.let { trace.put("parent_lifecycle",it) }
            runCatching { JSONObject(executionStore.readState("decision_h1_opposition_"+symbol).orEmpty()) }.getOrNull()
                ?.let { trace.put("opposition_check",it) }
            // Cockpit can explain WHY a counter-signal resembles an H1
            // correction against H4/D1, without implying a permitted order.
            runCatching { JSONObject(executionStore.readState("tc2_exit_regime_"+symbol).orEmpty()) }.getOrNull()
                ?.let { trace.put("tc2_senior_regime_shadow",it) }
            runCatching { JSONObject(executionStore.readState("tc2_exit_shadow_ab_"+symbol).orEmpty()) }.getOrNull()
                ?.let { trace.put("tc2_exit_book_vs_context_summary",it.optJSONObject("summary") ?: JSONObject()) }
            trace.put("order_chain",williamsExecutionChain(intents,symbol))
            trace.put("entry_passport",williamsEntryPassport(symbol,execution,intents,
                audit.getOrNull()?.get(symbol),passportNow,passportClockFresh,journal.isSuccess)
                .put("audit_available",audit.isSuccess))
            if(fullHistory) trace.put("entry_passport_events",runCatching {
                auditStore.recentEntryPassportEvents(symbol,500)
            }.getOrElse { JSONArray() })
            trace.put("signal_history",runCatching {
                WilliamsSignalJournal(executionStore).view(symbol,intents,System.currentTimeMillis()).apply {
                    if(!fullHistory) {
                        val facts=getJSONArray("signals");val events=getJSONArray("events")
                        val all=(0 until facts.length()).map { facts.getJSONObject(it) }
                        put("signals",JSONArray((all.takeLast(24)+all.filter { it.optString("state") in setOf("BINANCE_PENDING","PENDING_UNVERIFIED","PARTIAL_FILL") }).distinctBy { it.optString("signal_id") }))
                        put("events",JSONArray((maxOf(0,events.length()-32) until events.length()).map { events.getJSONObject(it) }))
                        put("display_events_limit",32)
                    }
                }
            }.getOrElse { JSONObject().put("state","HISTORY_UNAVAILABLE").put("can_place_orders",false) })
            put(symbol,trace)
        } }
    }
    private fun rejectDecision(symbol:String,reason:String) {
        runCatching { WilliamsSignalJournal(executionStore).decision(symbol,"RUNTIME_PREFLIGHT",reason,System.currentTimeMillis()) }
        runCatching { executionStore.writeState("decision_runtime_"+symbol,JSONObject()
            .put("stage","RUNTIME_PREFLIGHT").put("observed_at_ms",System.currentTimeMillis())
            .put("outcome",JSONObject().put("accepted",false).put("mutation_attempted",false).put("blocker",safeDiagnosticText(reason))).toString()) }
    }

    /**
     * Long-term market LOCATION (not a wave label or an entry trigger).
     * All extrema come strictly from persistently stored, CLOSED Binance H1
     * candles. Unknown/insufficient history is not presented as a strong signal.
     */
    private fun persistentH1MarketLocation(symbol: String): JSONObject {
        val rows = historyStore.loadRecent(symbol, "1h", 6000)
        val last = rows.lastOrNull()
        val result = JSONObject().put("source", "DEVICE_SQLITE_CLOSED_H1")
            .put("used_for_order_entry", false)
            .put("full_history_backfilled", historyStore.isComplete(symbol, "1h") &&
                historyStore.historyContinuityAudited(symbol,"1h"))
            .put("loaded_bars", rows.size)
            .put("first_bar_open_ms", rows.firstOrNull()?.openTime ?: JSONObject.NULL)
            .put("last_bar_open_ms", last?.openTime ?: JSONObject.NULL)
        if (last == null) return result.put("status", "NO_HISTORY")
        val exchangeTime = futuresMarketData.cachedExchangeNowMs()
        if (!futuresMarketData.isKlineOpenTimeClosed(last.openTime, "1h", exchangeTime)) {
            return result.put("status", "UNVERIFIED_LAST_H1_CLOSE")
        }
        for (period in listOf(150, 720, 2160, 6000)) {
            if (rows.size < period) {
                result.put("range_" + period + "_hours", JSONObject().put("status", "INSUFFICIENT_HISTORY"))
                continue
            }
            val sample = rows.takeLast(period)
            val low = sample.minOf { it.low }
            val high = sample.maxOf { it.high }
            val position = if (high > low)
                ((last.close - low) / (high - low)).coerceIn(0.0, 1.0)
                else null
            result.put("range_" + period + "_hours", JSONObject()
                .put("status", "OBSERVED_NOT_WAVE_CLASSIFICATION")
                .put("high", high).put("low", low)
                .put("last_close", last.close)
                .put("position_from_0_low_to_1_high", position ?: JSONObject.NULL))
        }
        return result.put("status", "HISTORICAL_CONTEXT")
    }

    private fun toJson(candidate: BaseAnalysis): JSONObject {
        val wave = candidate.wave
        // performCampaignScan deliberately does not call the old REST-heavy
        // enrichWithMtf path. Build the displayed context from real local data
        // here instead of serializing a null candidate.waveHierarchy as {}.
        val observedAt=futuresMarketData.exchangeNowMs()
        val contextErrors=linkedMapOf<String,String>()
        val localFrames=williamsObservedMarketFrames.associateWith { frame ->
            if(frame=="1h") candidate.candles.map { WilliamsWaveBar(it.t,it.o,it.h,it.l,it.c,it.v) }
            else runCatching {
                historyStore.loadRecent(candidate.symbol,frame,240,
                    beforeMs=observedAt-williamsWaveFrames.getValue(frame)).map {
                    WilliamsWaveBar(it.openTime,it.open,it.high,it.low,it.close,it.volume)
                }
            }.getOrElse { error ->
                contextErrors[frame]="HISTORY_READ_FAILED:"+error.javaClass.simpleName
                emptyList()
            }
        }
        val observedHierarchy=buildWilliamsObservedMarketContext(localFrames,observedAt,contextErrors)
        // Match the exact signal selected by execution, rather than displaying
        // the oldest item in the candidate list as if it were the pending entry.
        val primarySignal = campaignEntryCandidate(candidate)
        val signalStrength =
            if (candidate.signal) "CONFIRMED" else "WATCHING"

        val setupState =
            if (candidate.signal) "SIGNAL" else "WATCHING"

        val nestedW3 =
            wave.path.contains("W3")

        val nestedParentW5 = wave.nestedW3ParentW5

        // Never present a guessed junior W3 within a proposed senior W5 as a
        // 92/100 near-ideal entry. This remains an uncalibrated UI quality
        // indicator, NOT a statistical probability or exchange entry gate.
        val displayWaveScore =
            when {
                nestedParentW5 -> min(50.0, wave.confidence)
                wave.position == 3 -> min(86.0, wave.confidence)
                wave.position == 5 -> min(42.0, wave.confidence)
                else -> min(65.0, wave.confidence)
            }

        val riskReward =
            candidate.riskReward
        val lastH1 = candidate.candles.lastIndex
        val rhythm = candidate.waveHierarchy?.scenarios?.filter { it.frame == "1h" && it.status == "PROVISIONAL" }
            ?.maxByOrNull { it.anchors.size }
        val wave4Trace = JSONObject().put("status",rhythm?.w4Zero ?: "UNASSESSED")
            .put("examined_bars",rhythm?.scaleBars ?: JSONObject.NULL)
            .put("analytical_frame",rhythm?.scaleFrame ?: "")
            .put("source","TRADING_CHAOS_CH7_5_34_OSCILLATOR")
            .put("wave_labels","PROVISIONAL").put("wave4_completion_confirmed",false).put("can_place_orders",false)
        // NTD chapter 8 is a distinct fifth-dimension research profile:
        // never authorize a TC2 Futures order from these signals.
        val ntdBars = if (lastH1 >= 44) (maxOf(34, lastH1 - 30)..lastH1).map { index ->
            val candle = candidate.candles[index]
            val lines = alligator(candidate.candles, index)
            val values = (index - 4..index).map { ao(candidate.candles, it) }
            WilliamsNtdBar(
                h=candle.h, l=candle.l, jaw=lines.jaw, teeth=lines.teeth,
                lips=lines.lips, ao=values.last(), ac=exactAcAt(candidate.candles,index)
            )
        } else emptyList()
        val ntdTick = runCatching { symbolFilters(candidate.symbol).tick }.getOrDefault(0.0)
        fun ntdTrace(side: String): JSONObject {
            val result = williamsNtdBalanceLine(ntdBars, side, ntdTick)
            return JSONObject().put("side",side).put("status",result.status)
                .put("base_index",result.baseIndex)
                .put("reference_index",result.referenceIndex)
                .put("required_reference_extremes",result.requiredSteps)
                .put("completed_reference_extremes",result.completedSteps)
                .put("trigger_price",if(result.triggerPrice>0) result.triggerPrice else JSONObject.NULL)
                .put("protective_reference",if(result.protectiveReference>0) result.protectiveReference else JSONObject.NULL)
                .put("zone",result.zone).put("jaw_relationship",result.relation)
                .put("reason",result.reason).put("can_place_orders",false)
        }
        val ntdTrace = JSONObject().put("profile","NTD_CH8_BALANCE_LINE_RESEARCH_ONLY")
            .put("long",ntdTrace("LONG")).put("short",ntdTrace("SHORT"))
            .put("can_place_orders",false)
        val h1Ao = ao(candidate.candles, lastH1)
        val h1Ac = exactAcAt(candidate.candles,lastH1)
        fun waveRank(type: String) = nativeDirectionalHeuristicRank(
            signalType = type, waveDirection = wave.direction,
            wavePosition = wave.position, exhaustionRisk = wave.exhaustionRisk,
            bullishAlligator = wave.alligatorBullish,
            bearishAlligator = wave.alligatorBearish, ao = h1Ao, ac = h1Ac,
            bearishDivergence = wave.aoBearishDivergence,
            bullishDivergence = wave.aoBullishDivergence
        )
        val directionTrace = JSONObject()
            .put("long_rank_tiebreak", waveRank("LONG_REVERSAL"))
            .put("short_rank_tiebreak", waveRank("SHORT_REVERSAL"))
            .put("ao_divergence_bearish", wave.aoBearishDivergence)
            .put("ao_divergence_bullish", wave.aoBullishDivergence)
            .put("wave_label", wave.position)
            .put("wave_phase", wave.phase)
            .put("ratios_are_mandatory", false)
            .put("calibration", "ENGINEERING_HEURISTIC_UNCALIBRATED")
            .put("can_place_orders", false)

        val traceSignals=JSONArray(candidate.campaignSignals.map { signal -> JSONObject()
            .put("signal_id",signal.signalId).put("family",signal.type.removePrefix("SHORT_").removePrefix("LONG_")).put("type",signal.type)
            .put("direction",campaignSignalDirection(signal.type)).put("role",signal.role)
            .put("signal_bar_time_ms",signal.signalBarTimeMs).put("known_at_ms",signal.signalBarTimeMs+3_600_000L)
            .put("formation_at_ms",signal.formationAtMs).put("formation_time_basis",if(signal.formationAtMs==signal.signalBarTimeMs) "SIGNAL_BAR" else "SOURCE_PIVOT_OR_BASE")
            .put("formation_candle",candidate.candles.firstOrNull { it.t==signal.formationAtMs }?.let { JSONArray(listOf(it.t,it.o,it.h,it.l,it.c,it.v)) } ?: JSONObject.NULL)
            .put("confirmation_candle",candidate.candles.firstOrNull { it.t==signal.signalBarTimeMs }?.let { JSONArray(listOf(it.t,it.o,it.h,it.l,it.c,it.v)) } ?: JSONObject.NULL)
            .put("teeth_at_detection",signal.teethAtDetection.takeIf { it.isFinite() } ?: JSONObject.NULL)
            .put("expires_at_ms",if(signal.executionSemantics=="MARKET_ON_CLOSE") signal.signalBarTimeMs+3_600_000L+90_000L else williamsH1SignalExpiry(signal.signalBarTimeMs,signal.type,signal.strategyProfile))
            .put("trigger",signal.triggerPrice).put("protective_stop",signal.protectivePrice)
            .put("strategy_profile",signal.strategyProfile).put("execution_semantics",signal.executionSemantics)
            .put("setup_context",runCatching { JSONObject(signal.setupContext) }.getOrDefault(JSONObject())) })
        val line=alligator(candidate.candles,candidate.candles.lastIndex)
        val indicators=JSONObject().apply { mapOf("ao" to h1Ao,"ac" to h1Ac,"jaw" to line.jaw,"teeth" to line.teeth,"lips" to line.lips)
            .forEach { (name,value) -> put(name,if(value.isFinite()) value else JSONObject.NULL) } }
        // Root cause in Diagnostics (15): candidate.waveHierarchy is null on the
        // efficient H1 scan, even though observedHierarchy was fully built above.
        // Passing {} made ALL five decision_trace.market_phase frames
        // NOT_ANALYSED, while candidate.wave_hierarchy and market_readings
        // contained actual closed-candle data. Use exactly the same observed
        // hierarchy for the decision trace, never a guessed wave count.
        val trace=buildWilliamsDecisionTrace(candidate.symbol,williamsProfile,
            candidate.candles.map { WilliamsWaveBar(it.t,it.o,it.h,it.l,it.c,it.v) },futuresMarketData.exchangeNowMs(),
            indicators,traceSignals,observedHierarchy)
        // Read-only independent passports. Cached SQL history may be missing,
        // stale, or gapped; these are explicit states, never projected from H1.
        // Does not authorize or veto trading, and does not require M15 entry.
        val passports=JSONObject()
        val passportObservedAt=futuresMarketData.exchangeNowMs()
        val marketPhase=trace.getJSONObject("market_phase")
        for (frame in listOf("1d","6h","4h","1h","15m")) {
            val ms=williamsWaveFrames.getValue(frame)
            val reading=runCatching {
                val source=if(frame=="1h") candidate.candles.map {
                    WilliamsWaveBar(it.t,it.o,it.h,it.l,it.c,it.v)
                } else historyStore.loadRecent(candidate.symbol,frame,160).map {
                    WilliamsWaveBar(it.openTime,it.open,it.high,it.low,it.close,it.volume)
                }
                val closed=source.filter { it.t>0L && it.t<=passportObservedAt-ms }.takeLast(160)
                val result=williamsMarketReading(closed,marketPhase,frame)
                    .put("history_integrity",WilliamsHistoryIntegrity.inspect(closed,frame,passportObservedAt))
                    .put("closed_candle_count",closed.size)
                    .put("source",if(frame=="1h") "H1_CLOSED_SCANNER" else "SQLITE_CLOSED_HISTORY")
                val lastClose=closed.lastOrNull()?.t?.plus(ms) ?: 0L
                if(result.optString("state")=="OBSERVED" &&
                    (passportObservedAt<lastClose || passportObservedAt-lastClose>=ms*2)) {
                    result.put("state","STALE_HISTORY")
                }
                result
            }.getOrElse { failure ->
                JSONObject().put("schema","WILLIAMS_CHART_READING_V1")
                    .put("frame",frame).put("state","HISTORY_READ_FAILED")
                    .put("error_type",failure.javaClass.simpleName)
                    .put("history_integrity",JSONObject().put("root_cause","HISTORY_READ_FAILED")
                        .put("read_only",true).put("can_authorize_entries",false))
                    .put("can_place_orders",false).put("can_close",false)
            }
            passports.put(frame,reading)
        }
        trace.put("market_readings",passports)
        val observations=JSONArray(williamsSourceProfiles.mapNotNull { source ->
            executionStore.readState("edition_observation_"+candidate.symbol+"_"+source)
                ?.let { runCatching { JSONObject(it) }.getOrNull() }
        })
        val candidateCloseMs=candidate.candles.lastOrNull()?.t?.plus(WILLIAMS_H1_MS) ?: 0L
        // A raw source may see a formation which fails TC2 parent-lifecycle
        // qualification. These are deliberately DIFFERENT evidence stages.
        for (i in 0 until observations.length()) {
            val source=observations.optJSONObject(i) ?: continue
            source.put("evidence_scope","RAW_CLOSED_H1_BEFORE_PARENT_LIFECYCLE")
                .put("qualified_h1_signal_count",candidate.campaignSignals.count {
                    it.strategyProfile==source.optString("profile") })
                .put("same_closed_h1_as_candidate",candidateCloseMs>0L &&
                    source.optLong("as_of_close_ms")==candidateCloseMs)
                .put("trade_authority",false)
        }
        val funnel=runCatching {
            JSONObject(executionStore.readState("decision_h1_entry_funnel_"+candidate.symbol).orEmpty())
        }.getOrNull()?.takeIf {
            candidateCloseMs>0L && it.optLong("as_of_close_ms")==candidateCloseMs
        } ?: JSONObject().put("schema","WILLIAMS_H1_SOURCE_TO_TRADE_FUNNEL_V1")
            .put("status","MISSING_OR_STALE_H1_SOURCE_FUNNEL")
            .put("can_place_orders",false)
        trace.put("h1_entry_source_funnel",funnel)
        trace.put("edition_observations",observations)
        // Independent NTD/Course WHAT-IF history. Persist a causal H1
        // paper diary even when TC2 live execution is paused/blocked.
        // Never send an observer signal to Futures coordinator or TradeJournal.
        val observerPaper=JSONObject()
        for(source in listOf(williamsNtdProfile,williamsCourseProfile)) {
            val key=williamsObserverPaperKey(candidate.symbol,source)
            val observer=(0 until observations.length()).mapNotNull { observations.optJSONObject(it) }
                .singleOrNull { it.optString("profile")==source }
            val asOf=candidate.candles.lastOrNull()?.t?.plus(WILLIAMS_H1_MS) ?: 0L
            val valid=observer?.optString("state") in setOf("FORMATION_OBSERVED","NO_VALID_FORMATION") &&
                observer?.optLong("as_of_close_ms")==asOf
            val recorded=runCatching {
                val prior=executionStore.readState(key)?.let { JSONObject(it) }
                if(!valid) {
                    // Keep prior paper position/intents untouched on an
                    // analyst failure; false zero-signals are not evidence.
                    (prior?.let { JSONObject(it.toString()) } ?: JSONObject())
                        .put("status","SOURCE_OBSERVATION_UNVERIFIED")
                        .put("source_scanner_status",observer?.optString("state") ?: "MISSING")
                        .put("can_place_orders",false)
                } else {
                    val paper=williamsObserverPaperAdvance(
                        prior,candidate.symbol,source,
                        candidate.candles.map { WilliamsWaveBar(it.t,it.o,it.h,it.l,it.c,it.v) },
                        traceSignals,passportObservedAt)
                    // Same H1 source-specific NTD book planner as legacy
                    // NTD campaigns, but it ONLY appends research evidence.
                    // Exit signals are not Binance fills or executable exits.
                    val updated=if(source==williamsNtdProfile &&
                        paper.optJSONObject("paper_position")!=null &&
                        ntdTick.isFinite() && ntdTick>0) {
                        val raw=candidate.candles
                        val oscillatorPoints=exactCandleOscillators(raw)
                        val aa=oscillatorPoints.map { it.ao }
                        val cc=oscillatorPoints.map { it.ac }
                        williamsNtdObserverBookEvidence(
                            paper,candidate.symbol,
                            raw.map { WilliamsWaveBar(it.t,it.o,it.h,it.l,it.c,it.v) },
                            williamsAlligatorLine(raw,8,5).map { it ?: Double.NaN },
                            williamsAlligatorLine(raw,5,3).map { it ?: Double.NaN },
                            aa,cc,ntdTick,passportObservedAt)
                    } else if(source==williamsCourseProfile) {
                        williamsCourseObserverLocations(
                            paper,candidate.symbol,observedHierarchy,
                            candidate.candles.last().t+WILLIAMS_H1_MS)
                    } else paper
                    // Append first: journal replay after an Android crash
                    // is idempotent on the archive's event primary keys.
                    observerPaperArchive.append(candidate.symbol,source,updated)
                    check(executionStore.writeState(key,updated.toString())) {
                        "OBSERVER_PAPER_SQLITE_WRITE_FAILED"
                    }
                    updated.put("retained_archive_event_count",observerPaperArchive
                        .snapshot(candidate.symbol,source,1).optLong("retained_event_count"))
                }
            }.getOrElse { failure ->
                JSONObject().put("status","OBSERVER_PAPER_UNAVAILABLE")
                    .put("error_type",failure.javaClass.simpleName)
                    .put("can_place_orders",false)
            }
            observerPaper.put(source,recorded)
        }
        // TC1 first-edition evidence is not a disguised TC2 paper entry.
        // Save its separate causally known terminal-wave observations,
        // with NO fabricated first-edition entry/exit or exchange fill.
        observerPaper.put(WILLIAMS_TC1_OBSERVER,runCatching {
            val key=williamsTc1ObserverKey(candidate.symbol)
            val prior=executionStore.readState(key)?.let { JSONObject(it) }
            val updated=williamsTc1ResearchAdvance(prior,candidate.symbol,observedHierarchy,observedAt)
            if(updated.optString("status")=="TC1_WAVE_EVIDENCE_ONLY_NOT_A_PAPER_EXECUTOR") {
                observerPaperArchive.append(candidate.symbol,WILLIAMS_TC1_OBSERVER,updated)
                check(executionStore.writeState(key,updated.toString())) {
                    "TC1_RESEARCH_SQLITE_WRITE_FAILED"
                }
            }
            updated
        }.getOrElse { failure ->
            JSONObject().put("status","TC1_RESEARCH_UNAVAILABLE")
                .put("error_type",failure.javaClass.simpleName)
                .put("can_place_orders",false)
        })
        trace.put("observer_paper_history",observerPaper)
        val traceBooks=trace.getJSONArray("books")
        for(j in 0 until traceBooks.length()) {
            val book=traceBooks.getJSONObject(j)
            val source=(0 until observations.length()).mapNotNull { observations.optJSONObject(it) }
                .firstOrNull { it.optString("profile")==book.optString("profile") }
            book.put("evidence_scope","QUALIFIED_H1_CONTEXT_AFTER_LIFECYCLE")
                .put("raw_formation_count",source?.optInt("signal_count",0) ?: JSONObject.NULL)
                .put("same_h1_source_as_candidate",source?.optBoolean("same_closed_h1_as_candidate",false)
                    ?: false)
        }
        for(index in 0 until observations.length()) {
            val observation=observations.getJSONObject(index)
            if(observation.optString("state")=="ANALYSIS_FAILED") for(j in 0 until traceBooks.length()) {
                val book=traceBooks.getJSONObject(j)
                if(book.optString("profile")==observation.optString("profile"))
                    book.put("state","ANALYSIS_FAILED").put("error_type",observation.optString("error_type"))
            }
        }
        runCatching { WilliamsSignalJournal(executionStore).observe(candidate.symbol,traceSignals,futuresMarketData.exchangeNowMs(),entryTimePolicy) }
        if(!candidate.campaignReady) rejectDecision(candidate.symbol,"H1_STRUCTURE_NOT_READY: "+candidate.reason)
        runCatching { executionStore.writeState("decision_trace_"+candidate.symbol,trace.toString()) }
        return JSONObject()
            .put("decision_trace",trace)
            .put("persistent_h1_market_location", runCatching {
                persistentH1MarketLocation(candidate.symbol)
            }.getOrElse {
                JSONObject().put("status", "HISTORY_READ_FAILED")
                    .put("used_for_order_entry", false)
            })
            .put("directional_context_native", directionTrace)
            .put("wave4_zero_line_diagnostic", wave4Trace)
            .put("ntd_balance_line_diagnostics", ntdTrace)
            .put("wave_hierarchy",observedHierarchy)
             .put("execution_policy",williamsExecutionPolicySnapshot()).put("strategy_profile", williamsProfile)
            .put("wave_scores_calibrated", false)
            .put("symbol", candidate.symbol)
            .put("score", candidate.score)
            .put("signal", candidate.signal)
            .put("setup_score", candidate.score)
            .put("signal_strength", signalStrength)
            .put("breakout_distance_pct", candidate.breakoutDistancePct * 100.0)
            .put("risk_pct", candidate.riskPct * 100.0)
            .put("risk_reward", riskReward)
            .put("ao_bearish_divergence", wave.aoBearishDivergence)
            .put("ao_bullish_divergence", wave.aoBullishDivergence)
            .put("atr_pct", candidate.atrPct)
            .put("spread_pct", candidate.spreadPct)
            .put("obi", candidate.obi)
            .put("trade_flow_imbalance", candidate.tradeFlowImbalance)
            .put("htf_confirmed", candidate.htfCandidate)
            .put("setup_state", setupState)
            .put("reason", candidate.reason)
            .put("campaign_engine", campaignEngineEnabled)
            .put("closed_h1_as_of_ms",candidate.candles.lastOrNull()?.let { it.t+WILLIAMS_H1_MS } ?: 0L)
            // Each source ran independently on this exact closed H1 series.
            // Preserve absent/failed observer evidence instead of quietly
            // equating "no signal" with "analyser could not execute".
            .put("edition_observations",observations)
            .put("observer_paper_history",observerPaper)
            .put("campaign_ready", candidate.campaignReady)
            .put(
                "campaign_signals",
                JSONArray().apply {
                    candidate.campaignSignals.forEach { s ->
                        put(
                            JSONObject()
                                .put("signal_id", s.signalId)
                                .put("type", s.type)
                                .put("role", s.role)
                                .put("strategy_profile",s.strategyProfile).put("execution_semantics",s.executionSemantics)
                                .put("signal_bar_time_ms", s.signalBarTimeMs)
                                .put("trigger_price", s.triggerPrice)
                                .put("protective_price", s.protectivePrice)
                                .put("teeth_at_detection", s.teethAtDetection)
                                .put("invalidation_price", s.invalidationPrice)
                                .put("reason", s.reason)
                        )
                    }
                }
            )
            .put("entry_signal_type", primarySignal?.type ?: JSONObject.NULL)
            .put("entry_trigger_price", primarySignal?.triggerPrice ?: JSONObject.NULL)
            .put("entry_protective_price", primarySignal?.protectivePrice ?: JSONObject.NULL)
            .put("wise_man_count", directionalAlignmentCount(candidate, primarySignal))
            .put("signal_family", "ALLIGATOR_AO_FRACTAL")
            .put("wave_score", displayWaveScore)
            .put("wave_position", wave.position)
            .put("wave_phase", wave.phase)
            .put("wave_confidence", wave.confidence)
            .put("wave_exhaustion_risk", wave.exhaustionRisk)
            .put("nested_w3", nestedW3)
            .put("nested_w3_parent_w5", nestedParentW5)
            .put("entry_timeframe", wave.entryFrame)
            .put("entry_wave", wave.entryWave)
            .put("parent_timeframe", wave.parentFrame)
            .put("parent_wave", wave.parentWave)
            .put("entry_wave_confidence", wave.entryConfidence)
            .put(
                "wave_path",
                if (wave.path.isBlank()) {
                    "1d ? > 4h ? > 1h ? > 15m ?"
                } else {
                    wave.path
                }
            )
    }

    /**
     * Directional alignment proxy for the cockpit, not a substitute for the
     * book-defined Three Wise Men sequence. All three checks use the direction
     * and levels of the same primary signal that the execution path evaluates.
     */
    private fun directionalAlignmentCount(
        candidate: BaseAnalysis,
        signal: CampaignSignalN?
    ): Int {
        if (signal == null || candidate.candles.isEmpty()) return 0
        val short = signal.type.startsWith("SHORT_", ignoreCase = true)
        val lastIndex = candidate.candles.lastIndex
        val close = candidate.candles[lastIndex].c
        val lines = alligator(candidate.candles, lastIndex)
        val alligatorAligned = if (short) {
            lines.lips < lines.teeth && lines.teeth < lines.jaw && close < lines.lips
        } else {
            lines.lips > lines.teeth && lines.teeth > lines.jaw && close > lines.lips
        }
        val aoValue = ao(candidate.candles, lastIndex)
        val momentumAligned = if (short) aoValue.isFinite() && aoValue < 0.0
            else aoValue.isFinite() && aoValue > 0.0
        val triggerGeometryValid = if (short) {
            signal.triggerPrice.isFinite() && signal.protectivePrice.isFinite() &&
                signal.triggerPrice > 0.0 && signal.protectivePrice > signal.triggerPrice &&
                signal.triggerPrice < close
        } else {
            signal.triggerPrice.isFinite() && signal.protectivePrice.isFinite() &&
                signal.triggerPrice > close && signal.protectivePrice > 0.0 &&
                signal.protectivePrice < signal.triggerPrice
        }
        return listOf(alligatorAligned, momentumAligned, triggerGeometryValid).count { it }
    }

    /**
     * Williams Alligator line aligned to the candle on which it is displayed.
     * Uses Median Price, SMMA seeded by the first-period mean, and a historical
     * lookup for the forward plot displacement (never future candle data).
     */
    private fun williamsAlligatorLine(
        candles: List<CandleN>,
        period: Int,
        displacement: Int
    ): List<Double?> {
        val median = candles.map { (it.h + it.l) / 2.0 }
        return shiftAlligatorForDisplay(smmaSeededValues(median, period), displacement)
    }

    private fun alligator(
        candles: List<CandleN>,
        index: Int
    ): TripleValues {
        if (candles.isEmpty() || index !in candles.indices) {
            return TripleValues(0.0, 0.0, 0.0)
        }
        val jaw = williamsAlligatorLine(candles, 13, 8).getOrNull(index) ?: 0.0
        val teeth = williamsAlligatorLine(candles, 8, 5).getOrNull(index) ?: 0.0
        val lips = williamsAlligatorLine(candles, 5, 3).getOrNull(index) ?: 0.0
        return TripleValues(jaw, teeth, lips)
    }

    private data class TripleValues(
        val jaw: Double,
        val teeth: Double,
        val lips: Double
    )

    private fun smma(
        values: List<Double>,
        length: Int
    ): List<Double> {
        if (values.isEmpty()) return emptyList()

        val output = MutableList(values.size) { values[0] }
        for (i in 1 until values.size) {
            output[i] =
                (
                    output[i - 1] * (length - 1) +
                        values[i]
                    ) / length
        }
        return output
    }

    private fun ao(candles: List<CandleN>, index: Int): Double =
        exactAoAt(candles, index)

    private fun aoBearishDivergence(candles: List<CandleN>): Boolean =
        nativeConfirmedAoLegDivergence(
            highs = candles.map { it.h }, lows = candles.map { it.l },
            ao = exactAoSeries(candles).toList(), bearish = true
        )

    private fun aoBullishDivergence(candles: List<CandleN>): Boolean =
        nativeConfirmedAoLegDivergence(
            highs = candles.map { it.h }, lows = candles.map { it.l },
            ao = exactAoSeries(candles).toList(), bearish = false
        )
    private fun latestConfirmedUpFractal(
        candles: List<CandleN>,
        currentIndex: Int
    ): Int? {
        val lastConfirmedCenter =
            currentIndex - 2

        if (lastConfirmedCenter < 2) return null

        val start =
            max(2, lastConfirmedCenter - 40)

        for (i in lastConfirmedCenter downTo start) {
            if (isUpFractal(candles, i)) {
                return i
            }
        }

        return null
    }

    private fun isUpFractal(
        candles: List<CandleN>,
        i: Int
    ): Boolean {
        if (i < 2 || i + 2 >= candles.size) {
            return false
        }

        return candles[i].h > candles[i - 1].h &&
            candles[i].h > candles[i - 2].h &&
            candles[i].h > candles[i + 1].h &&
            candles[i].h > candles[i + 2].h
    }

    private fun isDownFractal(
        candles: List<CandleN>,
        i: Int
    ): Boolean {
        if (i < 2 || i + 2 >= candles.size) {
            return false
        }

        return candles[i].l < candles[i - 1].l &&
            candles[i].l < candles[i - 2].l &&
            candles[i].l < candles[i + 1].l &&
            candles[i].l < candles[i + 2].l
    }

    private data class ClosedWaveKey(val frame:String,val fingerprint:String)
    private val closedWaveMemo=ClosedStructureMemo<ClosedWaveKey,WaveInfo>(96)

    private fun waveInfo(candles: List<CandleN>, frame: String): WaveInfo {
        if(candles.size<40 || frame !in williamsWaveFrames || candles.any { !it.exchangeClosed })
            return neutralWave(candles,frame)
        val input=candles.toList()
        return closedWaveMemo.getOrCompute(ClosedWaveKey(frame,closedCandleFingerprint(input))) {
            calculateClosedWaveInfo(input,frame)
        }
    }

    private fun calculateClosedWaveInfo(candles: List<CandleN>, frame: String): WaveInfo {
        if (candles.size < 40 || frame !in williamsWaveFrames) return neutralWave(candles,frame)
        val bars = candles.map { WilliamsWaveBar(it.t,it.o,it.h,it.l,it.c,it.v) }
        val primary = williamsHypothesesFromAnchors(frame,bars,
            confirmedWilliamsWaveAnchors(bars,williamsWaveFrames.getValue(frame)))
            .filter { it.status == "PROVISIONAL" }.maxByOrNull { it.anchors.size }
        val lines = alligator(candles,candles.lastIndex)
        val current = candles.last().c
        val bullish = lines.lips > lines.teeth && lines.teeth > lines.jaw && current > lines.lips
        val bearish = lines.lips < lines.teeth && lines.teeth < lines.jaw && current < lines.lips
        val position = primary?.label?.removePrefix("W")?.toIntOrNull() ?: 0
        val late = position == 5 || primary?.label in listOf("A","B","C","ABC_COMPLETE")
        val divergence = if (primary?.direction == "DOWN") aoBullishDivergence(candles)
            else aoBearishDivergence(candles)
        val exhaustion = if (late) if (divergence) 85.0 else 65.0 else 25.0
        // This is an explicitly uncalibrated display score, not a posterior.
        val confidence = primary?.let { minOf(85.0,50.0+(it.anchors.size-2)*5.0) } ?: 0.0
        return WaveInfo(position=position,
            phase=if (primary == null) "UNKNOWN" else if (position in listOf(2,4) || late && position==0) "CORRECTION" else "IMPULSE",
            confidence=confidence,exhaustionRisk=exhaustion,direction=primary?.direction ?: "NEUTRAL",
            path=frame+":"+(primary?.label ?: "?"),alligatorBullish=bullish,alligatorBearish=bearish,
            aoPositive=ao(candles,candles.lastIndex)>0.0,aoBearishDivergence=aoBearishDivergence(candles),
            aoBullishDivergence=aoBullishDivergence(candles),
            currentLegPct=primary?.anchors?.lastOrNull()?.let { abs(current-it.price)/it.price*100.0 } ?: 0.0)
    }

    private fun neutralWave(
        candles: List<CandleN>,
        frame: String = "1h"
    ): WaveInfo =
        WaveInfo(
            position = 0,
            phase = "UNKNOWN",
            confidence = 0.0,
            exhaustionRisk = 0.0,
            direction = "NEUTRAL",
            path = frame + ":?",
            alligatorBullish = false,
            alligatorBearish = false,
            aoPositive = false,
            aoBearishDivergence = false,
            aoBullishDivergence = false,
            currentLegPct = 0.0
        )

    private fun atrAbs(
        candles: List<CandleN>,
        length: Int = 14
    ): Double {
        if (candles.size < length + 1) return 0.0

        val trueRanges = mutableListOf<Double>()
        for (i in 1 until candles.size) {
            val current = candles[i]
            val previous = candles[i - 1]
            trueRanges.add(
                max(
                    current.h - current.l,
                    max(
                        abs(current.h - previous.c),
                        abs(current.l - previous.c)
                    )
                )
            )
        }

        return trueRanges
            .takeLast(length)
            .average()
    }

    private fun atrPct(
        candles: List<CandleN>
    ): Double {
        val price =
            candles.lastOrNull()?.c ?: 0.0

        if (price <= 0.0) return 0.0

        return atrAbs(candles) / price
    }

    private fun frameSeconds(frame: String): Long = when (frame) {
        "1m" -> 60L
        "3m" -> 180L
        "5m" -> 300L
        "15m" -> 900L
        "30m" -> 1800L
        "1h" -> 3600L
        "2h" -> 7200L
        "4h" -> 14400L
        "6h" -> 21600L
        "8h" -> 28800L
        "12h" -> 43200L
        "1d" -> 86400L
        "3d" -> 259200L
        "1w" -> 604800L
        "1M" -> 2592000L
        else -> 0L
    }


    // Legacy local-time dailyTradeGuard removed: it stopped trades after only
    // two losses and was never wired to the canonical exchange-UTC Futures gate.
    // Risk admission is owned by futuresLossStreakGuard() and dailyEntryHalt().

    private fun startRestDataProbe() {
        if (restProbeRunning) return
        restProbeRunning = true
        // The signed account probe below can block on REST. Never couple that
        // latency to the 30-second Binance UTC-day clock safety gate. Only this
        // independent read-only clock pulse refreshes the cached server sample;
        // a failed /fapi/v1/time request still leaves all NEW entries blocked.
        exchangeClockProbeThread = Thread {
            while (restProbeRunning) {
                runCatching { futuresMarketData.exchangeNowMs() }
                try { Thread.sleep(5_000L) }
                catch (_: InterruptedException) { break }
            }
        }.apply {
            isDaemon = true
            name = "williams-futures-exchange-clock-probe"
            start()
        }
        restProbeThread = Thread {
            var lastAccountProbe = 0L
            while (restProbeRunning) {
                val started = System.currentTimeMillis()
                // Market and account health are independent. An account schema/auth
                // error must not erase a successful public ticker snapshot.
                try {
                    val rows = futuresMarketData.tickerPrices()
                    var found = 0
                    for (i in 0 until rows.length()) {
                        val row = rows.optJSONObject(i) ?: continue
                        val symbol = row.optString("symbol").uppercase(Locale.US)
                        val price = row.optString("price").toDoubleOrNull() ?: 0.0
                        if (symbol in coreSymbols && price.isFinite() && price > 0.0) {
                            livePrices[symbol] = price
                            livePriceUpdatedAtMs[symbol] = System.currentTimeMillis()
                            if (symbol == primarySymbol) restLastTickerPrice = price
                            found++
                        }
                    }
                    restMarketReady = found == coreSymbols.size
                    restLastSuccessMs = System.currentTimeMillis()
                    restLastLatencyMs = System.currentTimeMillis() - started
                    restLastError = if (restMarketReady) null else
                        "Futures ticker returned $found/${coreSymbols.size} approved contracts"
                } catch (x: Exception) {
                    restLastError = x.javaClass.simpleName + ": " + (x.message ?: "")
                    restLastLatencyMs = System.currentTimeMillis() - started
                    restMarketReady = false
                }

                if (key().isNotBlank() && secret().isNotBlank() &&
                    System.currentTimeMillis() - lastAccountProbe >= 15_000L
                ) {
                    lastAccountProbe = System.currentTimeMillis()
                    try {
                        val account = futuresCampaignCoordinator.accountSnapshot()
                        if (!updateCachedFuturesAccount(account)) {
                            // Keep the specific sanitized schema diagnostic from the parser.
                            restAccountLastError = restAccountLastError
                                ?: "Futures account balance/equity validation failed"
                        }
                    } catch (x: Exception) {
                        restAccountReady = false
                        restAccountLastError = x.javaClass.simpleName + ": " + (x.message ?: "")
                    }
                } else if (key().isBlank() || secret().isBlank()) {
                    restAccountReady = false
                    restAccountLastError = "Binance Futures credentials not configured"
                }
                try { Thread.sleep(5_000L) }
                catch (_: InterruptedException) { break }
            }
        }.apply {
            isDaemon = true
            name = "williams-futures-rest-probe"
            start()
        }
    }

    @Synchronized
    private fun scannerSnapshot(compactForCockpit: Boolean = false): JSONObject {
        val candidateView = if (compactForCockpit)
            cockpitCandidateDisplayProjection(candidates) else candidates
        return JSONObject()
            .put("version", BuildConfig.VERSION_NAME)
            .put("cached", true)
            .put("scanning", scanning)
            .put("scanner_state", scannerObservedState(scanning,scannerState))
            .put("scanner_error", scannerError ?: JSONObject.NULL)
            .put("scanner_symbol_errors",lastScannerSymbolErrors)
            .put("market_metadata_warning",scannerMarketMetadataWarning ?: JSONObject.NULL)
            .put("h1_scanner_history_ready",readOnlyH1Ready)
            .put("h1_ready_symbol_count",h1HistoryReadyCount)
            // Historical field retained for old diagnostic consumers.
            .put("h1_all_ten_ready",historyReady)
            .put("h1_all_approved_ready",historyReady)
            .put("optional_context_history_ready",optionalContextHistoryReady)
            .put("run_id", scanRunId)
            .put("progress_symbols", scanProgressSymbols)
            .put("progress_total", coreSymbols.size)
            .put("scan_symbols", JSONArray().apply { scanSymbols.forEach { put(it) } })
            .put("approved_symbols", JSONArray().apply { coreSymbols.forEach { put(it) } })
            .put("last_progress_at", scanLastProgressAt)
            .put("last_error", lastError ?: JSONObject.NULL)
            .put("last_scan_at", lastScanAt)
            .put("last_scan_duration_ms", lastScanDurationMs)
            .put("symbols_scanned", lastSymbolsScanned)
            .put("scan_universe", scannerUniverseLabel)
            .put("deep_wave_targets", waveTopN)
            .put("candidates", candidateView)
            .put(
                "best_candidate",
                if (candidateView.length() > 0) candidateView.getJSONObject(0)
                else JSONObject().put("symbol", primarySymbol)
            )
    }

    fun scanner(refresh: Boolean): JSONObject {
        if (refresh) requestScan()
        return scannerSnapshot()
    }

    /** Trigger read-only H1 scanning with a small explicit ACK only.
     * Never bypasses scanner readiness, Futures execution gate, or history
     * causality. The subsequent compact cockpit response carries actual data.
     */
    fun requestScanCompact(): JSONObject {
        requestScan()
        return JSONObject().put("scanner_state", scannerObservedState(scanning, scannerState))
            .put("scanning", scanning)
            .put("run_id", scanRunId)
            .put("progress_symbols", scanProgressSymbols)
            .put("progress_total", coreSymbols.size)
            .put("scanner_error", scannerError ?: JSONObject.NULL)
            .put("can_authorize_order", false)
    }

    fun status(fast: Boolean = false, includeDecisionTraces: Boolean = true,
               selectedTraceSymbols: Set<String>? = null): JSONObject {
        if (!fast && (primaryCandles.isEmpty() || !candleSeriesCurrent(primaryCandles, interval))) {
            runCatching {
                primaryCandles =
                    fetchCandles(primarySymbol, interval, 150)
            }.onFailure {
                lastError =
                    it.message ?: it.javaClass.simpleName
            }
        }

        // Dashboard positions/PnL must come from the Futures exchange snapshot,
        // never the retired Spot PositionState cache.
        val credentialsConfigured = key().isNotBlank() && secret().isNotBlank()
        if (credentialsConfigured && fast) refreshFuturesAccountSnapshotIfNeeded()
        var futuresPositionSnapshotError: String? = null
        var positionObservedAtMs = 0L
        val futuresPositions = if (credentialsConfigured) {
            if (fast) {
                val (snapshot, refreshError, snapshotAt) = fastFuturesPositionsSnapshot()
                futuresPositionSnapshotError = refreshError
                positionObservedAtMs = snapshotAt
                snapshot
            } else {
                runCatching {
                    val display = futuresPositionDisplaySnapshot()
                    positionObservedAtMs = display.observedAtMs
                    JSONArray(display.positionsJson)
                }.getOrElse { failure ->
                    futuresPositionSnapshotError = failure.message ?: failure.javaClass.simpleName
                    reconcileRequired = true
                    persistSafetyFlag("reconcile_required", true)
                    lastError = "Futures position snapshot unavailable; trading blocked: " + futuresPositionSnapshotError
                    stateMachine.force(TradingState.RECONCILE_REQUIRED, lastError ?: "Futures position snapshot unavailable")
                    JSONArray()
                }
            }
        } else {
            JSONArray()
        }
        val futuresPositionsSnapshotOk = credentialsConfigured && futuresPositionSnapshotError == null &&
            CockpitDiagnostics.fresh(positionObservedAtMs,System.currentTimeMillis(),CockpitDiagnostics.POSITION_TTL_MS)
        val firstPosition = futuresPositions.optJSONObject(0)
        var livePnl = 0.0
        var totalEntryNotional = 0.0
        for (i in 0 until futuresPositions.length()) {
            val row = futuresPositions.optJSONObject(i)
                ?: throw IllegalStateException("Malformed normalized Futures position row in dashboard snapshot")
            livePnl += row.optDouble("unrealized_pnl_usdt", 0.0)
            val entry = row.optDouble("entry", 0.0)
            val qty = row.optDouble("qty", 0.0)
            if (entry > 0.0 && qty > 0.0) totalEntryNotional += entry * qty
        }
        val livePnlPct = if (totalEntryNotional > 0.0) livePnl / totalEntryNotional else 0.0
        val riskIntents = runCatching { futuresCampaignCoordinator.intentsSnapshot() }.getOrNull()
        val futuresIntents = riskIntents ?: JSONArray()
        // The dashboard must distinguish an unreadable journal from an empty one.
        val reserveProjection = futuresCockpitRiskProjection(riskIntents)
        val futuresReservedRiskPct = reserveProjection.pct
        val utcDayStart = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC")).apply {
            timeInMillis = if (fast) futuresMarketData.cachedExchangeNowMs() else runCatching { futuresMarketData.exchangeNowMs() }.getOrElse { System.currentTimeMillis() }
            set(java.util.Calendar.HOUR_OF_DAY, 0)
            set(java.util.Calendar.MINUTE, 0)
            set(java.util.Calendar.SECOND, 0)
            set(java.util.Calendar.MILLISECOND, 0)
        }.timeInMillis
        val futuresTradesToday = (0 until futuresIntents.length()).count { i ->
            val intent = futuresIntents.optJSONObject(i) ?: return@count false
            intent.optString("intent_role") == "EXIT" &&
                intent.optLong("created_at_ms", 0L) >= utcDayStart
        }
        val futuresDailyPnl = executionStore.readState("futures_daily_pnl_usdt")
            ?.toDoubleOrNull() ?: 0.0
        val futuresDailyLossPct = executionStore.readState("futures_daily_loss_pct")
            ?.toDoubleOrNull() ?: 0.0
        val futuresDailyCapitalFlow = executionStore.readState("futures_daily_capital_flow_usdt")
            ?.toDoubleOrNull() ?: 0.0

        if (!fast && key().isNotBlank() && secret().isNotBlank() && !restAccountReady) {
            runCatching {
                val account = futuresCampaignCoordinator.accountSnapshot()
                check(updateCachedFuturesAccount(account)) {
                    "Futures account returned invalid balance/equity values"
                }
            }.onFailure { lastError = "Futures account status: " + (it.message ?: it.javaClass.simpleName) }
        }

        // Snapshot reconciliation state around the coordinator call. The
        // coordinator's temporary in-progress state is not a durable runtime
        // inconsistency, and signed REST work can race status collection.
        val reconciliationAttemptBefore = lastReconciliationAttemptAtMs
        val reconciliationRunningBefore = futuresReconciliationRunning
        val futuresRuntimeStatus = runCatching { futuresCampaignCoordinator.status() }
            .getOrElse { JSONObject().put("state", "RECONCILE_REQUIRED").put("blocker", it.message ?: it.javaClass.simpleName) }
        // Attach protection from the SAME immutable position display generation.
        // The coordinator's execution state/proofs are never changed by UI GETs.
        cachedFuturesPositionEnvelope?.takeIf {
            it.observedAtMs == positionObservedAtMs && it.positionsJson == futuresPositions.toString()
        }?.let { display ->
            futuresRuntimeStatus.put("exchange_protection_observations",JSONArray(display.protectionJson))
                .put("protection_observation_scope","SIGNED_GET_ONLY_DISPLAY_NOT_EXECUTION_AUTHORITY")
        }
        val coordinatorReconciliationInProgress = futuresRuntimeStatus.optBoolean("reconciliation_running", false)
        val reconciliationObserved = coordinatorReconciliationInProgress ||
            reconciliationRunningBefore || futuresReconciliationRunning ||
            lastReconciliationAttemptAtMs != reconciliationAttemptBefore
        val coordinatorState = futuresRuntimeStatus.optString("state", "RECONCILE_REQUIRED")
            .uppercase(Locale.US)
        // In campaign mode the exchange coordinator is authoritative. The local FSM can
        // lag during a REST reconciliation; never display ENTRY_PENDING/READY as if it
        // were settled while the coordinator is still reconciling or protection is unknown.
        val effectiveDisplayState = authoritativeRuntimeDisplayState(campaignEngineEnabled, running, paused,
            killLatched, coordinatorState, stateName())
        val executionEnabledSnapshot = executionReady() && !reconciliationObserved &&
            futuresRuntimeStatus.optBoolean("ready_for_new_entry", false)

        return JSONObject()
            .put("version", BuildConfig.VERSION_NAME)
            .put("symbol", primarySymbol)
            .put("interval", interval)
            .put("testnet", true)
            .put("running", running)
            .put("futures_reconciliation_in_progress", reconciliationObserved)
            .put("last_reconciliation_attempt_at_ms", lastReconciliationAttemptAtMs)
            .put("last_reconciliation_completed_at_ms", lastReconciliationCompletedAtMs)
            .put("last_successful_reconciliation_completed_at_ms", lastSuccessfulReconciliationCompletedAtMs)
            .put("last_reconciliation_result", lastReconciliationResult)
             .put("execution_policy",williamsExecutionPolicySnapshot()).put("strategy_profile",williamsProfile)
            .put("entry_time_policy",entryTimePolicy.toJson())
            .apply { if (includeDecisionTraces) put("decision_traces",decisionTraceSnapshot(selectedSymbols = selectedTraceSymbols)) }
            .put("futures_leverage", futuresLeverageSettings.defaultLeverage)
            .put("futures_symbol_leverages", futuresLeverageSettings.resolvedJson())
            .put("futures_leverage_settings", futuresLeverageSettings.toJson())
            .put("new_entry_leverage_cap_x",MAX_CONFIGURED_FUTURES_LEVERAGE)
            .put("new_entry_leverage_compliant",futuresLeverageSettings.defaultLeverage in 1..MAX_CONFIGURED_FUTURES_LEVERAGE &&
                futuresLeverageSettings.symbolLeverages.values.all { it in 1..MAX_CONFIGURED_FUTURES_LEVERAGE })
            .put("new_entry_leverage_blocker",JSONObject.NULL)
            .put("new_entry_leverage_preflight","SIGNED_EXCHANGE_BRACKETS_AND_ISOLATED_STOP_BUFFER")
            .put("futures_margin_type", "ISOLATED")
            .put("futures_force_one_way", true)
            .put("paused", paused)
            .put("recovered", !reconcileRequired && (futuresRuntimeStatus.optString("state") in setOf("READY", "OPEN_PROTECTED", "ENTRY_PENDING")))
            .put("state", effectiveDisplayState)
            .put("execution_enabled", executionEnabledSnapshot)
            .put("position_symbol", firstPosition?.optString("symbol") ?: JSONObject.NULL)
            .put("position_direction", firstPosition?.optString("direction") ?: JSONObject.NULL)
            .put("position_qty", firstPosition?.opt("qty") ?: JSONObject.NULL)
            .put("position_entry", firstPosition?.opt("entry") ?: JSONObject.NULL)
            .put(
                "last_error",
                lastError ?: JSONObject.NULL
            )
            .put(
                "binance_configured",
                key().isNotBlank() && secret().isNotBlank()
            )
            .put(
                "price",
                dashboardPrice(
                    livePrice = livePrices[primarySymbol],
                    restPrice = restLastTickerPrice,
                    lastClosedPrice = primaryCandles.lastOrNull()?.c,
                    livePriceFresh = livePriceUpdatedAtMs[primarySymbol]?.let { updatedAt ->
                        val nowMs = System.currentTimeMillis()
                        updatedAt > 0L && nowMs >= updatedAt && nowMs - updatedAt <= 30_000L
                    } == true,
                    restTickerFresh = restLastSuccessMs > 0L &&
                        System.currentTimeMillis() >= restLastSuccessMs &&
                        System.currentTimeMillis() - restLastSuccessMs <= 30_000L
                ) ?: JSONObject.NULL
            )
            .put(
                "quote_balance",
                if (liveUsdtBalanceKnown) liveUsdtBalance else JSONObject.NULL
            )
            .put("futures_equity", if (restAccountReady) liveFuturesEquity else JSONObject.NULL)
            .put("account_funded_for_entry", accountFundedForEntry())
            .put("rest_account_error", restAccountLastError ?: JSONObject.NULL)
            .put(
                "position",
                firstPosition?.let {
                    JSONObject()
                        .put("symbol", it.optString("symbol"))
                        .put("direction", it.optString("direction"))
                        .put("qty", it.opt("qty") ?: JSONObject.NULL)
                        .put("entry", it.opt("entry") ?: JSONObject.NULL)
                        .put("stop", it.opt("stop") ?: JSONObject.NULL)
                        .put("take", JSONObject.NULL)
                        .put("risk_pct", it.opt("risk_pct") ?: JSONObject.NULL)
                        .put("exchange_confirmed", it.optBoolean("exchange_confirmed", false))
                } ?: JSONObject.NULL
            )
            .put("positions", futuresPositions)
            .put("open_positions", futuresPositions.length())
            .put("max_open_positions", maxOpenPositions)
            .put("reserved_risk_pct", futuresReservedRiskPct)
            .put("reserved_risk_status",reserveProjection.status)
            .put("reserved_risk_blocker",reserveProjection.reason ?: JSONObject.NULL)
            .put("max_total_risk_pct", maxTotalRiskPct)
            .put("max_risk_per_trade_pct", maxRiskPerTradePct)
            .put("reconcile_required", reconcileRequired)
            .put("execution_state_contract", JSONObject()
                .put("version", 1)
                .put("state", effectiveDisplayState)
                .put("execution_enabled", executionEnabledSnapshot)
                .put("reconciliation_required", reconcileRequired)
                .put("user_stream_sync_required", userStreamSyncRequired)
                .put("kill_switch_latched", killLatched))
            .put("positions_snapshot_ok", futuresPositionsSnapshotOk)
            .put("positions_snapshot_at_ms", positionObservedAtMs)
            .put("positions_snapshot_age_ms", if (positionObservedAtMs > 0L)
                (System.currentTimeMillis() - positionObservedAtMs).coerceAtLeast(0L) else JSONObject.NULL)
            .put("positions_snapshot_error", futuresPositionSnapshotError ?: JSONObject.NULL)
            .put("pnl", if (futuresPositions.length() == 0 || !futuresPositionsSnapshotOk) JSONObject.NULL else livePnl)
            .put("pnl_pct", if (futuresPositions.length() == 0 || !futuresPositionsSnapshotOk) JSONObject.NULL else livePnlPct)
            .put(
                "take_profit_price",
                if (campaignEngineEnabled) JSONObject.NULL
                else JSONObject.NULL
            )
            .put("stop_loss_price", firstPosition?.opt("stop") ?: JSONObject.NULL)
            .put("stop_loss_pct", if (firstPosition == null || firstPosition.optString("stop").toDoubleOrNull()?.let { it > 0.0 } != true) JSONObject.NULL else kotlin.math.abs((firstPosition.optString("entry").toDoubleOrNull() ?: 0.0) - (firstPosition.optString("stop").toDoubleOrNull() ?: 0.0)) / (firstPosition.optString("entry").toDoubleOrNull() ?: 1.0))
            .put("take_profit_pct", if (campaignEngineEnabled) 0.0 else 0.04)
            .put("risk_per_trade_pct", maxRiskPerTradePct)
            .put("max_daily_loss_pct", futuresDailyLossLimitPct)
            .put("force_testnet_mode", forceTestnetMode)
            .put("daily_risk_baseline_source", dailyRiskBaselineSource(fast = fast))
            .put("trades_today", futuresTradesToday)
            .put("daily_pnl_usdt", futuresDailyPnl)
            .put("daily_loss_pct", futuresDailyLossPct)
            .put("daily_capital_flow_usdt", futuresDailyCapitalFlow)
            .put("daily_entry_halt",dailyEntryHalt().let { halt->
                JSONObject().put("available",halt.available).put("allow_new_entries",halt.allowNewEntries)
                    .put("until_ms",halt.untilMs?:JSONObject.NULL).put("reason",halt.reason?:JSONObject.NULL)
                    .put("reset_policy","UTC_00_00_ENTRY_ONLY; OPERATOR_PAUSE_AND_KILL_UNCHANGED")
            })
            .put("consecutive_losses", futuresLossStreakGuard().consecutiveLosses)
            .put("consecutive_losses_available", futuresLossStreakGuard().available)
            .put("consecutive_loss_blocker", futuresLossStreakGuard().reason ?: JSONObject.NULL)
            .put("consecutive_loss_cooldown_until_ms", futuresLossStreakGuard().cooldownUntilMs ?: JSONObject.NULL)
            .put("consecutive_loss_utc_day_start_ms",
                if(futuresMarketData.clockSnapshot().optBoolean("fresh",false))
                    futuresUtcDayStartMs(futuresMarketData.cachedExchangeNowMs())
                else JSONObject.NULL)
            .put("consecutive_loss_reset_policy","UTC_00_00_AUTOMATIC_IF_EXCHANGE_CLOCK_VERIFIED")
            .put("trading_mode", when {
                killLatched -> "KILL_SWITCH_LATCHED"
                reconcileRequired -> "RECONCILE_REQUIRED"
                paused -> "PAUSED"
                running -> "ACTIVE"
                else -> "STOPPED"
            })
            .put("server_time", System.currentTimeMillis())
            .put("market_ws_connected", marketSocketConnected)
            .put("public_ws_connected", publicSocketConnected)
            .put("public_stream_last_event_ms", publicSocketLastEventMs)
            .put("user_ws_connected", userStreamConnected)
            .put("user_stream_sync_required", userStreamSyncRequired)
            .put("user_stream_connection_generation", userStreamConnectionGeneration)
            .put("user_stream_last_event_ms", lastUserEventMs)
            .put("user_stream_last_successful_sync_ms", lastUserStreamSyncAtMs)
            .put("user_stream_last_error", userStreamLastError ?: JSONObject.NULL)
            .put("user_stream_reconcile_running", futuresStreamReconcileRunning)
            .put("user_stream_reconcile_started_at_ms", userStreamReconcileStartedAtMs)
            .put("user_stream_reconcile_finished_at_ms", userStreamReconcileFinishedAtMs)
            .put("user_stream_reconcile_duration_ms", if (userStreamReconcileStartedAtMs > 0L) ((if (futuresStreamReconcileRunning) System.currentTimeMillis() else userStreamReconcileFinishedAtMs) - userStreamReconcileStartedAtMs).coerceAtLeast(0L) else JSONObject.NULL)
            .put("user_stream_reconcile_failure", userStreamReconcileFailure ?: JSONObject.NULL)
            // Status(fast=true) is what the downloadable diagnostics ZIP uses.
            // The separate runtime-health JSON already contained these keys,
            // so failing to mirror them here made the incident phase UNKNOWN.
            .put("user_stream_reconcile_phase", userStreamReconcilePhase)
            .put("user_stream_reconcile_diagnostic_state", privateStreamReconcileDiagnosticState(
                userStreamConnected,userStreamSyncRequired,futuresStreamReconcileRunning,
                userStreamReconcileStartedAtMs,lastUserStreamSyncAtMs,System.currentTimeMillis()))
            .put("user_stream_signed_account_snapshot_at_ms",lastRestReconcileMs)
            .put("user_stream_reconcile_pending_events",futuresStreamReconcilePending)
            .put("signed_stop_display_unverified",signedStopDisplayUnverified)
            .put("history_ready", historyReady)
            .put("h1_scanner_history_ready",readOnlyH1Ready)
            .put("h1_ready_symbol_count",h1HistoryReadyCount)
            .put("optional_context_history_ready",optionalContextHistoryReady)
            .put("history_state", historyState)
            .put("history_last_error", historyLastError ?: JSONObject.NULL)
            .put("adaptive_wave_finer_history_last_error",
                adaptiveWaveFetchLastError ?: JSONObject.NULL)
            .put("historical_wave_replay",runCatching {
                historyStore.waveReplayStatus().put("worker_state",deviceWaveReplayState)
                    .put("worker_last_error",deviceWaveReplayLastError?:JSONObject.NULL)
            }.getOrElse { JSONObject().put("worker_state","STATUS_UNAVAILABLE")
                .put("can_place_orders",false).put("can_close_positions",false) })
            .put("foreground_history_catchup",JSONObject()
                .put("read_only",true).put("can_authorize_orders",false)
                .put("running",foregroundHistoryCatchupActive)
                .put("started_at_ms",foregroundHistoryCatchupStartedAtMs)
                .put("completed_symbols",foregroundHistoryCatchupPairs)
                .put("total_symbols",coreSymbols.size)
                .put("last_error",foregroundHistoryCatchupError ?: JSONObject.NULL))
            .put("persistent_history_sync_active", deepHistoryBackfillRunning)
            .put("persistent_history_frames", JSONArray(durableBackfillFrames))
            .put("persistent_history_complete_pairs", deepHistoryPairsComplete)
            .put("persistent_history_total_pairs", durableBackfillFrames.size * coreSymbols.size)
            .put("persistent_history_storage_low", deepHistoryStorageLow)
            .put("persistent_history_last_error", deepHistoryLastError ?: JSONObject.NULL)
            .put("fsm_state", stateMachine.state.name)
            .put("kill_switch_latched", killLatched)
            .put("live_prices", JSONObject().apply {
                livePrices.forEach { (symbol, price) -> put(symbol, price) }
            })
            .put("rate_limits", rateGuard.snapshot())
            .put("history", historyStore.status(coreSymbols, analysisFrames))
            .put("scanner_scanning", scanning)
            .put("scanner_state", scannerState)
            .put("scanner_error", scannerError ?: JSONObject.NULL)
            .put("scanner_symbol_errors", lastScannerSymbolErrors)
            .put("scanner_market_metadata_warning",scannerMarketMetadataWarning ?: JSONObject.NULL)
            .put("scanner_run_id", scanRunId)
            .put("scanner_symbols", lastSymbolsScanned)
            .put("scanner_progress_symbols", scanProgressSymbols)
            .put("scanner_last_scan_at", lastScanAt)
            .put("scanner_started_at", scanStartedAt)
            .put("scanner_last_progress_at", scanLastProgressAt)
            .put("scanner_duration_ms", lastScanDurationMs)
            .put("rest_market_ready", restMarketReady)
            .put("rest_account_ready", restAccountReady)
            .put("account_snapshot_at_ms", futuresAccountSnapshotUpdatedAtMs)
            .put("account_snapshot_age_ms", if (futuresAccountSnapshotUpdatedAtMs > 0L)
                (System.currentTimeMillis() - futuresAccountSnapshotUpdatedAtMs).coerceAtLeast(0L) else JSONObject.NULL)
            .put("account_snapshot_refresh_running", futuresAccountSnapshotRefreshRunning)
            .put("account_snapshot_refresh_error", futuresAccountSnapshotRefreshError ?: JSONObject.NULL)
            .put("rest_last_success_ms", restLastSuccessMs)
            .put("rest_last_latency_ms", restLastLatencyMs)
            .put("rest_last_error", restLastError ?: JSONObject.NULL)
            .put("rest_ticker_price", if (restLastTickerPrice > 0.0) restLastTickerPrice else JSONObject.NULL)
            .put("exchange", "BINANCE_USDM_FUTURES_TESTNET")
            .put("execution_mode", "AUTONOMOUS_ANDROID")
            .put("decision_timeframe", "1h")
            .put("max_daily_loss_pct", futuresDailyLossLimitPct)
            .put("futures_runtime", futuresRuntimeStatus)
            .put("futures_reconciliation_in_progress", reconciliationObserved)
            .put("futures_reconciliation_last_result", lastReconciliationResult)
            .put("futures_reconciliation_last_completed_at_ms", lastReconciliationCompletedAtMs)
            .put("android_runtime", AndroidRuntimeHealth.snapshot(context))
            .put("exchange_clock", futuresMarketData.clockSnapshot())
            .put("quote_observations", JSONArray().apply {
                coreSymbols.forEach { symbol -> put(JSONObject().put("symbol", symbol)
                    .put("price", livePrices[symbol] ?: JSONObject.NULL)
                    .put("at_ms", livePriceUpdatedAtMs[symbol] ?: 0L)) }
            })
            .put("futures_positions", futuresPositions)
    }

    fun historyStatus(): JSONObject =
        historyStore.status(coreSymbols, analysisFrames)

    fun indicators(requestedSymbol: String? = null, requestedInterval: String? = null): JSONObject {
        val symbol = requestedSymbol?.uppercase(Locale.US) ?: primarySymbol
        val frame = requestedInterval ?: interval
        // Never reuse a RAM indicator with a stale OHLCV revision after a
        // process restart, WS correction or historical catch-up.
        return cachedClosedIndicatorSnapshot(
            fetchCandles(symbol, frame, 150), symbol, frame
        )
    }

    /**
     * One visible full-chart envelope may remain in RAM while the same closed
     * candle is current. The authoritative full history + small indicator
     * results stay durable in SQLite. Bound the 6000-JSONObject in-memory
     * chart cache to ONE pair/frame to avoid recurrence of Android OOM.
     */
    private data class ClosedChartDisplayCache(
        val symbol:String,val frame:String,val bars:Int,val lastOpenMs:Long,
        val sourceRevision:Long,val candleRows:JSONArray,val indicators:JSONObject,
        val lastClosedAtMs:Long
    )
    @Volatile private var displayedClosedChartCache:ClosedChartDisplayCache? = null

    private fun liveChartEnvelope(
        symbol:String,frame:String,candles:JSONArray,indicators:JSONObject,
        lastOpenMs:Long,exchangeNowMs:Long
    ):JSONObject = marketQuote(symbol).put("interval",frame)
        .put("indicator_snapshot",indicators).put("candles",candles)
        .put("h1_market_analysis_independent_of_entry_gate",true)
        .put("candles_fresh",futuresMarketData.isLastClosedCandleCurrent(
            lastOpenMs,frame,exchangeNowMs))
        .put("last_closed_bar_open_ms",if(lastOpenMs>0L) lastOpenMs else JSONObject.NULL)
        .put("scanner_state",scannerState)
        .put("execution_allowed",executionReady())

    fun klines(
        requestedSymbol: String? = null,
        requestedInterval: String? = null,
        requestedEndTime: Long? = null,
        requestedBars: Int = 120
    ): JSONObject {
        val symbol = if (requestedSymbol == null) primarySymbol else requestedSymbol.trim().uppercase(Locale.US)
        require(symbol in coreSymbols) { "Chart symbol is outside the approved Futures universe: $symbol" }
        val selectedInterval = if (requestedInterval == null) interval else requestedInterval.trim()
        require(selectedInterval in APPROVED_FUTURES_KLINE_INTERVALS) {
            "Unsupported Futures chart interval: $selectedInterval"
        }
        // Never return plausible H1 candles mislabeled as another symbol/interval after an invalid request or REST error.
        val bars = requestedBars.coerceIn(120, 6000)
        val historical = requestedEndTime != null
        // A persisted closed bar can be displayed offline. No new trade or
        // candle-close claim is authorized from the unverified phone clock.
        var chartExchangeNowMs = if(futuresMarketData.clockSnapshot().optBoolean("fresh",false))
            futuresMarketData.cachedExchangeNowMs() else 0L
        val cached = displayedClosedChartCache
        if(!historical && chartExchangeNowMs>0L && bars>150 && cached!=null &&
            cached.symbol==symbol && cached.frame==selectedInterval &&
            cached.bars==bars &&
            cached.sourceRevision==historyStore.indicatorCacheRevision(symbol,selectedInterval) &&
            cached.lastOpenMs==historyStore.newest(symbol,selectedInterval) &&
            futuresMarketData.isLastClosedCandleCurrent(
                cached.lastOpenMs,selectedInterval,chartExchangeNowMs)) {
            // Only the CURRENT price changes: no SQLite 6000-row load, no
            // AO/AC/Alligator/fractal recomputation, no JSON rebuild.
            return liveChartEnvelope(symbol,selectedInterval,cached.candleRows,
                cached.indicators,cached.lastOpenMs,chartExchangeNowMs)
                .put("continuity_verified",true).put("source_revision",cached.sourceRevision)
        }
        var chartInput=historyStore.loadRecentSnapshot(symbol,selectedInterval,
            maxOf(150,bars).coerceAtMost(6000),requestedEndTime)
        if(!historical && (chartInput.candles.isEmpty() ||
            chartExchangeNowMs>0L && (chartInput.candles.size<150 ||
                !chartInput.continuous || !futuresMarketData.isLastClosedCandleCurrent(
                    chartInput.candles.last().openTime,selectedInterval,chartExchangeNowMs)))) {
            // A failed public request must not erase the last saved graph.
            runCatching { fetchCandles(symbol, selectedInterval, 150) }
                .onFailure { lastError="chart catch-up: "+it.javaClass.simpleName }
            chartInput=historyStore.loadRecentSnapshot(symbol,selectedInterval,
                maxOf(150,bars).coerceAtMost(6000),requestedEndTime)
            chartExchangeNowMs=if(futuresMarketData.clockSnapshot().optBoolean("fresh",false))
                futuresMarketData.cachedExchangeNowMs() else 0L
        }
        val chartInputRevision=chartInput.revision
        val stored=chartInput.candles.filter {
            chartExchangeNowMs<=0L || futuresMarketData.isKlineOpenTimeClosed(
                it.openTime,selectedInterval,chartExchangeNowMs)
        }.map { CandleN(it.openTime,it.open,it.high,it.low,it.close,it.volume) }
        val sourceCandles=stored
        val chartContinuous=chartInput.continuous &&
            cachedFixedFrameKlinesValid(sourceCandles,selectedInterval)

        val output = JSONArray()
        val prices = sourceCandles.map { it.c }
        val medianBars=sourceCandles.map { ClosedMedianBar(it.t,(it.h+it.l)/2.0,it.h,it.l) }
        val math=if(historical) IncrementalWilliamsMath() else liveChartMath
        // A new tail candle is append-only; a correction or historical insert
        // increments seedRevision and forces a fresh, consistent indicator seed.
        val mathKey="$symbol:$selectedInterval:seed="+chartInput.seedRevision
        // Capture the seed and the points under one monitor; concurrent chart
        // requests must not label a result with another request's seed.
        val (mathPoints, chartSeedOpenMs)=if(chartContinuous) synchronized(math) {
            // Only the live chart's own recursive state is restored; neither
            // historical replay nor TC2 admission consumes this display checkpoint.
            val durableView=!historical && sourceCandles.size==chartInput.candles.size &&
                sourceCandles.isNotEmpty()
            if(durableView && !math.isForKey(mathKey)) {
                runCatching {
                    historyStore.loadRecursiveChartCheckpoint(symbol,selectedInterval,
                        chartInput.seedRevision,chartInput.revision,sourceCandles.last().t)
                        ?.let { math.restore(mathKey,it) }
                }
            }
            val before=math.appendedPoints
            val points=math.update(mathKey,medianBars)
            if(durableView && math.appendedPoints!=before) runCatching {
                math.checkpoint()?.let { historyStore.saveRecursiveChartCheckpoint(chartInput,it) }
            }
            points to (math.seedOpenMs ?: medianBars.firstOrNull()?.openMs ?: 0L)
        } else List(sourceCandles.size) {
            WilliamsMathPoint(Double.NaN,Double.NaN,null,null,null)
        } to 0L
        // The chart fetches a moving quote frequently, but Williams indicators use only
        // confirmed closed candles. Cache the expensive wave/indicator explanation by
        // latest closed-bar timestamp so one-second quote refreshes do not recompute it.
        val latestClosedCandleTime = sourceCandles.lastOrNull()?.t ?: 0L
        // This chart-only memo is process-local and includes the recursive seed.
        // The separate durable summary cache retains its own window semantics.
        // Historical chart requests use a new accumulator and cannot rewind live math.
        val indicatorSnapshot = if(chartContinuous) memoizedChartIndicatorSnapshot(
            sourceCandles,symbol,selectedInterval,mathPoints,chartInput.revision,
            chartInput.seedRevision,chartSeedOpenMs
        ) else JSONObject().put("symbol",symbol).put("interval",selectedInterval)
            .put("ready",false).put("reason","HISTORY_CONTINUITY_UNVERIFIED")
        // Never publish a display-seeded snapshot to the shared strategy summary map.

        if (prices.isNotEmpty()) {
            // Alligator and AO/AC share the exact same closed series state.
            val start = max(0, sourceCandles.size - bars)
            val observedSignals = if (historical || selectedInterval != "1h") emptyList() else
                CockpitDiagnostics.rows(CockpitDiagnostics.rows(candidates).firstOrNull { it.optString("symbol") == symbol }?.optJSONArray("campaign_signals"))

            for (i in start until sourceCandles.size) {
                val c = sourceCandles[i]
                val range = (c.h - c.l).coerceAtLeast(0.0)
                val volumeProxy = range / c.v.coerceAtLeast(1e-12)
                output.put(
                    JSONObject()
                        .put("time", c.t)
                        .put("open", c.o)
                        .put("high", c.h)
                        .put("low", c.l)
                        .put("close", c.c)
                        .put("jaw", mathPoints[i].jaw ?: JSONObject.NULL)
                        .put("teeth", mathPoints[i].teeth ?: JSONObject.NULL)
                        .put("lips", mathPoints[i].lips ?: JSONObject.NULL)
                        // AO/AC are nullable during warm-up. Never let NaN/Infinity
                        // abort the entire chart response for a valid symbol/timeframe.
                        .put("ao", mathPoints[i].ao.takeIf { it.isFinite() } ?: JSONObject.NULL)
                        .put("ac", mathPoints[i].ac.takeIf { it.isFinite() } ?: JSONObject.NULL)
                        .put("mfi_proxy", volumeProxy.takeIf { it.isFinite() } ?: JSONObject.NULL)
                        .put("signal_source", "DIAGNOSTIC_ONLY_H1_CAMPAIGN_AUTHORITY")
                        .put("signal_types", JSONArray(observedSignals.filter { it.optLong("signal_bar_time_ms") == c.t }.map { it.optString("type") }))
                        // Source list matches signal_types by INDEX. A generic
                        // bullish Course hypothesis must never be drawn as an
                        // executable TC2 WM entry on the phone.
                        .put("signal_profiles", JSONArray(observedSignals.filter { it.optLong("signal_bar_time_ms") == c.t }.map { it.optString("strategy_profile") }))
                        .put("fractal_up", chartContinuous && isUpFractal(sourceCandles, i))
                        .put("fractal_down", chartContinuous && isDownFractal(sourceCandles, i))
                )
            }
        }

        if (historical) return JSONObject().put("symbol", symbol).put("interval", selectedInterval)
            .put("candles", output).put("indicator_snapshot", indicatorSnapshot)
            .put("historical", true).put("until_ms", requestedEndTime)
            .put("live_price", JSONObject.NULL).put("live_price_source", "HISTORICAL")
            .put("live_price_at_ms", 0L)

        // Memoize only a CURRENT fully closed chart. A stale/offline chart
        // cannot masquerade as live and is not an execution input.
        if(bars>150 && chartExchangeNowMs>0L && chartContinuous && sourceCandles.isNotEmpty() &&
            chartInputRevision==historyStore.indicatorCacheRevision(symbol,selectedInterval) &&
            cachedFixedFrameKlinesValid(sourceCandles,selectedInterval) &&
            futuresMarketData.isLastClosedCandleCurrent(
                latestClosedCandleTime,selectedInterval,chartExchangeNowMs)) {
            displayedClosedChartCache=ClosedChartDisplayCache(
                symbol,selectedInterval,bars,latestClosedCandleTime,
                chartInputRevision,
                output,indicatorSnapshot,System.currentTimeMillis())
        }
        val current=chartExchangeNowMs>0L && chartContinuous &&
            chartInputRevision==historyStore.indicatorCacheRevision(symbol,selectedInterval) &&
            futuresMarketData.isLastClosedCandleCurrent(
                latestClosedCandleTime,selectedInterval,chartExchangeNowMs)
        if(!current) return JSONObject().put("symbol",symbol).put("interval",selectedInterval)
            .put("candles",output).put("indicator_snapshot",indicatorSnapshot)
            .put("candles_fresh",false).put("continuity_verified",chartContinuous)
            .put("source_revision",chartInputRevision)
            .put("last_closed_bar_open_ms",latestClosedCandleTime)
            .put("live_price",JSONObject.NULL).put("live_price_source","UNAVAILABLE")
            .put("live_price_at_ms",0L).put("execution_allowed",false)
        return liveChartEnvelope(symbol,selectedInterval,output,indicatorSnapshot,
            latestClosedCandleTime,chartExchangeNowMs)
            .put("continuity_verified",true).put("source_revision",chartInputRevision)
    }

    fun marketQuote(requestedSymbol: String?): JSONObject {
        val symbol = requestedSymbol?.trim()?.uppercase(Locale.US) ?: primarySymbol
        require(symbol in coreSymbols) { "Quote symbol is outside the approved Futures universe" }
        val nowMs = System.currentTimeMillis()
        val lastTradeAt = lastTradeUpdatedAtMs[symbol] ?: 0L
        val lastTradeQuote = lastTradePrices[symbol]?.takeIf {
            it.isFinite() && it > 0.0 && lastTradeAt > 0L && nowMs >= lastTradeAt &&
                nowMs - lastTradeAt <= 5_000L
        }
        val lastWsAt = livePriceUpdatedAtMs[symbol] ?: 0L
        val bookTickerQuote = livePrices[symbol]?.takeIf {
            it.isFinite() && it > 0.0 && lastWsAt > 0L && nowMs >= lastWsAt &&
                nowMs - lastWsAt <= 5_000L
        }
        var liveQuote: Double? = lastTradeQuote ?: bookTickerQuote
        var liveQuoteAtMs = when {
            lastTradeQuote != null -> lastTradeAt
            bookTickerQuote != null -> lastWsAt
            else -> 0L
        }
        var liveQuoteSource = when {
            lastTradeQuote != null -> "LAST_TRADE_WS"
            bookTickerQuote != null -> "BOOK_TICKER_WS"
            else -> "UNAVAILABLE"
        }
        if (liveQuote == null) {
            val cachedRest = chartRestQuoteCache[symbol]?.takeIf {
                it.first.isFinite() && it.first > 0.0 && nowMs >= it.second && nowMs - it.second <= 2_000L
            }
            val restQuote = cachedRest ?: runCatching {
                futuresMarketData.price(symbol).takeIf { it.isFinite() && it > 0.0 }?.let { it to nowMs }
            }.getOrNull()
            if (restQuote != null) {
                chartRestQuoteCache[symbol] = restQuote
                liveQuote = restQuote.first
                liveQuoteAtMs = restQuote.second
                liveQuoteSource = "REST_FALLBACK"
            }
        }
        return JSONObject()
            .put("symbol", symbol)
            .put("live_price", liveQuote ?: JSONObject.NULL)
            .put("live_price_at_ms", liveQuoteAtMs)
            .put("live_price_source", liveQuoteSource)
    }

    fun marketTickers(): JSONObject {
        val rows = futuresMarketData.tickerPrices()
        val priceMap = HashMap<String, Double>()
        for (i in 0 until rows.length()) {
            val item = rows.optJSONObject(i) ?: continue
            val symbol = item.optString("symbol").uppercase(Locale.US)
            if (symbol !in coreSymbols) continue
            val price = item.optString("price").toDoubleOrNull() ?: continue
            if (price > 0.0) priceMap[symbol] = price
        }
        val pairs = JSONArray()
        for (symbol in coreSymbols) {
            pairs.put(JSONObject().put("symbol", symbol)
                .put("price", livePrices[symbol] ?: priceMap[symbol] ?: JSONObject.NULL))
        }
        return JSONObject().put("exchange", "BINANCE_USDM_FUTURES_TESTNET")
            .put("symbols", JSONArray(coreSymbols)).put("pairs", pairs)
    }

    fun portfolio(): JSONObject {
        val configured = key().isNotBlank() && secret().isNotBlank()
        if (!configured) {
            return JSONObject().put("configured", false)
                .put("exchange", "BINANCE_USDM_FUTURES_TESTNET")
                .put("positions", JSONArray()).put("assets", JSONArray())
        }
        val account = futuresCampaignCoordinator.accountSnapshot()
        check(updateCachedFuturesAccount(account)) {
            "Futures account returned invalid balance/equity values"
        }
        // Use the same validated normalized snapshot as risk/entry sizing. Reading
        // only root-level fields here silently displayed zero for valid Demo payloads
        // that expose USDT values under assets[] instead of the summary fields.
        val accountValues = parseFuturesAccountSnapshot(account)
            ?: throw IllegalStateException("Futures account snapshot changed during validation")
        val wallet = accountValues.walletUsdt
        val equity = accountValues.equityUsdt
        val available = accountValues.availableUsdt
        val positions = futuresPositionSnapshot()
        var notional = 0.0
        var posPnl = 0.0
        for (i in 0 until positions.length()) {
            val p = positions.optJSONObject(i) ?: continue
            notional += p.optDouble("qty", 0.0) * p.optDouble("mark_price", 0.0)
            posPnl += p.optDouble("unrealized_pnl_usdt", 0.0)
        }
        val assets = JSONArray().put(
            JSONObject().put("asset", "USDT").put("free", available)
                .put("total", wallet).put("value_usdt", wallet)
                .put("allocation_pct", if (equity > 0.0) wallet / equity * 100.0 else 0.0)
        )
        return JSONObject().put("configured", true)
            .put("exchange", "BINANCE_USDM_FUTURES_TESTNET")
            .put("account_type", "USD_M_FUTURES")
            .put("total_equity_usdt", equity).put("free_equity_usdt", available)
            .put("locked_equity_usdt", (wallet - available).coerceAtLeast(0.0))
            .put("wallet_balance_usdt", wallet)
            .put("unrealized_pnl_usdt", accountValues.unrealizedPnlUsdt ?: JSONObject.NULL)
            .put("position_notional_usdt", notional).put("positions_unrealized_pnl_usdt", posPnl)
            .put("assets", assets).put("positions", positions)
    }

    fun trades(): JSONArray = futuresVisibleTradeHistory(TradeJournal.trades(prefs),
        futuresCampaignCoordinator.operatorSupervisionsSnapshot(),futuresCampaignCoordinator.intentsSnapshot())

    fun tradeStats(): JSONObject = TradeJournal.stats(prefs)

    fun logs(): JSONArray =
        JSONArray().put(
            JSONObject()
                .put("created_at", System.currentTimeMillis())
                .put("level", "INFO")
                .put(
                    "message",
                    if (reconcileRequired) {
                        "Recovery required; trading is blocked"
                    } else if (scanning) {
                        "USD-M Futures scanner is running locally on Android"
                    } else {
                        "USD-M Futures runtime idle or waiting for H1 history/reconciliation"
                    }
                )
        )

    private fun diagnosticSelfTests(
        statusSnapshot: JSONObject,
        coordinatorSnapshot: JSONObject
    ): JSONArray {
        val tests = JSONArray()
        fun test(name: String, domain: String, ok: Boolean, failureSeverity: String, detail: String) {
            tests.put(
                JSONObject()
                    .put("name", name)
                    .put("domain", domain)
                    .put("ok", ok)
                    .put("severity", if (ok) "PASS" else failureSeverity)
                    .put("detail", detail)
            )
        }
        test("version_consistency", "runtime", BuildConfig.VERSION_NAME.isNotBlank(), "FAIL", "app_version=" + BuildConfig.VERSION_NAME)
        test("futures_execution_adapter", "binance", futuresExecutionAdapterReady, "FAIL", "Native USD-M Futures adapter and local coordinator wired; readiness still depends on live exchange reconciliation")
        test("local_runtime_dispatch", "runtime", true, "FAIL", "Cockpit commands dispatch in-process; no remote backend or unauthenticated loopback listener")
        test("execution_gate", "execution", executionReady(), "WARNING", "execution_ready=" + executionReady() + "; blockers=" + executionBlockers().joinToString(",") + "; an intentional entry block is not proof of component failure")
        // Only two scalar keys are inspected below. Calling settings()
        // generated a full per-symbol decisionTraceSnapshot (megabytes)
        // just to read max_trades_per_day, then immediately discarded it.
        // Keep the normal Settings API unchanged for normal UI callers;
        // diagnostics must use the bounded settings view.
        val displayedSettings = diagnosticSettings()
        val maxTradesSettingIsHonest = displayedSettings.isNull("max_trades_per_day") &&
            displayedSettings.optString("max_trades_per_day_policy").startsWith("NO_FIXED_COUNT_CAP")
        test(
            "execution_config_audit", "configuration", maxTradesSettingIsHonest, "FAIL",
            "max_trades_per_day=" + displayedSettings.opt("max_trades_per_day") +
                "; policy=" + displayedSettings.optString("max_trades_per_day_policy") +
                "; a display-only zero must not masquerade as an execution limit"
        )
        val coordinatorState = coordinatorSnapshot.optString("state", "UNKNOWN")
        val coordinatorReady = coordinatorSnapshot.optBoolean("ready_for_new_entry", false)
        val coordinatorBlocker = coordinatorSnapshot.optString("blocker", "")
        val runtimeState = statusSnapshot.optJSONObject("execution_state_contract")
            ?.optString("state", statusSnapshot.optString("state", "UNKNOWN")) ?: "UNKNOWN"
        val dailyBaselineSource = statusSnapshot.optString("daily_risk_baseline_source", "UNKNOWN")
        val reconciliationRunning = statusSnapshot.optBoolean("futures_reconciliation_in_progress", false) ||
            statusSnapshot.optBoolean("user_stream_reconcile_running", false)
        val consistencyFindings = diagnosticConsistencyFindings(
            coordinatorState, coordinatorReady, coordinatorBlocker, runtimeState,
            statusSnapshot.optBoolean("reconcile_required", false),
            statusSnapshot.optBoolean("execution_enabled", false),
            dailyBaselineSource, reconciliationRunning,
            exchangeClockFresh = statusSnapshot.optJSONObject("exchange_clock")?.optBoolean("fresh") == true
        )
        test(
            "diagnostic_consistency", "diagnostics", consistencyFindings.isEmpty(),
            "FAIL", if (consistencyFindings.isEmpty()) "Runtime/coordinator readiness claims are consistent"
            else consistencyFindings.joinToString(" | ")
        )
        val exchangeClockFresh = statusSnapshot.optJSONObject("exchange_clock")?.optBoolean("fresh") == true
        val baselineKnown = exchangeClockFresh && dailyBaselineSource.isNotBlank() &&
            !dailyBaselineSource.equals("UNKNOWN", ignoreCase = true) &&
            !dailyBaselineSource.equals("null", ignoreCase = true)
        val baselineValue = if (!baselineKnown) null else runCatching {
            val now = futuresMarketData.cachedExchangeNowMs()
            val utc = Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC"))
            utc.timeInMillis = now
            utc.set(Calendar.HOUR_OF_DAY, 0)
            utc.set(Calendar.MINUTE, 0)
            utc.set(Calendar.SECOND, 0)
            utc.set(Calendar.MILLISECOND, 0)
            executionStore.readState("futures_day_start_equity_" + utc.timeInMillis)?.toDoubleOrNull()
        }.getOrNull()
        val baselineValueValid = baselineValue != null && baselineValue.isFinite() && baselineValue > 0.0
        val baselineExecutionContradiction = (!baselineKnown || !baselineValueValid) &&
            statusSnapshot.optBoolean("execution_enabled", false)
        test(
            "daily_risk_baseline", "risk", baselineKnown && baselineValueValid,
            "FAIL",
            "exchange_clock_fresh=" + exchangeClockFresh +
                "; source=" + dailyBaselineSource +
                "; baseline_value_valid=" + baselineValueValid +
                "; execution_enabled=" + statusSnapshot.optBoolean("execution_enabled", false) +
                "; unknown source or missing/invalid UTC-day baseline is a BLOCKING failure"
        )
        val autoRunRequested = prefs.getBoolean("auto_run", false)
        val workerAlive = worker?.isAlive == true
        val runtimeSeverity = runtimeLifecycleSeverity(autoRunRequested, running, workerAlive)
        test(
            "runtime_lifecycle", "runtime", runtimeSeverity == "PASS", runtimeSeverity,
            "running=" + running + "; worker_alive=" + workerAlive +
                "; auto_run_requested=" + autoRunRequested + "; kill_latched=" + killLatched
        )
        val historySeverity = historyLifecycleSeverity(
            autoRunRequested = autoRunRequested,
            running = running,
            historyReady = historyReady,
            warmupRunning = historyWarmupRunning,
            activeTasks = activeHistoryTasks.size
        )
        test(
            "history_lifecycle", "database", historySeverity == "PASS", historySeverity,
            "state=" + historyState + "; ready=" + historyReady +
                "; warmup_running=" + historyWarmupRunning +
                "; active_tasks=" + activeHistoryTasks.size
        )
        val secureKeysPresent = key().isNotBlank() && secret().isNotBlank()
        val androidStartupError = RuntimeServiceState.lastError
        val rebootSeverity = when {
            !androidStartupError.isNullOrBlank() -> "FAIL"
            autoRunRequested && !secureKeysPresent -> "FAIL"
            autoRunRequested && (!running || !workerAlive) -> "FAIL"
            !autoRunRequested -> "NOT_VERIFIED"
            else -> "PASS"
        }
        test("reboot_credentials_and_engine", "runtime", rebootSeverity == "PASS", rebootSeverity,
            "app_id=" + context.packageName +
                "; version=" + BuildConfig.VERSION_NAME +
                "; auto_run_opt_in=" + autoRunRequested +
                "; encrypted_credentials_present=" + secureKeysPresent +
                "; engine_running=" + running + "; worker_alive=" + workerAlive +
                "; service_startup_error=" + (androidStartupError ?: "none") +
                "; NO raw Binance API credentials are exported")
        test("credentials_state", "binance", secureKeysPresent, "WARN",
            if (secureKeysPresent) "Binance credentials stored in encrypted app-private storage"
            else "Binance credentials unavailable in this Android package; changing debug/release variant or reinstalling does not migrate keys")
        test("rest_market_data", "binance", restMarketReady, "FAIL", if (restMarketReady) "Ticker REST OK; price=" + restLastTickerPrice + "; latency_ms=" + restLastLatencyMs else "REST market failed: " + (restLastError ?: "pending"))
        val signedReconcileNowMs = System.currentTimeMillis()
        val signedReconcileFresh = signedFuturesReconciliationFresh(lastRestReconcileMs, signedReconcileNowMs)
        test("signed_futures_reconciliation_freshness", "execution", signedReconcileFresh, "WARNING",
            "last_successful_at_ms=$lastRestReconcileMs; max_age_ms=90000; " +
                "age_ms=" + (if (lastRestReconcileMs > 0L && signedReconcileNowMs >= lastRestReconcileMs)
                    (signedReconcileNowMs-lastRestReconcileMs).toString() else "UNKNOWN") +
                "; stale evidence blocks new entries but does not block protective reconciliation")
        test("rest_account", "binance", restAccountReady, "WARN", if (restAccountReady) "Signed account OK; USDT available=" + liveUsdtBalance + "; equity=" + liveFuturesEquity else "Account REST failed: " + (restAccountLastError ?: "pending"))
        test("market_websocket", "websocket", marketSocketConnected, "WARN", if (marketSocketConnected) "Market kline/aggTrade stream connected" else "Market stream disconnected")
        test("public_websocket", "websocket", publicSocketConnected && publicWebSocketFresh(), "WARN", if (publicSocketConnected && publicWebSocketFresh()) "Public depth/bookTicker stream connected and fresh" else "Public stream disconnected or stale")
        test("user_websocket", "websocket", userStreamConnected && !userStreamSyncRequired, "WARN", if (userStreamConnected && !userStreamSyncRequired) "Private stream connected and REST-reconciled" else "User stream degraded; connected=" + userStreamConnected + "; sync_required=" + userStreamSyncRequired + "; reconcile_running=" + futuresStreamReconcileRunning + "; last_error=" + (userStreamLastError ?: "none"))
        val userNowMs = System.currentTimeMillis()
        val userSyncAgeMs = if (lastUserStreamSyncAtMs > 0L && userNowMs >= lastUserStreamSyncAtMs)
            userNowMs - lastUserStreamSyncAtMs else Long.MAX_VALUE
        val userStreamFresh = userStreamSyncIsFresh(
            connected = userStreamConnected,
            syncRequired = userStreamSyncRequired,
            lastSuccessfulSyncMs = lastUserStreamSyncAtMs,
            nowMs = userNowMs
        )
        val userSyncFailureSeverity = privateUserStreamSyncFailureSeverity(
            connected = userStreamConnected,
            syncRequired = userStreamSyncRequired,
            reconciliationRunning = futuresStreamReconcileRunning,
            reconciliationStartedAtMs = userStreamReconcileStartedAtMs,
            nowMs = userNowMs,
            lastFailure = userStreamReconcileFailure
        )
        test(
            "user_stream_freshness", "websocket", userStreamFresh, userSyncFailureSeverity,
            "connected=" + userStreamConnected +
                "; diagnostic_failure_severity=" + (if(userStreamFresh) "PASS" else userSyncFailureSeverity) +
                "; new_entries_must_remain_blocked_until_current_socket_has_signed_REST_sync=true;" +
                "; sync_required=" + userStreamSyncRequired +
                "; last_successful_rest_sync_ms=" + lastUserStreamSyncAtMs +
                "; sync_age_ms=" + (if (userSyncAgeMs == Long.MAX_VALUE) "UNKNOWN" else userSyncAgeMs.toString()) +
                "; sync must belong to the current connected session; private event silence alone does not indicate a broken stream"
        )
        val streamReconcileStartedAtMs = statusSnapshot.optLong("user_stream_reconcile_started_at_ms", 0L)
        val streamReconcileFinishedAtMs = statusSnapshot.optLong("user_stream_reconcile_finished_at_ms", 0L)
        val streamReconcileRunning = statusSnapshot.optBoolean("user_stream_reconcile_running", false)
        val streamReconcileDurationMs = statusSnapshot.opt("user_stream_reconcile_duration_ms")
            .let { if (it is Number) it.toLong() else -1L }
        val streamTaskHealthy = reconciliationTaskLifecycleHealthy(
            running = streamReconcileRunning,
            startedAtMs = streamReconcileStartedAtMs,
            nowMs = userNowMs
        )
        test(
            "user_stream_reconciliation_lifecycle", "runtime", streamTaskHealthy, "FAIL",
            "running=" + streamReconcileRunning +
                "; started_at_ms=" + streamReconcileStartedAtMs +
                "; finished_at_ms=" + streamReconcileFinishedAtMs +
                "; duration_ms=" + (if (streamReconcileDurationMs >= 0L) streamReconcileDurationMs.toString() else "UNKNOWN") +
                "; max_running_duration_ms=300000" +
                "; phase=" + statusSnapshot.optString("user_stream_reconcile_phase", "UNKNOWN") +
                "; diagnostic_state=" + statusSnapshot.optString("user_stream_reconcile_diagnostic_state", "UNKNOWN") +
                "; signed_account_snapshot_at_ms=" + statusSnapshot.optLong("user_stream_signed_account_snapshot_at_ms", 0L) +
                "; pending_private_events=" + statusSnapshot.optBoolean("user_stream_reconcile_pending_events", false) +
                "; last_failure=" + statusSnapshot.optString("user_stream_reconcile_failure", "none")
        )
        val streamHasCompletedProof = !streamReconcileRunning && streamReconcileStartedAtMs > 0L &&
            streamReconcileFinishedAtMs >= streamReconcileStartedAtMs
        val streamCompletedTooSlow = completedFuturesReconciliationTooSlow(
            streamReconcileRunning, streamReconcileStartedAtMs, streamReconcileFinishedAtMs
        )
        test(
            "user_stream_last_completed_signed_rest_duration", "runtime",
            streamHasCompletedProof && !streamCompletedTooSlow,
            if(streamHasCompletedProof) "WARNING" else "NOT_VERIFIED",
            "last_duration_ms=" + (if (!streamReconcileRunning &&
                streamReconcileStartedAtMs > 0L &&
                streamReconcileFinishedAtMs >= streamReconcileStartedAtMs)
                (streamReconcileFinishedAtMs-streamReconcileStartedAtMs).toString() else "UNKNOWN") +
                "; diagnostic_threshold_ms=300000" +
                "; finished_sync_does_not_guarantee_signed_account_snapshot_is_younger_than_90000ms" +
                "; last_completed_phase=" + statusSnapshot.optString("user_stream_reconcile_phase","UNKNOWN")
        )
        val coordinatorTaskHealthy = reconciliationTaskLifecycleHealthy(
            coordinatorSnapshot.optBoolean("reconciliation_running", false),
            coordinatorSnapshot.optLong("reconciliation_started_at_ms", 0L), userNowMs
        )
        test("campaign_reconciliation_lifecycle", "runtime", coordinatorTaskHealthy, "FAIL",
            "running=" + coordinatorSnapshot.optBoolean("reconciliation_running", false) +
                "; started_at_ms=" + coordinatorSnapshot.optLong("reconciliation_started_at_ms", 0L) +
                "; finished_at_ms=" + coordinatorSnapshot.optLong("reconciliation_finished_at_ms", 0L) +
                "; max_running_duration_ms=300000")
        val userEventAgeMs = if (lastUserEventMs > 0L && userNowMs >= lastUserEventMs)
            userNowMs - lastUserEventMs else Long.MAX_VALUE
        test(
            "user_stream_event_observation", "websocket",
            lastUserEventMs == 0L || (userNowMs >= lastUserEventMs && userEventAgeMs <= 86_400_000L),
            "WARN",
            "last_event_ms=" + lastUserEventMs +
                "; age_ms=" + (if (userEventAgeMs == Long.MAX_VALUE) "NONE_RECORDED" else userEventAgeMs.toString()) +
                "; event age is informational because an idle account may produce no private events"
        )
        test("history_ready", "database", historyReady, "WARN", if (historyReady) "Market history is ready" else "history_state=" + historyState + "; error=" + (historyLastError ?: "pending"))
        // A scanner transition must be observed atomically. The previous
        // diagnostic mixed independent @Volatile READY/scanning/progress reads:
        // a concurrently finishing scan was falsely warned as unhealthy.
        val scannerView = scannerSnapshot()
        val scanObservedState = scannerView.optString("scanner_state")
        val scanObservedRunning = scannerView.optBoolean("scanning")
        val scanObservedProgress = scannerView.optInt("progress_symbols")
        val scanObservedCount = scannerView.optInt("symbols_scanned")
        // scan_symbols is an array of strings, not JSONObject records.
        val observedSymbolsArray = scannerView.optJSONArray("scan_symbols")
        val observedSymbols = if (observedSymbolsArray == null) emptyList() else
            (0 until observedSymbolsArray.length()).map { observedSymbolsArray.optString(it) }
        val scanObservedAt = scannerView.optLong("last_progress_at")
        val scannerProgressAgeMs = (System.currentTimeMillis() - scanObservedAt).coerceAtLeast(0L)
        val scannerUniverseMatches = observedSymbols.size == coreSymbols.size &&
            observedSymbols.toSet() == coreSymbols.toSet()
        val scannerComplete = scanObservedState in setOf("READY", "READY_BLOCKED") &&
            !scanObservedRunning && scannerUniverseMatches &&
            scanObservedProgress == coreSymbols.size && scanObservedCount == coreSymbols.size
        val scannerStartupGrace = scanStartedAt > 0L &&
            System.currentTimeMillis() >= scanStartedAt &&
            System.currentTimeMillis() - scanStartedAt <= 15_000L
        val scannerActivelyProgressing = scanObservedState == "RUNNING" && scanObservedRunning && scannerUniverseMatches &&
            scanObservedProgress in 0..coreSymbols.size &&
            (scannerProgressAgeMs <= 60_000L || (scanObservedProgress == 0 && scannerStartupGrace))
        test(
            "scanner_state", "scanner", scannerComplete || scannerActivelyProgressing,
            scannerFailureSeverity(running, historyReady, scanObservedRunning, scanObservedState),
            "state=" + scanObservedState + "; complete=" + scannerComplete +
                "; universe_matches=" + scannerUniverseMatches + "; run_id=" + scannerView.optString("run_id") +
                "; progress=" + scanObservedProgress + "/" + observedSymbols.size +
                "; last_symbols_scanned=" + scanObservedCount + "; age_ms=" + scannerProgressAgeMs
        )
        test("state_machine", "runtime", stateMachine.state.name.isNotBlank(), "FAIL", "fsm_state=" + stateMachine.state.name)
        test("risk_limits", "risk", maxRiskPerTradePct > 0.0 && maxRiskPerTradePct <= 0.0025 && maxTotalRiskPct <= 0.006, "FAIL", "CONFIGURATION ONLY; per_trade=" + maxRiskPerTradePct + "; total=" + maxTotalRiskPct + "; daily_loss_limit=" + futuresDailyLossLimitPct + "; baseline readiness is checked separately by daily_risk_baseline")
        test(
            "self_heal_contract",
            "runtime",
            runtimeRecoveryContract(
                autoRunRequested = autoRunRequested,
                running = running,
                workerAlive = workerAlive,
                killLatched = killLatched
            ),
            "FAIL",
            "auto_run_requested=" + autoRunRequested +
                "; running=" + running +
                "; worker_alive=" + workerAlive +
                "; reconcile_required=" + reconcileRequired +
                "; kill_latched=" + killLatched
        )
        return tests
    }

    fun cockpit(
        includeDecisionTraces: Boolean = true,
        selectedSymbol: String? = null,
        includeTradeHistory: Boolean = true
    ): JSONObject {
        // Cockpit only needs the selected chart and current primary symbol traces.
        // The complete 15-symbol forensic history is kept in the separate ZIP.
        val scope = if (includeDecisionTraces) cockpitTraceSymbols(primarySymbol, selectedSymbol) else null
        val captured = status(fast = true, includeDecisionTraces = includeDecisionTraces,
            selectedTraceSymbols = scope)
        // DIAG20: Compose only parses the 38 scalar candidate fields even on
        // Market/Analysis tabs. Full per-symbol source reasoning already comes
        // from status.decision_traces scoped to the selected chart, while the
        // forensic /scanner endpoint and ZIP retain ALL original evidence.
        // Avoid copying multi-megabyte 15-symbol trace graphs every 5 seconds.
        val scan = scannerSnapshot(compactForCockpit = true)
        val coherent = captured.optString("scanner_run_id") == scan.optString("run_id")
        captured.put("snapshot_consistent", coherent)
            .put("scanner_state", if (coherent) scan.optString("scanner_state") else "SNAPSHOT_UPDATING")
            .put("scanner_scanning", scan.optBoolean("scanning"))
            .put("scanner_error", scan.opt("scanner_error") ?: JSONObject.NULL)
            .put("scanner_progress_symbols", scan.optInt("progress_symbols"))
            .put("scanner_progress_total", scan.optInt("progress_total", coreSymbols.size))
            .put("scanner_configured_symbols", scan.optInt("progress_total", coreSymbols.size))
            .put("scanner_universe", scan.optJSONArray("scan_symbols") ?: JSONArray())
            .put("h1_ready_symbol_count",scan.optInt("h1_ready_symbol_count"))
            .put("h1_all_approved_ready",scan.optBoolean("h1_all_approved_ready"))
            .put("scanner_symbols", scan.optInt("symbols_scanned"))
            .put("allow_long", true).put("allow_short", true)
        val coordinator = captured.optJSONObject("futures_runtime") ?: JSONObject()
        val observedAt = System.currentTimeMillis()
        val readiness = CockpitDiagnostics.readiness(captured, coordinator, observedAt)
        captured.put("cockpit_readiness", readiness).put("snapshot_at_ms", observedAt)
        // DIAG20: full trade-history reconciliation joins the persisted
        // 408+ intents and operator records. It was re-run every 5 seconds
        // even while a user looked only at the dashboard/market/system.
        // Fetch the full history on the Trades screen or a historical chart.
        // This is display-only; signed execution and PnL accounting unchanged.
        return JSONObject().put("snapshot_at_ms", observedAt).put("status", captured)
            .put("scanner", scan).put("trades",
                if (includeTradeHistory) trades() else JSONArray())
            .put("trade_history_included", includeTradeHistory)
            .put("events", auditStore.recentCockpitEvents(30))
    }

    fun uiEvent(event: JSONObject): JSONObject {
        val action = event.optString("action")
        require(action in setOf("NAVIGATE", "REFRESH_FAILED", "DIAGNOSTICS", "CHART_SELECTED", "CONTROL")) { "Unknown UI event" }
        auditStore.recordCockpitEvent("UI", state = action, detail = safeDiagnosticText(event.optString("detail")))
        return JSONObject().put("recorded", true)
    }

    private fun strategyDiagnosticEvidence(): JSONArray {
        // This is a READ-ONLY diagnostic, not an execution permission. The
        // previous path only inspected an occasionally expired 30s clock cache.
        // The subsequent status() call renewed the public Binance clock, so
        // the same diagnostic ZIP simultaneously said exchange_clock.fresh=true
        // and STR-01..04 NOT_VERIFIED for all fifteen markets. Attempt one
        // bounded public /time probe (5s maximum), retaining fail-closed
        // NOT_VERIFIED if the exchange cannot prove current UTC time.
        val verifiedNow = runCatching { futuresMarketData.exchangeNowMs() }.getOrNull()
        val now = verifiedNow ?: futuresMarketData.cachedExchangeNowMs()
        val clockFresh = verifiedNow != null &&
            futuresMarketData.clockSnapshot().optBoolean("fresh")
        return JSONArray().apply {
            for (symbol in coreSymbols) {
                val key = "$symbol:1h"
                // Scanner fetches are cached under symbol:frame:limit, while
                // WebSocket snapshots use symbol:frame. Looking up only the
                // latter falsely reported 0/10 audited candles despite 6010
                // SQLite H1 candles per symbol in the attached diagnostics.
                // Diagnostics are read-only; prefer the durable closed history.
                val persisted = runCatching {
                    historyStore.loadRecent(symbol, "1h", 180)
                }.getOrDefault(emptyList())
                val source = if (persisted.size >= 40) persisted.map {
                    CandleN(it.openTime,it.open,it.high,it.low,it.close,it.volume)
                } else candleCache[key]?.second
                    ?: if (symbol == primarySymbol && interval == "1h") primaryCandles else emptyList()
                val candles = if (clockFresh) closedNativeStrategyCandles(source) { futuresMarketData.isKlineOpenTimeClosed(it.t, "1h", now) } else emptyList()
                val observed = JSONObject()
                if (candles.size >= 40) {
                    val index = candles.lastIndex
                    observed.put("jaw", williamsAlligatorLine(candles, 13, 8).last()?.takeIf { it.isFinite() } ?: JSONObject.NULL)
                        .put("teeth", williamsAlligatorLine(candles, 8, 5).last()?.takeIf { it.isFinite() } ?: JSONObject.NULL)
                        .put("lips", williamsAlligatorLine(candles, 5, 3).last()?.takeIf { it.isFinite() } ?: JSONObject.NULL)
                        .put("ao", ao(candles, index).takeIf { it.isFinite() } ?: JSONObject.NULL)
                        .put("ac", exactAcAt(candles,index).takeIf { it.isFinite() } ?: JSONObject.NULL)
                        .put("fractal_up_index", latestConfirmedUpFractal(candles, index) ?: JSONObject.NULL)
                        .put("fractal_down_index", candles.indices.lastOrNull { isDownFractal(candles, it) } ?: JSONObject.NULL)
                }
                val checks = if (!clockFresh) JSONObject().apply {
                    for (id in listOf("STR-01","STR-02","STR-03","STR-04")) {
                        put(id, JSONObject().put("severity","NOT_VERIFIED").put("detail",
                            "EXCHANGE_CLOCK_STALE: ${source.size} cached H1 candles exist but their closed-bar timestamps cannot be independently verified"))
                    }
                } else auditWilliamsIndicatorObservation(candles.map { (it.h + it.l) / 2.0 }, observed)
                put(JSONObject().put("symbol", symbol).put("interval", "1h")
                    .put("candle_count", candles.size)
                    .put("cached_candle_count", source.size)
                    .put("exchange_clock_fresh", clockFresh)
                    .put("last_bar_time_ms", candles.lastOrNull()?.t ?: 0L)
                    .put("observed", observed)
                    .put("checks", checks))
            }
        }
    }

    // P1 read-only forensics must not contend with the P0 exchange-position,
    // account-identity, STOP or private-stream signed reconciliation. The phone
    // report shows this worker issued multiple signed userTrades GETs while
    // current-session signed REST sync was still in flight.
    private fun signedForensicsPriorityBlocked(): Boolean =
        readOnlySignedForensicsMustDefer(
            accountReconciliationRunning = futuresReconciliationRunning,
            privateReconciliationRunning = futuresStreamReconcileRunning,
            positionManagementRunning = nativeManagementRunning,
            privateStreamSyncRequired = userStreamSyncRequired,
            runtimeReconcileRequired = reconcileRequired,
            coordinatorState = futuresCampaignCoordinator.state.name
        )

    private fun scheduleReadOnlySignedFillAudit() {
        val nowMs=System.currentTimeMillis()
        synchronized(this) {
            if(signedFillAuditRunning ||
                (signedFillAuditLastAttemptMs>0L && nowMs-signedFillAuditLastAttemptMs<60_000L)) return
            signedFillAuditRunning=true
            signedFillAuditLastAttemptMs=nowMs
            // Preserve the last COMPLETED read-only snapshot across a refresh.
            // Otherwise every user-requested diagnostic >60s apart would show
            // only IN_PROGRESS and erase useful BNB closure evidence.
            if(JSONObject(signedFillAuditJson).optString("state")=="NOT_REQUESTED") {
                signedFillAuditJson=JSONObject().put("state","SIGNED_GET_IN_PROGRESS")
                    .put("requested_at_ms",nowMs).toString()
            }
        }
        // The read-only audit covers every approved pair over bounded sweeps.
        // P0 account/STOP synchronization always preempts this worker.
        val auditCursor = synchronized(this) {
            val current=signedFillAuditCursor
            signedFillAuditCursor=(current+8)%BinanceUsdMFuturesTestnetAdapter.APPROVED_SYMBOLS.size
            current
        }
        Thread({
            val output=JSONObject().put("source","BINANCE_USDM_SIGNED_USER_TRADES_READ_ONLY")
                .put("report_generation_at_ms",nowMs)
                .put("can_authorize_exchange_mutations",false)
            try {
                // Never begin an optional seven-day sweep if the execution gate
                // is reconciling signed positions or a socket generation.
                if (signedForensicsPriorityBlocked()) {
                    output.put("state","DEFERRED_ACTIVE_FUTURES_SAFETY_PRIORITY")
                        .put("reason","P0 signed REST / private-stream / position supervision has priority")
                    return@Thread
                }
                val live=runCatching { status(fast=true).optJSONArray("futures_positions") }.getOrNull()
                val symbols=FuturesSignedTradeForensics.auditSymbols(
                    CockpitDiagnostics.rows(live).map { it.optString("symbol") },
                    limit=8,cursor=auditCursor)
                output.put("approved_symbol_count",
                    BinanceUsdMFuturesTestnetAdapter.APPROVED_SYMBOLS.size)
                    .put("sweep_symbol_count",symbols.size)
                    .put("audit_cursor",auditCursor)
                    .put("scope","ROTATING_7_DAY_SIGNED_FILLS_NOT_FULL_ACCOUNT_LIFETIME")
                val audited=JSONArray()
                val endMs=System.currentTimeMillis()
                val sevenDaysMs=7L*24L*60L*60L*1000L
                val incomeStart=(endMs-sevenDaysMs).coerceAtLeast(0L)
                // One signed GET-only history sweep for all symbols. A failed or
                // saturated income read stays unknown; never call unknown funding zero.
                // Income pagination may require dozens of signed GETs. It is
                // forensic P1 work and must not contend with active P0
                // protection, pending fills or an in-flight reconciliation.
                val safetyPriority = signedForensicsPriorityBlocked()
                val incomeResult = if(safetyPriority)
                    runCatching<List<JSONObject>> {
                        throw IllegalStateException("Funding history deferred while active Futures safety work has priority")
                    } else runCatching {
                        val rows=futuresCampaignCoordinator.incomeHistory(incomeStart,endMs)
                        (0 until rows.length()).map { rows.getJSONObject(it) }
                    }
                val incomeRows=incomeResult.getOrNull()
                output.put("funding_read",when {
                    safetyPriority -> "DEFERRED_ACTIVE_POSITION_PRIORITY"
                    incomeRows==null -> "INCOMPLETE"
                    else -> "SIGNED_GET_COMPLETE"
                })
                incomeResult.exceptionOrNull()?.let {
                    output.put("funding_error",safeDiagnosticText(it.message ?: it.javaClass.simpleName))
                }
                for(symbol in symbols) {
                    // A new live STOP/fill/reconnect can begin after the funding
                    // snapshot. Yield before EACH additional userTrades request.
                    if (signedForensicsPriorityBlocked()) {
                        output.put("state","DEFERRED_AFTER_PARTIAL_SIGNED_FORENSICS")
                            .put("symbols",audited)
                            .put("full_campaign_pnl_verified",false)
                            .put("reason","Live Futures safety work preempted optional signed read")
                        return@Thread
                    }
                    val ageMs=sevenDaysMs
                    // A bounded 7-day window is NOT full lifetime history.
                    // A failed symbol cannot erase independent signed reads.
                    val fromMs=(endMs-ageMs).coerceAtLeast(0L)
                    val trades=runCatching {
                        loadFuturesTradeRows(symbol,fromMs,endMs)
                    }.getOrNull()
                    audited.put(FuturesSignedTradeForensics.summarize(symbol,trades,endMs)
                        .put("window_start_ms",fromMs)
                        .put("window_end_ms",endMs)
                        .put("funding_evidence",FuturesSignedTradeForensics.summarizeFunding(
                            symbol,incomeRows,incomeStart,endMs)))
                }
                output.put("state","READ_COMPLETE_OR_EXPLICITLY_UNVERIFIED")
                    .put("symbols",audited)
                    .put("full_campaign_pnl_verified",false)
            } catch(failure:Exception) {
                output.put("state","SIGNED_GET_FAILED")
                    .put("error",safeDiagnosticText(failure.message ?: failure.javaClass.simpleName))
            } finally {
                // Retain older COMPLETE read-only proof when a P0 safety task
                // preempts this P1 sweep. A deferred run never becomes a fake
                // successful new signed snapshot or resets execution latches.
                val prior = runCatching { JSONObject(signedFillAuditJson) }.getOrNull()
                val preempted=output.optString("state").startsWith("DEFERRED_")
                if (preempted && prior != null &&
                    prior.optString("state")=="READ_COMPLETE_OR_EXPLICITLY_UNVERIFIED") {
                    prior.put("latest_read_only_refresh_deferred_at_ms",System.currentTimeMillis())
                    prior.put("latest_read_only_refresh_deferred_reason",output.optString("state"))
                    signedFillAuditJson=prior.toString()
                } else {
                    signedFillAuditJson=output.toString()
                }
                signedFillAuditRunning=false
            }
        },"williams-readonly-futures-fill-audit").apply { isDaemon=true; start() }
    }

    private fun diagnosticExecutorQueueSnapshot():JSONObject {
        val backfill=historyBackfillExecutor
        val indicator=indicatorExecutor as? java.util.concurrent.ThreadPoolExecutor
        return JSONObject()
            .put("scanner_active_threads",scanExecutor.activeCount)
            .put("scanner_queue_size",scanExecutor.queue.size)
            .put("scanner_queue_capacity",
                scanExecutor.queue.size+scanExecutor.queue.remainingCapacity())
            .put("tc2_research_queue_size",tc2ExitResearchExecutor.queue.size)
            .put("scanner_shadow_research_queue_size",scannerShadowResearchExecutor.queue.size)
            .put("scanner_shadow_research_queue_capacity",
                scannerShadowResearchExecutor.queue.size +
                    scannerShadowResearchExecutor.queue.remainingCapacity())
            // Never label an unbounded safety-event queue "safe" merely because
            // the scanner/research queues are bounded. Keep a real high-water mark.
            .put("private_event_actor_queue_size",tradingEventLoop.queueDepth())
            .put("private_event_actor_queue_peak",tradingEventLoop.peakQueueDepth())
            .put("private_event_actor_active",tradingEventLoop.actorActive())
            .put("private_event_drain_scheduled",privateEventDrainScheduled.get())
            .put("private_event_receive_generation",privateEventReceiveGeneration.get())
            .put("private_event_inbox",runCatching {
                auditStore.privateUserEventInboxSnapshot(futuresApiKeyFingerprint(key()))
            }.getOrElse {
                JSONObject().put("schema","PRIVATE_USER_EVENT_INBOX_V1")
                    .put("status","NOT_VERIFIED")
                    .put("error",safeDiagnosticText(it.message ?: it.javaClass.simpleName))
            })
            .put("depth_resync_inflight_symbols",depthResyncInFlight.size)
            .put("history_backfill_queue_size",backfill.queue.size)
            .put("history_backfill_queue_capacity",backfill.queue.size+backfill.queue.remainingCapacity())
            .put("adaptive_wave_queue_size",adaptiveWaveFetchExecutor.queue.size)
            .put("adaptive_wave_queue_capacity",adaptiveWaveFetchExecutor.queue.size+adaptiveWaveFetchExecutor.queue.remainingCapacity())
            .put("history_http",futuresMarketData.historyRequestSnapshot())
            .put("working_history_keys",workingHistory.size)
            .put("indicator_queue_size",indicator?.queue?.size ?: -1)
            .put("closed_edition_memo",JSONObject()
                .put("size",closedEditionMemo.size())
                .put("capacity",closedEditionMemo.capacity)
                .put("in_flight",closedEditionMemo.inFlightCount())
                .put("started",closedEditionMemo.startedCount)
                .put("joined",closedEditionMemo.joinedCount)
                .put("cache_hits",closedEditionMemo.cacheHitsCount)
                .put("rejected",closedEditionMemo.rejectedCount)
                .put("failures",closedEditionMemo.failureCount))
            .put("chart_indicator_memo",JSONObject()
                .put("size",chartIndicatorMemo.size())
                .put("capacity",chartIndicatorMemo.capacity)
                .put("in_flight",chartIndicatorMemo.inFlightCount())
                .put("started",chartIndicatorMemo.startedCount)
                .put("joined",chartIndicatorMemo.joinedCount)
                .put("cache_hits",chartIndicatorMemo.cacheHitsCount)
                .put("rejected",chartIndicatorMemo.rejectedCount)
                .put("failures",chartIndicatorMemo.failureCount))
    }

    fun diagnostics(): JSONObject {
        // GET-only diagnostics run separately from the Android/UI thread and
        // never block STOP maintenance or create a position owner. A later
        // diagnostic export includes the completed snapshot.
        scheduleReadOnlySignedFillAudit()
        // SQLite indicator/history reads and supervised-history locking can take
        // longer than the strict 15s STOP TTL. Finish them BEFORE capturing the
        // signed position/protection generation used by every report check.
        val strategyEvidence = strategyDiagnosticEvidence()
        val tradeEvidence = JSONArray(CockpitDiagnostics.rows(trades()).take(20))
        runCatching { futuresPositionSnapshot() }.onFailure {
            futuresPositionSnapshotRefreshError = it.message ?: it.javaClass.simpleName
        }
        // Capture each state source once so the report does not compare different
        // moments in time and manufacture contradictions from separate status reads.
        val statusSnapshot = status(fast = true, includeDecisionTraces = false)
            .put("strategy_audit", strategyEvidence)
            .put("trade_observations", tradeEvidence)
            .put("signed_exchange_fill_forensics",JSONObject(signedFillAuditJson)
                .put("refresh_running",signedFillAuditRunning)
                .put("latest_refresh_requested_at_ms",signedFillAuditLastAttemptMs))
        // Diagnostics deliberately requested status WITHOUT decision_traces:
        // creating that multi-megabyte tree and then removing it still caused
        // peak-heap allocation and a second full parse of persisted intents.
        // The complete history is exported later in signal_decision_history.json.
        // Public /status callers retain the full tree by default.
        check(!statusSnapshot.has("decision_traces")) {
            "Diagnostic status must not allocate duplicate decision traces"
        }
        statusSnapshot.put("decision_traces_deduplicated_from_diagnostic_status", true)
        statusSnapshot.put("decision_traces_full_evidence_path",
            "signal_decision_history.json")
        val coordinatorSnapshot = statusSnapshot.optJSONObject("futures_runtime") ?: JSONObject()
        val tests = diagnosticSelfTests(statusSnapshot, coordinatorSnapshot)
        val observedAtMs = System.currentTimeMillis()
        val resourceDiagnostics=WilliamsDiagnosticResourceHealth.snapshot(
            statusSnapshot.optJSONObject("android_runtime")?.optJSONObject("memory_health"),
            statusSnapshot.optJSONObject("rate_limits"),diagnosticExecutorQueueSnapshot())
        for((id,name,row) in listOf(
            Triple("RES-HEAP-01","Java heap, native memory и запас до OOM",
                resourceDiagnostics.getJSONObject("heap")),
            Triple("RES-RATE-01","Binance REST лимиты и активный cooldown",
                resourceDiagnostics.getJSONObject("rate_limits")),
            Triple("RES-QUEUE-01","Очереди Scanner, History, Wave и Indicator",
                resourceDiagnostics.getJSONObject("executors"))
        )) {
            tests.put(JSONObject().put("id",id).put("domain","runtime")
                .put("name",name).put("severity",row.optString("severity","NOT_VERIFIED"))
                .put("detail","Наблюдение ресурсов: "+row.optString("reason","NOT_VERIFIED")+
                    "; полный числовой снимок в runtime_resource_diagnostics.json. " +
                    "PASS относится только к моменту измерения, пик нагрузки не восстановлен."))
        }
        // A second, independent observational JOIN of the ALREADY CAPTURED
        // signed position rows and signed protection proofs. Zero network
        // calls. Never use this for order admission or duplicate STOP repair.
        val signedStopJoin=WilliamsSignedStopJoinAudit.inspect(
            statusSnapshot,coordinatorSnapshot,observedAtMs)
        tests.put(JSONObject().put("id","EXE-SIGNED-JOIN")
            .put("domain","execution")
            .put("name","Подписанная позиция ↔ активный STOP: символ, сторона, qty, цена, владелец")
            .put("severity",signedStopJoin.optString("severity","NOT_VERIFIED"))
            .put("detail","Позиции="+signedStopJoin.optInt("open_position_count")+
                "; подтверждённые соответствия="+signedStopJoin.optInt("signed_stop_matched_count")+
                "; неразрешённые="+signedStopJoin.optInt("unresolved_position_count")+
                "; неоднозначные="+signedStopJoin.optInt("ambiguous_proof_count")+
                "; совпадение стороны/количества/цены="+signedStopJoin.optInt("observed_tuple_matched_count")+
                "; ожидают завершения сверки="+signedStopJoin.optInt("reconciliation_pending_count")+
                ". Это наблюдательное сравнение двух кешированных signed снимков, " +
                "НЕ допуск к новым входам и НЕ доказательство STOP с момента FILLED."))
        val scannerEvidenceSnapshot = scannerSnapshot()
        val unifiedEvidence = buildWilliamsUnifiedEvidence(scannerEvidenceSnapshot, statusSnapshot, observedAtMs)
        val chartReadingAudit = JSONArray().apply {
            val inspected = CockpitDiagnostics.rows(scannerEvidenceSnapshot.optJSONArray("candidates"))
            for (candidate in inspected) {
                val symbol = candidate.optString("symbol")
                val readings = candidate.optJSONObject("decision_trace")
                    ?.optJSONObject("market_readings")
                for (frame in listOf("1d", "6h", "4h", "1h", "15m")) {
                    val reading = readings?.optJSONObject(frame)
                    put(JSONObject().put("symbol", symbol).put("interval", frame)
                        .put("state", reading?.optString("state") ?: "NOT_OBSERVED")
                        .put("closed_candle_count", reading?.optInt("closed_candle_count") ?: 0)
                        .put("as_of_close_ms", reading?.optLong("as_of_close_ms") ?: 0L)
                        .put("source", reading?.optString("source") ?: "UNKNOWN")
                        .put("history_integrity", reading?.optJSONObject("history_integrity")
                            ?: JSONObject().put("root_cause","NOT_AVAILABLE"))
                        .put("can_place_orders", false).put("can_close", false))
                }
            }
        }
        val observedChartReadings = CockpitDiagnostics.rows(chartReadingAudit)
            .count { it.optString("state") == "OBSERVED" }
        val inspectedChartSymbols = CockpitDiagnostics.rows(scannerEvidenceSnapshot.optJSONArray("candidates"))
            .map { it.optString("symbol") }.toSet()
        // The Zero Point five-sign evidence comes from genuine closed H1
        // decisions; do not synthesize it from current price/other timeframes.
        val tc1ZeroPointAudit = JSONArray().apply {
            CockpitDiagnostics.rows(scannerEvidenceSnapshot.optJSONArray("candidates")).forEach { c ->
                val e = c.optJSONObject("decision_trace")?.optJSONObject("tc1_zero_point_observation")
                put(JSONObject().put("symbol", c.optString("symbol"))
                    .put("evidence", e ?: JSONObject().put("state", "NO_CAUSAL_TC1_EVIDENCE")))
            }
        }
        val bookRuleCoverage = JSONArray().apply {
            put(JSONObject().put("rule", "TC1_ZERO_POINT_FIVE_EVIDENCE")
                .put("source", "Trading Chaos 1st ed., chapter 9, PDF pp.82-84")
                .put("status", "PARTIAL_CAUSAL_EVIDENCE_NOT_BOOK_CERTIFIED")
                .put("detail", "Read-only actual H1 candidates now include Wave 3/5 divergence, " +
                    "target zone gap, confirmed fractal, squat volume proxy, 5/34/5 momentum; " +
                    "100-140 bar wave scale and lower-TF Wave-2 50-62% entry require causal historical replay. " +
                    "TC1 stop-and-reverse is NOT a TC2 automatic exit."))
            put(JSONObject().put("rule", "NTD_FRACTAL_TEETH_AT_ACTIVATION")
                .put("source", "New Trading Dimensions, chapter 4, PDF pp.48,52-53")
                .put("status", "CODE_PRESENT_REPLAY_NOT_VERIFIED")
                .put("detail", "Confirm confirmed fractal, Teeth position at actual breakout, first-fractal " +
                    "campaign sequence; never authorize fresh risk from NTD observation alone."))
            put(JSONObject().put("rule", "TC2_WM1_ANGULATION_FOUR_RULES")
                .put("source", "Trading Chaos 2nd ed., chapter 9, PDF pp.122-125")
                .put("status", "NUMERICAL_PROXY_NOT_BOOK_CERTIFIED")
                .put("detail", "Opening angle from crossing of Alligator mouth, jaw/teeth and price extremes; " +
                    "visual examples must be matched before declaring full conformance."))
            put(JSONObject().put("rule", "COURSE_RHYTHM_HUMP_THUMB_AIR_BAG_AND_STAGES")
                .put("source", "Trading Chaos Course, Level III, PDF pp.87-90")
                .put("status", "NOT_VERIFIED_ON_EXCHANGE")
                .put("detail", "The Level III worksheet sequences Two-Bar Reversal, 5/13/34 Rhythm, " +
                    "Hump Fractal and Thumb Trade before a documented executive decision; " +
                    "Air Bag trigger and stage manager need independent replay. Course remains OBSERVE."))
        }
        val cockpitTests = CockpitDiagnostics.checks(statusSnapshot, coordinatorSnapshot, scannerEvidenceSnapshot, observedAtMs)
        for (item in CockpitDiagnostics.rows(cockpitTests)) tests.put(item)
        val badSourceEvidence = unifiedEvidence.optJSONArray("source_contract_errors")?.length() ?: 0
        val fullSourceEvidence = unifiedEvidence.optString("status") == "COMPLETE_OBSERVATION_ONLY"
        tests.put(JSONObject().put("id", "STR-07").put("domain", "strategy")
            .put("name", "Происхождение сигналов TC2 / NTD / Course")
            .put("severity", when {
                badSourceEvidence > 0 -> "FAIL"
                // A Binance-recovered position with unknown entry provenance
                // must not masquerade as a malformed Williams book signal.
                // Nor may its unknown source grant PASS on ownership.
                unifiedEvidence.optInt("unattributed_recovered_positions") > 0 -> "NOT_VERIFIED"
                fullSourceEvidence && unifiedEvidence.optInt("observed_signal_count") > 0 -> "PASS"
                else -> "NOT_VERIFIED"
            }).put("detail", "Режим=${unifiedEvidence.optString("mode")}; " +
                "статус=${unifiedEvidence.optString("status")}; " +
                "достоверных источников=3; необработанных ошибок=$badSourceEvidence; " +
                "неатрибутированных восстановленных позиций=${unifiedEvidence.optInt("unattributed_recovered_positions")}; " +
                "сигналов=${unifiedEvidence.optInt("observed_signal_count")}. " +
                "PASS подтверждает только происхождение сигналов в полном снимке сканера, не корректность книг."))
        val tc1Evidence = CockpitDiagnostics.rows(tc1ZeroPointAudit)
            .mapNotNull { it.optJSONObject("evidence") }
        val tc1AuthorityViolation = tc1Evidence.any {
            it.optBoolean("can_place_orders") || it.optBoolean("can_close_positions") ||
                it.optBoolean("zero_point_confirmed") || it.optBoolean("wave_degree_certified")
        }
        tests.put(JSONObject().put("id", "STR-15").put("domain", "strategy")
            .put("name", "TC1 Zero Point: пять признаков без заглядывания вперёд")
            .put("severity", when {
                tc1AuthorityViolation -> "FAIL"
                tc1Evidence.size != coreSymbols.size -> "NOT_VERIFIED"
                tc1Evidence.any { it.optString("state") != "OBSERVATIONAL_PARTIAL_NOT_EXECUTABLE" } ->
                    "NOT_VERIFIED"
                else -> "PASS"
            }).put("detail", "Рассмотрено пар=${tc1Evidence.size}; " +
                "книжная целевая зона, MFI tick-volume и степень W3/W5 остаются " +
                "НЕПОДТВЕРЖДЁННЫМИ; это PASS только наблюдаемости, НЕ торгового сигнала."))
        tests.put(JSONObject().put("id", "STR-08").put("domain", "strategy")
            .put("name", "Причинные отказы входа на всех этапах")
            .put("severity", "NOT_VERIFIED")
            .put("detail", "Снимок сканера не хранит причины отклонения каждого несформированного " +
                "сигнала и окончательное решение D1/H4, риска и Binance. " +
                "Разбивка по книгам — наблюдаемость кандидатов, не доказательство допуска ордеров."))
        tests.put(JSONObject().put("id", "DATA-06").put("domain", "strategy")
            .put("name", "Что бот видит на D1/H6/H4/H1/M15 по ${coreSymbols.size} парам")
            .put("severity", when {
                inspectedChartSymbols.size != coreSymbols.size -> "NOT_VERIFIED"
                chartReadingAudit.length() != coreSymbols.size * 5 -> "NOT_VERIFIED"
                observedChartReadings == coreSymbols.size * 5 -> "PASS"
                else -> "WARNING"
            })
            .put("detail", "Реальные самостоятельные свечи: ${observedChartReadings}/${coreSymbols.size * 5}; " +
                "отсутствие истории/фазы не заменять анализом H1. Сведения в chart_reading_audit. " +
                "PASS свидетельствует о наличии данных, не о верном прогнозе."))
        tests.put(JSONObject().put("id", "STR-12").put("domain", "strategy")
            .put("name", "Историческая приёмка книжных правил по редакциям")
            .put("severity", "NOT_VERIFIED")
            .put("detail", "TC1 Zero Point 5 условий и коррекция Wave-2; NTD Teeth на пробое; " +
                "TC2 WM1 визуальная ангуляция; Course Rhythm/Hump/Thumb/Air Bag и стадии. " +
                "Нужны независимые эталоны, no-look-ahead replay и Binance Futures Demo; " +
                "обнаруженный аналитический сигнал не означает разрешение сделки."))
        for (item in CockpitDiagnostics.rows(tests)) {
            if (item.optString("severity") == "WARN") item.put("severity", "WARNING")
        }
        // Read the bounded cockpit timeline ONCE. The FILLED→STOP correlator
        // is forensics only; it never reissues an order or treats WS NEW as an
        // independently signed protection certificate.
        val timelineSnapshot=auditStore.recentCockpitEvents(150)
        val fillStopTiming=WilliamsFillStopTimingForensics.analyze(
            timelineSnapshot,observedAtMs)
        tests.put(JSONObject().put("id","EXE-FILL-STOP-TIMING")
            .put("domain","execution")
            .put("name","Фактическая задержка FILLED → первое наблюдение STOP и защитной сверки")
            .put("severity",fillStopTiming.optString("severity","NOT_VERIFIED"))
            .put("detail","Наблюдавшихся FILLED=" +
                fillStopTiming.optInt("fill_event_count") +
                "; интервалов > "+fillStopTiming.optLong("warn_threshold_ms")+
                " мс="+fillStopTiming.optInt("observed_slow_confirmation_count") +
                "; отсутствуют/неоднозначны="+
                fillStopTiming.optInt("unlinked_or_ambiguous_fill_count") +
                "; возможных исполнений ВЫХОДА="+
                fillStopTiming.optInt("possible_exit_fill_count") +
                ". Время событий из bounded device audit, не биржевой SLA. " +
                "По одной паре и времени нельзя подтвердить соответствие clientAlgoId; " +
                "подписанные защитные STOP сверяются независимо."))
        val cockpitReadiness = CockpitDiagnostics.readiness(statusSnapshot, coordinatorSnapshot, observedAtMs)
        val consistencyFindings = diagnosticConsistencyFindings(
            coordinatorState = coordinatorSnapshot.optString("state", "UNKNOWN"),
            coordinatorReady = coordinatorSnapshot.optBoolean("ready_for_new_entry", false),
            coordinatorBlocker = coordinatorSnapshot.optString("blocker", ""),
            runtimeState = statusSnapshot.optJSONObject("execution_state_contract")
                ?.optString("state", statusSnapshot.optString("state", "UNKNOWN")) ?: "UNKNOWN",
            runtimeReconcileRequired = statusSnapshot.optBoolean("reconcile_required", false),
            executionEnabled = statusSnapshot.optBoolean("execution_enabled", false),
            dailyRiskBaselineSource = statusSnapshot.optString("daily_risk_baseline_source", "UNKNOWN"),
            reconciliationRunning = statusSnapshot.optBoolean("futures_reconciliation_in_progress", false) ||
                statusSnapshot.optBoolean("user_stream_reconcile_running", false),
            topLevelRuntimeState = statusSnapshot.optString("state", "UNKNOWN"),
            exchangeClockFresh = statusSnapshot.optJSONObject("exchange_clock")?.optBoolean("fresh") == true
        )
        val sqliteHealth = executionStore.healthSnapshot()
        tests.put(JSONObject().put("id", "DB-01").put("name", "SQLite execution journal quick_check")
            .put("domain", "database").put("ok", sqliteHealth.optBoolean("ok"))
            .put("severity", if (sqliteHealth.optBoolean("ok")) "PASS" else "FAIL").put("detail", sqliteHealth.toString()))
        val intentShadow = executionStore.campaignIntentShadowSnapshot()
        tests.put(JSONObject().put("id","DB-INTENT-SHADOW-01")
            .put("name","Campaign intent JSON ↔ normalized SQLite shadow parity")
            .put("domain","database")
            .put("severity",intentShadow.optString("severity","NOT_VERIFIED"))
            .put("detail",intentShadow.toString()))
        // Diagnostic 12 captured a signed BNB STOP at 14:26:28Z while
        // the position UI was still a snapshot from 14:26:17Z. Flag this
        // explicitly: a more recent STOP observation is evidence that the
        // cached UI must refresh, NOT fresh permission to trade.
        val positionDisplayAt = statusSnapshot.optLong("positions_snapshot_at_ms")
        val liveDisplayRows = CockpitDiagnostics.rows(statusSnapshot.optJSONArray("futures_positions"))
        val signedProofRows = CockpitDiagnostics.rows(
            coordinatorSnapshot.optJSONArray("exchange_protection_observations"))
        val newerExchangeStopSymbols = liveDisplayRows.filter { display ->
            signedProofRows.any { proof ->
                proof.optString("symbol") == display.optString("symbol") &&
                    proof.optString("direction") == display.optString("direction") &&
                    proof.optString("quantity").toBigDecimalOrNull()
                        ?.compareTo(display.optString("positionAmt").toBigDecimalOrNull() ?: return@any false) == 0 &&
                    proof.optLong("observed_at_ms") > positionDisplayAt &&
                    proof.optString("stop_proof") in setOf("OWNED_STOP_SEEN", "EXTERNAL_PROTECTED",
                        "NATIVE_REPLACEMENT_PROTECTION_SEEN")
            }
        }.map { it.optString("symbol") }
        tests.put(JSONObject().put("id", "EXE-10").put("domain", "execution")
            .put("name", "Свежесть биржевого SL относительно экрана")
            .put("severity", when {
                positionDisplayAt <= 0L || liveDisplayRows.isEmpty() -> "NOT_VERIFIED"
                newerExchangeStopSymbols.isNotEmpty() -> "WARNING"
                !statusSnapshot.optBoolean("positions_snapshot_ok") -> "NOT_VERIFIED"
                else -> "PASS"
            }).put("detail", "Signed STOP более новый, чем снимок UI для: " +
                newerExchangeStopSymbols.joinToString().ifBlank { "none" } +
                "; снимок позиции=" + positionDisplayAt +
                "; NEVER infer current protection from a stale cached screen."))
        // Operator-direction overrides were removed. A stale pre-upgrade
        // persisted flag must be reported as a safety defect, not a "mode".
        val removedModePersisted =
            prefs.getBoolean("force_testnet_mode",false) ||
            executionStore.readState("futures_testnet_force_mode") == "true"
        tests.put(JSONObject().put("id","SAF-LEGACY-01").put("domain","execution")
            .put("name","Отключён удалённый режим принудительных входов")
            .put("severity",if(!forceTestnetMode && !removedModePersisted) "PASS" else "FAIL")
            .put("detail","Legacy forced-entry override inaccessible in API; " +
                "prefs_or_db_flag_present=$removedModePersisted; runtime_override_active=$forceTestnetMode; " +
                "old exchange orders still recovered, never silently cancelled."))
        val requiredWaves = CockpitDiagnostics.rows(chartReadingAudit)
            .filter { it.optString("interval") in setOf("1d","4h","1h","15m") }
        val requiredKeys = coreSymbols.flatMap { symbol ->
            listOf("1d","4h","1h","15m").map { frame -> symbol to frame }
        }
        val absentRequired=requiredKeys.filter { (symbol,frame) ->
            requiredWaves.count {
                it.optString("symbol")==symbol && it.optString("interval")==frame &&
                    it.optString("state")=="OBSERVED" &&
                    it.optInt("closed_candle_count")>=40 &&
                    it.optLong("as_of_close_ms")>0
            } != 1
        }
        val observedRequired=requiredKeys.size-absentRequired.size
        val missingDescription=absentRequired.take(10)
            .joinToString("; ") { (symbol,frame) -> "$symbol/$frame" }
            .ifBlank { "none" } +
            if(absentRequired.size>10) "; plus ${absentRequired.size-10}" else ""
        tests.put(JSONObject().put("id","WAVE-04").put("domain","strategy")
            .put("name","Собственные закрытые свечи D1/H4/H1/M15 для всех ${coreSymbols.size} пар")
            .put("severity", when {
                requiredWaves.size != requiredKeys.size -> "NOT_VERIFIED"
                absentRequired.isEmpty() -> "PASS"
                else -> "WARNING"
            }).put("detail","Closed causal frames: $observedRequired/${requiredKeys.size}; " +
                "missing/underfilled: $missingDescription. " +
                "M15 is optional CONTEXT for initial TC2 H1 entries, not an invented entry requirement; " +
                "PASS proves data availability, not correct nested wave degree, book figures or accuracy."))
        val historyEvidence=williamsDurableHistoryEvidence(
            statusSnapshot,coreSymbols.toList(),durableBackfillFrames)
        tests.put(JSONObject().put("id","WAVE-ARCHIVE-01").put("domain","strategy")
            .put("name","Исторический архив и причинное воспроизведение волн")
            .put("severity",historyEvidence.getString("severity"))
            .put("detail",historyEvidence.getString("detail")))
        val stopAuditResult = runCatching { auditStore.recentStopTrailDecisionEvents(20) }
        val auditRows = stopAuditResult.getOrNull()?.length() ?: 0
        tests.put(JSONObject().put("id","EXE-SL-AUDIT").put("domain","execution")
            .put("name","Долговременный журнал решений по переносу SL")
            .put("severity",when {
                stopAuditResult.isFailure -> "FAIL"
                auditRows==0 -> "NOT_VERIFIED"
                else -> "PASS"
            }).put("detail","SQLite stop-trail audit readable=${stopAuditResult.isSuccess}; " +
                "recent_events=$auditRows; full source candles and signed outcomes are exported to ZIP; " +
                "the absence of records alone does NOT prove a STOP was missing."))
        // Snapshot races occur during BOTH safe pre-submit H1 rejection and
        // legitimate exchange-acknowledged pending STOP orders. Never guess
        // whether an order exists from coordinator state alone. A mixed-time
        // read remains fail-closed until the next signed reconciliation.
        val coordinatorStateAtEnd=futuresCampaignCoordinator.state.name
        val coordinatorStateAtStart=coordinatorSnapshot.optString("state","UNKNOWN")
        val concurrentCoordinatorTransition=coordinatorStateAtStart!=coordinatorStateAtEnd
        val transitionSeverity=diagnosticCoordinatorTransitionSeverity(
            coordinatorStateAtStart, coordinatorStateAtEnd,
            coordinatorSnapshot.optBoolean("reconciliation_running",false),
            coordinatorSnapshot.optString("blocker",""))
        if(concurrentCoordinatorTransition) {
            tests.put(JSONObject().put("id","DIAG-STATE-RACE")
                .put("domain","runtime")
                .put("name","Состояние Futures изменилось во время диагностики")
                .put("severity",transitionSeverity)
                .put("detail","Coordinator at snapshot=$coordinatorStateAtStart; " +
                    "at diagnostic end=$coordinatorStateAtEnd. " +
                    (if(transitionSeverity=="NOT_VERIFIED")
                        "Background signed reconciliation finished while the read-only diagnostics ran. " +
                        "This is an expected mixed-time snapshot, not proof of a new crash or missing STOP. "
                    else
                        "Unverified coordinator transition; may involve a real pending entry, fill or STOP change. ") +
                    "No new entry authority is inferred: diagnostic gate stays blocked for mixed-time data. " +
                    "Never assume exchange orders are absent or cancel them from " +
                    "this diagnostic. Obtain fresh signed positions, conditional " +
                    "orders and STOP proof before changing execution blocks."))
        }
        val unresolvedChecks = JSONArray().apply {
            for (test in CockpitDiagnostics.rows(tests)) {
                val severity = test.optString("severity")
                if (severity in setOf("FAIL", "WARNING", "WARN", "NOT_VERIFIED")) {
                    put(JSONObject()
                        .put("id", test.optString("id", test.optString("name")))
                        .put("domain", test.optString("domain"))
                        .put("severity", severity)
                        .put("name", test.optString("name")))
                }
            }
        }
        val checkedSummary = CockpitDiagnostics.summary(tests)
        val failedTests = checkedSummary.optInt("failed_test_count")
        val warningTests = checkedSummary.optInt("warning_test_count")
        val diagnosticOverall = if (consistencyFindings.isNotEmpty()) "FAIL" else checkedSummary.optString("overall")
        // This is a forensic read-only picture, NOT an authorization source.
        // The exchange coordinator can change state while JSON is built.
        val gateReadyAtReport = !concurrentCoordinatorTransition && executionReady()
        val gateReasonsAtReport = williamsDiagnosticGateReasons(
            executionBlockers(), concurrentCoordinatorTransition, gateReadyAtReport
        )
        // One deterministic read-only cross-core graph. No REST I/O, no
        // SQLite queries, no JSON duplication of bulky research diaries.
        // Built from the captured copies, not a second live status request.
        val chainAudit=WilliamsDiagnosticChainAudit.build(
            statusSnapshot,coordinatorSnapshot,scannerEvidenceSnapshot,tests,
            observedAtMs, timelineSnapshot,
            nonAtomic=concurrentCoordinatorTransition)
        val exposureCountAtReport=statusSnapshot.optJSONArray("futures_positions")?.length() ?: 0
        // The 4.64.14 phone ZIP proves settings.decision_traces is byte-for-
        // byte identical to status.decision_traces (~5.74 MB each). Construct
        // settings WITHOUT even allocating that duplicate tree. Retain all
        // safety, leverage, TC2 and Demo fields and the full forensic original
        // in signal_decision_history.json (status copy is deliberately deduplicated).
        val configurationSnapshot=diagnosticSettings()
        val sanitizedConfiguration=williamsDiagnosticConfigurationSnapshot(configurationSnapshot)
        // Build the immutable exit evidence exactly ONCE for both the phone
        // diagnostic and book-reasoning audit. Re-parsing JSON here previously
        // doubled potentially large allocations near an observed OOM incident.
        val tc2RecentExits=WilliamsTc2RecentExitForensics.summarize(
            statusSnapshot.optJSONArray("trade_observations"))
        val completedDiagnosticReport=JSONObject()
            .put("runtime", "standalone")
            .put("created_at_ms", observedAtMs)
            .put("created_at", java.time.Instant.ofEpochMilli(observedAtMs).toString())
            .put("cockpit_readiness", cockpitReadiness)
            .put("event_timeline", timelineSnapshot)
            .put("entry_failure_forensics", WilliamsEntryFailureForensics.summarize(
                timelineSnapshot, observedAtMs,
                WilliamsEntryFailureForensics.lastObservedPackageUpdateAt(
                    statusSnapshot.optJSONObject("android_runtime")
                        ?.optJSONObject("continuity")?.optJSONArray("events"), observedAtMs)))
            .put("futures_fill_stop_timing",fillStopTiming)
            .put("tc2_recent_exit_forensics",tc2RecentExits)
            .put("tc2_book_exit_hierarchy",WilliamsTc2ExitHierarchyLens.assess(
                scannerEvidenceSnapshot,tc2RecentExits,observedAtMs))
            .put("four_book_full_chapter_coverage",WilliamsFourBookCurriculum.assess(
                scannerEvidenceSnapshot,observedAtMs))
            .put("book_causal_understanding", WilliamsBookCausalUnderstanding.assess(
                scannerEvidenceSnapshot,tc2RecentExits,observedAtMs))
            .put("signed_position_stop_join",signedStopJoin)
            .put("runtime_resource_diagnostics",resourceDiagnostics)
            .put("event_compaction", auditStore.cockpitReconciliationCompaction())
            .put("last_incident", auditStore.lastCockpitIncident() ?: JSONObject.NULL)
            .put("sqlite_health", sqliteHealth)
            .put("futures_intent_shadow_parity",intentShadow)
            .put("unified_strategy_evidence", unifiedEvidence)
            // Full on-device historical research diary, accessible in ZIP
            // even if the scanner/UI candidate list is currently empty.
            .put("observer_paper_history",JSONObject().apply {
                for(symbol in coreSymbols.sorted()) {
                    put(symbol,JSONObject().apply {
                        for(source in listOf(williamsNtdProfile,williamsCourseProfile,WILLIAMS_TC1_OBSERVER)) {
                            val journal=runCatching {
                                val key=if(source==WILLIAMS_TC1_OBSERVER) williamsTc1ObserverKey(symbol)
                                    else williamsObserverPaperKey(symbol,source)
                                executionStore.readState(key)?.let { JSONObject(it) }
                            }.getOrNull()
                            put(source,journal ?: JSONObject().put("status","NOT_YET_OBSERVED")
                                .put("can_place_orders",false))
                        }
                    })
                }
            })
            .put("tc2_senior_exit_regime_research",JSONObject().apply {
                for(symbol in coreSymbols.sorted()) {
                    val context=runCatching { executionStore.readState("tc2_exit_regime_"+symbol)
                        ?.let { JSONObject(it) } }.getOrNull()
                    val shadow=runCatching { executionStore.readState("tc2_exit_shadow_ab_"+symbol)
                        ?.let { JSONObject(it) } }.getOrNull()
                    put(symbol,JSONObject()
                        .put("last_context",context ?: JSONObject().put("status","NO_OBSERVED_OPPOSITE_EXIT"))
                        .put("paper_book_vs_context",shadow ?: JSONObject().put("status","NO_PROSPECTIVE_SAMPLES"))
                        .put("can_place_orders",false).put("can_close",false))
                }
            })
            .put("observer_paper_archive",JSONObject().apply {
                for(symbol in coreSymbols.sorted()) put(symbol,JSONObject().apply {
                    for(source in listOf(williamsNtdProfile,williamsCourseProfile,WILLIAMS_TC1_OBSERVER)) {
                        val data=runCatching {
                            // Only a bounded preview belongs in the in-memory
                            // report. The COMPLETE append-only observer
                            // history is exported separately as streamed
                            // observer_paper_full_history.ndjson in the ZIP.
                            // 500 rows × 45 symbol/source pairs duplicated
                            // megabytes of Java heap during Android diagnostics.
                            observerPaperArchive.snapshot(symbol,source,50)
                        }.getOrElse { failure ->
                            JSONObject().put("status","OBSERVER_ARCHIVE_UNAVAILABLE")
                                .put("error_type",failure.javaClass.simpleName)
                                .put("can_place_orders",false)
                        }
                        put(source,data)
                    }
                })
            })
            .put("diagnostic_chain_audit",chainAudit)
            .put("scanner_snapshot", scannerEvidenceSnapshot)
            .put("chart_reading_audit", chartReadingAudit)
            .put("durable_history_evidence",historyEvidence)
            .put("tc1_zero_point_audit", tc1ZeroPointAudit)
            .put("book_rule_coverage", bookRuleCoverage)
            .put("signal_decision_history",decisionTraceSnapshot(fullHistory=true))
            .put("device_local_api", "in-process://williams-runtime")
            .put("binance_testnet", true)
            .put("exchange_market", "USDⓈ-M_FUTURES_REQUIRED")
            .put("futures_execution_adapter_ready", futuresExecutionAdapterReady)
            .put("futures_campaign_coordinator", coordinatorSnapshot)
            .put("status", statusSnapshot)
            .put("settings", configurationSnapshot)
            .put("system_info", JSONObject()
                .put("runtime", "standalone")
                .put("app_version", BuildConfig.VERSION_NAME)
                .put("source_revision", BuildConfig.SOURCE_REVISION)
                .put("android_sdk", android.os.Build.VERSION.SDK_INT)
                .put("device_model", android.os.Build.MODEL)
                .put("manufacturer", android.os.Build.MANUFACTURER))
            .put("configuration_sanitized", sanitizedConfiguration)
            .put("tests", tests)
            .put("self_tests", tests)
            .put("diagnostic_findings", JSONArray(consistencyFindings))
            .put("unresolved_diagnostic_checks", unresolvedChecks)
            .put("diagnostic_triage",williamsDiagnosticTriage(tests,
                gateReadyAtReport &&
                    cockpitReadiness.optBoolean("new_entries_allowed") &&
                    consistencyFindings.isEmpty() && failedTests==0,
                livePositionCount=exposureCountAtReport))
            .put("diagnostic_summary", JSONObject()
                .put("overall", diagnosticOverall)
                .put("snapshot_non_atomic_coordinator_transition",concurrentCoordinatorTransition)
                .put("coordinator_state_at_diagnostic_end",coordinatorStateAtEnd)
                .put("finding_count", consistencyFindings.size)
                .put("unresolved_check_count", unresolvedChecks.length())
                .put("finding_count_scope", "INTERNAL_CONTRACT_CONTRADICTIONS_ONLY")
                .put("failed_test_count", failedTests)
                .put("warning_test_count", warningTests)
                .put("not_verified_test_count", checkedSummary.optInt("not_verified_test_count"))
                .put("passed_test_count", checkedSummary.optInt("passed_test_count"))
                .put("execution_allowed",gateReadyAtReport &&
                    cockpitReadiness.optBoolean("new_entries_allowed") &&
                    consistencyFindings.isEmpty() && failedTests == 0)
                .put("top_level_runtime_state", statusSnapshot.optString("state", "UNKNOWN"))
                .put("contract_runtime_state", statusSnapshot.optJSONObject("execution_state_contract")
                    ?.optString("state", "UNKNOWN") ?: "UNKNOWN")
                .put("coordinator_state", coordinatorSnapshot.optString("state", "UNKNOWN"))
                .put("coordinator_blocker", coordinatorSnapshot.optString("blocker", "")))
            .put("diagnostic_contract_version", CockpitDiagnostics.VERSION)
            .put("execution_gate", JSONObject()
                .put("scope", "TECHNICAL_EXECUTION_DOOR_ONLY")
                .put("queue_depth", executionGate.queueDepth())
                .put("peak_queue_depth", executionGate.peakQueueDepth())
                .put("oldest_wait_ms", executionGate.oldestWaitMs())
                .put("account_door_reserved", executionGate.isReserved(FUTURES_EXECUTION_DOOR_KEY))
                .put("snapshot_non_atomic",concurrentCoordinatorTransition)
                .put("new_entries_allowed", gateReadyAtReport &&
                    cockpitReadiness.optBoolean("new_entries_allowed"))
                .put("ready",gateReadyAtReport)
                .put("reasons",JSONArray(gateReasonsAtReport))
                .put("degraded_channels", JSONArray().apply {
                    if (!marketSocketConnected) put("market_ws")
                    if (!userStreamConnected || userStreamSyncRequired) put("user_ws")
                }))
            .put("watchdog", JSONObject()
                .put("scanner_stalled", scanning && scanLastProgressAt > 0L &&
                    System.currentTimeMillis() - scanLastProgressAt > 60_000L)
                .put("scanner_progress_age_ms",
                    if (scanLastProgressAt == 0L) 0L else System.currentTimeMillis() - scanLastProgressAt)
                .put("history_state", historyState)
                .put("history_last_error", historyLastError ?: JSONObject.NULL)
                .put("runtime_generation", runtimeGeneration)
                .put("self_heal_count", selfHealCount)
                .put("last_self_heal_at", lastSelfHealMs)
                .put("history_active_tasks", activeHistoryTasks.size))
        // 34+ MB full JSON graphs can increase heap usage AFTER the early
        // Runtime status memory sample. Measure again only after the heavy
        // research/paper/decision report exists, without forced GC or extra
        // JSON serialization. Preserve original read-only report object.
        val javaHeapRuntime=Runtime.getRuntime()
        val postBuildHeap=WilliamsDiagnosticResourceHealth.heap(JSONObject()
            .put("java_heap_used_bytes",
                (javaHeapRuntime.totalMemory()-javaHeapRuntime.freeMemory()).coerceAtLeast(0L))
            .put("java_heap_committed_bytes",javaHeapRuntime.totalMemory())
            .put("java_heap_limit_bytes",javaHeapRuntime.maxMemory())
            .put("native_heap_allocated_bytes",android.os.Debug.getNativeHeapAllocatedSize()))
        resourceDiagnostics.put("post_report_build_heap",postBuildHeap)
        return completedDiagnosticReport
    }

    fun selfHeal(): JSONObject {
        val before = status(fast = true)
        val actions = JSONArray()

        // A kill latch is never cleared automatically, but it must not disable
        // safe monitoring. Start feeds/history in a no-entry mode so diagnostics and
        // position protection can recover while all new entries stay blocked.
        if (killLatched) {
            actions.put("blocked_by_kill_switch")
            if (!running) {
                val safeStart = runCatching { start() }.getOrElse {
                    JSONObject().put("started", false)
                        .put("blocker", it.message ?: it.javaClass.simpleName)
                }
                if (safeStart.optBoolean("started", false)) {
                    actions.put("safe_monitoring_started_under_kill_switch")
                } else if (safeStart.optString("reason") != "already_running") {
                    actions.put("safe_monitoring_start_blocked")
                    actions.put("startup_blocker:" + safeStart.optString("blocker", "unknown"))
                }
            }
            if (running && !historyReady && !historyWarmupRunning) {
                historyState = "RECOVERY_REQUESTED"
                warmCoreHistoryAsync(runtimeGeneration)
                actions.put("futures_history_reload_requested")
            }
            if (running) repairStaleMarketStreams()
            val after = status(fast = true)
            return JSONObject().put("changed", actions.length() > 1).put("safe_only", true)
                .put("actions", actions).put("execution_ready", false)
                .put("execution_blockers", JSONArray(executionBlockers()))
                .put("before", before).put("after", after)
        }

        // Recovering a stopped worker must actually restart it. START performs fresh
        // exchange position/order/protection reconciliation and validates the account.
        var startedHere = false
        if (!running) {
            if (reconcileRequired) {
                val recovery = runCatching { recover() }.getOrElse {
                    JSONObject().put("recovered", false).put("blocker", it.message ?: it.javaClass.simpleName)
                }
                if (!recovery.optBoolean("recovered", false)) {
                    actions.put("blocked_by_exchange_reconciliation")
                    val after = status(fast = true)
                    return JSONObject().put("changed", false).put("safe_only", true)
                        .put("actions", actions).put("runtime_recovery", recovery)
                        .put("execution_ready", false)
                        .put("execution_blockers", JSONArray(executionBlockers()))
                        .put("before", before).put("after", after)
                }
                actions.put("futures_exchange_reconciliation")
            }
            val started = runCatching { start() }.getOrElse {
                JSONObject().put("started", false).put("blocker", it.message ?: it.javaClass.simpleName)
            }
            if (!started.optBoolean("started", false) && started.optString("reason") != "already_running") {
                actions.put("runtime_start_blocked")
                val after = status(fast = true)
                return JSONObject().put("changed", false).put("safe_only", true)
                    .put("actions", actions).put("runtime_start", started)
                    .put("execution_ready", executionReady())
                    .put("execution_blockers", JSONArray(executionBlockers()))
                    .put("before", before).put("after", after)
            }
            startedHere = started.optBoolean("started", false)
            if (startedHere) actions.put("runtime_started_after_exchange_reconciliation")
        }

        if (reconcileRequired) {
            actions.put("blocked_by_reconciliation")
            val after = status(fast = true)
            return JSONObject().put("changed", actions.length() > 0).put("safe_only", true)
                .put("actions", actions).put("execution_ready", executionReady())
                .put("execution_blockers", JSONArray(executionBlockers()))
                .put("before", before).put("after", after)
        }

        lastSelfHealMs = System.currentTimeMillis()
        selfHealCount++
        if (running) {
            if (!historyReady && !historyWarmupRunning) {
                historyState = "RECOVERY_REQUESTED"
                warmCoreHistoryAsync(runtimeGeneration)
                actions.put("futures_history_reload_requested")
            }
            if (!startedHere) {
                val attempt = runCatching {
                    reconcileFuturesThroughDoor(
                        "SELF_HEAL_RECONCILIATION",
                        allowStopped = true,
                        allowKillLatched = true
                    )
                }
                val reconciliation = attempt.getOrNull()
                if (attempt.isSuccess && reconciliation?.optBoolean("ok", false) == true) {
                    actions.put("futures_exchange_reconciliation")
                } else {
                    reconcileRequired = true
                    val persisted = persistSafetyFlag("reconcile_required", true)
                    val reason = when {
                        attempt.isFailure -> attempt.exceptionOrNull()?.message
                            ?: attempt.exceptionOrNull()?.javaClass?.simpleName
                            ?: "Futures reconciliation threw an unknown exception"
                        reconciliation != null -> reconciliation.optString(
                            "blocker", "Futures reconciliation returned not-ready"
                        )
                        else -> "Futures reconciliation returned no result"
                    }
                    lastError = if (persisted) reason else
                        "$reason; additionally failed to persist reconciliation latch"
                    stateMachine.force(TradingState.RECONCILE_REQUIRED, lastError ?: reason)
                    actions.put("futures_reconciliation_blocked")
                }
            }
            repairStaleMarketStreams()
            if (readOnlyH1Ready && !scanning && !paused) {
                requestScan()
                actions.put("futures_scanner_reconnect_requested")
            }
            if (paused) {
                // Self-heal shares the same single-flight monitor as the runtime worker.
                scheduleNativePositionManagement()
                actions.put("futures_position_monitor_scheduled")
            }
        }

        val after = status(fast = true)
        return JSONObject().put("changed", actions.length() > 0).put("safe_only", true)
            .put("actions", actions).put("execution_ready", executionReady())
            .put("execution_blockers", JSONArray(executionBlockers()))
            .put("before", before).put("after", after)
    }

    @Synchronized
    fun configureFuturesLeverage(payload: JSONObject): JSONObject {
        val next = FuturesLeverageSettings.fromJson(payload)
        // Keep the operator's chosen leverage. FuturesLeverageSettings
        // already validates the requested 1..125 range for all approved pairs.
        // Binance brackets and the margin available BEFORE liquidation or
        // the structural STOP are authoritative on every new order.
        val profile=payload.optString("strategy_profile",williamsProfile)
        // Persist the canonical 24/7 policy even for an older settings client.
        val nextTime=entryTimePolicy
        require(profile==williamsUnifiedProfile || williamsVerifiedNewRiskSource(profile)) {
            "Новые кампании: только TC2; остальные источники — наблюдение"
        }
        fun persist() {
            check(prefs.edit().putString("entry_time_policy_v1",nextTime.toJson().toString()).putString("williams_strategy_profile_v1",profile)
                .putString("williams_execution_policy_v2",WILLIAMS_EXECUTION_POLICY)
                .putString("futures_leverage_settings_v1", next.toJson().toString()).commit()) {
                "Не удалось сохранить настройки стратегии"
            }
            futuresLeverageSettings=next
            williamsProfile=profile
        }
        if(profile!=williamsProfile) futuresCampaignCoordinator.configureWhenFlat { persist() } else persist()
        runCatching { auditStore.recordCockpitEvent("LEVERAGE_SETTINGS", detail = next.toJson().toString()) }
        return JSONObject().put("saved", true).put("settings", next.toJson())
            .put("message", "Настройки сохранены для следующих входов; Binance подтвердит плечо перед ордером.")
    }

    fun settings(): JSONObject = buildSettings(includeDecisionTraces = true)

    // Diagnostics save the full decision history separately in signal_decision_history.json.
    // The ordinary app settings API remains unchanged for other UI callers.
    private fun diagnosticSettings(): JSONObject = buildSettings(includeDecisionTraces = false)

    private fun buildSettings(includeDecisionTraces: Boolean): JSONObject =
        JSONObject()
             .put("execution_policy",williamsExecutionPolicySnapshot()).put("strategy_profile",williamsProfile)
            .put("entry_time_policy",entryTimePolicy.toJson())
            .apply { if (includeDecisionTraces) put("decision_traces",decisionTraceSnapshot()) }
            .put("futures_leverage", futuresLeverageSettings.defaultLeverage)
            .put("futures_symbol_leverages", futuresLeverageSettings.resolvedJson())
            .put("futures_leverage_settings", futuresLeverageSettings.toJson())
            .put("new_entry_leverage_cap_x",MAX_CONFIGURED_FUTURES_LEVERAGE)
            .put("new_entry_leverage_compliant",futuresLeverageSettings.defaultLeverage in 1..MAX_CONFIGURED_FUTURES_LEVERAGE &&
                futuresLeverageSettings.symbolLeverages.values.all { it in 1..MAX_CONFIGURED_FUTURES_LEVERAGE })
            .put("new_entry_leverage_blocker",JSONObject.NULL)
            .put("new_entry_leverage_preflight","SIGNED_EXCHANGE_BRACKETS_AND_ISOLATED_STOP_BUFFER")
            .put("futures_margin_type", "ISOLATED")
            .put("futures_force_one_way", true)
            .put("version", BuildConfig.VERSION_NAME)
            .put("campaign_engine", campaignEngineEnabled)
            .put("campaign_execution_timeframe", campaignExecutionTimeframe)
            .put("campaign_entry_mode", WILLIAMS_BOOK_H1_ENTRY_MODE)
            .put("campaign_context_timeframe", "1h")
            .put("campaign_trigger_timeframe", "1h")
            .put("campaign_m15_confirmation_required", false)
            .put("campaign_fixed_take_profit", false)
            .put("campaign_entry_execution", "USD_M_FUTURES_TESTNET_COORDINATOR")
            .put("campaign_risk_limit_pct", campaignRiskLimitPct)
            .put("campaign_initial_risk_pct", williamsTc2InitialUnitRisk(campaignInitialRiskPct,campaignRiskLimitPct,maxRiskPerTradePct))
            .put("campaign_initial_risk_cap_pct", campaignInitialRiskPct)
            .put("campaign_quantity_policy", WILLIAMS_TC2_PYRAMID_POLICY)
            .put("campaign_quantity_policy_scope", "NEW_AUTOMATED_TC2_CAMPAIGNS_ACTUAL_FIRST_FILL")
            .put("campaign_add_on_risk_cap_pct", campaignAddRiskCapPct)
            .put("campaign_trail_bars", campaignTrailBars)
            .put("symbol", primarySymbol)
            .put("interval", interval)
            // Legacy fixed-size/percentage stops are not used by the Futures campaign.
            // Expose neutral values so diagnostics cannot imply 95% sizing or a fixed TP.
            .put("position_fraction", 0.0)
            .put("stop_loss_pct", 0.0)
            .put("take_profit_pct", 0.0)
            .put("legacy_spot_settings_active", false)
            .put("position_sizing_model", "STRUCTURAL_STOP_RISK_BUDGET")
            .put("protective_stop_model", "TC2_3_OR_5_CLOSED_H1_BARS_AND_CONFIRMED_FRACTAL_NO_BREAKEVEN")
            .put("poll_seconds", 10)
            .put("scan_mode", "adaptive_parallel_cached")
            .put("wave_timeframes", analysisFrames.joinToString(","))
            .put("realtime_multi_timeframe_stream", false)
            .put("market_stream_connected", marketSocketConnected)
            .put("core_symbols", coreSymbols.joinToString(","))
            .put("full_history_wave_analysis", false)
            .put("history_retention_candles", 6000)
            .put("full_history_base_timeframe", "1h")
            .put("startup_history_frames", startupFrames.joinToString(","))
            .put("testnet_live_execution", executionReady())
            .put("futures_execution_adapter_ready", futuresExecutionAdapterReady)
            .put("execution_block_reason", "Entries require reconciled Futures account, fresh H1 market data, risk approval, and exchange-confirmed protection")
            .put("risk_per_trade_pct", maxRiskPerTradePct)
            .put("max_daily_loss_pct", futuresDailyLossLimitPct)
            .put("max_trades_per_day", JSONObject.NULL)
            .put("max_trades_per_day_policy", "NO_FIXED_COUNT_CAP; entries remain subject to campaign risk, daily loss, and Execution Gate")
            .put("max_consecutive_losses", 3)
            .put("cooldown_minutes", 0) // No unapproved auto-pause after a win or two losses
            .put("min_risk_reward", 1.5)
            .put("atr_period", 14)
            .put("max_atr_pct", 0.08)
            .put("max_spread_pct", 0.0015)
            .put("require_htf_confirmation", true)
            .put("htf_interval", "4h")
            .put("strategy_name", "Williams Profitunity Conservative")
            .put("standalone", true)
            .put("execution_enabled", executionReady())
            .put("max_scan_symbols", maxScanSymbols)
            .put("scanner_universe", scannerUniverseLabel)
            .put("liquidity_preselect", maxScanSymbols)
            .put("deep_wave_targets", waveTopN)
            .put("scanner_strategy", "liquidity -> base -> deep MTF/Waves -> risk -> score")
            .put("wave_top_n", waveTopN)
            .put("trade_journal", true)
            .put("trade_journal_max_rows", 500)
}
