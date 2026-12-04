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
internal class FuturesEntryFinancialLedger(private val store:FuturesCampaignStateStore) {
    data class Scope(val account:String,val symbol:String,val side:String,val clientId:String,val orderId:String,val quantity:String) {
        fun normalized():Scope {
            require(Regex("[a-f0-9]{64}").matches(account) && Regex("[A-Z0-9]{1,30}").matches(symbol) && side in setOf("BUY","SELL"))
            require(clientId.isNotBlank() && clientId.length<=128)
            return copy(orderId=FuturesEntryFinancial.id(orderId,true),quantity=FuturesEntryFinancial.money(quantity,positive=true))
        }
    }
    private data class Record(val scope:Scope,var reason:String,val trades:MutableList<Map<String,String>>,val evidence:MutableList<String>)
    private val key="futures_entry_financial_ledger_v1"
    fun snapshot():FuturesStateSnapshot=store.readVersionedState(key)
    private fun Scope.ownerKey() = "$symbol:$clientId"
    private fun DataOutputStream.string(s:String) { val b=s.toByteArray(Charsets.UTF_8);writeInt(b.size);write(b) }
    private fun DataInputStream.string():String { val n=readInt();require(n>=0 && n<=available());val b=ByteArray(n);readFully(b);return b.toString(Charsets.UTF_8) }
    private fun DataInputStream.count():Int = readInt().also { require(it>=0 && it<=available()/4) }
    private fun encode(records:Map<String,Record>):String {
        val bytes=ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeInt(1);out.writeInt(records.size)
            for (record in records.toSortedMap().values) {
                val s=record.scope
                listOf(s.account,s.symbol,s.side,s.clientId,s.orderId,s.quantity,record.reason).forEach { out.string(it) }
                out.writeInt(record.trades.size)
                for (row in record.trades.sortedBy { it.getValue("id").toLong() }) FuturesEntryFinancial.keys.forEach { out.string(row.getValue(it)) }
                out.writeInt(record.evidence.size);record.evidence.forEach { out.string(it) }
            }
        }
        return Base64.getEncoder().encodeToString(bytes.toByteArray())
    }
    private fun decode(raw:String?):MutableMap<String,Record> {
        if(raw==null) return linkedMapOf()
        val records=linkedMapOf<String,Record>()
        DataInputStream(ByteArrayInputStream(Base64.getDecoder().decode(raw))).use { input ->
            require(input.readInt()==1)
            repeat(input.count()) {
                val scope=Scope(input.string(),input.string(),input.string(),input.string(),input.string(),input.string()).normalized()
                val reason=input.string();val trades=mutableListOf<Map<String,String>>()
                repeat(input.count()) {
                    val row=FuturesEntryFinancial.keys.associateWith { input.string() }
                    require(FuturesEntryFinancial.canonical(row,scope.symbol,scope.side,scope.orderId)==row)
                    require(trades.none { it["id"]==row["id"] });trades.add(row)
                }
                val evidence=mutableListOf<String>();repeat(input.count()) { evidence.add(input.string()) }
                require(records.put(scope.ownerKey(),Record(scope,reason,trades,evidence))==null)
            }
            require(input.available()==0)
        }
        return records
    }
    private fun <T> update(action:(MutableMap<String,Record>)->T):T {
        repeat(16) {
            val old=store.readVersionedState(key);val records=decode(old.value);val result=action(records)
            val next=encode(records)
            if(next==old.value) return result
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
    fun proven(scope:Scope):Boolean {
        val exact=scope.normalized();val records=decode(store.readVersionedState(key).value)
        val record=records[exact.ownerKey()]?:return false
        if(record.scope!=exact || record.reason.isNotEmpty()) return false
        return FuturesEntryFinancial.evaluate(exact.symbol,exact.side,exact.orderId,exact.quantity,record.trades).reason.isEmpty()
    }
    fun blocker(account:String):String? {
        val records=decode(store.readVersionedState(key).value)
        if(records.values.any { it.scope.account!=account }) return "ENTRY_TRADE_ACCOUNT_OR_OWNER_CHANGED"
        return records.values.firstOrNull { it.reason.isNotEmpty() }?.reason
    }
}
