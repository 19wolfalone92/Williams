package com.williamsbot

import java.math.BigDecimal
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.util.Base64

/** Same monetary input domain and reason priority as futures_entry_financial.py.
 * These are signed trade receipts, not a balance, funding allocator or order authority. */
internal object FuturesEntryFinancial {
    val keys = listOf("symbol","side","positionSide","orderId","id","time","qty","price","commission","commissionAsset","realizedPnl")
    private val decimalForm = Regex("[+-]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)(?:[eE][+-]?[0-9]+)?")
    private val idForm = Regex("[0-9]{1,19}")
    private val symbolForm = Regex("[A-Z0-9]{1,30}")
    private val assetForm = Regex("[A-Z0-9]{1,20}")
    val permanent = setOf("ENTRY_TRADE_ID_CONFLICT","ENTRY_TRADE_IDENTITY_UNPROVEN","ENTRY_TRADE_ROW_UNPROVEN",
        "ENTRY_TRADE_QUANTITY_CONFLICT","ENTRY_TRADE_SCOPE_UNPROVEN","ENTRY_TRADE_PAGE_MALFORMED",
        "ENTRY_TRADE_ACCOUNT_OR_OWNER_CHANGED")
    private val priority = listOf("ENTRY_TRADE_ID_CONFLICT","ENTRY_TRADE_IDENTITY_UNPROVEN","ENTRY_TRADE_ROW_UNPROVEN",
        "ENTRY_TRADE_QUANTITY_CONFLICT","ENTRY_TRADE_PAGE_SATURATED","ENTRY_TRADE_PAGE_INCOMPLETE","ENTRY_TRADE_COMMISSION_ASSET_UNVALUED")
    fun money(raw: String?, signed: Boolean = false, positive: Boolean = false): String {
        require(raw != null && raw.length <= 260 && decimalForm.matches(raw))
        val v = raw.toBigDecimal()
        require(v.precision() <= 128 && v.scale() in -128..128 && (signed || v.signum() >= 0) && (!positive || v.signum() > 0))
        val plain=fmt(v);val canonical=plain.toBigDecimal()
        require(canonical.precision()<=128 && canonical.scale() in -128..128)
        return plain
    }
    fun id(raw: String?, positive: Boolean = false): String {
        require(raw != null && idForm.matches(raw))
        val n = raw.toLong()
        require(!positive || n > 0L)
        return n.toString()
    }
    private fun fmt(v:BigDecimal):String = if (v.signum()==0) "0" else v.stripTrailingZeros().toPlainString()
    private class Ownership : RuntimeException()
    fun canonical(row:Map<String,String?>,symbol:String,side:String,orderId:String):Map<String,String> {
        if (row["symbol"]!=symbol || row["side"]!=side || row["positionSide"]!="BOTH" || id(row["orderId"],true)!=orderId) throw Ownership()
        val asset=row["commissionAsset"]
        require(asset!=null && assetForm.matches(asset))
        return linkedMapOf("symbol" to symbol,"side" to side,"positionSide" to "BOTH","orderId" to orderId,
            "id" to id(row["id"]),"time" to id(row["time"],true),"qty" to money(row["qty"],positive=true),
            "price" to money(row["price"],positive=true),"commission" to money(row["commission"]),
            "commissionAsset" to asset,"realizedPnl" to money(row["realizedPnl"],signed=true))
    }
    data class Proof(val quantity:String,val notional:String,val realizedPnl:String,val commissions:Map<String,String>,val ids:List<String>)
    data class Evaluation(val rows:List<Map<String,String>>,val reason:String,val proof:Proof?)
    fun evaluate(symbol:String,side:String,orderId:String,expectedQty:String,
                 rows:List<Map<String,String?>?>?,prior:List<Map<String,String>> = emptyList()):Evaluation {
        val order:String; val expected:BigDecimal
        try {
            order=id(orderId,true);expected=money(expectedQty,positive=true).toBigDecimal()
            require(side in setOf("BUY","SELL") && symbolForm.matches(symbol))
        } catch (_:Exception) { return Evaluation(emptyList(),"ENTRY_TRADE_SCOPE_UNPROVEN",null) }
        if (rows==null) return Evaluation(emptyList(),"ENTRY_TRADE_PAGE_MALFORMED",null)
        val reasons=mutableSetOf<String>();val accepted=linkedMapOf<String,Map<String,String>>()
        if(rows.size>=1000) reasons.add("ENTRY_TRADE_PAGE_SATURATED")
        for (row in rows) {
            val item=try { require(row!=null);canonical(row,symbol,side,order) }
            catch (_:Ownership) { reasons.add("ENTRY_TRADE_IDENTITY_UNPROVEN");continue }
            catch (_:Exception) { reasons.add("ENTRY_TRADE_ROW_UNPROVEN");continue }
            val old=accepted.putIfAbsent(item.getValue("id"),item)
            if(old!=null && old!=item) reasons.add("ENTRY_TRADE_ID_CONFLICT")
        }
        for (old in prior) {
            val item=accepted[old.getValue("id")]
            if(item==null) reasons.add("ENTRY_TRADE_PAGE_INCOMPLETE")
            else if(item!=old) reasons.add("ENTRY_TRADE_ID_CONFLICT")
        }
        val ordered=accepted.values.sortedBy { it.getValue("id").toLong() }
        var qty=BigDecimal.ZERO;var notional=BigDecimal.ZERO;var pnl=BigDecimal.ZERO
        val fees=sortedMapOf<String,BigDecimal>()
        for (row in ordered) {
            val q=row.getValue("qty").toBigDecimal();qty+=q
            notional+=q*row.getValue("price").toBigDecimal();pnl+=row.getValue("realizedPnl").toBigDecimal()
            val asset=row.getValue("commissionAsset")
            fees[asset]=(fees[asset]?:BigDecimal.ZERO)+row.getValue("commission").toBigDecimal()
        }
        if(qty>expected) reasons.add("ENTRY_TRADE_QUANTITY_CONFLICT")
        else if(qty<expected) reasons.add("ENTRY_TRADE_PAGE_INCOMPLETE")
        if(fees.keys.any { it!="USDT" }) reasons.add("ENTRY_TRADE_COMMISSION_ASSET_UNVALUED")
        return Evaluation(ordered,priority.firstOrNull { it in reasons }?:"",
            Proof(fmt(qty),fmt(notional),fmt(pnl),fees.mapValues { fmt(it.value) },ordered.map { it.getValue("id") }))
    }
}

