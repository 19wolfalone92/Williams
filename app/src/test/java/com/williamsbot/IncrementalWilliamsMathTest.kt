package com.williamsbot

import org.junit.Assert.*
import org.junit.Test
import kotlin.random.Random
import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode

class IncrementalWilliamsMathTest {
    private val bars=Random(92).let { rng ->
        (1..800).map { i -> ClosedMedianBar(i*3600000L,100.0+rng.nextDouble(-12.0,12.0)) }
    }
    private fun full(input:List<ClosedMedianBar>):List<WilliamsMathPoint> {
        val median=input.map { it.median }
        // Independent direct-window oracle; never subtract rounded AO doubles.
        // Preserve the exact source high+low when available, rather than a rounded median.
        val source=input.map { bar ->
            if (bar.high == null) BigDecimal.valueOf(bar.median).multiply(BigDecimal.valueOf(2))
            else BigDecimal.valueOf(bar.high).add(BigDecimal.valueOf(requireNotNull(bar.low)))
        }
        val n=source.indices.map { i ->
            if(i<33) null else {
                val fast=source.subList(i-4,i+1).fold(BigDecimal.ZERO,BigDecimal::add)
                val slow=source.subList(i-33,i+1).fold(BigDecimal.ZERO,BigDecimal::add)
                fast.multiply(BigDecimal.valueOf(34)).subtract(slow.multiply(BigDecimal.valueOf(5)))
            }
        }
        val mc=MathContext(100,RoundingMode.HALF_EVEN)
        val ao=n.map { it?.divide(BigDecimal.valueOf(340),mc)?.toDouble() ?: Double.NaN }
        val ac=n.indices.map { i ->
            if(i<37) Double.NaN else {
                val total=n.subList(i-4,i+1).fold(BigDecimal.ZERO) { sum,v -> sum.add(requireNotNull(v)) }
                requireNotNull(n[i]).multiply(BigDecimal.valueOf(5)).subtract(total)
                    .divide(BigDecimal.valueOf(1700),mc).toDouble()
            }
        }
        val jaw=shiftAlligatorForDisplay(smmaSeededValues(median,13),8)
        val teeth=shiftAlligatorForDisplay(smmaSeededValues(median,8),5)
        val lips=shiftAlligatorForDisplay(smmaSeededValues(median,5),3)
        return median.indices.map { WilliamsMathPoint(ao[it],ac[it],jaw[it],teeth[it],lips[it]) }
    }
    @Test fun unchangedWindowDoesNoMoreMathAndAppendOnlyComputesNewBars() {
        val state=IncrementalWilliamsMath()
        val initial=bars.take(150)
        assertEquals(full(initial),state.update("BTC:1h",initial))
        assertEquals(150L,state.appendedPoints)
        assertEquals(full(initial),state.update("BTC:1h",initial.toList()))
        assertEquals(150L,state.appendedPoints)
        assertEquals(full(bars),state.update("BTC:1h",bars))
        assertEquals(800L,state.appendedPoints)
        assertEquals(1L,state.rebuilds)
        assertEquals(full(bars),IncrementalWilliamsMath().update("BTC:1h",bars))
    }
    @Test fun historicalCorrectionAndShiftedSeedRebuildWithoutDrift() {
        val state=IncrementalWilliamsMath()
        state.update("BTC:1h",bars)
        val corrected=bars.mapIndexed { i,b -> if(i==31) b.copy(median=b.median+3.5) else b }
        val correctedPoints=full(corrected)
        assertEquals(correctedPoints,state.update("BTC:1h",corrected))
        assertEquals(correctedPoints.drop(1),state.update("BTC:1h",corrected.drop(1)))
        assertEquals(2L,state.rebuilds)
    }

    @Test fun slidingWindowAppendsOnlyNewBarsAndKeepsTheOriginalRecursiveSeed() {
        val state=IncrementalWilliamsMath()
        val initial=bars.take(400)
        assertEquals(full(initial),state.update("BTC:1h",initial))
        val all=bars.take(401)
        val nextWindow=all.takeLast(400)
        assertEquals(full(all).takeLast(400),state.update("BTC:1h",nextWindow))
        assertEquals(1L,state.rebuilds)
        assertEquals(401L,state.appendedPoints)

        val allAgain=bars.take(402)
        assertEquals(full(allAgain).takeLast(400),
            state.update("BTC:1h",allAgain.takeLast(400)))
        assertEquals(1L,state.rebuilds)
        assertEquals(402L,state.appendedPoints)
    }

    @Test fun smallerViewportDoesNotDiscardTheLiveAccumulator() {
        val state=IncrementalWilliamsMath()
        val initial=bars.take(400)
        val fullInitial=state.update("BTC:1h",initial)
        assertEquals(fullInitial.takeLast(150),state.update("BTC:1h",initial.takeLast(150)))
        assertEquals(1L,state.rebuilds)

        val all=bars.take(401)
        assertEquals(full(all).takeLast(150),
            state.update("BTC:1h",all.takeLast(150)))
        assertEquals(1L,state.rebuilds)
        assertEquals(401L,state.appendedPoints)
    }

    @Test fun seedIdentitySurvivesWindowSlideAndChangesOnHistoricalRebuild() {
        val state=IncrementalWilliamsMath()
        val initial=bars.take(400)
        state.update("BTC:1h:seed=0",initial)
        val originalSeed=state.seedOpenMs
        assertEquals(initial.first().openMs,originalSeed)

        val slid=bars.take(401).takeLast(400)
        state.update("BTC:1h:seed=0",slid)
        assertEquals(originalSeed,state.seedOpenMs)

        state.update("BTC:1h:seed=1",slid)
        assertEquals(slid.first().openMs,state.seedOpenMs)
    }

