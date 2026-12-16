package com.williamsbot

internal const val WILLIAMS_H1_MS = 3_600_000L
internal val williamsWaveFrames = linkedMapOf(
    "1m" to 60_000L,"3m" to 180_000L,"5m" to 300_000L,
    "15m" to 900_000L, "30m" to 1_800_000L, "1h" to 3_600_000L,
    "2h" to 7_200_000L, "4h" to 14_400_000L, "6h" to 21_600_000L,
    "8h" to 28_800_000L, "12h" to 43_200_000L, "1d" to 86_400_000L,
    "1w" to 604_800_000L
)
internal data class WilliamsWaveBar(
    val t: Long, val o: Double, val h: Double, val l: Double, val c: Double, val v: Double = 0.0
)

internal fun closedWilliamsWaveBars(bars: List<WilliamsWaveBar>, frame: String, asOf: Long): List<WilliamsWaveBar> {
    val duration = requireNotNull(williamsWaveFrames[frame]) { "UNSUPPORTED_FRAME" }
    // Binance USD-M kline open times follow UTC interval grids. A shifted yet
    // contiguous series (e.g. 1h bars starting at 00:15) must not be treated
    // as native exchange history in H1/H4/D1 decisions or causal replay.
    // Binance 1w starts Monday 00:00 UTC; Unix epoch is Thursday, so its
    // calendar origin is Jan 5, 1970 rather than time zero.
    val utcOriginMs = if (frame == "1w") 4L * 86_400_000L else 0L
    val closed = bars.filter { it.t <= asOf - duration }
    require(closed.size >= 40) { "INSUFFICIENT_CLOSED_HISTORY" }
    for ((i, b) in closed.withIndex()) {
        require(b.t >= 0 && listOf(b.o, b.h, b.l, b.c, b.v).all { it.isFinite() } &&
            minOf(b.o, b.l, b.c) > 0 && b.h >= maxOf(b.o, b.c, b.l) &&
            b.l <= minOf(b.o, b.c) && b.v >= 0) { "INVALID_OHLCV" }
        require((b.t - utcOriginMs) % duration == 0L) { "OFF_UTC_INTERVAL_GRID" }
        require(i == 0 || b.t - closed[i-1].t == duration) { "GAPPED_OR_UNORDERED_HISTORY" }
    }
    // Never accept a missing entire closed bar as a valid wave observation.
    // Example: at 12:15 H4 needs 08:00-12:00 H4 fully closed;
    // the older 04:00-08:00 alone does NOT prove current H4 structure.
    require(asOf >= closed.last().t + duration &&
        asOf - (closed.last().t + duration) < duration) { "STALE_CLOSED_HISTORY" }
    return closed
}
