package com.williamsbot

/** TC2 ch9: a divergent bar piercing the Alligator mouth is invalid (PDF128).
 * Angulation remains a declared numerical approximation of the visual rule. */
internal fun validWilliamsReversalBar(
    direction:String,bar:WilliamsWaveBar,previousExtreme:Double,mouth:List<Double>,angulation:Double
):Boolean {
    if (direction !in listOf("LONG","SHORT") || mouth.size!=3 ||
        (mouth+listOf(bar.o,bar.h,bar.l,bar.c,previousExtreme,angulation)).any { !it.isFinite() } ||
        minOf(bar.o,bar.l,bar.c)<=0 || bar.h<=bar.l || bar.h<maxOf(bar.o,bar.c) ||
        bar.l>minOf(bar.o,bar.c) || angulation<=0) return false
    // TC2 PDF122 (figures 9.1/9.2): close must be strictly INSIDE the
    // upper/lower half. An exact midrange close proves neither reversal.
    // A strict comparison on received decimal prices, not a binary64 sum
    // (44 historical midpoint counterexamples). No market-distance filter.
    val half=java.math.BigDecimal.valueOf(bar.c).multiply(java.math.BigDecimal.valueOf(2L))
        .compareTo(java.math.BigDecimal.valueOf(bar.h).add(java.math.BigDecimal.valueOf(bar.l)))
    return if (direction=="LONG") bar.l<previousExtreme && half>0 && bar.h<mouth.min()
        else bar.h>previousExtreme && half<0 && bar.l>mouth.max()
}

internal data class WilliamsPendingFractal(
    val center:Int,val groupStart:Int,val confirmation:Int,val trigger:Double,val protective:Double,val currentTeeth:Double
)

/** Latest eligible confirmed fractal, rather than an ineligible newer one
 * masking an older still-pending level. Each plateau is one extremum group. */
internal fun selectWilliamsPendingFractal(
    direction:String,bars:List<WilliamsWaveBar>,teeth:List<Double>,tick:Double,
    requireSourceTickGrid:Boolean=true
):WilliamsPendingFractal? {
    if (direction !in listOf("LONG","SHORT") || bars.size<5 || teeth.size!=bars.size ||
        !tick.isFinite() || tick<=0 || !teeth.last().isFinite() || teeth.last()<=0 ||
        !validWilliamsEditionBars(bars) ||
        // The same selector also serves the legacy read-only M15
        // refinement. Demand consecutive REAL bars at their genuine
        // resolution (1h, 15m, 5m, ...), never assume a missing H1/M15
        // candle counts toward the two right-side fractal confirmations.
        bars[1].t-bars[0].t !in williamsWaveFrames.values ||
        bars.any { it.t<0L || it.t%(bars[1].t-bars[0].t)!=0L } ||
        bars.zipWithNext().any { (a,b) -> b.t-a.t!=bars[1].t-bars[0].t }) return null
    val long=direction=="LONG"
    fun extreme(i:Int)=if (long) bars[i].h else bars[i].l
    for (i in bars.lastIndex-2 downTo 2) {
        val p=extreme(i)
        if (!p.isFinite() || extreme(i+1)==p) continue
        var start=i
        var count=0
        var j=i-1
        while (j>=0 && count<2) {
            val value=extreme(j)
            if (value==p) { start=j;count=0 } // left flank before the WHOLE group
            else if (if (long) value<p else value>p) count++
            else break
            j--
        }
        // An equal pivot on the right neither confirms nor invalidates:
        // TC2 Fig 11.1(D) needs SIX bars if its fifth high equals
        // the central high. Search until the second strict right flank.
        var rightCount=0
        var next=i+1
        while(next in bars.indices && rightCount<2) {
            val v=extreme(next)
            if(v!=p) {
                if(if(long) v<p else v>p) rightCount++
                else break
            }
            next++
        }
        if(count<2 || rightCount<2) continue
        val confirmation=next-1
        // The SOURCE OHLC breakout must be exactly one Binance tick, not
        // a binary-double increment (e.g., BTC 79524.8+0.1).
        // SHORT scanning reflects the original exchange series around a
        // floating anchor. Mirrored OHLC may be OFF the Binance tick grid:
        // its geometry can be used as a candidate, never as order prices.
        // Only ORIGINAL exchange OHLC must pass exact tick validation.
        val trigger=williamsBookExactPriceTick(p,tick,above=long)
            ?: if(requireSourceTickGrid) continue else if(long) p+tick else p-tick
        // TC2 ch11 PDF pp.147-149 and NTD ch4: the live BREAKOUT level,
        // not the historic pivot extreme, must be beyond Teeth. Evaluate
        // the still-untriggered order against the current displaced red line.
        if (trigger<=0 || (if (long) trigger<=teeth.last() || bars.last().c>=trigger
                else trigger>=teeth.last() || bars.last().c<=trigger)) continue
        if ((confirmation..bars.lastIndex).any { if (long) bars[it].h>=trigger else bars[it].l<=trigger }) continue
        val stopStart=minOf(start,maxOf(0,confirmation-4))
        val opposite=if (long) (stopStart..confirmation).minOf { bars[it].l }
            else (stopStart..confirmation).maxOf { bars[it].h }
        val protective=williamsBookExactPriceTick(opposite,tick,above=!long)
            ?: if(requireSourceTickGrid) continue else if(long) opposite-tick else opposite+tick
        if (!protective.isFinite() || protective<=0 ||
            (if (long) protective>=trigger else protective<=trigger)) continue
        return WilliamsPendingFractal(i,start,confirmation,trigger,protective,teeth.last())
    }
    return null
}


