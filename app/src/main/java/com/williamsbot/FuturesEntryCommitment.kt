package com.williamsbot

import java.math.BigDecimal
import java.math.BigInteger
import java.util.Locale

/** Exact rational quote amount: pro-rata allocation need not terminate in base ten.
 * Research only. No exchange authority, no STOP change, no persistence migration. */
internal data class ExactQuote private constructor(val n: BigInteger, val d: BigInteger):Comparable<ExactQuote> {
    companion object {
        fun of(n:BigInteger,d:BigInteger):ExactQuote {
            require(d.signum()>0);val gcd=n.abs().gcd(d);return ExactQuote(n/gcd,d/gcd)
        }
        fun of(value:String):ExactQuote {
            val b=BigDecimal(value);val s=b.scale();return if(s>=0) of(b.unscaledValue(),BigInteger.TEN.pow(s))
                else of(b.unscaledValue()*BigInteger.TEN.pow(-s),BigInteger.ONE)
        }
        val ZERO=of("0")
    }
    operator fun plus(o:ExactQuote)=of(n*o.d+o.n*d,d*o.d)
    operator fun minus(o:ExactQuote)=of(n*o.d-o.n*d,d*o.d)
    operator fun times(o:ExactQuote)=of(n*o.n,d*o.d)
    operator fun div(o:ExactQuote):ExactQuote { require(o.n.signum()>0);return of(n*o.d,d*o.n) }
    override fun compareTo(other:ExactQuote)=(n*other.d).compareTo(other.n*d)
    override fun toString()=if(d==BigInteger.ONE) n.toString() else "$n/$d"
}
internal object FuturesEntryCommitment {
    private val z=ExactQuote.ZERO
    private val terminal=setOf("FILLED","CANCELED","EXPIRED","EXPIRED_IN_MATCH","REJECTED")
    private val priority=listOf("ENTRY_TRADE_ID_CONFLICT","ENTRY_TRADE_IDENTITY_UNPROVEN","ENTRY_TRADE_ROW_UNPROVEN",
        "ENTRY_TRADE_PAGE_MALFORMED","ENTRY_TRADE_QUANTITY_CONFLICT","ENTRY_FILL_STATUS_CONFLICT",
        "ENTRY_TRADE_PAGE_SATURATED","ENTRY_TRADE_PAGE_INCOMPLETE","ENTRY_TRADE_COMMISSION_ASSET_UNVALUED",
        "ENTRY_FILL_STOP_GEOMETRY_INVALID")
    data class CommitmentLot(val id:String,val quantity:ExactQuote,val commitment:ExactQuote)
    data class ExitAllocationComparison(val total:ExactQuote,val closed:ExactQuote,val remainingQty:ExactQuote,
        val minRelease:ExactQuote,val maxRelease:ExactQuote,val fifoRelease:ExactQuote,val lifoRelease:ExactQuote,
        val proportionalRelease:ExactQuote,val conservativeRelease:ExactQuote,val explicitRelease:ExactQuote?)
    // Research attribution bounds. Explicit IDs must come from an independently
    // validated closing receipt; this calculation is not release authority.
    fun exitAllocationComparison(lots:List<CommitmentLot>,closed:ExactQuote,explicit:Map<String,ExactQuote>?=null):ExitAllocationComparison {
        require(lots.map { it.id }.distinct().size==lots.size && lots.all { it.id.isNotBlank() && it.quantity>z && it.commitment>=z })
        val quantity=lots.fold(z){a,l->a+l.quantity};val total=lots.fold(z){a,l->a+l.commitment}
        require(quantity>z && closed>=z && closed<=quantity)
        fun release(seq:List<CommitmentLot>):ExactQuote {
            var left=closed;var result=z
            for(l in seq) {val take=minOf(left,l.quantity);result+=take*l.commitment/l.quantity;left-=take}
            check(left==z);return result
        }
        val ordered=lots.sortedBy { it.commitment/it.quantity }
        val explicitRelease=explicit?.let { amounts ->
            val byId=lots.associateBy { it.id }
            require(amounts.all { (id,q)->byId[id]?.let { q>=z && q<=it.quantity }==true } && amounts.values.fold(z,ExactQuote::plus)==closed)
            amounts.entries.fold(z){a,(id,q)->val l=byId.getValue(id);a+q*l.commitment/l.quantity}
        }
        return ExitAllocationComparison(total,closed,quantity-closed,release(ordered),release(ordered.reversed()),release(lots),release(lots.reversed()),total*closed/quantity,z,explicitRelease)
    }
    /** Complete, pre-ordered, single-owner chronology only. No release authority. */
    sealed interface AllocationEvent {
        val id:String
        val quantity:ExactQuote
        data class Entry(override val id:String,override val quantity:ExactQuote,val commitment:ExactQuote):AllocationEvent
        data class Exit(override val id:String,override val quantity:ExactQuote,val attributed:Map<String,ExactQuote>?):AllocationEvent
    }
    data class ChronologicalBounds(val total:ExactQuote,val remainingQty:ExactQuote,val minRelease:ExactQuote,val maxRelease:ExactQuote) {
        val minRemaining get()=total-maxRelease
        val maxRemaining get()=total-minRelease
    }
    fun chronologicalExitBounds(input:List<AllocationEvent>):ChronologicalBounds {
        val ordered=linkedMapOf<String,AllocationEvent>()
        val lots=linkedMapOf<String,AllocationEvent.Entry>()
        val reserved=mutableMapOf<String,ExactQuote>()
        var total=z;var quantity=z;var closed=z
        for(e in input) {
            require(e.id.isNotBlank() && e.quantity>z)
            if(e.id in ordered) {require(ordered[e.id]==e);continue}
            ordered[e.id]=e
            when(e) {
                is AllocationEvent.Entry -> {
                    require(e.commitment>=z);lots[e.id]=e;reserved[e.id]=z;total+=e.commitment;quantity+=e.quantity
                }
                is AllocationEvent.Exit -> {
                    closed+=e.quantity;require(closed<=quantity)
                    e.attributed?.let { amounts ->
                        require(amounts.values.all { it>=z } && amounts.values.fold(z,ExactQuote::plus)==e.quantity)
                        for((id,q) in amounts) {
                            val l=requireNotNull(lots[id]);val v=reserved.getValue(id)+q
                            require(v<=l.quantity);reserved[id]=v
                        }
                    }
                }
            }
        }
        fun unitCost(id:String):ExactQuote {val l=lots.getValue(id);return l.commitment/l.quantity}
        fun extreme(reverse:Boolean):ExactQuote {
            val free=linkedMapOf<String,ExactQuote>();val held=reserved.toMutableMap();var released=z
            for(e in ordered.values) when(e) {
                is AllocationEvent.Entry -> free[e.id]=e.quantity-held.getValue(e.id)
                is AllocationEvent.Exit -> {
                    val attributed=e.attributed
                    if(attributed!=null) for((id,q) in attributed) {held[id]=held.getValue(id)-q;released+=q*unitCost(id)}
                    else {
                        var left=e.quantity
                        val sorted=free.keys.sortedBy { unitCost(it) }
                        for(id in if(reverse) sorted.reversed() else sorted) {
                            val take=minOf(left,free.getValue(id));free[id]=free.getValue(id)-take;left-=take;released+=take*unitCost(id)
                            if(left==z) break
                        }
                        require(left==z)
                    }
                }
            }
            return released
        }
        return ChronologicalBounds(total,quantity-closed,extreme(false),extreme(true))
    }
    data class Projection(val qty:ExactQuote,val pending:ExactQuote,val filled:ExactQuote,val actual:ExactQuote,
        val commissions:Map<String,ExactQuote>,val realizedPnl:ExactQuote,val geometryInvalid:Boolean,val blocker:String?,val ids:List<String>,
        val observedQty:ExactQuote,val unpricedCommitment:ExactQuote,val lots:List<CommitmentLot>) { val total get()=pending+filled; val unpricedQty get()=maxOf(z,observedQty-qty) }
    fun project(symbol:String,side:String,orderId:String,plannedQty:String,budgetRaw:String,stopRaw:String,statusRaw:String,
        observedQty:String,rows:List<Map<String,String?>?>?,prior:List<Map<String,String>> = emptyList()):Projection {
        fun positive(raw:String)=ExactQuote.of(FuturesEntryFinancial.money(raw,positive=true))
        val q=positive(plannedQty);val budget=positive(budgetRaw);val stop=positive(stopRaw)
        val observed=ExactQuote.of(FuturesEntryFinancial.money(observedQty))
        val order=FuturesEntryFinancial.id(orderId,true)
        require(side in setOf("BUY","SELL") && Regex("[A-Z0-9]{1,30}").matches(symbol))
        val status=canonicalEntryFillStatus(statusRaw)
        val known=linkedMapOf<String,Map<String,String>>();val page=linkedMapOf<String,Map<String,String>>();val reasons=mutableSetOf<String>()
        for(r in prior) {
            val c=FuturesEntryFinancial.canonical(r,symbol,side,order);val id=c.getValue("id")
            if(known[id]!=null && known[id]!=c) reasons.add("ENTRY_TRADE_ID_CONFLICT") else known[id]=c
        }
        if(rows==null) reasons.add("ENTRY_TRADE_PAGE_MALFORMED")
        if((rows?.size?:0)>=1000) reasons.add("ENTRY_TRADE_PAGE_SATURATED")
        for(r in rows.orEmpty()) {
            // Reuse original financial row validator and its ownership/row reason.
            if(r==null) {reasons.add("ENTRY_TRADE_ROW_UNPROVEN");continue}
            val validated=FuturesEntryFinancial.evaluate(symbol,side,order,"1",listOf(r))
            val c=validated.rows.singleOrNull()
            if(c==null) {reasons.add(validated.reason.ifEmpty {"ENTRY_TRADE_ROW_UNPROVEN"});continue}
            val id=c.getValue("id")
            if((known[id]!=null && known[id]!=c)||(page[id]!=null && page[id]!=c)) {
                reasons.add("ENTRY_TRADE_ID_CONFLICT");continue
            }
            page[id]=c
        }
        if(known.keys.any { it !in page }) reasons.add("ENTRY_TRADE_PAGE_INCOMPLETE")
        known.putAll(page)
        var qty=z;var actual=z;var filled=z;var pnl=z;var invalid=false
        val fees=sortedMapOf<String,ExactQuote>();val lots=mutableListOf<CommitmentLot>()
        for(r in known.values.sortedWith(compareBy({it.getValue("time").toLong()},{it.getValue("id").toLong()}))) {
            val size=ExactQuote.of(r.getValue("qty"));val price=ExactQuote.of(r.getValue("price"))
            val allocation=budget*minOf(size,maxOf(z,q-qty))/q
            val distance=if(side=="BUY") price-stop else stop-price
            invalid=invalid || distance<=z
            val estimate=size*(maxOf(z,distance)+price*ExactQuote.of("0.0035"))
            val commitment=maxOf(allocation,estimate);lots.add(CommitmentLot(r.getValue("id"),size,commitment))
            actual+=estimate;filled+=commitment;qty+=size
            pnl+=ExactQuote.of(r.getValue("realizedPnl"));val asset=r.getValue("commissionAsset")
            fees[asset]=(fees[asset]?:z)+ExactQuote.of(r.getValue("commission"))
        }
        if(qty>observed || qty>q || observed>q) reasons.add("ENTRY_TRADE_QUANTITY_CONFLICT")
        if(qty<observed) reasons.add("ENTRY_TRADE_PAGE_INCOMPLETE")
        if(status !in terminal+setOf("NEW","PARTIALLY_FILLED") || (status=="NEW" && observed!=z) ||
            (status=="FILLED" && observed!=q) || (status=="PARTIALLY_FILLED" && !(observed>z && observed<q)) ||
            (status=="REJECTED" && observed!=z)) reasons.add("ENTRY_FILL_STATUS_CONFLICT")
        val unpricedQty=maxOf(z,observed-qty)
        val unpriced=budget*minOf(unpricedQty,maxOf(z,q-qty))/q
        filled+=unpriced
        val pending=if(status in terminal && reasons.isEmpty()) z else budget*maxOf(z,q-maxOf(qty,observed))/q
        if(fees.keys.any { it!="USDT" }) reasons.add("ENTRY_TRADE_COMMISSION_ASSET_UNVALUED")
        if(invalid) reasons.add("ENTRY_FILL_STOP_GEOMETRY_INVALID")
        return Projection(qty,pending,filled,actual,fees,pnl,invalid,priority.firstOrNull { it in reasons },known.keys.sortedBy { it.toLong() },observed,unpriced,lots)
    }
    fun admission(money:List<ExactQuote>,equity:ExactQuote):String? {
        if(equity<=z) return "QUOTE_RISK_LEDGER_EQUITY_UNKNOWN"
        if(money.isEmpty() || money.any {it<=z}) return "QUOTE_RISK_LEDGER_RESERVATION_UNKNOWN"
        if(money.any {it>equity*ExactQuote.of("0.0025")}) return "QUOTE_RISK_LEDGER_ENTRY_CAP"
        if(money.fold(z,ExactQuote::plus)>equity*ExactQuote.of("0.006")) return "QUOTE_RISK_LEDGER_PORTFOLIO_CAP"
        return null
    }
    fun breach(before:ExactQuote,equityBefore:ExactQuote,after:ExactQuote,equityAfter:ExactQuote,event:String):String {
        val cap=ExactQuote.of("0.006")
        if(minOf(equityBefore,equityAfter)<=z) return "DATA_RECONCILIATION_BREACH"
        if(after<=equityAfter*cap) return "CLEAR"
        if(event=="ADMISSION") return "ADMISSION_BREACH"
        if(after>before && equityAfter<equityBefore) return "MIXED_BREACH"
        if(after>before && event=="FILL") return "EXECUTION_INDUCED_BREACH"
        if(equityAfter<equityBefore && after<=before) return "EQUITY_INDUCED_BREACH"
        return if(before>equityBefore*cap) "BREACH_PERSISTS" else "ACCOUNTING_ERROR"
    }
}
