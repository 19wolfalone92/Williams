package com.williamsbot

/** Closed H1 readiness is deliberately independent of order admission and STOP supervision. */
internal fun scannerH1HistoryBlocker(candles: List<CandleN>, now: Long): String? {
    if (!canonicalAlligatorWarmupReady(candles.size)) return "H1_HISTORY_WARMUP_INSUFFICIENT"
    val hour = 3_600_000L
    if (now <= 0L || candles.any { !it.exchangeClosed || it.t <= 0L || it.t > now - hour })
        return "CLOSED_H1_HISTORY_NOT_PROVEN"
    if (candles.any { !validNativeCandle(it) }) return "H1_OHLC_UNVERIFIED"
    if (candles.any { it.t % hour != 0L } || candles.zipWithNext().any { (a,b) -> b.t - a.t != hour })
        return "H1_HISTORY_GAP"
    if (now - (candles.last().t + hour) >= hour) return "H1_SNAPSHOT_STALE"
    return null
}

/** At most one extra history request; keep the exact same 500-bar analysis window. */
internal fun loadScannerH1History(fetch: (Int) -> List<CandleN>, now: () -> Long): List<CandleN> {
    var candles = fetch(WILLIAMS_ALLIGATOR_WARMUP_BARS + 2)
    if (!canonicalAlligatorWarmupReady(candles.size)) candles = fetch(1000)
    val reason = scannerH1HistoryBlocker(candles, now())
    check(reason == null) { reason.orEmpty() }
    return candles
}

internal fun scannerH1FailureReason(failure: Throwable): String {
    val message = generateSequence(failure) { it.cause }.last().message.orEmpty()
    return listOf("H1_HISTORY_WARMUP_INSUFFICIENT", "H1_HISTORY_GAP", "H1_SNAPSHOT_STALE",
        "H1_OHLC_UNVERIFIED", "H1_HISTORY_UNVERIFIED", "CLOSED_H1_HISTORY_NOT_PROVEN")
        .firstOrNull { message.startsWith(it) } ?: "HISTORY_FETCH_FAILED"
}