/**
 * Trading Chaos 2nd ed., chapter 12 (PDF pp. 156-161):
 * when Super AO is the first presenting Wise Man, the initial protective
 * stop may be at the reversal base or, more conservatively, just beyond
 * the signal price bar. The three-to-five-bar rule describes SUBSEQUENT
 * trailing, not a mandatory initial stop window (PDF p.156, printed p.141).
 *
 * Choose the explicitly described signal-bar variant. Retain the third AO
 * bar as the original risk anchor even after later bars become available.
 */
internal fun williamsTc2SuperAoInitialStop(
    direction:String,bars:List<WilliamsWaveBar>,thirdAoBarIndex:Int,tick:Double,
    sourceExchangePrices:Boolean=true
):Double? {
    if(direction !in setOf("LONG","SHORT") ||
        thirdAoBarIndex !in bars.indices || !tick.isFinite() || tick<=0)
        return null
    val b=bars[thirdAoBarIndex]
    if(listOf(b.o,b.h,b.l,b.c).any { !it.isFinite() } ||
            minOf(b.o,b.l,b.c)<=0 ||
                b.h<b.l || b.h<maxOf(b.o,b.c) || b.l>minOf(b.o,b.c)
        ) return null
    // Original exchange bars own monetary tick arithmetic. A raw Double
    // subtraction can turn 86.15 into 86.14999999999999, failing the exact
    // tick-grid predicate or losing a tick during downward rounding.
    // Mirrored bars are geometry only; shortCampaignSignals rederives their
    // executable price from the original exchange candle.
    if(sourceExchangePrices)
        return exactTc2WiseManPriceBarLevels(direction,b,tick)?.protective
    val price=if(direction=="LONG") b.l-tick else b.h+tick
    if(!price.isFinite() || price<=0) return null
    return price
}


/** The SHORT WM3 candidate is detected on mirrored OHLC, but executable
 * prices must be derived from the ORIGINAL exchange candles. Floating-point
 * reflection can shift a perfectly valid tick by ~1 ulp, and a later floor()
 * then loses an entire tick (observed on BTCUSDT/ETHUSDT 2026-10-26).
 *
 * The mirrored series has NO price-setting authority. All inputs are known
 * closed H1 source bars, including two confirmed right-hand fractal bars.
 * TC2 ch.11: sell at the source pivot LOW minus exactly one exchange tick;
 * protective stop is beyond the highest HIGH in the selector's 3-5-bar
 * confirmation window (or the complete extended same-price plateau).
 */
