package com.williamsbot

import java.math.BigDecimal

/** Test-only REST projection of the existing causal ledger. The original
 * single-interval pending probe remains the default. Explicit lifecycle mode
 * advances a complete portfolio at closed-M5 boundaries, exposes ledger-derived
 * positions/child orders/trades/income, and permits protective STOP_MARKET and
 * reduce-only MARKET operations. Optional original funding inputs create modeled
 * payments. No partial fills or exchange liquidity are modeled. The caller must
 * enforce loopback and HMAC before REST calls.
 * This class is not a production transport or evidence of actual Binance fills. */
internal class R65PendingExchange(
    private val ledger: R65CausalExchangeLedger,
    private val symbols: Set<String>,
    private val startMs: Long,
    private val endExclusiveMs: Long,
    private val causalLifecycle: Boolean = false
) {
    data class Result(val code:Int, val body:Map<String,Any>)
    init { require(symbols.isNotEmpty() && startMs < endExclusiveMs) }
    private var observedBoundary=startMs
    private fun nextBoundary()=(observedBoundary/300_000L+1)*300_000L
    @Synchronized fun checkTime(now:Long) {
        check(now in startMs until endExclusiveMs) { "R65_OBSERVATION_INTERVAL_EXHAUSTED" }
        if(causalLifecycle)check(now>=observedBoundary && now<nextBoundary()) { "R66_MARKET_BOUNDARY_NOT_OBSERVED" }
    }
    private fun reject(code:Int,reason:String)=Result(400,mapOf("code" to code,"msg" to reason))
    private fun snapshot(a:R65CausalExchangeLedger.Algo):Map<String,Any> {
        val r=a.request
        check(causalLifecycle || (a.childId==null && a.status!=R65CausalExchangeLedger.Status.FINISHED)) { "Unexpected fill in pending-only probe" }
        val fill=a.childId?.let { id -> ledger.fills().single { it.orderId==id } }
        return linkedMapOf("algoId" to a.id,"clientAlgoId" to r.clientId,"algoType" to "CONDITIONAL",
            "orderType" to "STOP_MARKET","symbol" to r.symbol,"side" to r.side.name,"positionSide" to "BOTH",
            "timeInForce" to "GTC","quantity" to (r.qty?.toPlainString() ?: "0"),"algoStatus" to a.status.name,
            "triggerPrice" to r.trigger.toPlainString(),"price" to "0","workingType" to r.basis.name,
            "closePosition" to r.closePosition,"reduceOnly" to r.reduceOnly,"priceProtect" to false,"actualOrderId" to (a.childId?.toString() ?: ""),
            "executedQty" to (fill?.qty?.toPlainString() ?: "0"),"createTime" to a.acceptedMs,"triggerTime" to (fill?.timeMs ?: 0L))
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
                p["workingType"] !in (if(causalLifecycle)setOf("CONTRACT_PRICE","MARK_PRICE") else setOf("CONTRACT_PRICE")) || p["positionSide"] !in setOf(null,"BOTH") ||
                p["timeInForce"] !in setOf(null,"GTC") ||
                p["priceProtect"] !in setOf(null,"false") ||
                listOf("closePosition","reduceOnly").any { p[it] !in (if(causalLifecycle)setOf(null,"false","true") else setOf(null,"false")) })
                return reject(-1102,"unsupported conditional contract")
            val id=p["clientAlgoId"] ?: return reject(-1102,"clientAlgoId required")
            if(ledger.algo(id)!=null) return reject(-2010,"duplicate client identity")
            val side=when(p["side"]) {
                "BUY" -> R65CausalExchangeLedger.Side.BUY
                "SELL" -> R65CausalExchangeLedger.Side.SELL
                else -> return reject(-1102,"invalid side")
            }
            val trigger=p["triggerPrice"]?.toBigDecimalOrNull() ?: return reject(-1102,"invalid trigger")
            val close=p["closePosition"]=="true";val reduce=p["reduceOnly"]=="true"
            if(close && (reduce || p.containsKey("quantity"))) return reject(-1102,"closePosition excludes quantity/reduceOnly")
            val qty=if(close)null else p["quantity"]?.toBigDecimalOrNull() ?: return reject(-1102,"invalid quantity")
            if(trigger>BigDecimal("1000000")) return reject(-1111,"price exceeds modeled filter")
            if(close && ledger.algos().any{it.request.symbol==symbol && it.request.closePosition && it.status==R65CausalExchangeLedger.Status.NEW})
                return reject(-4130,"existing close-all protective order")
            val r=R65CausalExchangeLedger.Request(id,symbol,side,R65CausalExchangeLedger.Basis.valueOf(p.getValue("workingType")),trigger,qty,close,reduce)
            val a=try { ledger.submit(r,now) } catch(e:IllegalArgumentException) {
                return reject(-2010,"modeled order validation rejected")
            } catch(e:IllegalStateException) {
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
    /** These projections are enabled only by the explicit lifecycle test mode.
     * All derive from the same ledger, never a parallel account/position store. */
    @Synchronized fun advance(bars:List<R65CausalExchangeLedger.Bar>,now:Long):List<R65CausalExchangeLedger.Fill> {
        check(causalLifecycle && now in startMs until endExclusiveMs)
        check(now==nextBoundary() || (now==observedBoundary && now!=startMs)) { "R66_NONCONTIGUOUS_MARKET_BOUNDARY" }
        val fills=ledger.observeBatch(bars,now)
        observedBoundary=now
        return fills
    }
    @Synchronized fun positions(now:Long):List<Map<String,Any>> {
        checkTime(now)
        return positionRows()
    }
    private fun positionRows():List<Map<String,Any>> {
        return symbols.sorted().mapNotNull { s -> ledger.position(s)?.let { p ->
            val q=checkNotNull(ledger.quote(s));val notional=p.amount.abs()*q.mark
            val margin=notional.divide(BigDecimal(ledger.leverage(s)),18,java.math.RoundingMode.CEILING)
            val unrealized=(q.mark-p.average)*p.amount
            linkedMapOf<String,Any>("symbol" to s,"positionSide" to "BOTH","positionAmt" to p.amount.toPlainString(),
                "entryPrice" to p.average.toPlainString(),"markPrice" to q.mark.toPlainString(),
                "unRealizedProfit" to unrealized.toPlainString(),"unrealizedProfit" to unrealized.toPlainString(),
                "notional" to (p.amount*q.mark).toPlainString(),"initialMargin" to margin.toPlainString(),
                "positionInitialMargin" to margin.toPlainString(),"maintMargin" to (notional*BigDecimal("0.005")).toPlainString(),
                "updateTime" to q.observedMs)
        } }
    }
    @Synchronized fun account(now:Long):Map<String,Any> {
        checkTime(now);val a=ledger.account()
        check(causalLifecycle || (a.unrealized.signum()==0 && ledger.fills().isEmpty()))
        val wallet=a.wallet.toPlainString();val equity=a.equity.toPlainString();val margin=a.margin.toPlainString();val available=a.available.toPlainString()
        val pos=positions(now);val maint=pos.fold(BigDecimal.ZERO){acc,r->acc+BigDecimal(r.getValue("maintMargin").toString())}.toPlainString()
        val unrealized=a.unrealized.toPlainString();val pm=a.positionMargin.toPlainString();val om=a.orderMargin.toPlainString()
        return linkedMapOf("canTrade" to true,"totalWalletBalance" to wallet,"totalMarginBalance" to equity,
            "totalUnrealizedProfit" to unrealized,"availableBalance" to available,"totalInitialMargin" to margin,
            "totalPositionInitialMargin" to pm,"totalOpenOrderInitialMargin" to om,"totalMaintMargin" to maint,
            "assets" to listOf(linkedMapOf("asset" to "USDT","walletBalance" to wallet,"unrealizedProfit" to unrealized,
                "marginBalance" to equity,"availableBalance" to available,"initialMargin" to margin,
                "positionInitialMargin" to pm,"openOrderInitialMargin" to om,"maintMargin" to maint)),"positions" to pos)
    }
    private fun fillOrder(f:R65CausalExchangeLedger.Fill):Map<String,Any> = linkedMapOf(
        "symbol" to f.symbol,"orderId" to f.orderId,"clientOrderId" to f.clientId,"side" to f.side.name,
        "positionSide" to "BOTH","type" to "MARKET","status" to "FILLED","origQty" to f.qty.toPlainString(),
        "executedQty" to f.qty.toPlainString(),"avgPrice" to f.price.toPlainString(),"price" to "0",
        "reduceOnly" to f.reduceOnly,"time" to f.timeMs,"updateTime" to f.timeMs)
    @Synchronized fun standardOrder(method:String,params:Map<String,String>,now:Long):Result {
        check(causalLifecycle);checkTime(now)
        val p=params.filterKeys{it !in setOf("signature","timestamp","recvWindow")}
        val s=p["symbol"] ?: return reject(-1102,"symbol required")
        if(s !in symbols)return reject(-1121,"symbol not modeled")
        if(method=="GET") {
            if(p.keys.any{it !in setOf("symbol","orderId","origClientOrderId")} || (p.containsKey("orderId")==p.containsKey("origClientOrderId")))return reject(-1102,"exactly one order identity required")
            val f=ledger.fills().singleOrNull{it.symbol==s && (it.orderId.toString()==p["orderId"] || it.clientId==p["origClientOrderId"])} ?: return reject(-2013,"Order does not exist.")
            return Result(200,fillOrder(f))
        }
        if(method!="POST" || p.keys.any{it !in setOf("symbol","side","type","quantity","newClientOrderId","newOrderRespType","reduceOnly","positionSide")} ||
            p["type"]!="MARKET" || p["reduceOnly"]!="true" || p["positionSide"] !in setOf(null,"BOTH") || p["newOrderRespType"] !in setOf(null,"RESULT"))
            return reject(-1102,"only reduce-only MARKET modeled")
        val side=R65CausalExchangeLedger.Side.entries.singleOrNull{it.name==p["side"]} ?: return reject(-1102,"invalid side")
        val qty=p["quantity"]?.toBigDecimalOrNull() ?: return reject(-1102,"invalid quantity")
        val id=p["newClientOrderId"] ?: return reject(-1102,"client id required")
        val f=try{ledger.reduceMarket(s,side,qty,id,now)}catch(e:IllegalArgumentException){return reject(-2010,"modeled reduction rejected")}
        return Result(200,fillOrder(f))
    }
    @Synchronized fun trades(symbol:String, start:Long,end:Long,orderId:String?=null):List<Map<String,Any>> {
        require(causalLifecycle && symbol in symbols && start<=end)
        return ledger.fills().filter{it.symbol==symbol && it.timeMs in start..end && (orderId==null || it.orderId.toString()==orderId)}.map{f ->
            linkedMapOf("symbol" to f.symbol,"id" to f.tradeId,"orderId" to f.orderId,"side" to f.side.name,
                "positionSide" to "BOTH","price" to f.price.toPlainString(),"qty" to f.qty.toPlainString(),
                "quoteQty" to (f.qty*f.price).toPlainString(),"realizedPnl" to f.realized.toPlainString(),
                "commission" to f.commission.toPlainString(),"commissionAsset" to "USDT","time" to f.timeMs,"maker" to false,"buyer" to (f.side.name=="BUY"))
        }
    }
    @Synchronized fun income(start:Long,end:Long):List<Map<String,Any>> {
        require(causalLifecycle && start<=end)
        val trades=ledger.fills().filter{it.timeMs in start..end}.flatMap{f ->
            listOf("COMMISSION" to f.commission.negate(),"REALIZED_PNL" to f.realized).filter{it.second.signum()!=0}.map{(kind,value)->
                linkedMapOf("symbol" to f.symbol,"incomeType" to kind,"income" to value.toPlainString(),"asset" to "USDT",
                    "time" to f.timeMs,"tranId" to f.tradeId*2+(if(kind=="COMMISSION")0 else 1),"tradeId" to f.tradeId.toString())
            }
        }
        val funding=ledger.fundingPayments().filter{it.input.timeMs in start..end}.map{p ->
            linkedMapOf<String,Any>("symbol" to p.input.symbol,"incomeType" to "FUNDING_FEE",
                "income" to p.amount.toPlainString(),"asset" to "USDT","time" to p.input.timeMs,
                "tranId" to p.id,"tradeId" to "")
        }
        return (trades+funding).sortedWith(compareBy({it.getValue("time").toString().toLong()},
            {it.getValue("tranId").toString().toLong()}))
    }
    data class PrivateBatch(val lastSequence:Long,val frames:List<Map<String,Any>>)
    /** Settlement precedes matching of a bar closing at the same instant.
     * The boundary allowance is internal to settlement/capture; ordinary REST
     * still fails if a market boundary has not been observed.
     */
    @Synchronized fun settleFunding(inputs:List<R65CausalExchangeLedger.Funding>,now:Long,sequence:Long):PrivateBatch {
        check(causalLifecycle && now in startMs until endExclusiveMs && now>=observedBoundary && now<=nextBoundary())
        require(sequence==(ledger.events().lastOrNull()?.seq ?: 0L))
        return ledger.transaction { ledger.settleFunding(inputs,now);privateFrames(sequence,now) }
    }
    @Synchronized fun advanceWithFunding(bars:List<R65CausalExchangeLedger.Bar>,
        inputs:List<R65CausalExchangeLedger.Funding>,now:Long,sequence:Long):PrivateBatch {
        check(causalLifecycle && now in startMs until endExclusiveMs && now==nextBoundary())
        require(sequence==(ledger.events().lastOrNull()?.seq ?: 0L))
        val result=ledger.transaction {
            ledger.settleFunding(inputs,now)
            val settlement=privateFrames(sequence,now)
            ledger.observeBatch(bars,now)
            val market=privateFrames(settlement.lastSequence,now)
            PrivateBatch(market.lastSequence,settlement.frames+market.frames)
        }
        observedBoundary=now
        return result
    }
    /** Materialize private messages immediately following one atomic mutation or
     * complete market boundary. REST and private messages use the same ledger.
     * Account snapshot after a multi-symbol boundary is emitted once, not as
     * falsely reconstructed individual intermediate wallet balances.
     */
    @Synchronized fun privateFramesAfter(sequence:Long,now:Long):PrivateBatch {
        require(causalLifecycle && sequence>=0);checkTime(now)
        return privateFrames(sequence,now)
    }
    private fun privateFrames(sequence:Long,now:Long):PrivateBatch {
        val journal=ledger.events();require(sequence<=(journal.lastOrNull()?.seq ?: 0L))
        val events=journal.filter{it.seq>sequence}
        require(events.all{it.timeMs==now}) { "R67_PRIVATE_CAPTURE_NOT_AT_TRANSACTION_BOUNDARY" }
        val frames=mutableListOf<Map<String,Any>>()
        val fills=ledger.fills()
        fun frame(type:String,eventTime:Long,key:String,payload:Map<String,Any>)=
            linkedMapOf<String,Any>("e" to type,"E" to eventTime,"T" to eventTime,key to payload)
        for(e in events) {
            when(e.type) {
                "ALGO_NEW","ALGO_CANCELED","ALGO_FINISHED" -> {
                    val a=checkNotNull(ledger.algo(e.clientId));val r=a.request
                    val status=e.type.removePrefix("ALGO_")
                    frames.add(frame("ALGO_UPDATE",e.timeMs,"o",linkedMapOf(
                        "caid" to r.clientId,"aid" to a.id,"s" to r.symbol,"S" to r.side.name,
                        "o" to "STOP_MARKET","X" to status,"ps" to "BOTH","f" to "GTC",
                        "q" to (r.qty?.toPlainString() ?: "0"),"tp" to r.trigger.toPlainString(),
                        "wt" to r.basis.name,"cp" to r.closePosition,"R" to r.reduceOnly,
                        "pP" to false,"ai" to (if(status=="FINISHED") checkNotNull(a.childId).toString() else ""))))
                }
                "FILL" -> {
                    val f=fills.single{it.orderId==e.orderId && it.clientId==e.clientId && it.symbol==e.symbol}
                    val qty=f.qty.toPlainString();val price=f.price.toPlainString()
                    frames.add(frame("ORDER_TRADE_UPDATE",e.timeMs,"o",linkedMapOf(
                        "s" to f.symbol,"c" to f.clientId,"S" to f.side.name,"o" to "MARKET","f" to "GTC",
                        "q" to qty,"p" to "0","ap" to price,"x" to "TRADE","X" to "FILLED",
                        "i" to f.orderId,"l" to qty,"z" to qty,"L" to price,"N" to "USDT",
                        "n" to f.commission.toPlainString(),"T" to f.timeMs,"t" to f.tradeId,"m" to false,
                        "R" to f.reduceOnly,"ps" to "BOTH","rp" to f.realized.toPlainString())))
                }
                "FUNDING_FEE" -> Unit // one account update for the atomic settlement below
                else -> error("R67_UNMAPPED_PEER_EVENT ${e.type}")
            }
        }
        val affected=events.filter{it.type in setOf("FILL","FUNDING_FEE")}.map{it.symbol}.distinct().sorted()
        if(affected.isNotEmpty()) {
            val positions=positionRows().associateBy{it.getValue("symbol").toString()}
            val balance=ledger.account().wallet.toPlainString()
            val positionUpdates=affected.map{s->
                val p=positions[s]
                linkedMapOf<String,Any>("s" to s,"pa" to (p?.get("positionAmt") ?: "0"),
                    "ep" to (p?.get("entryPrice") ?: "0"),"up" to (p?.get("unrealizedProfit") ?: "0"),
                    "ps" to "BOTH","mt" to "isolated")
            }
            val reason=if(events.any{it.type=="FUNDING_FEE"})"FUNDING_FEE" else "ORDER"
            val settlementIds=events.filter{it.type=="FUNDING_FEE"}.map{it.clientId}.toSet()
            val balanceChange=ledger.fundingPayments().filter{"funding:${it.id}" in settlementIds}
                .sumOf{it.amount}.toPlainString()
            frames.add(frame("ACCOUNT_UPDATE",now,"a",linkedMapOf("m" to reason,
                "B" to listOf(linkedMapOf("a" to "USDT","wb" to balance,"bc" to balanceChange)),"P" to positionUpdates)))
        }
        return PrivateBatch(events.lastOrNull()?.seq ?: sequence,frames)
    }
    @Synchronized fun leverage(symbol:String,value:Int,now:Long) { checkTime(now);ledger.setLeverage(symbol,value) }
    @Synchronized fun all():List<Map<String,Any>> =ledger.algos().map(::snapshot)
    @Synchronized fun events()=ledger.events()
    @Synchronized fun isFlatAndNoOrders():Boolean = symbols.all { ledger.position(it)==null } &&
        ledger.algos().all { it.status==R65CausalExchangeLedger.Status.CANCELED || (causalLifecycle && it.status==R65CausalExchangeLedger.Status.FINISHED) } &&
        (causalLifecycle || ledger.fills().isEmpty()) && ledger.account().margin.signum()==0
}
