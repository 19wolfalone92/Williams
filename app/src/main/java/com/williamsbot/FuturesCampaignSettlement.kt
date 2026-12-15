package com.williamsbot

import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal
import java.security.MessageDigest

/** Local durable release evidence, not an order/STOP authorization. All linked
 * liabilities are retired by ONE receipt in the canonical intent journal. The
 * lifecycle, a terminal zero, and an isolated trade page are not that receipt. */
internal object FuturesCampaignSettlement {
    const val KEY = "campaign_settlement_receipt_v1"
    const val NO_DISPATCH_OBSERVATION = "entry_no_dispatch_observation_v1"
    private const val schema = "CAMPAIGN_SETTLEMENT_V1"
    private val terminal = setOf("FILLED", "CANCELED", "CANCELLED", "EXPIRED", "EXPIRED_IN_MATCH", "REJECTED")
    private val accountPattern = Regex("[a-f0-9]{64}")
    private fun text(o:JSONObject,k:String):String = (o.opt(k) as? String)?.takeIf { it.isNotBlank() } ?: error("MISSING_$k")
    private fun exactId(o:JSONObject,k:String):String = FuturesEntryFinancial.id(when(val v=o.opt(k)) {
        is String -> v; is Byte,is Short,is Int,is Long -> v.toString(); else -> null
    },true)
    private fun qty(o:JSONObject,k:String,positive:Boolean=false):BigDecimal =
        FuturesEntryFinancial.money(when(val v=o.opt(k)) {
            is String -> v; is Byte,is Short,is Int,is Long -> v.toString(); else -> null
        },positive=positive).toBigDecimal()
    private fun generation(o:JSONObject):Long = when(val v=o.opt("created_at_ms")) {
        is Byte,is Short,is Int,is Long -> v.toString().toLong();is String -> v.toLongOrNull() ?: error("SETTLEMENT_GENERATION_INVALID")
        else -> error("SETTLEMENT_GENERATION_INVALID")
    }.also { check(it>0) }
    private fun rows(all:JSONArray):List<JSONObject> = (0 until all.length()).map { all.getJSONObject(it) }
    private fun sha(value:String):String = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    private fun canonical(v:Any?):String = when(v) {
        is JSONObject -> v.keys().asSequence().sorted().joinToString(",","{","}") { JSONObject.quote(it)+":"+canonical(v.opt(it)) }
        is JSONArray -> (0 until v.length()).joinToString(",","[","]") { canonical(v.opt(it)) }
        null, JSONObject.NULL -> "null"
        is String -> JSONObject.quote(v)
        else -> v.toString()
    }
    // Freeze only execution/identity evidence, not refresh/UI timestamps or STOP values.
    private val boundFields=listOf("intent_role","client_id","entry_client_id","symbol","direction","kind","created_at_ms",
        "quantity","executed_qty","actual_entry_order_id","actual_entry_executed_qty","actual_entry_order_status",
        "conditional_actual_order_id","conditional_parent_status","entry_fill_observation_receipt","entry_fill_observation_blocker",
        "settlement_zero_entry_proof_v1","exchange_order_id","exit_financial_account","exit_financial_receipt",
        "exit_owner_account_at_dispatch","exit_owner_generation_at_dispatch","exit_protective_child_observation_v1",
        "exit_financial_observation_blocker","order_status","position_before_qty","partial_reduction",
        "rejection_before_post_receipt","rejection_http_status","exchange_rejection_code")
    private fun binding(linked:List<JSONObject>):String = sha(canonical(JSONArray().apply {
        linked.forEach { row -> put(JSONObject().apply { boundFields.forEach { k -> if(row.has(k)) put(k,row.opt(k)) } }) }
    }))
    internal data class FlatObservation(val account:String,val standard:JSONArray,val algos:JSONArray,
        val positions:JSONArray,val requestedAt:Long,val receivedAt:Long)
    fun sameProof(a:JSONObject,b:JSONObject):Boolean = canonical(a)==canonical(b)
    private data class Plan(val ownerId:String,val generation:Long,val symbol:String,val direction:String,
        val finalExitId:String,val total:BigDecimal,val digest:String,val ids:List<String>,val identities:String,val maxGeneration:Long)

    /** Strict zero for a fresh, directly attributable STANDARD entry order. A
     * conditional parent without its actual child is deliberately unsupported. */
    fun zeroEntryProof(row:JSONObject,order:JSONObject,account:String):JSONObject? = runCatching {
        check(accountPattern.matches(account) && row.optString("kind") in setOf("LIMIT","MARKET"))
        check(row.optString("intent_role","ENTRY") in setOf("ENTRY","ADD_ON"))
        val direction=text(row,"direction");val side=when(direction){"LONG"->"BUY";"SHORT"->"SELL";else->error("DIRECTION")}
        check(text(order,"symbol")==text(row,"symbol") && text(order,"clientOrderId")==text(row,"client_id") &&
            text(order,"side")==side && text(order,"positionSide")=="BOTH" &&
            text(order,"type")==text(row,"kind") && order.optString("reduceOnly")=="false" &&
            text(order,"status") in terminal-"FILLED" && qty(order,"executedQty").signum()==0 &&
            qty(order,"origQty",true).compareTo(qty(row,"quantity",true))==0)
        val orderId=FuturesEntryFinancial.id(order.optString("orderId"),true)
        JSONObject().put("account",account).put("owner",row.optString("entry_client_id").ifBlank { text(row,"client_id") })
            .put("client",text(row,"client_id")).put("generation",generation(row)).put("symbol",text(row,"symbol"))
            .put("side",side).put("order_id",orderId).put("status",text(order,"status"))
            .put("planned",qty(row,"quantity",true).stripTrailingZeros().toPlainString()).put("quantity","0")
            .put("source","SIGNED_STANDARD_ENTRY_GET_V1").put("type",text(row,"kind")).put("reduce_only",false)
    }.getOrNull()

