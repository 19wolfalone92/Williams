package com.williamsbot
internal val APPROVED_FUTURES_SYMBOLS = listOf(
    "BTCUSDT", "ETHUSDT", "BNBUSDT", "SOLUSDT", "XRPUSDT",
    "DOGEUSDT", "ADAUSDT", "LINKUSDT", "AVAXUSDT", "LTCUSDT",
    "SUIUSDT", "NEARUSDT", "DOTUSDT", "TRXUSDT", "BCHUSDT"
)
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


internal data class CandleN(val h:Double,val l:Double)
internal data class WilliamsWaveBar(val h:Double,val l:Double)
