package com.williamsbot

import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal
import java.util.Locale

/** Financial evidence only: neither NO_FILL nor a trade page establishes flatness,
 * settles an entry/addition, releases its risk, or authorizes another POST. */
internal enum class ExitFinancialEvidenceKind { NO_FILL, NEGATIVE_POST, TRADE_PAGE, UNKNOWN }
internal data class ExitFinancialDecision(val kind:ExitFinancialEvidenceKind,
    val scope:FuturesEntryFinancialLedger.Scope?=null,val reason:String?=null)

internal object FuturesExitFinancialProof {
    private val zeroTerminal=setOf("CANCELED","CANCELLED","EXPIRED","EXPIRED_IN_MATCH","REJECTED")
    private val terminal=zeroTerminal+"FILLED"
    private val active=setOf("NEW","PENDING_NEW","PARTIALLY_FILLED")
    private val accountPattern=Regex("[a-f0-9]{64}")
    private val receiptKeys=listOf("symbol","client_id","side","order_id","quantity","status")
    private fun text(o:JSONObject,k:String):String?=(o.opt(k) as? String)?.takeIf { it.isNotBlank() }
    private fun qty(o:JSONObject,k:String):BigDecimal?=runCatching {
        FuturesEntryFinancial.money(text(o,k)).toBigDecimal()
    }.getOrNull()
    private fun id(o:JSONObject,k:String):String?=runCatching {
        FuturesEntryFinancial.id(text(o,k),true).also { require(it==text(o,k)) }
    }.getOrNull()
    private fun side(o:JSONObject)=when(o.optString("direction")){"LONG"->"SELL";"SHORT"->"BUY";else->null}
    private fun knownOwner(rows:JSONArray,exit:JSONObject):JSONObject? {
        val all=(0 until rows.length()).map { rows.optJSONObject(it) ?: return null }
        val client=text(exit,"client_id") ?: return null
        val parentId=text(exit,"entry_client_id") ?: return null
        val symbol=text(exit,"symbol") ?: return null
        val direction=side(exit) ?: return null
        if(exit.optString("intent_role")!="EXIT" || exit.optString("kind")!="MARKET_REDUCE_ONLY" ||
            client==parentId || all.singleOrNull { it.optString("client_id")==client } !== exit) return null
        val parent=all.singleOrNull { it.optString("client_id")==parentId } ?: return null
        if(parent.optString("intent_role","ENTRY")!="ENTRY" || parent.optString("symbol")!=symbol || side(parent)!=direction ||
            parent.optLong("created_at_ms")<=0 || exit.optLong("created_at_ms")<parent.optLong("created_at_ms") ||
            all.indexOf(parent)>=all.indexOf(exit)) return null
        // The signed standard order ID is symbol-scoped, not reusable across journal owners.
        val orderId=id(exit,"exchange_order_id")
        if(orderId!=null && all.any { it!==exit && it.optString("symbol")==symbol &&
            (it.optString("actual_entry_order_id")==orderId ||
                (it.optString("intent_role")=="EXIT" && it.optString("exchange_order_id")==orderId)) }) return null
        return parent
    }
    // A native bridge child is a real signed standard order, but its authority
    // is the separately persisted exact conditional parent, never a MARKET POST.
    private fun protectiveChildBindingValid(parent:JSONObject,exit:JSONObject,account:String,orderId:String?):Boolean {
        val proof=exit.optJSONObject("exit_protective_child_observation_v1")
        if(proof==null) return exit.optString("exit_authority")!="SIGNED_PROTECTIVE_CHILD" &&
            !exit.has("exit_protective_child_observation_v1") && exit.optString("reason")!="NATIVE_TEMPORARY_STOP_FILLED"
        val tx=parent.optJSONObject("last_native_stop_replacement") ?: return false
        return exit.optString("exit_authority")=="SIGNED_PROTECTIVE_CHILD" &&
            exit.optString("reason")=="NATIVE_TEMPORARY_STOP_FILLED" &&
            parent.optBoolean("strategy_ownership_verified",false) && parent.optString("entry_dispatch_account")==account &&
            proof.optString("source")=="SIGNED_NATIVE_BRIDGE_CHILD_GET_V1" && proof.optString("account")==account &&
            proof.optString("owner")==parent.optString("client_id") && proof.optLong("owner_generation")>0 &&
            proof.optLong("owner_generation")==parent.optLong("created_at_ms") &&
            tx.optString("phase")=="FLAT_CLEANUP_COMPLETED" && tx.optString("bridge_account")==account &&
            tx.optLong("bridge_owner_generation")==proof.optLong("owner_generation") &&
            tx.optString("bridge_outcome") in setOf("SUBMISSION_UNKNOWN","ACKNOWLEDGED") &&
            proof.optString("bridge_id").isNotBlank() && proof.optString("bridge_id")==tx.optString("bridge_id") &&
            proof.optLong("algo_id")>0 && proof.optString("order_id")==orderId &&
            proof.optString("child_client_id")==exit.optString("client_id") &&
            proof.optLong("bridge_attempt_at_ms")==tx.optLong("bridge_attempt_at_ms") &&
            proof.optLong("bridge_attempt_at_ms")>=tx.optLong("created_at_ms") &&
            tx.optLong("created_at_ms")>=parent.optLong("created_at_ms") &&
            exit.optLong("created_at_ms")>=proof.optLong("bridge_attempt_at_ms") &&
            proof.optString("trigger")==tx.optString("new_stop") &&
            qty(proof,"quantity")?.let { q -> q.signum()>0 &&
                listOf(qty(exit,"quantity"),qty(exit,"position_before_qty"),qty(tx,"quantity")).all { it!=null && q.compareTo(it)==0 } }==true
    }
    private fun unknown(reason:String)=ExitFinancialDecision(ExitFinancialEvidenceKind.UNKNOWN,reason=reason)

