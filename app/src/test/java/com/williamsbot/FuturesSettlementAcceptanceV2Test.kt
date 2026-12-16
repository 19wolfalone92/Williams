package com.williamsbot

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Versioned acceptance v2; historical tests remain untouched. Signed HTTP
 * exchanges below are deterministic intercepted test responses, not provider proof. */
class FuturesSettlementAcceptanceV2Test {
    private val key=SettlementFixture.key
    private fun plan(dir:NativeFuturesCampaignCoordinator.Direction) = NativeFuturesCampaignCoordinator.EntryPlan(
        "BTCUSDT",dir,NativeFuturesCampaignCoordinator.EntryKind.STOP,"1",if(dir.name=="LONG")"101" else "99",
        if(dir.name=="LONG")"95" else "105","W2E_ACCEPT_V2_${dir.name}",0.002,leverage=2)
    private fun view(s:FuturesCampaignStateStore,e:CoordinatorTestExchange)=FuturesReservationJournal.capture(s,key,s.readState(key)!!,e.adapter().entryFinancialAccountFingerprint())
    private fun assertState(label:String,s:FuturesCampaignStateStore,e:CoordinatorTestExchange,c:NativeFuturesCampaignCoordinator,expected:SettlementRiskState,expectedRows:Int,expectedReady:Boolean?=null) {
        val v=view(s,e);val owner=v.getJSONObject(0);val d=settlementRiskDecision(owner,v)
        val risk=futuresCampaignRiskRows(owner,v);val reserved=futuresCampaignReservedRisk(owner,v)
        val ready=c.status().optBoolean("ready_for_new_entry")
        println("ACCEPTANCE_V2 ${JSONObject().put("label",label).put("decision",d.state.name).put("reason",d.reason ?: JSONObject.NULL)
            .put("reserve_rows",risk.size).put("reserved_fraction",reserved).put("ready",ready).put("receipt",owner.has(FuturesCampaignSettlement.KEY))
            .put("position",e.quantity).put("order_posts",e.posts("/fapi/v1/order")).put("algo_posts",e.posts("/fapi/v1/algoOrder"))}")
        assertEquals(label,expected,d.state);assertEquals(label,expectedRows,risk.size)
        assertEquals(expectedRows>0,isEntryCampaignReserved(owner,v));if(expectedReady!=null) assertEquals(expectedReady,ready)
    }
    @Test fun untriggeredCancellationWithoutInventedChild() {
        for (dir in NativeFuturesCampaignCoordinator.Direction.entries) {
            val s=SettlementTestStore();val e=CoordinatorTestExchange(dir)
            val c=NativeFuturesCampaignCoordinator(s){e.adapter()}
            assertTrue(c.reconcile().getBoolean("ok"))
            assertTrue(c.submitPendingEntry(plan(dir)).getBoolean("accepted"))
            e.algos.values.single().put("actualOrderId","").put("triggerTime",0L).put("executedQty","0")
            e.positionSnapshotTransform={a->if(a.length()==0) SettlementFixture.flat() else a}
            val r=c.cancelPendingEntries("R65_UNTRIGGERED_TEST")
            assertTrue(r.toString(),r.optBoolean("ok"))
            assertState("R65_explicit_never_triggered_"+dir.name,s,e,c,SettlementRiskState.RELEASED,0)
            val proof=view(s,e).getJSONObject(0).getJSONObject(FuturesCampaignSettlement.KEY).getJSONObject("proof")
            assertEquals("UNTRIGGERED_CONDITIONAL_CANCELLATION",proof.getString("kind"))
            assertFalse(proof.has("signed_child"));assertEquals(0,e.posts("/fapi/v1/order"));assertEquals(1,s.successfulReleaseWrites)
            val deletes=e.requests.count{it.method=="DELETE"}
            val restarted=NativeFuturesCampaignCoordinator(s){e.adapter()}
            assertTrue(restarted.reconcile().getBoolean("ok"))
            assertState("R65_restart_"+dir.name,s,e,restarted,SettlementRiskState.RELEASED,0)
            assertEquals(deletes,e.requests.count{it.method=="DELETE"});assertEquals(1,s.successfulReleaseWrites)
        }
    }
    @Test fun untriggeredCancellationMissingOrConflictingEvidenceRetains() {
        for (fault in listOf("trigger_missing","trigger_positive","qty_missing","qty_positive","flat_missing","cas_rejected")) {
            val s=SettlementTestStore();val e=CoordinatorTestExchange(NativeFuturesCampaignCoordinator.Direction.LONG)
            val c=NativeFuturesCampaignCoordinator(s){e.adapter()}
            assertTrue(c.reconcile().getBoolean("ok"));assertTrue(c.submitPendingEntry(plan(e.direction)).getBoolean("accepted"))
            val a=e.algos.values.single().put("actualOrderId","").put("triggerTime",0L).put("executedQty","0")
            when(fault) {
                "trigger_missing"->a.remove("triggerTime")
                "trigger_positive"->a.put("triggerTime",1L)
                "qty_missing"->a.remove("executedQty")
                "qty_positive"->a.put("executedQty","0.1")
                "cas_rejected"->s.fault="before"
            }
            if(fault!="flat_missing")e.positionSnapshotTransform={r->if(r.length()==0) SettlementFixture.flat() else r}
            c.cancelPendingEntries("R65_NEGATIVE_"+fault)
            val all=view(s,e);val owner=all.getJSONObject(0)
            assertTrue(fault,isEntryCampaignReserved(owner,all));assertFalse(fault,owner.has(FuturesCampaignSettlement.KEY))
            assertEquals(fault,0,s.successfulReleaseWrites);assertEquals(0,e.posts("/fapi/v1/order"))
        }
    }
    @Test fun historicalProtectionOwnershipNoContextIsUnknownNotRelease() {
        val legacy=JSONObject().put("exchange_status","FILLED").put("order_status","FILLED").put("campaign_status","CLOSED_OR_STOPPED")
        val d=settlementRiskDecision(legacy,null);assertEquals(SettlementRiskState.UNKNOWN,d.state)
        assertEquals("SETTLEMENT_LEGACY_RECEIPT_MISSING",d.reason);assertTrue(isEntryCampaignReserved(legacy))
        println("ACCEPTANCE_V2 {\"label\":\"ProtectionOwnershipTest:89 legacy\",\"decision\":\"UNKNOWN\",\"reserved\":true,\"reason\":\"SETTLEMENT_LEGACY_RECEIPT_MISSING\"}")
    }
    private fun cancellation(dir:NativeFuturesCampaignCoordinator.Direction,lost:Boolean,knownChild:Boolean) {
        val s=SettlementTestStore();var unavailable=false;var stale=false;var pairReads=0
        val wrapped=object:FuturesCampaignStateStore by s {
            override fun readVersionedPair(journalKey:String,ledgerKey:String):FuturesStatePair? {
                if(unavailable)return null
                val p=s.readVersionedPair(journalKey,ledgerKey)
                if(stale && ++pairReads%2==0)return FuturesStatePair(p.journal,p.ledger.copy(revision=p.ledger.revision!!+1))
                return p
            }
        }
        val e=CoordinatorTestExchange(dir);val now=java.time.Instant.parse("2026-10-19T21:00:00Z").toEpochMilli()
        val c=NativeFuturesCampaignCoordinator(wrapped,clock={now}){e.adapter()};var policy=WilliamsEntryTimePolicy()
        c.setEntryTimePolicyProvider{policy};assertTrue(c.reconcile().getBoolean("ok"));assertTrue(c.submitPendingEntry(plan(dir)).getBoolean("accepted"))
        val parent=e.algos.values.single();val reads=mutableListOf<JSONObject>()
        e.beforeRequest={req,p->if(req.url.encodedPath in setOf("/fapi/v1/algoOrder","/fapi/v1/order","/fapi/v3/positionRisk","/fapi/v1/openOrders","/fapi/v1/openAlgoOrders"))
            reads+=JSONObject().put("method",req.method).put("path",req.url.encodedPath).put("signed",!p["signature"].isNullOrBlank()).put("order",p["orderId"]?:"")}
        e.positionSnapshotTransform={a->if(a.length()==0) SettlementFixture.flat() else a}
        if(knownChild) parent.put("actualOrderId","42")
        if(lost){policy=WilliamsEntryTimePolicy("UTC_WINDOW","08:00","20:00");assertFalse(policy.allows(now));e.loseCancelReply=true
            assertFalse(c.cancelPendingEntries("OUTSIDE_CONFIGURED_ENTRY_TIME").getBoolean("ok"));e.loseCancelReply=false}
        else parent.put("algoStatus","CANCELED")
        val d=e.requests.count{it.method=="DELETE"};val before=e.posts("/fapi/v1/order")
        val negative=c.cancelPendingEntries("R59_STALE_PENDING_STATE");assertFalse(negative.getBoolean("ok"));assertState(if(knownChild) "cancel_linked_child_unavailable_nonterminal" else "cancel_missing_child_terminal",wrapped,e,c,
            if(knownChild) SettlementRiskState.RETAINED else SettlementRiskState.UNKNOWN,1,false)
        parent.put("actualOrderId","42")
        e.orders["42"]=JSONObject().put("symbol",e.symbol).put("orderId","42").put("clientOrderId","CHILD_ACCEPT_V2_${dir.name}")
            .put("side",parent.getString("side")).put("positionSide","BOTH").put("type","MARKET").put("reduceOnly",false)
            .put("status","CANCELED").put("origQty",parent.getString("quantity")).put("executedQty","0").put("avgPrice","0")
        val restart=NativeFuturesCampaignCoordinator(wrapped,clock={now}){e.adapter()};val rr=restart.reconcile();println("RECONCILE_V2 ${rr.optBoolean("ok")} ${rr.optString("blocker")}")
        if(!knownChild) {
            assertState("cancel_child_id_first_seen_after_terminal",wrapped,e,restart,SettlementRiskState.UNKNOWN,1,false)
            assertEquals(0,s.successfulReleaseWrites);assertEquals(before,e.posts("/fapi/v1/order"));assertEquals(d,e.requests.count{it.method=="DELETE"})
            println("CANCEL_LATE_ID_V2 ${JSONArray(reads)}");return
        }
        assertState("cancel_signed_child",wrapped,e,restart,SettlementRiskState.RELEASED,0)
        assertEquals(1,s.successfulReleaseWrites);val receipt=s.readState(key)!!;assertTrue(reads.any{it.optString("method")=="GET" && it.optString("order")=="42" && it.optBoolean("signed")})
        unavailable=true;assertState("cancel_pair_unavailable",wrapped,e,restart,SettlementRiskState.UNKNOWN,1,false);assertEquals(receipt,s.readState(key))
        unavailable=false;stale=true;pairReads=0;assertState("cancel_pair_stale",wrapped,e,restart,SettlementRiskState.UNKNOWN,1,false);assertEquals(receipt,s.readState(key))
        stale=false;assertState("cancel_pair_restored",wrapped,e,restart,SettlementRiskState.RELEASED,0);assertEquals(receipt,s.readState(key))
        assertEquals(before,e.posts("/fapi/v1/order"));assertEquals(d,e.requests.count{it.method=="DELETE"});assertEquals(1,s.successfulReleaseWrites)
        println("CANCEL_SIGNED_V2 ${JSONArray(reads)}")
    }
    @Test fun closedPolicyLostCancelLinkedChildAndRevocation()=cancellation(NativeFuturesCampaignCoordinator.Direction.SHORT,true,true)
    @Test fun terminalParentLinkedChildAndRevocation()=cancellation(NativeFuturesCampaignCoordinator.Direction.LONG,false,true)
    @Test fun closedPolicyLateChildIdRemainsUnproved()=cancellation(NativeFuturesCampaignCoordinator.Direction.SHORT,true,false)
    @Test fun terminalParentLateChildIdRemainsUnproved()=cancellation(NativeFuturesCampaignCoordinator.Direction.LONG,false,false)
    @Test fun conditionalPositiveExitWithPersistedNonterminalParentStatusRetainsRisk() {
        val s=SettlementTestStore();val e=CoordinatorTestExchange(NativeFuturesCampaignCoordinator.Direction.LONG)
        val c=NativeFuturesCampaignCoordinator(s){e.adapter()};assertTrue(c.reconcile().getBoolean("ok"));assertTrue(c.submitPendingEntry(plan(e.direction)).getBoolean("accepted"))
        e.fill();assertTrue(c.reconcile().getBoolean("ok"));e.positionSnapshotTransform={a->if(a.length()==0) SettlementFixture.flat() else a}
        fun entryTrace(label:String) {val o=JSONArray(s.readState(key)).getJSONObject(0); println("ENTRY_IDENTITY_V2 $label "+JSONObject().apply {
            for(k in listOf("client_id","kind","order_status","exchange_status","conditional_parent_status","conditional_actual_order_id","actual_entry_order_id","actual_entry_order_status","executed_qty","actual_entry_executed_qty","entry_fill_observation_receipt","entry_fill_observation_blocker","campaign_status")) put(k,o.opt(k)?:JSONObject.NULL)
        })}
        entryTrace("before_close")
        val result=c.closePosition("BTCUSDT",e.direction,"1","W2X_ACCEPT_V2","MANUAL_EXIT")
        entryTrace("after_close")
        println("POSITIVE_EXIT_V2 ok=${result.optBoolean("ok")} blocker=${result.optString("blocker")} flat=${result.optBoolean("flat_confirmed")}")
        assertFalse(result.optBoolean("ok"));assertTrue(result.toString(),result.optBoolean("flat_confirmed"));assertTrue(result.toString(),result.optBoolean("reduction_confirmed"))
        assertTrue(result.optString("blocker").contains("SETTLEMENT_ENTRY_FILL_UNPROVEN"))
        assertState("positive_exit_parent_legacy_status_unproven",s,e,c,SettlementRiskState.UNKNOWN,1,false)
        assertEquals(1,e.posts("/fapi/v1/order"));assertEquals(0,s.successfulReleaseWrites)
    }
    // R62 writer's exact positive control: independently modeled MARKET
    // child, signed page and explicit zero position. Keep the missing-type
    // negative control above unchanged.
    @Test fun conditionalPositiveExitWithExactMarketChildAndPairedProofReleases() {
        for (dir in NativeFuturesCampaignCoordinator.Direction.entries) {
            val s=SettlementTestStore();val e=CoordinatorTestExchange(dir)
            val c=NativeFuturesCampaignCoordinator(s){e.adapter()}
            assertTrue(c.reconcile().getBoolean("ok"))
            assertTrue(c.submitPendingEntry(plan(dir)).getBoolean("accepted"))
            e.fill(childClientId="R62_CHILD_"+dir.name)
            e.orders.getValue("42").put("type","MARKET")
            assertTrue(c.reconcile().getBoolean("ok"))
            e.positionSnapshotTransform={a->if(e.quantity==0.0 && a.length()==0) SettlementFixture.flat() else a}
            val result=c.closePosition("BTCUSDT",dir,"1","W2X_R62_"+dir.name,"MANUAL_EXIT")
            assertTrue(result.toString(),result.optBoolean("ok"))
            assertTrue(result.toString(),result.optBoolean("flat_confirmed"));assertTrue(result.toString(),result.optBoolean("reduction_confirmed"))
            assertState("R62_exact_market_child_"+dir.name,s,e,c,SettlementRiskState.RELEASED,0)
            val v=view(s,e);assertTrue(isEntryCampaignReserved(v.getJSONObject(0)))
            assertEquals(1,s.successfulReleaseWrites);assertEquals(1,e.posts("/fapi/v1/order"))
            val restarted=NativeFuturesCampaignCoordinator(s){e.adapter()}
            assertTrue(restarted.reconcile().getBoolean("ok"))
            assertState("R62_exact_restart_"+dir.name,s,e,restarted,SettlementRiskState.RELEASED,0)
            assertEquals(1,e.posts("/fapi/v1/order"))
        }
    }
    @Test fun explicitPositiveSettlementProofAndLedgerRevocationUnitControl() {
        // Existing isolated settlement fixture builds signed-shaped local order
        // receipts and financial ledger from synthetic pages; not HTTP caller proof.
        val f=SettlementFixture;val j=f.fixture()
        assertNull(f.settle(j));val journal=j.store.readState(key)!!;val ledger=j.store.readState(FUTURES_ENTRY_FINANCIAL_LEDGER_KEY)!!
        fun observe(label:String,expected:SettlementRiskState,expectedRows:Int) {
            val v=f.latest(j.store);val o=v.getJSONObject(0);val d=settlementRiskDecision(o,v)
            val rows=futuresCampaignRiskRows(o,v);val p=futuresCampaignReservedRisk(o,v)
            println("UNIT_ACCEPTANCE_V2 ${JSONObject().put("label",label).put("decision",d.state.name).put("reason",d.reason?:JSONObject.NULL).put("reserve_rows",rows.size).put("reserved_fraction",p)}")
            assertEquals(expected,d.state);assertEquals(expectedRows,rows.size);assertEquals(expectedRows>0,isEntryCampaignReserved(o,v))
        }
        observe("explicit_fixture_proof",SettlementRiskState.RELEASED,0)
        assertTrue(j.store.writeState(FUTURES_ENTRY_FINANCIAL_LEDGER_KEY,"{}"));observe("fixture_ledger_revoked",SettlementRiskState.UNKNOWN,2)
        assertEquals(journal,j.store.readState(key));assertTrue(j.store.writeState(FUTURES_ENTRY_FINANCIAL_LEDGER_KEY,ledger));observe("fixture_ledger_restored",SettlementRiskState.RELEASED,0)
        assertEquals(journal,j.store.readState(key));assertEquals(1,j.store.successfulReleaseWrites)
    }
}