    private fun plan(all:JSONArray,owner:JSONObject,account:String,proven:(FuturesEntryFinancialLedger.Scope)->Boolean):Plan {
        check(accountPattern.matches(account) && campaignLifecycleStatus(owner)=="CLOSED_OR_STOPPED") { "SETTLEMENT_ACCOUNT_OR_LIFECYCLE_UNPROVEN" }
        val journal=rows(all);val ownerId=text(owner,"client_id");val gen=generation(owner)
        val symbol=text(owner,"symbol");val direction=text(owner,"direction")
        val entrySide=when(direction){"LONG"->"BUY";"SHORT"->"SELL";else->error("DIRECTION")}
        check(owner.optString("intent_role","ENTRY")=="ENTRY" && journal.single { it.optString("client_id")==ownerId }===owner) { "SETTLEMENT_OWNER_IDENTITY" }
        val linked=journal.filter { it===owner || it.optString("entry_client_id")==ownerId }
        check(linked.first()===owner && linked.all { row ->
            val id=text(row,"client_id")
            journal.count { it.optString("client_id")==id }==1 && generation(row)>=gen &&
                row.optString("symbol")==symbol && row.optString("direction")==direction &&
                row.optString("entry_fill_observation_blocker").isBlank() && row.optString("exit_financial_observation_blocker").isBlank() &&
                (row===owner || row.optString("intent_role") in setOf("ADD_ON","EXIT"))
        }) { "SETTLEMENT_LINKED_IDENTITY_OR_CONFLICT" }
        fun globallyUniqueOrder(id:String,row:JSONObject):Boolean = journal.none { it!==row &&
            it.optString("symbol")==symbol && (it.optString("actual_entry_order_id")==id ||
            (it.optString("intent_role")=="EXIT" && it.optString("exchange_order_id")==id)) }
        val entries=linked.filter { it===owner || it.optString("intent_role")=="ADD_ON" }
        val exits=linked.filter { it.optString("intent_role")=="EXIT" }
        check(exits.isNotEmpty()) { "SETTLEMENT_EXIT_MISSING" }
        // Narrow supported chronology: all tranches precede the first exit in
        // the durable journal. Additions after a trim require a separate
        // causal tranche-allocation proof, not an inferred chronology.
        check(linked.indexOf(exits.first())>linked.indexOf(entries.last()) &&
            entries.all { generation(it)<=generation(exits.first()) } &&
            exits.zipWithNext().all { (a,b) -> generation(a)<=generation(b) }) { "SETTLEMENT_INTERLEAVED_TRANCHE_HISTORY_UNPROVEN" }
        val entryIds=mutableSetOf<String>();val orderIds=mutableSetOf<String>();var total=BigDecimal.ZERO
        for(row in entries) {
            val id=text(row,"client_id");val receipt=row.getJSONObject("entry_fill_observation_receipt")
            val q=qty(receipt,"quantity");val order=FuturesEntryFinancial.id(text(receipt,"order_id"),true)
            val status=text(receipt,"status");val kind=text(row,"kind")
            // executed_qty may be the original ALGO parent acknowledgement (zero),
            // not the independently observed matching-engine child. Retain both
            // facts; accept their distinct bases only for an explicitly FINISHED
            // conditional parent linked to this exact positive child. A nonzero
            // disagreement, absent quantity, direct order, or unresolved parent
            // still fails closed. All page, identity, flat and CAS checks below
            // remain mandatory.
            val reportedQty=qty(row,"executed_qty")
            val conditionalParentZero=reportedQty.signum()==0 && q.signum()>0 &&
                kind in setOf("STOP","TAKE_PROFIT") &&
                row.optString("conditional_parent_status")=="FINISHED" &&
                row.optString("conditional_actual_order_id")==order
            check(status in terminal && row.optString("actual_entry_order_status")==status &&
                exchangeOrderStatus(row) in terminal+"FINISHED" &&
                row.optString("actual_entry_order_id")==order && qty(row,"actual_entry_executed_qty").compareTo(q)==0 &&
                (reportedQty.compareTo(q)==0 || conditionalParentZero) && q<=qty(row,"quantity",true) &&
                receipt.optString("symbol")==symbol && receipt.optString("side")==entrySide &&
                orderIds.add(order) && globallyUniqueOrder(order,row) && (row===owner || campaignLifecycleStatus(row)=="CLOSED_OR_STOPPED")) { "SETTLEMENT_ENTRY_FILL_UNPROVEN:$id" }
            check(if(kind in setOf("LIMIT","MARKET")) receipt.optString("client_id")==id && exchangeOrderStatus(row)==status
                else kind in setOf("STOP","TAKE_PROFIT") && row.optString("conditional_actual_order_id")==order &&
                    row.optString("conditional_parent_status") in terminal+"FINISHED" && receipt.optString("client_id").isNotBlank() &&
                    exchangeOrderStatus(row) in setOf(status,"FINISHED")) { "SETTLEMENT_ENTRY_ORDER_IDENTITY:$id" }
            if(q.signum()>0) {
                check(status!="REJECTED" && (status!="FILLED" || q.compareTo(qty(row,"quantity",true))==0))
                check(proven(FuturesEntryFinancialLedger.Scope(account,symbol,entrySide,id,order,q.toPlainString()).normalized())) { "SETTLEMENT_ENTRY_PAGE_UNPROVEN:$id" }
                entryIds+=id
            } else {
                check(status!="FILLED" && kind in setOf("LIMIT","MARKET"))
                val zero=row.getJSONObject("settlement_zero_entry_proof_v1")
                // Match every bound value, including the parent generation through the linked row.
                val reconstructed=zeroEntryProof(row,JSONObject().put("symbol",symbol).put("clientOrderId",id)
                    .put("side",entrySide).put("positionSide","BOTH").put("status",status).put("executedQty","0")
                    .put("origQty",row.getString("quantity")).put("orderId",order).put("type",kind).put("reduceOnly",false),account)
                check(reconstructed!=null && canonical(zero)==canonical(reconstructed)) { "SETTLEMENT_ZERO_ENTRY_PROOF_CONFLICT:$id" }
            }
            total+=q
        }
        // A terminal zero does not establish a campaign flat. Positive parent proof required.
        check(ownerId in entryIds && total.signum()>0) { "SETTLEMENT_POSITIVE_OWNER_UNPROVEN" }
        var exited=BigDecimal.ZERO;var lastPositive:JSONObject?=null
        for(exit in exits) {
            check(exit.optString("exit_financial_account")==account) { "SETTLEMENT_EXIT_ACCOUNT_UNPROVEN" }
            check(total-exited>BigDecimal.ZERO && qty(exit,"position_before_qty",true).compareTo(total-exited)==0) {
                "SETTLEMENT_EXIT_REMAINDER_MISMATCH:"+exit.optString("client_id")
            }
            val decision=FuturesExitFinancialProof.decide(all,exit,account,
                parentProven={ it===owner && ownerId in entryIds },existingPageProven=proven)
            when(decision.kind) {
                ExitFinancialEvidenceKind.NO_FILL -> { check(qty(exit,"executed_qty").signum()==0);check(orderIds.add(text(exit,"exchange_order_id"))) }
                ExitFinancialEvidenceKind.TRADE_PAGE -> {
                    val scope=checkNotNull(decision.scope)
                    check(exit.getJSONObject("exit_financial_receipt").optString("account")==account && proven(scope) &&
                        orderIds.add(scope.orderId) && exit.optString("order_status") in terminal) { "SETTLEMENT_EXIT_PAGE_UNPROVEN" }
                    val q=scope.quantity.toBigDecimal();check(q.signum()>0 && q<=qty(exit,"position_before_qty",true))
                    exited+=q;lastPositive=exit
                }
                else -> error("EXIT_EVIDENCE_UNKNOWN")
            }
        }
        val final=checkNotNull(lastPositive) { "SETTLEMENT_POSITIVE_EXIT_MISSING" }
        check(final===exits.last() && final.optString("order_status")=="FILLED" && !final.optBoolean("partial_reduction",false) &&
            qty(final,"position_before_qty",true).compareTo(qty(final,"executed_qty",true))==0 && exited.compareTo(total)==0 &&
            entries.all { generation(it)<=generation(final) }) { "SETTLEMENT_FINAL_REMAINDER_UNPROVEN" }
        val identities=canonical(JSONArray().apply { linked.forEach { row ->
            val role=row.optString("intent_role","ENTRY");val isExit=role=="EXIT"
            put(JSONObject().put("role",role).put("client_id",text(row,"client_id")).put("owner",ownerId)
                .put("generation",generation(row)).put("account",account).put("symbol",symbol).put("direction",direction)
                .put("order_id",text(row,if(isExit)"exchange_order_id" else "actual_entry_order_id"))
                // Link the quantity of the identified matching-engine order,
                // not its conditional parent's initial acknowledgement.
                .put("executed_qty",qty(row,if(isExit)"executed_qty" else "actual_entry_executed_qty").stripTrailingZeros().toPlainString())
                .put("order_status",if(isExit)text(row,"order_status") else text(row,"actual_entry_order_status")))
        } })
        return Plan(ownerId,gen,symbol,direction,text(final,"client_id"),total,binding(linked),linked.map { text(it,"client_id") },identities,linked.maxOf(::generation))
    }
    private fun receiptMatches(receipt:JSONObject,p:Plan):Boolean = runCatching {
        check(receipt.optString("schema")==schema && receipt.optString("owner")==p.ownerId && receipt.optLong("generation")==p.generation &&
            receipt.optString("symbol")==p.symbol && receipt.optString("direction")==p.direction && receipt.optString("exit")==p.finalExitId &&
            receipt.optString("journal_evidence_sha256")==p.digest && qty(receipt,"entry_and_exit_qty",true).compareTo(p.total)==0 &&
            canonical(receipt.getJSONArray("linked_client_ids"))==canonical(JSONArray(p.ids)) &&
            canonical(receipt.getJSONArray("linked_orders"))==p.identities &&
            receipt.optString("position_source")=="SIGNED_POSITION_GET_AFTER_PROOF_V1" &&
            receipt.optLong("proof_completed_at_ms")>=p.maxGeneration && receipt.optLong("position_requested_at_ms")>=receipt.optLong("proof_completed_at_ms") &&
            receipt.optInt("proof_local_sequence")==1 && receipt.optInt("open_books_local_sequence")==2 && receipt.optInt("position_local_sequence")==3 &&
            receipt.optLong("financial_ledger_revision")>0 &&
            receipt.optLong("position_received_at_ms")>=receipt.optLong("position_requested_at_ms") &&
            receipt.optLong("receipt_created_at_ms")>=receipt.optLong("position_received_at_ms") &&
            receipt.optLong("journal_revision_before")>0 && qty(receipt,"remaining_qty").signum()==0 &&
            receipt.getJSONArray("signed_standard_orders").length()==0 && receipt.getJSONArray("signed_algo_orders").length()==0 &&
            flat(receipt.getJSONArray("signed_positions"),p.symbol))
        true
    }.getOrDefault(false)
    private fun flat(positions:JSONArray,symbol:String):Boolean = runCatching {
        val all=rows(positions);val ids=mutableSetOf<Pair<String,String>>()
        check(all.all { val s=text(it,"symbol");val side=text(it,"positionSide");check(side in setOf("BOTH","LONG","SHORT"));
            FuturesEntryFinancial.money(it.opt("positionAmt")?.toString(),signed=true);ids.add(s to side) })
        val matching=all.filter { it.optString("symbol")==symbol }
        check(matching.size==1 && matching.single().optString("positionSide")=="BOTH" && qty(matching.single(),"positionAmt").signum()==0)
        true
    }.getOrDefault(false)