    @Test fun r49FiveHundredBarsConvergeAlligatorSeedButTwoHundredTwentyDoNotForJaw() {
        val history = (1..1000).map { ClosedMedianBar(it * 3_600_000L, 100_000.0) } +
            (1001..1220).map { ClosedMedianBar(it * 3_600_000L, 0.0) }
        val reference = full(history).last()
        val warm500 = full(history.takeLast(WILLIAMS_ALLIGATOR_WARMUP_BARS)).last()
        val warm220 = full(history.takeLast(220)).last()
        assertTrue(kotlin.math.abs(reference.jaw!! - warm500.jaw!!) <= 1e-8)
        assertTrue(kotlin.math.abs(reference.teeth!! - warm500.teeth!!) <= 1e-8)
        assertTrue(kotlin.math.abs(reference.lips!! - warm500.lips!!) <= 1e-8)
        assertTrue(kotlin.math.abs(reference.jaw!! - warm220.jaw!!) > 1e-8)
    }

    @Test fun durableCheckpointPreservesAlligatorAndAoAcAcrossRestartAndSlidingWindow() {
        val state=IncrementalWilliamsMath()
        val key="BTC:1h:seed=0"
        state.update(key,bars.take(400))
        val expected=full(bars)
        val restored=IncrementalWilliamsMath()
        assertTrue(restored.restore(key,requireNotNull(state.checkpoint())))
        assertEquals(0L,restored.appendedPoints)
        assertEquals(expected.take(401).takeLast(400),
            restored.update(key,bars.take(401).takeLast(400)))
        assertEquals(1L,restored.appendedPoints)
        assertEquals(bars.first().openMs,restored.seedOpenMs)
        val another=IncrementalWilliamsMath()
        assertTrue(another.restore(key,requireNotNull(restored.checkpoint())))
        assertEquals(expected.take(402).takeLast(400),
            another.update(key,bars.take(402).takeLast(400)))
        assertEquals(1L,another.appendedPoints)
    }

    @Test fun checkpointRestartParityAcrossApprovedUniverseAndFiveFrames() {
        val frames=mapOf("1d" to 86_400_000L,"4h" to 14_400_000L,
            "1h" to 3_600_000L,"15m" to 900_000L,"5m" to 300_000L)
        val symbols=APPROVED_FUTURES_SYMBOLS
        assertEquals(15,symbols.size)
        var verified=0
        for((si,symbol) in symbols.withIndex()) for((frame,ms) in frames) {
            val rng=Random(si*17+frame.hashCode())
            val data=(1..900).map { n ->
                ClosedMedianBar(n*ms,1.0+si*100.0+rng.nextDouble(0.0,100.0))
            }
            val reference=full(data)
            val key="$symbol:$frame:seed=0"
            var state=IncrementalWilliamsMath()
            assertEquals(reference.take(500),state.update(key,data.take(500)))
            for(end in listOf(501,577,638,711,900)) {
                val recovered=IncrementalWilliamsMath()
                assertTrue(recovered.restore(key,requireNotNull(state.checkpoint())))
                assertEquals(reference.take(end).takeLast(500),
                    recovered.update(key,data.take(end).takeLast(500)))
                assertEquals(data.first().openMs,recovered.seedOpenMs)
                state=recovered
            }
            verified++
        }
        assertEquals(75,verified)
    }

    @Test fun damagedOrDifferentSeedCheckpointCannotReplaceLiveMath() {
        val state=IncrementalWilliamsMath()
        val key="BTC:1h:seed=0"
        val initial=state.update(key,bars.take(400))
        val bytes=requireNotNull(state.checkpoint())
        val damaged=bytes.clone().apply { this[lastIndex]=(this[lastIndex].toInt() xor 1).toByte() }
        assertFalse(state.restore(key,damaged))
        assertFalse(state.restore("BTC:1h:seed=1",bytes))
        assertFalse(state.restore(key,bytes.copyOf(30)))
        assertEquals(initial,state.update(key,bars.take(400)))
        assertEquals(400L,state.appendedPoints)
        val corrected=bars.take(400).mapIndexed { i,b -> if(i==100) b.copy(median=b.median+2.0) else b }
        assertEquals(full(corrected),state.update("BTC:1h:seed=1",corrected))
    }

    @Test fun flatPricesDoNotInventAoColourOrCrossing() {
        val flat=(1..100).map { ClosedMedianBar(it*3600000L,0.1) }
        assertEquals(full(flat),IncrementalWilliamsMath().update("FLAT:1h",flat))
    }

    @Test fun exactSourceHighLowOracleAndRestart() {
        val source=(1..120).map { i ->
            val high=1.0021+(i%17)*0.0001
            val low=0.9999+(i%11)*0.0001
            ClosedMedianBar(i*3600000L,(high+low)/2.0,high,low)
        }
        val key="SOURCE:1h"
        val state=IncrementalWilliamsMath()
        assertEquals(full(source.take(100)),state.update(key,source.take(100)))
        val restored=IncrementalWilliamsMath()
        assertTrue(restored.restore(key,requireNotNull(state.checkpoint())))
        assertEquals(full(source).takeLast(100),restored.update(key,source.takeLast(100)))
    }

}
