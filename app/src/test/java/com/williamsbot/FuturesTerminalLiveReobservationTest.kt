package com.williamsbot

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Local intercepted exchange; no real endpoints or financial settlement claim. */
class FuturesTerminalLiveReobservationTest {
    private fun probe(dir:NativeFuturesCampaignCoordinator.Direction, scenario:String) {
        val s=SettlementTestStore(); val e=CoordinatorTestExchange(dir)
        val c=NativeFuturesCampaignCoordinator(s){e.adapter()}; val key=SettlementFixture.key
        val cid="W2E_TERMLIVE_${dir.name}"
        val plan=NativeFuturesCampaignCoordinator.EntryPlan(e.symbol,dir,NativeFuturesCampaignCoordinator.EntryKind.STOP,"1",
            if(dir.name=="LONG") "101" else "99",if(dir.name=="LONG") "95" else "105",cid,0.002,leverage=2)
        fun saved()=JSONArray(s.readState(key)).getJSONObject(0)
        fun mutations()=e.requests.count{it.method in setOf("POST","DELETE") && it.url.encodedPath in setOf("/fapi/v1/algoOrder","/fapi/v1/order")}
        val reads=mutableListOf<String>()
        e.beforeRequest={r,p->if(r.method=="GET") reads+="${r.url.encodedPath}:${p["orderId"].orEmpty()}:${p["clientAlgoId"].orEmpty()}:signed=${!p["signature"].isNullOrBlank()}"}
        assertTrue(c.reconcile().getBoolean("ok"));assertTrue(c.submitPendingEntry(plan).getBoolean("accepted"))
        e.algos.values.single().put("algoStatus","CANCELED")
        assertFalse(c.cancelPendingEntries("R59_STALE_PENDING_STATE").getBoolean("ok"))
        assertEquals("CLOSED_OR_STOPPED",campaignLifecycleStatus(saved()));assertTrue(saved().optString("actual_entry_order_id").isBlank())
        val generation=saved().getLong("created_at_ms");val originalAccount=saved().getString("entry_dispatch_account")
        val base=mutations()
        e.fill(fraction=0.25,childClientId="CHILD_TERMLIVE_${dir.name}",pendingClientId=cid)
        val parent=e.algos.values.single();parent.put("algoStatus","CANCELED")
        val child=e.orders.getValue("42");child.put("type","MARKET").put("status","CANCELED")
        if(scenario=="WRONG_CHILD")child.put("orderId","43")
        if(scenario=="WRONG_ACCOUNT" || scenario=="OLD_GENERATION") {
            val a=JSONArray(s.readState(key));val o=a.getJSONObject(0)
            if(scenario=="WRONG_ACCOUNT")o.put("entry_dispatch_account","b".repeat(64))
            else a.put(JSONObject(o.toString()).put("client_id","NEWER_OWNER_TEST").put("created_at_ms",generation+1))
            assertTrue(s.writeState(key,a.toString()))
        }
        if(scenario=="NO_CHILD")parent.put("actualOrderId","")
        if(scenario=="ZERO")child.put("executedQty","0").put("avgPrice","0")
        if(scenario=="EXTERNAL_STOP")e.algos["5001"]=JSONObject().put("symbol",e.symbol).put("algoId","5001")
            .put("clientAlgoId","EXTERNAL_LIVE_STOP").put("algoStatus","NEW").put("orderType","STOP_MARKET")
            .put("algoType","CONDITIONAL").put("side",if(dir.name=="LONG")"SELL" else "BUY")
            .put("positionSide","BOTH").put("workingType","MARK_PRICE").put("priceProtect",false)
            .put("closePosition","true").put("reduceOnly","false").put("triggerPrice",if(dir.name=="LONG")"95" else "105")
        val positive=scenario in setOf("ABSENT_STOP","EXTERNAL_STOP","LATE_CONFLICT")
        repeat(2) { tick ->
            if(tick==1 && scenario=="LATE_CONFLICT") child.put("executedQty","0").put("avgPrice","0")
            reads.clear(); val restart=NativeFuturesCampaignCoordinator(s){e.adapter()}; val result=restart.reconcile()
            val view=FuturesReservationJournal.capture(s,key,s.readState(key)!!,e.adapter().entryFinancialAccountFingerprint())
            val latest=view.getJSONObject(0); val obs=result.optJSONArray("exchange_protection_observations")?:JSONArray()
            val protection=(0 until obs.length()).mapNotNull{obs.optJSONObject(it)}.single{it.optString("symbol")==e.symbol}
            val signedChild=reads.any{it.contains("/fapi/v1/order:42:")&&it.endsWith("signed=true")}
            println("LIVE_REOBSERVE "+JSONObject().put("scenario",scenario).put("direction",dir.name).put("tick",tick)
                .put("signed_child",signedChild).put("reads",JSONArray(reads)).put("owner",latest.optString("client_id"))
                .put("generation",latest.optLong("created_at_ms")).put("stored_child",latest.optString("actual_entry_order_id"))
                .put("stored_fill",latest.optString("actual_entry_executed_qty")).put("risk_rows",futuresCampaignRiskRows(latest,view).size)
                .put("release_writes",s.successfulReleaseWrites).put("ready",restart.status().optBoolean("ready_for_new_entry"))
                .put("new_mutations",mutations()-base).put("protection",protection).put("safety_exits",result.optJSONArray("required_safety_exits"))
                .put("result",result))
            assertFalse(restart.status().optBoolean("ready_for_new_entry"));assertEquals(0,s.successfulReleaseWrites);assertEquals(base,mutations())
            assertEquals(1,futuresCampaignRiskRows(latest,view).size);assertFalse(latest.has(FuturesCampaignSettlement.KEY))
            assertEquals(cid,latest.getString("client_id"));assertEquals(generation,latest.getLong("created_at_ms"));assertEquals("CLOSED_OR_STOPPED",campaignLifecycleStatus(latest))
            assertFalse(protection.optBoolean("strategy_ownership_verified"));assertFalse(protection.optBoolean("automatic_trailing_authorized"));assertEquals("OBSERVE_ONLY",protection.optString("management_mode"))
            assertEquals(0,result.optJSONArray("required_safety_exits")?.length() ?: -1)
            if(scenario=="EXTERNAL_STOP") {assertEquals("PROTECTED",protection.getString("supervisor_state"));assertEquals("EXTERNAL_PROTECTED",protection.getString("stop_proof"))}
            else {assertEquals("RECOVERY_REQUIRED",protection.getString("supervisor_state"));assertEquals("PROTECTION_UNKNOWN",protection.getString("stop_proof"))}
            if(positive) {assertTrue("fresh signed child missing",signedChild);assertEquals(originalAccount,latest.getString("entry_dispatch_account"));assertEquals("42",latest.getString("actual_entry_order_id"));assertEquals(0,"0.25".toBigDecimal().compareTo(latest.getString("actual_entry_executed_qty").toBigDecimal()))}
            else {assertTrue(latest.optString("actual_entry_order_id").isBlank());assertTrue(latest.optString("actual_entry_executed_qty").isBlank())}
        }
    }
    @Test fun liveLongAfterTerminal()=probe(NativeFuturesCampaignCoordinator.Direction.LONG,"ABSENT_STOP")
    @Test fun liveShortAfterTerminal()=probe(NativeFuturesCampaignCoordinator.Direction.SHORT,"ABSENT_STOP")
    @Test fun externalStopLong()=probe(NativeFuturesCampaignCoordinator.Direction.LONG,"EXTERNAL_STOP")
    @Test fun externalStopShort()=probe(NativeFuturesCampaignCoordinator.Direction.SHORT,"EXTERNAL_STOP")
    @Test fun conflictingZeroCannotErasePositive()=probe(NativeFuturesCampaignCoordinator.Direction.LONG,"LATE_CONFLICT")
    @Test fun wrongChild()=probe(NativeFuturesCampaignCoordinator.Direction.SHORT,"WRONG_CHILD")
    @Test fun wrongAccount()=probe(NativeFuturesCampaignCoordinator.Direction.LONG,"WRONG_ACCOUNT")
    @Test fun oldGeneration()=probe(NativeFuturesCampaignCoordinator.Direction.SHORT,"OLD_GENERATION")
    @Test fun missingChild()=probe(NativeFuturesCampaignCoordinator.Direction.LONG,"NO_CHILD")
    @Test fun zeroChildWithLivePosition()=probe(NativeFuturesCampaignCoordinator.Direction.SHORT,"ZERO")
}