    /** Authoritative proof requires account and financial scope evidence.
     * Structural binding alone is restricted to the journal-write guard. */
    fun released(owner:JSONObject,all:JSONArray,account:String,
                 proven:(FuturesEntryFinancialLedger.Scope)->Boolean):Boolean =
        !isNonExposure(owner) && receiptBound(owner,all,account,proven)

    // Distinct receipt for an isolated, demonstrably never-exposed ENTRY.
    // It is not a positive campaign close, and cannot retire a child or EXIT.
    private const val noExposureSchema = "ENTRY_NON_EXPOSURE_V1"
    fun isNonExposure(owner:JSONObject):Boolean = owner.optJSONObject(KEY)?.optString("schema")==noExposureSchema
    enum class NonExposureKind { PREPARED_RECOVERY, PRE_TRANSPORT_NOT_SENT, ARMED_TRANSPORT_NOT_SENT, ZERO_CANCELLATION, UNTRIGGERED_CONDITIONAL_CANCELLATION }
    private fun independentOwner(all:JSONArray,row:JSONObject) {
        val id=text(row,"client_id")
        check(row.optString("intent_role")=="ENTRY" && rows(all).count { it.optString("client_id")==id }==1 &&
            rows(all).none { it!==row && it.optString("entry_client_id")==id } &&
            row.optString("entry_client_id").isBlank() && row.optString("reentry_owner_id").isBlank() &&
            row.optString("reversal_owner_id").isBlank()) { "NON_EXPOSURE_LINKED_OWNER_UNPROVEN" }
    }
    private fun absentSymbol(book:JSONArray,symbol:String,key:String):Boolean =
        rows(book).all { val seen=text(it,"symbol");check(seen==seen.uppercase(java.util.Locale.US));seen!=symbol && text(it,key).isNotBlank() }
    private fun noPosition(positions:JSONArray,symbol:String,explicit:Boolean):Boolean {
        val entries=rows(positions);val seen=mutableSetOf<Pair<String,String>>()
        check(entries.all { val s=text(it,"symbol");val side=text(it,"positionSide");check(s==s.uppercase(java.util.Locale.US) && side in setOf("BOTH","LONG","SHORT"));
            FuturesEntryFinancial.money(it.opt("positionAmt")?.toString(),signed=true);seen.add(s to side) })
        val matching=entries.filter { it.optString("symbol")==symbol }
        return if(matching.isEmpty()) !explicit else matching.size==1 && matching.single().optString("positionSide")=="BOTH" && qty(matching.single(),"positionAmt").signum()==0
    }
    private fun nonExposureState(row:JSONObject):JSONObject=JSONObject(row.toString()).apply {
        remove(KEY)
        // Reconciliation may refresh this timestamp without new execution facts.
        remove("last_reconciled_ms")
    }
    /** A terminal conditional parent is not its matching-engine child. This
     * route needs both exact signed GET receipts, including a positive child
     * order id and explicit zero cumulative child execution. */
    fun conditionalZeroIdentity(row:JSONObject,parent:JSONObject,child:JSONObject):Boolean = runCatching {
        val kind=text(row,"kind");val symbol=text(row,"symbol");val side=if(text(row,"direction")=="LONG")"BUY" else "SELL"
        val parentId=exactId(parent,"algoId")
        val actual=exactId(parent,"actualOrderId")
        val status=text(parent,"algoStatus")
        val expectedType=when(kind){"STOP"->"STOP_MARKET";"TAKE_PROFIT"->"TAKE_PROFIT_MARKET";else->error("CONDITIONAL_KIND")}
        check(status in setOf("CANCELED","CANCELLED") && text(parent,"symbol")==symbol &&
            text(parent,"clientAlgoId")==text(row,"client_id") && text(row,"exchange_order_id")==parentId &&
            text(parent,"side")==side && text(parent,"positionSide")=="BOTH" && text(parent,"algoType")=="CONDITIONAL" &&
            text(parent,"workingType")=="CONTRACT_PRICE" && text(parent,"orderType")==expectedType &&
            parent.optString("reduceOnly")=="false" && parent.optString("closePosition")=="false" &&
            qty(parent,"quantity",true).compareTo(qty(row,"quantity",true))==0 &&
            qty(parent,"triggerPrice",true).compareTo(qty(row,"entry_price",true))==0 &&
            text(child,"symbol")==symbol && exactId(child,"orderId")==actual && text(child,"clientOrderId").isNotBlank() &&
            text(child,"side")==side && text(child,"positionSide")=="BOTH" && text(child,"type")=="MARKET" &&
            child.optString("reduceOnly")=="false" && text(child,"status") in setOf("CANCELED","CANCELLED") &&
            qty(child,"origQty",true).compareTo(qty(row,"quantity",true))==0 && qty(child,"executedQty").signum()==0 &&
            futuresTerminalEntryProvenUnfilled(row,parent,child))
        true
    }.getOrDefault(false)
    /** Explicit never-triggered parent proof, distinct from a zero executed child.
     * Missing or null actualOrderId, an absent trigger/quantity field, a prior
     * child binding or any nonzero execution remains UNKNOWN. No child is invented.
     * This identity predicate is not a release; the paired ledger and signed flat
     * and empty order books are independently required by nonExposureTransition.
     */
    fun conditionalUntriggeredZeroIdentity(row:JSONObject,parent:JSONObject):Boolean = runCatching {
        val kind=text(row,"kind");val symbol=text(row,"symbol")
        val side=when(text(row,"direction")){"LONG"->"BUY";"SHORT"->"SELL";else->error("DIRECTION")}
        val expectedType=when(kind){"STOP"->"STOP_MARKET";"TAKE_PROFIT"->"TAKE_PROFIT_MARKET";else->error("CONDITIONAL_KIND")}
        check(row.optString("intent_role")=="ENTRY" && row.optBoolean("strategy_ownership_verified",false) &&
            row.optString("entry_dispatch_phase")=="ACKNOWLEDGED_V1" &&
            row.optLong("created_at_ms")>0 && parent.optString("algoStatus") in setOf("CANCELED","CANCELLED") &&
            text(parent,"symbol")==symbol && text(parent,"clientAlgoId")==text(row,"client_id") &&
            exactId(parent,"algoId")==text(row,"exchange_order_id") && text(parent,"side")==side &&
            text(parent,"positionSide")=="BOTH" && text(parent,"algoType")=="CONDITIONAL" &&
            text(parent,"workingType")=="CONTRACT_PRICE" && text(parent,"orderType")==expectedType &&
            parent.optString("reduceOnly")=="false" && parent.optString("closePosition")=="false" &&
            qty(parent,"quantity",true).compareTo(qty(row,"quantity",true))==0 &&
            qty(parent,"triggerPrice",true).compareTo(qty(row,"entry_price",true))==0 &&
            parent.has("actualOrderId") && !parent.isNull("actualOrderId") && parent.opt("actualOrderId")=="" &&
            parent.has("triggerTime") && parent.optString("triggerTime").toLongOrNull()==0L &&
            parent.has("executedQty") && qty(parent,"executedQty").signum()==0 &&
            listOf("cumQty","cumBase","filledQty","actualPrice").filter { parent.has(it) }.all { qty(parent,it).signum()==0 } &&
            listOf("conditional_actual_order_id","actual_entry_order_id","actual_entry_order_status").all { row.optString(it).isBlank() } &&
            !row.has("entry_fill_observation_receipt") && !row.has("settlement_zero_entry_proof_v1") &&
            (row.optJSONArray("entry_fill_observation_history") ?: JSONArray()).length()==0 &&
            listOf("fill_observed_at_ms","position_open_observed_at_ms").none { row.has(it) } &&
            listOf("executed_qty","actual_entry_executed_qty","confirmed_position_qty").filter { row.has(it) }.all { qty(row,it).signum()==0 } &&
            row.optString("conditional_parent_status") in setOf("","NEW","PENDING","WORKING","ACCEPTED","CANCELED","CANCELLED") &&
            row.optString("cancel_prior_order_status") in setOf("","NEW","PENDING","WORKING","ACCEPTED","CANCELED","CANCELLED") &&
            futuresTerminalEntryProvenUnfilled(row,parent))
        true
    }.getOrDefault(false)
    private fun nonExposureTransition(before:JSONObject,proof:JSONObject):JSONObject {
        val account=text(proof,"account");val kind=NonExposureKind.valueOf(text(proof,"kind"));val at=proof.getLong("observed_at_ms")
        val symbol=text(before,"symbol");val id=text(before,"client_id")
        check(accountPattern.matches(account) && before.optString("entry_dispatch_account")==account &&
            text(proof,"owner")==id && proof.getLong("generation")==generation(before) && at>=generation(before)) { "NON_EXPOSURE_ACCOUNT_GENERATION_UNPROVEN" }
        check(!before.has(KEY) && before.optString("entry_fill_observation_blocker").isBlank() &&
            before.optString("exit_financial_observation_blocker").isBlank() &&
            before.optString("intent_role")=="ENTRY" && before.optString("direction") in setOf("LONG","SHORT") &&
            before.optString("protection_status")=="NOT_SUBMITTED")
        // The rejected transport observation and release certificate are distinct.
        // A staged observation is checked against its exact original fence;
        // never infer that a plain REJECTED terminal row was not dispatched.
        if(before.has(NO_DISPATCH_OBSERVATION)) {
            check(kind in pretransportKinds && observationBound(before,proof)) { "NO_DISPATCH_OBSERVATION_CONFLICT" }
            return JSONObject(before.toString())
        }
        val result=JSONObject(before.toString())
        when(kind) {
            NonExposureKind.PREPARED_RECOVERY,NonExposureKind.PRE_TRANSPORT_NOT_SENT,NonExposureKind.ARMED_TRANSPORT_NOT_SENT -> {
                val phase=before.optString("entry_dispatch_phase")
                val prepared=JSONObject(before.toString())
                if(kind==NonExposureKind.ARMED_TRANSPORT_NOT_SENT) {
                    check(phase=="DISPATCH_ARMED_V1" && before.optLong("entry_dispatch_armed_at_ms")>=before.optLong("entry_dispatch_prepared_at_ms") && at>=before.optLong("entry_dispatch_armed_at_ms"))
                    prepared.put("entry_dispatch_phase","PREPARED_NO_DISPATCH_V1").remove("entry_dispatch_armed_at_ms")
                }
                check(futuresEntryNeverDispatched(prepared)) { "NO_DISPATCH_DURABLE_FENCE_UNPROVEN" }
                check(at>=before.optLong("entry_dispatch_prepared_at_ms"))
                if(kind==NonExposureKind.PREPARED_RECOVERY) {
                    val start=proof.getJSONArray("positions_before");val end=proof.getJSONArray("positions_after")
                    val initial=proof.getJSONArray("positions_initial")
                    check(noPosition(initial,symbol,false) && noPosition(start,symbol,false) && noPosition(end,symbol,false) &&
                        futuresSignedExposureStable(initial,start) && futuresSignedExposureStable(start,end) &&
                        absentSymbol(proof.getJSONArray("standard"),symbol,"clientOrderId") && absentSymbol(proof.getJSONArray("algos"),symbol,"clientAlgoId")) { "NO_DISPATCH_SIGNED_ABSENCE_UNPROVEN" }
                    result.put("entry_dispatch_phase","NEVER_DISPATCHED_RECOVERED_V1")
                        .put("entry_dispatch_recovery_proof","DURABLE_PREPARE_AND_SIGNED_FLAT_ABSENCE_V1")
                        .put("entry_dispatch_recovered_at_ms",at).put("exchange_status","NOT_FOUND_FLAT_CONFIRMED").put("order_status","NOT_FOUND")
                        .put("closed_observed_at_ms",at).put("last_reconciled_ms",at)
                } else {
                    check(text(proof,"source")==if(kind==NonExposureKind.ARMED_TRANSPORT_NOT_SENT)
                        "ADAPTER_EXPOSURE_NOT_SUBMITTED_EXCEPTION" else "DURABLE_PREPARE_BEFORE_ARM")
                    // The armed case is reachable only from the typed adapter
                    // pretransport exception, not from an ambiguous socket error.
                    result.put("entry_dispatch_phase","NOT_SENT_V1").put("exchange_status","REJECTED").put("order_status","REJECTED")
                        .put("error",text(proof,"error"))
                }
                result.put("entry_submission_attempted",false).put("executed_qty","0").put("campaign_status","CLOSED_OR_STOPPED")
            }
            NonExposureKind.UNTRIGGERED_CONDITIONAL_CANCELLATION -> {
                val parent=proof.getJSONObject("signed_order")
                check(!proof.has("signed_child") && before.optBoolean("untriggered_cancel_observed_v1",false) &&
                    campaignLifecycleStatus(before)=="CLOSED_OR_STOPPED" &&
                    before.optLong("cancel_reconciled_at_ms")>0 && at>=before.optLong("cancel_reconciled_at_ms") &&
                    exchangeOrderStatus(before)==text(parent,"algoStatus") &&
                    before.optString("cancel_reconciled_status")==text(parent,"algoStatus") &&
                    conditionalUntriggeredZeroIdentity(before,parent) &&
                    noPosition(proof.getJSONArray("positions_after"),symbol,true) &&
                    proof.getJSONArray("standard").length()==0 && proof.getJSONArray("algos").length()==0) {
                    "UNTRIGGERED_CONDITIONAL_SIGNED_PROOF_UNPROVEN"
                }
            }
            NonExposureKind.ZERO_CANCELLATION -> {
                check(campaignLifecycleStatus(before)=="CLOSED_OR_STOPPED" && before.optLong("cancel_reconciled_at_ms")>0 &&
                    at>=before.optLong("cancel_reconciled_at_ms") && listOf("fill_observed_at_ms","position_open_observed_at_ms").none { before.has(it) })
                val order=proof.getJSONObject("signed_order")
                val direct=before.optString("kind") in setOf("LIMIT","MARKET")
                val execution=if(direct) order else proof.getJSONObject("signed_child")
                val executionId=exactId(execution,"orderId")
                if(direct) {
                    val zero=checkNotNull(zeroEntryProof(before,order,account))
                    check(text(order,"status") in setOf("CANCELED","CANCELLED") && exchangeOrderStatus(before)==text(order,"status") &&
                        sameProof(zero,before.getJSONObject("settlement_zero_entry_proof_v1")) &&
                        before.optString("exchange_order_id").let { it.isBlank() || it==executionId } &&
                        futuresTerminalEntryProvenUnfilled(before,order) &&
                        before.optString("conditional_actual_order_id").isBlank() && before.optString("conditional_parent_status").isBlank())
                } else {
                    check(conditionalZeroIdentity(before,order,execution) &&
                        before.optString("conditional_actual_order_id")==executionId &&
                        before.optString("conditional_parent_status")==text(order,"algoStatus") &&
                        exchangeOrderStatus(before)==text(order,"algoStatus"))
                    val recorded=before.getJSONObject("entry_fill_observation_receipt")
                    check(text(recorded,"client_id")==text(execution,"clientOrderId") && text(recorded,"order_id")==executionId &&
                        text(recorded,"symbol")==symbol && text(recorded,"side")==text(execution,"side") &&
                        text(recorded,"status")==text(execution,"status") && qty(recorded,"quantity").signum()==0)
                }
                check(before.optString("actual_entry_order_id")==executionId && qty(before,"actual_entry_executed_qty").signum()==0 &&
                    before.optString("actual_entry_order_status")==text(execution,"status") &&
                    (before.optJSONArray("entry_fill_observation_history") ?: JSONArray()).let { history ->
                        rows(history).all { qty(it,"quantity").signum()==0 && text(it,"order_id")==executionId }
                    } && noPosition(proof.getJSONArray("positions_after"),symbol,true) &&
                    proof.getJSONArray("standard").length()==0 && proof.getJSONArray("algos").length()==0) { "ZERO_CANCELLATION_SIGNED_PROOF_UNPROVEN" }
            }
        }
        return result
    }
    private val pretransportKinds=setOf(NonExposureKind.PRE_TRANSPORT_NOT_SENT,NonExposureKind.ARMED_TRANSPORT_NOT_SENT)
    private fun rejectionObservation(prior:JSONObject,proof:JSONObject,revision:Long):JSONObject {
        check(revision>0 && !prior.has(NO_DISPATCH_OBSERVATION) && !prior.has(KEY))
        check(NonExposureKind.valueOf(text(proof,"kind")) in pretransportKinds)
        return nonExposureTransition(prior,proof).put(NO_DISPATCH_OBSERVATION,JSONObject()
            .put("journal_revision_before",revision).put("prior",JSONObject(prior.toString()))
            .put("proof",JSONObject(proof.toString())))
    }
    private fun observationBound(row:JSONObject,proof:JSONObject?=null):Boolean = runCatching {
        val observation=row.getJSONObject(NO_DISPATCH_OBSERVATION)
        val recorded=observation.getJSONObject("proof")
        check(proof==null || sameProof(recorded,proof))
        val expected=rejectionObservation(observation.getJSONObject("prior"),recorded,observation.getLong("journal_revision_before"))
        check(canonical(nonExposureState(row))==canonical(nonExposureState(expected)))
        true
    }.getOrDefault(false)
    internal data class PredispatchResult(val row:JSONObject?,val released:Boolean)

