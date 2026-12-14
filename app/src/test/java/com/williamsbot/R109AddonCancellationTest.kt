package com.williamsbot

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Persisted child finality controls. The owner position is deliberately not
 * an input: it can predate the child and says nothing about child execution. */
class R109AddonCancellationTest {
    private fun child(status:String="CANCELED", lifecycle:String="CLOSED_OR_STOPPED") = JSONObject()
        .put("intent_role","ADD_ON").put("entry_client_id","owner").put("client_id","child")
        .put("kind","STOP").put("order_status",status).put("campaign_status",lifecycle)
        .put("executed_qty","0").put("risk_quote_usdt","1.2345")
    private fun terminal()=JSONObject().put("algoStatus","CANCELED").put("actualOrderId","0")
    @Test fun signedUntriggeredConditionalCanRetire() {
        val row=child("NEW","ENTRY_PENDING")
        assertEquals("CLOSED_OR_STOPPED",futuresAddonCancellationLifecycle(row,terminal(),false))
        row.put("order_status","CANCELED").put("campaign_status","CLOSED_OR_STOPPED")
        assertFalse(futuresAddonBlocksNewAddition(row));assertFalse(futuresAddonRetainsRisk(row))
    }
    @Test fun terminalWithoutActualOrderIdIsNotCancellationProof() {
        val row=child("NEW","ENTRY_PENDING")
        assertEquals("FILL_CONFIRMATION_PENDING",futuresAddonCancellationLifecycle(row,JSONObject().put("algoStatus","CANCELED"),false))
        row.put("order_status","CANCELED").put("campaign_status","FILL_CONFIRMATION_PENDING")
        assertTrue(futuresAddonBlocksNewAddition(row));assertTrue(futuresAddonRetainsRisk(row))
    }
    @Test fun ownerOpenDoesNotResolveOldAmbiguousCancellation() {
        val row=child("CANCELED","POSITION_OPEN")
        assertTrue(futuresAddonBlocksNewAddition(row));assertTrue(futuresAddonRetainsRisk(row))
    }
    @Test fun uncertainCancellationAndSpawnedChildPreserveRisk() {
        for (proof in listOf(null,terminal().put("actualOrderId","123"),terminal().put("executedQty","0.1")))
            assertEquals("FILL_CONFIRMATION_PENDING",futuresAddonCancellationLifecycle(child("NEW","ENTRY_PENDING"),proof,false))
        for(status in listOf("UNKNOWN","NEW","CANCEL_PENDING","CANCEL_SUBMISSION_UNKNOWN","PARTIALLY_FILLED","FINISHED")) {
            val row=child(status,"ENTRY_PENDING")
            assertTrue(status,futuresAddonBlocksNewAddition(row));assertTrue(status,futuresAddonRetainsRisk(row))
        }
    }
    @Test fun lateOrPartialExecutionCannotBeConvertedToUnfilled() {
        val row=child("CANCELED","ENTRY_PENDING").put("cancel_prior_order_status","PARTIALLY_FILLED")
        assertEquals("FILL_CONFIRMATION_PENDING",futuresAddonCancellationLifecycle(row,terminal(),true))
        assertEquals("FILL_CONFIRMATION_PENDING",futuresAddonCancellationLifecycle(row,terminal(),false))
        row.put("campaign_status","CLOSED_OR_STOPPED")
        assertTrue(futuresAddonRetainsRisk(row));assertTrue(futuresAddonBlocksNewAddition(row))
    }
    @Test fun malformedOrConflictingPersistedObservationsRemainBlockedAfterSerialization() {
        for(qty in listOf("bad","-1","0.000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000001")) {
            val row=JSONObject(child().put("executed_qty",qty).toString())
            assertTrue(futuresAddonBlocksNewAddition(row))
        }
        val missing=child().apply { remove("executed_qty") }
        assertTrue(futuresAddonBlocksNewAddition(missing));assertTrue(futuresAddonRetainsRisk(missing))
        val conflicting=child().put("entry_fill_observation_blocker","ENTRY_FILL_QUANTITY_CONFLICT")
        assertTrue(futuresAddonBlocksNewAddition(conflicting));assertTrue(futuresAddonRetainsRisk(conflicting))
    }
    @Test fun filledChildKeepsOriginalObligationAndRequiresReconciledLifecycle() {
        val row=child("FILLED","FILL_CONFIRMATION_PENDING").put("executed_qty","0.5").put("actual_entry_executed_qty","0.5")
        assertTrue(futuresAddonBlocksNewAddition(row));assertTrue(futuresAddonRetainsRisk(row))
        row.put("campaign_status","CLOSED_OR_STOPPED")
        assertFalse(futuresAddonBlocksNewAddition(row));assertTrue(futuresAddonRetainsRisk(row))
        row.put("actual_entry_executed_qty","0.4")
        assertTrue(futuresAddonBlocksNewAddition(row));assertTrue(futuresAddonRetainsRisk(row))
    }
    @Test fun standardCancellationRequiresExplicitZero() {
        val row=child("NEW","ENTRY_PENDING").put("kind","LIMIT")
        val order=JSONObject().put("status","CANCELED")
        assertEquals("FILL_CONFIRMATION_PENDING",futuresAddonCancellationLifecycle(row,order,false))
        assertEquals("CLOSED_OR_STOPPED",futuresAddonCancellationLifecycle(row,order.put("executedQty","0"),false))
    }
}
