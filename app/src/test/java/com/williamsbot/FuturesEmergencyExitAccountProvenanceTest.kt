package com.williamsbot

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Actual coordinator + deterministic exchange interceptor. No network, no
 * ledger seeding, no account fallback. A modeled order execution is the only
 * source of its trade page. */
class FuturesEmergencyExitAccountProvenanceTest {
    private val key=SettlementFixture.key
    private val finance=FUTURES_ENTRY_FINANCIAL_LEDGER_KEY
    private fun rows(s:SettlementTestStore)=JSONArray(s.readState(key))
    private fun owner(s:SettlementTestStore)=rows(s).getJSONObject(0)
    private fun risk(s:SettlementTestStore,e:CoordinatorTestExchange):Int {
        val v=FuturesReservationJournal.capture(s,key,s.readState(key)!!,e.adapter().entryFinancialAccountFingerprint())
        return futuresCampaignRiskRows(v.getJSONObject(0),v).size
    }
    private fun plan(d:NativeFuturesCampaignCoordinator.Direction)=NativeFuturesCampaignCoordinator.EntryPlan(
        "BTCUSDT",d,NativeFuturesCampaignCoordinator.EntryKind.STOP,"1",if(d.name=="LONG")"101" else "99",
        if(d.name=="LONG")"95" else "105","W2E_EXIT_PROV_${d.name}",0.002,leverage=2)
    private fun readbacks(e:CoordinatorTestExchange)=e.requests.filter { it.method=="GET" && it.url.encodedPath in
        setOf("/fapi/v1/userTrades","/fapi/v1/order","/fapi/v1/algoOrder","/fapi/v3/positionRisk","/fapi/v1/openOrders","/fapi/v1/openAlgoOrders") }.map {
        val p=CoordinatorTestExchange.params(it)
        JSONObject().put("path",it.url.encodedPath).put("signed",!p["signature"].isNullOrBlank())
            .put("order_id",p["orderId"].orEmpty()).put("client",(p["clientAlgoId"]?:p["origClientOrderId"]).orEmpty())
    }
    private fun report(label:String,s:SettlementTestStore,e:CoordinatorTestExchange,c:NativeFuturesCampaignCoordinator,out:JSONObject) {
        val all=rows(s);val o=all.getJSONObject(0);val exit=(0 until all.length()).map { all.getJSONObject(it) }.lastOrNull { it.optString("intent_role")=="EXIT" }
        val acc=e.adapter().entryFinancialAccountFingerprint()
        println("EXIT_PROVENANCE $label "+JSONObject().put("owner",o.optString("client_id"))
            .put("owner_account_matches",o.optString("entry_dispatch_account")==acc).put("generation",o.optLong("created_at_ms"))
            .put("owner_lifecycle",campaignLifecycleStatus(o)).put("entry_observation",o.optJSONObject("entry_fill_observation_receipt"))
            .put("parent_status",o.optString("conditional_parent_status")).put("owner_order_status",o.optString("order_status"))
            .put("exit_owner_generation_at_dispatch",exit?.optLong("exit_owner_generation_at_dispatch"))
            .put("exit_owner_account_matches",exit?.optString("exit_owner_account_at_dispatch")==acc)
            .put("exit_receipt",exit?.optJSONObject("exit_financial_receipt"))
            .put("ledger_present",s.readState(finance)!=null).put("ledger_revision",s.readVersionedState(finance).revision)
            .put("journal_revision",s.readVersionedState(key).revision).put("rows",risk(s,e)).put("release_writes",s.successfulReleaseWrites)
            .put("ready",c.status().optBoolean("ready_for_new_entry")).put("post",e.posts("/fapi/v1/order"))
            .put("trade_fills",e.tradeFills).put("result",out))
    }
    private fun scenario(d:NativeFuturesCampaignCoordinator.Direction,kind:String,fault:String="") {
        val s=SettlementTestStore();val e=CoordinatorTestExchange(d);val c=NativeFuturesCampaignCoordinator(s){e.adapter()}
        assertTrue(c.reconcile().getBoolean("ok"));assertTrue(c.submitPendingEntry(plan(d)).getBoolean("accepted"))
        val account=e.adapter().entryFinancialAccountFingerprint();val gen=owner(s).getLong("created_at_ms")
        assertEquals(account,owner(s).getString("entry_dispatch_account"));assertTrue(gen>0)
        e.fill();e.orders.getValue("42").put("type","MARKET") // explicit signed standard child shape, not a financial page
        when(kind) {
            "NEVER" -> e.mark=if(d.name=="LONG")94.0 else 106.0
            "REJECTED" -> e.beforeRequest={r,p->if(r.method=="POST"&&r.url.encodedPath=="/fapi/v1/algoOrder"&&p["closePosition"]=="true") {
                e.mark=if(d.name=="LONG")94.0 else 106.0;e.rejectProtectionCode=-2021
            }}
            "PRECISION" -> e.rejectProtectionCode=-1111
        }
        val first=c.reconcile();assertFalse(first.toString(),first.optBoolean("ok"))
        if(kind=="PRECISION") assertFalse(c.reconcile().optBoolean("ok"))
        e.beforeRequest=null;e.rejectProtectionCode=null
        val before=owner(s);assertEquals("42",before.getString("actual_entry_order_id"));assertEquals("FILLED",before.getString("actual_entry_order_status"))
        assertEquals(account,before.getString("entry_dispatch_account"));assertEquals(gen,before.getLong("created_at_ms"))
        assertEquals(1,e.tradeFills.length());assertEquals(0,e.posts("/fapi/v1/order"))
        assertFalse(FuturesEntryFinancialLedger(s).proven(FuturesEntryFinancialLedger.Scope(account,"BTCUSDT",if(d.name=="LONG")"BUY" else "SELL",before.getString("client_id"),"42","1")))
        report("before_${kind}_$fault",s,e,c,first)
        val restarted=NativeFuturesCampaignCoordinator(s){e.adapter()};val rec=restarted.reconcile()
        val req=rec.getJSONArray("required_safety_exits").getJSONObject(0)
        assertEquals(if(kind=="NEVER")"NEVER_SUBMITTED_PROVEN" else "INITIAL_STOP_TRIGGER_REJECTED",req.getString("guard_origin"))
        if(fault in setOf("MISSING_ACCOUNT","WRONG_ACCOUNT")) {
            val a=rows(s);if(fault=="MISSING_ACCOUNT")a.getJSONObject(0).remove("entry_dispatch_account")
            else a.getJSONObject(0).put("entry_dispatch_account","b".repeat(64))
            assertTrue(s.writeState(key,a.toString()))
        }
        e.positionSnapshotTransform={a->if(a.length()==0) SettlementFixture.flat() else a}
        if(fault=="ENTRY_PAGE" || fault=="EXIT_PAGE") e.tradePageTransform={p,page->if(p["orderId"]==if(fault=="ENTRY_PAGE")"42" else "91") JSONArray() else page}
        if(fault=="MISSING_FLAT")e.positionSnapshotTransform=null
        val lost=fault in setOf("LOST_ACK","GENERATION","LOST_ACK_PAGE")
        if(lost)e.loseCloseReply=true
        if(fault=="LOST_ACK_PAGE") e.tradePageTransform={_,_->JSONArray()}
        val out=restarted.executeRequiredUnprotectedSafetyExit(req);report("exit_${kind}_$fault",s,e,restarted,out)
        assertEquals(1,e.posts("/fapi/v1/order"));assertEquals(0.0,e.quantity,0.0)
        assertEquals(2,e.tradeFills.length())
        if(lost) {
            assertFalse(out.optBoolean("ok"));assertEquals(1,risk(s,e));assertEquals(0,s.successfulReleaseWrites)
            if(fault=="GENERATION") {val a=rows(s);a.getJSONObject(0).put("created_at_ms",gen-1);assertTrue(s.writeState(key,a.toString()))}
            e.loseCloseReply=false
        } else {
            assertTrue(out.toString(),out.optBoolean("flat_confirmed"))
            if(fault.isNotEmpty()) {assertFalse(out.optBoolean("ok"));assertTrue(out.optBoolean("reduction_confirmed"));assertFalse(out.optBoolean("retry_permitted"))}
        }
        val after=NativeFuturesCampaignCoordinator(s){e.adapter()};val rr=after.reconcile();report("restart_${kind}_$fault",s,e,after,rr)
        assertFalse(after.executeRequiredUnprotectedSafetyExit(req).optBoolean("ok"));assertEquals(1,e.posts("/fapi/v1/order"))
        println("SIGNED_FIXTURE_READS "+JSONArray(readbacks(e)))
        val positive=fault.isEmpty()||fault=="LOST_ACK"
        if(positive) {
            assertEquals(0,risk(s,e));assertEquals(1,s.successfulReleaseWrites)
            val receipt=owner(s).getJSONObject(FuturesCampaignSettlement.KEY).toString()
            val x=rows(s).getJSONObject(1);assertEquals(gen,x.getJSONObject("exit_financial_receipt").getLong("entry_created_at_ms"))
            assertEquals(gen,x.getLong("exit_owner_generation_at_dispatch"));assertEquals(account,x.getString("exit_owner_account_at_dispatch"))
            assertEquals(account,x.getJSONObject("exit_financial_receipt").getString("account"))
            val reads=readbacks(e);assertTrue(reads.any{it.optString("path")=="/fapi/v1/userTrades"&&it.optString("order_id")=="42"&&it.optBoolean("signed")})
            assertTrue(reads.any{it.optString("path")=="/fapi/v1/userTrades"&&it.optString("order_id")=="91"&&it.optBoolean("signed")})
            val ledger=s.readState(finance)!!;assertTrue(s.writeState(finance,"{}"));assertEquals(1,risk(s,e));assertFalse(after.status().optBoolean("ready_for_new_entry"))
            assertEquals(receipt,owner(s).getJSONObject(FuturesCampaignSettlement.KEY).toString())
            assertTrue(s.writeState(finance,ledger));assertEquals(0,risk(s,e));assertEquals(receipt,owner(s).getJSONObject(FuturesCampaignSettlement.KEY).toString())
            assertEquals(1,s.successfulReleaseWrites)
        } else {
            assertEquals(1,risk(s,e));assertEquals(0,s.successfulReleaseWrites);assertFalse(after.status().optBoolean("ready_for_new_entry"))
        }
        assertEquals(1,e.posts("/fapi/v1/order"))
    }
    @Test fun neverSubmittedLong()=scenario(NativeFuturesCampaignCoordinator.Direction.LONG,"NEVER")
    @Test fun neverSubmittedShort()=scenario(NativeFuturesCampaignCoordinator.Direction.SHORT,"NEVER")
    @Test fun rejectedStopLong()=scenario(NativeFuturesCampaignCoordinator.Direction.LONG,"REJECTED")
    @Test fun rejectedStopShort()=scenario(NativeFuturesCampaignCoordinator.Direction.SHORT,"REJECTED")
    @Test fun precisionLong()=scenario(NativeFuturesCampaignCoordinator.Direction.LONG,"PRECISION")
    @Test fun precisionShort()=scenario(NativeFuturesCampaignCoordinator.Direction.SHORT,"PRECISION")
    @Test fun missingAccount()=scenario(NativeFuturesCampaignCoordinator.Direction.LONG,"NEVER","MISSING_ACCOUNT")
    @Test fun wrongAccount()=scenario(NativeFuturesCampaignCoordinator.Direction.SHORT,"NEVER","WRONG_ACCOUNT")
    @Test fun missingEntryPage()=scenario(NativeFuturesCampaignCoordinator.Direction.LONG,"NEVER","ENTRY_PAGE")
    @Test fun missingExitPage()=scenario(NativeFuturesCampaignCoordinator.Direction.SHORT,"NEVER","EXIT_PAGE")
    @Test fun missingExplicitFlat()=scenario(NativeFuturesCampaignCoordinator.Direction.LONG,"NEVER","MISSING_FLAT")
    @Test fun lostAckRecoversOnlyBySignedProof()=scenario(NativeFuturesCampaignCoordinator.Direction.SHORT,"NEVER","LOST_ACK")
    @Test fun conflictingGenerationAfterLostAck()=scenario(NativeFuturesCampaignCoordinator.Direction.LONG,"NEVER","GENERATION")
    @Test fun lostAckMissingPage()=scenario(NativeFuturesCampaignCoordinator.Direction.SHORT,"NEVER","LOST_ACK_PAGE")
}