    /** Persist the observed rejection first, under the exact prepared/armed
     * journal CAS. This is not a financial release: the terminal row continues
     * to reserve risk until a separately guarded receipt is read back. */
    fun recordPredispatchStop(store:FuturesCampaignStateStore,key:String,expected:FuturesStateSnapshot,
        prior:JSONObject,account:String,kind:NonExposureKind,at:Long,detail:String):PredispatchResult {
        val staged=runCatching {
            check(kind in pretransportKinds && store.readVersionedState(key)==expected)
            val revision=checkNotNull(expected.revision);val all=JSONArray(checkNotNull(expected.value))
            val id=text(prior,"client_id");val index=rows(all).indices.single { all.getJSONObject(it).optString("client_id")==id }
            val owner=all.getJSONObject(index);independentOwner(all,owner)
            // Compare the exact JSON persistence form (JSONObject serializes 6.0 as 6).
            // No tolerance or ignored fields: only the same durable representation is accepted.
            check(canonical(owner)==canonical(JSONObject(prior.toString()))) { "NO_DISPATCH_DURABLE_ROW_CHANGED" }
            val proof=JSONObject().put("kind",kind.name).put("account",account).put("owner",id)
                .put("generation",generation(owner)).put("observed_at_ms",at).put("error",detail)
                .put("source",if(kind==NonExposureKind.ARMED_TRANSPORT_NOT_SENT)
                    "ADAPTER_EXPOSURE_NOT_SUBMITTED_EXCEPTION" else "DURABLE_PREPARE_BEFORE_ARM")
            val next=rejectionObservation(owner,proof,revision)
            all.put(index,next)
            val committed=checkNotNull(store.compareAndSwapState(key,expected,all.toString()))
            check(store.readVersionedState(key)==committed)
            next
        }.getOrNull() ?: return PredispatchResult(null,false)
        val released=resumePredispatchStop(store,key,staged,account)
        return PredispatchResult(released ?: staged,released!=null)
    }

