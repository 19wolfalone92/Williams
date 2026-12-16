package com.williamsbot

import org.json.JSONArray
import org.json.JSONObject

internal enum class SettlementRiskState { RETAINED, RELEASED, UNKNOWN }
internal data class SettlementRiskDecision(val state:SettlementRiskState,val reason:String?=null)

/** A local, non-serialized view of one journal/financial pair. It binds the
 * complete parsed journal so later in-flight modifications invalidate the view.
 * It is not a transport permit. Re-acquire the pair at admission/transport.
 * No durable receipt is removed or rewritten by observation. */
internal class FuturesReservationJournal private constructor(raw:String,
    private val pair:FuturesStatePair?,private val account:String?,
    private val decisions:Map<String,SettlementRiskDecision>,private val failure:String?):JSONArray(raw) {
    private val bound=toString()
    fun decision(owner:JSONObject):SettlementRiskDecision {
        if(campaignLifecycleStatus(owner)!="CLOSED_OR_STOPPED") return SettlementRiskDecision(SettlementRiskState.RETAINED)
        if(!owner.has(FuturesCampaignSettlement.KEY)) return SettlementRiskDecision(SettlementRiskState.UNKNOWN,"SETTLEMENT_LEGACY_RECEIPT_MISSING")
        if(toString()!=bound) return SettlementRiskDecision(SettlementRiskState.UNKNOWN,"SETTLEMENT_JOURNAL_VIEW_CHANGED")
        val id=owner.optString("client_id")
        if((0 until length()).count { optJSONObject(it)===owner }!=1)
            return SettlementRiskDecision(SettlementRiskState.UNKNOWN,"SETTLEMENT_OWNER_VIEW_MISMATCH")
        return decisions[id] ?: SettlementRiskDecision(SettlementRiskState.UNKNOWN,failure ?: "SETTLEMENT_PAIRED_PROOF_UNAVAILABLE")
    }
    fun matchesAccount(expected:String):Boolean = account==expected
    fun financialSnapshot():FuturesStateSnapshot? = pair?.ledger?.takeIf { toString()==bound && failure==null }
    fun stillCurrent(store:FuturesCampaignStateStore,key:String):Boolean =
        pair!=null && failure==null && toString()==bound &&
            runCatching { store.readVersionedPair(key,FUTURES_ENTRY_FINANCIAL_LEDGER_KEY)==pair }.getOrDefault(false)
    companion object {
        fun capture(store:FuturesCampaignStateStore,key:String,raw:String,account:String?):FuturesReservationJournal {
            val parsed=JSONArray(raw)
            fun unknown(reason:String)=FuturesReservationJournal(raw,null,account,emptyMap(),reason)
            val pair=runCatching { store.readVersionedPair(key,FUTURES_ENTRY_FINANCIAL_LEDGER_KEY) }.getOrNull()
                ?: return unknown("SETTLEMENT_PAIRED_READ_UNAVAILABLE")
            if(pair.journal.revision==null || pair.ledger.revision==null || pair.journal.revision<0 || pair.ledger.revision<0 ||
                (pair.journal.value ?: "[]")!=raw) return unknown("SETTLEMENT_JOURNAL_VERSION_CHANGED")
            val ledger=FuturesEntryFinancialLedger(store)
            val terminal=(0 until parsed.length()).mapNotNull { parsed.optJSONObject(it) }.filter {
                it.optString("intent_role","ENTRY")=="ENTRY" && campaignLifecycleStatus(it)=="CLOSED_OR_STOPPED" && it.has(FuturesCampaignSettlement.KEY)
            }
            val result=linkedMapOf<String,SettlementRiskDecision>()
            for(owner in terminal) {
                val id=owner.optString("client_id")
                val valid=account!=null && if(FuturesCampaignSettlement.isNonExposure(owner))
                    FuturesCampaignSettlement.nonExposureReleased(owner,parsed,account,ledger,pair.ledger)
                else pair.ledger.revision>0 && pair.ledger.value!=null &&
                    FuturesCampaignSettlement.released(owner,parsed,account) { ledger.provenAt(it,pair.ledger) }
                val reason=when {
                    account==null -> "SETTLEMENT_ACCOUNT_UNKNOWN"
                    FuturesCampaignSettlement.isNonExposure(owner) -> "SETTLEMENT_NON_EXPOSURE_PROOF_UNKNOWN"
                    pair.ledger.value==null || pair.ledger.revision<=0 -> "SETTLEMENT_FINANCIAL_LEDGER_UNAVAILABLE"
                    else -> "SETTLEMENT_BOUND_FINANCIAL_PROOF_UNKNOWN"
                }
                result[id]=if(valid) SettlementRiskDecision(SettlementRiskState.RELEASED)
                    else SettlementRiskDecision(SettlementRiskState.UNKNOWN,reason)
            }
            // Detect stale version / ABA during validation, including unrelated changes.
            if(runCatching { store.readVersionedPair(key,FUTURES_ENTRY_FINANCIAL_LEDGER_KEY) }.getOrNull()!=pair)
                return unknown("SETTLEMENT_PAIRED_VERSION_CHANGED")
            return FuturesReservationJournal(raw,pair,account,result,null)
        }
    }
}
internal fun settlementRiskDecision(owner:JSONObject,all:JSONArray?):SettlementRiskDecision {
    if(campaignLifecycleStatus(owner)!="CLOSED_OR_STOPPED") return SettlementRiskDecision(SettlementRiskState.RETAINED)
    if(!owner.has(FuturesCampaignSettlement.KEY)) return SettlementRiskDecision(SettlementRiskState.UNKNOWN,"SETTLEMENT_LEGACY_RECEIPT_MISSING")
    return (all as? FuturesReservationJournal)?.decision(owner)
        ?: SettlementRiskDecision(SettlementRiskState.UNKNOWN,"SETTLEMENT_PAIRED_READ_UNAVAILABLE")
}

/** All consumers report the same cause for unresolved terminal ownership. */
internal fun futuresSettlementUnknownBlocker(all:JSONArray):String? {
    for(i in 0 until all.length()) {
        val owner=all.optJSONObject(i) ?: return "QUOTE_RISK_LEDGER_JOURNAL_UNKNOWN"
        if(owner.optString("intent_role","ENTRY")!="ENTRY") continue
        val decision=settlementRiskDecision(owner,all)
        if(decision.state==SettlementRiskState.UNKNOWN)
            return "CAMPAIGN_SETTLEMENT_UNPROVEN:"+owner.optString("client_id")+":"+decision.reason
    }
    return null
}
