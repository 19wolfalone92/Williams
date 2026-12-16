package com.williamsbot

import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal
import java.math.MathContext

internal data class PendingRiskRemediation(
    val symbol: String,
    val clientId: String,
    val measuredOpenRiskPct: Double,
    val totalWithPendingRiskPct: Double
)

/**
 * Conservative, read-only response to an already confirmed portfolio-risk breach.
 * A verified pending (unfilled) entry may be canceled; owned live positions and
 * their protective stops are NEVER eligible. The exchange remains authoritative:
 * a separate exact-id cancel/read-back must still confirm terminal order state.
 */
internal fun proposePendingRiskRemediation(
    blocker: String,
    positions: JSONArray,
    intents: JSONArray,
    equityUsdt: BigDecimal?
): PendingRiskRemediation? {
    if (!blocker.startsWith("ACTUAL_FUTURES_RISK_EXCEEDS_PORTFOLIO_CAP:") ||
        equityUsdt == null || equityUsdt.signum() <= 0 || equityUsdt.precision() > 128 ||
        equityUsdt.scale() !in -128..128) return null
    val cap = equityUsdt * BigDecimal("0.006")
    val open = mutableSetOf<String>()
    val seen = mutableSetOf<String>()
    for (i in 0 until positions.length()) {
        val row = positions.optJSONObject(i) ?: return null
        val symbol = row.optString("symbol").trim().uppercase()
        val qty = row.optString("positionAmt").toBigDecimalOrNull() ?: return null
        if (symbol.isBlank() || !seen.add(symbol) || qty.precision() > 128 || qty.scale() !in -128..128) return null
        if (qty.signum() != 0) open += symbol
    }
    val active = futuresContinuousQuoteRiskRows(intents) ?: return null
    // Do not cancel an initial order if any retained addition needs separate reconciliation.
    if (active.any { it.optString("intent_role", "ENTRY") != "ENTRY" }) return null
    val live = active.filter { campaignLifecycleStatus(it) == "OPEN_PROTECTED" }
    val pending = active.filter { campaignLifecycleStatus(it) == "ENTRY_PENDING" }
    if (live.size + pending.size != active.size || pending.isEmpty() ||
        live.map { it.optString("symbol").uppercase() }.toSet() != open || live.size != open.size) return null
    var measured = BigDecimal.ZERO
    for (row in live) {
        if (!row.optBoolean("strategy_ownership_verified") || row.optString("protection_status") != "PROTECTED") return null
        val actual = row.optString("actual_all_in_stop_loss_usdt").toBigDecimalOrNull()
            ?.takeIf { it.signum() > 0 && it.precision() <= 256 && it.scale() in -256..256 } ?: return null
        val reserved = futuresQuoteRiskDecimal(row) ?: return null
        if (actual > equityUsdt * BigDecimal("0.0025")) return null
        measured += maxOf(actual, reserved)
    }
    if (measured > cap) return null
    var total = measured
    val pendingSymbols = mutableSetOf<String>()
    for (row in pending) {
        val symbol = row.optString("symbol").trim().uppercase()
        val risk = futuresQuoteRiskDecimal(row) ?: return null
        if (symbol.isBlank() || symbol in open || !pendingSymbols.add(symbol) || !row.optBoolean("strategy_ownership_verified") ||
            exchangeOrderStatus(row) !in setOf("NEW", "PENDING", "WORKING", "ACCEPTED") ||
            row.optString("client_id").isBlank() ||
            row.optString("executed_qty").toBigDecimalOrNull()?.signum() != 0) return null
        total += risk
    }
    if (total <= cap) return null
    val newest = pending.maxByOrNull { it.optLong("created_at_ms") } ?: return null
    // Ratios are reporting only; the eligibility decision above is exact money.
    return PendingRiskRemediation(newest.optString("symbol"), newest.optString("client_id"),
        measured.divide(equityUsdt, MathContext.DECIMAL128).toDouble(),
        total.divide(equityUsdt, MathContext.DECIMAL128).toDouble())
}
