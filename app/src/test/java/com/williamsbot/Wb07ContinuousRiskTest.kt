package com.williamsbot

import org.junit.Assert.*
import org.junit.Test
import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal

/** New targeted red/green tests; the existing exchange interceptor never uses network. */
class Wb07ContinuousRiskTest {
    @Test fun pendingOnlyPortfolioMustFenceOnFreshEquityDeclineAndRestart() {
        val direction=NativeFuturesCampaignCoordinator.Direction.LONG
        val exchange=CoordinatorTestExchange(direction)
        exchange.r88QuoteUniverse=BinanceUsdMFuturesTestnetAdapter.APPROVED_SYMBOLS.sorted()
        val journal=SettlementTestStore()
        val coordinator=NativeFuturesCampaignCoordinator(journal) { exchange.adapter() }
        assertTrue(coordinator.reconcile().toString(),coordinator.status().getBoolean("ready_for_new_entry"))
        for (symbol in listOf("BTCUSDT","ETHUSDT","SOLUSDT")) {
            val result=coordinator.submitPendingEntry(NativeFuturesCampaignCoordinator.EntryPlan(symbol,direction,
                NativeFuturesCampaignCoordinator.EntryKind.STOP,"1","101","95","W2E_WB07_$symbol",0.002))
            assertTrue(result.toString(),result.getBoolean("accepted"))
        }
        val original=coordinator.intentsSnapshot()
        val amounts=(0 until original.length()).map { futuresQuoteRiskDecimal(original.getJSONObject(it))!! }
        assertEquals(0,amounts.fold(BigDecimal.ZERO,BigDecimal::add).compareTo(BigDecimal("60")))
        val clean=coordinator.reconcile()
        assertTrue(clean.toString(),clean.getBoolean("ok"))
        val before=exchange.requests.count { it.method=="POST" || it.method=="DELETE" }
        exchange.accountTransform={ a -> a.put("totalMarginBalance","9999.9999")
            .put("totalWalletBalance","9999.9999").put("availableBalance","9999.9999") }
        val observed=coordinator.reconcile()
        println("WB07_PENDING_EQUITY_OBSERVATION=$observed")
        assertEquals(before,exchange.requests.count { it.method=="POST" || it.method=="DELETE" })
        assertFalse("positive monetary excess must fence reconciliation: $observed",observed.getBoolean("ok"))
        assertTrue(observed.getBoolean("actual_risk_audit_blocked"))
        assertFalse(coordinator.status().getBoolean("ready_for_new_entry"))
        val restarted=NativeFuturesCampaignCoordinator(journal) { exchange.adapter() }
        assertFalse(restarted.reconcile().getBoolean("ok"))
        assertFalse(restarted.status().getBoolean("ready_for_new_entry"))
        assertEquals(before,exchange.requests.count { it.method=="POST" || it.method=="DELETE" })
    }

    @Test fun unknownAndDelayedEquityCannotReleaseReservationsAndFreshProofCanRecover() {
        var now=System.currentTimeMillis()
        val direction=NativeFuturesCampaignCoordinator.Direction.LONG
        val exchange=CoordinatorTestExchange(direction)
        exchange.r88QuoteUniverse=BinanceUsdMFuturesTestnetAdapter.APPROVED_SYMBOLS.sorted()
        val journal=SettlementTestStore()
        val coordinator=NativeFuturesCampaignCoordinator(journal,clock={ now }) { exchange.adapter() }
        assertTrue(coordinator.reconcile().getBoolean("ok"))
        for (symbol in listOf("BTCUSDT","ETHUSDT","SOLUSDT")) {
            val result=coordinator.submitPendingEntry(NativeFuturesCampaignCoordinator.EntryPlan(symbol,direction,
                NativeFuturesCampaignCoordinator.EntryKind.STOP,"1","101","95","W2E_WB07_UNKNOWN_$symbol",0.002))
            assertTrue(result.toString(),result.getBoolean("accepted"))
        }
        assertTrue(coordinator.reconcile().getBoolean("ok"))
        fun reserve()=coordinator.intentsSnapshot().let { rows ->
            (0 until rows.length()).map { futuresQuoteRiskDecimal(rows.getJSONObject(it))!! }.fold(BigDecimal.ZERO,BigDecimal::add)
        }
        val before=exchange.requests.count { it.method=="POST" || it.method=="DELETE" }
        val expected=reserve()
        fun mustRemainUnknown(observed:JSONObject) {
            assertFalse(observed.toString(),observed.getBoolean("ok"))
            assertEquals("QUOTE_RISK_LEDGER_EQUITY_UNKNOWN",observed.optString("continuous_risk_blocker"))
            assertFalse(coordinator.status().getBoolean("ready_for_new_entry"))
            assertEquals(0,expected.compareTo(reserve()))
            assertEquals(before,exchange.requests.count { it.method=="POST" || it.method=="DELETE" })
        }
        exchange.accountTransform={ a -> a.apply { remove("totalMarginBalance") } }
        mustRemainUnknown(coordinator.reconcile())
        exchange.accountTransform={ a -> now+=31_000; a }
        mustRemainUnknown(coordinator.reconcile())
        exchange.accountTransform=null
        val recovered=coordinator.reconcile()
        assertTrue(recovered.toString(),recovered.getBoolean("ok"))
        assertEquals(0,expected.compareTo(reserve()))
        assertEquals(before,exchange.requests.count { it.method=="POST" || it.method=="DELETE" })
    }

    @Test fun strictPositiveExcessMustNotBeHiddenByPendingRemediationTolerance() {
        fun live(symbol:String) = JSONObject().put("symbol",symbol).put("intent_role","ENTRY")
            .put("campaign_status","OPEN_PROTECTED").put("protection_status","PROTECTED")
            .put("strategy_ownership_verified",true).put("actual_all_in_risk_pct","0.002")
            .put("risk_pct","0.002").put("risk_quote_usdt","20").put("actual_all_in_stop_loss_usdt","20").put("client_id","live-$symbol")
        val pending=JSONObject().put("symbol","XRPUSDT").put("intent_role","ENTRY")
            .put("campaign_status","ENTRY_PENDING").put("order_status","NEW").put("exchange_status","NEW")
            .put("strategy_ownership_verified",true).put("executed_qty","0")
            .put("risk_pct","0.0020000005").put("risk_quote_usdt","20.000005").put("client_id","pending-XRPUSDT").put("created_at_ms",200L)
        val positions=JSONArray().put(JSONObject().put("symbol","ETHUSDT").put("positionAmt","-0.499"))
            .put(JSONObject().put("symbol","SOLUSDT").put("positionAmt","-11.49"))
        val rows=JSONArray().put(live("ETHUSDT")).put(live("SOLUSDT")).put(pending)
        val decision=proposePendingRiskRemediation("ACTUAL_FUTURES_RISK_EXCEEDS_PORTFOLIO_CAP: verified",positions,rows,BigDecimal("10000"))
        println("WB07_PENDING_TOLERANCE_OBSERVATION=$decision")
        assertNotNull("positive decimal excess must not be hidden",decision)
        assertEquals("pending-XRPUSDT",decision!!.clientId)
    }
}
