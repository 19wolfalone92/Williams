package com.williamsbot

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class FuturesRuntimeReductionObservationTest {
    private fun response(direction:String,partial:Boolean):JSONObject {
        val q=if(partial)"0.70" else "1.0"
        return JSONObject().put("ok",false).put("reduction_confirmed",true).put("flat_confirmed",!partial)
            .put("reconcile_required",true).put("retry_permitted",false).put("settlement_status","UNKNOWN")
            .put("state","RECONCILE_REQUIRED").put("blocker","MISSING_FINANCIAL_PAGE")
            .put("order",JSONObject().put("symbol","BTCUSDT").put("clientOrderId","W2X_OBSERVATION")
                .put("orderId","91").put("side",if(direction=="LONG")"SELL" else "BUY").put("positionSide","BOTH")
                .put("status","FILLED").put("type","MARKET").put("reduceOnly",true).put("executedQty",q).put("origQty",q))
            .apply { if(partial) put("partial_reduction",true).put("remaining_qty","0.30") }
    }
    private fun classify(r:JSONObject,dir:String="LONG",partial:Boolean=true,id:String="W2X_OBSERVATION",before:String=if(dir=="LONG")"1" else "-1") =
        runtimeConfirmedReductionPendingSettlement(r,"BTCUSDT",dir,id,if(partial)"0.7" else "1",before,partial)
    @Test fun exactConfirmedFullAndPartialAreReportingOnly() {
        for(dir in listOf("LONG","SHORT")) for(partial in listOf(false,true)) {
            val r=response(dir,partial);val original=r.toString();val detail=checkNotNull(classify(r,dir,partial))
            assertTrue(detail.contains("settlement=UNKNOWN"));assertTrue(detail.contains("retry_permitted=false"));assertEquals(original,r.toString())
        }
    }
    @Test fun staleClientAndPositionSnapshotRejected() {
        assertNull(classify(response("LONG",true),id="W2X_NEW_CALL"));assertNull(classify(response("LONG",true),before="0.8"))
        assertNull(classify(response("SHORT",true),dir="SHORT",before="1"))
    }
    @Test fun missingOrConflictingOutcomeFlagsStayUnknown() {
        for(k in listOf("ok","reduction_confirmed","flat_confirmed","reconcile_required","retry_permitted","settlement_status","state","partial_reduction","remaining_qty","order")) {
            val r=response("LONG",true);r.remove(k);assertNull(k,classify(r))
        }
        assertNull(classify(response("LONG",true).put("reduction_confirmed","true")))
        assertNull(classify(response("LONG",true).put("retry_permitted",true)))
        assertNull(classify(response("LONG",true).put("settlement_status","PROVEN")))
    }
    @Test fun mismatchedOrderIdentityOrPartialFillStayUnknown() {
        for((k,v) in mapOf("symbol" to "ETHUSDT","clientOrderId" to "OLD","orderId" to "0","side" to "BUY",
            "positionSide" to "LONG","status" to "PARTIALLY_FILLED","type" to "LIMIT","reduceOnly" to "false","executedQty" to "0.6","origQty" to "0.6")) {
            val r=response("LONG",true);r.getJSONObject("order").put(k,v);assertNull(k,classify(r))
        }
        assertNull(classify(response("LONG",true).put("remaining_qty","0.299")))
        assertNull(classify(response("LONG",true).put("remaining_qty","0")))
        assertNull(classify(response("LONG",false).put("partial_reduction","unknown"),partial=false))
        assertNull(classify(response("LONG",false).put("remaining_qty","0.1"),partial=false))
    }
}
