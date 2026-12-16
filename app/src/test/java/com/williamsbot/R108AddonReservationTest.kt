package com.williamsbot
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
class R108AddonReservationTest {
    private fun entry(id:String)=JSONObject().put("client_id",id).put("intent_role","ENTRY").put("campaign_status","ENTRY_PENDING").put("risk_quote_usdt","10")
    private fun child(status:String)=entry("child").put("intent_role","ADD_ON").put("entry_client_id","owner").put("order_status",status)
    private fun rows(c:JSONObject)=JSONArray().put(entry("owner")).put(entry("next")).put(c)
    private fun assertRetained(c:JSONObject) {
        val all=rows(c)
        assertEquals(2,futuresCampaignRiskRows(all.getJSONObject(0),all).size)
        assertEquals("QUOTE_RISK_LEDGER_PORTFOLIO_CAP",futuresQuoteRiskTransportBlocker(all,"next","4900".toBigDecimal()))
    }
    @Test fun missingTerminalExecutionIsNotZero() = assertRetained(child("CANCELED"))
    @Test fun negativeTerminalExecutionIsNotZero() = assertRetained(child("EXPIRED").put("executed_qty","-0.01"))
    @Test fun finishedConditionalIsNotZeroProof() = assertRetained(child("FINISHED").put("executed_qty","0"))
    @Test fun contradictoryCumulativeFillRetained() = assertRetained(child("CANCELED").put("executed_qty","0").put("actual_entry_executed_qty","0.1"))
    @Test fun priorPartialRetained() = assertRetained(child("CANCELED").put("executed_qty","0").put("cancel_prior_order_status","PARTIALLY_FILLED"))
    @Test fun malformedCumulativeFillRetained() = assertRetained(child("CANCELED").put("executed_qty","bad"))
    @Test fun explicitConsistentZeroStillReleases() {
        val all=rows(child("CANCELED").put("executed_qty","0").put("actual_entry_executed_qty","0"))
        assertEquals(1,futuresCampaignRiskRows(all.getJSONObject(0),all).size)
        assertNull(futuresQuoteRiskTransportBlocker(all,"next","4900".toBigDecimal()))
    }
    @Test fun orphanAdditionBlocksAdmission() {
        val all=rows(child("NEW").put("entry_client_id","missing").put("executed_qty","0"))
        assertEquals("QUOTE_RISK_LEDGER_RECONCILIATION_REQUIRED",futuresQuoteRiskTransportBlocker(all,"next","5000".toBigDecimal()))
    }
}
