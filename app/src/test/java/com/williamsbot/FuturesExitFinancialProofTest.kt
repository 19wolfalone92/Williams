package com.williamsbot

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Synthetic signed-observation fixtures; no adapter or exchange operations. */
internal object ExitProofFixture {
    val account="a".repeat(64)
    val otherAccount="b".repeat(64)
    data class Journal(val rows:JSONArray,val parent:JSONObject,val exit:JSONObject)
    fun journal(direction:String="LONG"):Journal {
        val parent=JSONObject().put("intent_role","ENTRY").put("symbol","BTCUSDT").put("client_id","entry-1")
            .put("direction",direction).put("created_at_ms",100L).put("campaign_status","OPEN_PROTECTED")
            .put("actual_entry_order_id","40").put("actual_entry_executed_qty","1")
            .put("entry_fill_observation_receipt",JSONObject().put("symbol","BTCUSDT").put("side",if(direction=="LONG")"BUY" else "SELL")
                .put("order_id","40").put("quantity","1").put("status","FILLED"))
        val exit=JSONObject().put("intent_role","EXIT").put("kind","MARKET_REDUCE_ONLY").put("symbol","BTCUSDT")
            .put("client_id","exit-1").put("entry_client_id","entry-1").put("direction",direction)
            .put("quantity","1").put("created_at_ms",200L).put("exit_financial_account",account)
            .put("exchange_status","SUBMISSION_UNKNOWN")
        return Journal(JSONArray().put(parent).put(exit),parent,exit)
    }
    fun order(j:Journal,status:String="CANCELED",q:String="0")=JSONObject()
        .put("symbol",j.exit.getString("symbol")).put("clientOrderId",j.exit.getString("client_id"))
        .put("side",if(j.exit.getString("direction")=="LONG")"SELL" else "BUY").put("orderId","41")
        .put("status",status).put("executedQty",q).put("origQty","1").put("positionSide","BOTH")
        .put("type","MARKET").put("reduceOnly",true)
    fun observe(j:Journal,status:String="CANCELED",q:String="0") {
        val r=FuturesExitFinancialProof.signedReceipt(j.rows,j.exit,order(j,status,q),account)
        j.exit.put("exit_financial_receipt",r).put("executed_qty",r.getString("quantity"))
            .put("exchange_order_id",r.getString("order_id")).put("order_status",r.getString("status"))
    }
    fun decision(j:Journal,acc:String=account,parent:Boolean=true,legacy:Boolean=false)=
        FuturesExitFinancialProof.decide(j.rows,j.exit,acc,{parent},{legacy})
    fun zero(direction:String="LONG")=journal(direction).also{observe(it)}
    fun trade(side:String,orderId:String,id:String,quantity:String):Map<String,String?> = linkedMapOf(
        "symbol" to "BTCUSDT","side" to side,"positionSide" to "BOTH","orderId" to orderId,
        "id" to id,"time" to "250","qty" to quantity,"price" to "100","commission" to "0.01",
        "commissionAsset" to "USDT","realizedPnl" to "0")
}

