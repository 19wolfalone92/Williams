package com.williamsbot

/** Revision zero denotes an absent key; null revision is only for legacy in-memory stores. */
internal data class FuturesStateSnapshot(val value: String?, val revision: Long? = null)

internal data class FuturesStatePair(val journal:FuturesStateSnapshot,val ledger:FuturesStateSnapshot)

/** The same durable journal contract is exercised by coordinator integration tests. */
internal interface FuturesCampaignStateStore {
    fun readState(key: String): String?
    fun writeState(key: String, value: String): Boolean

    // Legacy implementations (e.g. lightweight unit-test journals) do not
    // advertise a monotonic revision. The SQLite runtime overrides both methods.
    fun readVersionedState(key: String): FuturesStateSnapshot = FuturesStateSnapshot(readState(key))
    /** Both keys must be read from one authoritative storage snapshot. */
    fun readVersionedPair(journalKey:String,ledgerKey:String):FuturesStatePair? = null
    fun compareAndSwapState(key: String, expected: FuturesStateSnapshot, value: String): FuturesStateSnapshot? =
        synchronized(this) {
            if (readVersionedState(key) != expected || !writeState(key, value)) null
            else FuturesStateSnapshot(value)
        }
    /** A release may depend on a separate financial ledger snapshot. Both
     * revisions must be checked inside the same durable transaction. Stores
     * without this capability must not certify settlement. */
    fun compareAndSwapStateWithGuard(key:String,expected:FuturesStateSnapshot,value:String,
        guardKey:String,guard:FuturesStateSnapshot):FuturesStateSnapshot? = null

}
