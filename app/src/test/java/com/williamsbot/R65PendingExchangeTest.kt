package com.williamsbot

import java.math.BigDecimal
import org.junit.Test

class R65PendingExchangeTest {
    private fun d(s:String)=BigDecimal(s)
    private val t=1_732_665_930_000L
    private fun model():R65PendingExchange {
        val rules=R65CausalExchangeLedger.Rules(d("0.01"),d("0.001"),d("0.001"),d("1000000000"),d("5"))
        val m=R65CausalExchangeLedger(d("10000"),d("0.0004"),mapOf("A" to rules,"B" to rules))
        for(s in listOf("A","B")) m.seedQuote(s,R65CausalExchangeLedger.Quote(d("100"),d("100"),t))
        return R65PendingExchange(m,setOf("A","B"),t,t+270000)
    }
    private fun request(s:String,id:String,side:String="BUY")=mapOf("symbol" to s,"clientAlgoId" to id,
        "algoType" to "CONDITIONAL","type" to "STOP_MARKET","workingType" to "CONTRACT_PRICE","side" to side,
        "quantity" to "2","triggerPrice" to if(side=="BUY")"101" else "99")
    @Test fun exactIdentityCancellationAndMargin() {
        val m=model();m.leverage("A",2,t);m.leverage("B",4,t)
        val a=m.order("POST",request("A","long"),t);val b=m.order("POST",request("B","short","SELL"),t)
        check(a.code==200 && b.code==200 && a.body["algoId"]!=b.body["algoId"])
        check(m.open(null,t).size==2 && m.open("A",t).single()==a.body)
        check(d(m.account(t)["totalOpenOrderInitialMargin"].toString()).compareTo(d("150.5"))==0)
        check(d(m.account(t)["availableBalance"].toString()).compareTo(d("9849.5"))==0)
        check(m.order("GET",mapOf("symbol" to "B","clientAlgoId" to "long"),t).code==400)
        check(m.order("DELETE",mapOf("symbol" to "B","algoId" to a.body["algoId"].toString()),t).code==400)
        for((s,id) in listOf("A" to "long","B" to "short")) {
            val q=mapOf("symbol" to s,"clientAlgoId" to id)
            check(m.order("GET",q,t+1).body["algoStatus"]=="NEW")
            val c=m.order("DELETE",q,t+2);check(c.code==200 && c.body["algoStatus"]=="CANCELED")
            check(c.body["actualOrderId"]=="" && c.body["executedQty"]=="0")
            check(m.order("GET",q,t+3)==c && m.order("DELETE",q,t+4)==c)
        }
        check(m.open(null,t+4).isEmpty() && m.isFlatAndNoOrders())
        check(m.events().map{it.type}==listOf("ALGO_NEW","ALGO_NEW","ALGO_CANCELED","ALGO_CANCELED"))
        check(d(m.account(t+4)["availableBalance"].toString()).compareTo(d("10000"))==0)
    }
    @Test fun rejectsMalformedUnsupportedAndDuplicateWithoutMutation() {
        val m=model();val r=request("A","long")
        for(bad in listOf(r+("type" to "MARKET"),r+("reduceOnly" to "true"),r+("positionSide" to "LONG"),
            r+("workingType" to "MARK_PRICE"),r+("priceProtect" to "TRUE"),r+("quantity" to "0.0001"),
            r+("triggerPrice" to "100.001"),r+("triggerPrice" to "99"),r+("triggerPrice" to "1000001"),r+("symbol" to "C"),r+("unexpected" to "1")))
            check(m.order("POST",bad,t).code==400)
        check(m.all().isEmpty() && m.events().isEmpty())
        check(m.order("POST",r,t).code==200)
        check(m.order("POST",r,t).code==400)
        check(m.order("GET",mapOf("symbol" to "A","clientAlgoId" to "long","algoId" to "1"),t).code==400)
        check(m.order("DELETE",mapOf("symbol" to "A"),t).code==400)
        check(m.events().size==1)
    }
    @Test fun doesNotSilentlyIgnoreNextMarketInterval() {
        val m=model();val r=request("A","long")
        check(m.order("POST",r,t).code==200)
        check(runCatching { m.open(null,t+270000) }.isFailure)
        check(runCatching { m.order("DELETE",mapOf("symbol" to "A","clientAlgoId" to "long"),t+270000) }.isFailure)
        check(m.all().single()["algoStatus"]=="NEW")
    }
    @Test fun concurrentPostsDoNotDuplicateIdentity() {
        val m=model();val r=request("A","long")
        val start=java.util.concurrent.CountDownLatch(1);val success=java.util.concurrent.atomic.AtomicInteger()
        val workers=List(16){Thread{start.await();if(m.order("POST",r,t).code==200)success.incrementAndGet()}.apply{start()}}
        start.countDown();workers.forEach { it.join(2000);check(!it.isAlive) }
        check(success.get()==1 && m.all().size==1 && m.events().size==1)
    }
}
