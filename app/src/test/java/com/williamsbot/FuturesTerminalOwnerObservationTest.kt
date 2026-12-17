package com.williamsbot

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Local intercepted exchange + guarded versioned Store only. No live credentials,
 * no external requests, no fabricated financial pages in the journal. */
class FuturesTerminalOwnerObservationTest {
    private val key=SettlementFixture.key
    private fun plan(dir:NativeFuturesCampaignCoordinator.Direction) = NativeFuturesCampaignCoordinator.EntryPlan(
        "BTCUSDT",dir,NativeFuturesCampaignCoordinator.EntryKind.STOP,"1",if(dir.name=="LONG")"101" else "99",
        if(dir.name=="LONG")"95" else "105","W2E_OWNER_OBS_${dir.name}",0.002,leverage=2)
    private fun owner(s:SettlementTestStore)=JSONArray(s.readState(key)).getJSONObject(0)
    private fun view(s:SettlementTestStore,e:CoordinatorTestExchange)=FuturesReservationJournal.capture(s,key,s.readState(key)!!,e.adapter().entryFinancialAccountFingerprint())
    private fun rows(s:SettlementTestStore,e:CoordinatorTestExchange):Int { val v=view(s,e);return futuresCampaignRiskRows(v.getJSONObject(0),v).size }
    private fun mutations(e:CoordinatorTestExchange)=e.requests.count{it.method in setOf("POST","DELETE") && it.url.encodedPath in setOf("/fapi/v1/order","/fapi/v1/algoOrder")}
    private fun report(label:String,s:SettlementTestStore,e:CoordinatorTestExchange,c:NativeFuturesCampaignCoordinator,result:JSONObject) {
        val r=owner(s);val v=view(s,e)
        println("OWNER_OBSERVATION $label "+JSONObject().put("generation",r.optLong("created_at_ms"))
            .put("account_matches",r.optString("entry_dispatch_account")==e.adapter().entryFinancialAccountFingerprint())
            .put("owner",r.optString("client_id")).put("parent",r.optString("exchange_order_id"))
            .put("order_status",r.optString("order_status")).put("conditional_parent_status",r.optString("conditional_parent_status"))
            .put("child",r.optString("actual_entry_order_id")).put("child_status",r.optString("actual_entry_order_status"))
            .put("child_qty",r.optString("actual_entry_executed_qty")).put("rows",rows(s,e))
            .put("settlement",settlementRiskDecision(v.getJSONObject(0),v).state.name).put("release_writes",s.successfulReleaseWrites)
            .put("ready",c.status().optBoolean("ready_for_new_entry")).put("mutations",mutations(e)).put("result",result))
    }
    private fun cancellation(dir:NativeFuturesCampaignCoordinator.Direction,case:String,lost:Boolean=false) {
        val s=SettlementTestStore();val e=CoordinatorTestExchange(dir);val c=NativeFuturesCampaignCoordinator(s){e.adapter()}
        val reads=mutableListOf<String>();var staleInjected=false;var afterTerminal=false
        e.beforeRequest={req,p->
            if(req.method=="GET" && req.url.encodedPath in setOf("/fapi/v1/algoOrder","/fapi/v1/order","/fapi/v3/positionRisk","/fapi/v1/openOrders","/fapi/v1/openAlgoOrders"))
                reads+="${req.url.encodedPath}:client=${p["clientAlgoId"]?:p["origClientOrderId"]?:""}:order=${p["orderId"]?:""}:signed=${!p["signature"].isNullOrBlank()}"
            if(case=="STALE_VERSION" && afterTerminal && !staleInjected && req.method=="GET" && p["orderId"]=="42") {
                assertTrue(s.writeState(key,s.readState(key)!!));staleInjected=true
            }
        }
        assertTrue(c.reconcile().getBoolean("ok"));assertTrue(c.submitPendingEntry(plan(dir)).getBoolean("accepted"))
        val p=e.algos.values.single()
        // Recovery of a previously bound child differs from the V2 negative
        // case where a child id first appears AFTER an unbound terminal parent.
        // Build the binding through the real signed cancel/query path; omit
        // explicit signed flatness so no release receipt can yet be created.
        val boundRecovery=case in setOf("LATE_ZERO","STALE_VERSION","GUARD_FAIL","NO_SIGNED_FLAT")
        fun child(q:String,id:String="42")=JSONObject().put("symbol",e.symbol).put("orderId",id)
            .put("clientOrderId","CHILD_OWNER_OBS_${dir.name}").put("side",p.getString("side")).put("positionSide","BOTH")
            .put("type","MARKET").put("reduceOnly",false).put("status","CANCELED").put("origQty",p.getString("quantity"))
            .put("executedQty",q).put("avgPrice",if(q=="0")"0" else "100")
        if(boundRecovery) {
            p.put("actualOrderId","42")
            e.orders["42"]=child("0")
        } else e.positionSnapshotTransform={a->if(a.length()==0) SettlementFixture.flat() else a}
        if(lost){e.loseCancelReply=true;assertFalse(c.cancelPendingEntries("OUTSIDE_CONFIGURED_ENTRY_TIME").getBoolean("ok"));e.loseCancelReply=false}
        else p.put("algoStatus","CANCELED")
        val terminal=c.cancelPendingEntries("R59_STALE_PENDING_STATE");assertFalse(terminal.getBoolean("ok"))
        assertEquals("CLOSED_OR_STOPPED",campaignLifecycleStatus(owner(s)));assertEquals(1,rows(s,e));assertEquals(0,s.successfulReleaseWrites)
        if(boundRecovery) {
            assertEquals("42",owner(s).getString("conditional_actual_order_id"))
            assertEquals("42",owner(s).getString("actual_entry_order_id"))
            assertEquals("0",owner(s).getString("actual_entry_executed_qty"))
            e.positionSnapshotTransform={a->if(a.length()==0) SettlementFixture.flat() else a}
        }
        val priorObservation=owner(s).optLong("entry_order_observed_at_ms")
        report("before_$case",s,e,c,terminal);val n=mutations(e);reads.clear();afterTerminal=true
        if(case!="NO_CHILD") {
            p.put("actualOrderId","42")
            val positive=case=="LATE_POSITIVE"
            e.orders["42"]=child(if(positive)"0.25" else "0",if(case=="WRONG_CHILD")"43" else "42")
        }
        if(case=="WRONG_ACCOUNT" || case=="OLD_GENERATION" || case=="CONFLICT") {
            val a=JSONArray(s.readState(key));val o=a.getJSONObject(0)
            when(case) {
                "WRONG_ACCOUNT" -> o.put("entry_dispatch_account","b".repeat(64))
                "OLD_GENERATION" -> a.put(JSONObject(o.toString()).put("client_id","NEWER_OWNER_TEST").put("created_at_ms",o.getLong("created_at_ms")+1))
                "CONFLICT" -> o.put("conditional_actual_order_id","99")
            }
            assertTrue(s.writeState(key,a.toString()))
        }
        if(case=="NO_SIGNED_FLAT")e.positionSnapshotTransform={a->a}
        if(case=="GUARD_FAIL")s.fault="before"
        val restart=NativeFuturesCampaignCoordinator(s){e.adapter()};val result=restart.reconcile();report("after_$case",s,e,restart,result)
        println("SIGNED_READS $case "+reads.joinToString(";"));assertEquals(n,mutations(e))
        if(case=="LATE_ZERO") {
            assertTrue(reads.any{it.contains("/fapi/v1/order:") && it.contains("order=42:signed=true")})
            assertEquals("42",owner(s).getString("actual_entry_order_id"));assertEquals("0",owner(s).getString("actual_entry_executed_qty"))
            assertEquals(0,rows(s,e));assertEquals(1,s.successfulReleaseWrites)
            val proof=owner(s).getJSONObject(FuturesCampaignSettlement.KEY).toString();restart.reconcile()
            assertEquals(proof,owner(s).getJSONObject(FuturesCampaignSettlement.KEY).toString());assertEquals(1,s.successfulReleaseWrites);assertEquals(n,mutations(e))
        } else {
            assertEquals(1,rows(s,e));assertEquals(0,s.successfulReleaseWrites);assertFalse(restart.status().optBoolean("ready_for_new_entry"))
            if(case=="NO_CHILD") {
                assertTrue(reads.any{it.contains("/fapi/v1/algoOrder:") && it.contains("client=W2E_OWNER_OBS_") && it.endsWith("signed=true")})
                assertFalse(reads.any{it.contains("/fapi/v1/order:") && it.contains("order=42:")})
            }
            if(case in setOf("WRONG_ACCOUNT","OLD_GENERATION")) assertFalse(reads.any{it.contains("/fapi/v1/algoOrder:client=W2E_OWNER_OBS_")})
            if(case=="STALE_VERSION") {
                assertTrue(staleInjected);assertEquals("42",owner(s).getString("actual_entry_order_id"))
                assertEquals(priorObservation,owner(s).optLong("entry_order_observed_at_ms"))
                assertFalse(owner(s).has(FuturesCampaignSettlement.KEY))
            }
            if(case=="LATE_POSITIVE") {
                assertEquals(0,"0.25".toBigDecimal().compareTo(owner(s).getString("actual_entry_executed_qty").toBigDecimal()))
                // A contradictory later zero response cannot erase the positive fill.
                e.orders.getValue("42").put("executedQty","0").put("avgPrice","0")
                val again=restart.reconcile();report("late_positive_conflicting_zero",s,e,restart,again)
                assertEquals(0,"0.25".toBigDecimal().compareTo(owner(s).getString("actual_entry_executed_qty").toBigDecimal()))
                assertEquals(1,rows(s,e));assertEquals(0,s.successfulReleaseWrites);assertFalse(restart.status().optBoolean("ready_for_new_entry"));assertEquals(n,mutations(e))
            }
            if(case in setOf("GUARD_FAIL","STALE_VERSION","NO_SIGNED_FLAT")) {
                s.fault="";e.positionSnapshotTransform={a->if(a.length()==0) SettlementFixture.flat() else a}
                val recovered=NativeFuturesCampaignCoordinator(s){e.adapter()};val rr=recovered.reconcile();report("recovered_$case",s,e,recovered,rr)
                assertEquals(0,rows(s,e));assertEquals(1,s.successfulReleaseWrites);assertEquals(n,mutations(e))
            }
        }
    }
    @Test fun lateZeroLong()=cancellation(NativeFuturesCampaignCoordinator.Direction.LONG,"LATE_ZERO")
    @Test fun lateZeroShortLostCancel()=cancellation(NativeFuturesCampaignCoordinator.Direction.SHORT,"LATE_ZERO",true)
    @Test fun noChildRemainsUnknown()=cancellation(NativeFuturesCampaignCoordinator.Direction.LONG,"NO_CHILD")
    @Test fun latePositiveNeverReleases()=cancellation(NativeFuturesCampaignCoordinator.Direction.SHORT,"LATE_POSITIVE")
    @Test fun wrongChildNeverReleases()=cancellation(NativeFuturesCampaignCoordinator.Direction.LONG,"WRONG_CHILD")
    @Test fun wrongAccountNeverReleases()=cancellation(NativeFuturesCampaignCoordinator.Direction.LONG,"WRONG_ACCOUNT")
    @Test fun oldGenerationNeverReleases()=cancellation(NativeFuturesCampaignCoordinator.Direction.LONG,"OLD_GENERATION")
    @Test fun conflictingChildNeverReleases()=cancellation(NativeFuturesCampaignCoordinator.Direction.LONG,"CONFLICT")
    @Test fun staleJournalDuringSignedReadNeverReleasesUntilFreshProof()=cancellation(NativeFuturesCampaignCoordinator.Direction.LONG,"STALE_VERSION")
    @Test fun failedGuardRetainsUntilRestart()=cancellation(NativeFuturesCampaignCoordinator.Direction.SHORT,"GUARD_FAIL")
    @Test fun missingExplicitFlatRetainsUntilSignedFlat()=cancellation(NativeFuturesCampaignCoordinator.Direction.LONG,"NO_SIGNED_FLAT")
    private fun positive(dir:NativeFuturesCampaignCoordinator.Direction,guardFault:Boolean=false) {
        val s=SettlementTestStore();val e=CoordinatorTestExchange(dir);val c=NativeFuturesCampaignCoordinator(s){e.adapter()}
        val reads=mutableListOf<String>()
        e.beforeRequest={req,p->if(req.method=="GET") reads+="${req.url.encodedPath}:order=${p["orderId"]?:""}:signed=${!p["signature"].isNullOrBlank()}"}
        assertTrue(c.reconcile().getBoolean("ok"));assertTrue(c.submitPendingEntry(plan(dir)).getBoolean("accepted"))
        e.fill();e.orders.getValue("42").put("type","MARKET") // explicit shape of the local matching-engine fixture
        assertTrue(c.reconcile().getBoolean("ok"));e.positionSnapshotTransform={a->if(a.length()==0) SettlementFixture.flat() else a}
        if(guardFault)s.fault="before"
        val result=c.closePosition("BTCUSDT",dir,"1","W2X_OWNER_OBS_${dir.name}","MANUAL_EXIT")
        report("positive_close",s,e,c,result);assertTrue(result.optBoolean("flat_confirmed"));assertEquals(1,e.posts("/fapi/v1/order"))
        if(guardFault) { assertFalse(result.optBoolean("ok"));assertEquals(1,rows(s,e));assertEquals(0,s.successfulReleaseWrites);s.fault="" }
        val beforeJournal=JSONArray(s.readState(key));val beforeLedger=s.readState(FUTURES_ENTRY_FINANCIAL_LEDGER_KEY)
        val n=mutations(e);val restart=NativeFuturesCampaignCoordinator(s){e.adapter()};val rec=restart.reconcile();report("positive_restart",s,e,restart,rec)
        val afterJournal=JSONArray(s.readState(key));val afterLedger=s.readState(FUTURES_ENTRY_FINANCIAL_LEDGER_KEY)
        for(i in 0 until beforeJournal.length()) {
            val a=beforeJournal.getJSONObject(i);val b=afterJournal.getJSONObject(i)
            for(k in (a.keys().asSequence().toSet()+b.keys().asSequence().toSet()).sorted()) if(a.opt(k)?.toString()!=b.opt(k)?.toString())
                println("RESTART_DIFF row=$i key=$k before=${a.opt(k)} after=${b.opt(k)}")
        }
        println("RESTART_LEDGER_EQUAL ${beforeLedger==afterLedger}")
        println("RESTART_STRUCTURAL_PROOF before=${FuturesCampaignSettlement.released(beforeJournal.getJSONObject(0),beforeJournal,e.adapter().entryFinancialAccountFingerprint()){true}} after=${FuturesCampaignSettlement.released(afterJournal.getJSONObject(0),afterJournal,e.adapter().entryFinancialAccountFingerprint()){true}}")
        assertEquals("FINISHED",owner(s).getString("conditional_parent_status"));assertEquals("FINISHED",owner(s).getString("order_status"))
        assertEquals("FILLED",owner(s).getString("actual_entry_order_status"));assertEquals("0",owner(s).getString("executed_qty"))
        assertEquals(2,e.tradeFills.length());assertEquals(0,rows(s,e));assertEquals(1,s.successfulReleaseWrites);assertEquals(n,mutations(e))
        val proof=owner(s).getJSONObject(FuturesCampaignSettlement.KEY);val receipt=proof.toString();val ledger=s.readState(FUTURES_ENTRY_FINANCIAL_LEDGER_KEY)!!
        assertTrue(reads.any{it.contains("/fapi/v1/userTrades:order=42:signed=true")});assertTrue(reads.any{it.contains("/fapi/v1/userTrades:order=91:signed=true")})
        assertEquals(0,proof.getJSONArray("signed_standard_orders").length());assertEquals(0,proof.getJSONArray("signed_algo_orders").length())
        assertEquals(0,proof.getJSONArray("signed_positions").getJSONObject(0).getString("positionAmt").toBigDecimal().signum())
        assertEquals(s.readVersionedState(FUTURES_ENTRY_FINANCIAL_LEDGER_KEY).revision,proof.getLong("financial_ledger_revision"))
        assertTrue(proof.getLong("journal_revision_before")>0);assertEquals(2,proof.getJSONArray("linked_orders").length())
        println("POSITIVE_SIGNED_READS "+reads.joinToString(";"));println("POSITIVE_RECEIPT $receipt")
        assertTrue(s.writeState(FUTURES_ENTRY_FINANCIAL_LEDGER_KEY,"{}"));assertEquals(1,rows(s,e));assertFalse(restart.status().optBoolean("ready_for_new_entry"));assertEquals(receipt,owner(s).getJSONObject(FuturesCampaignSettlement.KEY).toString())
        assertTrue(s.writeState(FUTURES_ENTRY_FINANCIAL_LEDGER_KEY,ledger));assertEquals(0,rows(s,e));assertEquals(receipt,owner(s).getJSONObject(FuturesCampaignSettlement.KEY).toString())
        assertEquals(1,s.successfulReleaseWrites);assertEquals(n,mutations(e))
    }
    @Test fun positiveCloseLong()=positive(NativeFuturesCampaignCoordinator.Direction.LONG)
    @Test fun positiveCloseShort()=positive(NativeFuturesCampaignCoordinator.Direction.SHORT)
    @Test fun positiveCloseGuardFailureRecoversOnce()=positive(NativeFuturesCampaignCoordinator.Direction.LONG,true)
    @Test fun unknownSignedChildStatusRetainsReservationAcrossRestart() {
        val dir = NativeFuturesCampaignCoordinator.Direction.LONG
        val s = SettlementTestStore(); val e = CoordinatorTestExchange(dir)
        val c = NativeFuturesCampaignCoordinator(s) { e.adapter() }
        assertTrue(c.reconcile().getBoolean("ok"))
        assertTrue(c.submitPendingEntry(plan(dir)).getBoolean("accepted"))
        val parent = e.algos.values.single()
        parent.put("algoStatus", "TRIGGERED").put("actualOrderId", "42")
        e.orders["42"] = JSONObject().put("symbol", e.symbol).put("orderId", "42")
            .put("clientOrderId", "CHILD_UNKNOWN_STATUS").put("side", parent.getString("side"))
            .put("positionSide", "BOTH").put("type", "MARKET").put("reduceOnly", false)
            .put("origQty", parent.getString("quantity")).put("executedQty", "0")
            .put("avgPrice", "0").put("status", "UNKNOWN")
        val beforePosts = e.posts("/fapi/v1/order")
        val restored = NativeFuturesCampaignCoordinator(s) { e.adapter() }
        restored.reconcile()
        assertEquals("ENTRY_FILL_STATUS_UNPROVEN", owner(s).optString("entry_fill_observation_blocker"))
        assertEquals(1, rows(s,e)); assertEquals(0, s.successfulReleaseWrites)
        assertFalse(restored.status().optBoolean("ready_for_new_entry"))
        e.orders.getValue("42").put("status", "NEW")
        val again = NativeFuturesCampaignCoordinator(s) { e.adapter() }
        again.reconcile()
        assertEquals("ENTRY_FILL_STATUS_UNPROVEN", owner(s).optString("entry_fill_observation_blocker"))
        assertEquals(1, rows(s,e)); assertEquals(0, s.successfulReleaseWrites)
        assertFalse(again.status().optBoolean("ready_for_new_entry"))
        assertEquals(beforePosts, e.posts("/fapi/v1/order"))
    }
}