internal data class Tc2ShortFractalSourceLevels(
    val trigger: Double,
    val protective: Double,
    val pivotLow: Double,
    val stopWindowHigh: Double
)

internal fun exactTc2ShortFractalLevels(
    bars: List<WilliamsWaveBar>,
    centerAtMs: Long,
    groupStartAtMs: Long,
    confirmationAtMs: Long,
    tick: Double
): Tc2ShortFractalSourceLevels? {
    if (bars.size < 5 || !tick.isFinite() || tick <= 0.0 ||
        centerAtMs < 0L || groupStartAtMs < 0L || confirmationAtMs < 0L) return null
    fun uniqueIndex(at: Long): Int {
        val matches = bars.indices.filter { bars[it].t == at }
        return if (matches.size == 1) matches.single() else -1
    }
    val center = uniqueIndex(centerAtMs)
    val groupStart = uniqueIndex(groupStartAtMs)
    val confirmation = uniqueIndex(confirmationAtMs)
    if (center < 2 || groupStart < 0 || groupStart > center ||
        confirmation < center + 2 || confirmation !in bars.indices) return null
    if (bars.take(confirmation + 1).zipWithNext().any { (a, b) -> b.t <= a.t }) return null
    // Never turn a caller-provided later/guessed confirmation into a valid
    // source trigger; validate the complete causally known fractal geometry.
    if (confirmedWilliamsEditionFractals(bars.take(confirmation + 1)).none { f ->
            f.kind=="LOW" && f.center==center && f.groupStart==groupStart &&
                f.confirmation==confirmation
        }) return null
    // Identical to selectWilliamsPendingFractal: preserve a long plateau
    // when it stretches further left than the ordinary five-bar window.
    val stopStart = minOf(groupStart, maxOf(0, confirmation - 4))
    val window = bars.subList(stopStart, confirmation + 1)
    if (window.any { !it.h.isFinite() || !it.l.isFinite() ||
            it.h < it.l || it.l <= 0.0 }) return null
    val pivot = bars[center].l
    val highest = window.maxOf { it.h }
    // If the original exchange prices are not on the tick grid, do NOT
    // silently fabricate a nearby rule-compliant execution price.
    if (!ExecutionMath.isMultiple(pivot, tick) ||
        !ExecutionMath.isMultiple(highest, tick)) return null
    val step = ExecutionMath.decimal(tick)
    val trigger = ExecutionMath.decimal(pivot).subtract(step).toDouble()
    val protective = ExecutionMath.decimal(highest).add(step).toDouble()
    if (!trigger.isFinite() || !protective.isFinite() ||
        trigger <= 0.0 || protective <= trigger ||
        !ExecutionMath.isMultiple(trigger, tick) ||
        !ExecutionMath.isMultiple(protective, tick)) return null
    return Tc2ShortFractalSourceLevels(trigger, protective, pivot, highest)
}

/** TC2 chapters 9-10, Russian PDF pp.125,132,137,139.
 * WM1 and WM2 set the stop-entry exactly one exchange tick beyond the
 * signal price bar. The initial protective stop uses its opposite extreme.
 * No reflected/derived Double price is allowed to determine that tick.
 * This is source price evidence, NOT authorization to enter a position.
 */
internal data class Tc2WiseManPriceBarLevels(
    val trigger: Double, val protective: Double,
    val sourceHigh: Double, val sourceLow: Double
)

