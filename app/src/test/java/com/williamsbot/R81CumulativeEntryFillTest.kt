package com.williamsbot

import org.junit.Assert.*
import org.junit.Test

class R81CumulativeEntryFillTest {
    private fun fill(q:String,status:String,avg:String="100",id:String="42") =
        FuturesCumulativeEntryFill(id,q,avg,status)
    @Test fun partialRemainderCanCompleteButCannotEraseQuantity() {
        val prior=fill("0.5","PARTIALLY_FILLED")
        assertNull(futuresCumulativeEntryFillBlocker(prior,fill("1","FILLED","101")))
        assertNull(futuresCumulativeEntryFillBlocker(prior,fill("0.50","CANCELLED")))
        assertNotNull(futuresCumulativeEntryFillBlocker(prior,fill("0","CANCELED","0")))
        assertNotNull(futuresCumulativeEntryFillBlocker(prior,fill("0.5","CANCELED","101")))
    }
    @Test fun terminalAndIdentityConflictsRemainNonAuthoritative() {
        val terminal=fill("0.5","CANCELED")
        assertNull(futuresCumulativeEntryFillBlocker(terminal,fill("0.500","CANCELLED")))
        assertNotNull(futuresCumulativeEntryFillBlocker(terminal,fill("1","FILLED")))
        assertNotNull(futuresCumulativeEntryFillBlocker(terminal,fill("0.5","CANCELED",id="43")))
        assertNotNull(futuresCumulativeEntryFillBlocker(null,fill("0","FILLED")))
        assertNotNull(futuresCumulativeEntryFillBlocker(null,fill("NaN","PARTIALLY_FILLED")))
    }
    @Test fun unknownOrderStatusCannotBecomeAuthoritativeEvenAtZeroQuantity() {
        val prior = fill("0", "NEW", "0")
        for (status in listOf("", "UNKNOWN", "ACKNOWLEDGED", "PARTIAL", "NEW ", "NOT_A_STATUS")) {
            val observed = fill("0", status, "0")
            assertEquals(status, "ENTRY_FILL_STATUS_UNPROVEN", futuresCumulativeEntryFillBlocker(null, observed))
            assertEquals(status, "ENTRY_FILL_STATUS_UNPROVEN", futuresCumulativeEntryFillBlocker(prior, observed))
        }
        for (status in listOf("NEW", "CANCELED", "CANCELLED", "EXPIRED", "EXPIRED_IN_MATCH", "REJECTED")) {
            assertNull(status, futuresCumulativeEntryFillBlocker(null, fill("0", status, "0")))
        }
    }
    @Test fun corruptStoredStatusRequiresReconciliationInsteadOfImplicitRecovery() {
        for (status in listOf("", "UNKNOWN")) {
            assertEquals("ENTRY_FILL_HISTORY_UNPROVEN",
                futuresCumulativeEntryFillBlocker(fill("0", status, "0"), fill("0", "NEW", "0")))
        }
    }
}
