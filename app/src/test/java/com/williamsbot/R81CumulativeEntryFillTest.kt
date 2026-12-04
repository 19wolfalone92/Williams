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
}
