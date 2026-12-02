package com.williamsbot

import java.math.BigDecimal
import java.math.RoundingMode

/** Test-only one-way conditional exchange state machine. It knows no WM,
 * signals, strategy or expected direction. Orders are supplied by the transport.
 * OHLC extrema are consumed at candle close, never retrospectively for an order
 * accepted inside that candle. Fill price is an explicitly modeled contract
 * close, NOT a historical trade receipt or proof of intra-bar execution price.
 */
internal class R65CausalExchangeLedger(
    initialWallet: BigDecimal,
    private val feeRate:BigDecimal,
    private val rules:Map<String,Rules>
) {
    enum class Side { BUY, SELL }
    enum class Basis { CONTRACT_PRICE, MARK_PRICE }
    enum class Status { NEW, FINISHED, CANCELED }
    data class Rules(val tick:BigDecimal,val step:BigDecimal,val minQty:BigDecimal,val maxQty:BigDecimal,val minNotional:BigDecimal) {
        init { require(tick.signum()>0 && step.signum()>0 && minQty.signum()>0 && maxQty>=minQty && minNotional.signum()>0) }
        fun price(p:BigDecimal)=p.signum()>0 && p.remainder(tick).signum()==0
        fun quantity(q:BigDecimal,p:BigDecimal)=q>=minQty && q<=maxQty && q.remainder(step).signum()==0 && q*p>=minNotional
    }
    data class Ohlc(val open:BigDecimal,val high:BigDecimal,val low:BigDecimal,val close:BigDecimal) {
        init { require(low.signum()>0 && low<=minOf(open,close) && high>=maxOf(open,close)) }
    }
    data class Bar(val symbol:String,val openMs:Long,val closeMs:Long,val contract:Ohlc,val mark:Ohlc) {
        init { require(openMs>0 && openMs%300_000L==0L && closeMs==openMs+299_999L) }
    }
    data class Request(val clientId:String,val symbol:String,val side:Side,val basis:Basis,val trigger:BigDecimal,
                       val qty:BigDecimal?,val closePosition:Boolean=false,val reduceOnly:Boolean=false)
    data class Algo(val id:Long,val request:Request,val acceptedMs:Long,val status:Status=Status.NEW,val childId:Long?=null)
    data class Position(val amount:BigDecimal,val average:BigDecimal)
    data class Fill(val tradeId:Long,val orderId:Long,val clientId:String,val symbol:String,val side:Side,
                    val qty:BigDecimal,val price:BigDecimal,val realized:BigDecimal,val commission:BigDecimal,val timeMs:Long,val reduceOnly:Boolean)
    data class Event(val seq:Long,val type:String,val symbol:String,val clientId:String,val timeMs:Long,val orderId:Long?)
    data class Quote(val contract:BigDecimal,val mark:BigDecimal,val observedMs:Long)
    /** Original public settlement inputs; resulting payments are MODELED account entries. */
    data class Funding(val symbol:String,val timeMs:Long,val rate:BigDecimal,val mark:BigDecimal)
    data class FundingPayment(val id:Long,val input:Funding,val amount:BigDecimal)
    data class Account(val wallet:BigDecimal,val unrealized:BigDecimal,val equity:BigDecimal,val margin:BigDecimal,val available:BigDecimal, val positionMargin:BigDecimal, val orderMargin:BigDecimal)
    private val positions=linkedMapOf<String,Position>()
    private val orders=linkedMapOf<String,Algo>()
    private val quotes=linkedMapOf<String,Quote>()
    private val leverages=linkedMapOf<String,Int>()
    private val observedBars=linkedMapOf<String,Bar>()
    private val tradeJournal=mutableListOf<Fill>()
    private val eventJournal=mutableListOf<Event>()
    private val observedFunding=linkedMapOf<Pair<String,Long>,Funding>()
    private val fundingJournal=mutableListOf<FundingPayment>()
    private var nextId=1L
    private var sequence=1L
    private var wallet=initialWallet
    init { require(initialWallet.signum()>0 && feeRate.signum()>=0 && feeRate<BigDecimal.ONE && rules.isNotEmpty()) }
    private fun economicTime(s:String)=maxOf(quotes.getValue(s).observedMs,
        observedFunding.keys.filter{it.first==s}.maxOfOrNull{it.second} ?: 0L,
        eventJournal.filter{it.symbol==s}.maxOfOrNull{it.timeMs} ?: 0L)
    private fun event(kind:String,symbol:String,client:String,time:Long,id:Long?) { eventJournal.add(Event(sequence++,kind,symbol,client,time,id)) }
    @Synchronized fun position(s:String)=positions[s]
    @Synchronized fun algo(client:String)=orders[client]
    @Synchronized fun algos()=orders.values.toList()
    @Synchronized fun fills()=tradeJournal.toList()
    @Synchronized fun events()=eventJournal.toList()
    @Synchronized fun fundingPayments()=fundingJournal.toList()
    /** Validate the entire settlement before mutating. Flat symbols are consumed
     * too: opening later cannot claim an earlier funding event. Repeats are
     * idempotent; conflicting duplicates and retrospective settlements fail.
     */
    @Synchronized fun settleFunding(inputs:List<Funding>,now:Long) {
        require(inputs.isNotEmpty() && inputs.map{it.symbol}.distinct().size==inputs.size)
        require(inputs.all{it.symbol in rules && it.timeMs==now && it.mark.signum()>0 && it.rate.abs()<=BigDecimal.ONE})
        require(inputs.all{f->observedFunding[f.symbol to now]?.let{it==f} ?: true}) { "conflicting funding input" }
        val fresh=inputs.filter{it.symbol to now !in observedFunding}
        require(fresh.all{now>=economicTime(it.symbol)}) { "retrospective funding" }
        for(f in fresh.sortedBy{it.symbol}) {
            observedFunding[f.symbol to now]=f
            val amount=positions[f.symbol]?.amount ?: BigDecimal.ZERO
            if(amount.signum()==0)continue
            val payment=FundingPayment(1_000_000_000L+fundingJournal.size,
                f,(amount.negate()*f.mark*f.rate).setScale(8,RoundingMode.HALF_UP))
            fundingJournal.add(payment);wallet+=payment.amount
            event("FUNDING_FEE",f.symbol,"funding:${payment.id}",now,null)
        }
    }
    @Synchronized fun quote(s:String)=quotes[s]
    @Synchronized fun leverage(s:String)=leverages[s] ?: 2
    @Synchronized fun setLeverage(s:String,value:Int) { require(s in rules && value in 1..125);if(value==leverage(s))return;require(positions[s]==null && orders.values.none{it.request.symbol==s&&it.status==Status.NEW});leverages[s]=value }
    @Synchronized fun seedQuote(s:String,quote:Quote) {
        require(s in rules && quote.contract.signum()>0 && quote.mark.signum()>0 && quote.observedMs>0)
        require(s !in quotes && s !in positions && orders.values.none{it.request.symbol==s})
        quotes[s]=quote
    }
    @Synchronized fun submit(request:Request,now:Long):Algo {
        require(request.clientId.matches(Regex("[A-Za-z0-9_./:-]{1,36}")) && request.clientId !in orders && tradeJournal.none { it.clientId==request.clientId }) { "duplicate/invalid client id" }
        val r=rules.getValue(request.symbol); val q=quotes.getValue(request.symbol)
        require(now>=economicTime(request.symbol) && r.price(request.trigger)) { "invalid time/price filter" }
        val reducing=request.closePosition || request.reduceOnly
        require(!(request.closePosition && request.reduceOnly))
        if(reducing) {
            require(request.basis==Basis.MARK_PRICE)
            val p=checkNotNull(positions[request.symbol]) { "reduce without position" }
            require((p.amount.signum()>0 && request.side==Side.SELL)||(p.amount.signum()<0&&request.side==Side.BUY))
            if(request.closePosition) require(request.qty==null) else require(request.qty!=null && request.qty<=p.amount.abs() && r.quantity(request.qty,request.trigger))
        } else {
            require(request.basis==Basis.CONTRACT_PRICE && request.qty!=null && r.quantity(request.qty,request.trigger))
            require(positions[request.symbol]==null && orders.values.none { it.request.symbol==request.symbol && it.status==Status.NEW }) { "existing exposure" }
            val reservation=(request.qty*request.trigger).divide(BigDecimal(leverage(request.symbol)),18,RoundingMode.CEILING)
            require(account().available>=reservation) { "insufficient modeled margin" }
        }
        val reference=if(request.basis==Basis.MARK_PRICE) q.mark else q.contract
        require(if(request.side==Side.BUY) request.trigger>reference else request.trigger<reference) { "already triggerable" }
        val a=Algo(nextId++,request,now);orders[request.clientId]=a;event("ALGO_NEW",request.symbol,request.clientId,now,a.id);return a
    }
    @Synchronized fun cancel(client:String,now:Long):Algo {
        val a=orders.getValue(client);require(now>=a.acceptedMs && now>=economicTime(a.request.symbol))
        if(a.status!=Status.NEW) return a
        val result=a.copy(status=Status.CANCELED);orders[client]=result;event("ALGO_CANCELED",a.request.symbol,client,now,a.id);return result
    }
    /** Complete observed market event. All matching decisions depend exclusively
     * on existing exchange orders. Multiple competing trigger extrema in one
     * M5 bar are ambiguous: reject BEFORE committing any state. */
    @Synchronized fun observe(bar:Bar,now:Long):List<Fill> {
        require(bar.symbol in rules && now>bar.closeMs && now>=economicTime(bar.symbol))
        val previous=observedBars[bar.symbol]
        if(previous?.openMs==bar.openMs) {
            require(previous==bar) { "conflicting duplicate market bar" }
            return emptyList() // exact duplicate is not a second fill
        }
        require(previous==null || bar.openMs==previous.openMs+300_000L) { "non-contiguous/reordered market observation" }
        require(bar.closeMs>=quotes.getValue(bar.symbol).observedMs) { "observation older than current quote" }
        val triggered=orders.values.filter { a ->
            val r=a.request
            a.status==Status.NEW && r.symbol==bar.symbol && a.acceptedMs<=bar.openMs &&
                (if(r.side==Side.BUY) (if(r.basis==Basis.MARK_PRICE)bar.mark.high else bar.contract.high)>=r.trigger
                 else (if(r.basis==Basis.MARK_PRICE)bar.mark.low else bar.contract.low)<=r.trigger)
        }
        require(triggered.size<=1) { "AMBIGUOUS_MULTIPLE_INTRABAR_TRIGGERS" }
        val a=triggered.singleOrNull()
        val fill=if(a!=null) {
            val r=a.request;val reducing=r.closePosition||r.reduceOnly
            val qty=if(r.closePosition)checkNotNull(positions[r.symbol]).amount.abs() else checkNotNull(r.qty)
            execute(r.symbol,r.side,qty,bar.contract.close,now,r.clientId,reducing,a)
        } else null
        quotes[bar.symbol]=Quote(bar.contract.close,bar.mark.close,now)
        observedBars[bar.symbol]=bar
        return listOfNotNull(fill)
    }
    /** Advance the whole portfolio at one closed-M5 boundary. No observer can
     * see a partially applied market boundary. Any invalid/ambiguous symbol
     * rolls the entire batch back, including journal and identity counters. */
    @Synchronized fun observeBatch(bars:List<Bar>,now:Long):List<Fill> {
        require(bars.size==rules.size && bars.map{it.symbol}.toSet()==rules.keys)
        require(bars.all{it.closeMs+1==now}) { "mixed/future market boundary" }
        return transaction { bars.sortedBy{it.symbol}.flatMap{observe(it,now)} }
    }
    /** One atomic test-peer transaction, including funding and both journals. */
    @Synchronized fun <T> transaction(action:()->T):T {
        val oldPositions=positions.toMap();val oldOrders=orders.toMap();val oldQuotes=quotes.toMap()
        val oldBars=observedBars.toMap();val oldWallet=wallet;val oldNextId=nextId;val oldSequence=sequence
        val oldTrades=tradeJournal.size;val oldEvents=eventJournal.size
        val oldFunding=observedFunding.toMap();val oldPayments=fundingJournal.size
        try {
            return action()
        } catch(e:Exception) {
            positions.clear();positions.putAll(oldPositions);orders.clear();orders.putAll(oldOrders)
            quotes.clear();quotes.putAll(oldQuotes);observedBars.clear();observedBars.putAll(oldBars)
            wallet=oldWallet;nextId=oldNextId;sequence=oldSequence
            while(tradeJournal.size>oldTrades)tradeJournal.removeAt(tradeJournal.lastIndex)
            while(eventJournal.size>oldEvents)eventJournal.removeAt(eventJournal.lastIndex)
            observedFunding.clear();observedFunding.putAll(oldFunding)
            while(fundingJournal.size>oldPayments)fundingJournal.removeAt(fundingJournal.lastIndex)
            throw e
        }
    }
    /** Ordinary modeled reduce-only market exit; never creates new exposure. */
    @Synchronized fun reduceMarket(symbol:String,side:Side,qty:BigDecimal,client:String,now:Long):Fill {
        require(client.matches(Regex("[A-Za-z0-9_./:-]{1,36}")) && client !in orders && tradeJournal.none { it.clientId==client })
        val quote=quotes.getValue(symbol);require(now>=economicTime(symbol))
        return execute(symbol,side,qty,quote.contract,now,client,true,null)
    }
    private fun execute(s:String,side:Side,q:BigDecimal,p:BigDecimal,t:Long,client:String,reduce:Boolean,a:Algo?):Fill {
        val old=positions[s];val signed=if(side==Side.BUY)q else q.negate()
        val rule=rules.getValue(s)
        require(q>=rule.minQty && q<=rule.maxQty && p.signum()>0 && q.remainder(rule.step).signum()==0)
        val newPosition:Position?;val realized:BigDecimal
        if(reduce) {
            require(old!=null && signed.signum()==-old.amount.signum() && q<=old.amount.abs()) { "reduce-only reversal prohibited" }
            realized=(p-old.average)*q*BigDecimal(old.amount.signum())
            val left=old.amount+signed;newPosition=if(left.signum()==0)null else Position(left,old.average)
        } else {
            require(old==null) { "P0 model cannot add to existing position" }
            realized=BigDecimal.ZERO;newPosition=Position(signed,p)
        }
        val commission=(q*p*feeRate).setScale(8,RoundingMode.HALF_UP)
        val orderId=nextId++;val fill=Fill(nextId++,orderId,client,s,side,q,p,realized,commission,t,reduce)
        wallet+=realized-commission
        if(newPosition==null)positions.remove(s) else positions[s]=newPosition
        if(a!=null) { orders[client]=a.copy(status=Status.FINISHED,childId=orderId);event("ALGO_FINISHED",s,client,t,orderId) }
        tradeJournal.add(fill);event("FILL",s,client,t,orderId)
        return fill
    }
    @Synchronized fun account():Account {
        val unrealized=positions.entries.fold(BigDecimal.ZERO){acc,(s,p)->acc+(quotes.getValue(s).mark-p.average)*p.amount}
        val positionMargin=positions.entries.fold(BigDecimal.ZERO){acc,(s,p)->acc+(p.amount.abs()*quotes.getValue(s).mark).divide(BigDecimal(leverage(s)),18,RoundingMode.CEILING)}
        val reserved=orders.values.filter{it.status==Status.NEW&&!it.request.reduceOnly&&!it.request.closePosition}.fold(BigDecimal.ZERO){acc,a->acc+(checkNotNull(a.request.qty)*a.request.trigger).divide(BigDecimal(leverage(a.request.symbol)),18,RoundingMode.CEILING)}
        val equity=wallet+unrealized;val margin=positionMargin+reserved
        return Account(wallet,unrealized,equity,margin,equity-margin,positionMargin,reserved)
    }
}
