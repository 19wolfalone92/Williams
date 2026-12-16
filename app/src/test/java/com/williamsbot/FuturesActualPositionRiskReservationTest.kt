package com.williamsbot

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class FuturesActualPositionRiskReservationTest {
    @Test
    fun allowsSmallFillCostAdjustmentWhenBothCapsRemainSatisfied() {
        assertNull(
            actualRiskReservationAdjustmentBlocker(
                actualRiskPct = 0.00202,
                otherActiveRiskPcts = listOf(0.002, 0.001)
            )
        )
    }

    @Test
    fun blocksAdjustmentAbovePerEntryCap() {
        assertNotNull(
            actualRiskReservationAdjustmentBlocker(
                actualRiskPct = 0.00251,
                otherActiveRiskPcts = emptyList()
            )
        )
    }

    @Test
    fun blocksAdjustmentThatWouldExceedPortfolioCap() {
        assertNotNull(
            actualRiskReservationAdjustmentBlocker(
                actualRiskPct = 0.0022,
                otherActiveRiskPcts = listOf(0.002, 0.002)
            )
        )
    }

    @Test
    fun blocksAdjustmentWhenAnotherActiveReservationIsUnknown() {
        assertNotNull(
            actualRiskReservationAdjustmentBlocker(
                actualRiskPct = 0.00202,
                otherActiveRiskPcts = listOf(Double.NaN)
            )
        )
    }
    @Test
    fun entryCapRejectsAnyPositiveExcess() {
        assertNotNull(actualRiskReservationAdjustmentBlocker(0.0025000005, emptyList()))
        assertNull(actualRiskReservationAdjustmentBlocker(0.0025, emptyList()))
    }

    @Test
    fun portfolioCapRejectsAnyPositiveExcess() {
        assertNotNull(actualRiskReservationAdjustmentBlocker(0.0020000005, listOf(0.002, 0.002)))
        assertNull(actualRiskReservationAdjustmentBlocker(0.002, listOf(0.002, 0.002)))
    }
    @Test
    fun exactMonetaryAdjustmentChecksStoredQuoteAndSignedEquity() {
        fun bd(value: String) = value.toBigDecimal()
        assertNull(actualRiskReservationAdjustmentQuoteBlocker(bd("10"), listOf(bd("10"), bd("10")), bd("5000")))
        assertNotNull(actualRiskReservationAdjustmentQuoteBlocker(bd("10.0000000000000000001"), listOf(bd("10"), bd("10")), bd("5000")))
        assertNotNull(actualRiskReservationAdjustmentQuoteBlocker(bd("12.5000000000000000001"), emptyList(), bd("5000")))
        assertNotNull(actualRiskReservationAdjustmentQuoteBlocker(bd("10"), listOf(bd("10"), bd("10")), bd("4999.9999999999999999")))
        assertNotNull(actualRiskReservationAdjustmentQuoteBlocker(bd("10"), listOf(null), bd("5000")))
        assertNotNull(actualRiskReservationAdjustmentQuoteBlocker(bd("10"), emptyList(), null))
    }
    @Test
    fun actualFilledPositionHasNoPositiveMonetaryTolerance() {
        val boundary=assessActualFuturesPositionRisk("LONG",1.0,100.0,99.0,540.0,0.0025)
        assertNull(boundary.blocker)
        val excess=assessActualFuturesPositionRisk("LONG",1.0000000001,100.0,99.0,540.0,0.0025)
        assertNotNull(excess.blocker)
        assertNotNull(actualRiskReservationAdjustmentQuoteBlocker(excess.exactAllInLossUsdt, emptyList(), "540".toBigDecimal()))
    }

    @Test
    fun actualAggregateRiskHasNoPositiveMonetaryTolerance() {
        assertNull(assessActualFuturesCampaignRisk("LONG",1.0,100.0,99.0,225.0,0.006).blocker)
        assertNotNull(assessActualFuturesCampaignRisk("LONG",1.0000000001,100.0,99.0,225.0,0.006).blocker)
    }

    @Test
    fun signedDecimalsAndStoredReservationAreNotRebasedThroughDouble() {
        val exact=futuresActualRiskMoneyFromRaw("-1.0000000000000000001","100","101", "540".toBigDecimal(), "1.35".toBigDecimal())!!
        val check=assessActualFuturesPositionRisk("SHORT",1.0,100.0,101.0,540.0,0.0025,exactMoney=exact)
        assertNotNull(check.blocker)
        assertNotNull(actualRiskReservationAdjustmentQuoteBlocker(check.exactAllInLossUsdt, emptyList(), exact.equity))
        assertNull(futuresActualRiskMoneyFromRaw("NaN","100","101",exact.equity,exact.reservation))
        assertNull(futuresActualRiskMoneyFromRaw("1","100","101",exact.equity,null))
    }
}
