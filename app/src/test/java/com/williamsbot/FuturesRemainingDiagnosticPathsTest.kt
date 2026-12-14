package com.williamsbot

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Same coordinator and intercepted transport as the original Lifecycle
 * diagnostics, with an authoritative paired host store. The old tests are
 * unmodified. Nothing here creates real exchange or financial evidence. */
class FuturesRemainingDiagnosticPathsTest {
    private val key=SettlementFixture.key
    private fun plan(dir:NativeFuturesCampaignCoordinator.Direction) =
        NativeFuturesCampaignCoordinator.EntryPlan("BTCUSDT",dir,NativeFuturesCampaignCoordinator.EntryKind.STOP,
            "1",if(dir.name=="LONG")"101" else "99",if(dir.name=="LONG")"95" else "105",
            "W2E_DIAG_${dir.name}",0.002,leverage=2)
    private fun view(s:SettlementTestStore,e:CoordinatorTestExchange)=FuturesReservationJournal.capture(s,key,s.readState(key)!!,e.adapter().entryFinancialAccountFingerprint())
    private fun row(v:JSONArray,id:String)=(0 until v.length()).map{v.getJSONObject(it)}.single{it.optString("client_id")==id}
    private fun postCount(e:CoordinatorTestExchange)=e.posts("/fapi/v1/order")+e.posts("/fapi/v1/algoOrder")
    private fun mutation(r:okhttp3.Request)=r.method in setOf("POST","DELETE") && r.url.encodedPath in setOf("/fapi/v1/order","/fapi/v1/algoOrder","/fapi/v1/batchOrders")
    private fun verifyRejection(label:String,s:SettlementTestStore,e:CoordinatorTestExchange,result:JSONObject,id:String,before:Int) {
        val v=view(s,e);val r=row(v,id);val d=settlementRiskDecision(r,v)
        println("DIAGNOSTIC $label ${JSONObject().put("accepted",result.optBoolean("accepted")).put("safe_rejection",result.optBoolean("safe_rejection"))
            .put("error",result.optString("error")).put("settlement_status",result.optString("settlement_status"))
            .put("owner",id).put("order_status",r.optString("order_status")).put("dispatch_phase",r.optString("entry_dispatch_phase"))
            .put("receipt_kind",r.optJSONObject(FuturesCampaignSettlement.KEY)?.optJSONObject("proof")?.optString("kind")?:"")
            .put("paired_risk",d.state.name).put("unpaired_reserved",isEntryCampaignReserved(r)).put("reserve_rows",futuresCampaignRiskRows(r,v).size)
            .put("guarded_writes",s.successfulReleaseWrites).put("new_posts",postCount(e)-before)}")
        assertFalse(result.toString(),result.getBoolean("accepted"));assertTrue(result.getBoolean("safe_rejection"));assertFalse(result.getBoolean("order_mutation_attempted"))
        assertEquals(before,postCount(e));assertEquals("REJECTED",r.getString("order_status"));assertFalse(r.getBoolean("entry_submission_attempted"))
        assertEquals(result.getString("error"),r.getString("error"));assertTrue(isEntryCampaignReserved(r))
        assertEquals(SettlementRiskState.RELEASED,d.state);assertEquals(0,futuresCampaignRiskRows(r,v).size);assertEquals(1,s.successfulReleaseWrites)
    }
    private fun invalidMark(open:Boolean,fault:String) {
        val dir=NativeFuturesCampaignCoordinator.Direction.LONG;val s=SettlementTestStore();val e=CoordinatorTestExchange(dir,"SOLUSDT")
        val c=NativeFuturesCampaignCoordinator(s){e.adapter()};assertTrue(c.reconcile().getBoolean("ok"))
        val owner=plan(dir).copy(symbol="SOLUSDT",clientId="W2E_SOL_DIAG_OWNER");assertTrue(c.submitPendingEntry(owner).getBoolean("accepted"))
        if(open){e.fill();assertTrue(c.reconcile().getBoolean("ok"))}
        val v0=view(s,e);val ownerBefore=row(v0,owner.clientId).toString();val liveBefore=e.quantity
        val exchangeBefore=e.algos.mapValues{it.value.toString()};val postsBefore=postCount(e);val start=e.requests.size
        e.r88QuoteUniverse=BinanceUsdMFuturesTestnetAdapter.APPROVED_SYMBOLS.sorted();e.r88InvalidLtcMark=fault
        val candidate=plan(NativeFuturesCampaignCoordinator.Direction.SHORT).copy(symbol="LTCUSDT",clientId="W2E_LTC_DIAG")
        val result=c.submitPendingEntry(candidate)
        val requests=e.requests.drop(start);assertTrue(requests.any{it.method=="GET" && it.url.encodedPath=="/fapi/v1/premiumIndex"})
        assertFalse(requests.any(::mutation));verifyRejection("R90 open=$open fault=$fault",s,e,result,candidate.clientId,postsBefore)
        val v=view(s,e);val actual=row(v,owner.clientId);assertEquals(ownerBefore,actual.toString());assertTrue(isEntryCampaignReserved(actual,v))
        assertEquals(liveBefore,e.quantity,0.0);assertEquals(exchangeBefore,e.algos.mapValues{it.value.toString()})
    }
    @Test fun pendingEmptyMark()=invalidMark(false,"")
    @Test fun pendingNonNumericMark()=invalidMark(false,"not-a-number")
    @Test fun pendingNegativeMark()=invalidMark(false,"-1")
    @Test fun protectedEmptyMark()=invalidMark(true,"")
    @Test fun protectedNonNumericMark()=invalidMark(true,"not-a-number")
    @Test fun protectedNegativeMark()=invalidMark(true,"-1")
    @Test fun leaseTimePermissionRejectedBeforeTransport() {
        for(dir in NativeFuturesCampaignCoordinator.Direction.entries) {
            val now=System.currentTimeMillis();var permitted=true;val time=java.time.Instant.ofEpochMilli(now).atOffset(java.time.ZoneOffset.UTC)
            val start=(time.hour*60+time.minute+60)%1440;fun hhmm(m:Int)="%02d:%02d".format(m/60,m%60)
            val blocked=WilliamsEntryTimePolicy("UTC_WINDOW",hhmm(start),hhmm((start+1)%1440))
            val s=SettlementTestStore();val e=CoordinatorTestExchange(dir)
            val c=NativeFuturesCampaignCoordinator(s,clock={now}){BinanceUsdMFuturesTestnetAdapter("key","secret",e.client,beforeExposureTransport={permitted=false})}
            c.setEntryTimePolicyProvider{if(permitted) WilliamsEntryTimePolicy() else blocked};assertTrue(c.reconcile().getBoolean("ok"))
            val p=plan(dir);val result=c.submitPendingEntry(p);assertTrue(result.optString("error").contains("ENTRY_TIME_POLICY_BLOCKED_BEFORE_TRANSPORT"))
            verifyRejection("LEASE ${dir.name}",s,e,result,p.clientId,0)
        }
    }
    @Test fun halfMarginFailureNeverPostsAndProofRemainsSeparate() {
        for(dir in NativeFuturesCampaignCoordinator.Direction.entries) for(fault in listOf("OVER_HALF","MISSING_MARGIN","MODE_CONFLICT","CHANGED_READS","POSITION_CHANGED")) {
            val s=SettlementTestStore();val e=CoordinatorTestExchange(dir);val c=NativeFuturesCampaignCoordinator(s){e.adapter()};assertTrue(c.reconcile().getBoolean("ok"));var reads=0
            e.afterLeverage={e.accountTransform={a->when(fault){
                "OVER_HALF"->a.put("totalInitialMargin","5500")
                "MISSING_MARGIN"->a.apply{remove("totalInitialMargin")}
                "MODE_CONFLICT"->a.put("multiAssetsMargin","false")
                "POSITION_CHANGED"->a.put("positions",JSONArray().put(JSONObject().put("symbol","BTCUSDT").put("positionSide","BOTH").put("positionAmt","1").put("initialMargin","50").put("isolatedWallet","50").put("isolatedMargin","50").put("updateTime",100)))
                else->a.apply{if(++reads>1){put("totalWalletBalance","9900").put("totalMarginBalance","9900");getJSONArray("assets").getJSONObject(0).put("walletBalance","9900")}}
            }}}
            val p=plan(dir);val result=c.submitPendingEntry(p);assertTrue(result.toString(),result.optString("error").contains("FUTURES_HALF_MARGIN"))
            verifyRejection("HALF_MARGIN ${dir.name} $fault",s,e,result,p.clientId,0)
        }
    }
}
