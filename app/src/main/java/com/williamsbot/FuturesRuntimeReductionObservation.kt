package com.williamsbot

import org.json.JSONObject

/** Reporting only. This consumes the fresh result from the coordinator call
 * behind the Execution Door. It is not a settlement or retry authorization.
 * Missing, inconsistent or stale identity stays on the existing failure path. */
internal fun runtimeConfirmedReductionPendingSettlement(
    result: JSONObject, symbol: String, direction: String, clientId: String,
    requestedQuantity: String, positionBefore: String, partial: Boolean
): String? {
    if (result.opt("ok") != false || result.opt("reduction_confirmed") != true ||
        result.opt("reconcile_required") != true || result.opt("retry_permitted") != false ||
        result.optString("settlement_status") != "UNKNOWN" ||
        result.optString("state") != "RECONCILE_REQUIRED" ||
        result.opt("flat_confirmed") != !partial ||
        (if (partial) result.opt("partial_reduction") != true else result.has("partial_reduction") && result.opt("partial_reduction") != false)) return null
    val order = result.optJSONObject("order") ?: return null
    val side = when (direction) { "LONG" -> "SELL"; "SHORT" -> "BUY"; else -> return null }
    if (symbol.isBlank() || clientId.isBlank() || order.optString("symbol") != symbol ||
        order.optString("clientOrderId") != clientId || (order.optString("orderId").toLongOrNull() ?: 0L) <= 0L ||
        order.optString("side") != side || order.optString("positionSide") != "BOTH" ||
        order.optString("status") != "FILLED" || order.optString("type") != "MARKET" ||
        !order.optString("reduceOnly").equals("true", true)) return null
    val requested = requestedQuantity.toBigDecimalOrNull() ?: return null
    val before = positionBefore.toBigDecimalOrNull() ?: return null
    val executed = order.optString("executedQty").toBigDecimalOrNull() ?: return null
    val original = order.optString("origQty").toBigDecimalOrNull() ?: return null
    if (requested.signum() <= 0 || before.signum() != (if (direction == "LONG") 1 else -1) ||
        executed.compareTo(requested) != 0 || original.compareTo(requested) != 0) return null
    val remainder = before.abs().subtract(executed)
    if (partial) {
        if (remainder.signum() <= 0 || result.optString("remaining_qty").toBigDecimalOrNull()?.compareTo(remainder) != 0) return null
    } else if (remainder.signum() != 0 || (result.has("remaining_qty") &&
            result.optString("remaining_qty").toBigDecimalOrNull()?.signum() != 0)) return null
    return "confirmed_reduce_only=" + executed.toPlainString() + "; remaining=" + remainder.toPlainString() +
        "; exit_client_id=" + clientId + "; settlement=UNKNOWN; retry_permitted=false; reconciliation_required=true; " +
        "blocker=" + result.optString("blocker", "SETTLEMENT_PROOF_UNAVAILABLE").take(240)
}
