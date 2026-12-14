package com.williamsbot

import org.json.JSONArray
import org.json.JSONObject

/**
 * Read-only cockpit reserved-risk projection.
 *
 * Previous dashboard status called futuresCampaignReservedRisk(owner, journal)
 * for every non-terminal owner. That re-scanned the ENTIRE 400+ row durable
 * journal (O(N²)) every five seconds, even with no open position.
 *
 * The same settlement-aware reservation predicate is used here. Validating
 * a receipt may inspect the linked rows. This helper is a DISPLAY projection only; never authorize a trade or retire an intent here.
 * Unknown risk retains conservativeRiskReservation(..., 0.006). Malformed
 * child fill status raises exactly as the original per-owner computation.
 */
internal fun futuresCockpitTotalReservedRisk(intents: JSONArray): Double {
    val ownersByClientId = mutableMapOf<String, Int>()
    val unresolvedTerminalIds=mutableSetOf<String>()
    var total = 0.0
    var owners = 0
    for (i in 0 until intents.length()) {
        val row = intents.optJSONObject(i) ?: continue
        if (row.optString("intent_role", "ENTRY") != "ENTRY" ||
            !isEntryCampaignReserved(row,intents)) continue
        owners++
        val clientId = row.optString("client_id")
        if(campaignLifecycleStatus(row)=="CLOSED_OR_STOPPED") unresolvedTerminalIds+=clientId
        ownersByClientId[clientId] = (ownersByClientId[clientId] ?: 0) + 1
        total += conservativeRiskReservation(row.optDouble("risk_pct", Double.NaN), 0.006)
    }
    if (owners == 0) return 0.0
    for (i in 0 until intents.length()) {
        val child = intents.optJSONObject(i) ?: error("Malformed Futures risk journal")
        if (child.optString("intent_role") != "ADD_ON") continue
        val count = ownersByClientId[child.optString("entry_client_id")] ?: continue
        // Preserve the existing diagnostic failure for malformed quantity strings.
        child.optString("executed_qty", "0").toBigDecimalOrNull()
            ?: error("Malformed child fill reservation")
        if (child.optString("entry_client_id") in unresolvedTerminalIds || futuresAddonRetainsRisk(child)) {
            val risk = conservativeRiskReservation(
                child.optDouble("risk_pct", Double.NaN), 0.006)
            repeat(count) { total += risk }
        }
    }
    return total
}

internal data class FuturesCockpitRiskProjection(val pct:Double,val status:String,val reason:String?)

/** Actual dashboard projection. Invalid unrelated rows are reported separately
 * from a legacy terminal owner. Unknown money uses the existing conservative
 * 0.006 fallback per unaccounted row; no unknown budget is marked available. */
internal fun futuresCockpitRiskProjection(intents:JSONArray?):FuturesCockpitRiskProjection {
    if(intents==null) return FuturesCockpitRiskProjection(.006,"UNKNOWN","RISK_JOURNAL_UNAVAILABLE")
    val reasons=linkedSetOf<String>();var total=0.0
    val rows=(0 until intents.length()).mapNotNull { i ->
        intents.optJSONObject(i) ?: run { reasons.add("RISK_JOURNAL_MALFORMED_ROW");total+=.006;null }
    }
    val owners=rows.filter { it.optString("intent_role","ENTRY")=="ENTRY" }
    val ids=owners.map { it.optString("client_id") }.toSet()
    if(ids.size!=owners.size || "" in ids) reasons.add("RISK_OWNER_IDENTITY_UNKNOWN")
    if(rows.any { it.optString("intent_role","ENTRY") !in setOf("ENTRY","ADD_ON","EXIT") }) reasons.add("RISK_JOURNAL_ROLE_UNKNOWN")
    fun reserve(row:JSONObject) {
        val risk=row.optDouble("risk_pct",Double.NaN)
        if(!risk.isFinite() || risk<=0) reasons.add("RISK_AMOUNT_UNKNOWN")
        total+=conservativeRiskReservation(risk,.006)
    }
    for(owner in owners) {
        val decision=settlementRiskDecision(owner,intents)
        if(decision.state==SettlementRiskState.RELEASED) continue
        if(decision.state==SettlementRiskState.UNKNOWN) reasons.add(decision.reason ?: "SETTLEMENT_PROOF_UNKNOWN")
        reserve(owner)
        for(child in rows.filter { it.optString("intent_role")=="ADD_ON" && it.optString("entry_client_id")==owner.optString("client_id") }) {
            val retains=runCatching { futuresAddonRetainsRisk(child) }.getOrElse { reasons.add("RISK_CHILD_FILL_UNKNOWN");true }
            if(campaignLifecycleStatus(owner)=="CLOSED_OR_STOPPED" || retains) reserve(child)
        }
    }
    for(child in rows.filter { it.optString("intent_role")=="ADD_ON" && it.optString("entry_client_id") !in ids }) {
        reasons.add("RISK_ORPHAN_CHILD");reserve(child)
    }
    return FuturesCockpitRiskProjection(total,if(reasons.isEmpty()) "KNOWN" else "UNKNOWN",reasons.joinToString(";").ifBlank { null })
}
