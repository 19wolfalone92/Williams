package com.williamsbot

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Actual coordinator and its signed request code. The original shared peer
 * intercepts every HTTP request; this never reaches a real exchange. */
class FuturesPredispatchLifecycleRecoveryTest {
    private val key=SettlementFixture.key
    private fun plan(dir:NativeFuturesCampaignCoordinator.Direction) =
        NativeFuturesCampaignCoordinator.EntryPlan("BTCUSDT",dir,NativeFuturesCampaignCoordinator.EntryKind.STOP,
            "1",if(dir.name=="LONG")"101" else "99",if(dir.name=="LONG")"95" else "105",
            "W2E_RECOVERY_${dir.name}",0.002,leverage=2)
    private fun row(s:FuturesCampaignStateStore)=JSONArray(s.readState(key)).getJSONObject(0)
    private fun view(s:FuturesCampaignStateStore,e:CoordinatorTestExchange)=
        FuturesReservationJournal.capture(s,key,s.readState(key)!!,e.adapter().entryFinancialAccountFingerprint())
    private fun reserve(s:FuturesCampaignStateStore,e:CoordinatorTestExchange):Int {
        val v=view(s,e);return futuresCampaignRiskRows(v.getJSONObject(0),v).size
    }
    private fun assertNoEntry(e:CoordinatorTestExchange) {
        assertEquals(0,e.posts("/fapi/v1/algoOrder"));assertEquals(0,e.posts("/fapi/v1/order"))
    }
    @Test fun actualRejectedPreparationPersistsWithoutReleaseAndRecoversOnce() {
        for(dir in NativeFuturesCampaignCoordinator.Direction.entries) {
            val s=SettlementTestStore();val e=CoordinatorTestExchange(dir)
            val c=NativeFuturesCampaignCoordinator(s){e.adapter()}
            assertTrue(c.reconcile().getBoolean("ok"));e.badConfirmation=true;s.fault="before"
            val result=c.submitPendingEntry(plan(dir))
            assertFalse(result.toString(),result.getBoolean("accepted"));assertFalse(result.getBoolean("order_mutation_attempted"))
            assertEquals("UNKNOWN",result.getString("settlement_status"));assertTrue(result.getString("error").isNotBlank())
            val staged=row(s);assertEquals("REJECTED",staged.getString("order_status"));assertEquals("CLOSED_OR_STOPPED",staged.getString("campaign_status"))
            val proof=staged.getJSONObject(FuturesCampaignSettlement.NO_DISPATCH_OBSERVATION).getJSONObject("proof")
            assertEquals(e.adapter().entryFinancialAccountFingerprint(),proof.getString("account"))
            assertEquals(staged.getLong("created_at_ms"),proof.getLong("generation"));assertEquals(staged.getString("client_id"),proof.getString("owner"))
            assertEquals(result.getString("error"),staged.getString("error"));assertFalse(staged.has(FuturesCampaignSettlement.KEY))
            assertEquals(1,reserve(s,e));assertFalse(c.status().getBoolean("ready_for_new_entry"));assertNoEntry(e)
            s.fault="";e.badConfirmation=false
            val restarted=NativeFuturesCampaignCoordinator(s){e.adapter()};restarted.reconcile()
            assertTrue(row(s).has(FuturesCampaignSettlement.KEY));assertEquals(0,reserve(s,e));assertEquals(1,s.successfulReleaseWrites)
            restarted.reconcile();assertEquals(1,s.successfulReleaseWrites);assertNoEntry(e)
        }
    }
    @Test fun actualPreparedObservationCasFailureKeepsExactPriorAndDiagnostic() {
        val s=SettlementTestStore();val e=CoordinatorTestExchange(NativeFuturesCampaignCoordinator.Direction.LONG)
        val guarded=object:FuturesCampaignStateStore by s {
            override fun compareAndSwapState(key:String,expected:FuturesStateSnapshot,value:String):FuturesStateSnapshot? {
                if(key==SettlementFixture.key && value.contains(FuturesCampaignSettlement.NO_DISPATCH_OBSERVATION)) return null
                return s.compareAndSwapState(key,expected,value)
            }
        }
        val c=NativeFuturesCampaignCoordinator(guarded){e.adapter()};assertTrue(c.reconcile().getBoolean("ok"));e.badConfirmation=true
        val result=c.submitPendingEntry(plan(e.direction));assertFalse(result.getBoolean("accepted"));assertFalse(result.getBoolean("order_mutation_attempted"))
        assertEquals("UNKNOWN",result.getString("settlement_status"));assertTrue(result.getString("error").isNotBlank())
        assertEquals("SUBMISSION_UNKNOWN",row(s).getString("order_status"));assertFalse(row(s).has(FuturesCampaignSettlement.NO_DISPATCH_OBSERVATION))
        assertEquals(1,reserve(s,e));assertEquals(0,s.successfulReleaseWrites);assertFalse(c.status().getBoolean("ready_for_new_entry"));assertNoEntry(e)
    }
    @Test fun actualConfirmedParentCancellationWithoutChildRetainsRiskAndNoDeleteRetry() {
        val s=SettlementTestStore();val e=CoordinatorTestExchange(NativeFuturesCampaignCoordinator.Direction.LONG)
        val c=NativeFuturesCampaignCoordinator(s){e.adapter()};assertTrue(c.reconcile().getBoolean("ok"))
        val accepted=c.submitPendingEntry(plan(e.direction));assertTrue(accepted.toString(),accepted.getBoolean("accepted"))
        e.loseCancelReply=true;assertFalse(c.cancelPendingEntries("OUTSIDE_CONFIGURED_ENTRY_TIME").getBoolean("ok"))
        val deletes=e.requests.count{it.method=="DELETE"};e.loseCancelReply=false
        val observation=c.cancelPendingEntries("OUTSIDE_CONFIGURED_ENTRY_TIME")
        assertFalse(observation.toString(),observation.getBoolean("ok"));assertEquals("UNKNOWN",observation.getString("settlement_status"))
        assertEquals(1,observation.getInt("terminal_entry_observations_after_cancel"));assertFalse(observation.getBoolean("retry_permitted"))
        assertEquals(deletes,e.requests.count{it.method=="DELETE"});assertEquals("CANCELED",row(s).getString("order_status"))
        assertEquals(1,reserve(s,e));assertFalse(c.status().getBoolean("ready_for_new_entry"));assertEquals(1,e.posts("/fapi/v1/algoOrder"))
    }
    @Test fun actualSafetyReductionDoesNotRepeatAfterUnknownSettlement() {
        val s=SettlementTestStore();val e=CoordinatorTestExchange(NativeFuturesCampaignCoordinator.Direction.LONG)
        val c=NativeFuturesCampaignCoordinator(s){e.adapter()};assertTrue(c.reconcile().getBoolean("ok"))
        val accepted=c.submitPendingEntry(plan(e.direction));assertTrue(accepted.toString(),accepted.getBoolean("accepted"));e.fill()
        assertTrue(c.reconcile().getBoolean("ok"));e.liquidation="96"
        val request=c.reconcile().getJSONArray("required_safety_exits").getJSONObject(0)
        val reduced=c.executeRequiredSafetyExit(request)
        assertEquals(1,e.posts("/fapi/v1/order"));assertEquals(0.0,e.quantity,0.0)
        assertTrue(reduced.toString(),reduced.getBoolean("reduction_confirmed"));assertEquals("UNKNOWN",reduced.getString("settlement_status"))
        assertFalse(reduced.getBoolean("retry_permitted"));assertFalse(c.status().getBoolean("ready_for_new_entry"))
        assertFalse(c.executeRequiredSafetyExit(request).getBoolean("ok"));assertEquals(1,e.posts("/fapi/v1/order"))
    }
}
