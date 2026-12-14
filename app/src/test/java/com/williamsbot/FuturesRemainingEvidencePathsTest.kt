package com.williamsbot

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Actual coordinator, versioned host Store and fully intercepted signed-request peer.
 * No network, real credentials, real settlement or Android runtime is used. */
class FuturesRemainingEvidencePathsTest {
    private val key=SettlementFixture.key
    private fun plan(dir:NativeFuturesCampaignCoordinator.Direction) =
        NativeFuturesCampaignCoordinator.EntryPlan("BTCUSDT",dir,NativeFuturesCampaignCoordinator.EntryKind.STOP,
            "1",if(dir.name=="LONG")"101" else "99",if(dir.name=="LONG")"95" else "105",
            "W2E_REMAINING_${dir.name}",0.002,leverage=2)
    private fun row(s:FuturesCampaignStateStore)=JSONArray(s.readState(key)).getJSONObject(0)
    private fun view(s:FuturesCampaignStateStore,e:CoordinatorTestExchange)=
        FuturesReservationJournal.capture(s,key,s.readState(key)!!,e.adapter().entryFinancialAccountFingerprint())
    private fun reserve(s:FuturesCampaignStateStore,e:CoordinatorTestExchange):Int {
        val v=view(s,e);return futuresCampaignRiskRows(v.getJSONObject(0),v).size
    }
    private fun postCount(e:CoordinatorTestExchange)=e.posts("/fapi/v1/order")+e.posts("/fapi/v1/algoOrder")
    private fun deletes(e:CoordinatorTestExchange)=e.requests.count{it.method=="DELETE"}
    private fun account(e:CoordinatorTestExchange)=e.adapter().entryFinancialAccountFingerprint()
    private fun explicitFlat(e:CoordinatorTestExchange) { e.positionSnapshotTransform={a->
        if(a.length()==0) SettlementFixture.flat() else a
    } }
    private fun child(e:CoordinatorTestExchange,parent:JSONObject,q:String="0"):JSONObject = JSONObject()
        .put("symbol",e.symbol).put("orderId","42").put("clientOrderId","W2_CHILD_${e.direction.name}")
        .put("side",parent.getString("side")).put("positionSide","BOTH").put("type","MARKET")
        .put("reduceOnly",false).put("status","CANCELED").put("origQty",parent.getString("quantity"))
        .put("executedQty",q).put("avgPrice",if(q=="0")"0" else "100")
    private fun trace(label:String,s:SettlementTestStore,e:CoordinatorTestExchange,result:JSONObject) {
        val r=row(s);val v=view(s,e);val proof=r.optJSONObject(FuturesCampaignSettlement.KEY)
        // Never emit headers/signatures even for the test peer.
        println("TRACE $label ${JSONObject().put("direction",e.direction.name).put("account_matches",r.optString("entry_dispatch_account")==account(e))
            .put("owner",r.optString("client_id")).put("generation",r.optLong("created_at_ms"))
            .put("journal_revision",s.readVersionedState(key).revision).put("ledger_revision",s.readVersionedState(FUTURES_ENTRY_FINANCIAL_LEDGER_KEY).revision)
            .put("order_status",r.optString("order_status")).put("campaign_status",r.optString("campaign_status"))
            .put("parent_id",r.optString("exchange_order_id")).put("child_id",r.optString("actual_entry_order_id"))
            .put("child_qty",r.optString("actual_entry_executed_qty")).put("receipt_kind",proof?.optJSONObject("proof")?.optString("kind")?:"")
            .put("cancel_observed_at",r.optLong("cancel_reconciled_at_ms"))
            .put("receipt_journal_revision_before",proof?.optLong("journal_revision_before")?:-1)
            .put("receipt_ledger_revision",proof?.optLong("financial_ledger_revision")?:-1)
            .put("receipt_account_matches",proof?.optString("account")==account(e)).put("reserve_rows",reserve(s,e))
            .put("risk_state",settlementRiskDecision(v.getJSONObject(0),v).state.name).put("guarded_writes",s.successfulReleaseWrites)
            .put("posts",postCount(e)).put("deletes",deletes(e)).put("ok",result.optBoolean("ok"))
            .put("settlement_status",result.optString("settlement_status")).put("blocker",result.optString("blocker"))
            .put("error",result.optString("error")).put("reduction_confirmed",result.optBoolean("reduction_confirmed"))
            .put("retry_permitted",result.opt("retry_permitted")?:JSONObject.NULL)}")
    }
    private fun cancellation(dir:NativeFuturesCampaignCoordinator.Direction,lost:Boolean,missing:Boolean=false,casFault:Boolean=false) {
        val s=SettlementTestStore();val e=CoordinatorTestExchange(dir);val sequence=mutableListOf<String>()
        val tracked=object:FuturesCampaignStateStore by s {
            override fun compareAndSwapStateWithGuard(key:String,expected:FuturesStateSnapshot,value:String,guardKey:String,guard:FuturesStateSnapshot):FuturesStateSnapshot? {
                val r=JSONArray(value).getJSONObject(0);val proof=r.getJSONObject(FuturesCampaignSettlement.KEY)
                sequence += "CAS_BEGIN journal=${expected.revision} ledger=${guard.revision} owner=${r.getString("client_id")} child=${r.optString("actual_entry_order_id")} account_matches=${proof.getString("account")==account(e)}"
                val result=s.compareAndSwapStateWithGuard(key,expected,value,guardKey,guard)
                sequence += "CAS_END revision=${result?.revision}"
                return result
            }
        }
        e.beforeRequest={req,params ->
            if(req.url.encodedPath in setOf("/fapi/v1/order","/fapi/v1/algoOrder","/fapi/v1/openOrders","/fapi/v1/openAlgoOrders","/fapi/v3/positionRisk"))
                sequence += "${req.method} ${req.url.encodedPath} client=${params["clientAlgoId"]?:params["origClientOrderId"]?:""} child=${params["orderId"]?:""} signed=${!params["signature"].isNullOrBlank()}"
        }
        val now=java.time.Instant.parse("2026-10-19T21:00:00Z").toEpochMilli()
        var policy=WilliamsEntryTimePolicy()
        val c=NativeFuturesCampaignCoordinator(tracked,clock={now}){e.adapter()}
        c.setEntryTimePolicyProvider{policy}
        assertTrue(c.reconcile().getBoolean("ok"));val a=c.submitPendingEntry(plan(dir));assertTrue(a.toString(),a.getBoolean("accepted"))
        if(lost){policy=WilliamsEntryTimePolicy("UTC_WINDOW","08:00","20:00");assertFalse(policy.allows(now));println("ENTRY_TIME_CLOSED ${dir.name}")}
        val p=e.algos.values.single();val signedChild=child(e,p)
        explicitFlat(e)
        fun terminal(){p.put("algoStatus","CANCELED").put("actualOrderId","42");if(!missing)e.orders["42"]=signedChild}
        if(lost){e.afterAlgoMutation={req,_->if(req.method=="DELETE") terminal()};e.loseCancelReply=true
            assertFalse(c.cancelPendingEntries("OUTSIDE_CONFIGURED_ENTRY_TIME").getBoolean("ok"));e.loseCancelReply=false}
        else terminal()
        val d=deletes(e);if(casFault)s.fault="before"
        val outcome=c.cancelPendingEntries("R59_STALE_PENDING_STATE");trace("cancel_first",s,e,outcome)
        assertEquals(d,deletes(e));assertEquals(1,postCount(e))
        if(missing || casFault) {
            assertFalse(outcome.getBoolean("ok"));assertEquals(1,reserve(s,e));assertEquals(0,s.successfulReleaseWrites)
            assertFalse(c.status().getBoolean("ready_for_new_entry"));if(missing)e.orders["42"]=signedChild
            s.fault=""
            val restart=NativeFuturesCampaignCoordinator(tracked){e.adapter()};val rec=restart.reconcile();trace("cancel_restart",s,e,rec)
            assertEquals(1,postCount(e));assertEquals(d,deletes(e))
            // A late zero-child observation may release only after a new full proof.
            assertTrue(row(s).has(FuturesCampaignSettlement.KEY));assertEquals(0,reserve(s,e))
            assertEquals(1,s.successfulReleaseWrites);restart.reconcile();assertEquals(1,s.successfulReleaseWrites)
        } else {
            assertTrue(outcome.toString(),outcome.getBoolean("ok"));assertEquals(0,reserve(s,e));assertEquals(1,s.successfulReleaseWrites)
            val r=row(s);assertEquals("42",r.getString("actual_entry_order_id"));assertEquals("0",r.getString("actual_entry_executed_qty"))
            val receipt=r.getJSONObject(FuturesCampaignSettlement.KEY);assertEquals(account(e),receipt.getString("account"))
            assertEquals(r.getLong("created_at_ms"),receipt.getLong("generation"))
            val restart=NativeFuturesCampaignCoordinator(tracked){e.adapter()};restart.reconcile();assertEquals(1,s.successfulReleaseWrites)
            assertEquals(0,reserve(s,e));assertEquals(1,postCount(e));assertEquals(d,deletes(e))
        }
        val lastCas=sequence.indexOfLast{it.startsWith("CAS_BEGIN")};assertTrue(lastCas>=0)
        val before=sequence.take(lastCas)
        assertTrue(before.any{it.startsWith("GET /fapi/v1/algoOrder") && it.contains("signed=true")})
        assertTrue(before.any{it.startsWith("GET /fapi/v1/order") && it.contains("child=42") && it.contains("signed=true")})
        assertTrue(before.any{it.startsWith("GET /fapi/v1/openOrders") && it.contains("signed=true")})
        assertTrue(before.any{it.startsWith("GET /fapi/v1/openAlgoOrders") && it.contains("signed=true")})
        assertTrue(before.any{it.startsWith("GET /fapi/v3/positionRisk") && it.contains("signed=true")})
        println("CALL_SEQUENCE ${dir.name} lost=$lost missing=$missing casFault=$casFault\n${sequence.joinToString("\n")}")
        assertEquals(0,e.tradeFills.length())
    }
    @Test fun signedZeroChildAlreadyTerminalLong()=cancellation(NativeFuturesCampaignCoordinator.Direction.LONG,false)
    @Test fun signedZeroChildLostCancellationShort()=cancellation(NativeFuturesCampaignCoordinator.Direction.SHORT,true)
    @Test fun signedZeroChildGuardedCasFailureThenRestart()=cancellation(NativeFuturesCampaignCoordinator.Direction.LONG,false,casFault=true)
    @Test fun lateChildAfterUnknownCancellationRequiresFreshProof()=cancellation(NativeFuturesCampaignCoordinator.Direction.SHORT,false,missing=true)
    private fun prepared(dir:NativeFuturesCampaignCoordinator.Direction,legacy:Boolean=false,fault:String="") {
        val s=SettlementTestStore();val e=CoordinatorTestExchange(dir)
        var crashed=false
        val crashStore=object:FuturesCampaignStateStore by s {
            override fun compareAndSwapState(key:String,expected:FuturesStateSnapshot,value:String):FuturesStateSnapshot? {
                val committed=s.compareAndSwapState(key,expected,value)
                if(key==SettlementFixture.key && committed!=null && JSONArray(value).optJSONObject(0)?.optString("entry_dispatch_phase")=="PREPARED_NO_DISPATCH_V1"){
                    crashed=true;throw AssertionError("LOCAL_PREPARE_CRASH")
                }
                return committed
            }
        }
        val c=NativeFuturesCampaignCoordinator(crashStore){e.adapter()};assertTrue(c.reconcile().getBoolean("ok"))
        try{c.submitPendingEntry(plan(dir));fail("PREPARED crash not reached")}catch(x:AssertionError){assertEquals("LOCAL_PREPARE_CRASH",x.message)}
        assertTrue(crashed);assertEquals(0,postCount(e));assertEquals(1,reserve(s,e));assertEquals(account(e),row(s).getString("entry_dispatch_account"))
        if(legacy){val a=JSONArray(s.readState(key));a.getJSONObject(0).remove("entry_dispatch_account");assertTrue(s.writeState(key,a.toString()))}
        s.fault=fault
        val restart=NativeFuturesCampaignCoordinator(s){e.adapter()};val result=restart.reconcile();trace("prepared_restart",s,e,result)
        assertEquals(0,postCount(e));assertEquals(0,deletes(e))
        if(legacy){assertFalse(result.getBoolean("ok"));assertEquals(1,reserve(s,e));assertEquals(0,s.successfulReleaseWrites)}
        else {
            if(fault.isNotBlank()) {
                assertFalse(result.getBoolean("ok"));assertFalse(restart.status().getBoolean("ready_for_new_entry"))
                assertEquals(if(fault=="before")1 else 0,reserve(s,e));assertEquals(if(fault=="before")0 else 1,s.successfulReleaseWrites)
                s.fault="";val recovered=NativeFuturesCampaignCoordinator(s){e.adapter()}.reconcile();trace("prepared_cas_restart",s,e,recovered)
            } else assertTrue(result.toString(),result.getBoolean("ok"))
            assertTrue(futuresEntryNeverDispatched(row(s),true));assertEquals(0,reserve(s,e));assertEquals(1,s.successfulReleaseWrites)
            restart.reconcile();assertEquals(1,s.successfulReleaseWrites);assertEquals(0,postCount(e));assertEquals(0,deletes(e))
        }
    }
    @Test fun actualPreparedCrashWithAccountLong()=prepared(NativeFuturesCampaignCoordinator.Direction.LONG)
    @Test fun actualPreparedCrashWithAccountShort()=prepared(NativeFuturesCampaignCoordinator.Direction.SHORT)
    @Test fun legacyPreparedWithoutAccountRetainsReserve()=prepared(NativeFuturesCampaignCoordinator.Direction.LONG,true)
    @Test fun preparedCasBeforeCommitRetainsThenRecovers()=prepared(NativeFuturesCampaignCoordinator.Direction.LONG,fault="before")
    @Test fun preparedCasResponseLostAfterCommitDoesNotReleaseTwice()=prepared(NativeFuturesCampaignCoordinator.Direction.SHORT,fault="after")
    @Test fun missingChildIdOrLatePositiveExecutionNeverProvesZero() {
        for (scenario in listOf("ABSENT_ID","MISSING_CHILD","LATE_POSITIVE")) {
            val s=SettlementTestStore();val e=CoordinatorTestExchange(NativeFuturesCampaignCoordinator.Direction.LONG)
            val c=NativeFuturesCampaignCoordinator(s){e.adapter()};assertTrue(c.reconcile().getBoolean("ok"));assertTrue(c.submitPendingEntry(plan(e.direction)).getBoolean("accepted"))
            val p=e.algos.values.single();p.put("algoStatus","CANCELED")
            if(scenario=="ABSENT_ID")p.remove("actualOrderId") else p.put("actualOrderId","42")
            explicitFlat(e);val d=deletes(e);val n=postCount(e)
            val result=c.cancelPendingEntries("R59_STALE_PENDING_STATE");trace("negative_$scenario",s,e,result)
            assertFalse(result.getBoolean("ok"));assertEquals(1,reserve(s,e));assertEquals(0,s.successfulReleaseWrites)
            if(scenario=="LATE_POSITIVE")e.orders["42"]=child(e,p,"0.25")
            val restart=NativeFuturesCampaignCoordinator(s){e.adapter()};val rec=restart.reconcile();trace("negative_restart_$scenario",s,e,rec)
            assertFalse(rec.getBoolean("ok"));assertEquals(1,reserve(s,e));assertFalse(row(s).has(FuturesCampaignSettlement.KEY))
            assertEquals(0,s.successfulReleaseWrites);assertFalse(restart.status().getBoolean("ready_for_new_entry"));assertEquals(d,deletes(e));assertEquals(n,postCount(e))
        }
    }
    @Test fun legacyProtectionOwnershipDoesNotEquateTerminalLifecycleWithRelease() {
        val legacy=JSONObject().put("exchange_status","FILLED").put("order_status","FILLED").put("campaign_status","CLOSED_OR_STOPPED")
        assertTrue(isEntryCampaignReserved(legacy));val decision=settlementRiskDecision(legacy,null)
        assertEquals(SettlementRiskState.UNKNOWN,decision.state);assertEquals("SETTLEMENT_LEGACY_RECEIPT_MISSING",decision.reason)
        println("LEGACY_PROTECTION $decision")
    }
    @Test fun safetyCallerRevalidatesAfterRestartWithoutAnotherPost() {
        val s=SettlementTestStore();val e=CoordinatorTestExchange(NativeFuturesCampaignCoordinator.Direction.LONG)
        val c=NativeFuturesCampaignCoordinator(s){e.adapter()};assertTrue(c.reconcile().getBoolean("ok"))
        assertTrue(c.submitPendingEntry(plan(e.direction)).getBoolean("accepted"));e.fill();assertTrue(c.reconcile().getBoolean("ok"))
        e.liquidation="96";val request=c.reconcile().getJSONArray("required_safety_exits").getJSONObject(0)
        val result=c.executeRequiredSafetyExit(request);trace("safety_result",s,e,result)
        assertTrue(result.getBoolean("reduction_confirmed"));assertFalse(result.getBoolean("retry_permitted"));assertEquals("UNKNOWN",result.getString("settlement_status"))
        val p=e.posts("/fapi/v1/order");assertEquals(1,p);assertEquals(0.0,e.quantity,0.0)
        fun exit():JSONObject { val a=JSONArray(s.readState(key));return (0 until a.length()).map{a.getJSONObject(it)}.single{it.optString("intent_role")=="EXIT"} }
        val durable=exit();val id=durable.getString("client_id");val exchangeId=durable.getString("exchange_order_id")
        assertEquals("EXIT_CONFIRMED",durable.getString("exchange_status"));assertEquals("FILLED",durable.getString("order_status"))
        assertTrue(durable.getString("executed_qty").toBigDecimal().signum()>0)
        println("DURABLE_EXIT id=$id exchange=$exchangeId executed=${durable.optString("executed_qty")} status=${durable.optString("exchange_status")}")
        val restarted=NativeFuturesCampaignCoordinator(s){e.adapter()};val rec=restarted.reconcile();val again=restarted.executeRequiredSafetyExit(request)
        assertEquals(id,exit().getString("client_id"));assertEquals(exchangeId,exit().getString("exchange_order_id"));assertEquals(0,durable.getString("executed_qty").toBigDecimal().compareTo(exit().getString("executed_qty").toBigDecimal()))
        trace("safety_downstream",s,e,again);println("SAFETY_RECONCILE ${rec.optBoolean("ok")} ${rec.optString("blocker")}")
        assertFalse(again.getBoolean("ok"));assertEquals(p,e.posts("/fapi/v1/order"));assertFalse(restarted.status().getBoolean("ready_for_new_entry"))
    }
}
