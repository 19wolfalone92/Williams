package com.williamsbot

import java.math.BigDecimal

/** Test-only REST projection of the existing causal ledger, scoped to a single
 * already-observed market interval. It accepts autonomous STOP_MARKET parents,
 * never fills one without a subsequent causal observation, and requires exact
 * identity for query/cancel. The caller must enforce loopback and HMAC first.
 * Account data, filters and fee assumptions are modeled, not Binance evidence. */
internal class R65PendingExchange(
    private val ledger: R65CausalExchangeLedger,
    private val symbols: Set<String>,
    private val startMs: Long,
    private val endExclusiveMs: Long
) {
    data class Result(val code:Int, val body:Map<String,Any>)
    init { require(symbols.isNotEmpty() && startMs < endExclusiveMs) }
    fun checkTime(now:Long) { check(now in startMs until endExclusiveMs) { "R65_OBSERVATION_INTERVAL_EXHAUSTED" } }
    private fun reject(code:Int,reason:String)=Result(400,mapOf("code" to code,"msg" to reason))
    private fun snapshot(a:R65CausalExchangeLedger.Algo):Map<String,Any> {
        val r=a.request
        check(a.childId==null && a.status!=R65CausalExchangeLedger.Status.FINISHED) { "Unexpected fill in pending-only probe" }
        return linkedMapOf("algoId" to a.id,"clientAlgoId" to r.clientId,"algoType" to "CONDITIONAL",
            "orderType" to "STOP_MARKET","symbol" to r.symbol,"side" to r.side.name,"positionSide" to "BOTH",
            "timeInForce" to "GTC","quantity" to checkNotNull(r.qty).toPlainString(),"algoStatus" to a.status.name,
            "triggerPrice" to r.trigger.toPlainString(),"price" to "0","workingType" to r.basis.name,
            "closePosition" to false,"reduceOnly" to false,"priceProtect" to false,"actualOrderId" to "",
            "executedQty" to "0","createTime" to a.acceptedMs,"triggerTime" to 0)
    }
    @Synchronized fun order(method:String, params:Map<String,String>, now:Long):Result {
        checkTime(now)
        // Signature/timestamp have already been independently verified by the transport.
        val p=params.filterKeys { it !in setOf("signature","timestamp","recvWindow") }
        val symbol=p["symbol"] ?: return reject(-1102,"symbol required")
        if(symbol !in symbols) return reject(-1121,"symbol not modeled")
        if(method=="POST") {
            val allowed=setOf("symbol","side","algoType","type","quantity","triggerPrice","workingType","clientAlgoId",
                "positionSide","closePosition","reduceOnly","priceProtect","timeInForce")
            if(p.keys.any { it !in allowed } || p["algoType"]!="CONDITIONAL" || p["type"]!="STOP_MARKET" ||
                p["workingType"]!="CONTRACT_PRICE" || p["positionSide"] !in setOf(null,"BOTH") ||
                p["timeInForce"] !in setOf(null,"GTC") ||
                listOf("closePosition","reduceOnly","priceProtect").any { p[it] !in setOf(null,"false") })
                return reject(-1102,"unsupported pending-only contract")
            val id=p["clientAlgoId"] ?: return reject(-1102,"clientAlgoId required")
            if(ledger.algo(id)!=null) return reject(-2010,"duplicate client identity")
            val side=when(p["side"]) {
                "BUY" -> R65CausalExchangeLedger.Side.BUY
                "SELL" -> R65CausalExchangeLedger.Side.SELL
                else -> return reject(-1102,"invalid side")
            }
            val trigger=p["triggerPrice"]?.toBigDecimalOrNull() ?: return reject(-1102,"invalid trigger")
            val qty=p["quantity"]?.toBigDecimalOrNull() ?: return reject(-1102,"invalid quantity")
            if(trigger>BigDecimal("1000000")) return reject(-1111,"price exceeds modeled filter")
            val r=R65CausalExchangeLedger.Request(id,symbol,side,R65CausalExchangeLedger.Basis.CONTRACT_PRICE,trigger,qty)
            val a=try { ledger.submit(r,now) } catch(e:IllegalArgumentException) {
                return reject(-2010,"modeled order validation rejected")
            }
            return Result(200,snapshot(a))
        }
        if(method !in setOf("GET","DELETE") || p.keys.any { it !in setOf("symbol","clientAlgoId","algoId") } ||
            (p.containsKey("clientAlgoId")==p.containsKey("algoId"))) return reject(-1102,"exactly one order identity required")
        val a=if(p.containsKey("clientAlgoId")) ledger.algo(p.getValue("clientAlgoId")) else
            ledger.algos().singleOrNull { it.id.toString()==p["algoId"] }
        if(a==null || a.request.symbol!=symbol) return reject(-2013,"Order does not exist.")
        return Result(200,snapshot(if(method=="DELETE") ledger.cancel(a.request.clientId,now) else a))
    }
    @Synchronized fun open(symbol:String?,now:Long):List<Map<String,Any>> {
        checkTime(now);require(symbol==null||symbol in symbols)
        return ledger.algos().filter { it.status==R65CausalExchangeLedger.Status.NEW && (symbol==null||it.request.symbol==symbol) }.map(::snapshot)
    }
    @Synchronized fun account(now:Long):Map<String,Any> {
        checkTime(now); val a=ledger.account();check(a.unrealized.signum()==0 && ledger.fills().isEmpty())
        val wallet=a.wallet.toPlainString(); val equity=a.equity.toPlainString();val margin=a.margin.toPlainString();val available=a.available.toPlainString()
        // No position exists in this probe: all reserved margin belongs to open orders.
        return linkedMapOf("canTrade" to true,"totalWalletBalance" to wallet,"totalMarginBalance" to equity,
            "totalUnrealizedProfit" to "0","availableBalance" to available,"totalInitialMargin" to margin,
            "totalPositionInitialMargin" to "0","totalOpenOrderInitialMargin" to margin,"totalMaintMargin" to "0",
            "assets" to listOf(linkedMapOf("asset" to "USDT","walletBalance" to wallet,"unrealizedProfit" to "0",
                "marginBalance" to equity,"availableBalance" to available,"initialMargin" to margin,
                "positionInitialMargin" to "0","openOrderInitialMargin" to margin,"maintMargin" to "0")),
            "positions" to emptyList<Map<String,Any>>())
    }
    @Synchronized fun leverage(symbol:String,value:Int,now:Long) { checkTime(now);ledger.setLeverage(symbol,value) }
    @Synchronized fun all():List<Map<String,Any>> =ledger.algos().map(::snapshot)
    @Synchronized fun events()=ledger.events()
    @Synchronized fun isFlatAndNoOrders():Boolean = symbols.all { ledger.position(it)==null } &&
        ledger.algos().all { it.status==R65CausalExchangeLedger.Status.CANCELED } &&
        ledger.fills().isEmpty() && ledger.account().margin.signum()==0
}
