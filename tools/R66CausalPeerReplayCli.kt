package com.williamsbot

import java.io.File
import java.math.BigDecimal

/** Host replay of recorded POST parameters only. Does not invoke NativeEngine. */
object R66CausalPeerReplayCli {
    @JvmStatic fun main(args:Array<String>) {
        require(args.size==1)
        val lines=File(args[0]).readLines().map{it.split('\t')}
        val header=lines.first();require(header[0]=="CASE")
        val cid=header[1];val epoch=header[2].toLong();val end=header[3].toLong()
        val rows=lines.filter{it[0]=="SYMBOL"};require(rows.size==15 && rows.map{it[1]}.toSet().size==15)
        val rules=rows.associate{r->r[1] to R65CausalExchangeLedger.Rules(r[2].toBigDecimal(),BigDecimal("0.001"),BigDecimal("0.001"),BigDecimal("1000000000"),BigDecimal("5"))}
        val ledger=R65CausalExchangeLedger(BigDecimal("10000"),BigDecimal("0.0004"),rules)
        for(r in rows)ledger.seedQuote(r[1],R65CausalExchangeLedger.Quote(r[3].toBigDecimal(),r[4].toBigDecimal(),epoch))
        val model=R65PendingExchange(ledger,rules.keys,epoch,end+1,true)
        val req=lines.single{it[0]=="ORDER"};val at=req[1].toLong();val s=req[2];val client=req[3]
        model.leverage(s,req[7].toInt(),at)
        val params=mapOf("symbol" to s,"clientAlgoId" to client,"side" to req[4],"triggerPrice" to req[5],"quantity" to req[6],"algoType" to "CONDITIONAL","type" to "STOP_MARKET","workingType" to "CONTRACT_PRICE")
        val ack=model.order("POST",params,at);check(ack.code==200){ack.toString()}
        println(listOf("ACK",cid,s,client,at,ack.body["algoId"],req[4],req[5],req[6]).joinToString("\t"))
        val grouped=lines.filter{it[0]=="BAR"}.groupBy{it[2].toLong()}
        require(grouped.size==287)
        var fills=0
        for((open,group) in grouped.toSortedMap()) {
            fun o(r:List<String>,i:Int)=R65CausalExchangeLedger.Ohlc(r[i].toBigDecimal(),r[i+1].toBigDecimal(),r[i+2].toBigDecimal(),r[i+3].toBigDecimal())
            val bars=group.map{r->R65CausalExchangeLedger.Bar(r[1],open,open+299999,o(r,3),o(r,7))}
            val now=open+300000
            val executed=model.advance(bars,now)
            check(model.advance(bars,now).isEmpty()) // duplicate observation must be idempotent
            for(f in executed) {
                fills++
                val parent=model.order("GET",mapOf("symbol" to s,"clientAlgoId" to client),now)
                check(parent.code==200 && parent.body["actualOrderId"]==f.orderId.toString())
                val child=model.standardOrder("GET",mapOf("symbol" to s,"orderId" to f.orderId.toString()),now)
                check(child.code==200 && child.body["status"]=="FILLED" && child.body["clientOrderId"]==client)
                check(model.trades(s,epoch,now,f.orderId.toString()).size==1)
                println(listOf("FILL",cid,f.symbol,f.clientId,f.timeMs,f.orderId,f.tradeId,f.side.name,f.qty.toPlainString(),f.price.toPlainString(),f.realized.toPlainString(),f.commission.toPlainString()).joinToString("\t"))
            }
            val a=model.account(now);val p=model.positions(now).singleOrNull()
            println(listOf("BOUNDARY",cid,now,group.size,a["totalWalletBalance"],a["totalUnrealizedProfit"],a["totalMarginBalance"],a["totalInitialMargin"],a["availableBalance"],p?.get("positionAmt") ?: "0",p?.get("entryPrice") ?: "0",p?.get("markPrice") ?: "0").joinToString("\t"))
        }
        val parent=model.order("GET",mapOf("symbol" to s,"clientAlgoId" to client),end)
        check(parent.code==200 && fills<=1)
        println(listOf("RESULT",cid,grouped.size,grouped.values.sumOf{it.size},fills,parent.body["algoStatus"],model.positions(end).size,model.account(end)["totalWalletBalance"],model.account(end)["totalMarginBalance"],model.income(epoch,end).size).joinToString("\t"))
    }
}
