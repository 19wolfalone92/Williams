package com.williamsbot

import java.math.BigDecimal
import org.junit.Test

class R65CausalExchangeLedgerTest {
    private fun d(s:String)=BigDecimal(s)
    private val t=1_732_665_600_000L
    private fun model()=R65CausalExchangeLedger(d("10000"),d("0.0004"),mapOf("X" to
        R65CausalExchangeLedger.Rules(d("0.01"),d("0.1"),d("0.1"),d("1000"),d("5"))))
    private fun bar(offset:Long,contract:String,mark:String,hi:String,lo:String)=
        R65CausalExchangeLedger.Bar("X",t+offset,t+offset+299_999,
            R65CausalExchangeLedger.Ohlc(d(contract),d(hi),d(lo),d(contract)),
            R65CausalExchangeLedger.Ohlc(d(mark),d(mark),d(mark),d(mark)))
    @Test fun exactDecimalLongAndShortAndRepeatIdentity() {
        for(side in R65CausalExchangeLedger.Side.entries) {
            val m=model();val long=side==R65CausalExchangeLedger.Side.BUY
            m.seedQuote("X",R65CausalExchangeLedger.Quote(d("100"),d("100"),t-1))
            val trigger=if(long)"101" else "99"
            val close=if(long)"101.2" else "98.8"
            val r=R65CausalExchangeLedger.Request("entry","X",side,R65CausalExchangeLedger.Basis.CONTRACT_PRICE,d(trigger),d("2"))
            val a=m.submit(r,t-1);check(runCatching{m.submit(r,t)}.isFailure)
            val first=bar(0,close,"100",if(long)"102" else "100",if(long)"100" else "98")
            check(runCatching{m.observe(first,t+1)}.isFailure)
            val fill=m.observe(first,t+300_000).single();check(fill.qty.compareTo(d("2"))==0)
            check(m.observe(first,t+300_000).isEmpty())
            check(runCatching{m.observe(first.copy(contract=first.contract.copy(high=d("105"))),t+300_000)}.isFailure)
            check(m.algo("entry")!!.childId==fill.orderId && m.algo("entry")!!.id==a.id)
            val stopSide=if(long) R65CausalExchangeLedger.Side.SELL else R65CausalExchangeLedger.Side.BUY
            val stop=if(long)"98" else "102"
            m.submit(R65CausalExchangeLedger.Request("stop","X",stopSide,R65CausalExchangeLedger.Basis.MARK_PRICE,d(stop),null,true),t+300_000)
            // Contract price crosses, but mark does not: protective trigger must remain NEW.
            val second=bar(300_000,if(long)"97.8" else "102.2","100",if(long)"100" else "103",if(long)"97" else "100")
            check(m.observe(second,t+600_000).isEmpty())
            val third=bar(600_000,if(long)"97.5" else "102.5",if(long)"97.5" else "102.5",if(long)"100" else "103",if(long)"97" else "100")
            val exit=m.observe(third,t+900_000).single();check(exit.reduceOnly);check(m.position("X")==null)
            val expected=d("10000")+exit.realized-fill.commission-exit.commission
            check(m.account().wallet.compareTo(expected)==0 && m.account().equity.compareTo(expected)==0)
            check(m.account().margin.signum()==0 && m.fills().size==2)
            check(m.events().map{it.seq}==(1L..m.events().size.toLong()).toList())
        }
    }
    @Test fun rejectsLookAheadAndStaleOrReversedMarket() {
        val m=model();m.seedQuote("X",R65CausalExchangeLedger.Quote(d("100"),d("100"),t-1))
        val side=R65CausalExchangeLedger.Side.BUY
        val basis=R65CausalExchangeLedger.Basis.CONTRACT_PRICE
        val r=R65CausalExchangeLedger.Request("e","X",side,basis,d("101"),d("2"))
        check(runCatching{m.submit(r.copy(trigger=d("101.001")),t)}.isFailure)
        check(runCatching{m.submit(r.copy(qty=d("2.01")),t)}.isFailure)
        check(runCatching{m.submit(r.copy(trigger=d("99")),t)}.isFailure)
        m.submit(r,t+1)
        check(m.observe(bar(0,"102","102","103","100"),t+300_000).isEmpty())
        check(m.position("X")==null)
        check(runCatching{m.observe(bar(600_000,"102","102","103","100"),t+900_000)}.isFailure)
        val a=m.cancel("e",t+300_000);check(m.cancel("e",t+300_001)==a)
        check(m.observe(bar(300_000,"102","102","103","100"),t+600_000).isEmpty())
        check(m.fills().isEmpty())
    }
    @Test fun concurrentDuplicateClientIdHasExactlyOneOwner() {
        val m=model();m.seedQuote("X",R65CausalExchangeLedger.Quote(d("100"),d("100"),t-1))
        val r=R65CausalExchangeLedger.Request("same","X",R65CausalExchangeLedger.Side.BUY,R65CausalExchangeLedger.Basis.CONTRACT_PRICE,d("101"),d("2"))
        val gate=java.util.concurrent.CountDownLatch(1);val success=java.util.concurrent.atomic.AtomicInteger()
        val threads=List(16){Thread{gate.await();if(runCatching{m.submit(r,t)}.isSuccess)success.incrementAndGet()}.apply{start()}}
        gate.countDown();threads.forEach{it.join(2000L);check(!it.isAlive)};check(success.get()==1 && m.algos().size==1)
    }
}
