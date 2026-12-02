package com.williamsbot

import java.math.BigDecimal
import org.junit.Test

/** Host qualification of the existing test peer; NOT Android scanner/STOP proof. */
class R66CausalPeerTest {
    private fun d(s:String)=BigDecimal(s)
    private val t=1_732_665_600_000L
    private val syms=setOf("A","B")
    private fun model():R65PendingExchange {
        val r=R65CausalExchangeLedger.Rules(d("0.01"),d("0.001"),d("0.001"),d("1000"),d("5"))
        val m=R65CausalExchangeLedger(d("10000"),d("0.0004"),syms.associateWith{r})
        for(s in syms)m.seedQuote(s,R65CausalExchangeLedger.Quote(d("100"),d("100"),t-1))
        return R65PendingExchange(m,syms,t-1,t+1_500_001,true)
    }
    private fun order(s:String,id:String,side:String,trigger:String,stop:Boolean=false):Map<String,String> =
        mapOf("symbol" to s,"clientAlgoId" to id,"side" to side,"algoType" to "CONDITIONAL","type" to "STOP_MARKET",
            "triggerPrice" to trigger,"workingType" to if(stop)"MARK_PRICE" else "CONTRACT_PRICE")+
            if(stop)mapOf("closePosition" to "true","priceProtect" to "false")else mapOf("quantity" to "2")
    private fun bar(s:String,at:Long,contract:String,mark:String,hi:String,lo:String)=
        R65CausalExchangeLedger.Bar(s,at,at+299999,
            R65CausalExchangeLedger.Ohlc(d(contract),d(hi),d(lo),d(contract)),
            R65CausalExchangeLedger.Ohlc(d(mark),d(mark),d(mark),d(mark)))
    private fun flat(s:String,at:Long)=bar(s,at,"100","100","100","100")
    @Test fun longShortProjectionClosureAndFinance() {
        val m=model()
        // t is the first closed boundary after the model start; the first complete
        // subsequent bar is the first eligible observation for these host orders.
        check(m.advance(listOf(flat("A",t-300000),flat("B",t-300000)),t).isEmpty())
        val a=m.order("POST",order("A","long","BUY","101"),t)
        val b=m.order("POST",order("B","short","SELL","99"),t)
        check(a.code==200 && b.code==200)
        val fills=m.advance(listOf(bar("A",t,"101.2","100","102","100"),bar("B",t,"98.8","100","100","98")),t+300000)
        check(fills.size==2 && fills.map{it.orderId}.toSet().size==2)
        for((s,id) in listOf("A" to "long","B" to "short")) {
            val p=m.order("GET",mapOf("symbol" to s,"clientAlgoId" to id),t+300000).body
            check(p["algoStatus"]=="FINISHED" && p["actualOrderId"]!="" && p["executedQty"]=="2")
            val child=m.standardOrder("GET",mapOf("symbol" to s,"orderId" to p.getValue("actualOrderId").toString()),t+300000)
            check(child.code==200 && child.body["status"]=="FILLED" && child.body["clientOrderId"]==id)
            check(m.trades(s,t,t+300000,p.getValue("actualOrderId").toString()).single()["orderId"].toString()==p["actualOrderId"])
        }
        check(m.positions(t+300000).map{it["positionAmt"]}==listOf("2","-2"))
        check(d(m.account(t+300000).getValue("totalOpenOrderInitialMargin").toString()).signum()==0)
        val stopA=order("A","stopA","SELL","98",true);val stopB=order("B","stopB","BUY","102",true)
        check(m.order("POST",stopA,t+300000).code==200 && m.order("POST",stopB,t+300000).code==200)
        check(m.order("POST",stopA+("clientAlgoId" to "duplicateStop"),t+300000).body["code"]==-4130)
        check(m.order("GET",mapOf("symbol" to "A","clientAlgoId" to "stopA"),t+300000).body["closePosition"]==true)
        // Cross CONTRACT_PRICE only. Protection must not trigger on the wrong basis.
        check(m.advance(listOf(bar("A",t+300000,"97.8","100","100","97"),bar("B",t+300000,"102.2","100","103","100")),t+600000).isEmpty())
        val exit=m.advance(listOf(bar("A",t+600000,"97.5","97.5","100","97"),bar("B",t+600000,"102.5","102.5","103","100")),t+900000)
        check(exit.size==2 && exit.all{it.reduceOnly})
        check(m.isFlatAndNoOrders() && m.positions(t+900000).isEmpty())
        val income=m.income(t,t+900000)
        check(income.map{it["tranId"]}.toSet().size==income.size)
        val net=income.fold(BigDecimal.ZERO){acc,r->acc+d(r.getValue("income").toString())}
        val account=m.account(t+900000)
        check(d(account.getValue("totalWalletBalance").toString()).compareTo(d("10000")+net)==0)
        check(d(account.getValue("totalMarginBalance").toString()).compareTo(d("10000")+net)==0)
        check(d(account.getValue("totalInitialMargin").toString()).signum()==0)
        check(m.events().map{it.seq}==(1L..m.events().size.toLong()).toList())
        check(m.advance(listOf(bar("A",t+600000,"97.5","97.5","100","97"),bar("B",t+600000,"102.5","102.5","103","100")),t+900000).isEmpty())
        check(m.income(t,t+900000)==income)
    }
    @Test fun batchAtomicityAndTimeFence() {
        val m=model()
        m.advance(listOf(flat("A",t-300000),flat("B",t-300000)),t)
        check(m.order("POST",order("A","long","BUY","101"),t).code==200)
        val before=m.account(t);val events=m.events();val orders=m.all()
        val a=bar("A",t,"102","102","102","100");val b=flat("B",t)
        check(runCatching{m.account(t+300000)}.isFailure)
        check(runCatching{m.advance(listOf(a),t+300000)}.isFailure)
        check(runCatching{m.advance(listOf(a,b.copy(openMs=t+300000,closeMs=t+599999)),t+300000)}.isFailure)
        check(runCatching{m.advance(listOf(a,b),t+600000)}.isFailure)
        check(m.account(t)==before && m.events()==events && m.all()==orders)
        check(m.advance(listOf(a,b),t+300000).size==1)
        check(runCatching{m.account(t)}.isFailure)
        val stopA=order("A","stopA","SELL","99",true)
        check(m.order("POST",stopA,t+300000).code==200)
        // Model the permitted overlapping replacement as reduce-only. If both
        // triggers occur in one M5 observation, ambiguity rolls all symbols back.
        val replacement=stopA.filterKeys{it!="closePosition"}+mapOf("clientAlgoId" to "replacement","quantity" to "2","reduceOnly" to "true","triggerPrice" to "98")
        check(m.order("POST",replacement,t+300000).code==200)
        val pre=m.account(t+300000);val ev=m.events();val all=m.all()
        check(runCatching{m.advance(listOf(bar("A",t+300000,"97","97","102","97"),flat("B",t+300000)),t+600000)}.isFailure)
        check(m.account(t+300000)==pre && m.events()==ev && m.all()==all)
    }
    @Test fun standardReduceOnlyAndIdentityFence() {
        val m=model();m.advance(listOf(flat("A",t-300000),flat("B",t-300000)),t)
        check(m.order("POST",order("A","entry","BUY","101"),t).code==200)
        m.advance(listOf(bar("A",t,"102","102","102","100"),flat("B",t)),t+300000)
        val req=mapOf("symbol" to "A","side" to "SELL","type" to "MARKET","quantity" to "2","newClientOrderId" to "exit","reduceOnly" to "true")
        val at=t+300000
        for(bad in listOf(req+("side" to "BUY"),req+("quantity" to "2.001"),req+("reduceOnly" to "false"),req+("newClientOrderId" to "entry")))
            check(m.standardOrder("POST",bad,at).code==400)
        check(m.positions(at).single()["positionAmt"]=="2")
        val out=m.standardOrder("POST",req,at);check(out.code==200 && out.body["reduceOnly"]==true)
        check(m.standardOrder("POST",req,at).code==400 && m.isFlatAndNoOrders())
        check(m.standardOrder("GET",mapOf("symbol" to "A","origClientOrderId" to "exit"),at)==out)
        check(m.standardOrder("GET",mapOf("symbol" to "B","origClientOrderId" to "exit"),at).code==400)
        check(m.order("POST",order("A","exit","BUY","103"),at).code==400)
    }
}