    /** Read-only recovery until the guarded receipt CAS. Never retry a POST.
     * Only the exact persisted, non-conflicting observation may be certified. */
    fun resumePredispatchStop(store:FuturesCampaignStateStore,key:String,row:JSONObject,account:String):JSONObject? = runCatching {
        val proof=row.getJSONObject(NO_DISPATCH_OBSERVATION).getJSONObject("proof")
        check(account==text(proof,"account") && observationBound(row,proof))
        val expected=store.readVersionedState(key)
        commitNonExposure(store,key,expected,row,account,NonExposureKind.valueOf(text(proof,"kind")),
            proof.getLong("observed_at_ms"),proof)
    }.getOrNull()

    private fun nonExposureBound(owner:JSONObject,all:JSONArray,account:String?):Boolean = runCatching {
        independentOwner(all,owner)
        val r=owner.getJSONObject(KEY);check(r.optString("schema")==noExposureSchema && (account==null || r.optString("account")==account))
        check(r.optLong("journal_revision_before")>0 && r.getLong("financial_ledger_revision")>=0)
        val proof=r.getJSONObject("proof");check(r.optString("account")==proof.optString("account") && r.optString("owner")==text(owner,"client_id") && r.getLong("generation")==generation(owner))
        val prior=r.getJSONObject("prior")
        val expected=nonExposureTransition(prior,proof)
        if(proof.optString("kind")==NonExposureKind.UNTRIGGERED_CONDITIONAL_CANCELLATION.name) {
            val parentId=text(owner,"exchange_order_id")
            check(rows(all).none { it!==owner && it.optString("symbol")==owner.optString("symbol") &&
                it.optString("kind") in setOf("STOP","TAKE_PROFIT") && it.optString("exchange_order_id")==parentId })
        }
        val order=owner.optString("actual_entry_order_id")
        if(order.isNotBlank()) check(rows(all).none { it!==owner && it.optString("symbol")==owner.optString("symbol") &&
            (it.optString("actual_entry_order_id")==order || it.optString("exchange_order_id")==order) })
        check(canonical(nonExposureState(owner))==canonical(nonExposureState(expected)))
        true
    }.getOrDefault(false)
    fun nonExposureReleased(owner:JSONObject,all:JSONArray,account:String,ledger:FuturesEntryFinancialLedger,finance:FuturesStateSnapshot):Boolean =
        isNonExposure(owner) && nonExposureBound(owner,all,account) && ledger.noExposureAt(account,owner.optString("symbol"),owner.optString("client_id"),finance,owner.optString("actual_entry_order_id"))

