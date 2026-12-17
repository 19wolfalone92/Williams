package com.williamsbot

import java.math.BigDecimal
import java.util.Locale

/** Cumulative matching-engine order observation, NOT a trade/fee receipt. */
internal data class FuturesCumulativeEntryFill(
    val orderId: String, val quantity: String, val average: String, val status: String
)

internal fun canonicalEntryFillStatus(status: String): String =
    status.uppercase(Locale.US).let { if (it == "CANCELLED") "CANCELED" else it }

private val cumulativeTerminal = setOf("FILLED", "CANCELED", "EXPIRED", "EXPIRED_IN_MATCH", "REJECTED")
private val cumulativeKnownStatuses = cumulativeTerminal + setOf("NEW", "PARTIALLY_FILLED")

private fun cumulativeNumber(raw: String): BigDecimal? = raw.toBigDecimalOrNull()?.takeIf {
    it.signum() >= 0 && it.precision() <= 128 && it.scale() in -128..128
}

/** A later receipt cannot erase a fill, replace its identity, or change terminal facts.
 * A conflict needs external reconciliation. It is not a new order authority.
 */
internal fun futuresCumulativeEntryFillBlocker(
    previous: FuturesCumulativeEntryFill?, observed: FuturesCumulativeEntryFill
): String? {
    if (observed.orderId.isBlank()) return "ENTRY_FILL_IDENTITY_UNPROVEN"
    val qty = cumulativeNumber(observed.quantity) ?: return "ENTRY_FILL_QUANTITY_OR_PRICE_UNPROVEN"
    val avg = cumulativeNumber(observed.average) ?: return "ENTRY_FILL_QUANTITY_OR_PRICE_UNPROVEN"
    val status = canonicalEntryFillStatus(observed.status)
    if (status !in cumulativeKnownStatuses) return "ENTRY_FILL_STATUS_UNPROVEN"
    if ((status in setOf("FILLED", "PARTIALLY_FILLED") && qty.signum() == 0) ||
        (qty.signum() > 0 && status !in (cumulativeTerminal - "REJECTED" + "PARTIALLY_FILLED")))
        return "ENTRY_FILL_QUANTITY_OR_PRICE_UNPROVEN"
    if (previous != null) {
        val oldQty = cumulativeNumber(previous.quantity) ?: return "ENTRY_FILL_HISTORY_UNPROVEN"
        val oldAvg = cumulativeNumber(previous.average) ?: return "ENTRY_FILL_HISTORY_UNPROVEN"
        val oldStatus = canonicalEntryFillStatus(previous.status)
        if (oldStatus !in cumulativeKnownStatuses) return "ENTRY_FILL_HISTORY_UNPROVEN"
        if ((previous.orderId.isNotBlank() && previous.orderId != observed.orderId) || qty < oldQty ||
            (oldStatus in cumulativeTerminal && (qty.compareTo(oldQty) != 0 || status != oldStatus)) ||
            (qty.compareTo(oldQty) == 0 && oldAvg.signum() > 0 && avg.compareTo(oldAvg) != 0))
            return "ENTRY_FILL_CUMULATIVE_CONFLICT"
    }
    return null
}
