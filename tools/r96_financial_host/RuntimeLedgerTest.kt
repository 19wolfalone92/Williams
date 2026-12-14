package com.williamsbot

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/** Host filesystem CAS test double, not Android SQLite. */
private fun assertEquals(a:Any?,b:Any?){check(a==b){"expected=$a actual=$b"}}
private fun assertTrue(a:Boolean)=check(a)
private fun assertFalse(a:Boolean)=check(!a)
private fun assertNull(a:Any?)=check(a==null){"expected null: $a"}
private fun assertNotNull(a:Any?)=check(a!=null)
private fun assertThrows(type:Class<out Throwable>,f:()->Unit){val e=runCatching(f).exceptionOrNull();check(type.isInstance(e)){"expected $type actual=$e"}}
private class FileStore(private val path:Path):FuturesCampaignStateStore {
    var failure:String?=null
    var afterVersionedRead:((String)->Unit)?=null
    override fun readState(key:String)=if(Files.exists(path.resolve(key))) Files.readString(path.resolve(key)).substringAfter('\n') else null
    override fun readVersionedState(key:String):FuturesStateSnapshot {
        val file=path.resolve(key)
        val snapshot=if(!Files.exists(file)) FuturesStateSnapshot(null,0) else {
            val raw=Files.readString(file);FuturesStateSnapshot(raw.substringAfter('\n'),raw.substringBefore('\n').toLong())
        }
        afterVersionedRead?.invoke(key)
        return snapshot
    }
    override fun writeState(key:String,value:String)=compareAndSwapState(key,readVersionedState(key),value)!=null
    override fun compareAndSwapState(key:String,expected:FuturesStateSnapshot,value:String):FuturesStateSnapshot? {
        if(readVersionedState(key)!=expected) return null
        if(failure=="BEFORE") error("before commit")
        val rev=checkNotNull(expected.revision)+1;val tmp=Files.createTempFile(path,"state",".tmp")
        Files.writeString(tmp,"$rev\n$value")
        Files.move(tmp,path.resolve(key),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING)
        if(failure=="AFTER") error("after commit")
        return FuturesStateSnapshot(value,rev)
    }
}
class RuntimeLedgerTest {
    private val acc="a".repeat(64)
    private fun scope(side:String="BUY",client:String="C1",order:String="42")=FuturesEntryFinancialLedger.Scope(acc,"BTCUSDT",side,client,order,"3")
    private fun trade(id:Int,q:String="1",p:String="100",side:String="BUY",order:String="42")=mapOf("symbol" to "BTCUSDT","side" to side,"positionSide" to "BOTH","orderId" to order,"id" to id.toString(),"time" to (1000+id).toString(),"qty" to q,"price" to p,"commission" to "0.01","commissionAsset" to "USDT","realizedPnl" to "0")
    private fun useStore(fn:(FileStore,Path)->Unit){val p=Files.createTempDirectory("r96ledger");try{fn(FileStore(p),p)}finally{p.toFile().deleteRecursively()}}
    private fun record(l:FuturesEntryFinancialLedger,s:FuturesEntryFinancialLedger.Scope=scope(),status:String="PARTIALLY_FILLED",qty:String="1",rows:List<Map<String,String?>?>?=listOf(trade(1)),budget:String="15",stop:String=if(s.side=="BUY") "90" else "110",unavailable:Boolean=false)=l.recordIncremental(s,budget,stop,status,qty,rows,"$status/$qty/$rows",unavailable)
    fun nonterminalAndTerminal()=useStore { st,p ->
        var l=FuturesEntryFinancialLedger(st)
        val a=record(l);assertEquals("1",a.projection!!.qty.toString());assertEquals("10",a.projection!!.pending.toString());assertEquals("207/20",a.projection!!.filled.toString());assertFalse(l.proven(scope().copy(quantity="1")))
        assertNotNull(l.blocker(acc)); val snap=l.snapshot();record(l);assertEquals(snap,l.snapshot())
        l=FuturesEntryFinancialLedger(FileStore(p));val b=record(l,qty="2",rows=listOf(trade(1),trade(2,p="91")));assertEquals("307/20",b.projection!!.filled.toString());assertEquals("5",b.projection!!.pending.toString())
        val c=record(l,status="CANCELED",qty="2",rows=listOf(trade(1),trade(2,p="91")));assertEquals("0",c.projection!!.pending.toString());assertEquals("R96_EXACT_LEDGER_RESEARCH_NO_NEW_RISK",l.blocker(acc));assertTrue(l.proven(scope().copy(quantity="2")))
    }
    fun unavailablePageAndRecovery()=useStore { st,p ->
        val l=FuturesEntryFinancialLedger(st);record(l,rows=null,unavailable=true);val a=l.incremental(scope())!!;assertEquals("15",a.projection!!.total.toString());assertEquals("1",a.projection!!.unpricedQty.toString());assertEquals("ENTRY_TRADE_SIGNED_PAGE_UNAVAILABLE",a.blocker)
        val b=record(FuturesEntryFinancialLedger(FileStore(p)));assertEquals("0",b.projection!!.unpricedQty.toString());assertEquals("1",b.projection!!.qty.toString());assertEquals("ENTRY_TRADE_NONTERMINAL_RECONCILIATION_REQUIRED",b.blocker)
    }
    fun badGeometryBothSides()=useStore { st,_ ->
        val l=FuturesEntryFinancialLedger(st);val a=record(l,rows=listOf(trade(1,p="89")));assertTrue(a.projection!!.geometryInvalid);assertNotNull(a.blocker);assertEquals("1",a.projection!!.qty.toString());assertEquals("15",a.projection!!.total.toString())
        val s=scope("SELL","C2","43");val b=record(l,s,rows=listOf(trade(2,p="111",side="SELL",order="43")));assertTrue(b.projection!!.geometryInvalid);assertNotNull(b.blocker)
    }
    fun overfillRetained()=useStore { st,_ ->
        val l=FuturesEntryFinancialLedger(st);val a=record(l,status="FILLED",qty="4",rows=listOf(trade(1,q="4")));assertEquals("4",a.projection!!.qty.toString());assertEquals("207/5",a.projection!!.filled.toString());assertNotNull(a.blocker)
    }
    fun staleCumulativeAndConflict()=useStore { st,p ->
        var l=FuturesEntryFinancialLedger(st);record(l,qty="2",rows=listOf(trade(1),trade(2)))
        val a=record(l,qty="1");assertEquals("2",a.projection!!.observedQty.toString());assertEquals("2",a.projection!!.qty.toString());assertNotNull(a.blocker)
        l=FuturesEntryFinancialLedger(FileStore(p));val b=record(l,qty="2",rows=listOf(trade(1,p="102"),trade(2)));assertEquals("207/10",b.projection!!.filled.toString());assertNotNull(b.blocker)
    }
    fun foreignTradeIdAndImmutablePlan()=useStore { st,_ ->
        val l=FuturesEntryFinancialLedger(st);record(l)
        val s=scope(client="C2",order="43");val b=record(l,s,rows=listOf(trade(1,order="43")));assertEquals("0",b.projection!!.qty.toString());assertNotNull(b.blocker)
        val a=record(l,budget="1");assertEquals("407/20",a.projection!!.total.toString());assertNotNull(a.blocker)
    }
    fun preAndPostCommitRecovery()=useStore { st,p ->
        var l=FuturesEntryFinancialLedger(st);record(l);st.failure="BEFORE"
        assertThrows(IllegalStateException::class.java){record(l,qty="2",rows=listOf(trade(1),trade(2)))}
        assertEquals("1",FuturesEntryFinancialLedger(FileStore(p)).incremental(scope())!!.projection!!.qty.toString())
        st.failure="AFTER";assertThrows(IllegalStateException::class.java){record(l,qty="2",rows=listOf(trade(1),trade(2)))}
        l=FuturesEntryFinancialLedger(FileStore(p));val a=l.incremental(scope())!!;assertEquals("2",a.projection!!.qty.toString());val snap=l.snapshot();record(l,qty="2",rows=listOf(trade(1),trade(2)));assertEquals(snap,l.snapshot())
    }
    fun terminalIncompletePageRetainsPending()=useStore { st,p ->
        val l=FuturesEntryFinancialLedger(st);record(l)
        val a=record(l,status="CANCELED",qty="1",rows=emptyList());assertEquals("10",a.projection!!.pending.toString());assertNotNull(a.blocker)
        val b=record(FuturesEntryFinancialLedger(FileStore(p)),status="CANCELED",qty="1",rows=listOf(trade(1)));assertEquals("0",b.projection!!.pending.toString());assertTrue(b.blocker==null)
    }
    fun lateContradictoryCumulativeKeepsUnpriced()=useStore { st,_ ->
        val l=FuturesEntryFinancialLedger(st);record(l,status="CANCELED",qty="1")
        val a=record(l,status="CANCELED",qty="2",rows=null);assertEquals("2",a.projection!!.observedQty.toString());assertEquals("1",a.projection!!.unpricedQty.toString());assertNotNull(a.blocker)
    }
    fun planConflictDoesNotLoseNewTrade()=useStore { st,_ ->
        val l=FuturesEntryFinancialLedger(st);record(l)
        val a=record(l,budget="1",qty="2",rows=listOf(trade(1),trade(2)));assertEquals("2",a.projection!!.qty.toString());assertEquals("207/10",a.projection!!.filled.toString());assertNotNull(a.blocker)
    }
    fun exactIndependentSequenceOracle()=useStore { st,_ ->
        val rng=java.util.Random(96)
        val l=FuturesEntryFinancialLedger(st)
        for(n in 1..40){
            val side=if(n%2==0) "BUY" else "SELL";val stop=if(side=="BUY") 90 else 110
            val s=scope(side,"SEQ$n",(100+n).toString());val trades=mutableListOf<Map<String,String>>()
            var filled=java.math.BigDecimal.ZERO
            for(i in 1..3){
                val price=91+rng.nextInt(19);trades.add(trade(1000+n*4+i,p=price.toString(),side=side,order=s.orderId))
                val gross=java.math.BigDecimal(if(side=="BUY") price-stop else stop-price)
                filled+=maxOf(java.math.BigDecimal("5"),gross+java.math.BigDecimal(price)*java.math.BigDecimal("0.0035"))
                val a=record(l,s,if(i==3) "FILLED" else "PARTIALLY_FILLED",i.toString(),trades.toList())
                val projection=checkNotNull(a.projection)
                check(java.math.BigDecimal(projection.filled.n).compareTo(filled*java.math.BigDecimal(projection.filled.d))==0)
                assertEquals((15-5*i).toString(),projection.pending.toString())
                assertEquals(i.toString(),projection.qty.toString())
                val snap=l.snapshot();record(l,s,if(i==3) "FILLED" else "PARTIALLY_FILLED",i.toString(),trades.toList());assertEquals(snap,l.snapshot())
            }
        }
        println("ORACLE: 40 independent sequences, 120 events and 120 duplicates")
    }
    fun r97RetainedPortfolioReadsOneRevisionAndNeverAuthorizes()=useStore { st,p ->
        val l=FuturesEntryFinancialLedger(st)
        record(l);record(l,scope(client="C2",order="43"),qty="1",rows=listOf(trade(2,p="91",order="43")))
        val active=setOf("BTCUSDT:C1","BTCUSDT:C2");val snapshot=l.snapshot()
        val v=l.retainedPortfolio(acc,active);assertEquals("707/20",v.known.toString());assertEquals(snapshot.revision,v.revision);assertEquals(2,v.entries.size)
        assertEquals("R97_EXACT_PORTFOLIO_CAP",l.researchAdmissionBlocker(acc,active,ExactQuote.of("5000")))
        assertEquals("R96_EXACT_LEDGER_RESEARCH_NO_NEW_RISK",l.researchAdmissionBlocker(acc,active,ExactQuote.of("100000")))
        val restored=FuturesEntryFinancialLedger(FileStore(p));assertEquals(v,restored.retainedPortfolio(acc,active))
        val subset=restored.retainedPortfolio(acc,setOf("BTCUSDT:C1","BTCUSDT:MISSING"));assertEquals(v.known,subset.known)
        assertTrue(subset.blockers.any { it.startsWith("R97_RETIREMENT_UNPROVEN") });assertTrue(subset.blockers.any { it.startsWith("R97_ACTIVE_COMMITMENT_UNPROVEN") })
        assertEquals(snapshot,restored.snapshot())
    }
    fun r97AllocationIndependentEnumeration() {
        val rng=java.util.Random(97);val zero=ExactQuote.ZERO;fun x(i:Int)=ExactQuote.of(i.toString())
        var cases=0
        for(n in 1..120) {
            val lots=(1..(1+rng.nextInt(3))).map { i->FuturesEntryCommitment.CommitmentLot("$i",x(1+rng.nextInt(4)),x(1+rng.nextInt(30))/x(7)) }
            val qty=lots.sumOf { it.quantity.n.toInt() }
            for(closed in 0..qty) {
                val candidates=mutableListOf<ExactQuote>()
                fun enumerate(index:Int,remaining:Int,released:ExactQuote) {
                    if(index==lots.size){if(remaining==0)candidates.add(released);return}
                    val l=lots[index];for(take in 0..minOf(remaining,l.quantity.n.toInt())) enumerate(index+1,remaining-take,released+x(take)*l.commitment/l.quantity)
                }
                enumerate(0,closed,zero)
                val v=FuturesEntryCommitment.exitAllocationComparison(lots,x(closed));assertEquals(candidates.minOrNull(),v.minRelease);assertEquals(candidates.maxOrNull(),v.maxRelease)
                assertTrue(v.proportionalRelease in v.minRelease..v.maxRelease);assertTrue(v.fifoRelease in v.minRelease..v.maxRelease);assertTrue(v.lifoRelease in v.minRelease..v.maxRelease);assertEquals(zero,v.conservativeRelease)
                cases++
            }
        }
        println("R97 independently enumerated allocation cases: $cases")
    }
    fun chronologicalAllocationIndependentOracle() {
        fun x(s:String):ExactQuote {val a=s.split('/');return if(a.size==1) ExactQuote.of(s) else ExactQuote.of(java.math.BigInteger(a[0]),java.math.BigInteger(a[1]))}
        var valid=0;var invalid=0
        for(line in java.nio.file.Files.readAllLines(java.nio.file.Path.of("tools/r98_allocation/chronologies.tsv"))) {
            val fields=line.split('\t');val events=fields[1].split(';').map { raw ->
                val a=raw.split(',');val id=a[1];val q=x(a[2])
                if(a[0]=="ENTRY") FuturesEntryCommitment.AllocationEvent.Entry(id,q,x(a[3]))
                else FuturesEntryCommitment.AllocationEvent.Exit(id,q,if(a[3]=="-") null else a[3].split(':').associate { v->val p=v.split('=');p[0] to x(p[1]) })
            }
            if(fields[2]=="INVALID") {assertThrows(IllegalArgumentException::class.java){FuturesEntryCommitment.chronologicalExitBounds(events)};invalid++}
            else {
                val r=FuturesEntryCommitment.chronologicalExitBounds(events)
                assertEquals(x(fields[2]),r.minRelease);assertEquals(x(fields[3]),r.maxRelease)
                assertTrue(r.minRemaining<=r.maxRemaining && r.minRemaining>=ExactQuote.ZERO)
                assertEquals(r,FuturesEntryCommitment.chronologicalExitBounds(events+events));valid++
            }
        }
        println("R98 independent chronological oracle valid=$valid invalid=$invalid")
        assertEquals(386,valid);assertEquals(214,invalid)
    }
    fun r99FractionalChronologyOracle() {
        fun x(s:String):ExactQuote {val a=s.split('/');return if(a.size==1) ExactQuote.of(s) else ExactQuote.of(java.math.BigInteger(a[0]),java.math.BigInteger(a[1]))}
        var valid=0;var invalid=0
        for(line in java.nio.file.Files.readAllLines(java.nio.file.Path.of("tools/r99_allocation/fractional_chronologies.tsv"))) {
            val fields=line.split('\t');val events=fields[1].split(';').map { raw ->
                val a=raw.split(',');val id=a[1];val q=x(a[2])
                if(a[0]=="ENTRY") FuturesEntryCommitment.AllocationEvent.Entry(id,q,x(a[3]))
                else FuturesEntryCommitment.AllocationEvent.Exit(id,q,if(a[3]=="-") null else a[3].split(':').associate { v->val p=v.split('=');p[0] to x(p[1]) })
            }
            if(fields[2]=="INVALID") {assertThrows(IllegalArgumentException::class.java){FuturesEntryCommitment.chronologicalExitBounds(events)};invalid++}
            else {
                val r=FuturesEntryCommitment.chronologicalExitBounds(events)
                assertEquals(x(fields[2]),r.minRelease);assertEquals(x(fields[3]),r.maxRelease)
                assertEquals(r,FuturesEntryCommitment.chronologicalExitBounds(events+events));valid++
            }
        }
        println("R99 rational chronological oracle valid=$valid invalid=$invalid")
        assertEquals(360,valid+invalid)
    }
    fun duplicateExchangeOrderOwnerLegacy()=useStore { st,p ->
        val l=FuturesEntryFinancialLedger(st)
        val first=scope().copy(quantity="1")
        val second=first.copy(clientId="C2")
        assertEquals("",l.record(first,listOf(trade(1)),"first"))
        assertTrue(l.proven(first))
        // A distinct trade ID does not make the same exchange order a new owner.
        assertEquals("ENTRY_TRADE_ACCOUNT_OR_OWNER_CHANGED",l.record(second,listOf(trade(2)),"second"))
        val restored=FuturesEntryFinancialLedger(FileStore(p))
        assertFalse(restored.proven(first));assertFalse(restored.proven(second))
        assertEquals("ENTRY_TRADE_ACCOUNT_OR_OWNER_CHANGED",restored.record(first,listOf(trade(1)),"first"))
    }
    fun duplicateExchangeOrderOwnerIncremental()=useStore { st,p ->
        val l=FuturesEntryFinancialLedger(st)
        val first=scope();val second=first.copy(clientId="C2")
        record(l,first,status="FILLED",qty="3",rows=listOf(trade(1,q="3")))
        assertTrue(l.proven(first))
        val b=record(l,second,status="FILLED",qty="3",rows=listOf(trade(2,q="3")))
        assertEquals("ENTRY_TRADE_ACCOUNT_OR_OWNER_CHANGED",b.blocker)
        val restored=FuturesEntryFinancialLedger(FileStore(p))
        assertFalse(restored.proven(first));assertFalse(restored.proven(second))
        assertEquals("ENTRY_TRADE_ACCOUNT_OR_OWNER_CHANGED",restored.incremental(first)!!.blocker)
        assertEquals("ENTRY_TRADE_ACCOUNT_OR_OWNER_CHANGED",record(restored,first,status="FILLED",qty="3",rows=listOf(trade(1,q="3"))).blocker)
    }
    fun durableResearchFenceBeforeFirstFill()=useStore { st,p ->
        val l=FuturesEntryFinancialLedger(st)
        assertFalse(l.researchFenceActive());assertNull(l.blocker(acc))
        l.enableResearchFence()
        val restored=FuturesEntryFinancialLedger(FileStore(p))
        assertTrue(restored.researchFenceActive())
        assertEquals("R96_EXACT_LEDGER_RESEARCH_NO_NEW_RISK",restored.blocker(acc))
        val original=st.readVersionedState("futures_entry_financial_research_fence_v1")
        restored.enableResearchFence()
        assertEquals(original,st.readVersionedState("futures_entry_financial_research_fence_v1"))
        assertNull(restored.snapshot().value)
    }
    fun idempotentReadCannotReturnStaleSuccess()=useStore { st,p ->
        val l=FuturesEntryFinancialLedger(st);val s=scope().copy(quantity="1")
        assertEquals("",l.record(s,listOf(trade(1)),"first"))
        st.afterVersionedRead={key ->
            if(key=="futures_entry_financial_ledger_v1") {
                st.afterVersionedRead=null
                val concurrent=FuturesEntryFinancialLedger(FileStore(p))
                assertEquals("ENTRY_TRADE_ID_CONFLICT",concurrent.record(s,listOf(trade(1,p="102")),"contradiction"))
            }
        }
        assertEquals("ENTRY_TRADE_ID_CONFLICT",l.record(s,listOf(trade(1)),"first"))
        assertFalse(l.proven(s))
    }
    fun corruptSnapshotFailsClosed()=useStore { st,p ->
        val l=FuturesEntryFinancialLedger(st);record(l);val path=p.resolve("futures_entry_financial_ledger_v1");Files.writeString(path,"2\nINVALID!")
        assertThrows(IllegalArgumentException::class.java){FuturesEntryFinancialLedger(FileStore(p)).blocker(acc)}
        assertEquals("2\nINVALID!",Files.readString(path))
    }
    fun legacyConflictDoesNotRewrite()=useStore { st,_ ->
        val l=FuturesEntryFinancialLedger(st);val old=scope().copy(quantity="1");l.begin(old);assertEquals("",l.record(old,listOf(trade(1)),"legacy"));assertTrue(l.proven(old));val a=record(l);assertNull(a.projection);assertNotNull(a.blocker);assertFalse(l.proven(old))
    }
}

fun main(){val test=RuntimeLedgerTest();val methods=RuntimeLedgerTest::class.java.declaredMethods.filter{java.lang.reflect.Modifier.isPublic(it.modifiers)&&it.parameterCount==0}.sortedBy{it.name};var fails=0;for(m in methods){try{m.invoke(test);println("PASS "+m.name)}catch(e:Throwable){fails++;println("FAIL "+m.name+" "+(e.cause?:e));(e.cause?:e).printStackTrace()}};println("TOTAL=${methods.size} FAIL=$fails");check(fails==0)}
