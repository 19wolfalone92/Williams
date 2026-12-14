package com.williamsbot

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.math.BigDecimal

/** Host state-store model; it does not claim Android SQLite process-death parity. */
internal class SettlementTestStore : FuturesCampaignStateStore {
    private val values=mutableMapOf<String,FuturesStateSnapshot>()
    var fault=""; var successfulReleaseWrites=0
    override fun readState(key:String)=readVersionedState(key).value
    @Synchronized override fun readVersionedState(key:String)=values[key]?:FuturesStateSnapshot(null,0L)
    @Synchronized override fun readVersionedPair(journalKey:String,ledgerKey:String):FuturesStatePair =
        FuturesStatePair(readVersionedState(journalKey),readVersionedState(ledgerKey))
    @Synchronized override fun writeState(key:String,value:String):Boolean {
        val old=readVersionedState(key)
        if(key==SettlementFixture.key && !FuturesCampaignSettlement.journalWriteAllowed(old.value,value,old.revision!!)) return false
        values[key]=FuturesStateSnapshot(value,old.revision!!+1);return true
    }
    @Synchronized override fun compareAndSwapState(key:String,expected:FuturesStateSnapshot,value:String):FuturesStateSnapshot? {
        if(readVersionedState(key)!=expected) return null
        if(!writeState(key,value)) return null;return readVersionedState(key)
    }
    @Synchronized override fun compareAndSwapStateWithGuard(key:String,expected:FuturesStateSnapshot,value:String,
        guardKey:String,guard:FuturesStateSnapshot):FuturesStateSnapshot? {
        if(fault=="before") return null
        if(readVersionedState(key)!=expected || readVersionedState(guardKey)!=guard) return null
        if(key!=SettlementFixture.key || !FuturesCampaignSettlement.journalWriteAllowed(expected.value,value,expected.revision!!,
                if(guardKey==FUTURES_ENTRY_FINANCIAL_LEDGER_KEY) guard.revision else null)) return null
        values[key]=FuturesStateSnapshot(value,expected.revision+1);successfulReleaseWrites++
        if(fault=="after") error("simulated process death after commit")
        return readVersionedState(key)
    }
}
internal object SettlementFixture {
    const val key="futures_campaign_intents_v2"
    val account="a".repeat(64);val other="b".repeat(64)
    data class J(val rows:JSONArray,val owner:JSONObject,val child:JSONObject,val exit:JSONObject,val store:SettlementTestStore)
    fun row(role:String,id:String,order:String,q:String,planned:String,dir:String,gen:Long,status:String):JSONObject {
        val side=if(dir=="LONG")"BUY" else "SELL"
        return JSONObject().put("intent_role",role).put("client_id",id).put("entry_client_id",if(role=="ENTRY")"" else "owner")
            .put("symbol","BTCUSDT").put("direction",dir).put("kind","MARKET").put("created_at_ms",gen)
            .put("campaign_status","CLOSED_OR_STOPPED").put("order_status",status).put("exchange_status",status)
            .put("quantity",planned).put("executed_qty",q).put("actual_entry_order_id",order)
            .put("actual_entry_executed_qty",q).put("actual_entry_order_status",status).put("risk_pct",if(role=="ENTRY")0.0025 else 0.001)
            .put("risk_quote_usdt",if(role=="ENTRY")"12.5" else "5")
            .put("entry_fill_observation_receipt",JSONObject().put("symbol","BTCUSDT").put("side",side)
                .put("client_id",id).put("order_id",order).put("quantity",q).put("status",status))
    }
    fun trade(side:String,order:String,q:String):Map<String,String?> = linkedMapOf(
        "symbol" to "BTCUSDT","side" to side,"positionSide" to "BOTH","orderId" to order,
        "id" to (1000L+order.toLong()).toString(),"time" to "250","qty" to q,"price" to "100","commission" to "0.01",
        "commissionAsset" to "USDT","realizedPnl" to "0")
    fun seed(s:SettlementTestStore,row:JSONObject,exit:Boolean=false,acc:String=account) {
        val q=row.getString("executed_qty");if(q.toBigDecimal().signum()==0)return
        val side=if((row.getString("direction")=="LONG")!=exit)"BUY" else "SELL"
        val order=row.getString(if(exit)"exchange_order_id" else "actual_entry_order_id")
        val scope=FuturesEntryFinancialLedger.Scope(acc,"BTCUSDT",side,row.getString("client_id"),order,q)
        check(FuturesEntryFinancialLedger(s).record(scope,listOf(trade(side,order,q)),"synthetic-page-$order")=="")
    }
    fun addExit(rows:JSONArray,dir:String,id:String,order:String,q:String,planned:String,before:String,gen:Long,status:String="FILLED",partial:Boolean=false):JSONObject {
        val x=JSONObject().put("intent_role","EXIT").put("kind","MARKET_REDUCE_ONLY").put("client_id",id)
            .put("entry_client_id","owner").put("symbol","BTCUSDT").put("direction",dir).put("created_at_ms",gen)
            .put("quantity",planned).put("position_before_qty",before).put("partial_reduction",partial)
            .put("exit_financial_account",account).put("exchange_status","SUBMISSION_UNKNOWN")
        rows.put(x)
        val signed=JSONObject().put("symbol","BTCUSDT").put("clientOrderId",id).put("side",if(dir=="LONG")"SELL" else "BUY")
            .put("orderId",order).put("status",status).put("executedQty",q).put("origQty",planned).put("positionSide","BOTH").put("type","MARKET").put("reduceOnly",true)
        val receipt=FuturesExitFinancialProof.signedReceipt(rows,x,signed,account)
        x.put("exit_financial_receipt",receipt).put("executed_qty",q).put("exchange_order_id",order).put("order_status",status)
            .put("exchange_status",if(status=="FILLED")"EXIT_CONFIRMED" else "EXIT_TERMINAL_POSITION_OPEN")
        return x
    }
    fun fixture(dir:String="LONG",childQ:String="0.5",partial:Boolean=false,zeroExit:Boolean=false,seedExit:Boolean=true):J {
        val s=SettlementTestStore();val parent=row("ENTRY","owner","40","1","1",dir,100,"FILLED")
        val child=row("ADD_ON","child","41",childQ,"0.5",dir,150,if(childQ=="0.5")"FILLED" else "CANCELED")
        if(childQ=="0") {
            val order=JSONObject().put("symbol","BTCUSDT").put("clientOrderId","child").put("side",if(dir=="LONG")"BUY" else "SELL")
                .put("positionSide","BOTH").put("status","CANCELED").put("executedQty","0").put("origQty","0.5").put("orderId","41").put("type","MARKET").put("reduceOnly",false)
            child.put("settlement_zero_entry_proof_v1",checkNotNull(FuturesCampaignSettlement.zeroEntryProof(child,order,account)))
        }
        val rows=JSONArray().put(parent).put(child);val total=BigDecimal.ONE+childQ.toBigDecimal()
        seed(s,parent);seed(s,child)
        if(partial) { val x=addExit(rows,dir,"trim","42","0.25","0.25",total.toPlainString(),180,partial=true);seed(s,x,true) }
        val remaining=(total-if(partial)BigDecimal("0.25") else BigDecimal.ZERO).toPlainString()
        val x=addExit(rows,dir,"exit","43",if(zeroExit)"0" else remaining,remaining,remaining,200,if(zeroExit)"CANCELED" else "FILLED")
        if(seedExit)seed(s,x,true)
        s.writeState(key,rows.toString());return J(rows,parent,child,x,s)
    }
    fun flat(amount:String="0",symbol:String="BTCUSDT",side:String="BOTH")=JSONArray().put(JSONObject().put("symbol",symbol).put("positionSide",side).put("positionAmt",amount))
    fun latest(s:SettlementTestStore)=FuturesReservationJournal.capture(s,key,s.readState(key)!!,account)
    fun save(j:J){j.store.writeState(key,j.rows.toString())}
    fun settle(j:J,accountValue:String=account,positions:JSONArray=flat(),expected:FuturesStateSnapshot=j.store.readVersionedState(key),
        observedAt:Long=310,clockValue:Long=300,hook:()->Unit={}):String? {
        var ticks=clockValue
        return FuturesCampaignSettlement.commit(j.store,key,expected,"owner",accountValue,
            proven={FuturesEntryFinancialLedger(j.store).proven(it)},clock={ticks.also {ticks+=20}},signedFlatAfterProof={
                hook();FuturesCampaignSettlement.FlatObservation(accountValue,JSONArray(),JSONArray(),positions,observedAt,observedAt+1)
            })
    }
    fun retained(s:SettlementTestStore):Int {val all=latest(s);return futuresCampaignRiskRows(all.getJSONObject(0),all).size}
}
class FuturesCampaignSettlementTest {
    private val f=SettlementFixture
    private fun unchanged(j:SettlementFixture.J,block:()->String?) {
        val old=j.store.readVersionedState(f.key);assertNotNull(block());assertEquals(old,j.store.readVersionedState(f.key));assertEquals(2,f.retained(j.store));assertEquals(0,j.store.successfulReleaseWrites)
    }
    @Test fun terminalLifecycleCrashRetainsOwnerAndChildLong(){val j=f.fixture();assertEquals(2,f.retained(j.store))}
    @Test fun terminalLifecycleCrashRetainsOwnerAndChildShort(){val j=f.fixture("SHORT");assertEquals(2,f.retained(j.store))}
    @Test fun qualifiedLongOneAtomicReceipt(){val j=f.fixture();assertNull(f.settle(j));assertEquals(0,f.retained(j.store));assertEquals(1,j.store.successfulReleaseWrites)}
    @Test fun qualifiedShortOneAtomicReceipt(){val j=f.fixture("SHORT");assertNull(f.settle(j));assertEquals(0,f.retained(j.store));assertEquals(1,j.store.successfulReleaseWrites)}
    @Test fun crashBeforeCasLeavesAllObligations(){val j=f.fixture();j.store.fault="before";unchanged(j){f.settle(j)};j.store.fault="";assertNull(f.settle(j));assertEquals(0,f.retained(j.store))}
    @Test fun crashAfterCasRestartNoSecondRelease(){val j=f.fixture();j.store.fault="after";assertNotNull(f.settle(j));assertEquals(0,f.retained(j.store));j.store.fault="";val v=j.store.readVersionedState(f.key);assertNull(f.settle(j));assertEquals(v,j.store.readVersionedState(f.key));assertEquals(1,j.store.successfulReleaseWrites)}
    @Test fun duplicateReceiptIsNoOp(){val j=f.fixture();assertNull(f.settle(j));val v=j.store.readVersionedState(f.key);assertNull(f.settle(j));assertEquals(v,j.store.readVersionedState(f.key));assertEquals(1,j.store.successfulReleaseWrites)}
    @Test fun noExitPageRetains(){val j=f.fixture(seedExit=false);unchanged(j){f.settle(j)}}
    @Test fun terminalZeroWithoutFlatRetains(){val j=f.fixture(zeroExit=true);unchanged(j){f.settle(j,positions=JSONArray())}}
    @Test fun terminalZeroEvenWithFlatNotRelease(){val j=f.fixture(zeroExit=true);unchanged(j){f.settle(j)}}
    @Test fun nonzeroPositionRetains(){val j=f.fixture();unchanged(j){f.settle(j,positions=f.flat("0.1"))}}
    @Test fun missingPositionRowRetains(){val j=f.fixture();unchanged(j){f.settle(j,positions=JSONArray())}}
    @Test fun foreignAccountRetains(){val j=f.fixture();unchanged(j){f.settle(j,accountValue=f.other)}}
    @Test fun wrongChildSymbolRetains(){val j=f.fixture();j.child.put("symbol","ETHUSDT");f.save(j);unchanged(j){f.settle(j)}}
    @Test fun wrongChildGenerationRetains(){val j=f.fixture();j.child.put("created_at_ms",99L);f.save(j);unchanged(j){f.settle(j)}}
    @Test fun childDuplicateIdentityRetains(){val j=f.fixture();j.rows.put(JSONObject(j.child.toString()));f.save(j);assertNotNull(f.settle(j));assertEquals(3,f.retained(j.store))}
    @Test fun wrongExitIdentityRetains(){val j=f.fixture();j.exit.getJSONObject("exit_financial_receipt").put("entry_created_at_ms",99L);f.save(j);unchanged(j){f.settle(j)}}
    @Test fun partialChildThenFullExit(){val j=f.fixture(childQ="0.2");assertNull(f.settle(j));assertEquals(0,f.retained(j.store))}
    @Test fun priorTrimThenFullExit(){val j=f.fixture(partial=true);assertNull(f.settle(j));assertEquals(0,f.retained(j.store))}
    @Test fun partialReductionOnlyDoesNotRelease(){val j=f.fixture(partial=true);j.rows.remove(j.rows.length()-1);f.save(j);unchanged(j){f.settle(j)}}
    @Test fun validZeroChildSeparateProof(){val j=f.fixture(childQ="0");assertNull(f.settle(j));assertEquals(0,f.retained(j.store))}
    @Test fun zeroChildWithoutOwnProofRetains(){val j=f.fixture(childQ="0");j.child.remove("settlement_zero_entry_proof_v1");f.save(j);unchanged(j){f.settle(j)}}
    @Test fun childUnknownAfterReleaseReinstatesReservation(){val j=f.fixture();assertNull(f.settle(j));val rows=f.latest(j.store);rows.getJSONObject(1).put("entry_fill_observation_blocker","LATE_FILL_UNKNOWN");j.store.writeState(f.key,rows.toString());assertEquals(2,f.retained(j.store));assertNotNull(f.settle(j));assertEquals(1,j.store.successfulReleaseWrites)}
    @Test fun lateAdditionalChildAfterReleaseInvalidatesReceipt(){val j=f.fixture();assertNull(f.settle(j));val rows=f.latest(j.store);rows.put(f.row("ADD_ON","late","44","0.1","0.1","LONG",175,"FILLED"));j.store.writeState(f.key,rows.toString());assertEquals(3,f.retained(j.store));assertNotNull(f.settle(j));assertEquals(1,j.store.successfulReleaseWrites)}
    @Test fun lateExitConflictRetains(){val j=f.fixture();assertNull(f.settle(j));val rows=f.latest(j.store);rows.getJSONObject(2).put("exit_financial_observation_blocker","LATE_CONFLICT");j.store.writeState(f.key,rows.toString());assertEquals(2,f.retained(j.store));assertNotNull(f.settle(j))}
    @Test fun ledgerRevisionChangesDuringReadBlocksCas(){val j=f.fixture();val old=j.store.readVersionedState(f.key);assertNotNull(f.settle(j,hook={val k=FUTURES_ENTRY_FINANCIAL_LEDGER_KEY;j.store.writeState(k,j.store.readState(k)!!)}));assertEquals(old,j.store.readVersionedState(f.key));assertEquals(2,f.retained(j.store))}
    @Test fun journalRevisionChangesDuringReadBlocksCas(){val j=f.fixture();assertNotNull(f.settle(j,hook={j.store.writeState(f.key,j.store.readState(f.key)!!)}));assertEquals(2,f.retained(j.store));assertEquals(0,j.store.successfulReleaseWrites)}
    @Test fun legacyTerminalCannotBeAssumedReleased(){val j=f.fixture();j.owner.remove("entry_fill_observation_receipt");f.save(j);unchanged(j){f.settle(j)}}
    @Test fun newOwnerBeforeProofBlocksOldAttribution(){val j=f.fixture();j.rows.put(f.row("ENTRY","new","44","1","1","LONG",250,"FILLED"));f.save(j);unchanged(j){f.settle(j)}}
    @Test fun laterOwnerDoesNotRevokePreviouslyCommittedReceipt(){val j=f.fixture();assertNull(f.settle(j));val rows=f.latest(j.store);rows.put(f.row("ENTRY","new","44","1","1","LONG",400,"FILLED"));j.store.writeState(f.key,rows.toString());assertEquals(0,f.retained(j.store));assertNull(f.settle(j));assertEquals(1,j.store.successfulReleaseWrites)}
    @Test fun timeReversalRetains(){val j=f.fixture();unchanged(j){f.settle(j,observedAt=299)}}
    @Test fun sameMsOrderedLocalCallAllowed(){val j=f.fixture();assertNull(f.settle(j,observedAt=300));assertEquals(0,f.retained(j.store))}
    @Test fun duplicatePositionIdentityRetains(){val j=f.fixture();val a=f.flat();a.put(a.getJSONObject(0));unchanged(j){f.settle(j,positions=a)}}
    @Test fun malformedSideRetains(){val j=f.fixture();unchanged(j){f.settle(j,positions=f.flat(side="LONG"))}}
    @Test fun settledRowsDoNotReserveChildSeparately(){val j=f.fixture();assertNull(f.settle(j));val a=f.latest(j.store);assertFalse(isEntryCampaignReserved(a.getJSONObject(0),a));assertFalse(isEntryCampaignReserved(a.getJSONObject(1),a));assertFalse(isEntryCampaignReserved(a.getJSONObject(2),a))}
    @Test fun receiptWrongGenerationInvalidatesAndWriteRejected(){val j=f.fixture();assertNull(f.settle(j));val rows=f.latest(j.store);rows.getJSONObject(0).getJSONObject(FuturesCampaignSettlement.KEY).put("generation",99);assertEquals(2,futuresCampaignRiskRows(rows.getJSONObject(0),rows).size);assertFalse(j.store.writeState(f.key,rows.toString()));assertEquals(0,f.retained(j.store))}
    @Test fun staleJournalCannotEraseCommittedReceipt(){val j=f.fixture();val old=j.store.readState(f.key)!!;assertNull(f.settle(j));val committed=j.store.readVersionedState(f.key);assertFalse(j.store.writeState(f.key,old));assertEquals(committed,j.store.readVersionedState(f.key));assertEquals(1,j.store.successfulReleaseWrites)}
    @Test fun staleWriteCannotRestoreValidityAfterLateConflict(){val j=f.fixture();assertNull(f.settle(j));val committed=j.store.readState(f.key)!!;val rows=f.latest(j.store);rows.getJSONObject(1).put("entry_fill_observation_blocker","LATE_FILL_UNKNOWN");assertTrue(j.store.writeState(f.key,rows.toString()));assertEquals(2,f.retained(j.store));assertFalse(j.store.writeState(f.key,committed));assertEquals(2,f.retained(j.store))}
    @Test fun ordinaryWriteCannotInstallNewReceipt(){val j=f.fixture();val target=f.fixture();assertNull(f.settle(j));assertFalse(target.store.writeState(f.key,j.store.readState(f.key)!!));assertEquals(2,f.retained(target.store))}
    @Test fun ordinaryWriteCannotDropOwnerWithReceipt(){val j=f.fixture();assertNull(f.settle(j));val rows=f.latest(j.store);rows.remove(0);assertFalse(j.store.writeState(f.key,rows.toString()));assertEquals(0,f.retained(j.store))}
    @Test fun benignRefreshDoesNotReReserve(){val j=f.fixture();assertNull(f.settle(j));val rows=f.latest(j.store);rows.getJSONObject(0).put("last_reconciled_ms",400).put("closed_observed_at_ms",400);rows.getJSONObject(2).put("historical_flat_proof_preserved",true);assertTrue(j.store.writeState(f.key,rows.toString()));assertEquals(0,f.retained(j.store))}
    @Test fun priorTrimInconsistentPositionBeforeRetains(){val j=f.fixture(partial=true);j.rows.getJSONObject(2).put("position_before_qty","0.3");f.save(j);unchanged(j){f.settle(j)}}
    @Test fun directOrderStatusDisagreesRetains(){val j=f.fixture(childQ="0.2");j.child.put("order_status","FILLED");f.save(j);unchanged(j){f.settle(j)}}
    @Test fun conditionalActualIdentityQualified(){val j=f.fixture();j.child.put("kind","STOP").put("order_status","FINISHED").put("conditional_parent_status","FINISHED").put("conditional_actual_order_id","41");j.child.getJSONObject("entry_fill_observation_receipt").put("client_id","actual-child");f.save(j);assertNull(f.settle(j));assertEquals(0,f.retained(j.store))}
    @Test fun conditionalMissingParentActualIdentityRetains(){val j=f.fixture();j.child.put("kind","STOP").put("order_status","FINISHED").put("conditional_parent_status","FINISHED");f.save(j);unchanged(j){f.settle(j)}}
    @Test fun unguardedLegacyStoreCannotCertify(){val j=f.fixture();val legacy=object:FuturesCampaignStateStore {override fun readState(key:String)=j.store.readState(key);override fun writeState(key:String,value:String)=j.store.writeState(key,value);override fun readVersionedState(key:String)=j.store.readVersionedState(key)};val reason=FuturesCampaignSettlement.commit(legacy,f.key,legacy.readVersionedState(f.key),"owner",f.account,{FuturesEntryFinancialLedger(j.store).proven(it)},{310L},{FuturesCampaignSettlement.FlatObservation(f.account,JSONArray(),JSONArray(),f.flat(),310,310)});assertNotNull(reason);assertEquals(2,f.retained(j.store))}

}