    /** Exact durable row + authoritative paired revision; receipt and terminal
     * transition are one guarded write. Returns the durable row only after readback. */
    fun commitNonExposure(store:FuturesCampaignStateStore,key:String,expected:FuturesStateSnapshot,prior:JSONObject,
                          account:String,kind:NonExposureKind,at:Long,evidence:JSONObject):JSONObject? = runCatching {
        val pair=checkNotNull(store.readVersionedPair(key,FUTURES_ENTRY_FINANCIAL_LEDGER_KEY))
        check(pair.journal==expected && (expected.revision ?: 0)>0 && (pair.ledger.revision ?: -1)>=0)
        val all=JSONArray(checkNotNull(pair.journal.value));val id=text(prior,"client_id")
        val index=rows(all).indices.single { all.getJSONObject(it).optString("client_id")==id }
        val owner=all.getJSONObject(index);independentOwner(all,owner)
        val ledger=FuturesEntryFinancialLedger(store)
        if(owner.has(KEY)) {
            check(generation(owner)==generation(prior))
            if(prior.has(NO_DISPATCH_OBSERVATION)) check(sameProof(prior.getJSONObject(NO_DISPATCH_OBSERVATION),owner.getJSONObject(NO_DISPATCH_OBSERVATION)))
            check(nonExposureReleased(owner,all,account,ledger,pair.ledger) && store.readVersionedPair(key,FUTURES_ENTRY_FINANCIAL_LEDGER_KEY)==pair)
            return owner
        }
        check(canonical(owner)==canonical(prior)) { "NON_EXPOSURE_DURABLE_ROW_CHANGED" }
        check(ledger.noExposureAt(account,text(owner,"symbol"),id,pair.ledger,owner.optString("actual_entry_order_id"))) { "NON_EXPOSURE_LEDGER_CONFLICT" }
        val proof=JSONObject(evidence.toString()).put("kind",kind.name).put("account",account).put("owner",id)
            .put("generation",generation(owner)).put("observed_at_ms",at)
        val next=nonExposureTransition(owner,proof)
        next.put(KEY,JSONObject().put("schema",noExposureSchema).put("account",account).put("owner",id).put("generation",generation(owner))
            .put("journal_revision_before",expected.revision).put("financial_ledger_revision",pair.ledger.revision)
            .put("prior",JSONObject(owner.toString())).put("proof",proof))
        all.put(index,next)
        check(nonExposureReleased(next,all,account,ledger,pair.ledger))
        val committed=checkNotNull(store.compareAndSwapStateWithGuard(key,expected,all.toString(),FUTURES_ENTRY_FINANCIAL_LEDGER_KEY,pair.ledger))
        val verified=checkNotNull(store.readVersionedPair(key,FUTURES_ENTRY_FINANCIAL_LEDGER_KEY))
        check(verified.journal==committed && verified.ledger==pair.ledger)
        val readback=JSONArray(checkNotNull(verified.journal.value));val row=readback.getJSONObject(index)
        check(nonExposureReleased(row,readback,account,ledger,verified.ledger))
        row
    }.getOrNull()