/** A bounded-retry CAS over the existing SQLite-backed versioned state store.
 * Individual IDs are immutable per account/symbol. No truncation or inferred
 * release; an unresolved or unreadable financial state blocks new exposure.
 * Android capacity/latency and whole-intent-journal atomicity require separate qualification.
 */
internal const val FUTURES_ENTRY_FINANCIAL_LEDGER_KEY="futures_entry_financial_ledger_v1"
internal class FuturesEntryFinancialLedger(private val store:FuturesCampaignStateStore) {
    data class Scope(val account:String,val symbol:String,val side:String,val clientId:String,val orderId:String,val quantity:String) {
        fun normalized():Scope {
            require(Regex("[a-f0-9]{64}").matches(account) && Regex("[A-Z0-9]{1,30}").matches(symbol) && side in setOf("BUY","SELL"))
            require(clientId.isNotBlank() && clientId.length<=128)
            return copy(orderId=FuturesEntryFinancial.id(orderId,true),quantity=FuturesEntryFinancial.money(quantity,positive=true))
        }
    }
    // V1 stays byte-for-byte unchanged until a research incremental record is created.
    private data class Incremental(val budget:String,val stop:String,var status:String,var observed:String)
    private data class Record(val scope:Scope,var reason:String,val trades:MutableList<Map<String,String>>,val evidence:MutableList<String>,var incremental:Incremental?=null)
    data class IncrementalResult(val projection:FuturesEntryCommitment.Projection?,val blocker:String?)
    private val incrementalTerminal=setOf("FILLED","CANCELED","EXPIRED","EXPIRED_IN_MATCH","REJECTED")
    private val incrementalSticky=FuturesEntryFinancial.permanent+setOf("ENTRY_TRADE_PLAN_CONFLICT","ENTRY_TRADE_CUMULATIVE_CONFLICT","ENTRY_TRADE_LEGACY_RECONCILIATION_REQUIRED")
    private val key=FUTURES_ENTRY_FINANCIAL_LEDGER_KEY
    fun snapshot():FuturesStateSnapshot=store.readVersionedState(key)
    // Persistent one-way research admission fence, stored by the existing journal
    // adapter. No release or production opt-in is granted by this marker.
    private val researchFenceKey="futures_entry_financial_research_fence_v1"
    fun researchFenceActive():Boolean=store.readVersionedState(researchFenceKey).value!=null
    fun enableResearchFence() {
        repeat(16) {
            val old=store.readVersionedState(researchFenceKey)
            if(old.value!=null) {
                check(old.value=="BLOCK_NEW_RISK") { "ENTRY_TRADE_RESEARCH_FENCE_UNPROVEN" }
                return
            }
            check(old.revision!=null) { "ENTRY_TRADE_RESEARCH_FENCE_NOT_DURABLE" }
            if(store.compareAndSwapState(researchFenceKey,old,"BLOCK_NEW_RISK")!=null) return
        }
        error("ENTRY_TRADE_RESEARCH_FENCE_CAS_UNRESOLVED")
    }
    private fun duplicateOwners(records:Map<String,Record>,scope:Scope):List<Record> =
        records.values.filter { it.scope.account==scope.account && it.scope.symbol==scope.symbol &&
            it.scope.orderId==scope.orderId && it.scope.ownerKey()!=scope.ownerKey() }
    private fun retainOrderOwnerConflict(records:Map<String,Record>,record:Record) {
        val others=duplicateOwners(records,record.scope)
        if(others.isEmpty()) return
        // The exchange order is symbol-scoped. Different trade IDs cannot
        // establish distinct owners of that same order. Keep both receipts;
        // poison both proofs permanently rather than choosing an owner.
        val conflicts=(others+record).sortedBy { it.scope.ownerKey() }
        val evidence="ORDER_OWNER_CONFLICT:"+conflicts.joinToString("|"){it.scope.ownerKey()}
        conflicts.forEach {
            it.reason="ENTRY_TRADE_ACCOUNT_OR_OWNER_CHANGED"
            if(evidence !in it.evidence) it.evidence.add(evidence)
        }
    }
    private fun Scope.ownerKey() = "$symbol:$clientId"
    private fun DataOutputStream.string(s:String) { val b=s.toByteArray(Charsets.UTF_8);writeInt(b.size);write(b) }
    private fun DataInputStream.string():String { val n=readInt();require(n>=0 && n<=available());val b=ByteArray(n);readFully(b);return b.toString(Charsets.UTF_8) }
    private fun DataInputStream.count():Int = readInt().also { require(it>=0 && it<=available()/4) }
    private fun encode(records:Map<String,Record>):String {
        val bytes=ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            val version=if(records.values.any { it.incremental!=null }) 2 else 1
            out.writeInt(version);out.writeInt(records.size)
            for (record in records.toSortedMap().values) {
                val s=record.scope
                listOf(s.account,s.symbol,s.side,s.clientId,s.orderId,s.quantity,record.reason).forEach { out.string(it) }
                out.writeInt(record.trades.size)
                for (row in record.trades.sortedBy { it.getValue("id").toLong() }) FuturesEntryFinancial.keys.forEach { out.string(row.getValue(it)) }
                out.writeInt(record.evidence.size);record.evidence.forEach { out.string(it) }
                if(version==2) {val i=record.incremental;out.writeBoolean(i!=null);if(i!=null) listOf(i.budget,i.stop,i.status,i.observed).forEach { out.string(it) }}
            }
        }
        return Base64.getEncoder().encodeToString(bytes.toByteArray())
    }
    private fun decode(raw:String?):MutableMap<String,Record> {
        if(raw==null) return linkedMapOf()
        val records=linkedMapOf<String,Record>()
        DataInputStream(ByteArrayInputStream(Base64.getDecoder().decode(raw))).use { input ->
            val version=input.readInt();require(version==1 || version==2)
            repeat(input.count()) {
                val scope=Scope(input.string(),input.string(),input.string(),input.string(),input.string(),input.string()).normalized()
                val reason=input.string();val trades=mutableListOf<Map<String,String>>()
                repeat(input.count()) {
                    val row=FuturesEntryFinancial.keys.associateWith { input.string() }
                    require(FuturesEntryFinancial.canonical(row,scope.symbol,scope.side,scope.orderId)==row)
                    require(trades.none { it["id"]==row["id"] });trades.add(row)
                }
                val evidence=mutableListOf<String>();repeat(input.count()) { evidence.add(input.string()) }
                val incremental=if(version==2 && input.readBoolean()) Incremental(input.string(),input.string(),input.string(),input.string()).also {
                    require(FuturesEntryFinancial.money(it.budget,positive=true)==it.budget)
                    require(FuturesEntryFinancial.money(it.stop,positive=true)==it.stop)
                    require(FuturesEntryFinancial.money(it.observed)==it.observed)
                } else null
                require(records.put(scope.ownerKey(),Record(scope,reason,trades,evidence,incremental))==null)
            }
            require(input.available()==0)
        }
        return records
    }
    private fun <T> update(action:(MutableMap<String,Record>)->T):T {
        repeat(16) {
            val old=store.readVersionedState(key);val records=decode(old.value);val result=action(records)
            val next=encode(records)
            if(next==old.value) {
                // A concurrent mutation after the initial read must not return
                // a stale successful idempotent result. Compare revisions too.
                if(store.readVersionedState(key)==old) return result
                return@repeat
            }
            if(store.compareAndSwapState(key,old,next)!=null) return result
        }
        error("ENTRY_TRADE_LEDGER_CAS_UNRESOLVED")
    }
    private fun ensure(records:MutableMap<String,Record>,scope:Scope):Record {
        val current=records.getOrPut(scope.ownerKey()) { Record(scope,"ENTRY_TRADE_PAGE_INCOMPLETE",mutableListOf(),mutableListOf()) }
        if(current.scope!=scope || records.values.any { it.scope.account!=scope.account }) {
            current.reason="ENTRY_TRADE_ACCOUNT_OR_OWNER_CHANGED"
            val evidence="OWNER_CONFLICT:"+scope.toString()
            if(evidence !in current.evidence) current.evidence.add(evidence)
        }
        retainOrderOwnerConflict(records,current)
        return current
    }
    fun begin(scope:Scope):String {
        val exact=scope.normalized()
        return update { ensure(it,exact).reason }
    }
    fun record(scope:Scope,rows:List<Map<String,String?>?>?,rawEvidence:String):String {
        val exact=scope.normalized()
        return update { records ->
            val record=ensure(records,exact)
            if(record.incremental!=null) {
                record.reason="ENTRY_TRADE_PLAN_CONFLICT"
                if(rawEvidence !in record.evidence) record.evidence.add(rawEvidence)
                return@update record.reason
            }
            val result=FuturesEntryFinancial.evaluate(exact.symbol,exact.side,exact.orderId,exact.quantity,rows,record.trades)
            var reason=result.reason
            if(record.scope==exact) for(row in result.rows) {
                val foreign=records.values.any { other -> other!==record && other.scope.account==exact.account &&
                    other.scope.symbol==exact.symbol && other.trades.any { it["id"]==row["id"] } }
                val prior=record.trades.firstOrNull { it["id"]==row["id"] }
                if(foreign || (prior!=null && prior!=row)) reason="ENTRY_TRADE_ID_CONFLICT"
                else if(prior==null) record.trades.add(row)
            }
            if(record.reason in FuturesEntryFinancial.permanent) reason=record.reason
            record.reason=reason
            if(rawEvidence !in record.evidence) record.evidence.add(rawEvidence)
            reason
        }
    }
    fun proven(scope:Scope):Boolean = provenAt(scope,store.readVersionedState(key))
    fun provenAt(scope:Scope,snapshot:FuturesStateSnapshot):Boolean {
        val exact=scope.normalized();val records=decode(snapshot.value)
        val record=records[exact.ownerKey()]?:return false
        if(record.reason.isNotEmpty() || duplicateOwners(records,record.scope).isNotEmpty()) return false
        record.incremental?.let { i ->
            return record.scope.copy(quantity=i.observed)==exact && i.status in incrementalTerminal &&
                projectStored(record).blocker==null
        }
        if(record.scope!=exact) return false
        return FuturesEntryFinancial.evaluate(exact.symbol,exact.side,exact.orderId,exact.quantity,record.trades).reason.isEmpty()
    }
    /** Research-only event path. Original scope quantity is immutable planned quantity,
     * while observed quantity may grow. One CAS stores IDs, evidence and projection inputs.
     * A partial or unknown observation cannot authorize exposure. It is not a STOP proof.
     */
    private fun projectStored(r:Record):FuturesEntryCommitment.Projection {
        val i=checkNotNull(r.incremental)
        return FuturesEntryCommitment.project(r.scope.symbol,r.scope.side,r.scope.orderId,r.scope.quantity,
            i.budget,i.stop,i.status,i.observed,if(r.reason.isNotEmpty() && i.status in incrementalTerminal) null else r.trades,r.trades)
    }
    private fun view(r:Record)=IncrementalResult(r.incremental?.let { projectStored(r) },r.reason.ifEmpty { null })
    fun incremental(scope:Scope):IncrementalResult? {
        val exact=scope.normalized();val r=decode(store.readVersionedState(key).value)[exact.ownerKey()]?:return null
        if(r.scope!=exact) return IncrementalResult(null,"ENTRY_TRADE_ACCOUNT_OR_OWNER_CHANGED")
        return view(r)
    }
    fun recordIncremental(scope:Scope,budgetRaw:String,stopRaw:String,statusRaw:String,observedRaw:String,
        rows:List<Map<String,String?>?>?,rawEvidence:String,transportUnavailable:Boolean=false):IncrementalResult {
        val exact=scope.normalized()
        val budget=FuturesEntryFinancial.money(budgetRaw,positive=true);val stop=FuturesEntryFinancial.money(stopRaw,positive=true)
        val observed=FuturesEntryFinancial.money(observedRaw);val status=canonicalEntryFillStatus(statusRaw)
        return update { records ->
            val old=records[exact.ownerKey()]
            val record=old?:Record(exact,"",mutableListOf(),mutableListOf(),Incremental(budget,stop,status,observed)).also { records[exact.ownerKey()]=it }
            if(rawEvidence !in record.evidence) record.evidence.add(rawEvidence)
            retainOrderOwnerConflict(records,record)
            if(record.incremental==null) {
                record.reason="ENTRY_TRADE_LEGACY_RECONCILIATION_REQUIRED"
                return@update view(record)
            }
            val i=checkNotNull(record.incremental)
            if(record.scope.copy(quantity=exact.quantity)!=exact || records.values.any { it.scope.account!=exact.account }) {
                record.reason="ENTRY_TRADE_ACCOUNT_OR_OWNER_CHANGED";return@update IncrementalResult(null,record.reason)
            }
            // A corrupted proposed plan is not a reason to discard later signed receipts.
            // Keep the original plan, record the conflict, and continue accounting.
            if(record.scope.quantity!=exact.quantity || i.budget!=budget || i.stop!=stop)
                record.reason="ENTRY_TRADE_PLAN_CONFLICT"
            val stale=observed.toBigDecimal()<i.observed.toBigDecimal() ||
                (i.status in incrementalTerminal && (status!=i.status || observed!=i.observed))
            if(stale) {
                record.reason="ENTRY_TRADE_CUMULATIVE_CONFLICT"
                // A contradictory later cumulative observation is still evidence of
                // possible exposure. Keep its upper observed quantity; never erase it.
                if(observed.toBigDecimal()>i.observed.toBigDecimal()) i.observed=observed
            } else {i.status=status;i.observed=observed}
            // Validate row ownership independently of a possibly incomplete cumulative page.
            val verified=if(rows==null) null else FuturesEntryFinancial.evaluate(exact.symbol,exact.side,exact.orderId,"1",rows)
            val clean=if(rows==null) null else mutableListOf<Map<String,String?>?>()
            var identityConflict=false
            // Preserve malformed rows for the original projection validator. Filter foreign IDs.
            for(row in rows.orEmpty()) {
                val c=runCatching { FuturesEntryFinancial.canonical(checkNotNull(row),exact.symbol,exact.side,exact.orderId) }.getOrNull()
                if(c!=null && records.values.any { other -> other!==record && other.scope.account==exact.account &&
                    other.scope.symbol==exact.symbol && other.trades.any { it["id"]==c["id"] } }) {identityConflict=true;continue}
                clean!!.add(row)
            }
            val projection=FuturesEntryCommitment.project(exact.symbol,exact.side,exact.orderId,record.scope.quantity,
                i.budget,i.stop,i.status,i.observed,clean,record.trades)
            // Reuse canonical validator; never overwrite a first immutable trade ID.
            for(row in verified?.rows.orEmpty()) {
                if(records.values.any { other -> other!==record && other.scope.account==exact.account &&
                    other.scope.symbol==exact.symbol && other.trades.any { it["id"]==row["id"] } }) continue
                if(record.trades.none { it["id"]==row["id"] }) record.trades.add(row)
            }
            // A conflicting/incomplete page may not release the original pending reserve.
            val reason=if(identityConflict) "ENTRY_TRADE_ID_CONFLICT" else if(transportUnavailable && rows==null) "ENTRY_TRADE_SIGNED_PAGE_UNAVAILABLE" else projection.blocker.orEmpty()
            if(record.reason !in incrementalSticky) record.reason=reason.ifEmpty {
                if(i.status !in incrementalTerminal) "ENTRY_TRADE_NONTERMINAL_RECONCILIATION_REQUIRED" else ""
            }
            view(record)
        }
    }
    data class RetainedPortfolio(val known:ExactQuote,val entries:Map<String,IncrementalResult>,val blockers:List<String>,val revision:Long?)
    /** Read one immutable CAS revision. Historical V2 records without a proved
     * retirement/exit allocation are retained, never silently dropped. This
     * is a conservative retained-entry sum, not a complete position ledger. */
    fun retainedPortfolio(account:String,activeOwnerKeys:Set<String>):RetainedPortfolio {
        val snap=store.readVersionedState(key);val records=decode(snap.value)
        val entries=linkedMapOf<String,IncrementalResult>();val blockers=sortedSetOf<String>();var known=ExactQuote.ZERO
        for((owner,record) in records) {
            if(record.scope.account!=account) {blockers.add("ENTRY_TRADE_ACCOUNT_OR_OWNER_CHANGED:$owner");continue}
            if(duplicateOwners(records,record.scope).isNotEmpty()) blockers.add("ENTRY_TRADE_ACCOUNT_OR_OWNER_CHANGED:$owner")
            if(record.incremental==null) {
                if(owner in activeOwnerKeys) blockers.add("R97_LEGACY_COMMITMENT_UNPROVEN:$owner")
                continue
            }
            val v=view(record);entries[owner]=v;known+=checkNotNull(v.projection).total
            v.blocker?.let { blockers.add("$it:$owner") }
            if(owner !in activeOwnerKeys) blockers.add("R97_RETIREMENT_UNPROVEN:$owner")
        }
        for(owner in activeOwnerKeys-entries.keys) blockers.add("R97_ACTIVE_COMMITMENT_UNPROVEN:$owner")
        return RetainedPortfolio(known,entries,blockers.toList(),snap.revision)
    }
    fun researchAdmissionBlocker(account:String,activeOwnerKeys:Set<String>,equity:ExactQuote?):String {
        val retained=retainedPortfolio(account,activeOwnerKeys)
        if(equity!=null && equity>ExactQuote.ZERO && retained.known>equity*ExactQuote.of("0.006")) return "R97_EXACT_PORTFOLIO_CAP"
        return "R96_EXACT_LEDGER_RESEARCH_NO_NEW_RISK"
    }
    /** A zero-exposure receipt cannot contradict a positive or unresolved page
     * for the same client. Revision zero is an authoritative absent key, not
     * an unavailable read. Corrupt/unpaired inputs never establish absence. */
    fun noExposureAt(account:String,symbol:String,clientId:String,snapshot:FuturesStateSnapshot,orderId:String=""):Boolean = runCatching {
        check((snapshot.revision ?: -1)>=0 && (snapshot.revision==0L)==(snapshot.value==null))
        val records=decode(snapshot.value)
        check(records.values.none { it.scope.account!=account || it.scope.clientId==clientId || (orderId.isNotBlank() && it.scope.symbol==symbol && it.scope.orderId==orderId) })
        true
    }.getOrDefault(false)
    fun blocker(account:String):String? = blockerAt(account,store.readVersionedState(key))
    fun blockerAt(account:String,snapshot:FuturesStateSnapshot):String? {
        val records=decode(snapshot.value)
        if(records.values.any { it.scope.account!=account || duplicateOwners(records,it.scope).isNotEmpty() }) return "ENTRY_TRADE_ACCOUNT_OR_OWNER_CHANGED"
        return records.values.firstOrNull { it.reason.isNotEmpty() }?.reason
            ?: if(records.values.any { it.incremental!=null } || researchFenceActive()) "R96_EXACT_LEDGER_RESEARCH_NO_NEW_RISK" else null
    }
}
