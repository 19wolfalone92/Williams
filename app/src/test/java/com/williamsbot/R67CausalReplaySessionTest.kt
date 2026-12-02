package com.williamsbot

import java.math.BigDecimal
import org.junit.Test

/** Same session and peer used by Android transport; no Android runtime claim. */
class R67CausalReplaySessionTest {
    private fun d(s:String)=BigDecimal(s)
    private val t=1_732_665_600_000L
    private val symbols=setOf("A","B")
    private fun bar(s:String,at:Long,contract:String,mark:String,hi:String,lo:String)=
        R65CausalExchangeLedger.Bar(s,at,at+299999,
            R65CausalExchangeLedger.Ohlc(d(contract),d(hi),d(lo),d(contract)),
            R65CausalExchangeLedger.Ohlc(d(mark),d(mark),d(mark),d(mark)))
    private fun peer():R65PendingExchange {
        val rule=R65CausalExchangeLedger.Rules(d("0.01"),d("0.001"),d("0.001"),d("1000"),d("5"))
        val ledger=R65CausalExchangeLedger(d("10000"),d("0.0004"),symbols.associateWith{rule})
        for(s in symbols)ledger.seedQuote(s,R65CausalExchangeLedger.Quote(d("100"),d("100"),t-1))
        return R65PendingExchange(ledger,symbols,t-1,t+1_200_001,true)
    }
    private fun order(s:String,id:String,side:String,trigger:String,stop:Boolean=false)=
        mapOf("symbol" to s,"clientAlgoId" to id,"side" to side,"algoType" to "CONDITIONAL","type" to "STOP_MARKET",
            "triggerPrice" to trigger,"workingType" to if(stop)"MARK_PRICE" else "CONTRACT_PRICE")+
            if(stop)mapOf("closePosition" to "true","priceProtect" to "false")else mapOf("quantity" to "2")
    private fun batch(at:Long):List<R65CausalExchangeLedger.Bar> = when(at) {
        t -> symbols.sorted().map{bar(it,at-300000,"100","100","100","100")}
        t+300000 -> listOf(bar("A",t,"101.2","100","102","100"),bar("B",t,"98.8","100","100","98"))
        t+600000 -> listOf(bar("A",t+300000,"97.5","97.5","100","97"),bar("B",t+300000,"102.5","102.5","103","100"))
        else -> error("unexpected fixture boundary")
    }
    @Suppress("UNCHECKED_CAST") private fun payload(f:Map<String,Any>,key:String)=f.getValue(key) as Map<String,Any>
    @Test fun clockFenceRestPrivateIdentityAndExactClosure() {
        val peer=peer();val reads=mutableListOf<Long>()
        val session=R67CausalReplaySession(peer,t-1,t+1_200_001){at->reads.add(at);batch(at)}
        session.advanceTo(t)
        check(reads==listOf(t))
        check(session.order("POST",order("A","long","BUY","101")).code==200)
        check(session.order("POST",order("B","short","SELL","99")).code==200)
        check(session.privateFrames().map{it["e"]}==listOf("ALGO_UPDATE","ALGO_UPDATE"))
        session.advanceTo(t+299999)
        check(peer.positions(session.nowMs).isEmpty() && reads.size==1)
        session.advanceTo(t+300000)
        val filled=session.privateFrames().filter{it["e"]=="ORDER_TRADE_UPDATE"}
        check(filled.size==2 && filled.all{it["E"]==t+300000})
        for(f in filled) {
            val p=payload(f,"o");val s=p.getValue("s").toString();val id=p.getValue("i").toString()
            val child=session.standardOrder("GET",mapOf("symbol" to s,"orderId" to id)).body
            val trade=peer.trades(s,t,t+300000,id).single()
            check(child["clientOrderId"]==p["c"] && child["executedQty"]==p["z"] && child["avgPrice"]==p["L"])
            check(trade["id"]==p["t"] && trade["commission"]==p["n"])
        }
        val positionEvent=session.privateFrames().single{it["e"]=="ACCOUNT_UPDATE"}
        val account=payload(positionEvent,"a")
        val p=account["P"] as List<*>
        check(p.size==2)
        val balances=account["B"] as List<*>
        check((balances.single() as Map<*,*>)["wb"]==peer.account(session.nowMs)["totalWalletBalance"])
        check(session.order("POST",order("A","stopA","SELL","98",true)).code==200)
        check(session.order("POST",order("B","stopB","BUY","102",true)).code==200)
        session.advanceTo(t+600000)
        check(peer.isFlatAndNoOrders())
        val exits=session.privateFrames().filter{it["e"]=="ALGO_UPDATE" && payload(it,"o")["X"]=="FINISHED"}
        for(f in exits) {
            val o=payload(f,"o")
            val a=session.order("GET",mapOf("symbol" to o.getValue("s").toString(),"clientAlgoId" to o.getValue("caid").toString())).body
            check(a["actualOrderId"]==o["ai"] && a["algoId"]==o["aid"])
        }
        val closed=payload(session.privateFrames().last(),"a")["P"] as List<*>
        check(closed.all{(it as Map<*,*>)["pa"]=="0"})
        val income=peer.income(t,session.nowMs).sumOf{d(it.getValue("income").toString())}
        check(d(peer.account(session.nowMs).getValue("totalWalletBalance").toString()).compareTo(d("10000")+income)==0)
        check(income.compareTo(d("-15.12"))==0)
        check(d(peer.account(session.nowMs).getValue("totalWalletBalance").toString()).compareTo(d("9984.88"))==0)
        println("HOST_ONLY closed two manually submitted model positions: income=$income wallet="+peer.account(session.nowMs).getValue("totalWalletBalance"))
        val frames=session.privateFrames()
        session.advanceTo(t+600000);check(frames==session.privateFrames())
        check(runCatching{session.advanceTo(t+599999)}.isFailure)
        check(runCatching{session.advanceTo(t+1200001)}.isFailure)
    }
    @Test fun failedSendRetainsSuffixAndNoDuplicateMutation() {
        val peer=peer();val session=R67CausalReplaySession(peer,t-1,t+1_200_001,::batch)
        session.advanceTo(t)
        val req=order("A","long","BUY","101")
        check(session.order("POST",req).code==200)
        check(session.order("POST",req).code==400 && session.privateFrames().size==1)
        check(session.flush{false}==0 && session.queuedCount()==0)
        check(session.flush{true}==1 && session.queuedCount()==1)
        session.advanceTo(t+300000)
        val list=mutableListOf<Map<String,Any>>()
        check(session.flush{if(list.isEmpty()){list.add(it);true}else false}==1)
        val prior=session.queuedCount()
        check(session.flush{true}==session.privateFrames().size-prior)
        check(session.flush{true}==0)
    }
    @Test fun failedBoundaryDoesNotExposeFutureClock() {
        val peer=peer();val session=R67CausalReplaySession(peer,t-1,t+1_200_001){at->if(at==t)batch(at) else batch(at).take(1)}
        session.advanceTo(t)
        check(session.order("POST",order("A","long","BUY","101")).code==200)
        val state=peer.account(t);val events=session.privateFrames()
        check(runCatching{session.advanceTo(t+300000)}.isFailure)
        check(session.nowMs==t && peer.account(t)==state && session.privateFrames()==events)
        check(session.committedBoundaries()==listOf(t) && session.committedFundingTimes().isEmpty())
    }
    @Test fun extendedDelayedPulseCommitsEveryBoundaryAndFundingExactlyOnce() {
        val rule=R65CausalExchangeLedger.Rules(d("0.01"),d("0.001"),d("0.001"),d("1000"),d("5"))
        val ledger=R65CausalExchangeLedger(d("10000"),d("0.0004"),symbols.associateWith{rule})
        for(s in symbols)ledger.seedQuote(s,R65CausalExchangeLedger.Quote(d("100"),d("100"),t-1))
        val end=t+144*300000L+1
        val peer=R65PendingExchange(ledger,symbols,t-1,end,true)
        val funding=listOf(t+300000L,t+300001L,t+120*300000L).flatMap{stamp->symbols.map{R65CausalExchangeLedger.Funding(it,stamp,d("0.001"),d("100"))}}
        val reads=mutableListOf<Long>()
        val session=R67CausalReplaySession(peer,t-1,end,{at->reads.add(at);symbols.sorted().map{bar(it,at-300000,"100","100","100","100")}},funding)
        session.advanceTo(t+72*300000L)
        session.advanceTo(t+144*300000L)
        session.advanceTo(t+144*300000L)
        val expected=(0..144).map{t+it*300000L}
        check(reads==expected && session.committedBoundaries()==expected)
        check(session.committedFundingTimes()==listOf(t+300000L,t+300001L,t+120*300000L))
        check(session.nowMs==expected.last() && ledger.fundingPayments().isEmpty())
    }
}