    // Emergency execution authority is independent of financial finality. Bind
    // the owner as it was before POST; a later GET must not adopt a new account
    // or generation. Older emergency rows without this binding stay UNKNOWN.
    fun requiresEmergencyOwnerBinding(exit:JSONObject):Boolean =
        exit.optString("reason")=="UNPROTECTED_POSITION_GUARD" ||
            exit.has("exit_owner_generation_at_dispatch") || exit.has("exit_owner_account_at_dispatch")

    private fun emergencyOwnerBindingBlocker(parent:JSONObject,exit:JSONObject,account:String):String? {
        if(!requiresEmergencyOwnerBinding(exit)) return null
        if(text(parent,"entry_dispatch_account")!=account || text(exit,"exit_owner_account_at_dispatch")!=account ||
            text(exit,"exit_financial_account")!=account) return "EXIT_FINANCIAL_PARENT_ACCOUNT_UNPROVEN"
        val generation=exit.optLong("exit_owner_generation_at_dispatch")
        if(generation<=0 || generation!=parent.optLong("created_at_ms")) return "EXIT_FINANCIAL_PARENT_GENERATION_CONFLICT"
        return null
    }

    /** Read a durable observation. No missing value is a zero, and no account binding is retrofitted. */
    fun decide(rows:JSONArray,exit:JSONObject,account:String,
        parentProven:(JSONObject)->Boolean,existingPageProven:(FuturesEntryFinancialLedger.Scope)->Boolean):ExitFinancialDecision {
        if(exit.optString("exit_financial_observation_blocker").isNotBlank()) return unknown("EXIT_FINANCIAL_CUMULATIVE_CONFLICT")
        if(!accountPattern.matches(account)) return unknown("EXIT_FINANCIAL_ACCOUNT_UNPROVEN")
        val parent=knownOwner(rows,exit) ?: return unknown("EXIT_FINANCIAL_OWNER_UNPROVEN")
        emergencyOwnerBindingBlocker(parent,exit,account)?.let { return unknown(it) }
        if(!protectiveChildBindingValid(parent,exit,account,id(exit,"exchange_order_id"))) return unknown("EXIT_FINANCIAL_PROTECTIVE_CHILD_UNPROVEN")
        if(!runCatching { parentProven(parent) }.getOrDefault(false)) return unknown("EXIT_FINANCIAL_PARENT_ACCOUNT_UNPROVEN")
        val bound=text(exit,"exit_financial_account")
        if(exit.has("exit_financial_account") && bound!=account) return unknown("EXIT_FINANCIAL_ACCOUNT_UNPROVEN")
        val receipt=exit.optJSONObject("exit_financial_receipt")
        // Negative POST is a separate, narrowly scoped non-placement fact, not a signed zero or flat.
        if(isDurableFuturesReduceOnlyRejection(exit)) {
            if(bound==account && receipt==null && exit.optString("exchange_order_id").isBlank() &&
                (!exit.has("executed_qty") || qty(exit,"executed_qty")?.signum()==0))
                return ExitFinancialDecision(ExitFinancialEvidenceKind.NEGATIVE_POST)
            return unknown("EXIT_FINANCIAL_NEGATIVE_POST_CONFLICT")
        }
        if(exit.optBoolean("rejection_before_post_receipt",false)) return unknown("EXIT_FINANCIAL_NEGATIVE_POST_CONFLICT")
        val q=qty(exit,"executed_qty") ?: return unknown("EXIT_FINANCIAL_QUANTITY_UNPROVEN")
        val planned=qty(exit,"quantity")?.takeIf { it.signum()>0 } ?: return unknown("EXIT_FINANCIAL_QUANTITY_UNPROVEN")
        val orderId=id(exit,"exchange_order_id") ?: return unknown("EXIT_FINANCIAL_ORDER_UNPROVEN")
        val status=exit.optString("order_status")
        if(receipt==null || status !in terminal || receipt.optString("status")!=status ||
            receipt.optString("symbol")!=exit.optString("symbol") || receipt.optString("side")!=side(exit) ||
            receipt.optString("client_id")!=exit.optString("client_id") || id(receipt,"order_id")!=orderId ||
            qty(receipt,"quantity")?.compareTo(q)!=0 || q>planned ||
            (status=="FILLED" && q.compareTo(planned)!=0)) return unknown("EXIT_FINANCIAL_RECEIPT_UNPROVEN")
        val full=bound==account && receipt.optString("account")==account &&
            receipt.optString("entry_client_id")==parent.optString("client_id") &&
            receipt.optLong("entry_created_at_ms") == parent.optLong("created_at_ms") &&
            receipt.optLong("exit_created_at_ms") == exit.optLong("created_at_ms") &&
            receipt.optString("source")=="SIGNED_STANDARD_ORDER_GET_V1" &&
            receipt.optString("position_side")=="BOTH" && receipt.optString("type")=="MARKET" &&
            receipt.opt("reduce_only")==true && qty(receipt,"original_quantity")?.compareTo(planned)==0
        if(q.signum()==0) {
            if(status in zeroTerminal && full) return ExitFinancialDecision(ExitFinancialEvidenceKind.NO_FILL)
            return unknown("EXIT_FINANCIAL_ZERO_PROOF_UNPROVEN")
        }
        if(status=="REJECTED") return unknown("EXIT_FINANCIAL_POSITIVE_REJECTED_CONFLICT")
        val scope=runCatching { FuturesEntryFinancialLedger.Scope(account,exit.optString("symbol"),
            checkNotNull(side(exit)),exit.optString("client_id"),orderId,q.toPlainString()).normalized() }.getOrNull()
            ?: return unknown("EXIT_TRADE_SCOPE_UNPROVEN")
        // Existing legacy positive trade proofs may survive restart; never create a new
        // proof from an unbound legacy receipt. A conflicting new binding is never legacy.
        if(!full && !(bound==null && !exit.has("exit_financial_account") &&
                listOf("account","source","entry_client_id","entry_created_at_ms","exit_created_at_ms").none { receipt.has(it) } &&
                runCatching { existingPageProven(scope) }.getOrDefault(false)))
            return unknown("EXIT_FINANCIAL_ACCOUNT_OR_RECEIPT_UNPROVEN")
        return ExitFinancialDecision(ExitFinancialEvidenceKind.TRADE_PAGE,scope)
    }

