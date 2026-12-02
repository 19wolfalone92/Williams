package com.williamsbot

import java.io.File
import java.math.BigDecimal
import java.util.zip.GZIPInputStream
import org.json.JSONObject
import org.junit.Test

/** Host tests of the exact exchange peer, never autonomous Android campaigns. */
class R68OriginalFundingTest {
    private fun d(s:String)=BigDecimal(s)
    private val t=1_732_665_600_000L
    private val symbols=setOf("A","B")
    private fun ledger():R65CausalExchangeLedger {
        val rule=R65CausalExchangeLedger.Rules(d("0.01"),d("0.001"),d("0.001"),d("1000"),d("5"))
        return R65CausalExchangeLedger(d("10000"),d("0.0004"),symbols.associateWith{rule}).also { m ->
            for(s in symbols)m.seedQuote(s,R65CausalExchangeLedger.Quote(d("100"),d("100"),t-1))
        }
    }
    private fun order(s:String,id:String,side:String,trigger:String,stop:Boolean=false)=
        mapOf("symbol" to s,"clientAlgoId" to id,"side" to side,"algoType" to "CONDITIONAL","type" to "STOP_MARKET",
            "triggerPrice" to trigger,"workingType" to if(stop)"MARK_PRICE" else "CONTRACT_PRICE")+
            if(stop)mapOf("closePosition" to "true")else mapOf("quantity" to "2")
    private fun batch(at:Long):List<R65CausalExchangeLedger.Bar> = symbols.sorted().map{s ->
        val close=if(at<=t)"100" else if(at==t+300000)if(s=="A")"101.2" else "98.8" else if(s=="A")"97.5" else "102.5"
        val high=if(at<=t)"100" else if(s=="A")"102" else "103"
        val low=if(at<=t)"100" else if(s=="A")"97" else "98"
        val c=R65CausalExchangeLedger.Ohlc(d(close),d(high),d(low),d(close))
        val mark=if(at<=t+300000)d("100") else d(close)
        R65CausalExchangeLedger.Bar(s,at-300000,at-1,c,R65CausalExchangeLedger.Ohlc(mark,mark,mark,mark))
    }
    private fun funding(at:Long,rate:String="0.001")=symbols.sorted().map{
        R65CausalExchangeLedger.Funding(it,at,d(rate),d("100"))
    }
    @Test fun settlementBeforeSameBoundaryFillThenExactMillisecondAfter() {
        val m=ledger();val peer=R65PendingExchange(m,symbols,t-1,t+900001,true)
        val session=R67CausalReplaySession(peer,t-1,t+900001,::batch,
            funding(t+300000)+funding(t+300001)+funding(t+600000,"-0.002"))
        session.advanceTo(t)
        check(session.order("POST",order("A","entryA","BUY","101")).code==200)
        check(session.order("POST",order("B","entryB","SELL","99")).code==200)
        session.advanceTo(t+300000)
        check(m.fills().size==2 && m.fundingPayments().isEmpty()) // flat at exact entry boundary
        val before=m.account().wallet
        check(session.order("POST",order("A","stopA","SELL","98",true)).code==200)
        check(session.order("POST",order("B","stopB","BUY","102",true)).code==200)
        session.advanceTo(t+300001)
        val payments=m.fundingPayments();check(payments.size==2)
        check(payments[0].amount.compareTo(d("-0.2"))==0 && payments[1].amount.compareTo(d("0.2"))==0)
        check(m.account().wallet.compareTo(before)==0)
        val frames=session.privateFrames();session.advanceTo(t+300001);check(frames==session.privateFrames())
        session.advanceTo(t+600000)
        check(m.fundingPayments().size==4 && peer.isFlatAndNoOrders())
        check(m.fundingPayments()[2].amount.compareTo(d("0.4"))==0)
        check(m.fundingPayments()[3].amount.compareTo(d("-0.4"))==0)
        val income=peer.income(t,session.nowMs)
        check(income.count{it["incomeType"]=="FUNDING_FEE"}==4)
        check(income.map{it["incomeType"].toString() to it["tranId"].toString()}.distinct().size==income.size)
        val sum=income.sumOf{d(it.getValue("income").toString())}
        check(m.account().wallet.compareTo(d("10000")+sum)==0 && m.account().wallet.compareTo(d("9984.88"))==0)
        val updates=session.privateFrames().filter{it["e"]=="ACCOUNT_UPDATE"}.map{JSONObject(it)}
        val fundingUpdates=updates.filter{it.getJSONObject("a").getString("m")=="FUNDING_FEE"}
        check(fundingUpdates.map{it.getLong("E")}==listOf(t+300001,t+600000))
        check(fundingUpdates.last().getJSONObject("a").getJSONArray("P").length()==2)
        check(peer.trades("A",t,session.nowMs).size==2) // no funding disguised as a fill
    }
    @Test fun malformedBoundaryRollsFundingWalletClockAndFramesBack() {
        val m=ledger();val peer=R65PendingExchange(m,symbols,t-1,t+900001,true)
        var fail=true
        val session=R67CausalReplaySession(peer,t-1,t+900001,
            {at->if(fail && at==t+600000)batch(at).take(1)else batch(at)},funding(t+600000))
        session.advanceTo(t)
        check(session.order("POST",order("A","entryA","BUY","101")).code==200)
        session.advanceTo(t+300000)
        val wallet=m.account().wallet;val frames=session.privateFrames();val seq=m.events()
        check(runCatching{session.advanceTo(t+600000)}.isFailure)
        check(session.nowMs==t+300000 && m.fundingPayments().isEmpty() && m.account().wallet==wallet)
        check(session.privateFrames()==frames && m.events()==seq)
        fail=false;session.advanceTo(t+600000)
        check(m.fundingPayments().size==1 && m.fundingPayments().single().amount.compareTo(d("-0.2"))==0)
        check(m.account().wallet.compareTo(wallet-d("0.2"))==0)
    }
    @Test fun oneSidedFundingChangesWalletAndRejectsBackdatedMutation() {
        val m=ledger();val peer=R65PendingExchange(m,symbols,t-1,t+900001,true)
        val exact=R65CausalExchangeLedger.Funding("A",t+300001,d("0.00012345"),d("100.123456"))
        val session=R67CausalReplaySession(peer,t-1,t+900001,::batch,listOf(exact,exact.copy(timeMs=t+300002,rate=d("-0.001"))))
        session.advanceTo(t)
        check(session.order("POST",order("A","entryA","BUY","101")).code==200)
        session.advanceTo(t+300000);val before=m.account().wallet
        session.advanceTo(t+300001)
        check(m.fundingPayments().single().amount.compareTo(d("-0.02472048"))==0)
        check(m.account().wallet.compareTo(before-d("0.02472048"))==0)
        val fundingUpdate=JSONObject(session.privateFrames().last()).getJSONObject("a")
        check(fundingUpdate.getJSONArray("B").getJSONObject(0).getString("bc").toBigDecimal().compareTo(d("-0.02472048"))==0)
        val stop=R65CausalExchangeLedger.Request("stop","A",R65CausalExchangeLedger.Side.SELL,
            R65CausalExchangeLedger.Basis.MARK_PRICE,d("98"),null,true)
        check(runCatching{m.submit(stop,t+300000)}.isFailure)
        session.advanceTo(t+300002)
        check(m.account().wallet.compareTo(before-d("0.02472048")+d("0.20024691"))==0)
        val total=peer.income(t,session.nowMs).sumOf{d(it.getValue("income").toString())}
        check(m.account().wallet.compareTo(d("10000")+total)==0)
    }
    @Test fun duplicateConflictRetrospectiveAndFlatInputsCannotCreateIncome() {
        val m=ledger();val original=funding(t)
        m.settleFunding(original,t);m.settleFunding(original,t)
        check(m.fundingPayments().isEmpty() && m.events().isEmpty() && m.account().wallet==d("10000"))
        check(runCatching{m.settleFunding(funding(t,"0.002"),t)}.isFailure)
        check(runCatching{m.settleFunding(original+original,t)}.isFailure)
        check(runCatching{m.settleFunding(funding(t-2),t-2)}.isFailure)
        check(runCatching{m.settleFunding(funding(t+1)+listOf(original[0].copy(symbol="UNKNOWN",timeMs=t+1)),t+1)}.isFailure)
        check(m.fundingPayments().isEmpty() && m.account().wallet==d("10000"))
    }
    private fun originals():Pair<ByteArray,ByteArray> {
        fun read(name:String):ByteArray {
            val f=listOf(File("research/r68/$name.gz"),File("../research/r68/$name.gz")).first{it.isFile}
            return GZIPInputStream(f.inputStream()).use{it.readBytes()}
        }
        return read("original-mark1m-15-symbols.json") to read("original-funding-15-symbols.json")
    }
    @Test fun originalMinuteDataIsCausalExactAndDefensivelyCopied() {
        val (mark,funding)=originals();val tape=R68OriginalFinancialTape.original(mark,funding)
        check(tape.symbols.size==15 && tape.fundingInputs.size==90)
        check(tape.markRows("BTCUSDT",tape.startMs+59999).isEmpty())
        val first=tape.markRows("BTCUSDT",tape.startMs+60000).single()
        check(first.getString(1)=="93064.10000000")
        first.put(1,"1")
        check(tape.markRows("BTCUSDT",tape.startMs+60000).single().getString(1)=="93064.10000000")
        check(tape.symbols.sumOf{tape.markRows(it,tape.endExclusiveMs).size}==43200)
        check(tape.fundingInputs.any{it.timeMs==1732723200001L}) // preserve exact original millisecond
        check(runCatching{tape.markRows("BTCUSDT",tape.endExclusiveMs+1)}.isFailure)
        check(runCatching{R68OriginalFinancialTape.original(mark+byteArrayOf(32),funding)}.isFailure)
        check(runCatching{R68OriginalFinancialTape.original(mark,funding+byteArrayOf(32))}.isFailure)
    }
}