internal fun exactTc2WiseManPriceBarLevels(
    direction: String,
    bar: WilliamsWaveBar,
    tick: Double
): Tc2WiseManPriceBarLevels? {
    if(direction !in setOf("LONG","SHORT") || !tick.isFinite() || tick<=0.0 ||
        bar.t<0L || listOf(bar.o,bar.h,bar.l,bar.c).any { !it.isFinite() || it<=0.0 } ||
        bar.l>minOf(bar.o,bar.c) || bar.h<maxOf(bar.o,bar.c) ||
        !ExecutionMath.isMultiple(bar.h,tick) || !ExecutionMath.isMultiple(bar.l,tick))
        return null
    val step=ExecutionMath.decimal(tick)
    val hi=ExecutionMath.decimal(bar.h)
    val lo=ExecutionMath.decimal(bar.l)
    val entry=if(direction=="LONG") hi.add(step) else lo.subtract(step)
    val stop=if(direction=="LONG") lo.subtract(step) else hi.add(step)
    val trigger=entry.toDouble()
    val protective=stop.toDouble()
    if(!trigger.isFinite() || !protective.isFinite() || trigger<=0.0 ||
        protective<=0.0 || (direction=="LONG" && protective>=trigger) ||
        (direction=="SHORT" && protective<=trigger) ||
        !ExecutionMath.isMultiple(trigger,tick) || !ExecutionMath.isMultiple(protective,tick))
        return null
    return Tc2WiseManPriceBarLevels(trigger,protective,bar.h,bar.l)
}

/** TC2 chapter 11, book-native LONG WM3 prices from confirmed original
 * exchange OHLC. Identical structural window/plateau to the selector.
 * Never infer monetary prices from an indicator line or mirrored series.
 */
internal data class Tc2LongFractalSourceLevels(
    val trigger:Double,val protective:Double,
    val pivotHigh:Double,val stopWindowLow:Double
)
internal fun exactTc2LongFractalLevels(
    bars:List<WilliamsWaveBar>,
    centerAtMs:Long,groupStartAtMs:Long,confirmationAtMs:Long,tick:Double
):Tc2LongFractalSourceLevels? {
    if(bars.size<5 || !tick.isFinite() || tick<=0.0 ||
        centerAtMs<0L || groupStartAtMs<0L || confirmationAtMs<0L) return null
    fun index(at:Long):Int {
        val matched=bars.indices.filter { bars[it].t==at }
        return if(matched.size==1) matched.single() else -1
    }
    val center=index(centerAtMs)
    val groupStart=index(groupStartAtMs)
    val confirmation=index(confirmationAtMs)
    if(center<2 || groupStart<0 || groupStart>center ||
        confirmation<center+2 || confirmation !in bars.indices ||
        bars.take(confirmation+1).zipWithNext().any { (a,b)->b.t<=a.t }) return null
    if(confirmedWilliamsEditionFractals(bars.take(confirmation+1)).none { f ->
            f.kind=="HIGH" && f.center==center && f.groupStart==groupStart &&
                f.confirmation==confirmation
        }) return null
    val first=minOf(groupStart,maxOf(0,confirmation-4))
    val window=bars.subList(first,confirmation+1)
    if(window.any { !it.h.isFinite() || !it.l.isFinite() ||
        it.l<=0.0 || it.h<it.l }) return null
    val pivot=bars[center].h
    val lowest=window.minOf { it.l }
    if(!ExecutionMath.isMultiple(pivot,tick) ||
        !ExecutionMath.isMultiple(lowest,tick)) return null
    val step=ExecutionMath.decimal(tick)
    val entry=ExecutionMath.decimal(pivot).add(step).toDouble()
    val stop=ExecutionMath.decimal(lowest).subtract(step).toDouble()
    if(!entry.isFinite() || !stop.isFinite() || stop<=0.0 || stop>=entry ||
        !ExecutionMath.isMultiple(entry,tick) ||
        !ExecutionMath.isMultiple(stop,tick)) return null
    return Tc2LongFractalSourceLevels(entry,stop,pivot,lowest)
}