    /** Validate a signed cumulative observation before touching the durable journal.
     * Missing legacy binding is retained as unknown, not filled from today's adapter. */
    fun signedReceipt(rows:JSONArray,exit:JSONObject,order:JSONObject,account:String):JSONObject {
        check(exit.optString("intent_role")=="EXIT" && exit.optString("kind")=="MARKET_REDUCE_ONLY")
        val symbol=checkNotNull(text(exit,"symbol"));val client=checkNotNull(text(exit,"client_id"))
        val expectedSide=checkNotNull(side(exit))
        val all=(0 until rows.length()).map { rows.optJSONObject(it) ?: error("Malformed exit journal") }
        check(all.singleOrNull { it.optString("client_id")==client } === exit)
        // Unmanaged manual reduction can be observed but cannot become a managed-owner proof.
        val parent=if(text(exit,"entry_client_id")!=null) checkNotNull(knownOwner(rows,exit)) else null
        val bound=text(exit,"exit_financial_account")
        check(accountPattern.matches(account) && (!exit.has("exit_financial_account") || bound==account))
        check(symbol==order.optString("symbol") && client==order.optString("clientOrderId") && expectedSide==order.optString("side"))
        val orderId=FuturesEntryFinancial.id(order.optString("orderId"),true)
        if(parent!=null) check(protectiveChildBindingValid(parent,exit,account,orderId))
        else check(!exit.has("exit_protective_child_observation_v1") && exit.optString("exit_authority")!="SIGNED_PROTECTIVE_CHILD")
        check(all.none { it!==exit && it.optString("symbol")==symbol &&
            (it.optString("actual_entry_order_id")==orderId ||
                (it.optString("intent_role")=="EXIT" && it.optString("exchange_order_id")==orderId)) })
        val quantity=FuturesEntryFinancial.money(text(order,"executedQty"));val q=quantity.toBigDecimal()
        val planned=checkNotNull(qty(exit,"quantity"));check(planned.signum()>0 && q<=planned)
        val previous=if(exit.has("executed_qty")) checkNotNull(qty(exit,"executed_qty")) else null
        check(previous==null || q>=previous)
        val status=order.optString("status").uppercase(Locale.US)
        check(status in terminal+active && (status!="FILLED" || q.compareTo(planned)==0))
        check(status!="REJECTED" || q.signum()==0)
        check(status!="PARTIALLY_FILLED" || (q.signum()>0 && q<planned))
        check(status !in setOf("NEW","PENDING_NEW") || q.signum()==0)
        val known=exit.optString("exchange_order_id");check(known.isEmpty() || FuturesEntryFinancial.id(known,true)==orderId)
        check(exit.optString("exit_financial_observation_blocker").isBlank() && !exit.optBoolean("rejection_before_post_receipt",false))
        val receipt=JSONObject().put("symbol",symbol).put("client_id",client).put("side",expectedSide)
            .put("order_id",orderId).put("quantity",quantity).put("status",status)
        if(bound!=null) {
            val original=FuturesEntryFinancial.money(text(order,"origQty"),positive=true)
            check(original.toBigDecimal().compareTo(planned)==0 && order.optString("positionSide")=="BOTH" &&
                order.optString("type")=="MARKET" && order.optString("reduceOnly").equals("true",true))
            receipt.put("account",bound).put("entry_client_id",exit.optString("entry_client_id"))
                .put("entry_created_at_ms",parent?.optLong("created_at_ms") ?: 0L).put("exit_created_at_ms",exit.optLong("created_at_ms"))
                .put("source","SIGNED_STANDARD_ORDER_GET_V1").put("position_side","BOTH").put("type","MARKET")
                .put("reduce_only",true).put("original_quantity",original)
        }
        val prior=exit.optJSONObject("exit_financial_receipt")
        if(prior!=null) {
            val p=checkNotNull(qty(prior,"quantity"));check(previous!=null && previous.compareTo(p)==0 && q>=p)
            check(prior.optString("status") in terminal+active)
            check(listOf("symbol","client_id","side","order_id").all { prior.optString(it)==receipt.optString(it) })
            if(prior.has("account")) check(listOf("account","entry_client_id","entry_created_at_ms","exit_created_at_ms","source","position_side","type","reduce_only","original_quantity").all {
                prior.optString(it)==receipt.optString(it) })
            if(prior.optString("status") in terminal) check(receiptKeys.all { prior.optString(it)==receipt.optString(it) })
        }
        return receipt
    }
}