    private fun receiptBound(owner:JSONObject,all:JSONArray,account:String?=null,
                 proven:(FuturesEntryFinancialLedger.Scope)->Boolean={ true }):Boolean = runCatching {
        if(isNonExposure(owner)) return nonExposureBound(owner,all,account)
        val receipt=owner.getJSONObject(KEY);val bound=text(receipt,"account")
        check(account==null || bound==account)
        receiptMatches(receipt,plan(all,owner,bound,proven))
    }.getOrDefault(false)

    /** Enforced by the real store for every write, not just the release CAS.
     * Receipts are append-only. A later conflict may re-reserve the owner,
     * but a stale write cannot erase the receipt or resurrect its validity.
     * A new receipt is accepted only as the sole semantic change in a guarded
     * journal/financial-ledger transaction. */
    fun journalWriteAllowed(before:String?,after:String,journalRevision:Long,
                            settlementGuardRevision:Long?=null):Boolean = runCatching {
        val old=JSONArray(before ?: "[]");val next=JSONArray(after)
        fun observations(all:JSONArray):Map<String,JSONObject> {
            val result=linkedMapOf<String,JSONObject>()
            for(row in rows(all)) if(row.has(NO_DISPATCH_OBSERVATION)) {
                val id=text(row,"client_id")
                check(row.optString("intent_role")=="ENTRY" && rows(all).count { it.optString("client_id")==id }==1 && result.put(id,row)==null)
                row.getJSONObject(NO_DISPATCH_OBSERVATION)
            }
            return result
        }
        val oldObservations=observations(old);val newObservations=observations(next)
        for((id,prior) in oldObservations) {
            val now=checkNotNull(newObservations[id])
            check(generation(prior)==generation(now) && sameProof(prior.getJSONObject(NO_DISPATCH_OBSERVATION),now.getJSONObject(NO_DISPATCH_OBSERVATION)))
            check(observationBound(prior) || !observationBound(now))
        }
        val stagedIds=newObservations.keys-oldObservations.keys
        if(stagedIds.isNotEmpty()) {
            check(stagedIds.size==1 && settlementGuardRevision==null)
            val id=stagedIds.single();val row=newObservations.getValue(id);independentOwner(next,row)
            val marker=row.getJSONObject(NO_DISPATCH_OBSERVATION);val prior=marker.getJSONObject("prior")
            val index=rows(old).indices.single { old.getJSONObject(it).optString("client_id")==id }
            check(marker.getLong("journal_revision_before")==journalRevision && !row.has(KEY) && observationBound(row))
            check(canonical(old.getJSONObject(index))==canonical(prior))
            val reverted=JSONArray(next.toString()).put(index,prior)
            check(canonical(reverted)==canonical(old))
        }
        fun marked(all:JSONArray):Map<String,JSONObject> {
            val result=linkedMapOf<String,JSONObject>()
            for(row in rows(all)) if(row.has(KEY)) {
                check(row.optString("intent_role","ENTRY")=="ENTRY")
                val id=text(row,"client_id");check(result.put(id,row)==null && rows(all).count { it.optString("client_id")==id }==1)
                row.getJSONObject(KEY)
            }
            return result
        }
        val previous=marked(old);val incoming=marked(next)
        for((id,prior) in previous) {
            val now=checkNotNull(incoming[id]);check(generation(prior)==generation(now))
            check(sameProof(prior.getJSONObject(KEY),now.getJSONObject(KEY)))
            // No write-restore of an old, formerly valid settlement after a
            // durable late/conflicting observation has invalidated it.
            check(receiptBound(prior,old) || !receiptBound(now,next))
        }
        val added=incoming.keys-previous.keys
        if(added.isNotEmpty()) {
            check(added.size==1 && settlementGuardRevision!=null && settlementGuardRevision>=0)
            val id=added.single();val row=incoming.getValue(id);val receipt=row.getJSONObject(KEY)
            check(receipt.optLong("journal_revision_before")==journalRevision &&
                receipt.optLong("financial_ledger_revision")==settlementGuardRevision && receiptBound(row,next))
            if(isNonExposure(row)) {
                val prior=receipt.getJSONObject("prior")
                val index=rows(old).indices.single { old.getJSONObject(it).optString("client_id")==id }
                check(canonical(old.getJSONObject(index))==canonical(prior))
                val expectedRow=nonExposureTransition(prior,receipt.getJSONObject("proof"))
                row.remove(KEY);check(canonical(row)==canonical(expectedRow))
                next.put(index,prior)
            } else {
                check(settlementGuardRevision>0);row.remove(KEY)
            }
            check(canonical(old)==canonical(next))
        }
        true
    }.getOrDefault(false)