class FuturesExitFinancialProofTest {
    private fun unknown(j:ExitProofFixture.Journal) = assertEquals(ExitFinancialEvidenceKind.UNKNOWN,ExitProofFixture.decision(j).kind)
    @Test fun fullyScopedLongZeroIsOnlyFinancialExemption() { val j=ExitProofFixture.zero();val b=j.rows.toString();assertEquals(ExitFinancialEvidenceKind.NO_FILL,ExitProofFixture.decision(j).kind);assertEquals(b,j.rows.toString());assertFalse(j.exit.has("confirmed_flat_at_ms"));assertEquals("OPEN_PROTECTED",j.parent.getString("campaign_status")) }
    @Test fun fullyScopedShortZero() { assertEquals(ExitFinancialEvidenceKind.NO_FILL,ExitProofFixture.decision(ExitProofFixture.zero("SHORT")).kind) }
    @Test fun absentCurrentQuantity() { val j=ExitProofFixture.zero();j.exit.remove("executed_qty");unknown(j) }
    @Test fun blankTwoOrderIds() { val j=ExitProofFixture.zero();j.exit.put("exchange_order_id","");j.exit.getJSONObject("exit_financial_receipt").put("order_id","");unknown(j) }
    @Test fun wrongSide() { val j=ExitProofFixture.zero();j.exit.getJSONObject("exit_financial_receipt").put("side","BUY");unknown(j) }
    @Test fun statusDisagrees() { val j=ExitProofFixture.zero();j.exit.put("order_status","NEW");unknown(j) }
    @Test fun priorPartialAndZeroReceiptConflict() { val j=ExitProofFixture.zero();j.exit.put("executed_qty","0.1");unknown(j) }
    @Test fun flatAloneIsUnknown() { val j=ExitProofFixture.zero();j.exit.remove("exit_financial_receipt");j.exit.put("confirmed_flat_at_ms",300L);unknown(j) }
    @Test fun nonzeroReceiptAndZeroOwnerConflict() { val j=ExitProofFixture.zero();j.exit.getJSONObject("exit_financial_receipt").put("quantity","0.1");unknown(j) }
    @Test fun duplicateExitOwnerIdentity() { val j=ExitProofFixture.zero();j.rows.put(JSONObject(j.exit.toString()));unknown(j) }
    @Test fun duplicateParentIdentity() { val j=ExitProofFixture.zero();j.rows.put(JSONObject(j.parent.toString()));unknown(j) }
    @Test fun wrongParentId() { val j=ExitProofFixture.zero();j.exit.put("entry_client_id","other");unknown(j) }
    @Test fun wrongParentSymbol() { val j=ExitProofFixture.zero();j.parent.put("symbol","ETHUSDT");unknown(j) }
    @Test fun wrongParentDirection() { val j=ExitProofFixture.zero();j.parent.put("direction","SHORT");unknown(j) }
    @Test fun wrongGenerationTime() { val j=ExitProofFixture.zero();j.parent.put("created_at_ms",201L);unknown(j) }
    @Test fun conflictingActualChildOrderId() { val j=ExitProofFixture.zero();j.rows.put(JSONObject().put("intent_role","ADD_ON").put("symbol","BTCUSDT").put("client_id","add-1").put("entry_client_id","entry-1").put("actual_entry_order_id","41"));unknown(j) }
    @Test fun foreignAccount() { val j=ExitProofFixture.zero();assertEquals(ExitFinancialEvidenceKind.UNKNOWN,ExitProofFixture.decision(j,ExitProofFixture.otherAccount).kind) }
    @Test fun parentAccountUnproven() { val j=ExitProofFixture.zero();assertEquals(ExitFinancialEvidenceKind.UNKNOWN,ExitProofFixture.decision(j,parent=false).kind) }
    @Test fun legacyZeroCannotBeRetroactivelyBound() { val j=ExitProofFixture.zero();j.exit.remove("exit_financial_account");j.exit.getJSONObject("exit_financial_receipt").remove("account");unknown(j) }
    @Test fun fullReceiptSourceAndOriginalQtyRequired() { for(k in listOf("source","original_quantity","position_side","reduce_only","type","entry_client_id","entry_created_at_ms","exit_created_at_ms","account")){val j=ExitProofFixture.zero();j.exit.getJSONObject("exit_financial_receipt").remove(k);unknown(j)} }
    @Test fun signedOrderShapeRequired() { for(k in listOf("origQty","positionSide","reduceOnly","type","side","executedQty")){ val j=ExitProofFixture.journal();val order=ExitProofFixture.order(j);order.remove(k);val b=j.rows.toString();assertTrue(runCatching{FuturesExitFinancialProof.signedReceipt(j.rows,j.exit,order,ExitProofFixture.account)}.isFailure);assertEquals(b,j.rows.toString()) } }
    @Test fun statusAndQuantityMustBeMonotonic() { val j=ExitProofFixture.journal();ExitProofFixture.observe(j,"PARTIALLY_FILLED","0.4");val b=j.rows.toString();for(q in listOf("0","0.2","1.1")){assertTrue(runCatching{FuturesExitFinancialProof.signedReceipt(j.rows,j.exit,ExitProofFixture.order(j,"CANCELED",q),ExitProofFixture.account)}.isFailure)};assertEquals(b,j.rows.toString()) }
    @Test fun terminalZeroLatePositiveIsConflict() { val j=ExitProofFixture.zero();val b=j.rows.toString();assertTrue(runCatching{FuturesExitFinancialProof.signedReceipt(j.rows,j.exit,ExitProofFixture.order(j,"FILLED","1"),ExitProofFixture.account)}.isFailure);assertEquals(b,j.rows.toString()) }
    @Test fun positiveCanceledIsTradePageNotNoFill() { val j=ExitProofFixture.journal();ExitProofFixture.observe(j,"PARTIALLY_FILLED","0.4");ExitProofFixture.observe(j,"CANCELED","0.4");val d=ExitProofFixture.decision(j);assertEquals(ExitFinancialEvidenceKind.TRADE_PAGE,d.kind);assertEquals("0.4",d.scope?.quantity) }
    @Test fun duplicateTerminalReceiptStableAfterJsonRestart() { val j=ExitProofFixture.zero();val rows=JSONArray(j.rows.toString());val r=ExitProofFixture.Journal(rows,rows.getJSONObject(0),rows.getJSONObject(1));val b=r.rows.toString();ExitProofFixture.observe(r);assertEquals(b,r.rows.toString());assertEquals(ExitFinancialEvidenceKind.NO_FILL,ExitProofFixture.decision(r).kind) }
    @Test fun priorBlockerSticky() { val j=ExitProofFixture.zero();j.exit.put("exit_financial_observation_blocker","CONFLICT");unknown(j) }
    @Test fun signedZeroDoesNotMeanNegativePost() { val j=ExitProofFixture.zero();assertEquals(ExitFinancialEvidenceKind.NO_FILL,ExitProofFixture.decision(j).kind);assertFalse(isDurableFuturesReduceOnlyRejection(j.exit)) }
    @Test fun negativePostDistinctAndConflictingReceiptRejected() { val j=ExitProofFixture.journal();j.exit.put("order_status","REJECTED").put("exchange_status","EXIT_TERMINAL_POSITION_OPEN").put("rejection_http_status",400).put("exchange_rejection_code",-2022).put("rejection_before_post_receipt",true).put("rejected_at_ms",250L);assertEquals(ExitFinancialEvidenceKind.NEGATIVE_POST,ExitProofFixture.decision(j).kind);j.exit.put("executed_qty","0.1");unknown(j) }
    @Test fun unboundLegacyPositiveRequiresExistingProof() { val j=ExitProofFixture.journal();j.exit.remove("exit_financial_account");ExitProofFixture.observe(j,"FILLED","1");unknown(j);assertEquals(ExitFinancialEvidenceKind.TRADE_PAGE,ExitProofFixture.decision(j,legacy=true).kind) }
    @Test fun sameTimestampWithoutJournalOrderIsUnknown() { val j=ExitProofFixture.zero();j.parent.put("created_at_ms",200L);val r=j.exit.getJSONObject("exit_financial_receipt");r.put("entry_created_at_ms",200L);val reordered=ExitProofFixture.Journal(JSONArray().put(j.exit).put(j.parent),j.parent,j.exit);unknown(reordered) }
    @Test fun generationChangedAfterObservationIsUnknown() { val j=ExitProofFixture.zero();j.parent.put("created_at_ms",150L);unknown(j) }
    @Test fun blankAccountIsNotLegacy() { val j=ExitProofFixture.journal();j.exit.remove("exit_financial_account");ExitProofFixture.observe(j,"FILLED","1");j.exit.put("exit_financial_account","");assertEquals(ExitFinancialEvidenceKind.UNKNOWN,ExitProofFixture.decision(j,legacy=true).kind) }
    @Test fun proofReadExceptionFailsClosed() { val j=ExitProofFixture.zero();assertEquals(ExitFinancialEvidenceKind.UNKNOWN,FuturesExitFinancialProof.decide(j.rows,j.exit,ExitProofFixture.account,{error("ledger unavailable")},{false}).kind) }
    @Test fun negativePostMarkerCannotBecomeSignedReceipt() { val j=ExitProofFixture.journal();j.exit.put("rejection_before_post_receipt",true);assertTrue(runCatching { FuturesExitFinancialProof.signedReceipt(j.rows,j.exit,ExitProofFixture.order(j),ExitProofFixture.account) }.isFailure) }

}