    /** Only the exact versioned canonical journal can be replaced. The proof
     * is prepared BEFORE the fresh signed position request. The synchronous local call order is explicit even at equal wall clock
     * timestamps; no provider sequence is inferred. */
    fun commit(store:FuturesCampaignStateStore,key:String,expected:FuturesStateSnapshot,ownerId:String,account:String,
               proven:(FuturesEntryFinancialLedger.Scope)->Boolean,clock:()->Long,
               signedFlatAfterProof:()->FlatObservation):String? = runCatching {
        val snapshot=store.readVersionedState(key)
        val raw=checkNotNull(snapshot.value);val all=JSONArray(raw)
        val owner=rows(all).single { it.optString("client_id")==ownerId }
        if(owner.has(KEY)) return if(released(owner,all,account,proven)) null else "SETTLEMENT_EXISTING_RECEIPT_CONFLICT"
        check(snapshot==expected && snapshot.revision!=null && snapshot.revision>0) { "SETTLEMENT_JOURNAL_VERSION_CHANGED" }
        val finance=store.readVersionedState(FUTURES_ENTRY_FINANCIAL_LEDGER_KEY)
        check(finance.revision!=null && finance.revision>0 && finance.value!=null) { "SETTLEMENT_FINANCIAL_LEDGER_NOT_DURABLE" }
        val p=plan(all,owner,account,proven)
        // A newly observed flat cannot settle a predecessor after another owner
        // has appeared on the symbol. Already committed receipts remain valid.
        check(rows(all).none { it!==owner && it.optString("intent_role","ENTRY")=="ENTRY" &&
            it.optString("symbol")==p.symbol && generation(it)>=p.generation }) { "SETTLEMENT_NEWER_OWNER_PRESENT" }
        val proofAt=clock()
        check(proofAt>=p.maxGeneration) { "SETTLEMENT_LOCAL_ORDER_UNPROVEN" }
        val observed=signedFlatAfterProof()
        val requestedAt=observed.requestedAt;val receivedAt=observed.receivedAt;val positions=observed.positions
        check(observed.account==account && observed.standard.length()==0 && observed.algos.length()==0 &&
            requestedAt>=proofAt && receivedAt>=requestedAt && flat(positions,p.symbol)) { "SETTLEMENT_SIGNED_FLAT_UNPROVEN" }
        // Recheck the financial pages before committing; the account admission
        // path rechecks them again on restart or any later admission.
        check(plan(all,owner,account,proven)==p) { "SETTLEMENT_FINANCIAL_EVIDENCE_CHANGED" }
        val created=clock();check(created>=receivedAt)
        val receipt=JSONObject().put("schema",schema).put("account",account).put("owner",p.ownerId).put("generation",p.generation)
            .put("symbol",p.symbol).put("direction",p.direction).put("exit",p.finalExitId).put("linked_client_ids",JSONArray(p.ids)).put("linked_orders",JSONArray(p.identities))
            .put("journal_evidence_sha256",p.digest).put("journal_revision_before",snapshot.revision)
            .put("entry_and_exit_qty",p.total.stripTrailingZeros().toPlainString()).put("remaining_qty","0")
            .put("position_source","SIGNED_POSITION_GET_AFTER_PROOF_V1").put("proof_completed_at_ms",proofAt)
            .put("proof_local_sequence",1).put("open_books_local_sequence",2).put("position_local_sequence",3).put("financial_ledger_revision",finance.revision)
            .put("position_requested_at_ms",requestedAt).put("position_received_at_ms",receivedAt).put("receipt_created_at_ms",created)
            .put("signed_standard_orders",observed.standard).put("signed_algo_orders",observed.algos).put("signed_positions",positions)
        owner.put(KEY,receipt)
        check(released(owner,all,account,proven)) { "SETTLEMENT_RECEIPT_SELF_CHECK" }
        check(store.compareAndSwapStateWithGuard(key,snapshot,all.toString(),FUTURES_ENTRY_FINANCIAL_LEDGER_KEY,finance)!=null) { "SETTLEMENT_ATOMIC_COMMIT_UNRESOLVED" }
        null
    }.getOrElse { "CAMPAIGN_SETTLEMENT_UNPROVEN:"+(it.message ?: it.javaClass.simpleName) }
}
