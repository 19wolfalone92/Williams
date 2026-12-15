package com.williamsbot

import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.MediaType.Companion.toMediaType
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.Ignore
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

private typealias Exchange = CoordinatorTestExchange

// R90: only test-side projections/classifiers; no production dependency.
private val r90StopFields=setOf("algoId","clientAlgoId","symbol","side","triggerPrice","quantity",
    "closePosition","algoStatus","reduceOnly","orderType","positionSide","workingType","priceProtect","actualOrderId")
private val r90CampaignFields=setOf("client_id","symbol","direction","campaign_status","order_status",
    "protection_status","protection_client_id","protective_stop","initial_protective_stop",
    "previous_protection_client_id","previous_protective_stop","quantity","entry_price","confirmed_position_qty",
    "risk_quote_usdt","risk_pct","executed_qty")
private fun r90StopDifferences(before:Map<String,Any>,after:Map<String,Any>):Set<String> =
    (before.keys+after.keys).filter { before.containsKey(it)!=after.containsKey(it) || before[it]!=after[it] }.toSet()
private fun r90OrderMutation(method:String,path:String):Boolean =
    method.uppercase(java.util.Locale.US) in setOf("POST","DELETE") &&
        path in setOf("/fapi/v1/order","/fapi/v1/algoOrder","/fapi/v1/batchOrders")
private fun <T> r90AttemptSuffix(prefix:List<T>,observed:List<T>,all:List<T>):List<T> {
    val before=prefix.size
    check(all.take(before)==prefix) { "setup prefix changed" }
    val suffix=all.drop(before)
    check(suffix==observed && all.size==before+observed.size) { "LTC-only suffix differs from interceptor trace" }
    return suffix
}

/** Real coordinator + real signed transport; only persistence/network peers are modeled. */
class NativeFuturesCoordinatorLifecycleTest {
    /**
     * DIAG11: the user manually placed a CONTRACT_PRICE stop on a bot-generated
     * position. The handoff must FIRST confirm a new MARK_PRICE stop on Demo,
     * THEN remove only the exact manual stop, and never open an ENTRY.
     */
    @Test fun signedReversedHistoricPositionCanAutoEnrollStopOnlyButNeverClaimEntry() {
        var timestamp=System.currentTimeMillis()
        val journal=Journal()
        val (coordinator,exchange)=open(NativeFuturesCampaignCoordinator.Direction.LONG,
            journal=journal,clock={timestamp})
        val oldCampaign=coordinator.intentsSnapshot().toString()
        exchange.quantity = -exchange.quantity
        exchange.mark=98.0
        // The former LONG SL is no longer exchange-open; it may remain in
        // historical journal, but must not count as current SHORT protection.
        exchange.algos.clear()
        exchange.adapter().placeProtectiveStop("BTCUSDT","SHORT","105","MANUAL_SHORT_STOP")
        val stopPosts=exchange.posts("/fapi/v1/algoOrder")
        val reconciliation=coordinator.reconcile()
        assertFalse(reconciliation.getBoolean("ok"))
        val proof=reconciliation.getJSONArray("exchange_protection_observations")
            .getJSONObject(0)
        assertEquals("REVERSED_CAMPAIGN_QUARANTINE",proof.getString("management_mode"))
        assertEquals("EXTERNAL_PROTECTED",proof.getString("stop_proof"))
        val signedPosition=exchange.positions().getJSONObject(0)
        assertNull(autonomousRecoveredStopCandidateBlocker(signedPosition,proof,timestamp))
        val first=coordinator.enrollAutonomousRecoveredStopOnly(
            "BTCUSDT","SHORT","1",exchange.entry.toString(),"105")
        assertEquals(first.toString(),"WAIT_SECOND_SIGNED_SNAPSHOT",first.getString("status"))
        timestamp+=31_000L
        val second=coordinator.enrollAutonomousRecoveredStopOnly(
            "BTCUSDT","SHORT","1",exchange.entry.toString(),"105")
        assertEquals(second.toString(),"AUTONOMOUS_STOP_ONLY_ACTIVATED",second.getString("status"))
        val supervisor=coordinator.operatorSupervisionsSnapshot().getJSONObject(0)
        assertEquals("AUTO_VERIFIED_STOP_ONLY",supervisor.getString("mode"))
        assertFalse(supervisor.getBoolean("strategy_ownership_verified"))
        assertFalse(supervisor.getBoolean("market_close_authorized"))
        assertFalse(supervisor.getBoolean("add_on_authorized"))
        assertEquals(oldCampaign,coordinator.intentsSnapshot().toString())
        assertEquals(stopPosts,exchange.posts("/fapi/v1/algoOrder"))
        assertEquals(0,exchange.posts("/fapi/v1/order"))
        assertFalse(coordinator.status().getBoolean("ready_for_new_entry"))
    }

    @Test fun manualPriceProtectedStopHandoffCompletesProtectiveFirstForLongAndShort() {
        for(direction in NativeFuturesCampaignCoordinator.Direction.entries) {
            val exchange=Exchange(direction,"ETHUSDT")
            exchange.quantity=if(direction.name=="LONG") 0.463 else -0.463
            exchange.entry=1641.32
            exchange.mark=if(direction.name=="LONG") 1712.46 else 1600.0
            exchange.contract=exchange.mark
            val manual=JSONObject().put("symbol","ETHUSDT").put("algoId","77")
                .put("clientAlgoId","MANUAL_USER_STOP_77")
                .put("algoType","CONDITIONAL").put("orderType","STOP_MARKET")
                .put("algoStatus","NEW").put("side",if(direction.name=="LONG") "SELL" else "BUY")
                .put("positionSide","BOTH").put("workingType","CONTRACT_PRICE")
                .put("triggerPrice","1648.34").put("quantity","0.463")
                .put("reduceOnly",true).put("closePosition",false)
                .put("priceProtect",true).put("actualOrderId","")
            exchange.algos["77"]=manual
            val journal=Journal()
            val handoff=FuturesPriceProtectedStopHandoff(exchange.adapter(),journal,System::currentTimeMillis,"mock-demo-account-key-fingerprint")
            val writes=mutableListOf<String>()
            journal.afterWrite={ key,value ->
                if(key.startsWith("manual_price_protected_stop_handoff_v1_")) writes.add(value)
            }
            val result=handoff.advance("ETHUSDT")
            assertEquals(result.toString(),"NEW_UNRESTRICTED_MARK_PRICE_STOP_SIGNED_CONFIRMED",
                result.getString("status"))
            assertTrue(result.getBoolean("signed_exchange_verified"))
            val new=exchange.algos.values.single { it.optString("algoStatus")=="NEW" }
            assertEquals("MARK_PRICE",new.getString("workingType"))
            assertFalse(new.getBoolean("priceProtect"))
            assertTrue(new.getBoolean("closePosition"))
            assertEquals("1648.34",new.getString("triggerPrice"))
            assertEquals("CANCELED",manual.getString("algoStatus"))
            val firstPosts=exchange.requests.filter {
                it.url.encodedPath=="/fapi/v1/algoOrder" && it.method=="POST"
            }
            assertEquals(1,firstPosts.size)
            val cancelIndex=exchange.requests.indexOfFirst {
                it.url.encodedPath=="/fapi/v1/algoOrder" && it.method=="DELETE"
            }
            val newPostIndex=exchange.requests.indexOfFirst {
                it.url.encodedPath=="/fapi/v1/algoOrder" && it.method=="POST"
            }
            assertTrue(cancelIndex>newPostIndex)
            assertTrue(writes.any { JSONObject(it).optString("phase")=="POST_OUTCOME_UNKNOWN" })
            assertTrue(writes.any { JSONObject(it).optString("phase")=="NEW_STOP_CONFIRMED" })
            assertEquals("DONE",JSONObject(journal.readState(
                "manual_price_protected_stop_handoff_v1_ETHUSDT")).getString("phase"))
            assertEquals("ALREADY_EXCHANGE_PROTECTED",handoff.advance("ETHUSDT").getString("status"))
            assertEquals(1,exchange.posts("/fapi/v1/algoOrder"))
            assertEquals(0,exchange.posts("/fapi/v1/order"))
        }
    }

    @Test fun manualStopHandoffLostPostReplyResumesBySignedGETWithoutSecondPost() {
        val exchange=Exchange(NativeFuturesCampaignCoordinator.Direction.LONG,"ETHUSDT")
        exchange.quantity=0.463;exchange.entry=1641.32;exchange.mark=1712.46
        exchange.contract=1712.46
        val manual=JSONObject().put("symbol","ETHUSDT").put("algoId","77")
            .put("clientAlgoId","MANUAL_STOP_77").put("algoType","CONDITIONAL")
            .put("orderType","STOP_MARKET").put("algoStatus","NEW").put("side","SELL")
            .put("positionSide","BOTH").put("workingType","CONTRACT_PRICE")
            .put("triggerPrice","1648.34").put("quantity","0.463")
            .put("reduceOnly",true).put("closePosition",false)
            .put("priceProtect",true).put("actualOrderId","")
        exchange.algos["77"]=manual
        exchange.loseProtectionReply=true
        val journal=Journal()
        val first=FuturesPriceProtectedStopHandoff(
            exchange.adapter(),journal,System::currentTimeMillis,
            "mock-demo-account-key-fingerprint").advance("ETHUSDT")
        assertEquals("STOP_POST_UNCONFIRMED_MANUAL_STOP_PRESERVED",first.getString("status"))
        assertEquals("NEW",manual.getString("algoStatus"))
        assertEquals(1,exchange.posts("/fapi/v1/algoOrder"))
        exchange.loseProtectionReply=false
        val recovered=FuturesPriceProtectedStopHandoff(
            exchange.adapter(),journal,System::currentTimeMillis,
            "mock-demo-account-key-fingerprint").advance("ETHUSDT")
        assertEquals(recovered.toString(),"NEW_UNRESTRICTED_MARK_PRICE_STOP_SIGNED_CONFIRMED",
            recovered.getString("status"))
        assertEquals(1,exchange.posts("/fapi/v1/algoOrder"))
        assertEquals("CANCELED",manual.getString("algoStatus"))
    }

    @Test fun manualStopHandoffNoBlindDuplicateOnMissingPostAndChangedPosition() {
        val exchange=Exchange(NativeFuturesCampaignCoordinator.Direction.LONG,"ETHUSDT")
        exchange.quantity=0.463;exchange.entry=1641.32;exchange.mark=1712.46
        exchange.contract=1712.46
        val manual=JSONObject().put("symbol","ETHUSDT").put("algoId","77")
            .put("clientAlgoId","MANUAL_STOP_77").put("algoType","CONDITIONAL")
            .put("orderType","STOP_MARKET").put("algoStatus","NEW").put("side","SELL")
            .put("positionSide","BOTH").put("workingType","CONTRACT_PRICE")
            .put("triggerPrice","1648.34").put("quantity","0.463")
            .put("reduceOnly",true).put("closePosition",false)
            .put("priceProtect",true).put("actualOrderId","")
        exchange.algos["77"]=manual
        exchange.loseProtectionReply=true
        exchange.afterAlgoMutation={ request,row ->
            if(request.method=="POST" && row.optString("clientAlgoId").startsWith("W2H_"))
                exchange.algos.remove(row.getString("algoId"))
        }
        val journal=Journal()
        val handoff=FuturesPriceProtectedStopHandoff(exchange.adapter(),journal,System::currentTimeMillis,"mock-demo-account-key-fingerprint")
        assertEquals("STOP_POST_UNCONFIRMED_MANUAL_STOP_PRESERVED",
            handoff.advance("ETHUSDT").getString("status"))
        exchange.loseProtectionReply=false
        exchange.afterAlgoMutation=null
        assertEquals("POST_OUTCOME_UNKNOWN_SIGNED_GET_RETRY_ONLY",
            handoff.advance("ETHUSDT").getString("status"))
        assertEquals(1,exchange.posts("/fapi/v1/algoOrder"))
        assertEquals("NEW",manual.getString("algoStatus"))
        exchange.quantity=0.462
        assertEquals("SIGNED_POSITION_CHANGED_NO_MUTATION",
            handoff.advance("ETHUSDT").getString("status"))
        assertEquals(1,exchange.posts("/fapi/v1/algoOrder"))
        assertEquals(0,exchange.requests.count { it.method=="DELETE" })
    }

    @Test fun manualStopHandoffPrePostSignedOrderDriftBlocksAnyProtectiveMutation() {
        val exchange=Exchange(NativeFuturesCampaignCoordinator.Direction.LONG,"ETHUSDT")
        exchange.quantity=0.463;exchange.entry=1641.32;exchange.mark=1712.46
        exchange.contract=1712.46
        val manual=JSONObject().put("symbol","ETHUSDT").put("algoId","77")
            .put("clientAlgoId","MANUAL_STOP_77").put("algoType","CONDITIONAL")
            .put("orderType","STOP_MARKET").put("algoStatus","NEW").put("side","SELL")
            .put("positionSide","BOTH").put("workingType","CONTRACT_PRICE")
            .put("triggerPrice","1648.34").put("quantity","0.463")
            .put("reduceOnly",true).put("closePosition",false)
            .put("priceProtect",true).put("actualOrderId","")
        exchange.algos["77"]=manual
        var scopedSignedReads=0
        exchange.beforeRequest={ request,_ ->
            if(request.method=="GET" && request.url.encodedPath=="/fapi/v1/openAlgoOrders" &&
                request.url.queryParameter("symbol")=="ETHUSDT" && ++scopedSignedReads==2) {
                // Second signed pre-POST read catches newly appeared foreign order.
                exchange.algos["78"]=JSONObject(manual.toString())
                    .put("algoId","78").put("clientAlgoId","CONCURRENT_FOREIGN_STOP")
            }
        }
        val result=FuturesPriceProtectedStopHandoff(
            exchange.adapter(),Journal(),System::currentTimeMillis,
            "mock-demo-account-key-fingerprint").advance("ETHUSDT")
        assertEquals(result.toString(),"SIGNED_STOP_OR_POSITION_DRIFTED_BEFORE_POST",
            result.getString("status"))
        assertEquals(0,exchange.posts("/fapi/v1/algoOrder"))
        assertEquals(0,exchange.requests.count { it.method=="DELETE" })
        assertEquals("NEW",manual.getString("algoStatus"))
    }

    @Test fun auditP0SameDirectionUnownedSignedManualStopIsDiscoverableWithoutHistoricalReversal() {
        val exchange=Exchange(NativeFuturesCampaignCoordinator.Direction.LONG,"ETHUSDT")
        exchange.quantity=0.463;exchange.entry=1641.32;exchange.mark=1712.46
        exchange.contract=1712.46
        exchange.algos["77"]=JSONObject().put("symbol","ETHUSDT")
            .put("algoId","77").put("clientAlgoId","MANUAL_STOP_77")
            .put("algoType","CONDITIONAL").put("orderType","STOP_MARKET")
            .put("algoStatus","NEW").put("side","SELL").put("positionSide","BOTH")
            .put("workingType","CONTRACT_PRICE").put("triggerPrice","1648.34")
            .put("quantity","0.463").put("reduceOnly",true)
            .put("closePosition",false).put("priceProtect",true).put("actualOrderId","")
        val coordinator=NativeFuturesCampaignCoordinator(Journal()) { exchange.adapter() }
        coordinator.reconcile()
        assertTrue("A signed manual STOP cannot depend on an old reversed Williams campaign",
            coordinator.manualPriceProtectedStopHandoffCandidates().contains("ETHUSDT"))
        assertEquals(0,exchange.posts("/fapi/v1/algoOrder"))
    }

    @Test fun auditP0DoneHandoffCanRearmLaterDifferentSignedPositionSameSymbol() {
        val exchange=Exchange(NativeFuturesCampaignCoordinator.Direction.LONG,"ETHUSDT")
        exchange.quantity=0.463;exchange.entry=1641.32;exchange.mark=1712.46
        exchange.contract=1712.46
        fun old(id:String,qty:String)=JSONObject().put("symbol","ETHUSDT")
            .put("algoId",id).put("clientAlgoId","MANUAL_STOP_$id")
            .put("algoType","CONDITIONAL").put("orderType","STOP_MARKET")
            .put("algoStatus","NEW").put("side","SELL").put("positionSide","BOTH")
            .put("workingType","CONTRACT_PRICE").put("triggerPrice","1648.34")
            .put("quantity",qty).put("reduceOnly",true)
            .put("closePosition",false).put("priceProtect",true).put("actualOrderId","")
        exchange.algos["77"]=old("77","0.463")
        val journal=Journal()
        val handoff=FuturesPriceProtectedStopHandoff(
            exchange.adapter(),journal,System::currentTimeMillis,"test-account")
        assertEquals("NEW_UNRESTRICTED_MARK_PRICE_STOP_SIGNED_CONFIRMED",
            handoff.advance("ETHUSDT").getString("status"))
        val firstRecord=JSONObject(journal.readState(
            "manual_price_protected_stop_handoff_v1_ETHUSDT"))
        assertEquals("DONE",firstRecord.getString("phase"))
        exchange.quantity=0.5
        exchange.entry=1625.0
        exchange.algos.clear()
        exchange.algos["88"]=old("88","0.5")
        val later=handoff.advance("ETHUSDT")
        assertEquals(later.toString(),"NEW_UNRESTRICTED_MARK_PRICE_STOP_SIGNED_CONFIRMED",
            later.getString("status"))
        assertEquals(2,exchange.posts("/fapi/v1/algoOrder"))
        assertEquals("DONE",JSONObject(journal.readState(
            "manual_price_protected_stop_handoff_v1_ETHUSDT")).getString("phase"))
        assertTrue("Original DONE journal must be archived, not overwritten without evidence",
            journal.readState("manual_price_protected_stop_handoff_archive_v1_ETHUSDT_77") != null)
    }

    @Test fun auditP0ManualStopWithSpawnedChildCannotBeMigrated() {
        val exchange=Exchange(NativeFuturesCampaignCoordinator.Direction.LONG,"ETHUSDT")
        exchange.quantity=0.463;exchange.entry=1641.32;exchange.mark=1712.46
        exchange.contract=1712.46
        exchange.algos["77"]=JSONObject().put("symbol","ETHUSDT")
            .put("algoId","77").put("clientAlgoId","MANUAL_STOP_77")
            .put("algoType","CONDITIONAL").put("orderType","STOP_MARKET")
            .put("algoStatus","NEW").put("side","SELL").put("positionSide","BOTH")
            .put("workingType","CONTRACT_PRICE").put("triggerPrice","1648.34")
            .put("quantity","0.463").put("reduceOnly",true)
            .put("closePosition",false).put("priceProtect",true).put("actualOrderId","987654")
        val result=FuturesPriceProtectedStopHandoff(
            exchange.adapter(),Journal(),System::currentTimeMillis,"test-account")
            .advance("ETHUSDT")
        assertEquals(result.toString(),"NOT_UNIQUE_SIGNED_MANUAL_PRICE_PROTECTED_STOP",
            result.getString("status"))
        assertEquals(0,exchange.posts("/fapi/v1/algoOrder"))
        assertEquals(0,exchange.requests.count { it.method=="DELETE" })
    }

    @Test fun auditP0ManuallyProtectedStopMustNotBeCancelledAgainstWeakFixedQuantityReplacement() {
        val exchange=Exchange(NativeFuturesCampaignCoordinator.Direction.LONG,"ETHUSDT")
        exchange.quantity=0.463;exchange.entry=1641.32;exchange.mark=1712.46
        exchange.contract=1712.46
        val original=JSONObject().put("symbol","ETHUSDT").put("algoId","77")
            .put("clientAlgoId","MANUAL_STOP_77").put("algoType","CONDITIONAL")
            .put("orderType","STOP_MARKET").put("algoStatus","NEW").put("side","SELL")
            .put("positionSide","BOTH").put("workingType","CONTRACT_PRICE")
            .put("triggerPrice","1648.34").put("quantity","0.463")
            .put("reduceOnly",true).put("closePosition",false)
            .put("priceProtect",true).put("actualOrderId","")
        exchange.algos["77"]=original
        exchange.afterAlgoMutation={ request,row ->
            if(request.method=="POST" && row.optString("clientAlgoId").startsWith("W2H_")) {
                // This represents a malformed/changed Binance Algo receipt:
                // exact-size reduceOnly is NOT full close-all protection.
                row.put("closePosition",false).put("reduceOnly",true)
                    .put("quantity","0.463")
            }
        }
        val journal=Journal()
        val handoff=FuturesPriceProtectedStopHandoff(
            exchange.adapter(),journal,System::currentTimeMillis,"mock-demo-account-key-fingerprint")
        val outcome=handoff.advance("ETHUSDT")
        assertEquals(outcome.toString(),"NEW_STOP_NOT_YET_SIGNED_CONFIRMED",
            outcome.getString("status"))
        assertEquals("NEW",original.getString("algoStatus"))
        assertEquals(0,exchange.requests.count { it.method=="DELETE" })
        assertEquals(1,exchange.posts("/fapi/v1/algoOrder"))
        assertEquals("POST_ACKNOWLEDGED",JSONObject(journal.readState(
            "manual_price_protected_stop_handoff_v1_ETHUSDT")).optString("phase"))
    }

    @Test fun auditP0BinanceDefinitiveStopConflictRetainsHumanProtectionWithoutRetryStorm() {
        val exchange=Exchange(NativeFuturesCampaignCoordinator.Direction.LONG,"ETHUSDT")
        exchange.quantity=0.463;exchange.entry=1641.32;exchange.mark=1712.46
        exchange.contract=1712.46
        val manual=JSONObject().put("symbol","ETHUSDT").put("algoId","77")
            .put("clientAlgoId","MANUAL_STOP_77").put("algoType","CONDITIONAL")
            .put("orderType","STOP_MARKET").put("algoStatus","NEW").put("side","SELL")
            .put("positionSide","BOTH").put("workingType","CONTRACT_PRICE")
            .put("triggerPrice","1648.34").put("quantity","0.463")
            .put("reduceOnly",true).put("closePosition",false)
            .put("priceProtect",true).put("actualOrderId","")
        exchange.algos["77"]=manual
        exchange.rejectProtectionCode=-4130
        val journal=Journal()
        val handoff=FuturesPriceProtectedStopHandoff(
            exchange.adapter(),journal,System::currentTimeMillis,"mock-demo-account-key-fingerprint")
        val first=handoff.advance("ETHUSDT")
        assertEquals(first.toString(),"STOP_POST_DEFINITIVELY_REJECTED_OLD_SL_RETAINED",
            first.getString("status"))
        assertEquals(1,exchange.posts("/fapi/v1/algoOrder"))
        assertEquals("POST_DEFINITIVELY_REJECTED",JSONObject(journal.readState(
            "manual_price_protected_stop_handoff_v1_ETHUSDT")).getString("phase"))
        val restarted=FuturesPriceProtectedStopHandoff(
            exchange.adapter(),journal,System::currentTimeMillis,"mock-demo-account-key-fingerprint")
        assertEquals("STOP_POST_DEFINITIVELY_REJECTED_OLD_SL_RETAINED",
            restarted.advance("ETHUSDT").getString("status"))
        assertEquals(1,exchange.posts("/fapi/v1/algoOrder"))
        assertEquals(0,exchange.requests.count { it.method=="DELETE" })
        assertEquals("NEW",manual.getString("algoStatus"))
    }

    @Test fun auditP0KillSwitchMustNotStopMonitoringUntilTwoSignedFlatSnapshotsAndNoOrders() {
        for(direction in NativeFuturesCampaignCoordinator.Direction.entries) {
            val exchange=Exchange(direction,"ETHUSDT")
            val coordinator=NativeFuturesCampaignCoordinator(Journal()) { exchange.adapter() }
            assertTrue("No exchange liability: only here may runtime fully stop",
                coordinator.signedFlatForMonitoringShutdown())
            exchange.quantity=if(direction.name=="LONG") 1.0 else -1.0
            exchange.entry=100.0
            assertFalse("Even one nonzero position forbids shutdown",
                coordinator.signedFlatForMonitoringShutdown())
            exchange.quantity=0.0
            exchange.algos["11"]=JSONObject().put("symbol","ETHUSDT").put("algoId","11")
                .put("clientAlgoId","STOP_OR_PENDING")
                .put("algoStatus","NEW").put("orderType","STOP_MARKET")
            assertFalse("Pending conditional orders forbid kill shutdown",
                coordinator.signedFlatForMonitoringShutdown())
            exchange.algos.clear()
            exchange.orders["28"]=JSONObject().put("symbol","ETHUSDT").put("orderId","28")
                .put("status","NEW").put("side","BUY")
            assertFalse("Ordinary pending orders forbid kill shutdown",
                coordinator.signedFlatForMonitoringShutdown())
            exchange.orders.clear()
            var positionGetCount=0
            exchange.beforeRequest={ request,_ ->
                if(request.method=="GET" && request.url.encodedPath=="/fapi/v3/positionRisk" &&
                    ++positionGetCount==2)
                    exchange.quantity=if(direction.name=="LONG") 1.0 else -1.0
            }
            assertFalse("A fill between the two signed reads forbids monitor shutdown",
                coordinator.signedFlatForMonitoringShutdown())
        }
    }

    /**
     * DIAG12 actual Binance GET returned closePosition=true AND
     * reduceOnly=true on W2H_ETHUSDT_*. The local API sends no reduceOnly
     * when requesting close-all, but Binance can report it as a flag.
     * Rejecting this valid signed close-all makes the handoff journal stick.
     */
    @Test fun diag12SignedCloseAllStopWithExchangeReduceOnlyTrueIsStillFullPositionProtection() {
        val exchange=Exchange(NativeFuturesCampaignCoordinator.Direction.LONG,"ETHUSDT")
        exchange.quantity=0.7;exchange.entry=2100.00;exchange.mark=2300.00
        exchange.contract=2300.00
        val manual=JSONObject().put("symbol","ETHUSDT").put("algoId","77")
            .put("clientAlgoId","MANUAL_STOP_77").put("algoType","CONDITIONAL")
            .put("orderType","STOP_MARKET").put("algoStatus","NEW").put("side","SELL")
            .put("positionSide","BOTH").put("workingType","CONTRACT_PRICE")
            .put("triggerPrice","2150.00").put("quantity","0.7")
            .put("reduceOnly",true).put("closePosition",false)
            .put("priceProtect",true).put("actualOrderId","")
        exchange.algos["77"]=manual
        exchange.afterAlgoMutation={ request,row ->
            if(request.method=="POST" && row.optString("clientAlgoId").startsWith("W2H_"))
                row.put("closePosition",true).put("reduceOnly",true)
        }
        val handoff=FuturesPriceProtectedStopHandoff(exchange.adapter(),Journal(),
            System::currentTimeMillis,"diag12-demo-account")
        val result=handoff.advance("ETHUSDT")
        assertEquals(result.toString(),"NEW_UNRESTRICTED_MARK_PRICE_STOP_SIGNED_CONFIRMED",
            result.getString("status"))
        assertEquals(1,exchange.posts("/fapi/v1/algoOrder"))
        assertEquals("CANCELED",manual.getString("algoStatus"))
        val signed=exchange.algos.values.single { it.optString("algoStatus")=="NEW" }
        assertEquals("true",signed.optString("closePosition"))
        assertEquals("true",signed.optString("reduceOnly"))
    }

    @Test fun marginLeaseCannotExtendAnEntryTimePermissionAtFinalTransport() {
        for (direction in NativeFuturesCampaignCoordinator.Direction.entries) {
            val now = System.currentTimeMillis()
            var permitted = true
            val time = java.time.Instant.ofEpochMilli(now).atOffset(java.time.ZoneOffset.UTC)
            val start = (time.hour * 60 + time.minute + 60) % 1440
            fun hhmm(minute: Int) = "%02d:%02d".format(minute / 60, minute % 60)
            val blockedPolicy = WilliamsEntryTimePolicy("UTC_WINDOW", hhmm(start), hhmm((start + 1) % 1440))
            val exchange = Exchange(direction)
            val coordinator = NativeFuturesCampaignCoordinator(SettlementTestStore(), clock = { now }) {
                BinanceUsdMFuturesTestnetAdapter("key", "secret", exchange.client,
                    beforeExposureTransport = { permitted = false })
            }
            coordinator.setEntryTimePolicyProvider { if (permitted) WilliamsEntryTimePolicy() else blockedPolicy }
            assertTrue(coordinator.reconcile().getBoolean("ok"))
            val result = coordinator.submitPendingEntry(plan(direction))
            assertFalse(result.toString(), result.getBoolean("accepted"))
            assertTrue(result.toString(), result.optString("error").contains("ENTRY_TIME_POLICY_BLOCKED_BEFORE_TRANSPORT"))
            assertEquals(0, exchange.posts("/fapi/v1/algoOrder") + exchange.posts("/fapi/v1/order"))
            val view=coordinator.intentsSnapshot()
            assertFalse(isEntryCampaignReserved(view.getJSONObject(0),view))
        }
    }
    @Test fun halfMarginBlocksAtTheFinalDoorAndNeverReservesAPhantomEntry() {
        for (direction in NativeFuturesCampaignCoordinator.Direction.entries)
        for (fault in listOf("OVER_HALF", "MISSING_MARGIN", "MODE_CONFLICT", "CHANGED_READS", "POSITION_CHANGED")) {
            val journal = SettlementTestStore()
            val exchange = Exchange(direction)
            val coordinator = NativeFuturesCampaignCoordinator(journal) { exchange.adapter() }
            assertTrue(coordinator.reconcile().getBoolean("ok"))
            var reads = 0
            exchange.afterLeverage = {
                exchange.accountTransform = { account ->
                    when (fault) {
                        "OVER_HALF" -> account.put("totalInitialMargin", "5500")
                        "MISSING_MARGIN" -> account.apply { remove("totalInitialMargin") }
                        "MODE_CONFLICT" -> account.put("multiAssetsMargin", "false")
                        "POSITION_CHANGED" -> account.put("positions", JSONArray().put(JSONObject()
                            .put("symbol", "BTCUSDT").put("positionSide", "BOTH").put("positionAmt", "1")
                            .put("initialMargin", "50").put("isolatedWallet", "50").put("isolatedMargin", "50").put("updateTime", 100)))
                        else -> account.apply {
                            if (++reads > 1) {
                                put("totalWalletBalance", "9900").put("totalMarginBalance", "9900")
                                getJSONArray("assets").getJSONObject(0).put("walletBalance", "9900")
                            }
                        }
                    }
                }
            }
            val result = coordinator.submitPendingEntry(plan(direction))
            assertFalse(result.toString(), result.getBoolean("accepted"))
            assertTrue(result.toString(), result.getBoolean("safe_rejection"))
            assertFalse(result.getBoolean("order_mutation_attempted"))
            assertTrue(result.toString(), result.optString("error").contains("FUTURES_HALF_MARGIN"))
            assertEquals(0, exchange.posts("/fapi/v1/order") + exchange.posts("/fapi/v1/algoOrder"))
            val view=coordinator.intentsSnapshot()
            val owner = view.getJSONObject(0)
            assertEquals("REJECTED", owner.getString("order_status"))
            assertFalse(owner.getBoolean("entry_submission_attempted"))
            assertFalse(isEntryCampaignReserved(owner,view))
            exchange.accountTransform = null
            val restarted = NativeFuturesCampaignCoordinator(journal) { exchange.adapter() }
            assertTrue(restarted.reconcile().getBoolean("ok"))
            assertTrue(restarted.status().getBoolean("ready_for_new_entry"))
        }
    }

    /** Real coordinator, real transport fence; source receipt itself is
     * supplied by a test fixture. This is not a market-pattern exam. */
    @Test fun r49CanonicalSourceReceiptFencesAllSixFamiliesAtTransport() {
        for(direction in NativeFuturesCampaignCoordinator.Direction.entries)
        for(family in listOf("REVERSAL","SUPER_AO","FRACTAL"))
        for(fault in listOf("NONE","MISSING","PLAN_CHANGED","UNDERWARMED","CORRECTION","ROLLOVER","CLOCK_UNKNOWN",
            "ISSUED_HASH_CHANGED","LIVE_HASH_CHANGED","LIVE_HASH_UNKNOWN")) {
            val exchange=Exchange(direction)
            val journal=SettlementTestStore()
            val now=System.currentTimeMillis()
            val closedAt=now/WILLIAMS_H1_MS*WILLIAMS_H1_MS
            var sourceClock:Long?=closedAt+1_000L
            var sourceRevision=9L
            var sourceDigest:String?="a".repeat(64)
            val coordinator=NativeFuturesCampaignCoordinator(journal,clock={closedAt+1_000L}) {
                BinanceUsdMFuturesTestnetAdapter("key","secret",exchange.client,
                    beforeExposureTransport={
                        when(fault) {
                            "CORRECTION" -> sourceRevision++
                            "ROLLOVER" -> sourceClock=closedAt+WILLIAMS_H1_MS
                            "CLOCK_UNKNOWN" -> sourceClock=null
                            "LIVE_HASH_CHANGED" -> sourceDigest="b".repeat(64)
                            "LIVE_HASH_UNKNOWN" -> sourceDigest=null
                        }
                    })
            }
            coordinator.requireTc2SourceReceipt=true
            if(fault!="MISSING") coordinator.tc2SourceReceiptVerifier={ checked ->
                Tc2H1SourceReceipt(
                    if(fault=="PLAN_CHANGED") checked.copy(quantity="0.5") else checked,
                    closedAt,sourceRevision,if(fault=="ISSUED_HASH_CHANGED") "b".repeat(64) else "a".repeat(64),
                    if(fault=="UNDERWARMED") 499 else 500,
                    { sourceClock }, { sourceRevision }, { sourceDigest })
            }
            val type=if(direction.name=="LONG") family else "SHORT_"+family
            val signalAt=closedAt-WILLIAMS_H1_MS
            val candidate=plan(direction).copy(signalType=type,signalBarTimeMs=signalAt,
                signalId="BTCUSDT:1h:"+type+":"+signalAt)
            assertTrue(coordinator.reconcile().getBoolean("ok"))
            val result=coordinator.submitPendingEntry(candidate)
            assertEquals("$direction/$family/$fault: $result",fault=="NONE",result.getBoolean("accepted"))
            val posts=exchange.posts("/fapi/v1/algoOrder")+exchange.posts("/fapi/v1/order")
            assertEquals("$direction/$family/$fault",if(fault=="NONE") 1 else 0,posts)
            val view=coordinator.intentsSnapshot()
            val owner=view.getJSONObject(0)
            if(fault=="NONE") assertEquals(candidate.signalId,owner.getJSONObject("tc2_source_receipt").getString("signal_id"))
            else {
                assertTrue(result.toString(),result.optString("error").contains("TC2_CANONICAL_ADMISSION:"))
                assertFalse(result.getBoolean("order_mutation_attempted"))
                assertFalse(isEntryCampaignReserved(owner,view))
            }
        }
    }
    
    @Test fun r50StrictProductionRejectsOperatorForcedDirectionBeforeAnyPost() {
        for(direction in NativeFuturesCampaignCoordinator.Direction.entries) {
            val exchange=Exchange(direction)
            val coordinator=NativeFuturesCampaignCoordinator(Journal()) { exchange.adapter() }
            coordinator.requireTc2SourceReceipt=true
            assertTrue(coordinator.reconcile().getBoolean("ok"))
            val result=coordinator.submitPendingEntry(plan(direction).copy(signalType="OPERATOR_FORCED_DIRECTION"))
            assertFalse(result.toString(),result.getBoolean("accepted"))
            assertTrue(result.toString(),result.optString("blocker").contains("TC2_CANONICAL_ADMISSION:"))
            assertEquals(0,exchange.posts("/fapi/v1/order")+exchange.posts("/fapi/v1/algoOrder"))
        }
    }

    @Test fun quoteRiskJournalMutationAtTransportRejectsWithoutOrder() {
        for(direction in NativeFuturesCampaignCoordinator.Direction.entries) {
            val journal=Journal()
            val exchange=Exchange(direction)
            val coordinator=NativeFuturesCampaignCoordinator(journal) {
                BinanceUsdMFuturesTestnetAdapter("key","secret",exchange.client,
                    beforeExposureTransport={
                        val key="futures_campaign_intents_v2"
                        val rows=JSONArray(journal.readState(key))
                        rows.getJSONObject(0).put("risk_quote_usdt",9999.0)
                        check(journal.writeState(key,rows.toString()))
                    })
            }
            assertTrue(coordinator.reconcile().getBoolean("ok"))
            val result=coordinator.submitPendingEntry(plan(direction))
            assertFalse(result.toString(),result.getBoolean("accepted"))
            assertTrue(result.toString(),result.optString("error").contains("QUOTE_RISK_LEDGER_JOURNAL_CHANGED"))
            assertEquals(0,exchange.posts("/fapi/v1/algoOrder")+exchange.posts("/fapi/v1/order"))
            assertEquals(9999.0,JSONArray(journal.readState("futures_campaign_intents_v2"))
                .getJSONObject(0).getDouble("risk_quote_usdt"),0.0)
        }
    }

    @Test fun quoteRiskIdenticalBytesAbaAtTransportRejectsWithoutOrder() {
        for (direction in NativeFuturesCampaignCoordinator.Direction.entries) {
            val journal=Journal()
            val exchange=Exchange(direction)
            val key="futures_campaign_intents_v2"
            val coordinator=NativeFuturesCampaignCoordinator(journal) {
                BinanceUsdMFuturesTestnetAdapter("key","secret",exchange.client,
                    beforeExposureTransport={
                        val raw=checkNotNull(journal.readState(key))
                        val changed=JSONArray(raw)
                        changed.getJSONObject(0).put("risk_quote_usdt",9999.0)
                        check(journal.writeState(key,changed.toString()))
                        check(journal.writeState(key,raw))
                    })
            }
            assertTrue(coordinator.reconcile().getBoolean("ok"))
            val result=coordinator.submitPendingEntry(plan(direction))
            assertFalse(result.toString(),result.getBoolean("accepted"))
            assertTrue(result.toString(),result.optString("error").contains("QUOTE_RISK_LEDGER_JOURNAL_CHANGED"))
            assertEquals(0,exchange.posts("/fapi/v1/algoOrder")+exchange.posts("/fapi/v1/order"))
        }
    }

    /** Error injection deliberately bypasses Exception handlers: it models
     * an abrupt coordinator interruption, not Android process death. */
    @Test fun durableEntryDispatchFenceSeparatesPreparedAndUncertainAcrossCoordinatorRestart() {
        for (direction in NativeFuturesCampaignCoordinator.Direction.entries)
        for (phase in listOf("PREPARED_NO_DISPATCH_V1","DISPATCH_ARMED_V1","ACKNOWLEDGED_V1")) {
            val journal=Journal(qualifiedSettlement=true)
            val exchange=Exchange(direction)
            val signal="R57-${direction.name}-${phase}"
            val planned=plan(direction).copy(signalId=signal)
            val initial=NativeFuturesCampaignCoordinator(journal) { exchange.adapter() }
            assertTrue(initial.reconcile().getBoolean("ok"))
            journal.afterWrite={ key, raw ->
                if (key=="futures_campaign_intents_v2" && JSONArray(raw).length()>0 &&
                    JSONArray(raw).getJSONObject(0).optString("entry_dispatch_phase")==phase)
                    throw AssertionError("R57_INJECTED_CRASH")
            }
            try {
                initial.submitPendingEntry(planned)
                fail("fault was not reached: $phase")
            } catch (crash: AssertionError) {
                assertEquals("R57_INJECTED_CRASH",crash.message)
            } finally { journal.afterWrite=null }
            val posts=exchange.posts("/fapi/v1/algoOrder")
            assertEquals(if(phase=="ACKNOWLEDGED_V1") 1 else 0,posts)
            val before=JSONArray(journal.readState("futures_campaign_intents_v2")).getJSONObject(0)
            assertTrue(isEntryCampaignReserved(before))
            assertEquals(0, futuresQuoteRiskDecimal(before)!!.compareTo(java.math.BigDecimal("20")))
            val restarted=NativeFuturesCampaignCoordinator(journal) { exchange.adapter() }
            if (phase != "ACKNOWLEDGED_V1") {
                val original = journal.readVersionedState("futures_campaign_intents_v2")
                val deletes = exchange.requests.count { it.method == "DELETE" }
                val cancellation = restarted.cancelPendingEntries("R58_CRASH_CANCEL_BEFORE_RECONCILE")
                assertFalse(cancellation.toString(), cancellation.getBoolean("ok"))
                assertEquals(original, journal.readVersionedState("futures_campaign_intents_v2"))
                assertEquals(deletes, exchange.requests.count { it.method == "DELETE" })
            }
            val checked=restarted.reconcile()
            val view=restarted.intentsSnapshot();val after=view.getJSONObject(0)
            assertEquals(posts,exchange.posts("/fapi/v1/algoOrder"))
            when(phase) {
                "PREPARED_NO_DISPATCH_V1" -> {
                    assertTrue(checked.toString(),checked.getBoolean("ok"))
                    assertTrue(futuresEntryNeverDispatched(after,recovered=true))
                    assertFalse(isEntryCampaignReserved(after,view))
                    assertEquals(1,williamsBookH1RetryGeneration(restarted.intentsSnapshot(),signal))
                }
                "DISPATCH_ARMED_V1" -> {
                    assertFalse(checked.toString(),checked.getBoolean("ok"))
                    assertTrue(isEntryCampaignReserved(after))
                    assertEquals("SUBMISSION_UNKNOWN",after.getString("order_status"))
                    assertNull(williamsBookH1RetryGeneration(restarted.intentsSnapshot(),signal))
                    assertFalse(restarted.status().getBoolean("ready_for_new_entry"))
                    assertFalse(restarted.reconcile().getBoolean("ok"))
                }
                else -> {
                    assertTrue(checked.toString(),checked.getBoolean("ok"))
                    assertTrue(isEntryCampaignReserved(after))
                    assertEquals("NEW",after.getString("order_status"))
                    assertNull(williamsBookH1RetryGeneration(restarted.intentsSnapshot(),signal))
                }
            }
            assertEquals(posts,exchange.posts("/fapi/v1/algoOrder"))
        }
    }

    @Test fun legacyUnknownEntryCannotLoseReservationOnNegativeLookup() {
        for(direction in NativeFuturesCampaignCoordinator.Direction.entries) {
            val journal=Journal()
            val exchange=Exchange(direction)
            val initial=NativeFuturesCampaignCoordinator(journal) { exchange.adapter() }
            assertTrue(initial.reconcile().getBoolean("ok"))
            exchange.beforeRequest={ request,_ ->
                if(request.method=="POST" && request.url.encodedPath=="/fapi/v1/algoOrder")
                    throw java.io.IOException("simulated lost entry outcome")
            }
            assertFalse(initial.submitPendingEntry(plan(direction)).getBoolean("accepted"))
            exchange.beforeRequest=null
            val rows=initial.intentsSnapshot()
            rows.getJSONObject(0).remove("entry_dispatch_phase")
            rows.getJSONObject(0).remove("entry_dispatch_prepared_at_ms")
            rows.getJSONObject(0).remove("entry_dispatch_armed_at_ms")
            journal.writeState("futures_campaign_intents_v2",rows.toString())
            val restarted=NativeFuturesCampaignCoordinator(journal) { exchange.adapter() }
            assertFalse(restarted.reconcile().getBoolean("ok"))
            assertTrue(isEntryCampaignReserved(restarted.intentsSnapshot().getJSONObject(0)))
            assertEquals(1,exchange.posts("/fapi/v1/algoOrder"))
        }
    }

    /** Actual coordinator transitions, isolated exchange peer. Each JUnit method
     * owns its journal, exchange and request trace. Prices are modeled, not R44-053. */
    @Test fun r90PendingValidMark() = r90LtcMarkScenario(false,null)
    @Test fun r90PendingEmptyMark() = r90LtcMarkScenario(false,"")
    @Test fun r90PendingNonNumericMark() = r90LtcMarkScenario(false,"not-a-number")
    @Test fun r90PendingNegativeMark() = r90LtcMarkScenario(false,"-1")
    @Test fun r90OpenProtectedValidMark() = r90LtcMarkScenario(true,null)
    @Test fun r90OpenProtectedEmptyMark() = r90LtcMarkScenario(true,"")
    @Test fun r90OpenProtectedNonNumericMark() = r90LtcMarkScenario(true,"not-a-number")
    @Test fun r90OpenProtectedNegativeMark() = r90LtcMarkScenario(true,"-1")

    private fun r90LtcMarkScenario(openPosition:Boolean,fault:String?) {
        val long=NativeFuturesCampaignCoordinator.Direction.LONG
        val short=NativeFuturesCampaignCoordinator.Direction.SHORT
        val journal=SettlementTestStore()
        val exchange=Exchange(long,"SOLUSDT")
        val coordinator=NativeFuturesCampaignCoordinator(journal) { exchange.adapter() }
        assertTrue(coordinator.reconcile().getBoolean("ok"))
        val ownerPlan=plan(long).copy(symbol="SOLUSDT",clientId="W2E_SOL_R88_OWNER")
        val initial=coordinator.submitPendingEntry(ownerPlan)
        assertTrue(initial.toString(),initial.getBoolean("accepted"))
        assertEquals("ENTRY_PENDING",coordinator.state.name)
        assertEquals("NEW",coordinator.intentsSnapshot().getJSONObject(0).getString("order_status"))
        assertEquals(0.0,exchange.quantity,0.0)
        if(openPosition) {
            exchange.fill()
            val reconciliation=coordinator.reconcile()
            assertTrue(reconciliation.toString(),reconciliation.getBoolean("ok"))
            assertEquals("OPEN_PROTECTED",coordinator.state.name)
            assertEquals("PROTECTED",coordinator.intentsSnapshot().getJSONObject(0).getString("protection_status"))
            assertTrue(exchange.quantity>0.0)
        }
        val ownerBefore=r90Intent(coordinator,"SOLUSDT")
        assertTrue(isEntryCampaignReserved(ownerBefore))
        val campaignBefore=r90Fields(ownerBefore,r90CampaignFields)
        val solEntryBefore=r90SolEntry(exchange,ownerBefore,openPosition)
        val stopBefore=r90OwnedProtection(exchange,ownerBefore,openPosition)
        val expectedState=if(openPosition) "OPEN_PROTECTED" else "ENTRY_PENDING"
        assertEquals(expectedState,coordinator.state.name)
        val beforeQuantity=exchange.quantity
        val modeledAlgosBefore=exchange.algos.size
        exchange.r88QuoteUniverse=BinanceUsdMFuturesTestnetAdapter.APPROVED_SYMBOLS.sorted()
        assertEquals(15,exchange.r88QuoteUniverse!!.size)
        exchange.r88InvalidLtcMark=fault
        val candidate=plan(short).copy(symbol="LTCUSDT",clientId="W2E_LTC_R88_CANDIDATE")
        val prefix=exchange.requests.toList()
        val observed=mutableListOf<Request>()
        assertNull(exchange.beforeRequest)
        exchange.beforeRequest={ request,_ -> observed.add(request) }
        val decision=try { coordinator.submitPendingEntry(candidate) }
            finally { exchange.beforeRequest=null }
        val requests=r90AttemptSuffix(prefix,observed,exchange.requests)
        assertTrue("setup must have included an order mutation",prefix.any { r90OrderMutation(it.method,it.url.encodedPath) })
        val marginMarks=requests.filter { it.method=="GET" && it.url.encodedPath=="/fapi/v1/premiumIndex" &&
            if(openPosition) it.url.queryParameter("symbol")=="LTCUSDT" else it.url.queryParameter("symbol")==null }
        assertTrue("$expectedState/$fault: actual margin mark route not reached: $decision",marginMarks.isNotEmpty())
        val newOrderMutations=requests.filter { r90OrderMutation(it.method,it.url.encodedPath) }
        if(fault==null) {
            assertTrue("positive control $expectedState: $decision",decision.getBoolean("accepted"))
            assertTrue(marginMarks.size>=2)
            assertEquals(1,newOrderMutations.size)
            val entryPost=newOrderMutations.single()
            assertEquals("POST",entryPost.method)
            assertEquals("/fapi/v1/algoOrder",entryPost.url.encodedPath)
            assertEquals("LTCUSDT",Exchange.params(entryPost)["symbol"])
            assertEquals(candidate.clientId,Exchange.params(entryPost)["clientAlgoId"])
            assertTrue(exchange.algos.values.any { it.optString("symbol")=="LTCUSDT" &&
                it.optString("clientAlgoId")==candidate.clientId && it.optString("algoStatus")=="NEW" })
            assertEquals(modeledAlgosBefore+1,exchange.algos.size)
            val accepted=r90Intent(coordinator,"LTCUSDT")
            assertTrue(accepted.getJSONObject("half_margin_proof").getBoolean("allowed"))
            assertEquals("NEW",accepted.getString("order_status"))
            assertTrue(isEntryCampaignReserved(accepted))
        } else {
            assertFalse("$expectedState/$fault: $decision",decision.getBoolean("accepted"))
            assertTrue(decision.toString(),decision.getBoolean("safe_rejection"))
            assertFalse(decision.getBoolean("order_mutation_attempted"))
            val error=decision.getString("error")
            assertTrue("$expectedState/$fault: $error",if(openPosition)
                error.contains("Futures mark price response is malformed") || error.contains("Futures mark price is invalid")
                else error.contains("FUTURES_HALF_MARGIN_UNKNOWN:NUMBER"))
            assertTrue(newOrderMutations.isEmpty())
            assertEquals(modeledAlgosBefore,exchange.algos.size)
            val all=coordinator.intentsSnapshot()
            val rejected=(0 until all.length()).map { all.getJSONObject(it) }.single { it.optString("symbol")=="LTCUSDT" }
            assertEquals("REJECTED",rejected.getString("order_status"))
            assertFalse(isEntryCampaignReserved(rejected,all))
            assertFalse((0 until all.length()).map { all.getJSONObject(it) }.any {
                it.optString("symbol")=="LTCUSDT" && isEntryCampaignReserved(it,all) })
        }
        assertEquals(beforeQuantity,exchange.quantity,0.0)
        val retained=r90Intent(coordinator,"SOLUSDT")
        assertEquals(ownerBefore.getString("client_id"),retained.getString("client_id"))
        assertEquals(expectedState,campaignLifecycleStatus(retained))
        assertTrue(isEntryCampaignReserved(retained))
        assertEquals(campaignBefore,r90Fields(retained,r90CampaignFields))
        assertEquals(solEntryBefore,r90SolEntry(exchange,retained,openPosition))
        val stopAfter=r90OwnedProtection(exchange,retained,openPosition)
        assertEquals("STOP presence",stopBefore==null,stopAfter==null)
        if(stopBefore!=null) r90AssertStopUnchanged(stopBefore,requireNotNull(stopAfter))
    }

    private fun r90Intent(coordinator:NativeFuturesCampaignCoordinator,symbol:String):JSONObject {
        val rows=coordinator.intentsSnapshot()
        return (0 until rows.length()).map { rows.getJSONObject(it) }.single { it.optString("symbol")==symbol }
    }

    // Copy scalar values, preserving absent keys, JSON null and actual value types.
    // Never retain a reference to the mutable mock JSONObject.
    private fun r90Fields(row:JSONObject,fields:Set<String>):Map<String,Any> =
        fields.filter { row.has(it) }.associateWith { key ->
            row.get(key).also { value ->
                check(value is String || value is Boolean || value is Number || value===JSONObject.NULL) {
                    "Expected scalar snapshot field $key"
                }
            }
        }

    private fun r90SolEntry(exchange:Exchange,owner:JSONObject,openPosition:Boolean):Map<String,Any> {
        val entry=exchange.algos.values.single { it.getString("clientAlgoId")==owner.getString("client_id") }
        assertEquals("SOLUSDT",entry.getString("symbol"))
        assertEquals("BUY",entry.getString("side"))
        assertEquals(if(openPosition) "FINISHED" else "NEW",entry.getString("algoStatus"))
        assertFalse(entry.getBoolean("closePosition"))
        assertFalse(entry.getBoolean("reduceOnly"))
        assertEquals(openPosition,entry.getString("actualOrderId").isNotBlank())
        return r90Fields(entry,r90StopFields)
    }

    private fun r90OwnedProtection(exchange:Exchange,owner:JSONObject,openPosition:Boolean):Map<String,Any>? {
        val active=exchange.algos.values.filter { it.optString("symbol")=="SOLUSDT" &&
            it.optString("algoStatus")=="NEW" && (it.optBoolean("closePosition") || it.optBoolean("reduceOnly")) }
        if(!openPosition) {
            assertEquals("NOT_SUBMITTED",owner.getString("protection_status"))
            assertTrue(owner.optString("protection_client_id").isBlank())
            assertTrue(active.isEmpty())
            assertEquals("NEW",owner.getString("order_status"))
            return null
        }
        assertEquals("PROTECTED",owner.getString("protection_status"))
        val id=owner.getString("protection_client_id")
        assertTrue(id.isNotBlank())
        val stop=active.single()
        assertEquals(id,stop.getString("clientAlgoId"))
        assertTrue(stop.getString("algoId").isNotBlank())
        assertEquals("SELL",stop.getString("side"))
        assertEquals("STOP_MARKET",stop.getString("orderType"))
        assertEquals("NEW",stop.getString("algoStatus"))
        assertEquals(0,owner.getString("protective_stop").toBigDecimal().compareTo(stop.getString("triggerPrice").toBigDecimal()))
        if(!stop.getBoolean("closePosition")) {
            assertTrue(stop.getBoolean("reduceOnly"))
            assertEquals(0,exchange.quantity.toString().toBigDecimal().abs().compareTo(stop.getString("quantity").toBigDecimal()))
        }
        return r90Fields(stop,r90StopFields)
    }

    private fun r90AssertStopUnchanged(before:Map<String,Any>,after:Map<String,Any>) {
        assertTrue("STOP changed: ${r90StopDifferences(before,after)}",r90StopDifferences(before,after).isEmpty())
    }

    @Test fun r90StopComparisonDetectsSameIdPriceAndQuantityMutation() {
        // Both protective forms produced by the real adapter on the existing
        // fully intercepted exchange peer. No real exchange or network mutation.
        val exchange=Exchange(NativeFuturesCampaignCoordinator.Direction.LONG,"SOLUSDT")
        val adapter=exchange.adapter()
        adapter.placeProtectiveStop("SOLUSDT","LONG","95","R90_CLOSE_ALL")
        adapter.placeReplacementProtectiveStop("SOLUSDT","LONG","95","R90_FIXED_QTY","1")
        val closeAll=exchange.algos.values.single { it.getString("clientAlgoId")=="R90_CLOSE_ALL" }
        val fixed=exchange.algos.values.single { it.getString("clientAlgoId")=="R90_FIXED_QTY" }
        assertTrue(closeAll.getBoolean("closePosition"))
        assertFalse(closeAll.has("quantity"))
        assertTrue(fixed.getBoolean("reduceOnly"))
        assertFalse(fixed.getBoolean("closePosition"))
        val closeBefore=r90Fields(closeAll,r90StopFields)
        val fixedBefore=r90Fields(fixed,r90StopFields)
        r90AssertStopUnchanged(closeBefore,r90Fields(closeAll,r90StopFields))
        r90AssertStopUnchanged(fixedBefore,r90Fields(fixed,r90StopFields))
        closeAll.put("triggerPrice","94")
        fixed.put("quantity","0.5")
        val closeAfter=r90Fields(closeAll,r90StopFields)
        val fixedAfter=r90Fields(fixed,r90StopFields)
        assertEquals(closeBefore["algoId"],closeAfter["algoId"])
        assertEquals(fixedBefore["algoId"],fixedAfter["algoId"])
        assertEquals(setOf("triggerPrice"),r90StopDifferences(closeBefore,closeAfter))
        assertEquals(setOf("quantity"),r90StopDifferences(fixedBefore,fixedAfter))
        assertTrue(runCatching { r90AssertStopUnchanged(closeBefore,closeAfter) }.exceptionOrNull() is AssertionError)
        assertTrue(runCatching { r90AssertStopUnchanged(fixedBefore,fixedAfter) }.exceptionOrNull() is AssertionError)
    }

    @Test fun acceptedEntryPersistsAccountWideProofBeforeTransport() {
        val journal = Journal()
        val exchange = Exchange(NativeFuturesCampaignCoordinator.Direction.LONG)
        val coordinator = NativeFuturesCampaignCoordinator(journal) { exchange.adapter() }
        assertTrue(coordinator.reconcile().getBoolean("ok"))
        exchange.beforeRequest = { request, _ ->
            if (request.method == "POST" && request.url.encodedPath == "/fapi/v1/algoOrder") {
                val row = JSONArray(journal.readState("futures_campaign_intents_v2")).getJSONObject(0)
                assertTrue(row.getJSONObject("half_margin_proof").getBoolean("allowed"))
            }
        }
        assertTrue(coordinator.submitPendingEntry(plan(exchange.direction)).getBoolean("accepted"))
    }
    @Test fun inconsistentHttp200ReceiptMustPersistUnknownWithoutRetryingRiskyEntryPost() {
        for (direction in NativeFuturesCampaignCoordinator.Direction.entries) {
            val journal = Journal()
            val exchange = Exchange(direction)
            exchange.algoAcknowledgementTransform = { JSONObject().put("algoId","0")
                .put("symbol","ETHUSDT").put("clientAlgoId","ANOTHER_USER_ORDER") }
            val coordinator = NativeFuturesCampaignCoordinator(journal) { exchange.adapter() }
            assertTrue(coordinator.reconcile().getBoolean("ok"))
            val attempted = coordinator.submitPendingEntry(plan(direction))
            assertFalse(attempted.toString(), attempted.getBoolean("accepted"))
            assertTrue(attempted.toString(), attempted.optString("blocker")
                .contains("ambiguous_entry_submission_reconcile_before_any_retry"))
            val intent = coordinator.intentsSnapshot().getJSONObject(0)
            assertEquals("SUBMISSION_UNKNOWN", intent.getString("order_status"))
            assertEquals("ENTRY_PENDING", intent.getString("campaign_status"))
            assertEquals(1, exchange.posts("/fapi/v1/algoOrder"))
            // Signed read by persisted ID can recover; never send a second POST.
            val reconciliation = coordinator.reconcile()
            assertTrue(reconciliation.toString(), reconciliation.getBoolean("ok"))
            assertEquals(1, exchange.posts("/fapi/v1/algoOrder"))
        }
    }

    @Test fun preupgradeRestoredSymbolIntentsKeepIdentityReservationAndOwnedStopAcrossRestart() {
        for(symbol in listOf("SUIUSDT","NEARUSDT","DOTUSDT","TRXUSDT","BCHUSDT"))
        for(direction in NativeFuturesCampaignCoordinator.Direction.entries)
        for(mode in listOf("UNFILLED","PARTIAL","TRIGGERING","UNKNOWN")) {
            val journal=Journal();val exchange=Exchange(direction,symbol)
            val cid="W2E_LEGACY_${symbol}_${direction.name}"
            val owner=JSONObject().put("symbol",symbol).put("direction",direction.name)
                .put("intent_role","ENTRY").put("client_id",cid).put("kind","STOP")
                .put("quantity","1").put("entry_price",if(direction.name=="LONG") "101" else "99")
                .put("protective_stop",if(direction.name=="LONG") "95" else "105")
                .put("initial_protective_stop",if(direction.name=="LONG") "95" else "105")
                .put("requested_leverage",2).put("risk_pct",.002)
                .put("order_status",if(mode=="UNKNOWN") "SUBMISSION_UNKNOWN" else "NEW")
                .put("exchange_status",if(mode=="UNKNOWN") "SUBMISSION_UNKNOWN" else "NEW")
                .put("campaign_status","ENTRY_PENDING").put("strategy_profile",williamsTc2Profile)
                .put("strategy_ownership_verified",true).put("created_at_ms",System.currentTimeMillis())
            journal.writeState("futures_campaign_intents_v2",JSONArray().put(owner).toString())
            exchange.algos["1"]=JSONObject().put("symbol",symbol).put("algoId","1")
                .put("clientAlgoId",cid).put("side",if(direction.name=="LONG") "BUY" else "SELL")
                .put("algoStatus",if(mode=="TRIGGERING") "TRIGGERING" else "NEW")
                .put("orderType","STOP_MARKET").put("triggerPrice",owner.getString("entry_price"))
                .put("quantity","1").put("actualOrderId","")
            if(mode=="PARTIAL") exchange.fill(fraction=.5)
            if(mode=="UNKNOWN") exchange.beforeRequest={ request,_ ->
                if(request.method=="GET" && request.url.encodedPath in setOf("/fapi/v1/order","/fapi/v1/algoOrder"))
                    throw java.io.IOException("modeled unknown signed observation")
            }
            val coordinator=NativeFuturesCampaignCoordinator(journal) { exchange.adapter() }
            val observed=coordinator.reconcile()
            if(mode=="UNKNOWN") assertFalse(observed.toString(),observed.getBoolean("ok"))
            else assertTrue(observed.toString(),observed.getBoolean("ok"))
            val retained=coordinator.intentsSnapshot().getJSONObject(0)
            assertEquals(cid,retained.getString("client_id"))
            assertTrue(isEntryCampaignReserved(retained))
            assertEquals(.002,retained.getDouble("risk_pct"),0.0)
            assertFalse(exchange.requests.any { it.method=="POST" &&
                it.url.encodedPath in setOf("/fapi/v1/order","/fapi/v1/algoOrder") &&
                Exchange.params(it)["closePosition"]!="true" && Exchange.params(it)["reduceOnly"]!="true" })
            exchange.beforeRequest=null
            if(mode!="PARTIAL") exchange.fill()
            val restarted=NativeFuturesCampaignCoordinator(journal) { exchange.adapter() }
            val result=restarted.reconcile()
            assertTrue("$symbol $direction $mode: $result",result.getBoolean("ok"))
            val protectedOwner=restarted.intentsSnapshot().getJSONObject(0)
            assertEquals("OPEN_PROTECTED",campaignLifecycleStatus(protectedOwner))
            assertEquals("PROTECTED",protectedOwner.getString("protection_status"))
            val rejected=restarted.submitPendingEntry(plan(direction).copy(symbol=symbol))
            assertFalse(rejected.getBoolean("accepted"))
            assertTrue("An open protected campaign must prevent a duplicate: $rejected",
                rejected.getString("blocker").isNotBlank())
            assertFalse(rejected.getString("blocker").contains("FUTURES_SYMBOL_NOT_APPROVED"))
        }
    }
    @Test fun transportGateRejectionDoesNotPersistAPhantomPendingEntryForEitherDirection() {
        for (direction in NativeFuturesCampaignCoordinator.Direction.entries) for (earlyGate in listOf(false, true)) {
            val journal = SettlementTestStore()
            val exchange = Exchange(direction)
            val coordinator = NativeFuturesCampaignCoordinator(journal) {
                BinanceUsdMFuturesTestnetAdapter("key", "secret", exchange.client,
                    beforeExposureMutation = { if (earlyGate) error("Runtime paused before entry") },
                    beforeExposureTransport = { error("Private stream lost during entry preflight") })
            }
            assertTrue(coordinator.reconcile().getBoolean("ok"))
            val result = coordinator.submitPendingEntry(plan(direction))
            assertFalse(result.toString(), result.getBoolean("accepted"))
            assertTrue(result.getBoolean("safe_rejection"))
            assertFalse(result.getBoolean("order_mutation_attempted"))
            val intents = JSONArray(journal.readState("futures_campaign_intents_v2"))
            assertEquals("REJECTED", intents.getJSONObject(0).getString("order_status"))
            assertEquals("CLOSED_OR_STOPPED", intents.getJSONObject(0).getString("campaign_status"))
            assertFalse(exchange.requests.any { it.method == "POST" &&
                it.url.encodedPath in setOf("/fapi/v1/order", "/fapi/v1/algoOrder") })
            val restarted = NativeFuturesCampaignCoordinator(journal) { exchange.adapter() }
            assertTrue(restarted.reconcile().getBoolean("ok"))
            assertTrue(restarted.status().getBoolean("ready_for_new_entry"))
        }
    }

    @Test fun slowReconciliationPublishesOriginalObservationAgeSeparatelyFromCompletion() {
        var now = System.currentTimeMillis()
        val started = now
        val exchange = Exchange(NativeFuturesCampaignCoordinator.Direction.LONG)
        exchange.beforeRequest = { request, _ ->
            if (request.url.encodedPath == "/fapi/v3/positionRisk") now += 95_000L
        }
        val coordinator = NativeFuturesCampaignCoordinator(Journal(), clock = { now }) { exchange.adapter() }
        val result = coordinator.reconcile()
        assertTrue(result.toString(), result.getBoolean("ok"))
        assertEquals(started, result.getLong("exchange_snapshot_started_at_ms"))
        assertTrue(result.getLong("exchange_snapshot_completed_at_ms") >= started + 95_000L)
        assertFalse(signedFuturesReconciliationFresh(result.getLong("exchange_snapshot_started_at_ms"), now))
    }

    @Test fun archivedFlatOwnersWithoutStopIdsDoNotCauseQuadraticJournalCommits() {
        val journal = Journal()
        val archived = JSONArray()
        repeat(80) { n ->
            archived.put(JSONObject()
                .put("symbol", "BTCUSDT")
                .put("direction", "LONG")
                .put("intent_role", "ENTRY")
                .put("client_id", "W2H_HISTORICAL_$n")
                .put("order_status", "CANCELED")
                .put("exchange_status", if (n == 0) "CLOSED_OR_STOPPED" else "CANCELED")
                // The first record also exercises legacy status migration.
                .apply { if (n != 0) put("campaign_status", "CLOSED_OR_STOPPED") })
        }
        journal.writeState("futures_campaign_intents_v2", archived.toString())
        val before = journal.intentsWriteCount
        val exchange = Exchange(NativeFuturesCampaignCoordinator.Direction.LONG)
        val coordinator = NativeFuturesCampaignCoordinator(journal) { exchange.adapter() }
        val result = coordinator.reconcile()
        // Legacy rows have no settlement proof: performance and cleanup
        // must not establish entry readiness by themselves.
        assertFalse(result.toString(), result.getBoolean("ok"))
        assertTrue(result.toString(),result.optString("actual_risk_audit_blocker").contains("SETTLEMENT_LEGACY_RECEIPT_MISSING"))
        val after = JSONArray(journal.readState("futures_campaign_intents_v2"))
        assertEquals(80, after.length())
        // One final durable batch commit preserves legacy migrations, but
        // must not rewrite the entire ledger for every already-flat owner.
        assertTrue("Archived owners caused redundant full-journal writes: " +
            (journal.intentsWriteCount - before),
            journal.intentsWriteCount - before <= 8)
        assertEquals("CLOSED_OR_STOPPED", after.getJSONObject(0).getString("campaign_status"))
        assertFalse(exchange.requests.any { it.method != "GET" })
        assertFalse(coordinator.status().getBoolean("ready_for_new_entry"))
    }

    @Test fun archivedOwnersWithRememberedStopsReuseSignedSnapshotsWithoutRepeatedJournalWrites() {
        val journal = Journal()
        val archived = JSONArray()
        repeat(80) { n ->
            archived.put(JSONObject().put("symbol", "BTCUSDT")
                .put("direction", "LONG").put("intent_role", "ENTRY")
                .put("client_id", "W2H_OLD_$n")
                .put("campaign_status", "CLOSED_OR_STOPPED")
                .put("order_status", "CANCELED")
                .put("exchange_status", "CANCELED")
                .put("protection_client_id", "W2PS_OLD_$n")
                .put("protective_stop", "75"))
        }
        journal.writeState("futures_campaign_intents_v2", archived.toString())
        val before = journal.intentsWriteCount
        val exchange = Exchange(NativeFuturesCampaignCoordinator.Direction.LONG)
        val coordinator = NativeFuturesCampaignCoordinator(journal) { exchange.adapter() }
        val result = coordinator.reconcile()
        // Legacy rows have no settlement proof: performance and cleanup
        // must not establish entry readiness by themselves.
        assertFalse(result.toString(), result.getBoolean("ok"))
        assertTrue(result.toString(),result.optString("actual_risk_audit_blocker").contains("SETTLEMENT_LEGACY_RECEIPT_MISSING"))
        assertFalse(coordinator.status().getBoolean("ready_for_new_entry"))
        // One account-wide GET + a per-symbol GET + a final signed GET,
        // NOT one REST request for each of 80 former campaigns.
        val algoGets = exchange.requests.count { it.method == "GET" &&
            it.url.encodedPath == "/fapi/v1/openAlgoOrders" }
        assertTrue("Excessive signed orphan-STOP GETs: $algoGets", algoGets <= 5)
        assertTrue("Excessive whole-journal writes: ${journal.intentsWriteCount - before}",
            journal.intentsWriteCount - before <= 8)
        assertEquals(80, JSONArray(journal.readState("futures_campaign_intents_v2")).length())
        assertFalse(exchange.requests.any { it.method != "GET" })
    }

    @Test fun lateHistoricalStopOnFinalSignedAuditMustBlockNewEntries() {
        val journal = Journal()
        journal.writeState("futures_campaign_intents_v2",
            JSONArray().put(JSONObject().put("symbol", "BTCUSDT")
                .put("direction", "LONG").put("intent_role", "ENTRY")
                .put("client_id", "W2H_FLAT_OLD").put("campaign_status", "CLOSED_OR_STOPPED")
                .put("order_status", "CANCELED").put("exchange_status", "CANCELED")
                .put("protection_client_id", "W2PS_FLAT_OLD")
                .put("protective_stop", "75")).toString())
        val exchange = Exchange(NativeFuturesCampaignCoordinator.Direction.LONG)
        var signedAccountWideGets = 0
        exchange.beforeRequest = { request, _ ->
            // This is a late exchange order appearing BETWEEN initial signed
            // account-wide proof and the required final signed account-wide
            // recheck. Previously the test assumed 3 GETs because the code
            // redundantly fetched by symbol. The fixed fast path correctly
            // takes 2 full snapshots, so identify the final query by its
            // signed endpoint/scope, not an obsolete total request ordinal.
            if (request.method == "GET" &&
                request.url.encodedPath == "/fapi/v1/openAlgoOrders" &&
                request.url.queryParameter("symbol") == null) {
                signedAccountWideGets++
                if (signedAccountWideGets == 2) {
                    exchange.algos["101"] = JSONObject()
                        .put("symbol", "BTCUSDT").put("clientAlgoId", "W2PS_FLAT_OLD")
                        .put("algoId", "101").put("algoStatus", "NEW")
                        .put("orderType", "STOP_MARKET")
                }
            }
        }
        val coordinator = NativeFuturesCampaignCoordinator(journal) { exchange.adapter() }
        val result = coordinator.reconcile()
        assertFalse(result.toString(), result.getBoolean("ok"))
        assertFalse(coordinator.status().getBoolean("ready_for_new_entry"))
        assertTrue(result.optString("blocker").contains("historical STOP still open"))
        assertEquals(2, signedAccountWideGets)
        // An unexpected STOP is evidence for a block, NEVER a reason
        // to cancel an order without fresh position/ownership proof.
        assertFalse(exchange.requests.any { it.method != "GET" })
    }

    @Test fun terminalBnbExitIsSeparatedWithoutChangingLedgerOrCallingBinance() {
        val journal = Journal()
        val exit = JSONObject().put("symbol", "BNBUSDT").put("direction", "SHORT")
            .put("intent_role", "EXIT").put("client_id", "W2X_OLD_BNB")
            .put("exchange_status", "EXIT_TERMINAL_POSITION_OPEN").put("order_status", "FILLED")
            .put("quantity", "0.22").put("executed_qty", "0.22")
        val entry = JSONObject().put("symbol", "XRPUSDT").put("direction", "SHORT")
            .put("intent_role", "ENTRY").put("client_id", "W2H_XRP_CURRENT")
            .put("campaign_status", "OPEN_PROTECTED").put("order_status", "NEW")
        val original = JSONArray().put(exit).put(entry).toString()
        journal.writeState("futures_campaign_intents_v2", original)
        val exchange = Exchange(NativeFuturesCampaignCoordinator.Direction.LONG)
        val coordinator = NativeFuturesCampaignCoordinator(journal) { exchange.adapter() }
        val result = coordinator.status()
        assertEquals(1, result.getInt("pending_intents"))
        assertEquals("XRPUSDT", result.getJSONArray("pending_intent_details").getJSONObject(0).getString("symbol"))
        val history = result.getJSONArray("exit_reconciliation_details").getJSONObject(0)
        assertEquals("BNBUSDT", history.getString("symbol"))
        assertEquals("FILLED", history.getString("exchange_order_status"))
        assertEquals("EXIT_TERMINAL_POSITION_OPEN", history.getString("order_status"))
        assertEquals(original, journal.readState("futures_campaign_intents_v2"))
        assertFalse(result.getBoolean("ready_for_new_entry"))
        assertTrue(exchange.requests.isEmpty())
    }
    private class Journal(private val qualifiedSettlement:Boolean=false) : FuturesCampaignStateStore {
        private val values = mutableMapOf<String, String>()
        private val revisions = mutableMapOf<String, Long>()
        var rejectWrites = false
        var rejectDecisionWrites = false
        var intentsWriteCount = 0
        var afterWrite: ((String, String) -> Unit)? = null
        @Synchronized override fun readState(key: String): String? = values[key]
        @Synchronized override fun readVersionedState(key: String) =
            FuturesStateSnapshot(values[key], revisions[key] ?: 0L)
        @Synchronized override fun compareAndSwapState(key: String, expected: FuturesStateSnapshot, value: String): FuturesStateSnapshot? {
            if (readVersionedState(key) != expected) return null
            val next = checkNotNull(expected.revision) + 1L
            if (!writeState(key,value)) return null
            return FuturesStateSnapshot(value,next)
        }
        @Synchronized override fun readVersionedPair(journalKey:String,ledgerKey:String):FuturesStatePair? =
            if(qualifiedSettlement) FuturesStatePair(readVersionedState(journalKey),readVersionedState(ledgerKey)) else null
        @Synchronized override fun compareAndSwapStateWithGuard(key:String,expected:FuturesStateSnapshot,value:String,
            guardKey:String,guard:FuturesStateSnapshot):FuturesStateSnapshot? {
            if(!qualifiedSettlement || rejectWrites || readVersionedState(key)!=expected || readVersionedState(guardKey)!=guard) return null
            if(key!=SettlementFixture.key || !FuturesCampaignSettlement.journalWriteAllowed(expected.value,value,expected.revision!!,
                    if(guardKey==FUTURES_ENTRY_FINANCIAL_LEDGER_KEY) guard.revision else null)) return null
            values[key]=value;revisions[key]=expected.revision+1;intentsWriteCount++
            afterWrite?.invoke(key,value)
            return readVersionedState(key)
        }
        @Synchronized override fun writeState(key: String, value: String): Boolean {
            if (rejectWrites || rejectDecisionWrites && key.startsWith("decision_execution_")) return false
            if(qualifiedSettlement && key==SettlementFixture.key && !FuturesCampaignSettlement.journalWriteAllowed(values[key],value,revisions[key]?:0L)) return false
            values[key] = value
            revisions[key] = (revisions[key] ?: 0L) + 1L
            if (key == "futures_campaign_intents_v2") intentsWriteCount++
            afterWrite?.invoke(key, value)
            return true
        }
    }

    private fun plan(direction: NativeFuturesCampaignCoordinator.Direction, leverage: Int = 2, prefix: String = "W2E_") =
        NativeFuturesCampaignCoordinator.EntryPlan("BTCUSDT", direction, NativeFuturesCampaignCoordinator.EntryKind.STOP,
            "1", if (direction.name == "LONG") "101" else "99", if (direction.name == "LONG") "95" else "105",
            "${prefix}BTC_${direction.name}_$leverage", 0.002, leverage = leverage)

    private fun open(direction: NativeFuturesCampaignCoordinator.Direction, leverage: Int = 2, prefix: String = "W2E_",
        journal: FuturesCampaignStateStore = Journal(), clock: () -> Long = System::currentTimeMillis,
        settlementQualified: Boolean = false):
        Pair<NativeFuturesCampaignCoordinator, Exchange> {
        val exchange = Exchange(direction)
        val coordinator = NativeFuturesCampaignCoordinator(journal, clock = clock) { exchange.adapter() }
        assertTrue(coordinator.reconcile().toString(), coordinator.status().optBoolean("ready_for_new_entry"))
        val accepted = coordinator.submitPendingEntry(plan(direction, leverage, prefix))
        assertTrue(accepted.toString(), accepted.getBoolean("accepted"))
        val trace=JSONObject(requireNotNull(journal.readState("decision_execution_BTCUSDT")))
        assertEquals("EXECUTION_COORDINATOR",trace.getString("stage"))
        assertTrue(trace.getJSONObject("outcome").getBoolean("accepted"))
        assertEquals(plan(direction,leverage,prefix).clientId,trace.getString("client_id"))
        assertEquals(leverage, exchange.leverage)
        exchange.fill()
        if (settlementQualified) {
            // Supply actual modeled signed child identity and explicit flat row,
            // without seeding either financial page or a release receipt.
            exchange.orders.getValue("42").put("type", "MARKET")
            exchange.positionSnapshotTransform = { rows ->
                if (rows.length() == 0) SettlementFixture.flat() else rows
            }
        }
        val reconciled = coordinator.reconcile()
        assertTrue(reconciled.toString(), reconciled.getBoolean("ok"))
        assertEquals("OPEN_PROTECTED", coordinator.state.name)
        return coordinator to exchange
    }

    @Test fun r85IncompleteEntryTradePageKeepsStopAndBlocksRiskUntilExactReceiptArrives() {
        for (direction in NativeFuturesCampaignCoordinator.Direction.entries) {
            val journal=Journal()
            val exchange=Exchange(direction)
            val coordinator=NativeFuturesCampaignCoordinator(journal) { exchange.adapter() }
            assertTrue(coordinator.reconcile().getBoolean("ok"))
            val initial=plan(direction)
            assertTrue(coordinator.submitPendingEntry(initial).getBoolean("accepted"))
            exchange.fill(fraction=0.4, childClientId="R85_ACTUAL_CHILD")
            val receipt=exchange.tradeFills.getJSONObject(0).toString()
            exchange.tradePageTransform={ _, _ -> JSONArray() }
            val blocked=coordinator.reconcile()
            assertFalse(blocked.toString(),blocked.getBoolean("ok"))
            assertEquals("ENTRY_TRADE_PAGE_INCOMPLETE",blocked.getString("actual_risk_audit_blocker"))
            assertFalse(coordinator.status().getBoolean("ready_for_new_entry"))
            assertEquals("CANCELED",exchange.orders.getValue("42").getString("status"))
            val stop=exchange.algos.values.single { it.optBoolean("closePosition") && it.optString("algoStatus")=="NEW" }
            assertEquals("PROTECTED",coordinator.intentsSnapshot().getJSONObject(0).getString("protection_status"))
            assertTrue(isFullPositionFuturesStop(stop,"BTCUSDT",direction.name,"0.4".toBigDecimal(),exchange.mark))
            val before=exchange.requests.count { it.method=="POST" }
            exchange.tradePageTransform=null
            val restored=NativeFuturesCampaignCoordinator(journal) { exchange.adapter() }
            val recovered=restored.reconcile()
            assertTrue(recovered.toString(),recovered.getBoolean("ok"))
            assertEquals("OPEN_PROTECTED",restored.state.name)
            assertEquals(before,exchange.requests.count { it.method=="POST" })
            assertEquals(receipt,exchange.tradeFills.getJSONObject(0).toString())
            assertEquals(1,exchange.tradeFills.length())
        }
    }

    @Test fun r85MissingCommissionDoesNotBecomeAZeroFeeProof() {
        for (direction in NativeFuturesCampaignCoordinator.Direction.entries) {
            val journal=Journal(); val exchange=Exchange(direction)
            val coordinator=NativeFuturesCampaignCoordinator(journal) { exchange.adapter() }
            assertTrue(coordinator.reconcile().getBoolean("ok"))
            assertTrue(coordinator.submitPendingEntry(plan(direction)).getBoolean("accepted"))
            exchange.fill()
            exchange.tradePageTransform={ _, page ->
                page.getJSONObject(0).remove("commission")
                page
            }
            val blocked=coordinator.reconcile()
            assertFalse(blocked.toString(),blocked.getBoolean("ok"))
            assertEquals("ENTRY_TRADE_ROW_UNPROVEN",blocked.getString("actual_risk_audit_blocker"))
            assertFalse(coordinator.status().getBoolean("ready_for_new_entry"))
            assertEquals("PROTECTED",coordinator.intentsSnapshot().getJSONObject(0).getString("protection_status"))
            assertTrue(exchange.tradeFills.getJSONObject(0).getString("commission").toBigDecimal().signum()>0)
            assertEquals(2,exchange.posts("/fapi/v1/algoOrder"))
            assertEquals(0,exchange.posts("/fapi/v1/order"))
        }
    }

    @Test fun r85IncompleteExitTradePageCannotAuthorizeNewRiskOrReplayTheExit() {
        for (direction in NativeFuturesCampaignCoordinator.Direction.entries) {
            val journal=SettlementTestStore(); val (coordinator,exchange)=open(direction,journal=journal,settlementQualified=true)
            exchange.tradePageTransform={ params,page -> if(params["orderId"]!="42") JSONArray() else page }
            val result=coordinator.closePosition("BTCUSDT",direction,"1","W2X_R85_EXIT","MANUAL_EXIT")
            assertFalse(result.toString(),result.getBoolean("ok"))
            assertTrue(result.toString(),result.getBoolean("flat_confirmed"))
            assertEquals("ENTRY_TRADE_PAGE_INCOMPLETE",result.getString("blocker"))
            assertFalse(coordinator.status().getBoolean("ready_for_new_entry"))
            assertEquals(0.0,exchange.quantity,0.0)
            assertEquals(2,exchange.tradeFills.length())
            assertEquals(1,exchange.posts("/fapi/v1/order"))
            val ledger=exchange.tradeFills.toString()
            exchange.tradePageTransform=null
            val restored=NativeFuturesCampaignCoordinator(journal) { exchange.adapter() }
            val recovered=restored.reconcile()
            assertTrue(recovered.toString(),recovered.getBoolean("ok"))
            assertTrue(restored.status().getBoolean("ready_for_new_entry"))
            assertEquals(1,exchange.posts("/fapi/v1/order"))
            assertEquals(ledger,exchange.tradeFills.toString())
            val exit=exchange.tradeFills.getJSONObject(1)
            assertEquals(0,exit.getString("realizedPnl").toBigDecimal().compareTo("1".toBigDecimal()))
            assertTrue(exit.getString("commission").toBigDecimal().signum()>0)
        }
    }

    @Test fun displayProtectionUsesSignedGetsWithoutChangingExecutionStateOrProofs() {
        for (direction in NativeFuturesCampaignCoordinator.Direction.entries) {
            val (coordinator, exchange) = open(direction)
            val state = coordinator.state
            val executionProof = coordinator.status().getJSONArray("exchange_protection_observations").toString()
            val before = exchange.requests.size
            val snapshot = coordinator.protectionDisplaySnapshot()
            assertEquals(1, snapshot.positions.length())
            assertEquals("OWNED_STOP_SEEN", snapshot.observations.getJSONObject(0).getString("stop_proof"))
            assertTrue(exchange.requests.drop(before).all { it.method == "GET" })
            assertEquals(2, exchange.requests.drop(before).count { it.url.encodedPath == "/fapi/v3/positionRisk" })
            assertEquals(state, coordinator.state)
            assertEquals(executionProof, coordinator.status().getJSONArray("exchange_protection_observations").toString())
        }
    }

    @Test fun displayProtectionCanRefreshWhileCampaignReconciliationWaitsOnNetwork() {
        val (coordinator, exchange) = open(NativeFuturesCampaignCoordinator.Direction.LONG)
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        exchange.beforeRequest = { request, _ ->
            if (Thread.currentThread().name == "test-slow-reconcile" &&
                request.url.encodedPath == "/fapi/v3/account") {
                entered.countDown(); check(release.await(10, TimeUnit.SECONDS))
            }
        }
        val task = Thread({ coordinator.reconcile() }, "test-slow-reconcile")
        task.start()
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val snapshot = coordinator.protectionDisplaySnapshot()
            assertEquals("OWNED_STOP_SEEN", snapshot.observations.getJSONObject(0).getString("stop_proof"))
            assertTrue(coordinator.status().getBoolean("reconciliation_running"))
            assertFalse(coordinator.status().getBoolean("ready_for_new_entry"))
            assertEquals(0, coordinator.operatorSupervisionsSnapshot().length())
        } finally { release.countDown(); task.join(5_000L) }
        assertFalse(task.isAlive)
    }

    @Test fun oldSignedFlatExitCannotBecomePendingWhenAnotherCampaignOpens() {
        for (direction in NativeFuturesCampaignCoordinator.Direction.entries) {
            var time = System.currentTimeMillis() - 60_000L
            val (coordinator, exchange) = open(direction, journal=SettlementTestStore(), clock = { time }, settlementQualified=true)
            time += 10_000
            val closed = coordinator.closePosition("BTCUSDT", direction, "1", "W2X_OLD", "MANUAL_EXIT")
            assertTrue(closed.toString(), closed.optBoolean("ok"))
            assertTrue(coordinator.reconcile().getBoolean("ok"))
            val oldExit = CockpitDiagnostics.rows(coordinator.intentsSnapshot()).single { it.optString("intent_role") == "EXIT" }
            val originalFlatAt = oldExit.getLong("confirmed_flat_at_ms")
            time += 10_000
            exchange.mark = 100.0 // a fresh trigger must still be ahead of the market
            // Stable protection IDs include the entry ID suffix; a separate
            // campaign must have its own suffix as real H1 intents do.
            val next = plan(direction, prefix = "W2E_NEXT_").let { it.copy(clientId = it.clientId + "_NEXT") }
            val acceptedNext = coordinator.submitPendingEntry(next)
            assertTrue(acceptedNext.toString(), acceptedNext.getBoolean("accepted"))
            exchange.fill(pendingClientId = next.clientId, childOrderId = "43")
            exchange.orders.getValue("43").put("type", "MARKET")
            time += 1_000
            val current = coordinator.reconcile()
            assertTrue(current.toString(), current.getBoolean("ok"))
            val exit = CockpitDiagnostics.rows(coordinator.intentsSnapshot()).single { it.optString("intent_role") == "EXIT" }
            assertEquals("EXIT_CONFIRMED", exit.getString("exchange_status"))
            assertEquals(originalFlatAt, exit.getLong("confirmed_flat_at_ms"))
            assertTrue(exit.getBoolean("historical_flat_proof_preserved"))
            assertEquals("OPEN_PROTECTED", coordinator.state.name)
            assertTrue(CockpitDiagnostics.rows(coordinator.status().getJSONArray("pending_intent_details"))
                .none { it.optString("role") == "EXIT" })
            assertEquals(1, exchange.posts("/fapi/v1/order"))
        }
    }


    @Test fun selectableTenXLeverageAllowsProtectedPositionWithVerifiedMarginForBothDirections() {
        // 10x is a requested exchange parameter, NOT 10x risk: Binance
        // bracket, structural stop and initial margin are checked by the
        // production coordinator prior to every Futures order.
        for (direction in NativeFuturesCampaignCoordinator.Direction.entries) {
            val (coordinator, exchange)=open(direction,10,journal=SettlementTestStore(),settlementQualified=true)
            assertEquals(10,exchange.leverage)
            assertTrue(coordinator.isManagedOpenPosition("BTCUSDT",direction))
            assertTrue(coordinator.closePosition("BTCUSDT",direction,"1",
                "W2X_10X_${direction.name}","MANUAL_EXIT").getBoolean("ok"))
            assertEquals(0.0,exchange.quantity,0.0)
        }
    }

    @Test fun unsafe125xInitialMarginAndInvalid126xAreRejectedBeforeBinanceOrder() {
        for (direction in NativeFuturesCampaignCoordinator.Direction.entries) {
            for (leverage in listOf(125,126)) {
                val exchange=Exchange(direction)
                val coordinator=NativeFuturesCampaignCoordinator(Journal()) {exchange.adapter()}
                assertTrue(coordinator.reconcile().getBoolean("ok"))
                val rejected=coordinator.submitPendingEntry(plan(direction,leverage))
                assertFalse(rejected.toString(),rejected.optBoolean("accepted"))
                assertTrue(rejected.toString(),rejected.has("blocker"))
                assertEquals(0,exchange.posts("/fapi/v1/order"))
                assertEquals(0,exchange.posts("/fapi/v1/algoOrder"))
            }
        }
    }

    @Test fun bookNativeTc2CanLowerUnsafeConfiguredLeverageButGeneric125xStaysRejected() {
        for (direction in NativeFuturesCampaignCoordinator.Direction.entries) {
            val exchange = Exchange(direction)
            val coordinator = NativeFuturesCampaignCoordinator(Journal()) { exchange.adapter() }
            assertTrue(coordinator.reconcile().getBoolean("ok"))
            val native = plan(direction, 125, prefix = "W2H_").copy(
                signalType = "FRACTAL",
                signalId = "H1_TC2_SAFE_LEVERAGE_${direction.name}",
                signalBarTimeMs = System.currentTimeMillis() - 3_600_000L,
                allowSafeLeverageFallback = true
            )
            val admitted = coordinator.submitPendingEntry(native)
            assertTrue(admitted.toString(), admitted.optBoolean("accepted"))
            assertTrue(exchange.leverage in 1..124)
            val stored = coordinator.intentsSnapshot().getJSONObject(0)
            assertEquals(125, stored.getInt("configured_leverage_cap"))
            assertEquals(exchange.leverage, stored.getInt("requested_leverage"))
            assertTrue(stored.getBoolean("leverage_auto_reduced_for_structural_stop"))
            assertEquals(1, exchange.posts("/fapi/v1/algoOrder"))
        }
    }

    @Test fun roundedSignedEntryPriceCannotLeaveFilledLongOrShortWithoutBinanceStop() {
        // Regression: a strict 1e-8 comparison against the exchange's
        // positionRisk entryPrice previously threw before STOP_MARKET POST,
        // as observed in LTCUSDT Nov 02 diagnostics.
        for (direction in NativeFuturesCampaignCoordinator.Direction.entries) {
            val exchange = Exchange(direction)
            val journal = Journal()
            val coordinator = NativeFuturesCampaignCoordinator(journal) { exchange.adapter() }
            assertTrue(coordinator.reconcile().getBoolean("ok"))
            val pending = plan(direction)
            assertTrue(coordinator.submitPendingEntry(pending).getBoolean("accepted"))
            exchange.fill()
            // Signed order avgPrice is unchanged. Binance positionRisk can
            // round independently within a validated tick of 0.1 here.
            exchange.entry += if (direction.name == "LONG") 0.04 else -0.04
            val protection = coordinator.reconcile()
            assertTrue(protection.toString(), protection.getBoolean("ok"))
            assertEquals("OPEN_PROTECTED", coordinator.state.name)
            assertEquals(1, exchange.algos.values.count {
                it.optString("closePosition") == "true" &&
                    it.optString("algoStatus") == "NEW"
            })
            val owner = coordinator.intentsSnapshot().getJSONObject(0)
            assertEquals("PROTECTED", owner.getString("protection_status"))
            assertEquals(exchange.entry.toString(), owner.getString("actual_entry_price"))
            assertTrue(coordinator.reconcile().getBoolean("ok"))
            assertEquals(2, exchange.posts("/fapi/v1/algoOrder"))
        }
    }

    @Test fun materialSignedEntryPriceConflictIsExplicitlyQuarantinedWithoutStopOrNewEntry() {
        for (direction in NativeFuturesCampaignCoordinator.Direction.entries) {
            val exchange = Exchange(direction)
            val coordinator = NativeFuturesCampaignCoordinator(Journal()) { exchange.adapter() }
            assertTrue(coordinator.reconcile().getBoolean("ok"))
            assertTrue(coordinator.submitPendingEntry(plan(direction)).getBoolean("accepted"))
            exchange.fill()
            val originalEntry = exchange.entry
            exchange.entry += if (direction.name == "LONG") 0.4 else -0.4
            val conflict = coordinator.reconcile()
            assertFalse(conflict.toString(), conflict.getBoolean("ok"))
            assertEquals("POSITION_UNPROTECTED", coordinator.state.name)
            assertTrue(conflict.toString(),
                conflict.optString("blocker").contains("SIGNED_ENTRY_PRICE_CONFLICT_ON"))
            assertEquals(0, exchange.algos.values.count { it.optString("closePosition") == "true" })
            assertFalse(coordinator.status().getBoolean("ready_for_new_entry"))
            assertEquals("ENTRY_FILL_PRICE_MISMATCH_UNVERIFIED",
                coordinator.status().getJSONArray("exchange_protection_observations")
                    .getJSONObject(0).getString("stop_proof"))
            exchange.entry = originalEntry
            val recovered = coordinator.reconcile()
            assertTrue(recovered.toString(), recovered.getBoolean("ok"))
            assertEquals("OPEN_PROTECTED", coordinator.state.name)
            assertEquals(1, exchange.algos.values.count {
                it.optString("closePosition") == "true" &&
                    it.optString("algoStatus") == "NEW"
            })
        }
    }

    @Test fun bookH1W2HStopsMustBePlacedAndConfirmedAfterBothLongAndShortFills() {
        // Production book H1 client IDs start with W2H_ (not W2E_).
        // Before the regression fix the live Binance position was detected
        // but matchingIntent was null, despite the durable structural stop;
        // no protective algo was ever submitted for a filled WM3 entry.
        for (direction in listOf(NativeFuturesCampaignCoordinator.Direction.LONG,NativeFuturesCampaignCoordinator.Direction.SHORT)) {
            val exchange=Exchange(direction)
            val journal=Journal()
            val coordinator=NativeFuturesCampaignCoordinator(journal) { exchange.adapter() }
            val first=coordinator.reconcile()
            assertTrue(first.toString(),first.optBoolean("ok"))
            val bookId=williamsBookH1ClientId(
                "BTCUSDT", "BTCUSDT:1h:"+(if(direction.name=="LONG") "FRACTAL" else "SHORT_FRACTAL")+":1792504800000"
            )
            assertTrue(bookId.startsWith("W2H_"))
            val intent=plan(direction).copy(clientId=bookId)
            val accepted=coordinator.submitPendingEntry(intent)
            assertTrue(accepted.toString(),accepted.getBoolean("accepted"))
            assertEquals(1,exchange.posts("/fapi/v1/algoOrder"))
            exchange.fill()
            val protection=coordinator.reconcile()
            assertTrue(protection.toString(),protection.getBoolean("ok"))
            assertEquals("OPEN_PROTECTED",coordinator.state.name)
            val owner=coordinator.intentsSnapshot().getJSONObject(0)
            assertEquals("PROTECTED",owner.getString("protection_status"))
            // A signed exchange stop observation is NOT a Binance creation
            // timestamp; retain the first observed instant across refreshes.
            val firstSignedStop = owner.getLong("first_signed_stop_observed_at_ms")
            assertTrue(firstSignedStop > 0L)
            val diagnostic = coordinator.status().getJSONArray("pending_intent_details").getJSONObject(0)
            assertEquals(firstSignedStop, diagnostic.getLong("first_signed_stop_observed_at_ms"))
            assertTrue(diagnostic.getLong("protection_attempt_at_ms") > 0L)
            assertTrue(coordinator.reconcile().getBoolean("ok"))
            assertEquals(firstSignedStop, coordinator.intentsSnapshot().getJSONObject(0)
                .getLong("first_signed_stop_observed_at_ms"))
            assertEquals(bookId,owner.getString("client_id"))
            assertTrue(owner.getString("protection_client_id").isNotBlank())
            assertEquals(2,exchange.posts("/fapi/v1/algoOrder"))
            assertEquals(1,exchange.algos.values.count { it.optString("closePosition")=="true" && it.optString("algoStatus")=="NEW" })
            assertTrue(coordinator.reconcile().getBoolean("ok"))
            assertEquals(2,exchange.posts("/fapi/v1/algoOrder")) // never duplicate protection
        }
    }

    @Test fun unknownManualClientPrefixNeverAuthorizesAutomaticProtectionMutation() {
        val exchange=Exchange(NativeFuturesCampaignCoordinator.Direction.LONG)
        val journal=Journal()
        val coordinator=NativeFuturesCampaignCoordinator(journal) { exchange.adapter() }
        assertTrue(coordinator.reconcile().getBoolean("ok"))
        assertTrue(coordinator.submitPendingEntry(
            plan(NativeFuturesCampaignCoordinator.Direction.LONG,prefix="USER_MANUAL_")
        ).getBoolean("accepted"))
        exchange.fill()
        val result=coordinator.reconcile()
        assertFalse(result.toString(),result.optBoolean("ok"))
        assertEquals(1,exchange.posts("/fapi/v1/algoOrder"))
        assertEquals(0,exchange.algos.values.count { it.optString("closePosition")=="true" })
        assertEquals("POSITION_UNPROTECTED",coordinator.state.name)
    }

    @Test fun passportPreparedCommitPrecedesAnyEntryMutationInBothDirections() {
        for(direction in NativeFuturesCampaignCoordinator.Direction.entries) {
            val exchange=Exchange(direction);val journal=Journal()
            val coordinator=NativeFuturesCampaignCoordinator(journal) { exchange.adapter() }
            val events=mutableListOf<JSONObject>()
            coordinator.setEntryPassportAuditSink { event->
                if(event.getString("phase")=="PREPARED") {
                    assertEquals(0,exchange.posts("/fapi/v1/marginType"))
                    assertEquals(0,exchange.posts("/fapi/v1/leverage"))
                    assertEquals(0,exchange.posts("/fapi/v1/algoOrder"))
                }
                events+=JSONObject(event.toString());events.size.toLong()
            }
            assertTrue(coordinator.reconcile().getBoolean("ok"))
            val p=plan(direction).copy(signalId="signal",signalType="FRACTAL",signalReason="H1 fractal")
            assertTrue(coordinator.submitPendingEntry(p).getBoolean("accepted"))
            assertEquals(listOf("PREPARED","COORDINATOR_RETURNED"),events.map { it.getString("phase") })
            assertEquals(1,events.map { it.getString("attempt_id") }.distinct().size)
            assertEquals("signal",events.last().getString("signal_id"))
            assertFalse(events.last().getBoolean("m15_confirmation_required"))
            val trace=JSONObject(journal.readState("decision_execution_BTCUSDT")!!)
            assertEquals(2L,trace.getLong("audit_event_id"))
            assertEquals(p.signalReason,trace.getString("signal_reason"))
            assertEquals(1,exchange.posts("/fapi/v1/algoOrder"))
            exchange.fill()
            assertTrue(coordinator.reconcile().getBoolean("ok"))
            val passport=williamsEntryPassport("BTCUSDT",trace,coordinator.intentsSnapshot(),null,
                System.currentTimeMillis()+1000L,true)
            assertTrue(passport.toString(),passport.getBoolean("identity_match"))
            assertEquals(passport.toString(),"EXCHANGE_PROTECTION_OBSERVED",
                passport.getString("protection_observation"))
        }
    }

    @Test fun passportAuditFailureBeforeSubmissionDoesNotReachAnyMutation() {
        for(direction in NativeFuturesCampaignCoordinator.Direction.entries) {
            val exchange=Exchange(direction)
            val coordinator=NativeFuturesCampaignCoordinator(Journal()) { exchange.adapter() }
            coordinator.setEntryPassportAuditSink { 0L }
            assertTrue(coordinator.reconcile().getBoolean("ok"))
            val result=coordinator.submitPendingEntry(plan(direction))
            assertFalse(result.getBoolean("accepted"))
            assertTrue(result.getBoolean("safe_rejection"))
            assertFalse(result.getBoolean("mutation_attempted"))
            assertEquals(0,exchange.requests.count { it.method=="POST" })
            assertEquals("READY",coordinator.state.name)
        }
    }

    @Test fun passportOutcomeFailureAfterAcceptanceNeverRetriesTheFinancialEffect() {
        val direction=NativeFuturesCampaignCoordinator.Direction.LONG
        val exchange=Exchange(direction);val journal=Journal()
        val coordinator=NativeFuturesCampaignCoordinator(journal) { exchange.adapter() }
        coordinator.setEntryPassportAuditSink { event->if(event.getString("phase")=="PREPARED") 1L else 0L }
        assertTrue(coordinator.reconcile().getBoolean("ok"))
        val result=coordinator.submitPendingEntry(plan(direction))
        assertTrue(result.getBoolean("accepted"))
        assertEquals("OUTCOME_WRITE_FAILED_RECONCILE_REQUIRED",result.getString("passport_audit_status"))
        assertEquals(1,exchange.posts("/fapi/v1/algoOrder"))
        exchange.fill()
        assertTrue(coordinator.reconcile().getBoolean("ok"))
        assertEquals("OPEN_PROTECTED",coordinator.state.name)
    }

    @Test fun thrownAdmissionFailureRemainsUnknownInTheDurablePassport() {
        val direction=NativeFuturesCampaignCoordinator.Direction.SHORT
        val exchange=Exchange(direction);val journal=Journal()
        var failRead=false
        val coordinator=NativeFuturesCampaignCoordinator(journal) {
            check(!failRead) { "lost adapter response" };exchange.adapter()
        }
        val events=mutableListOf<JSONObject>()
        coordinator.setEntryPassportAuditSink { events+=JSONObject(it.toString());events.size.toLong() }
        assertTrue(coordinator.reconcile().getBoolean("ok"))
        failRead=true
        val failure=runCatching { coordinator.submitPendingEntry(plan(direction)) }.exceptionOrNull()
        assertNotNull("An exception must reach the outer coordinator wrapper",failure)
        assertEquals(listOf("PREPARED","EXECUTION_EXCEPTION_UNVERIFIED"),
            events.map { it.getString("phase") })
        val trace=JSONObject(journal.readState("decision_execution_BTCUSDT")!!)
        assertTrue(trace.getJSONObject("outcome").getBoolean("outcome_unknown"))
        assertTrue(trace.getJSONObject("outcome").isNull("mutation_attempted"))
        assertEquals(0,exchange.requests.count { it.method=="POST" })
    }


    @Test fun triggeringAndTriggeredAreReconciledWithoutDuplicateOrdersAndRecoveredFillsAreProtected() {
        for(direction in NativeFuturesCampaignCoordinator.Direction.entries) for(status in listOf("TRIGGERING","TRIGGERED")) {
            val exchange=Exchange(direction);val journal=Journal()
            val coordinator=NativeFuturesCampaignCoordinator(journal) { exchange.adapter() }
            assertTrue(coordinator.reconcile().getBoolean("ok"))
            assertTrue(coordinator.submitPendingEntry(plan(direction)).getBoolean("accepted"))
            exchange.algos.values.single().put("algoStatus",status).put("actualOrderId","42")
            // The signed parent may expose its child id before GET /order can see it.
            val observed=coordinator.reconcile()
            assertTrue(observed.toString(),observed.getBoolean("ok"))
            assertEquals("ENTRY_PENDING",coordinator.state.name)
            assertFalse(coordinator.status().getBoolean("ready_for_new_entry"))
            assertEquals(status,coordinator.intentsSnapshot().getJSONObject(0).getString("order_status"))
            val recovered=NativeFuturesCampaignCoordinator(journal) { exchange.adapter() }
            assertTrue(recovered.reconcile().getBoolean("ok"))
            assertEquals(1,exchange.posts("/fapi/v1/algoOrder"))
            exchange.fill(childClientId="exchange-child-42")
            assertTrue(recovered.reconcile().getBoolean("ok"))
            assertEquals("OPEN_PROTECTED",recovered.state.name)
            assertEquals("PROTECTED",recovered.intentsSnapshot().getJSONObject(0).getString("protection_status"))
            assertEquals(2,exchange.posts("/fapi/v1/algoOrder")) // exactly one entry and one protective stop
        }
    }

    @Test fun unsupportedAlgoStatusStillFailsClosed() {
        val exchange=Exchange(NativeFuturesCampaignCoordinator.Direction.LONG)
        val coordinator=NativeFuturesCampaignCoordinator(Journal()) { exchange.adapter() }
        coordinator.reconcile();assertTrue(coordinator.submitPendingEntry(plan(NativeFuturesCampaignCoordinator.Direction.LONG)).getBoolean("accepted"))
        exchange.algos.values.single().put("algoStatus","UNKNOWN_FUTURE_STATUS")
        assertFalse(coordinator.reconcile().getBoolean("ok"))
        assertEquals("RECONCILE_REQUIRED",coordinator.state.name)
        assertEquals(1,exchange.posts("/fapi/v1/algoOrder"))
    }

    @Test fun triggeringOnAnotherSymbolStillRefreshesAndTrailsTheExistingPositionProtection() {
        val side=NativeFuturesCampaignCoordinator.Direction.LONG
        var now=System.currentTimeMillis()
        val exchange=Exchange(side);val journal=Journal()
        val coordinator=NativeFuturesCampaignCoordinator(journal,clock={now}) { exchange.adapter() }
        coordinator.reconcile();assertTrue(coordinator.submitPendingEntry(plan(side)).getBoolean("accepted"))
        exchange.fill();assertTrue(coordinator.reconcile().getBoolean("ok"))
        val before=coordinator.intentsSnapshot().getJSONObject(0).getLong("last_reconciled_ms")
        val pending=JSONObject().put("intent_role","ENTRY").put("symbol","ETHUSDT")
            .put("direction","SHORT").put("kind","STOP").put("client_id","W2E_ETH_TEST_TRIGGERING")
            .put("quantity","0.1").put("entry_price","99").put("protective_stop","105")
            .put("initial_protective_stop","105").put("requested_leverage",5).put("risk_pct",.001)
            .put("order_status","NEW").put("exchange_status","NEW").put("campaign_status","ENTRY_PENDING")
            .put("strategy_profile",williamsTc2Profile).put("strategy_ownership_verified",true).put("created_at_ms",now)
        val rows=coordinator.intentsSnapshot().put(pending)
        journal.writeState("futures_campaign_intents_v2",rows.toString())
        // Simulated signed GET must have a real positive Binance Algo ID,
        // explicit one-way mode, and the same client identity as the journal.
        // An arbitrary mock string is not accepted as exchange ownership.
        exchange.algos["eth-trigger"]=JSONObject().put("symbol","ETHUSDT").put("algoId","430002")
            .put("clientAlgoId","W2E_ETH_TEST_TRIGGERING").put("side","SELL").put("algoStatus","TRIGGERING")
            .put("positionSide","BOTH").put("workingType","CONTRACT_PRICE")
            .put("orderType","STOP_MARKET").put("triggerPrice","99").put("quantity","0.1").put("actualOrderId","")
        now+=10_000
        val result=coordinator.reconcile();assertTrue(result.toString(),result.getBoolean("ok"))
        assertFalse(coordinator.status().getBoolean("ready_for_new_entry"))
        val owner=coordinator.intentsSnapshot().getJSONObject(0)
        assertTrue(owner.getLong("last_reconciled_ms")>before)
        assertEquals("PROTECTED",owner.getString("protection_status"))
        val trail=coordinator.trailProtectiveStop("BTCUSDT",side,"96","W2PS_MTF_OTHER_SYMBOL")
        assertTrue(trail.toString(),trail.getBoolean("ok"))
    }

    @Test fun productionMtfGateRejectsH1OnlyPlansBeforeAccountOrOrderMutations() {
        val exchange=Exchange(NativeFuturesCampaignCoordinator.Direction.LONG)
        val coordinator=NativeFuturesCampaignCoordinator(Journal()) { exchange.adapter() }
        coordinator.requireM15FractalForAutomatedEntries=true;coordinator.reconcile()
        val rejected=coordinator.submitPendingEntry(plan(NativeFuturesCampaignCoordinator.Direction.LONG))
        assertFalse(rejected.getBoolean("accepted"))
        assertTrue(rejected.getString("blocker").contains("M15_FRACTAL_PROOF_REQUIRED"))
        assertEquals(0,exchange.posts("/fapi/v1/algoOrder"));assertEquals(0,exchange.posts("/fapi/v1/leverage"))
    }

    @Test fun finalM15VerifierRunsAfterLeverageAndCanRejectWithoutPlacingAnEntry() {
        val now=java.time.Instant.parse("2026-10-19T12:00:00Z").toEpochMilli()
        val side=NativeFuturesCampaignCoordinator.Direction.LONG
        val exchange=Exchange(side);val journal=Journal()
        val coordinator=NativeFuturesCampaignCoordinator(journal,clock={now}) { exchange.adapter() }
        coordinator.requireM15FractalForAutomatedEntries=true
        val parent=WilliamsH1Parent("BTCUSDT:1h:REVERSAL:parent","LONG",now-3*WILLIAMS_H1_MS,108.0,90.0)
        val child=WilliamsM15Entry(parent,now-3*WILLIAMS_M15_MS,now,101.0,95.0,94.0,.1)
        var configured=false;var verified=false
        exchange.afterLeverage={configured=true}
        coordinator.m15EntryVerifier={assertTrue(configured);verified=true;error("M15_CONTEXT_CHANGED_DURING_LEVERAGE")}
        coordinator.reconcile()
        val rejected=coordinator.submitPendingEntry(plan(side).copy(signalId=parent.signalId,signalBarTimeMs=parent.signalAt,
            setupContext=JSONObject().put("mtf_entry",child.toJson()).toString()))
        assertTrue(verified);assertFalse(rejected.getBoolean("accepted"))
        assertFalse(rejected.getBoolean("order_mutation_attempted"))
        assertEquals(0,exchange.posts("/fapi/v1/algoOrder"))
        assertEquals("REJECTED",coordinator.intentsSnapshot().getJSONObject(0).getString("order_status"))
    }

    @Test fun defaultPolicyAdmitsAtNightWhileCustomPolicyRejectsBeforeAnyOrder() {
        for(hour in listOf(1,21)) {
            val now=java.time.Instant.parse("2026-10-19T00:00:00Z").toEpochMilli()+hour*3_600_000L
            val exchange=Exchange(NativeFuturesCampaignCoordinator.Direction.LONG)
            var policy=WilliamsEntryTimePolicy()
            val coordinator=NativeFuturesCampaignCoordinator(Journal(),clock={now}) { exchange.adapter() }
            coordinator.setEntryTimePolicyProvider { policy };assertTrue(coordinator.reconcile().getBoolean("ok"))
            policy=WilliamsEntryTimePolicy("UTC_WINDOW","08:00","20:00")
            val rejected=coordinator.submitPendingEntry(plan(NativeFuturesCampaignCoordinator.Direction.LONG))
            assertFalse(rejected.getBoolean("accepted"));assertTrue(rejected.getString("blocker").contains("ENTRY_TIME_POLICY_BLOCKED"))
            assertEquals(0,exchange.posts("/fapi/v1/algoOrder"));assertEquals(0,exchange.posts("/fapi/v1/leverage"))
            policy=WilliamsEntryTimePolicy()
            assertTrue(coordinator.submitPendingEntry(plan(NativeFuturesCampaignCoordinator.Direction.LONG)).getBoolean("accepted"))
            assertEquals(1,exchange.posts("/fapi/v1/algoOrder"))
        }
    }

    @Test fun aNewOpposingH1EventDuringLeverageRevokesM15BeforeAnyEntryPost() {
        val now=java.time.Instant.parse("2026-10-19T12:00:00Z").toEpochMilli()
        for(side in NativeFuturesCampaignCoordinator.Direction.entries) {
            val short=side==NativeFuturesCampaignCoordinator.Direction.SHORT
            val exchange=Exchange(side)
            val coordinator=NativeFuturesCampaignCoordinator(Journal(),clock={now}) { exchange.adapter() }
            coordinator.requireM15FractalForAutomatedEntries=true
            val base=plan(side)
            val parent=WilliamsH1Parent("parent:"+side.name,side.name,now-3*WILLIAMS_H1_MS,
                if(short) 92.0 else 108.0,if(short) 110.0 else 90.0)
            val child=WilliamsM15Entry(parent,now-3*WILLIAMS_M15_MS,now,
                base.entryPrice.toDouble(),base.protectiveStop.toDouble(),if(short) 106.0 else 94.0,.1)
            var opposingAvailable=false
            exchange.afterLeverage={opposingAvailable=true}
            coordinator.m15EntryVerifier={
                val source=WilliamsScenarioSignal("later",if(short) "LONG" else "SHORT",williamsTc2Profile,
                    "STOP_ENTRY",now-WILLIAMS_H1_MS,if(short) 99.0 else 101.0,
                    if(short) 90.0 else 110.0,now+4*WILLIAMS_H1_MS)
                val assessment=assessWilliamsScenarioOpposition(side.name,parent.knownAt,
                    if(opposingAvailable) listOf(source) else emptyList(),emptyList(),100.0,now)
                check(assessment.blocker==null) { assessment.blocker.orEmpty() }
            }
            coordinator.reconcile()
            val rejected=coordinator.submitPendingEntry(base.copy(signalId=parent.signalId,signalBarTimeMs=parent.signalAt,
                setupContext=JSONObject().put("mtf_entry",child.toJson()).toString()))
            assertTrue(opposingAvailable)
            assertFalse(rejected.toString(),rejected.getBoolean("accepted"))
            assertTrue(rejected.toString(),rejected.getString("blocker").contains("H1_PARENT_OPPOSITE_TRIGGERED"))
            assertEquals(0,exchange.posts("/fapi/v1/algoOrder"))
        }
    }
    @Test fun finalPolicyChangeDuringAccountConfigurationCannotSubmitAPhantomOrder() {
        val now=java.time.Instant.parse("2026-10-19T21:00:00Z").toEpochMilli()
        val exchange=Exchange(NativeFuturesCampaignCoordinator.Direction.LONG);var policy=WilliamsEntryTimePolicy()
        val coordinator=NativeFuturesCampaignCoordinator(Journal(),clock={now}) { exchange.adapter() }
        coordinator.setEntryTimePolicyProvider { policy };coordinator.reconcile()
        exchange.afterLeverage={ policy=WilliamsEntryTimePolicy("UTC_WINDOW","08:00","20:00") }
        val rejected=coordinator.submitPendingEntry(plan(NativeFuturesCampaignCoordinator.Direction.LONG))
        assertFalse(rejected.getBoolean("accepted"));assertFalse(rejected.getBoolean("order_mutation_attempted"))
        assertTrue(rejected.getString("error").contains("ENTRY_TIME_POLICY_BLOCKED_BEFORE_SUBMISSION"))
        assertEquals(0,exchange.posts("/fapi/v1/algoOrder"))
        assertEquals("REJECTED",coordinator.intentsSnapshot().getJSONObject(0).getString("order_status"))
    }
    private fun bindCanceledZeroChild(exchange:Exchange,parent:JSONObject) {
        parent.put("actualOrderId","42")
        exchange.orders["42"]=JSONObject().put("symbol",exchange.symbol).put("orderId","42")
            .put("clientOrderId","MODELED_ZERO_CHILD").put("side",parent.getString("side"))
            .put("positionSide","BOTH").put("type","MARKET").put("reduceOnly",false)
            .put("status","CANCELED").put("origQty",parent.getString("quantity"))
            .put("executedQty","0").put("avgPrice","0")
        exchange.positionSnapshotTransform={a->if(a.length()==0) SettlementFixture.flat() else a}
    }

    @Test fun closedPolicyStillAllowsCancellationRecoveryAndFillProtection() {
        for(filled in listOf(false,true)) {
            val now=java.time.Instant.parse("2026-10-19T21:00:00Z").toEpochMilli()
            val exchange=Exchange(NativeFuturesCampaignCoordinator.Direction.LONG);var policy=WilliamsEntryTimePolicy()
            val coordinator=NativeFuturesCampaignCoordinator(SettlementTestStore(),clock={now}) { exchange.adapter() }
            coordinator.setEntryTimePolicyProvider { policy };coordinator.reconcile()
            assertTrue(coordinator.submitPendingEntry(plan(NativeFuturesCampaignCoordinator.Direction.LONG)).getBoolean("accepted"))
            policy=WilliamsEntryTimePolicy("UTC_WINDOW","08:00","20:00")
            if(filled) {
                exchange.fill();assertTrue(coordinator.reconcile().getBoolean("ok"))
                assertEquals("OPEN_PROTECTED",coordinator.state.name)
                assertTrue(exchange.algos.values.any { it.optString("closePosition")=="true" && it.optString("algoStatus")=="NEW" })
            } else {
                exchange.afterAlgoMutation={req,parent -> if(req.method=="DELETE") bindCanceledZeroChild(exchange,parent) }
                exchange.loseCancelReply=true
                assertFalse(coordinator.cancelPendingEntries("OUTSIDE_CONFIGURED_ENTRY_TIME").getBoolean("ok"))
                assertEquals("CANCEL_SUBMISSION_UNKNOWN",coordinator.intentsSnapshot().getJSONObject(0).getString("order_status"))
                val deletes=exchange.requests.count { it.method=="DELETE" }
                exchange.loseCancelReply=false
                assertTrue(coordinator.cancelPendingEntries("OUTSIDE_CONFIGURED_ENTRY_TIME").getBoolean("ok"))
                assertEquals(deletes,exchange.requests.count { it.method=="DELETE" })
                assertEquals("CANCELED",coordinator.intentsSnapshot().getJSONObject(0).getString("order_status"))
                assertEquals(1,exchange.posts("/fapi/v1/algoOrder"))
            }
        }
    }

    @Test fun diagnosticPersistenceFailureDoesNotRetryAnAcceptedOrder() {
        val journal=Journal();val exchange=Exchange(NativeFuturesCampaignCoordinator.Direction.LONG)
        val coordinator=NativeFuturesCampaignCoordinator(journal) { exchange.adapter() }
        assertTrue(coordinator.reconcile().getBoolean("ok"))
        journal.rejectDecisionWrites=true
        val accepted=coordinator.submitPendingEntry(plan(NativeFuturesCampaignCoordinator.Direction.LONG))
        assertTrue(accepted.toString(),accepted.getBoolean("accepted"))
        assertEquals(1,exchange.posts("/fapi/v1/algoOrder"))
        assertNull(journal.readState("decision_execution_BTCUSDT"))
        exchange.fill();assertTrue(coordinator.reconcile().getBoolean("ok"))
        assertEquals("OPEN_PROTECTED",coordinator.state.name)
    }

    @Test fun rejectedPlansHaveTheirOwnDecisionProofAndCannotReachTheExchange() {
        val journal=Journal();val exchange=Exchange(NativeFuturesCampaignCoordinator.Direction.LONG)
        val coordinator=NativeFuturesCampaignCoordinator(journal) { exchange.adapter() }
        assertTrue(coordinator.reconcile().getBoolean("ok"))
        val invalid=plan(NativeFuturesCampaignCoordinator.Direction.LONG).copy(riskPct=.5)
        val result=coordinator.submitPendingEntry(invalid)
        assertFalse(result.getBoolean("accepted"))
        val trace=JSONObject(requireNotNull(journal.readState("decision_execution_BTCUSDT")))
        assertFalse(trace.getJSONObject("outcome").getBoolean("mutation_attempted"))
        assertTrue(trace.getJSONObject("outcome").getString("blocker").contains("risk"))
        assertEquals(0,exchange.posts("/fapi/v1/algoOrder"))
    }

    /** Arrange a persisted pre-upgrade filled source; never enable new observer orders. */
    private fun markLegacySource(journal:FuturesCampaignStateStore,coordinator:NativeFuturesCampaignCoordinator,source:String,type:String) {
        val rows=coordinator.intentsSnapshot()
        rows.getJSONObject(0).put("strategy_profile",source).put("signal_type",type)
        assertTrue(journal.writeState("futures_campaign_intents_v2",rows.toString()))
    }

    @Test fun cancellationMustNotDeleteAlreadyTerminalParentOrReleaseUnprovenChildRisk() {
        for(direction in NativeFuturesCampaignCoordinator.Direction.entries) {
            for(scenario in listOf("FILLED", "FINISHED", "CANCELED_WITH_CHILD", "CANCELED_MISSING_CHILD_FIELD", "CANCELED_ZERO_PROVEN")) {
                val exchange=Exchange(direction)
                val journal=SettlementTestStore()
                val coordinator=NativeFuturesCampaignCoordinator(journal) { exchange.adapter() }
                assertTrue(coordinator.reconcile().getBoolean("ok"))
                assertTrue(coordinator.submitPendingEntry(plan(direction)).getBoolean("accepted"))
                val parent=exchange.algos.values.single()
                when(scenario) {
                    "FILLED", "FINISHED" -> parent.put("algoStatus",scenario)
                    "CANCELED_WITH_CHILD" -> parent.put("algoStatus","CANCELED").put("actualOrderId","42")
                    "CANCELED_MISSING_CHILD_FIELD" -> { parent.put("algoStatus","CANCELED"); parent.remove("actualOrderId") }
                    else -> { parent.put("algoStatus","CANCELED");bindCanceledZeroChild(exchange,parent) }
                }
                val deletes=exchange.requests.count { it.method=="DELETE" }
                val outcome=coordinator.cancelPendingEntries("R59_STALE_PENDING_STATE")
                val view=coordinator.intentsSnapshot();val intent=view.getJSONObject(0)
                assertEquals(scenario,deletes,exchange.requests.count { it.method=="DELETE" })
                assertEquals(scenario,scenario=="CANCELED_ZERO_PROVEN",outcome.getBoolean("ok"))
                assertEquals(scenario,scenario!="CANCELED_ZERO_PROVEN",isEntryCampaignReserved(intent,view))
                if(scenario!="CANCELED_ZERO_PROVEN") assertFalse(coordinator.status().getBoolean("ready_for_new_entry"))
                if(scenario=="CANCELED_WITH_CHILD" || scenario=="CANCELED_MISSING_CHILD_FIELD") {
                    val restart=NativeFuturesCampaignCoordinator(journal) { exchange.adapter() }
                    restart.reconcile()
                    assertTrue(scenario,isEntryCampaignReserved(restart.intentsSnapshot().getJSONObject(0)))
                    assertEquals(1,exchange.posts("/fapi/v1/algoOrder"))
                }
            }
        }
    }

    @Test fun r109AdditionCancellationRequiresChildFinalityEvenWithAnOpenOwner() {
        for (direction in NativeFuturesCampaignCoordinator.Direction.entries) {
            for (scenario in listOf("ZERO", "MISSING_CHILD", "SPAWNED_CHILD", "FINISHED")) {
                val exchange=Exchange(direction); val journal=Journal(); var now=System.currentTimeMillis()
                fun coordinator()=NativeFuturesCampaignCoordinator(journal,clock={now}) { exchange.adapter() }
                val c=coordinator(); assertTrue(c.reconcile().getBoolean("ok"))
                val initial=plan(direction).copy(strategyProfile=williamsTc2Profile,signalType="FRACTAL",signalBarTimeMs=now-7_200_000L)
                assertTrue(c.submitPendingEntry(initial).getBoolean("accepted"))
                exchange.fill(); assertTrue(c.reconcile().getBoolean("ok")); now+=3_600_000L
                val addition=initial.copy(kind=NativeFuturesCampaignCoordinator.EntryKind.STOP,quantity="0.1",
                    entryPrice=(exchange.mark+if(direction.name=="LONG") 1 else -1).toString(),clientId="W2A_R109_${direction.name}",riskPct=.001,
                    entryClientId=initial.clientId,signalType="SUPER_AO",executionSemantics="STOP_ENTRY",
                    referenceClose=exchange.mark,signalBarTimeMs=now-3_601_000L)
                val admitted=c.submitPendingEntry(addition); assertTrue(admitted.toString(),admitted.getBoolean("accepted"))
                val parent=exchange.algos.values.single { it.optString("clientAlgoId")==addition.clientId }
                parent.put("algoStatus",if(scenario=="FINISHED") "FINISHED" else "CANCELED")
                when(scenario) {
                    "MISSING_CHILD" -> parent.remove("actualOrderId")
                    "SPAWNED_CHILD" -> parent.put("actualOrderId","42")
                    "ZERO" -> parent.put("actualOrderId","0")
                }
                val before=c.intentsSnapshot(); val owner=before.getJSONObject(0)
                val reservation=futuresCampaignReservedRisk(owner,before)
                val posts=exchange.posts("/fapi/v1/algoOrder");val deletes=exchange.requests.count { it.method=="DELETE" }
                val result=c.cancelPendingEntries("R109_CANCEL_REPLACE_FINALITY","BTCUSDT")
                val rows=c.intentsSnapshot();val child=(0 until rows.length()).map { rows.getJSONObject(it) }.single { it.optString("client_id")==addition.clientId }
                assertEquals(scenario,deletes,exchange.requests.count { it.method=="DELETE" })
                assertEquals(scenario,scenario=="ZERO",result.getBoolean("ok"))
                assertEquals(scenario,if(scenario=="ZERO") "CLOSED_OR_STOPPED" else "FILL_CONFIRMATION_PENDING",campaignLifecycleStatus(child))
                assertEquals(scenario,scenario!="ZERO",futuresAddonRetainsRisk(child))
                if(scenario!="ZERO") {
                    assertEquals(scenario,reservation,futuresCampaignReservedRisk(rows.getJSONObject(0),rows),1e-12)
                    val restarted=coordinator()
                    val replacement=addition.copy(clientId="W2A_R109_REPLACEMENT_${direction.name}",signalBarTimeMs=now-1)
                    assertFalse(scenario,restarted.submitPendingEntry(replacement).getBoolean("accepted"))
                    assertEquals(scenario,posts,exchange.posts("/fapi/v1/algoOrder"))
                    val persisted=restarted.intentsSnapshot(); val persistedChild=(0 until persisted.length()).map { persisted.getJSONObject(it) }.single { it.optString("client_id")==addition.clientId }
                    assertTrue(scenario,futuresAddonRetainsRisk(persistedChild))
                }
            }
        }
    }

    @Test fun terminalNoFillProofRejectsMissingMalformedAndNonzeroStandardQuantity() {
        val intent=JSONObject().put("kind","LIMIT").put("campaign_status","ENTRY_PENDING")
        for(value in listOf(null,"bad","-1","0.1","0")) {
            val receipt=JSONObject().put("status","CANCELED")
            if(value!=null) receipt.put("executedQty",value)
            assertEquals(value,value=="0",futuresTerminalEntryProvenUnfilled(intent,receipt))
        }
        val receipt=JSONObject().put("status","CANCELED").put("executedQty","0").put("cumQty","0.1")
        assertFalse(futuresTerminalEntryProvenUnfilled(intent,receipt))
    }

    @Test fun confirmedUnfilledH1CancellationAllowsOneNewAttemptWithANewId() {
        for(direction in NativeFuturesCampaignCoordinator.Direction.entries) {
            val exchange=Exchange(direction)
            val coordinator=NativeFuturesCampaignCoordinator(SettlementTestStore()) { exchange.adapter() }
            assertTrue(coordinator.reconcile().getBoolean("ok"))
            val parent="BTCUSDT:1h:${direction.name}:FRACTAL"
            val first=plan(direction).copy(clientId=williamsBookH1ClientId("BTCUSDT",parent),signalId=parent)
            assertTrue(coordinator.submitPendingEntry(first).getBoolean("accepted"))
            exchange.afterAlgoMutation={req,p -> if(req.method=="DELETE") bindCanceledZeroChild(exchange,p) }
            assertTrue(coordinator.cancelPendingEntries("TEST_TEETH_INVALIDATED","BTCUSDT").getBoolean("ok"))
            assertTrue(coordinator.reconcile().getBoolean("ok"))
            val view=coordinator.intentsSnapshot()
            assertEquals(SettlementRiskState.RELEASED,settlementRiskDecision(view.getJSONObject(0),view).state)
            assertNull(williamsBookH1RetryGeneration(JSONArray(view.toString()),parent)) // unbound receipt
            val generation=williamsBookH1RetryGeneration(view,parent)
            assertEquals(1,generation)
            val retry=first.copy(clientId=williamsBookH1ClientId("BTCUSDT",parent,requireNotNull(generation)))
            val admitted=coordinator.submitPendingEntry(retry)
            assertTrue(admitted.toString(),admitted.getBoolean("accepted"))
            assertFalse(coordinator.submitPendingEntry(retry).getBoolean("accepted"))
            assertEquals(2,exchange.posts("/fapi/v1/algoOrder"))
        }
    }

    @Test fun profileSelectionAndEntryAdmissionShareOneAuthorityAndPendingCampaignPreventsSwitching() {
        var selected=williamsTc2Profile
        val exchange=Exchange(NativeFuturesCampaignCoordinator.Direction.LONG)
        val coordinator=NativeFuturesCampaignCoordinator(Journal()) { exchange.adapter() }
        coordinator.setEditionSelectionProvider { selected }
        assertTrue(coordinator.reconcile().getBoolean("ok"))
        val stale=plan(NativeFuturesCampaignCoordinator.Direction.LONG)
        coordinator.configureWhenFlat { selected=williamsNtdProfile }
        assertFalse(coordinator.submitPendingEntry(stale).getBoolean("accepted"))
        assertEquals(0,exchange.posts("/fapi/v1/algoOrder"))
        assertFalse(coordinator.submitPendingEntry(stale.copy(strategyProfile=williamsNtdProfile,signalType="FRACTAL")).getBoolean("accepted"))
        coordinator.configureWhenFlat { selected=williamsTc2Profile }
        assertTrue(coordinator.submitPendingEntry(stale).getBoolean("accepted"))
        try {
            coordinator.configureWhenFlat { selected=williamsCourseProfile }
            fail("A pending campaign must prevent edition changes")
        } catch(expected:IllegalStateException) { assertEquals(williamsTc2Profile,selected) }
    }

    @Test fun severalTc2AdditionsUseSeparateEntryCapsAndOneAggregatePortfolioCap() {
        for(direction in NativeFuturesCampaignCoordinator.Direction.values()) {
            val exchange=Exchange(direction);var now=System.currentTimeMillis()
            val coordinator=NativeFuturesCampaignCoordinator(Journal(),clock={now}) { exchange.adapter() }
            coordinator.reconcile()
            val initial=plan(direction).copy(strategyProfile=williamsTc2Profile,signalType="FRACTAL",signalBarTimeMs=now-7_200_000L)
            assertTrue(coordinator.submitPendingEntry(initial).getBoolean("accepted"))
            exchange.fill();assertTrue(coordinator.reconcile().getBoolean("ok"))
            for(i in 1..3) {
                now+=3_600_000L
                val addition=initial.copy(kind=NativeFuturesCampaignCoordinator.EntryKind.STOP,quantity="0.1",
                    entryPrice=(exchange.mark+if(direction.name=="LONG") 1 else -1).toString(),clientId="W2A_MULTI_${direction.name}_$i",riskPct=.001,
                    entryClientId=initial.clientId,signalType="SUPER_AO",executionSemantics="STOP_ENTRY",
                    referenceClose=exchange.mark,signalBarTimeMs=now-3_601_000L)
                val admitted=coordinator.submitPendingEntry(addition)
                assertTrue(admitted.toString(),admitted.getBoolean("accepted"))
                exchange.fillAddition(addition.clientId)
                val verified=coordinator.reconcile()
                assertTrue(verified.toString(),verified.getBoolean("ok"))
            }
            assertEquals(0,exchange.posts("/fapi/v1/order"))
            assertEquals(.005,futuresCampaignReservedRisk(coordinator.intentsSnapshot().getJSONObject(0),coordinator.intentsSnapshot()),1e-9)
            assertEquals("OPEN_PROTECTED",coordinator.state.name)
        }
    }

    @Test fun pinnedTc2CampaignUsesActualInitialFillAndExactlyFourBookAdditions() {
        for(direction in NativeFuturesCampaignCoordinator.Direction.values()) for(fraction in listOf(1.0,.4)) {
            val exchange=Exchange(direction);val journal=Journal();var now=System.currentTimeMillis()
            fun coordinator()=NativeFuturesCampaignCoordinator(journal,clock={now}) { exchange.adapter() }
            var c=coordinator();c.reconcile()
            val initial=plan(direction).copy(quantity="0.1",riskPct=.0004,signalType="FRACTAL",signalBarTimeMs=now-7_200_000L,
                setupContext=JSONObject().put("tc2_reverse_pyramid",JSONObject().put("policy",WILLIAMS_TC2_PYRAMID_POLICY)).toString())
            assertTrue(c.submitPendingEntry(initial).getBoolean("accepted"))
            exchange.fill(fraction);assertTrue(c.reconcile().getBoolean("ok"))
            val unit=kotlin.math.abs(exchange.quantity).toString().toBigDecimal()
            for((index,weight) in listOf(5,4,3,2).withIndex()) {
                now+=3_600_000L
                c=coordinator();assertTrue(c.reconcile().getBoolean("ok"))
                val addition=initial.copy(quantity=unit.multiply(weight.toBigDecimal()).toPlainString(),riskPct=.001,
                    entryClientId=initial.clientId,clientId="W2A_BOOK_${direction.name}_${fraction}_$index",
                    signalType="SUPER_AO",signalBarTimeMs=now-3_601_000L,
                    entryPrice=(exchange.mark+if(direction.name=="LONG") 1 else -1).toString())
                val before=exchange.posts("/fapi/v1/algoOrder")
                val wrong=c.submitPendingEntry(addition.copy(quantity=unit.toPlainString(),clientId=addition.clientId+"_bad"))
                assertTrue(wrong.toString(),wrong.getBoolean("safe_rejection"))
                assertEquals(before,exchange.posts("/fapi/v1/algoOrder"))
                val accepted=c.submitPendingEntry(addition)
                assertTrue(accepted.toString(),accepted.getBoolean("accepted"))
                exchange.fillAddition(addition.clientId)
                assertTrue(c.reconcile().getBoolean("ok"))
            }
            assertEquals(unit.multiply(15.toBigDecimal()).toDouble(),kotlin.math.abs(exchange.quantity),1e-12)
            val owner=c.intentsSnapshot().getJSONObject(0)
            assertEquals("TC2_PYRAMID_COMPLETE_15_UNITS",williamsTc2NextTranche(owner,c.intentsSnapshot()).blocker)
            assertEquals("OPEN_PROTECTED",c.state.name)
        }
    }

    @Test fun tc2AdditionRechecksProfitAfterLeverageAndBeforePost() {
        for(direction in NativeFuturesCampaignCoordinator.Direction.values()) for(finalChange in listOf(false,true)) {
            val exchange=Exchange(direction);val c=NativeFuturesCampaignCoordinator(Journal()) { exchange.adapter() }
            c.reconcile();val first=plan(direction).copy(signalType="FRACTAL",signalBarTimeMs=System.currentTimeMillis()-7_200_000L)
            assertTrue(c.submitPendingEntry(first).getBoolean("accepted"));exchange.fill();assertTrue(c.reconcile().getBoolean("ok"))
            if(finalChange) exchange.afterSymbolConfig={ exchange.mark=exchange.entry }
            else exchange.mark=exchange.entry
            val addition=first.copy(quantity="0.1",riskPct=.001,entryClientId=first.clientId,clientId="W2A_PROFIT_${direction.name}_$finalChange",
                signalType="SUPER_AO",signalBarTimeMs=System.currentTimeMillis()-3_601_000L,
                entryPrice=(exchange.entry+if(direction.name=="LONG") 3 else -3).toString())
            val posts=exchange.posts("/fapi/v1/algoOrder")
            val result=c.submitPendingEntry(addition)
            assertFalse(result.toString(),result.getBoolean("accepted"))
            assertTrue(result.toString(),result.getBoolean("safe_rejection"))
            assertTrue(result.toString(),result.optString("blocker").contains("PROFITABLE_POSITION"))
            assertEquals(posts,exchange.posts("/fapi/v1/algoOrder"))
        }
    }

    private fun ntdBookPlan(base:NativeFuturesCampaignCoordinator.EntryPlan,now:Long):NativeFuturesCampaignCoordinator.EntryPlan {
        val at=(now/WILLIAMS_H1_MS-1)*WILLIAMS_H1_MS
        val type=if(base.direction.name=="SHORT" && !base.signalType.startsWith("SHORT_")) "SHORT_"+base.signalType else base.signalType
        val id="NTD:${base.symbol}:${base.direction}:$type:$at"
        val setup=JSONObject().put("ntd_initial",JSONObject().put("eligible",true).put("sleep_at_ms",at-10*WILLIAMS_H1_MS))
        val sourceTrigger=if(base.kind==NativeFuturesCampaignCoordinator.EntryKind.MARKET) base.referenceClose else base.entryPrice.toDouble()
        val p=base.copy(signalId=id,signalType=type,signalBarTimeMs=at,
            entryPrice=if(base.kind==NativeFuturesCampaignCoordinator.EntryKind.MARKET)
                williamsNtdCloseEntryBound(base.direction.name,base.referenceClose,.1)!!.toString() else base.entryPrice)
        setup.put("book_h1_entry",williamsBookH1Proof(id,p.direction.name,p.signalType,p.strategyProfile,at,
            sourceTrigger,p.protectiveStop.toDouble(),.1,p.entryClientId,p.protectiveStop.toDouble(),
            p.executionSemantics,p.referenceClose,p.reentryOwnerId))
        return p.copy(setupContext=setup.toString())
    }
    private fun requireNtdBookProof(c:NativeFuturesCampaignCoordinator) {
        c.requireBookH1ProofForAutomatedEntries=true
        c.bookH1EntryVerifier={ p ->
            check(williamsBookH1ProofBlocker(p.setupContext,p.direction.name,p.signalId,p.signalType,
                p.strategyProfile,p.entryPrice.toDouble(),p.protectiveStop.toDouble(),
                p.signalBarTimeMs+WILLIAMS_H1_MS+1000,p.entryClientId,p.reentryOwnerId,p.executionSemantics,p.referenceClose)==null)
        }
    }

    @Test fun finalSignedFuturesDoorRejectsNtdAndCourseNewOrdersForBothSides() {
        for(direction in NativeFuturesCampaignCoordinator.Direction.entries) {
            for(profile in listOf(williamsNtdProfile,williamsCourseProfile)) {
                val journal=Journal();val exchange=Exchange(direction)
                val c=NativeFuturesCampaignCoordinator(journal) { exchange.adapter() }
                assertTrue(c.reconcile().getBoolean("ok"))
                val plan=plan(direction).copy(
                    strategyProfile=profile,
                    signalType=if(profile==williamsNtdProfile) "FRACTAL" else "COURSE_THUMB")
                val beforeAlgo=exchange.posts("/fapi/v1/algoOrder")
                val beforeMarket=exchange.posts("/fapi/v1/order")
                val result=c.submitPendingEntry(plan)
                assertFalse(result.toString(),result.optBoolean("accepted"))
                assertTrue(result.toString(),
                    result.optString("blocker").contains("WILLIAMS_SOURCE_OBSERVATION_ONLY"))
                assertEquals(beforeAlgo,exchange.posts("/fapi/v1/algoOrder"))
                assertEquals(beforeMarket,exchange.posts("/fapi/v1/order"))
                assertEquals("READY",c.state.name)
            }
        }
    }

    @Ignore("NTD new exposure is disabled; historical transport fixture retained for independent future approval")
    @Test fun ntdInitialFractalAndEveryPendingDimensionUseTheRealProtectedOwner() {
        for(direction in NativeFuturesCampaignCoordinator.Direction.entries) for(family in williamsNtdFamilies-setOf("ZONE_ADD_ON")) {
            val now=System.currentTimeMillis()/WILLIAMS_H1_MS*WILLIAMS_H1_MS+1000
            val journal=Journal();val exchange=Exchange(direction)
            val c=NativeFuturesCampaignCoordinator(journal,clock={now}) { exchange.adapter() }
            c.reconcile();requireNtdBookProof(c)
            val first=ntdBookPlan(plan(direction).copy(strategyProfile=williamsNtdProfile,signalType="FRACTAL"),now-WILLIAMS_H1_MS)
            val missing=c.submitPendingEntry(first.copy(setupContext="{}"))
            assertFalse(missing.getBoolean("accepted"));assertEquals(0,exchange.posts("/fapi/v1/algoOrder"))
            assertTrue(c.submitPendingEntry(first).getBoolean("accepted"))
            exchange.fill();assertTrue(c.reconcile().getBoolean("ok"))
            val stopId=c.intentsSnapshot().getJSONObject(0).getString("protection_client_id")
            val sign=if(direction.name=="LONG") 1 else -1
            val add=ntdBookPlan(first.copy(quantity="0.1",riskPct=.001,entryPrice=(exchange.mark+sign).toString(),
                clientId="W2A_NTD_${direction.name}_$family",entryClientId=first.clientId,signalType=family),now)
            assertTrue(c.submitPendingEntry(add).getBoolean("accepted"))
            exchange.fillAddition(add.clientId);assertTrue(c.reconcile().getBoolean("ok"))
            val restarted=NativeFuturesCampaignCoordinator(journal,clock={now}) { exchange.adapter() }
            assertTrue(restarted.reconcile().getBoolean("ok"))
            assertEquals(1.1,kotlin.math.abs(exchange.quantity),1e-9)
            assertEquals(stopId,restarted.intentsSnapshot().getJSONObject(0).getString("protection_client_id"))
            assertFalse(restarted.submitPendingEntry(add).getBoolean("accepted"))
        }
    }

    @Ignore("NTD new exposure is disabled; historical transport fixture retained for independent future approval")
    @Test fun ntdAdditionProfitAndBookExitProofAreRecheckedBeforeAnyNewMutation() {
        for(direction in NativeFuturesCampaignCoordinator.Direction.entries) {
            val now=System.currentTimeMillis()/WILLIAMS_H1_MS*WILLIAMS_H1_MS+1000
            val journal=Journal();val exchange=Exchange(direction)
            val c=NativeFuturesCampaignCoordinator(journal,clock={now}) { exchange.adapter() }
            c.reconcile();requireNtdBookProof(c)
            val initial=ntdBookPlan(plan(direction).copy(strategyProfile=williamsNtdProfile,signalType="FRACTAL"),now-WILLIAMS_H1_MS)
            assertTrue(c.submitPendingEntry(initial).getBoolean("accepted"))
            exchange.fill();assertTrue(c.reconcile().getBoolean("ok"))
            requireNtdBookProof(c)
            val sign=if(direction.name=="LONG") 1 else -1
            val add=ntdBookPlan(initial.copy(strategyProfile=williamsNtdProfile,signalType="AO_SAUCER",quantity="0.1",riskPct=.001,
                entryPrice=(exchange.mark+sign).toString(),entryClientId=initial.clientId,clientId="W2A_NTD_RACE_${direction.name}"),now)
            exchange.afterSymbolConfig={ exchange.mark=exchange.entry }
            val before=exchange.posts("/fapi/v1/algoOrder")
            val blocked=c.submitPendingEntry(add)
            assertFalse(blocked.toString(),blocked.getBoolean("accepted"))
            assertEquals(before,exchange.posts("/fapi/v1/algoOrder"))
            exchange.afterSymbolConfig=null
            val noVerifier=c.closePosition("BTCUSDT",direction,"1","W2X_NTD_NO_PROOF","TEETH_CLOSE_EXIT")
            assertFalse(noVerifier.getBoolean("ok"));assertEquals(0,exchange.posts("/fapi/v1/order"))
            c.bookNtdExitVerifier={ _,_ -> error("NTD_CLOSED_LINE_EXIT_NO_LONGER_VALID") }
            assertFalse(c.closePosition("BTCUSDT",direction,"1","W2X_NTD_OLD_PROOF","TEETH_CLOSE_EXIT").getBoolean("ok"))
            assertEquals(1,exchange.algos.values.count { it.optString("algoStatus")=="NEW" && it.optString("closePosition")=="true" })
            assertEquals(0,exchange.posts("/fapi/v1/order"))
        }
    }

    @Ignore("NTD new exposure is disabled; historical transport fixture retained for independent future approval")
    @Test fun ntdCampaignCannotSpendTheUnusedPortfolioBudgetBeyondItsOwnCeiling() {
        for(direction in NativeFuturesCampaignCoordinator.Direction.entries) {
            val now=System.currentTimeMillis()/WILLIAMS_H1_MS*WILLIAMS_H1_MS+1000
            val journal=Journal();val exchange=Exchange(direction)
            val c=NativeFuturesCampaignCoordinator(journal,clock={now}) { exchange.adapter() }
            c.reconcile();requireNtdBookProof(c)
            val initial=ntdBookPlan(plan(direction,leverage=2).copy(strategyProfile=williamsNtdProfile,signalType="FRACTAL"),now-WILLIAMS_H1_MS)
            assertTrue(c.submitPendingEntry(initial).getBoolean("accepted"));exchange.fill();assertTrue(c.reconcile().getBoolean("ok"))
            val sign=if(direction.name=="LONG") 1 else -1
            for(family in listOf("AO_SAUCER","AO_ZERO_LINE","AC_SIGNAL","AO_TWIN_PEAKS")) {
                val add=ntdBookPlan(initial.copy(signalType=family,quantity="0.1",riskPct=.001,
                    entryPrice=(exchange.mark+sign).toString(),entryClientId=initial.clientId,clientId="W2A_CAP_${direction.name}_$family"),now)
                val admitted=c.submitPendingEntry(add);assertTrue(admitted.toString(),admitted.getBoolean("accepted"))
                exchange.fillAddition(add.clientId);assertTrue(c.reconcile().getBoolean("ok"))
            }
            val ledger=c.intentsSnapshot()
            assertEquals(.006,futuresCampaignReservedRisk(ledger.getJSONObject(0),ledger),1e-9)
            val last=ntdBookPlan(initial.copy(signalType="BALANCE_LINE",quantity="0.1",riskPct=.001,
                entryPrice=(exchange.mark+sign).toString(),entryClientId=initial.clientId,clientId="W2A_CAP_LAST_${direction.name}"),now)
            val before=exchange.posts("/fapi/v1/algoOrder");val blocked=c.submitPendingEntry(last)
            assertFalse(blocked.toString(),blocked.getBoolean("accepted"))
            assertTrue(blocked.toString(),blocked.getString("blocker").startsWith("CAMPAIGN_RISK_LIMIT:"))
            assertEquals(before,exchange.posts("/fapi/v1/algoOrder"))
            assertEquals("OPEN_PROTECTED",c.state.name)
        }
    }

    @Test fun oldNtdSourceLabelAloneCannotAcquireAdditionAuthority() {
        for(direction in NativeFuturesCampaignCoordinator.Direction.entries) {
            val journal=Journal();val exchange=Exchange(direction)
            val c=NativeFuturesCampaignCoordinator(journal) { exchange.adapter() }
            c.reconcile()
            val initial=plan(direction).copy(signalBarTimeMs=System.currentTimeMillis()-7_200_000L)
            assertTrue(c.submitPendingEntry(initial).getBoolean("accepted"));exchange.fill()
            assertTrue(c.reconcile().getBoolean("ok"))
            markLegacySource(journal,c,williamsNtdProfile,"FRACTAL")
            val base=plan(direction).copy(strategyProfile=williamsNtdProfile,signalType="AO_SAUCER",quantity="0.1",riskPct=.001,
                entryPrice=(exchange.mark+if(direction.name=="LONG") 1 else -1).toString(),
                entryClientId=plan(direction).clientId,clientId="W2A_OLD_NTD_${direction.name}",signalBarTimeMs=(System.currentTimeMillis()/WILLIAMS_H1_MS-1)*WILLIAMS_H1_MS)
            val before=exchange.posts("/fapi/v1/algoOrder");val blocked=c.submitPendingEntry(base)
            assertFalse(blocked.getBoolean("accepted"))
            assertTrue(blocked.getString("blocker").contains("CYCLE_NOT_PROVEN"))
            assertEquals(before,exchange.posts("/fapi/v1/algoOrder"));assertEquals("OPEN_PROTECTED",c.state.name)
        }
    }

    @Ignore("NTD new exposure is disabled; historical transport fixture retained for independent future approval")
    @Test fun profitableNtdCycleReentersOnlyOnceWithOwnedStopOrCloseEvent() {
        for(direction in NativeFuturesCampaignCoordinator.Direction.values()) for(market in listOf(false,true)) for(lost in listOf(false,true)) {
            val journal=Journal();val exchange=Exchange(direction)
            var now=System.currentTimeMillis()/WILLIAMS_H1_MS*WILLIAMS_H1_MS+1000
            val coordinator=NativeFuturesCampaignCoordinator(journal,clock={ now }) { exchange.adapter() }
            coordinator.reconcile()
            val initial=plan(direction).copy(strategyProfile=williamsNtdProfile,signalType="FRACTAL",signalBarTimeMs=now-7_200_000L)
            assertTrue(coordinator.submitPendingEntry(initial.copy(strategyProfile=williamsTc2Profile)).getBoolean("accepted"))
            exchange.fill();assertTrue(coordinator.reconcile().getBoolean("ok"))
            markLegacySource(journal,coordinator,williamsNtdProfile,"FRACTAL")
            assertTrue(coordinator.closePosition("BTCUSDT",direction,"1","W2X_NTD_PROFIT_${direction.name}_$market","MANUAL_EXIT").getBoolean("ok"))
            assertTrue(coordinator.recordVerifiedCampaignResult(initial.clientId,1.0,false,2))
            var previous=coordinator.intentsSnapshot().getJSONObject(0)
            now+=7_200_000L
            assertFalse(williamsNtdReentryEligible(previous,"BTCUSDT",direction.name,now-3_601_000L))
            assertTrue(coordinator.recordVerifiedCampaignResult(initial.clientId,1.0,true,2))
            previous=coordinator.intentsSnapshot().getJSONObject(0)
            assertTrue(williamsNtdReentryEligible(previous,"BTCUSDT",direction.name,now-3_601_000L))
            val reentry=ntdBookPlan(initial.copy(clientId="W2E_NTD_RE_${direction.name}_$market",quantity="0.5",riskPct=.001,
                signalType=if(market) "ZONE_ADD_ON" else "AO_SAUCER",signalBarTimeMs=now-3_601_000L,
                reentryOwnerId=initial.clientId,kind=if(market) NativeFuturesCampaignCoordinator.EntryKind.MARKET else NativeFuturesCampaignCoordinator.EntryKind.STOP,
                executionSemantics=if(market) "MARKET_ON_CLOSE" else "STOP_ENTRY",
                referenceClose=if(market) exchange.mark else 0.0,
                entryPrice=(exchange.mark+if(market) 0 else if(direction.name=="LONG") 1 else -1).toString()),now)
            requireNtdBookProof(coordinator)
            exchange.loseAdditionReply=lost
            val admitted=coordinator.submitPendingEntry(reentry)
            assertTrue(admitted.toString(),admitted.getBoolean("accepted"))
            assertFalse(williamsNtdReentryEligible(coordinator.intentsSnapshot().getJSONObject(0),"BTCUSDT",direction.name,now))
            if(market) {
                assertEquals(.5,kotlin.math.abs(exchange.quantity),1e-9)
                assertEquals("PROTECTED",admitted.getString("protection"))
            }
            assertFalse(coordinator.submitPendingEntry(reentry).getBoolean("accepted"))
        }
    }

    @Test fun legacyCoursePartialReductionsKeepProtectionAndCannotReExpand() {
        for(direction in NativeFuturesCampaignCoordinator.Direction.values()) for(lost in listOf(false,true)) {
            val journal=Journal();val exchange=Exchange(direction)
            var coordinator=NativeFuturesCampaignCoordinator(journal) { exchange.adapter() }
            coordinator.reconcile()
            val initial=plan(direction).copy(strategyProfile=williamsCourseProfile,signalType="COURSE_HUMP",
                signalBarTimeMs=System.currentTimeMillis()-7_200_000L)
            assertTrue(coordinator.submitPendingEntry(initial.copy(strategyProfile=williamsTc2Profile,signalType="FRACTAL")).getBoolean("accepted"))
            exchange.fill();assertTrue(coordinator.reconcile().getBoolean("ok"))
            markLegacySource(journal,coordinator,williamsCourseProfile,"COURSE_HUMP")
            val closeId="W2X_COURSE_TRIM_${direction.name}_$lost"
            coordinator.saveManagementState("BTCUSDT",initial.clientId,JSONObject().put("course_stage","W3_EXTENSION")
                .put("course_unit_quantity","0.1").put("course_unit_basis","CONFIRMED_INITIAL_FILL").put("course_w3_to_w1_ratio",2.0)
                .put("course_pending_client_id",closeId).put("course_pending_stage","W4")
                .put("course_pending_quantity",williamsCourseStageQuantity("0.1","W3_EXTENSION","W4","1","0.001",w3ToW1Ratio=2.0)))
            val protection=exchange.algos.values.single { it.optString("closePosition")=="true" }.getString("clientAlgoId")
            // This test isolates signed reduction/recovery. The production
            // source gate has its own causal parent/terminal fixture tests.
            coordinator.bookCourseTrimVerifier={ _,_ -> }
            exchange.loseCloseReply=lost
            val reduced=coordinator.closePosition("BTCUSDT",direction,"0.7",closeId,
                "COURSE_STAGE_TRIM",partialReduction=true)
            if(!lost) assertTrue(reduced.toString(),reduced.getBoolean("ok"))
            coordinator=NativeFuturesCampaignCoordinator(journal) { exchange.adapter() }
            assertTrue(coordinator.reconcile().getBoolean("ok"))
            assertEquals(.3,kotlin.math.abs(exchange.quantity),1e-8)
            assertEquals("OPEN_PROTECTED",coordinator.state.name)
            val management=coordinator.intentsSnapshot().getJSONObject(0).getJSONObject("edition_management")
            assertEquals("W4",management.getString("course_stage"))
            assertEquals("0.1",management.getString("course_unit_quantity"))
            assertEquals(1,management.getJSONArray("course_stage_fills").length())
            val trigger=exchange.mark+if(direction.name=="LONG") 1 else -1
            val addition=initial.copy(quantity="0.4",entryPrice=trigger.toString(),riskPct=.001,
                clientId="W2A_COURSE_${direction.name}_$lost",entryClientId=initial.clientId,
                signalBarTimeMs=System.currentTimeMillis()-3_601_000L)
            val admitted=coordinator.submitPendingEntry(addition)
            assertFalse(admitted.toString(),admitted.getBoolean("accepted"))
            assertEquals(.3,kotlin.math.abs(exchange.quantity),1e-8)
            assertEquals(protection,exchange.algos.values.single { it.optString("algoStatus")=="NEW" && it.optString("closePosition")=="true" }.getString("clientAlgoId"))
            assertEquals(2,exchange.posts("/fapi/v1/algoOrder"))
        }
    }

    @Test fun courseTrimRequiresASourceVerifierBeforeAnyMutationAndImmediatelyBeforePost() {
        for(direction in NativeFuturesCampaignCoordinator.Direction.values()) {
            val journal=Journal();val exchange=Exchange(direction)
            val coordinator=NativeFuturesCampaignCoordinator(journal) { exchange.adapter() }
            coordinator.reconcile()
            assertTrue(coordinator.submitPendingEntry(plan(direction)).getBoolean("accepted"))
            exchange.fill();assertTrue(coordinator.reconcile().getBoolean("ok"))
            markLegacySource(journal,coordinator,williamsCourseProfile,"COURSE_HUMP")
            val before=exchange.posts("/fapi/v1/order")
            val missing=coordinator.closePosition("BTCUSDT",direction,"0.7","W2X_CRS_MISSING_${direction.name}","COURSE_STAGE_TRIM",true)
            assertFalse(missing.getBoolean("ok"))
            assertTrue(missing.getString("blocker").contains("COURSE_FINAL_TRIM_VERIFIER_REQUIRED"))
            assertEquals(before,exchange.posts("/fapi/v1/order"))
            var checks=0
            coordinator.bookCourseTrimVerifier={ _,_ -> checks++;check(checks==1) { "COURSE_SOURCE_CHANGED_BEFORE_POST" } }
            val raced=coordinator.closePosition("BTCUSDT",direction,"0.7","W2X_CRS_RACE_${direction.name}","COURSE_STAGE_TRIM",true)
            assertFalse(raced.getBoolean("ok"));assertEquals(2,checks)
            assertEquals("OPEN_PROTECTED",coordinator.state.name)
            assertEquals(before,exchange.posts("/fapi/v1/order"))
            assertEquals(1.0,kotlin.math.abs(exchange.quantity),1e-9)
            assertTrue(exchange.algos.values.any { it.optString("algoStatus")=="NEW" && it.optString("closePosition")=="true" })
        }
    }

    @Test fun courseInitialUnitRequiresTheExactSignedFillAndDoesNotRescaleAfterRestart() {
        for(direction in NativeFuturesCampaignCoordinator.Direction.entries) for(partial in listOf(false,true)) {
            val journal=Journal();val exchange=Exchange(direction)
            val coordinator=NativeFuturesCampaignCoordinator(journal) { exchange.adapter() }
            coordinator.reconcile()
            val proposal=williamsCourseInitialQuantity("0.9","0.001")
            val initial=plan(direction).copy(quantity="0.9")
            assertTrue(coordinator.submitPendingEntry(initial).getBoolean("accepted"))
            val rows=coordinator.intentsSnapshot()
            // Legacy filled intent fixture. Course new-risk execution remains
            // disabled; source/degree admission is not claimed by this test.
            rows.getJSONObject(0).put("strategy_profile",williamsCourseProfile).put("signal_type","COURSE_HUMP")
                .put("setup_context",JSONObject().put("course_exact_quantity",proposal).put("course_initial_stage","W1")
                    .put("course_origin_at",10L).toString())
            journal.writeState("futures_campaign_intents_v2",rows.toString())
            exchange.fill(if(partial) .5 else 1.0,childClientId="SIGNED_ACTUAL_CHILD")
            if(partial) exchange.orders.getValue("42").put("status","CANCELED")
            val reconciled=coordinator.reconcile()
            assertTrue(reconciled.toString(),reconciled.getBoolean("ok"))
            val owner=coordinator.intentsSnapshot().getJSONObject(0);val management=owner.getJSONObject("edition_management")
            assertEquals("OPEN_PROTECTED",coordinator.state.name)
            if(partial) {
                assertFalse(management.has("course_unit_quantity"))
                assertEquals("COURSE_STAGE_REQUIRES_FULL_TERMINAL_FILL",management.getString("course_quantity_blocker"))
            } else {
                assertEquals("0.3",management.getString("course_unit_quantity"))
                assertEquals("W1",management.getString("course_stage"))
                assertEquals(1,management.getJSONArray("course_stage_fills").length())
            }
            val posts=exchange.posts("/fapi/v1/algoOrder")
            val restarted=NativeFuturesCampaignCoordinator(journal) { exchange.adapter() }
            assertTrue(restarted.reconcile().toString(),restarted.reconcile().getBoolean("ok"))
            val after=restarted.intentsSnapshot().getJSONObject(0).getJSONObject("edition_management")
            assertEquals(management.toString(),after.toString())
            assertEquals(posts,exchange.posts("/fapi/v1/algoOrder"))
        }
    }

    @Test fun courseTerminalExitPreservesExactlyOnceAndRequiresCleanSignedFlatForHandoff() {
        for(direction in NativeFuturesCampaignCoordinator.Direction.values()) for(change in listOf("NORMAL","LOST_REPLY","PARTIAL","SOURCE_RACE","PROFIT_RACE")) {
            val hour=3_600_000L
            val base=System.currentTimeMillis()/hour*hour-153*hour
            val source=courseExitCase(JSONObject().put("kind","W5"),direction.name,base,200.0)
            val journal=SettlementTestStore();val exchange=Exchange(direction)
            var coordinator=NativeFuturesCampaignCoordinator(journal,clock={ source.now }) { exchange.adapter() }
            coordinator.reconcile()
            val initial=plan(direction).copy(signalBarTimeMs=source.now-7_200_000L)
            assertTrue(coordinator.submitPendingEntry(initial).getBoolean("accepted"))
            exchange.fill()
            exchange.orders.getValue("42").put("type", "MARKET")
            exchange.positionSnapshotTransform = { rows -> if (rows.length() == 0) SettlementFixture.flat() else rows }
            assertTrue(coordinator.reconcile().getBoolean("ok"))
            markLegacySource(journal,coordinator,williamsCourseProfile,"COURSE_HUMP")
            val rows=coordinator.intentsSnapshot();val owner=rows.getJSONObject(0)
            val evidence=source.observe().put("owner_id",initial.clientId).put("symbol","BTCUSDT").put("side",direction.name)
                .put("observed_at_ms",source.now)
            assertEquals("OBSERVED_COURSE_SOURCE_RULE",evidence.getString("status"))
            owner.put("position_open_observed_at_ms",source.opened).put("edition_management",JSONObject()
                .put("course_origin_at",source.origin).put("course_stage","W5").put("course_unit_quantity",1.0/6)
                .put("course_unit_basis","CONFIRMED_INITIAL_FILL").put("course_w3_to_w1_ratio",2.0).put("exit_evidence",evidence))
            assertTrue(journal.writeState("futures_campaign_intents_v2",rows.toString()))
            exchange.mark=source.contract
            var checks=0
            coordinator.bookCourseExitVerifier={ current,reason ->
                checks++
                check(williamsCourseExitProofBlocker(current.getJSONObject("edition_management").getJSONObject("exit_evidence"),
                    current.getString("client_id"),"BTCUSDT",direction.name,reason,source.opened,source.now)==null)
                val proof=if(change=="SOURCE_RACE" && checks>1) JSONObject().put("status","BLOCKED") else source.observe()
                check(proof.optString("status")=="OBSERVED_COURSE_SOURCE_RULE" && proof.optString("reason")==reason) { "COURSE_SOURCE_CHANGED" }
                if(change=="PROFIT_RACE" && checks>1) exchange.mark=100.0
                check(williamsTc2OppositeExitProfitBlocker(direction.name,current.getString("actual_entry_price").toDouble(),exchange.mark)==null) { "COURSE_PROFIT_CHANGED" }
            }
            if(change=="LOST_REPLY") exchange.loseCloseReply=true
            if(change=="PARTIAL") exchange.closeFraction=.5
            val before=exchange.posts("/fapi/v1/order")
            val result=coordinator.closePosition("BTCUSDT",direction,"1","W2X_CRSEND_${direction.name}_$change","COURSE_W5_TERMINAL_CONFIRMED")
            if(change=="NORMAL") assertTrue(result.toString(),result.getBoolean("ok"))
            else assertFalse(result.getBoolean("ok"))
            coordinator=NativeFuturesCampaignCoordinator(journal,clock={ source.now }) { exchange.adapter() }
            if(change in setOf("NORMAL","LOST_REPLY")) {
                assertTrue(coordinator.reconcile().toString(),coordinator.status().optBoolean("ready_for_new_entry"))
                val closed=coordinator.intentsSnapshot().getJSONObject(0)
                val handoff=closed.getJSONObject("edition_management").getJSONObject("course_flat_handoff")
                assertEquals(initial.clientId,handoff.getString("motive_campaign_id"));assertFalse(handoff.getBoolean("can_place_orders"))
                assertEquals(0.0,kotlin.math.abs(exchange.quantity),1e-9)
                assertEquals(before+1,exchange.posts("/fapi/v1/order"))
            } else if(change=="PARTIAL") {
                coordinator.reconcile()
                assertTrue(kotlin.math.abs(exchange.quantity)>0)
                assertFalse(coordinator.intentsSnapshot().getJSONObject(0).getJSONObject("edition_management").has("course_flat_handoff"))
            } else {
                assertEquals(1.0,kotlin.math.abs(exchange.quantity),1e-9)
                assertEquals(before,exchange.posts("/fapi/v1/order"))
            }
            if(change !in setOf("NORMAL","LOST_REPLY")) assertTrue(exchange.algos.values.any {
                it.optString("algoStatus")=="NEW" && it.optString("closePosition")=="true" })
        }
    }

    @Test fun courseTerminalDoorRejectsMissingVerifierAndArbitraryReasonsBeforeMutation() {
        val journal=Journal();val exchange=Exchange(NativeFuturesCampaignCoordinator.Direction.LONG)
        val coordinator=NativeFuturesCampaignCoordinator(journal) { exchange.adapter() }
        coordinator.reconcile();assertTrue(coordinator.submitPendingEntry(plan(exchange.direction)).getBoolean("accepted"))
        exchange.fill();coordinator.reconcile();markLegacySource(journal,coordinator,williamsCourseProfile,"COURSE_HUMP")
        val before=exchange.posts("/fapi/v1/order")
        for(reason in listOf("TAKE_PROFIT","CORRECTION_PARENT_PRICE_INVALIDATED","COURSE_W5_TERMINAL_CONFIRMED")) {
            val result=coordinator.closePosition("BTCUSDT",exchange.direction,"1","W2X_CRS_BAD_${reason.take(15)}",reason)
            assertFalse(result.getBoolean("ok"));assertTrue(result.optBoolean("safe_rejection"))
        }
        assertEquals(before,exchange.posts("/fapi/v1/order"));assertEquals("OPEN_PROTECTED",coordinator.state.name)
    }

    @Ignore("NTD new exposure is disabled; historical transport fixture retained for independent future approval")
    @Test fun ntdZoneAdditionRetainsProtectionAcrossPartialFillLostReplyAndRestart() {
        for(direction in NativeFuturesCampaignCoordinator.Direction.values()) for(lost in listOf(false,true)) for(fraction in listOf(.5,1.0)) {
            val journal=Journal();val exchange=Exchange(direction)
            val now=System.currentTimeMillis()/WILLIAMS_H1_MS*WILLIAMS_H1_MS+1000
            val coordinator=NativeFuturesCampaignCoordinator(journal,clock={now}) { exchange.adapter() }
            assertTrue(coordinator.reconcile().toString(),coordinator.status().optBoolean("ready_for_new_entry"))
            val initial=ntdBookPlan(plan(direction).copy(strategyProfile=williamsNtdProfile,signalType="FRACTAL"),now)
            requireNtdBookProof(coordinator)
            assertTrue(coordinator.submitPendingEntry(initial).getBoolean("accepted"))
            exchange.fill();assertTrue(coordinator.reconcile().getBoolean("ok"))
            val oldProtection=exchange.algos.values.single { it.optString("closePosition")=="true" }.getString("clientAlgoId")
            val leverageCalls=exchange.posts("/fapi/v1/leverage")
            exchange.loseAdditionReply=lost;exchange.additionFraction=fraction
            val addition=ntdBookPlan(initial.copy(kind=NativeFuturesCampaignCoordinator.EntryKind.MARKET,quantity="0.5",
                entryPrice=exchange.mark.toString(),clientId="W2A_NTD_${direction.name}_${lost}_$fraction",riskPct=.001,
                entryClientId=initial.clientId,signalType="ZONE_ADD_ON",executionSemantics="MARKET_ON_CLOSE",
                referenceClose=exchange.mark,signalBarTimeMs=initial.signalBarTimeMs),now)
            requireNtdBookProof(coordinator)
            val submitted=coordinator.submitPendingEntry(addition)
            assertTrue(submitted.toString(),submitted.getBoolean("accepted"))
            assertEquals("PROTECTED",submitted.getString("protection"))
            // New coordinator represents process death after an unknown response.
            val recovered=NativeFuturesCampaignCoordinator(journal) { exchange.adapter() }
            val reconciled=recovered.reconcile()
            assertTrue(reconciled.toString(),reconciled.getBoolean("ok"))
            assertEquals(reconciled.toString(),"OPEN_PROTECTED",recovered.state.name)
            assertEquals(1.0+.5*fraction,kotlin.math.abs(exchange.quantity),1e-9)
            assertEquals(leverageCalls,exchange.posts("/fapi/v1/leverage"))
            val protection=exchange.algos.values.filter { it.optString("algoStatus")=="NEW" && it.optString("closePosition")=="true" }
            assertEquals(1,protection.size);assertEquals(oldProtection,protection.single().getString("clientAlgoId"))
            assertFalse(recovered.submitPendingEntry(addition).getBoolean("accepted"))
            assertEquals(1,exchange.posts("/fapi/v1/order"))
            val closed=recovered.closePosition("BTCUSDT",direction,kotlin.math.abs(exchange.quantity).toString(),
                "W2X_NTD_${direction.name}_${lost}_$fraction","MANUAL_EXIT")
            assertTrue(closed.toString(),closed.getBoolean("ok"))
            assertEquals(0.0,exchange.quantity,0.0)
        }
    }

    @Test fun ntdCloseEventCannotUseAStaleFutureOrMovedPriceOrAnotherEdition() {
        for(direction in NativeFuturesCampaignCoordinator.Direction.values()) {
            val (coordinator,exchange)=open(direction)
            val owner=coordinator.intentsSnapshot().getJSONObject(0)
            val base=plan(direction).copy(kind=NativeFuturesCampaignCoordinator.EntryKind.MARKET,quantity="0.1",
                entryPrice=exchange.mark.toString(),clientId="W2A_BAD_CLOSE",riskPct=.001,
                entryClientId=owner.getString("client_id"),signalType="ZONE_ADD_ON",executionSemantics="MARKET_ON_CLOSE",
                referenceClose=exchange.mark,signalBarTimeMs=System.currentTimeMillis()-3_601_000L)
            assertFalse(coordinator.submitPendingEntry(base).getBoolean("accepted"))
            assertFalse(coordinator.submitPendingEntry(base.copy(strategyProfile=williamsNtdProfile)).getBoolean("accepted"))
            assertEquals(0,exchange.posts("/fapi/v1/order"))
            assertEquals(1.0,kotlin.math.abs(exchange.quantity),0.0)
        }
    }

    @Test fun manualQuantityCannotBeClaimedAsAnAdditionFill() {
        for(direction in NativeFuturesCampaignCoordinator.Direction.values()) {
            val (coordinator,exchange)=open(direction)
            exchange.quantity*=1.5
            val result=coordinator.reconcile()
            assertFalse(result.toString(),result.getBoolean("ok"))
            assertEquals("RECONCILE_REQUIRED",coordinator.state.name)
            assertTrue(exchange.algos.values.any { it.optString("algoStatus")=="NEW" && it.optString("closePosition")=="true" })
        }
    }

    @Test fun automaticAndForcedLongShortEntriesProtectTrailAndCloseAtSeveralLeverages() {
        for (direction in NativeFuturesCampaignCoordinator.Direction.values()) {
            for (prefix in listOf("W2E_", "W2F_")) for (leverage in listOf(1, 2, 5, 10)) {
                val (coordinator, exchange) = open(direction, leverage, prefix, journal=SettlementTestStore(),settlementQualified=true)
                assertTrue(coordinator.isManagedOpenPosition("BTCUSDT", direction))
                val trailed = coordinator.trailProtectiveStop("BTCUSDT", direction,
                    if (direction.name == "LONG") "96" else "104", "W2PS_TRAIL_${direction.name}_$leverage")
                assertTrue(trailed.toString(), trailed.getBoolean("ok"))
                val closed = coordinator.closePosition("BTCUSDT", direction, "1", "W2X_CLOSE_${direction.name}_$leverage", "MANUAL_EXIT")
                assertTrue(closed.toString(), closed.getBoolean("ok"))
                assertEquals(0.0, exchange.quantity, 0.0)
                assertEquals(1, exchange.posts("/fapi/v1/order"))
                assertTrue(coordinator.reconcile().getBoolean("ok"))
            }
        }
    }

    @Test fun orphanRecoveryNeverPromotesStrategyOwnershipAndOnlyExplicitManualExitMayCloseIt() {
        for (direction in NativeFuturesCampaignCoordinator.Direction.values()) {
            for (legacy in listOf(false,true)) {
                val exchange = Exchange(direction)
                exchange.quantity = if (direction.name == "LONG") 1.0 else -1.0
                exchange.mark = if (direction.name == "LONG") 102.0 else 98.0
                exchange.positionSnapshotTransform={ rows -> if(rows.length()==0) SettlementFixture.flat() else rows }
                val journal=Journal(qualifiedSettlement=true)
                var now=System.currentTimeMillis()
                var coordinator = NativeFuturesCampaignCoordinator(journal,clock={ now }) { exchange.adapter() }
                coordinator.setStructuralStopRecoveryProvider { _, _, _, _, _ ->
                    RecoveredStructuralStop(if (direction.name == "LONG") "95" else "105", 0.002)
                }
                assertFalse(coordinator.reconcile().getBoolean("ok"))
                val original=coordinator.intentsSnapshot().getJSONObject(0)
                val observation=original.getLong("recovered_position_at_ms")
                assertEquals(observation,original.getLong("created_at_ms"))
                if(legacy) {
                    val saved=JSONArray(requireNotNull(journal.readState(SettlementFixture.key)))
                    saved.getJSONObject(0).remove("created_at_ms")
                    saved.getJSONObject(0).remove("generation_source")
                    assertTrue(journal.writeState(SettlementFixture.key,saved.toString()))
                    now+=2000L
                    coordinator=NativeFuturesCampaignCoordinator(journal,clock={ now }) { exchange.adapter() }
                }
                assertFalse(coordinator.reconcile().getBoolean("ok"))
                val recovered=coordinator.intentsSnapshot().getJSONObject(0)
                assertEquals(observation,recovered.getLong("created_at_ms"))
                assertEquals("LOCAL_RECOVERY_OBSERVATION_V1",recovered.getString("generation_source"))
                assertFalse(recovered.getBoolean("strategy_ownership_verified"))
                assertFalse(coordinator.isManagedOpenPosition("BTCUSDT", direction))
                assertFalse(coordinator.closePosition("BTCUSDT", direction, "1", "W2X_KILL", "KILL_SWITCH").getBoolean("ok"))
                assertEquals(0, exchange.posts("/fapi/v1/order"))
                val result=coordinator.closePosition("BTCUSDT", direction, "1", "W2X_MANUAL", "MANUAL_EXIT")
                // The original test's intended manual close must actually execute.
                // Without historical ENTRY financial proof, it cannot authorize release.
                assertTrue(result.toString(),result.getBoolean("reduction_confirmed"))
                assertTrue(result.toString(),result.getBoolean("flat_confirmed"))
                assertFalse(result.toString(),result.getBoolean("ok"))
                assertEquals("UNKNOWN",result.getString("settlement_status"))
                assertEquals("EXIT_FINANCIAL_PARENT_ACCOUNT_UNPROVEN",result.getString("blocker"))
                assertFalse(result.getBoolean("retry_permitted"))
                assertEquals(0.0,exchange.quantity,0.0)
                assertEquals(1, exchange.posts("/fapi/v1/order"))
                val rows=coordinator.intentsSnapshot()
                assertFalse(rows.getJSONObject(0).getBoolean("strategy_ownership_verified"))
                assertFalse(rows.getJSONObject(0).has(FuturesCampaignSettlement.KEY))
                val exit=rows.getJSONObject(1)
                assertEquals(observation,exit.getJSONObject("exit_financial_receipt").getLong("entry_created_at_ms"))
                assertFalse(coordinator.status().getBoolean("ready_for_new_entry"))
                assertFalse(coordinator.closePosition("BTCUSDT",direction,"1","W2X_MANUAL","MANUAL_EXIT").getBoolean("ok"))
                assertEquals(1,exchange.posts("/fapi/v1/order"))
            }
        }
    }

    @Test fun recoveredGenerationNeverInventsUnknownOrFutureObservationTime() {
        val row=JSONObject().put("intent_role","ENTRY").put("kind","RECOVERED_EXCHANGE_POSITION")
            .put("strategy_ownership_verified",false)
        assertFalse(restoreRecoveredPositionGeneration(row,100))
        assertFalse(row.has("created_at_ms"))
        row.put("recovered_position_at_ms",101)
        assertFalse(restoreRecoveredPositionGeneration(row,100))
        assertFalse(row.has("created_at_ms"))
        row.put("recovered_position_at_ms",90)
        assertTrue(restoreRecoveredPositionGeneration(row,100))
        assertEquals(90L,row.getLong("created_at_ms"))
        assertFalse(restoreRecoveredPositionGeneration(row,200))
        assertEquals(90L,row.getLong("created_at_ms"))
    }

    @Test fun actualLiquidationBreachProducesOneRevalidatedReduceOnlyExit() {
        for (direction in NativeFuturesCampaignCoordinator.Direction.values()) {
            val (coordinator, exchange) = open(direction,journal=SettlementTestStore(),settlementQualified=true)
            exchange.liquidation = if (direction.name == "LONG") "96" else "104"
            val blocked = coordinator.reconcile()
            assertFalse(blocked.getBoolean("ok"))
            assertFalse(coordinator.status().getBoolean("ready_for_new_entry"))
            val request = blocked.getJSONArray("required_safety_exits").getJSONObject(0)
            assertTrue(coordinator.executeRequiredSafetyExit(request).getBoolean("ok"))
            assertFalse(coordinator.executeRequiredSafetyExit(request).getBoolean("ok"))
            assertEquals(1, exchange.posts("/fapi/v1/order"))
            assertTrue(coordinator.reconcile().getBoolean("ok"))
        }
    }

    @Test fun trailingRevalidatesTheLivePositionBeforeAnyStopMutation() {
        for (direction in NativeFuturesCampaignCoordinator.Direction.values()) {
            for (change in listOf("flat", "reversed", "increased")) {
                val (coordinator, exchange) = open(direction)
                exchange.quantity = when (change) {
                    "flat" -> 0.0
                    "reversed" -> -exchange.quantity
                    else -> exchange.quantity * 2
                }
                val before = exchange.posts("/fapi/v1/algoOrder")
                val result = coordinator.trailProtectiveStop("BTCUSDT", direction,
                    if (direction.name == "LONG") "96" else "104", "W2PS_STALE")
                assertFalse("$direction $change: $result", result.getBoolean("ok"))
                assertEquals(before, exchange.posts("/fapi/v1/algoOrder"))
                assertEquals("RECONCILE_REQUIRED", coordinator.state.name)
            }
        }
    }

    @Test fun reconciliationCannotAdoptAnExternalQuantityIncreaseAsAStrategyFill() {
        for (direction in NativeFuturesCampaignCoordinator.Direction.values()) {
            val (coordinator, exchange) = open(direction)
            exchange.quantity *= 2
            val result = coordinator.reconcile()
            assertFalse(result.toString(), result.getBoolean("ok"))
            assertFalse(coordinator.status().getBoolean("ready_for_new_entry"))
        }
    }

    @Test fun aTriggeredAlgoChildIsOwnedByItsExactOrderIdAndPartialRemainderIsCancelled() {
        for (direction in NativeFuturesCampaignCoordinator.Direction.values()) {
            val exchange = Exchange(direction)
            val coordinator = NativeFuturesCampaignCoordinator(Journal()) { exchange.adapter() }
            assertTrue(coordinator.reconcile().getBoolean("ok"))
            assertTrue(coordinator.submitPendingEntry(plan(direction)).getBoolean("accepted"))
            exchange.fill(fraction = 0.4, childClientId = "EXCHANGE_GENERATED_CHILD")
            val result = coordinator.reconcile()
            assertTrue(result.toString(), result.getBoolean("ok"))
            assertEquals("CANCELED", exchange.orders.getValue("42").getString("status"))
            assertTrue(coordinator.isManagedOpenPosition("BTCUSDT", direction))
        }
    }

    @Test fun anOperatorBlockAtTransportPreventsNewExposureButAllowsProtectionAndReduction() {
        val exchange = Exchange(NativeFuturesCampaignCoordinator.Direction.LONG)
        val coordinator = NativeFuturesCampaignCoordinator(Journal()) {
            exchange.adapter { error("operator paused during preflight") }
        }
        assertTrue(coordinator.reconcile().getBoolean("ok"))
        assertFalse(coordinator.submitPendingEntry(plan(exchange.direction)).getBoolean("accepted"))
        assertEquals(0, exchange.posts("/fapi/v1/algoOrder"))
        exchange.quantity = 1.0
        exchange.mark = 102.0
        val adapter = exchange.adapter { error("operator paused") }
        adapter.placeProtectiveStop("BTCUSDT", "LONG", "95", "W2PS_SAFE")
        adapter.closeMarketPosition("BTCUSDT", "LONG", "1", "W2X_SAFE")
        assertEquals(1, exchange.posts("/fapi/v1/algoOrder"))
        assertEquals(1, exchange.posts("/fapi/v1/order"))
    }

    @Test fun emergencyExitCannotCloseAnExternallyIncreasedPosition() {
        val (coordinator, exchange) = open(NativeFuturesCampaignCoordinator.Direction.LONG)
        exchange.quantity = 2.0
        val result = coordinator.closePosition("BTCUSDT", exchange.direction, "2", "W2X_FOREIGN", "KILL_SWITCH")
        assertFalse(result.toString(), result.getBoolean("ok"))
        assertEquals(0, exchange.posts("/fapi/v1/order"))
    }

    @Test fun entryFillAndLiveQuantityMayUseDifferentDecimalScales() {
        val exchange = Exchange(NativeFuturesCampaignCoordinator.Direction.LONG)
        val coordinator = NativeFuturesCampaignCoordinator(Journal()) { exchange.adapter() }
        assertTrue(coordinator.reconcile().getBoolean("ok"))
        assertTrue(coordinator.submitPendingEntry(plan(exchange.direction)).getBoolean("accepted"))
        exchange.fill()
        exchange.orders.getValue("42").put("executedQty", "1.00000000")
        val result = coordinator.reconcile()
        assertTrue(result.toString(), result.getBoolean("ok"))
    }

    @Test fun aConfirmedPartialExitExplainsTheExactResidualCampaignQuantity() {
        val (coordinator, exchange) = open(NativeFuturesCampaignCoordinator.Direction.LONG)
        exchange.closeFraction = 0.4
        exchange.closeStatus = "EXPIRED_IN_MATCH"
        assertFalse(coordinator.closePosition("BTCUSDT", exchange.direction, "1", "W2X_PARTIAL", "MANUAL_EXIT").getBoolean("ok"))
        val result = coordinator.reconcile()
        assertTrue(result.toString(), result.getBoolean("ok"))
        assertEquals(0.6, exchange.quantity, 1e-12)
        assertTrue(coordinator.isManagedOpenPosition("BTCUSDT", exchange.direction))
    }

    @Test fun hedgeRowsCannotBeAdoptedAfterAContradictoryOneWayModeReply() {
        val (coordinator, exchange) = open(NativeFuturesCampaignCoordinator.Direction.LONG)
        exchange.positionSide = "LONG"
        val result = coordinator.reconcile()
        assertFalse(result.toString(), result.getBoolean("ok"))
        assertFalse(coordinator.status().getBoolean("ready_for_new_entry"))
    }

    @Test fun unknownLiquidationDataBlocksAdmissionWithoutAuthorizingAnExit() {
        val (coordinator, exchange) = open(NativeFuturesCampaignCoordinator.Direction.LONG)
        for (value in listOf("0", "NaN", "malformed")) {
            exchange.liquidation = value
            val result = coordinator.reconcile()
            assertFalse(result.getBoolean("ok"))
            assertEquals(0, result.getJSONArray("required_safety_exits").length())
            assertEquals(0, exchange.posts("/fapi/v1/order"))
        }
    }

    @Test fun lostSafetyExitReplyIsReconciledWithoutASecondMarketOrder() {
        val (coordinator, exchange) = open(NativeFuturesCampaignCoordinator.Direction.LONG,journal=SettlementTestStore(),settlementQualified=true)
        exchange.liquidation = "96"
        val request = coordinator.reconcile().getJSONArray("required_safety_exits").getJSONObject(0)
        exchange.loseCloseReply = true
        assertFalse(coordinator.executeRequiredSafetyExit(request).getBoolean("ok"))
        assertFalse(coordinator.executeRequiredSafetyExit(request).getBoolean("ok"))
        assertEquals(1, exchange.posts("/fapi/v1/order"))
        val recovered = coordinator.reconcile()
        assertTrue(recovered.toString(), recovered.getBoolean("ok"))
        assertEquals(1, exchange.posts("/fapi/v1/order"))
    }

    @Test fun recoveredLiquidationBufferCancelsAStaleSafetyExitRequest() {
        val (coordinator, exchange) = open(NativeFuturesCampaignCoordinator.Direction.LONG)
        exchange.liquidation = "96"
        val request = coordinator.reconcile().getJSONArray("required_safety_exits").getJSONObject(0)
        exchange.liquidation = "50"
        assertFalse(coordinator.executeRequiredSafetyExit(request).getBoolean("ok"))
        assertEquals(0, exchange.posts("/fapi/v1/order"))
        assertTrue(coordinator.reconcile().getBoolean("ok"))
    }

    @Test fun wrongLeverageConfirmationDoesNotLeaveAPhantomEntry() {
        val exchange = Exchange(NativeFuturesCampaignCoordinator.Direction.LONG).apply { badConfirmation = true }
        val coordinator = NativeFuturesCampaignCoordinator(Journal()) { exchange.adapter() }
        assertTrue(coordinator.reconcile().getBoolean("ok"))
        val result = coordinator.submitPendingEntry(plan(exchange.direction))
        assertFalse(result.getBoolean("accepted"))
        assertFalse(result.getBoolean("order_mutation_attempted"))
        assertEquals("CLOSED_OR_STOPPED", coordinator.intentsSnapshot().getJSONObject(0).getString("campaign_status"))
        assertEquals(0, exchange.posts("/fapi/v1/algoOrder"))
    }

    @Test fun rejectedJournalWritePreventsAllEntryMutations() {
        val exchange = Exchange(NativeFuturesCampaignCoordinator.Direction.LONG)
        val journal = Journal()
        val coordinator = NativeFuturesCampaignCoordinator(journal) { exchange.adapter() }
        assertTrue(coordinator.reconcile().getBoolean("ok"))
        journal.rejectWrites = true
        try { coordinator.submitPendingEntry(plan(exchange.direction)); fail("Journal failure must prevent mutation") }
        catch (_: IllegalStateException) { }
        assertEquals(0, exchange.posts("/fapi/v1/leverage"))
        assertEquals(0, exchange.posts("/fapi/v1/algoOrder"))
    }

    @Test fun actualReconciliationLifecycleIsVisibleAndAlwaysEndsOnFactoryFailure() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val exchange = Exchange(NativeFuturesCampaignCoordinator.Direction.LONG)
        val coordinator = NativeFuturesCampaignCoordinator(Journal()) {
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            exchange.adapter()
        }
        val result = AtomicReference<JSONObject>()
        val thread = Thread { result.set(coordinator.reconcile()) }.apply { start() }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        try {
            val during = coordinator.status()
            assertTrue(during.getBoolean("reconciliation_running"))
            assertFalse(during.getBoolean("ready_for_new_entry"))
        } finally { release.countDown(); thread.join(5000) }
        assertFalse(thread.isAlive)
        assertTrue(result.get().getBoolean("ok"))
        assertFalse(coordinator.status().getBoolean("reconciliation_running"))
        val failing = NativeFuturesCampaignCoordinator(Journal()) { error("credential store unavailable") }
        assertFalse(failing.reconcile().getBoolean("ok"))
        assertFalse(failing.status().getBoolean("reconciliation_running"))
        assertEquals("credential store unavailable", failing.status().getString("blocker"))
    }

    @Test fun tc2RejectsArbitraryExitAndForgedOppositionBeforeAnyOrderMutation() {
        for(direction in NativeFuturesCampaignCoordinator.Direction.entries) {
            val (coordinator,exchange)=open(direction)
            val beforeRequests=exchange.requests.size
            val before=coordinator.intentsSnapshot().getJSONObject(0)
            val stopId=before.getString("protection_client_id")
            for(reason in listOf("STRATEGY_EXIT","CORRECTION_PARENT_PRICE_INVALIDATED","LIQUIDATION_GUARD","TAKE_PROFIT")) {
                val result=coordinator.closePosition("BTCUSDT",direction,"1","W2X_BLOCK_"+direction.name,reason)
                assertFalse(result.getBoolean("ok"))
                assertEquals("TC2_EXIT_REQUIRES_BOOK_OPPOSITE_TRIGGER",result.getString("blocker"))
                assertFalse(result.getBoolean("mutation_attempted"))
                assertEquals(beforeRequests,exchange.requests.size)
                assertEquals("OPEN_PROTECTED",coordinator.state.name)
            }
            // A label claiming book opposition is not an authorization token.
            // The signed STOP/mark may be read but no reduce-only POST is sent
            // without the matching durable closed-H1 decision and owner evidence.
            val postsBefore=exchange.posts("/fapi/v1/order")
            val forged=coordinator.closePosition("BTCUSDT",direction,"1","W2X_FORGED_"+direction.name,
                "OPPOSITE_WILLIAMS_LEVEL_TRIGGERED")
            assertFalse(forged.getBoolean("ok"))
            assertTrue(forged.getString("blocker").startsWith("TC2_OPPOSITE_EXIT_"))
            assertEquals(postsBefore,exchange.posts("/fapi/v1/order"))
            assertEquals("OPEN_PROTECTED",coordinator.state.name)
            assertEquals(stopId,coordinator.intentsSnapshot().getJSONObject(0).getString("protection_client_id"))
            assertTrue(CockpitDiagnostics.rows(coordinator.intentsSnapshot()).none {it.optString("intent_role")=="EXIT"})
        }
    }

    @Test fun confirmedBookOppositeExitDoesNotRealizeLossUnderPolicyUAndKeepsStopProtected() {
        val h=3_600_000L
        for(direction in NativeFuturesCampaignCoordinator.Direction.entries) {
            var time=System.currentTimeMillis()-4*h
            val journal=Journal()
            val (coordinator,exchange)=open(direction,journal=journal,clock={time})
            val owner=coordinator.intentsSnapshot().getJSONObject(0)
            val opened=owner.getLong("position_open_observed_at_ms")
            val clientId=owner.getString("client_id")
            val protectionId=owner.getString("protection_client_id")
            // The mock exchange retains its authenticated open stop until
            // an independently permitted reduce-only close is confirmed FLAT.
            time+=4*h
            val signalAt=time-2*h
            val observed=time-1_000L
            val opposite=if(direction.name=="LONG") "SHORT" else "LONG"
            // TC2 permits a valid Stop-and-Reverse in POLICY T; production
            // remains under POLICY U and must not realize a losing exit.
            val trigger=if(direction.name=="LONG") 110.0 else 90.0
            exchange.mark=if(direction.name=="LONG") 99.0 else 101.0
            exchange.contract=if(direction.name=="LONG") 111.0 else 89.0
            val signalId="BOOK:OPPOSITE:"+direction.name
            val event=JSONObject().put("state","TRIGGERED").put("known_at_ms",time-60_000L)
                .put("basis","CLOSED_BAR_EXTREME")
            val detected=JSONObject().put("signal_id",signalId).put("direction",opposite)
                .put("strategy_profile",williamsTc2Profile)
                .put("execution_semantics","STOP_ENTRY")
                .put("signal_bar_time_ms",signalAt).put("trigger",trigger).put("event",event)
            val decision=JSONObject().put("observed_at_ms",observed)
                .put("trigger_price_basis","CONTRACT_PRICE")
                .put("scope_started_at_ms",opened).put("direction",direction.name)
                .put("opposition",detected)
                .put("opposition_revalidation",JSONObject()
                    .put("status","FRESH_CONFIRMED_OPPOSITE")
                    .put("reason","CLOSED_H1_SIGNAL_REMAINS_VALID")
                    .put("may_override_exchange_stop",false))
                .put("uncertain",JSONArray())
            assertTrue(journal.writeState("decision_h1_opposition_BTCUSDT",decision.toString()))
            val reason="OPPOSITE_WILLIAMS_LEVEL_TRIGGERED"
            val management=JSONObject().put("exit_evidence",JSONObject()
                .put("reason",reason).put("signal_id",signalId)
                .put("observed_at_ms",observed).put("opposition_check",decision))
            coordinator.saveManagementState("BTCUSDT",clientId,management)
            val postsBefore=exchange.posts("/fapi/v1/order")
            val notTriggered=coordinator.closePosition("BTCUSDT",direction,"1",
                "W2X_NOT_TRIGGERED_"+direction.name,reason)
            assertFalse(notTriggered.toString(),notTriggered.optBoolean("ok",false))
            assertEquals("TC2_OPPOSITE_EXIT_TRIGGER_NOT_CURRENT_AND_PROVEN",
                notTriggered.optString("blocker"))
            assertEquals(postsBefore,exchange.posts("/fapi/v1/order"))
            assertEquals("OPEN_PROTECTED",coordinator.state.name)
            assertTrue(exchange.algos.values.any {
                it.optString("clientAlgoId")==protectionId && it.optString("algoStatus")=="NEW"
            })
            // The opposite trigger is now current, but the original campaign
            // is losing. POLICY U must block the market close without touching
            // the existing exchange STOP or creating an EXIT intent.
            exchange.contract=if(direction.name=="LONG") 99.0 else 101.0
            val result=coordinator.closePosition("BTCUSDT",direction,"1",
                "W2X_BOOK_AT_LOSS_"+direction.name,reason)
            assertFalse(result.toString(),result.optBoolean("ok",false))
            assertEquals("WILLIAMS_OPPOSITE_EXIT_NET_PROFIT_NOT_CONFIRMED_AT_BID_ASK",
                result.optString("blocker"))
            assertEquals(postsBefore,exchange.posts("/fapi/v1/order"))
            val expectedSignedQuantity=if(direction==NativeFuturesCampaignCoordinator.Direction.LONG) 1.0 else -1.0
            assertEquals(expectedSignedQuantity,exchange.quantity,0.0)
            assertEquals("OPEN_PROTECTED",coordinator.state.name)
            assertTrue(exchange.algos.values.any {
                it.optString("clientAlgoId")==protectionId && it.optString("algoStatus")=="NEW"
            })
            assertTrue(coordinator.intentsSnapshot().let { rows->
                (0 until rows.length()).map { rows.getJSONObject(it) }.none {
                    it.optString("intent_role")=="EXIT" && it.optString("reason")==reason
                }
            })
        }
    }

    private fun persistReversalSignal(coordinator:NativeFuturesCampaignCoordinator,journal:FuturesCampaignStateStore,
        direction:NativeFuturesCampaignCoordinator.Direction,now:Long) {
        val owner=coordinator.intentsSnapshot().getJSONObject(0)
        val opposite=if(direction.name=="LONG") "SHORT" else "LONG"
        val trigger=if(opposite=="LONG") 90.0 else 110.0
        val signalId="REVERSAL_BOOK_"+opposite
        val signalAt=now-2*3_600_000L
        val decision=JSONObject().put("direction",direction.name)
            .put("scope_started_at_ms",owner.getLong("position_open_observed_at_ms"))
            .put("observed_at_ms",now-1000).put("trigger_price_basis","CONTRACT_PRICE")
            .put("uncertain",JSONArray())
            .put("opposition_revalidation",JSONObject()
                .put("status","FRESH_CONFIRMED_OPPOSITE")
                .put("reason","CURRENT_CONTRACT_TRIGGER")
                .put("may_override_exchange_stop",false))
            .put("opposition",JSONObject().put("signal_id",signalId)
                .put("direction",opposite).put("strategy_profile",williamsTc2Profile).put("execution_semantics","STOP_ENTRY")
                .put("signal_bar_time_ms",signalAt).put("trigger",trigger)
                .put("event",JSONObject().put("state","TRIGGERED").put("known_at_ms",now-2000)))
        assertTrue(journal.writeState("decision_h1_opposition_BTCUSDT",decision.toString()))
        val candidate=JSONObject().put("symbol","BTCUSDT").put("direction",opposite)
            .put("strategy_profile",williamsTc2Profile).put("execution_semantics","STOP_ENTRY")
            .put("signal_id",signalId).put("signal_type",if(opposite=="LONG") "REVERSAL" else "SHORT_REVERSAL")
            .put("signal_bar_time_ms",signalAt).put("trigger",trigger).put("protective_stop",if(opposite=="LONG") 85.0 else 115.0)
        coordinator.saveManagementState("BTCUSDT",owner.getString("client_id"),JSONObject().put("exit_evidence",JSONObject()
            .put("reason","OPPOSITE_WILLIAMS_LEVEL_TRIGGERED").put("signal_id",signalId).put("observed_at_ms",now-1000)
            .put("opposition_check",decision).put("reverse_candidate",candidate)))
    }

    private fun reversalPlan(c:JSONObject)=NativeFuturesCampaignCoordinator.EntryPlan("BTCUSDT",
        NativeFuturesCampaignCoordinator.Direction.valueOf(c.getString("direction")),
        NativeFuturesCampaignCoordinator.EntryKind.MARKET,"0.1",
        if(c.getString("direction")=="LONG") "90.1" else "109.9",c.getDouble("protective_stop").toString(),
        c.getString("client_id"),.002,signalType=c.getString("signal_type"),signalId=c.getString("signal_id"),
        signalBarTimeMs=c.getLong("signal_bar_time_ms"),reversalOwnerId=c.getString("owner_id"),
        executionSemantics=WILLIAMS_TC2_REVERSAL)

    @Test fun bookReversalUsesTwoDistinctFilledCampaignsAndNewProtectionWithoutDuplicateEntry() {
        val h=3_600_000L
        for(direction in NativeFuturesCampaignCoordinator.Direction.entries) for(lostReply in listOf(false,true)) {
            var now=System.currentTimeMillis()-4*h
            val journal=SettlementTestStore();val (coordinator,exchange)=open(direction,journal=journal,clock={now},settlementQualified=true)
            now+=4*h;persistReversalSignal(coordinator,journal,direction,now)
            val ownerId=coordinator.intentsSnapshot().getJSONObject(0).getString("client_id")
            val oldStop=coordinator.intentsSnapshot().getJSONObject(0).getString("protection_client_id")
            exchange.mark=if(direction.name=="LONG") 110.0 else 90.0
            exchange.loseCloseReply=lostReply
            val closed=coordinator.closePosition("BTCUSDT",direction,"1","REV_EXIT_${direction.name}_$lostReply",
                "OPPOSITE_WILLIAMS_LEVEL_TRIGGERED")
            assertEquals(!lostReply,closed.optBoolean("ok"))
            val resumed=NativeFuturesCampaignCoordinator(journal,clock={now}) { exchange.adapter() }
            val recovered=resumed.reconcile()
            assertTrue(recovered.toString(),recovered.optBoolean("ok"))
            val c=williamsTc2ReversalCandidate(resumed.intentsSnapshot(),ownerId,now)!!
            assertFalse(exchange.algos.values.any { it.optString("clientAlgoId")==oldStop && it.optString("algoStatus")=="NEW" })
            val p=reversalPlan(c)
            var verified=false
            resumed.bookH1EntryVerifier={ checked -> assertEquals(p.signalId,checked.signalId);verified=true }
            exchange.liquidation=if(p.direction.name=="LONG") "50" else "200"
            exchange.loseAdditionReply=lostReply
            val before=exchange.posts("/fapi/v1/order")
            val reversed=resumed.submitPendingEntry(p)
            assertTrue(verified)
            assertTrue(reversed.toString(),reversed.optBoolean("accepted"))
            assertEquals("PROTECTED",reversed.optString("protection"))
            assertFalse(reversed.has("blocker"));assertFalse(reversed.has("error"))
            assertEquals("OPEN_PROTECTED",resumed.state.name)
            assertEquals(before+1,exchange.posts("/fapi/v1/order"))
            assertEquals(if(p.direction.name=="LONG") .1 else -.1,exchange.quantity,1e-10)
            now+=6*h // Expired entry proof never disables recovery of an existing fill/STOP.
            val restarted=NativeFuturesCampaignCoordinator(journal,clock={now}) { exchange.adapter() }
            val protectedResult=restarted.reconcile()
            assertTrue(protectedResult.toString(),protectedResult.optBoolean("ok"))
            assertEquals("OPEN_PROTECTED",restarted.state.name)
            assertNull(williamsTc2ReversalCandidate(restarted.intentsSnapshot(),ownerId,now))
            assertFalse(restarted.submitPendingEntry(p).getBoolean("accepted"))
            assertEquals(before+1,exchange.posts("/fapi/v1/order"))
            val reverse=restarted.intentsSnapshot().let { a -> (0 until a.length()).map { a.getJSONObject(it) }
                .single { it.optString("reversal_owner_id")==ownerId } }
            assertEquals("OPEN_PROTECTED",campaignLifecycleStatus(reverse))
            assertNotEquals(oldStop,reverse.getString("protection_client_id"))
            assertTrue(exchange.algos.values.any { it.optString("clientAlgoId")==reverse.getString("protection_client_id") &&
                it.optString("workingType")=="MARK_PRICE" && it.optString("closePosition")=="true" })
        }
    }

    @Test fun partialOppositeExitCannotAuthorizeReverseRiskAfterRestart() {
        val h=3_600_000L
        for(direction in NativeFuturesCampaignCoordinator.Direction.entries) {
            var now=System.currentTimeMillis()-4*h
            val journal=Journal();val (coordinator,exchange)=open(direction,journal=journal,clock={now})
            now+=4*h;persistReversalSignal(coordinator,journal,direction,now)
            val ownerId=coordinator.intentsSnapshot().getJSONObject(0).getString("client_id")
            exchange.mark=if(direction.name=="LONG") 110.0 else 90.0
            exchange.closeStatus="PARTIALLY_FILLED";exchange.closeFraction=.5
            val result=coordinator.closePosition("BTCUSDT",direction,"1","PARTIAL_REVERSE_"+direction.name,
                "OPPOSITE_WILLIAMS_LEVEL_TRIGGERED")
            assertFalse(result.getBoolean("ok"));assertEquals(.5,kotlin.math.abs(exchange.quantity),1e-10)
            assertNull(williamsTc2ReversalCandidate(coordinator.intentsSnapshot(),ownerId,now))
            val restarted=NativeFuturesCampaignCoordinator(journal,clock={now}) { exchange.adapter() }
            restarted.reconcile()
            assertNull(williamsTc2ReversalCandidate(restarted.intentsSnapshot(),ownerId,now))
            assertEquals(1,exchange.posts("/fapi/v1/order"))
            assertTrue(exchange.algos.values.any { it.optString("closePosition")=="true" && it.optString("algoStatus")=="NEW" })
        }
    }

    @Test fun newlySubmittedBookEntryCannotReconcileAgainstAnotherPriceBasis() {
        for(direction in NativeFuturesCampaignCoordinator.Direction.entries) {
            val exchange=Exchange(direction)
            val coordinator=NativeFuturesCampaignCoordinator(Journal()) { exchange.adapter() }
            assertTrue(coordinator.reconcile().getBoolean("ok"))
            assertTrue(coordinator.submitPendingEntry(plan(direction)).getBoolean("accepted"))
            val owner=coordinator.intentsSnapshot().getJSONObject(0)
            assertEquals("CONTRACT_PRICE",owner.getString("entry_trigger_basis"))
            exchange.algos.values.single().put("workingType","MARK_PRICE")
            assertFalse(coordinator.reconcile().getBoolean("ok"))
            assertEquals("RECONCILE_REQUIRED",coordinator.state.name)
            assertEquals(1,exchange.posts("/fapi/v1/algoOrder"))
            assertEquals(0,exchange.posts("/fapi/v1/order"))
        }
    }

    @Test fun confirmedStopMoveRetainsItsBookReasonAndExactPrices() {
        for(direction in NativeFuturesCampaignCoordinator.Direction.entries) {
            val (coordinator,exchange)=open(direction)
            val next=if(direction.name=="LONG") "96" else "104"
            val old=if(direction.name=="LONG") "95" else "105"
            val cid="W2PS_EXPLAIN_"+direction.name
            val result=coordinator.trailProtectiveStop("BTCUSDT",direction,next,cid,reason="TC2_LAST_5_CLOSED_BARS")
            assertTrue(result.toString(),result.getBoolean("ok"))
            val entry=coordinator.intentsSnapshot().getJSONObject(0)
            val move=entry.getJSONObject("last_confirmed_trail")
            assertEquals("TC2_LAST_5_CLOSED_BARS",move.getString("reason"))
            assertEquals(old,move.getString("old_stop"))
            assertEquals(next,move.getString("new_stop"))
            assertEquals(cid,move.getString("client_id"))
            assertEquals(williamsTc2Profile,move.getString("strategy_profile"))
            assertTrue(move.getLong("observed_at_ms")>0)
            assertEquals(1,exchange.algos.values.count {it.optString("clientAlgoId")==cid})
            val publicMove=coordinator.status().getJSONArray("pending_intent_details").getJSONObject(0)
                .getJSONObject("last_confirmed_trail")
            assertFalse(publicMove.has("client_id"))
            assertEquals(next,publicMove.getString("new_stop"))
        }
    }

    @Test fun explicitKillStillClosesAnOwnedTc2Campaign() {
        for(direction in NativeFuturesCampaignCoordinator.Direction.entries) {
            val (coordinator,exchange)=open(direction,journal=SettlementTestStore(),settlementQualified=true)
            val result=coordinator.closePosition("BTCUSDT",direction,"1","W2X_KILL_ALLOWED_"+direction.name,"KILL_SWITCH")
            assertTrue(result.toString(),result.getBoolean("ok"))
            assertEquals(0.0,exchange.quantity,0.0)
            assertEquals("EMERGENCY_KILL",coordinator.intentsSnapshot().let { rows->
                (0 until rows.length()).map {rows.getJSONObject(it)}.last {it.optString("intent_role")=="EXIT"}
            }.getString("exit_authority"))
        }
    }

    @Test fun canceledPreviouslyConfirmedStopTriggersExactlyOneOwnedEmergencyExitLongAndShort() {
        for (direction in NativeFuturesCampaignCoordinator.Direction.entries) {
            val (coordinator, exchange) = open(direction, prefix="W2H_", journal=SettlementTestStore(),settlementQualified=true)
            val stop = exchange.algos.values.single {
                it.optString("closePosition") == "true" && it.optString("algoStatus") == "NEW"
            }
            stop.put("algoStatus", "CANCELED")
            val failed = coordinator.reconcile()
            assertFalse(failed.toString(), failed.getBoolean("ok"))
            assertEquals("POSITION_UNPROTECTED", coordinator.state.name)
            assertEquals(0, exchange.posts("/fapi/v1/order"))
            val requests = failed.getJSONArray("required_safety_exits")
            assertEquals(failed.toString(), 1, requests.length())
            val request = requests.getJSONObject(0)
            assertEquals("UNPROTECTED_POSITION_GUARD", request.getString("reason"))
            assertEquals(stop.getString("clientAlgoId"), request.getString("missing_protection_client_id"))
            // A fake/stale caller cannot bypass binding of current source/side/qty.
            val foreign = JSONObject(request.toString()).put("entry_client_id", "FOREIGN")
            assertFalse(coordinator.executeRequiredUnprotectedSafetyExit(foreign).getBoolean("ok"))
            assertEquals(0, exchange.posts("/fapi/v1/order"))
            // A blocked attempt must not lose the already proven hazard on
            // the next reconciliation tick.
            val retry=coordinator.reconcile()
            assertEquals(retry.toString(),1,retry.getJSONArray("required_safety_exits").length())
            val closed = coordinator.executeRequiredUnprotectedSafetyExit(request)
            assertTrue(closed.toString(), closed.getBoolean("ok"))
            assertEquals(0.0, exchange.quantity, 0.0)
            assertEquals(1, exchange.posts("/fapi/v1/order"))
            assertFalse(coordinator.executeRequiredUnprotectedSafetyExit(request).getBoolean("ok"))
            assertEquals(1, exchange.posts("/fapi/v1/order"))
            assertEquals("VERIFIED_RISK_REDUCTION", coordinator.intentsSnapshot().let { intents ->
                (0 until intents.length()).map { intents.getJSONObject(it) }
                    .last { it.optString("intent_role")=="EXIT" }
            }.getString("exit_authority"))
        }
    }

    @Test fun unknownStopResponseNeverAuthorizesAnEmergencyMarketClose() {
        for (direction in NativeFuturesCampaignCoordinator.Direction.entries) {
            val (coordinator, exchange) = open(direction)
            // The order disappeared from the exchange mock, and querying
            // its clientAlgoId returns -2013/unknown, NOT a terminal response.
            val stopKey = exchange.algos.keys.single { key ->
                exchange.algos.getValue(key).optString("closePosition") == "true"
            }
            exchange.algos.remove(stopKey)
            val result = coordinator.reconcile()
            assertFalse(result.getBoolean("ok"))
            assertEquals(0, result.getJSONArray("required_safety_exits").length())
            assertEquals(0, exchange.posts("/fapi/v1/order"))
            assertFalse(coordinator.status().getBoolean("ready_for_new_entry"))
        }
    }

    @Test fun foreignOrIncreasedPositionCannotUseMissingStopEmergencyCapability() {
        for (direction in NativeFuturesCampaignCoordinator.Direction.entries) {
            val (coordinator, exchange) = open(direction)
            exchange.quantity *= 2
            val stop = exchange.algos.values.single { it.optString("closePosition")=="true" }
            stop.put("algoStatus", "CANCELED")
            val result = coordinator.reconcile()
            assertFalse(result.getBoolean("ok"))
            assertEquals(0, result.optJSONArray("required_safety_exits")?.length() ?: 0)
            assertEquals(0, exchange.posts("/fapi/v1/order"))
        }
    }

    @Test fun neverSubmittedInvalidInitialStopIsSafelyReducedButUnknownAckIsNot() {
        for (direction in NativeFuturesCampaignCoordinator.Direction.entries) {
            val exchange=Exchange(direction)
            val journal = SettlementTestStore()
            val coordinator=NativeFuturesCampaignCoordinator(journal) { exchange.adapter() }
            assertTrue(coordinator.reconcile().getBoolean("ok"))
            assertTrue(coordinator.submitPendingEntry(plan(direction)).getBoolean("accepted"))
            exchange.fill()
            // The signed child is a standard MARKET order; the peer supplies an
            // explicit zero position only after its modeled quantity reaches zero.
            exchange.orders.getValue("42").put("type", "MARKET")
            exchange.positionSnapshotTransform = { rows ->
                if (rows.length() == 0) SettlementFixture.flat() else rows
            }
            // Fill occurred while price crossed the planned initial SL.
            // No STOP_MARKET was ever POSTed, which is much stronger proof
            // than an HTTP timeout or an unrecognized clientAlgoId.
            exchange.mark=if(direction.name=="LONG") 94.0 else 106.0
            val rec=coordinator.reconcile()
            assertFalse(rec.getBoolean("ok"))
            val requests=rec.getJSONArray("required_safety_exits")
            assertEquals(rec.toString(),1,requests.length())
            val req=requests.getJSONObject(0)
            assertEquals("NEVER_SUBMITTED_PROVEN",req.getString("guard_origin"))
            assertEquals(0,exchange.algos.values.count {
                it.optString("closePosition")=="true"
            })
            assertEquals(0,exchange.posts("/fapi/v1/order"))
            val retry=coordinator.reconcile()
            assertEquals(retry.toString(),1,retry.getJSONArray("required_safety_exits").length())
            val result=coordinator.executeRequiredUnprotectedSafetyExit(req)
            assertTrue(result.toString(),result.getBoolean("ok"))
            assertEquals(1, journal.successfulReleaseWrites)
            assertNotNull(JSONArray(journal.readState(SettlementFixture.key)).getJSONObject(0).optJSONObject(FuturesCampaignSettlement.KEY))
            assertEquals(0.0,exchange.quantity,0.0)
            assertEquals(1,exchange.posts("/fapi/v1/order"))
            assertFalse(coordinator.executeRequiredUnprotectedSafetyExit(req).getBoolean("ok"))
            assertEquals(1,exchange.posts("/fapi/v1/order"))
        }
    }

    @Test fun lostEmergencyCloseAcknowledgementCannotCauseDuplicateReduceOnly() {
        for (direction in NativeFuturesCampaignCoordinator.Direction.entries) {
            val (coordinator,exchange)=open(direction)
            val stop=exchange.algos.values.single { it.optString("closePosition")=="true" }
            stop.put("algoStatus","CANCELED")
            val req=coordinator.reconcile().getJSONArray("required_safety_exits").getJSONObject(0)
            exchange.loseCloseReply=true
            val uncertain=coordinator.executeRequiredUnprotectedSafetyExit(req)
            assertFalse(uncertain.toString(),uncertain.getBoolean("ok"))
            assertEquals(1,exchange.posts("/fapi/v1/order"))
            assertFalse(coordinator.executeRequiredUnprotectedSafetyExit(req).getBoolean("ok"))
            assertEquals(1,exchange.posts("/fapi/v1/order"))
            exchange.loseCloseReply=false
            // Reconciliation must resolve the first exchange reduction,
            // not send a second order with a new client ID.
            coordinator.reconcile()
            assertEquals(1,exchange.posts("/fapi/v1/order"))
        }
    }

    @Test fun canceledConfirmedStopStillEmitsEmergencyExitAfterMarkAlreadyCrossesItsLevel() {
        for(direction in NativeFuturesCampaignCoordinator.Direction.entries) {
            val (coordinator,exchange)=open(direction,journal=SettlementTestStore(),settlementQualified=true)
            val stop=exchange.algos.values.single { it.optString("closePosition")=="true" }
            stop.put("algoStatus","CANCELED")
            exchange.mark=if(direction.name=="LONG") 94.0 else 106.0
            val first=coordinator.reconcile()
            assertFalse(first.getBoolean("ok"))
            assertEquals("POSITION_UNPROTECTED",coordinator.state.name)
            val requests=first.getJSONArray("required_safety_exits")
            assertEquals(first.toString(),1,requests.length())
            val again=coordinator.reconcile()
            assertEquals(again.toString(),1,again.getJSONArray("required_safety_exits").length())
            assertEquals(0,exchange.posts("/fapi/v1/order"))
            val reduction=coordinator.executeRequiredUnprotectedSafetyExit(requests.getJSONObject(0))
            assertTrue(reduction.toString(),reduction.getBoolean("ok"))
            assertEquals(0.0,exchange.quantity,0.0)
            assertEquals(1,exchange.posts("/fapi/v1/order"))
        }
    }

    @Test fun signedProtectiveStopProofFailsClosedOnMissingExchangeFields() {
        for (direction in NativeFuturesCampaignCoordinator.Direction.entries) {
            val stop = JSONObject()
                .put("symbol", "BTCUSDT").put("algoId", "12345")
                .put("clientAlgoId", "W2PS_EXACT").put("positionSide", "BOTH")
                .put("workingType", "MARK_PRICE").put("priceProtect", false)
                .put("orderType", "STOP_MARKET").put("algoStatus", "NEW")
                .put("side", if (direction.name == "LONG") "SELL" else "BUY")
                .put("closePosition", "true")
                .put("triggerPrice", if (direction.name == "LONG") "95" else "105")
            val price = stop.getString("triggerPrice")
            assertTrue(matchesConfirmedFuturesProtectiveStop(stop, direction.name,
                "W2PS_EXACT", price, expectedSymbol = "BTCUSDT"))
            for (field in listOf("symbol", "algoId", "positionSide", "workingType")) {
                val missing = JSONObject(stop.toString()).apply { remove(field) }
                assertFalse("$direction accepted STOP without signed $field",
                    matchesConfirmedFuturesProtectiveStop(missing, direction.name,
                        "W2PS_EXACT", price, expectedSymbol = "BTCUSDT"))
            }
            assertFalse(matchesConfirmedFuturesProtectiveStop(
                JSONObject(stop.toString()).put("algoId", "0"),
                direction.name, "W2PS_EXACT", price, expectedSymbol = "BTCUSDT"))
        }
    }

    @Test fun terminalStopMustMatchExactIdentityAndHaveNoTriggeredChild() {
        val corruptions:List<(JSONObject)->Unit> = listOf(
            { it.put("symbol","ETHUSDT") }, { it.put("clientAlgoId","OTHER_CAMPAIGN") },
            { it.put("side","INVALID") }, { it.put("orderType","TAKE_PROFIT_MARKET") },
            { it.put("triggerPrice","1") }, { it.put("closePosition",false) },
            { it.put("positionSide","LONG") }, { it.put("workingType","CONTRACT_PRICE") },
            { it.put("actualOrderId","87") }, { it.remove("actualOrderId") }
        )
        for(direction in NativeFuturesCampaignCoordinator.Direction.entries) for(crossed in listOf(false,true))
            for(corrupt in corruptions) {
                val (coordinator,exchange)=open(direction)
                exchange.algos.values.single { it.optString("closePosition")=="true" }.put("algoStatus","CANCELED")
                if(crossed) exchange.mark=if(direction.name=="LONG") 94.0 else 106.0
                exchange.queriedStopTransform={ row -> row.also(corrupt) }
                val result=coordinator.reconcile()
                assertFalse(result.getBoolean("ok"))
                assertEquals(result.toString(),0,result.getJSONArray("required_safety_exits").length())
                assertEquals(0,exchange.posts("/fapi/v1/order"))
            }
    }

    @Test fun emergencyExitRechecksTheChildAtBothMutationBoundaries() {
        for(direction in NativeFuturesCampaignCoordinator.Direction.entries) for(changeAt in listOf(1,2)) {
            val (coordinator,exchange)=open(direction)
            exchange.algos.values.single { it.optString("closePosition")=="true" }.put("algoStatus","CANCELED")
            val request=coordinator.reconcile().getJSONArray("required_safety_exits").getJSONObject(0)
            var queries=0
            exchange.queriedStopTransform={ row ->
                queries++
                if(queries>=changeAt) row.put("actualOrderId","87") else row
            }
            val result=coordinator.executeRequiredUnprotectedSafetyExit(request)
            assertFalse(result.toString(),result.getBoolean("ok"))
            assertEquals(changeAt,queries)
            assertEquals(0,exchange.posts("/fapi/v1/order"))
        }
    }

    @Test fun additionsRequireOwnerBoundBookProofAndFreshFinalVerifier() {
        for(direction in NativeFuturesCampaignCoordinator.Direction.entries) for(invalidate in listOf(false,true)) {
            val exchange=Exchange(direction)
            var now=java.time.Instant.parse("2026-10-21T10:00:10Z").toEpochMilli()
            val coordinator=NativeFuturesCampaignCoordinator(Journal(),clock={now}) { exchange.adapter() }
            val first=plan(direction).copy(signalType=if(direction.name=="LONG") "REVERSAL" else "SHORT_REVERSAL",
                signalBarTimeMs=now/WILLIAMS_H1_MS*WILLIAMS_H1_MS-2*WILLIAMS_H1_MS,signalId="first")
            assertTrue(coordinator.reconcile().getBoolean("ok"))
            assertTrue(coordinator.submitPendingEntry(first).getBoolean("accepted"))
            exchange.fill();assertTrue(coordinator.reconcile().getBoolean("ok"))
            now+=WILLIAMS_H1_MS
            val price=exchange.mark+if(direction.name=="LONG") 1 else -1
            val bookStop=if(direction.name=="LONG") price-2 else price+2
            val signalAt=now/WILLIAMS_H1_MS*WILLIAMS_H1_MS-WILLIAMS_H1_MS
            val type=if(direction.name=="LONG") "FRACTAL" else "SHORT_FRACTAL"
            val proof=williamsBookH1Proof("addition",direction.name,type,williamsTc2Profile,signalAt,
                price,bookStop,.1,first.clientId,first.protectiveStop.toDouble())
            val addition=first.copy(clientId="W2A_VERIFIED_${direction.name}",entryClientId=first.clientId,
                signalType=type,signalId="addition",signalBarTimeMs=signalAt,entryPrice=price.toString(),
                quantity="0.1",riskPct=.001,setupContext=JSONObject().put("book_h1_entry",proof).toString())
            coordinator.requireBookH1ProofForAutomatedEntries=true
            val missing=coordinator.submitPendingEntry(addition.copy(setupContext="{}"))
            assertFalse(missing.getBoolean("accepted"))
            assertEquals(2,exchange.posts("/fapi/v1/algoOrder")) // initial entry + protective SL
            var configurationChecked=false;var verified=false
            exchange.afterSymbolConfig={configurationChecked=true}
            coordinator.bookH1EntryVerifier={ checked ->
                assertTrue(configurationChecked);assertEquals(first.clientId,checked.entryClientId)
                verified=true
                if(invalidate) error("H1_ADDITION_TEETH_CHANGED_AFTER_PREFLIGHT")
            }
            val result=coordinator.submitPendingEntry(addition)
            assertTrue(verified)
            assertEquals(result.toString(),!invalidate,result.getBoolean("accepted"))
            assertEquals(if(invalidate) 2 else 3,exchange.posts("/fapi/v1/algoOrder"))
            assertEquals(0,exchange.posts("/fapi/v1/order"))
            assertEquals(1,exchange.algos.values.count { it.optString("closePosition")=="true" && it.optString("algoStatus")=="NEW" })
        }
    }

    @Test fun markCrossingBeforeStopPostDoesNotLeaveAnUnknownPhantomStop() {
        for(direction in NativeFuturesCampaignCoordinator.Direction.entries) {
            val exchange=Exchange(direction)
            val coordinator=NativeFuturesCampaignCoordinator(SettlementTestStore()) { exchange.adapter() }
            assertTrue(coordinator.reconcile().getBoolean("ok"))
            assertTrue(coordinator.submitPendingEntry(plan(direction)).getBoolean("accepted"))
            exchange.fill()
            exchange.orders.getValue("42").put("type", "MARKET")
            exchange.positionSnapshotTransform = { rows -> if (rows.length() == 0) SettlementFixture.flat() else rows }
            var reads=0
            exchange.beforeMarkRead={
                if(++reads==2) exchange.mark=if(direction.name=="LONG") 94.0 else 106.0
            }
            assertFalse(coordinator.reconcile().getBoolean("ok"))
            val owner=coordinator.intentsSnapshot().getJSONObject(0)
            // Updated P0 recovery persists proof immediately after the
            // crossed-mark hazard; it must NOT create an unproven stop POST.
            assertEquals("NEVER_SUBMITTED_PROVEN",owner.getString("protection_status"))
            assertEquals("NEVER_SUBMITTED_PROVEN",owner.getString("unprotected_safety_guard_origin"))
            assertTrue(owner.optString("protection_client_id").isBlank())
            assertFalse(owner.optBoolean("protection_post_attempted",false))
            assertEquals(1,exchange.posts("/fapi/v1/algoOrder")) // Only the initial entry was posted.
            val next=coordinator.reconcile()
            val request=next.getJSONArray("required_safety_exits").getJSONObject(0)
            assertEquals("NEVER_SUBMITTED_PROVEN",request.getString("guard_origin"))
            assertTrue(coordinator.executeRequiredUnprotectedSafetyExit(request).getBoolean("ok"))
            assertEquals(1,exchange.posts("/fapi/v1/order"))
            assertEquals(0.0,exchange.quantity,0.0)
        }
    }

    @Test fun missingMarkPriceDoesNotAuthorizeEmergencyExitForAnUnplacedStop() {
        for (direction in NativeFuturesCampaignCoordinator.Direction.entries) {
            val exchange = Exchange(direction)
            val journal = Journal()
            val coordinator = NativeFuturesCampaignCoordinator(journal) { exchange.adapter() }
            assertTrue(coordinator.reconcile().getBoolean("ok"))
            assertTrue(coordinator.submitPendingEntry(plan(direction)).getBoolean("accepted"))
            exchange.fill()
            exchange.mark = Double.NaN

            val uncertain = coordinator.reconcile()
            assertFalse(uncertain.toString(), uncertain.getBoolean("ok"))
            assertEquals(0, uncertain.getJSONArray("required_safety_exits").length())
            assertEquals("NOT_SUBMITTED", coordinator.intentsSnapshot().getJSONObject(0).getString("protection_status"))
            assertEquals(1, exchange.posts("/fapi/v1/algoOrder"))
            assertEquals(0, exchange.posts("/fapi/v1/order"))

            exchange.mark = 100.0
            val restarted = NativeFuturesCampaignCoordinator(journal) { exchange.adapter() }
            val protected = restarted.reconcile()
            assertTrue(protected.toString(), protected.getBoolean("ok"))
            assertEquals(2, exchange.posts("/fapi/v1/algoOrder"))
            assertEquals(0, exchange.posts("/fapi/v1/order"))
        }
    }

    @Test fun explicitlyRejectedInitialStopRecoversAcrossRestartOrReducesOnceIfStillCrossed() {
        for (direction in NativeFuturesCampaignCoordinator.Direction.entries) {
            for (markRecovers in listOf(false, true)) {
                val exchange = Exchange(direction)
                val journal = SettlementTestStore()
                val coordinator = NativeFuturesCampaignCoordinator(journal) { exchange.adapter() }
                assertTrue(coordinator.reconcile().getBoolean("ok"))
                assertTrue(coordinator.submitPendingEntry(plan(direction)).getBoolean("accepted"))
                exchange.fill()
                // The signed child is a standard MARKET order; the peer supplies an
                // explicit zero position only after its modeled quantity reaches zero.
                exchange.orders.getValue("42").put("type", "MARKET")
                exchange.positionSnapshotTransform = { rows ->
                    if (rows.length() == 0) SettlementFixture.flat() else rows
                }
                exchange.beforeRequest = { request, params ->
                    if (request.method == "POST" && request.url.encodedPath == "/fapi/v1/algoOrder" &&
                        params["closePosition"] == "true") {
                        exchange.mark = if (direction == NativeFuturesCampaignCoordinator.Direction.LONG) 94.0 else 106.0
                        exchange.rejectProtectionCode = -2021
                    }
                }
                val rejected = coordinator.reconcile()
                assertFalse(rejected.toString(), rejected.getBoolean("ok"))
                assertEquals(2, exchange.posts("/fapi/v1/algoOrder"))
                val owner = coordinator.intentsSnapshot().getJSONObject(0)
                assertEquals("NOT_SUBMITTED", owner.getString("protection_status"))
                assertTrue(owner.getString("initial_stop_rejection_id").isNotBlank())
                assertTrue(owner.optString("protection_client_id").isBlank())
                exchange.beforeRequest = null
                exchange.rejectProtectionCode = null

                val restarted = NativeFuturesCampaignCoordinator(journal) { exchange.adapter() }
                val request = restarted.reconcile().getJSONArray("required_safety_exits").getJSONObject(0)
                assertEquals("INITIAL_STOP_TRIGGER_REJECTED", request.getString("guard_origin"))
                if (markRecovers) {
                    exchange.mark = 100.0
                    assertFalse(restarted.executeRequiredUnprotectedSafetyExit(request).getBoolean("ok"))
                    assertEquals(0, exchange.posts("/fapi/v1/order"))
                    val protected = restarted.reconcile()
                    assertTrue(protected.toString(), protected.getBoolean("ok"))
                    assertEquals(3, exchange.posts("/fapi/v1/algoOrder"))
                    assertEquals(1, exchange.algos.values.count { it.optString("closePosition") == "true" })
                } else {
                    exchange.beforeRequest = { lookup, params ->
                        if (lookup.method == "GET" && lookup.url.encodedPath == "/fapi/v1/algoOrder" &&
                            params["clientAlgoId"] == owner.getString("initial_stop_rejection_id")) {
                            throw FuturesHttpException(503, -2013, """{"code":-2013}""", "/fapi/v1/algoOrder")
                        }
                    }
                    assertFalse(restarted.executeRequiredUnprotectedSafetyExit(request).getBoolean("ok"))
                    assertEquals(0, exchange.posts("/fapi/v1/order"))
                    exchange.beforeRequest = null
                    val closed = restarted.executeRequiredUnprotectedSafetyExit(request)
                    assertTrue(closed.toString(), closed.getBoolean("ok"))
                    assertEquals(1, journal.successfulReleaseWrites)
                    assertNotNull(JSONArray(journal.readState(SettlementFixture.key)).getJSONObject(0).optJSONObject(FuturesCampaignSettlement.KEY))
                    assertEquals(0.0, exchange.quantity, 0.0)
                    assertFalse(restarted.executeRequiredUnprotectedSafetyExit(request).getBoolean("ok"))
                    assertEquals(1, exchange.posts("/fapi/v1/order"))
                    assertEquals(2, exchange.posts("/fapi/v1/algoOrder"))
                }
            }
        }
    }

    @Test fun definitiveProtectiveTimestampRejectionsAllowRecoveryAfterRestart() {
        for (direction in NativeFuturesCampaignCoordinator.Direction.entries) {
            for (resyncFails in listOf(false, true)) {
                val exchange = Exchange(direction)
                val journal = Journal()
                val coordinator = NativeFuturesCampaignCoordinator(journal) { exchange.adapter() }
                assertTrue(coordinator.reconcile().getBoolean("ok"))
                assertTrue(coordinator.submitPendingEntry(plan(direction)).getBoolean("accepted"))
                exchange.fill()
                exchange.rejectProtectionCode = -1021
                var stopPosts = 0
                exchange.beforeRequest = { request, params ->
                    val path = request.url.encodedPath
                    if (request.method == "POST" && path == "/fapi/v1/algoOrder" &&
                        params["closePosition"] == "true") {
                        stopPosts++
                    }
                    if (resyncFails && stopPosts > 0 && path == "/fapi/v1/time") {
                        throw java.io.IOException("Network lost during exchange clock resync")
                    }
                }

                val rejected = coordinator.reconcile()
                assertFalse(rejected.toString(), rejected.getBoolean("ok"))
                assertFalse(coordinator.status().getBoolean("ready_for_new_entry"))
                val owner = coordinator.intentsSnapshot().getJSONObject(0)
                assertEquals("NOT_SUBMITTED", owner.getString("protection_status"))
                assertTrue(owner.optString("protection_client_id").isBlank())
                assertEquals(if (resyncFails) 1 else 2, stopPosts)

                exchange.beforeRequest = null
                exchange.rejectProtectionCode = null
                val restarted = NativeFuturesCampaignCoordinator(journal) { exchange.adapter() }
                val protected = restarted.reconcile()
                assertTrue(protected.toString(), protected.getBoolean("ok"))
                assertEquals(stopPosts + 2, exchange.posts("/fapi/v1/algoOrder"))
                assertEquals(1, exchange.algos.values.count { it.optBoolean("closePosition") })
                assertEquals(0, exchange.posts("/fapi/v1/order"))
            }
        }
    }

    @Test fun actualLostProtectivePostReplyKeepsItsIdAndIsAdoptedWithoutRetry() {
        for(direction in NativeFuturesCampaignCoordinator.Direction.entries) {
            for (timestampRejectedFirst in listOf(false, true)) {
                val exchange = Exchange(direction)
                val coordinator = NativeFuturesCampaignCoordinator(Journal()) { exchange.adapter() }
                assertTrue(coordinator.reconcile().getBoolean("ok"))
                assertTrue(coordinator.submitPendingEntry(plan(direction)).getBoolean("accepted"))
                exchange.fill()
                exchange.loseProtectionReply = true
                var stopPosts = 0
                exchange.beforeRequest = { request, params ->
                    if (request.method == "POST" && request.url.encodedPath == "/fapi/v1/algoOrder" &&
                        params["closePosition"] == "true") {
                        stopPosts++
                        exchange.rejectProtectionCode = (-1021).takeIf { timestampRejectedFirst && stopPosts == 1 }
                    }
                }
                assertFalse(coordinator.reconcile().getBoolean("ok"))
                val owner = coordinator.intentsSnapshot().getJSONObject(0)
                assertEquals("SUBMISSION_UNKNOWN", owner.getString("protection_status"))
                assertTrue(owner.getString("protection_client_id").isNotBlank())
                val next = coordinator.reconcile()
                assertTrue(next.toString(), next.getBoolean("ok"))
                assertEquals(if (timestampRejectedFirst) 2 else 1, stopPosts)
                assertEquals(1, exchange.algos.values.count { it.optBoolean("closePosition") })
                assertEquals(0, exchange.posts("/fapi/v1/order"))
            }
        }
    }

    @Test fun partialFillLostStopReplyAndCoordinatorRestartPreserveSingleProtectiveOrderBothDirections() {
        // Combined P0 fault scenario, not merely separate unit tests:
        // a PARTIALLY_FILLED conditional child leaves a remainder to cancel;
        // STOP POST succeeds on the modeled exchange but its reply is lost;
        // a fresh coordinator must adopt ONLY the exact already-placed stop.
        for (direction in NativeFuturesCampaignCoordinator.Direction.entries) {
            val exchange = Exchange(direction)
            val journal = Journal()
            val coordinator = NativeFuturesCampaignCoordinator(journal) { exchange.adapter() }
            assertTrue(coordinator.reconcile().getBoolean("ok"))
            assertTrue(coordinator.submitPendingEntry(plan(direction)).getBoolean("accepted"))
            exchange.fill(fraction = 0.4, childClientId = "SIGNED_CHILD_ONLY")
            exchange.loseProtectionReply = true

            val uncertain = coordinator.reconcile()
            assertFalse(uncertain.toString(), uncertain.optBoolean("ok"))
            val pending = coordinator.intentsSnapshot().getJSONObject(0)
            assertEquals("SUBMISSION_UNKNOWN", pending.optString("protection_status"))
            assertTrue(pending.optString("protection_client_id").isNotBlank())
            assertEquals("CANCELED", exchange.orders.getValue("42").getString("status"))
            val postsAfterLostReply = exchange.posts("/fapi/v1/algoOrder")
            assertEquals(1, exchange.algos.values.count {
                it.optString("closePosition") == "true" && it.optString("algoStatus") == "NEW"
            })
            assertEquals(0, exchange.posts("/fapi/v1/order"))

            val recovered = NativeFuturesCampaignCoordinator(journal) { exchange.adapter() }
            val resolved = recovered.reconcile()
            assertTrue(resolved.toString(), resolved.optBoolean("ok"))
            assertEquals("OPEN_PROTECTED", recovered.state.name)
            assertEquals("PROTECTED", recovered.intentsSnapshot().getJSONObject(0)
                .optString("protection_status"))
            assertEquals(postsAfterLostReply, exchange.posts("/fapi/v1/algoOrder"))
            assertEquals(1, exchange.algos.values.count {
                it.optString("closePosition") == "true" && it.optString("algoStatus") == "NEW"
            })
            assertEquals(0, exchange.posts("/fapi/v1/order"))
        }
    }

    @Test fun previousInstallWilliamsStopIsObservedNotCanceledOrSilentlyAdoptedLongAndShort() {
        for(direction in NativeFuturesCampaignCoordinator.Direction.entries) {
            val exchange=Exchange(direction)
            exchange.quantity=if(direction.name=="LONG") 1.0 else -1.0
            exchange.entry=if(direction.name=="LONG") 101.0 else 99.0
            exchange.mark=if(direction.name=="LONG") 100.0 else 100.0
            val stopId="W2PS_BTCUSDT_1234567890"
            val stop=JSONObject().put("symbol","BTCUSDT")
                .put("clientAlgoId",stopId).put("algoId","5001")
                .put("algoStatus","NEW").put("orderType","STOP_MARKET")
                .put("side",if(direction.name=="LONG") "SELL" else "BUY")
                .put("positionSide","BOTH").put("workingType","MARK_PRICE")
                .put("priceProtect",false).put("closePosition","true")
                .put("triggerPrice",if(direction.name=="LONG") "95" else "105")
            exchange.algos["5001"]=stop
            val newInstall=NativeFuturesCampaignCoordinator(Journal()) { exchange.adapter() }
            val inspected=newInstall.reconcile()
            assertFalse(inspected.toString(),inspected.getBoolean("ok"))
            val observations=inspected.getJSONArray("exchange_protection_observations")
            assertEquals(inspected.toString(),1,observations.length())
            assertEquals("EXTERNAL_PROTECTED",observations.getJSONObject(0).getString("stop_proof"))
            assertEquals(stopId,observations.getJSONObject(0).getString("protection_client_id"))
            assertFalse(observations.getJSONObject(0).getBoolean("automatic_trailing_authorized"))
            assertEquals("RECONCILE_REQUIRED",newInstall.state.name)
            assertEquals(0,newInstall.intentsSnapshot().length())
            assertEquals(0,exchange.posts("/fapi/v1/algoOrder"))
            assertEquals(0,exchange.posts("/fapi/v1/order"))
            assertEquals("NEW",stop.getString("algoStatus"))
            assertEquals(1,inspected.getJSONArray("external_open_orders").length())
            assertTrue(newInstall.status().getJSONArray("exchange_protection_observations").length()>0)
            assertFalse(newInstall.status().getBoolean("ready_for_new_entry"))
        }
    }

    @Test fun malformedPreviousInstallStopIsNotMisreportedAsProtectedOrReplaced() {
        val exchange=Exchange(NativeFuturesCampaignCoordinator.Direction.LONG)
        exchange.quantity=1.0
        exchange.entry=101.0
        exchange.mark=100.0
        val foreign=JSONObject().put("symbol","BTCUSDT")
            .put("clientAlgoId","W2PS_BTCUSDT_1234567890").put("algoId","5001")
            .put("algoStatus","NEW").put("orderType","STOP_MARKET")
            .put("side","BUY").put("positionSide","BOTH")
            .put("workingType","MARK_PRICE").put("closePosition","true")
            .put("triggerPrice","95")
        exchange.algos["5001"]=foreign
        val coordinator=NativeFuturesCampaignCoordinator(Journal()) { exchange.adapter() }
        val result=coordinator.reconcile()
        assertFalse(result.getBoolean("ok"))
        assertEquals("STOP_UNCONFIRMED",
            result.getJSONArray("exchange_protection_observations")
                .getJSONObject(0).getString("stop_proof"))
        assertEquals(0,exchange.posts("/fapi/v1/algoOrder"))
        assertEquals(0,exchange.posts("/fapi/v1/order"))
        assertFalse(coordinator.status().getBoolean("ready_for_new_entry"))
    }

    @Test fun resetProtectionBindingOnUpgradeRecoversOnlySameAuthenticatedFillAndStop() {
        for(direction in NativeFuturesCampaignCoordinator.Direction.entries) {
            val journal=Journal()
            val exchange=Exchange(direction)
            val old=NativeFuturesCampaignCoordinator(journal) { exchange.adapter() }
            assertTrue(old.reconcile().getBoolean("ok"))
            assertTrue(old.submitPendingEntry(plan(direction)).getBoolean("accepted"))
            exchange.fill()
            assertTrue(old.reconcile().toString(),old.reconcile().getBoolean("ok"))
            val before=old.intentsSnapshot().getJSONObject(0)
            val legacyStopId=before.getString("protection_client_id")
            val postsBefore=exchange.posts("/fapi/v1/algoOrder")
            val rows=JSONArray(requireNotNull(journal.readState("futures_campaign_intents_v2")))
            rows.getJSONObject(0).remove("protection_client_id")
            rows.getJSONObject(0).put("protection_status","NOT_SUBMITTED")
            journal.writeState("futures_campaign_intents_v2",rows.toString())
            val upgraded=NativeFuturesCampaignCoordinator(journal) { exchange.adapter() }
            val result=upgraded.reconcile()
            assertTrue(result.toString(),result.getBoolean("ok"))
            assertEquals(legacyStopId,upgraded.intentsSnapshot().getJSONObject(0).getString("protection_client_id"))
            assertEquals("EXACT_DERIVED_W2PS_AND_AUTHENTICATED_FILL",
                upgraded.intentsSnapshot().getJSONObject(0).getString("protection_rebound_proof"))
            assertEquals("PROTECTED",upgraded.intentsSnapshot().getJSONObject(0).getString("protection_status"))
            assertEquals(postsBefore,exchange.posts("/fapi/v1/algoOrder"))
            assertEquals(0,exchange.posts("/fapi/v1/order"))
        }
    }

    @Test fun changedQuantityPreventsRebindingEvenWhenOldW2PSExists() {
        val journal=Journal()
        val exchange=Exchange(NativeFuturesCampaignCoordinator.Direction.LONG)
        val old=NativeFuturesCampaignCoordinator(journal) { exchange.adapter() }
        assertTrue(old.reconcile().getBoolean("ok"))
        assertTrue(old.submitPendingEntry(plan(NativeFuturesCampaignCoordinator.Direction.LONG)).getBoolean("accepted"))
        exchange.fill()
        assertTrue(old.reconcile().getBoolean("ok"))
        val rows=JSONArray(requireNotNull(journal.readState("futures_campaign_intents_v2")))
        rows.getJSONObject(0).remove("protection_client_id")
        rows.getJSONObject(0).put("protection_status","NOT_SUBMITTED")
        journal.writeState("futures_campaign_intents_v2",rows.toString())
        exchange.quantity*=2
        val revived=NativeFuturesCampaignCoordinator(journal) { exchange.adapter() }
        val r=revived.reconcile()
        assertFalse(r.getBoolean("ok"))
        assertFalse(revived.intentsSnapshot().getJSONObject(0).has("protection_rebound_proof"))
        assertEquals(0,exchange.posts("/fapi/v1/order"))
    }

    @Test fun unrelatedManualOrderCannotFreezeOwnedTc2StructuralStopTrail() {
        for(direction in NativeFuturesCampaignCoordinator.Direction.entries) {
            val (coordinator,exchange)=open(direction)
            val foreign=JSONObject().put("symbol","SOLUSDT")
                .put("orderId","900").put("clientOrderId","USER_OTHER_PAIR")
                .put("side","BUY").put("status","NEW")
                .put("type","LIMIT").put("positionSide","BOTH")
            exchange.orders["900"]=foreign
            val inspected=coordinator.reconcile()
            assertFalse(inspected.toString(),inspected.getBoolean("ok"))
            assertEquals("RECONCILE_REQUIRED",coordinator.state.name)
            val eligible=inspected.getJSONArray("verified_external_stop_management_symbols")
            assertEquals(inspected.toString(),1,eligible.length())
            assertEquals("BTCUSDT",eligible.getString(0))
            assertFalse(coordinator.status().getBoolean("ready_for_new_entry"))
            val oldProtection=exchange.algos.values.single { it.optString("closePosition")=="true" }
            val newStop=if(direction.name=="LONG") "96" else "104"
            val moved=coordinator.trailProtectiveStop(
                "BTCUSDT",direction,newStop,
                "W2T_BTC_EXTPROOF_"+direction.name,
                reason="TC2_LAST_5_CLOSED_BARS"
            )
            assertTrue(moved.toString(),moved.getBoolean("ok"))
            assertEquals("RECONCILE_REQUIRED",coordinator.state.name)
            assertEquals("CANCELED",oldProtection.getString("algoStatus"))
            assertEquals(1,exchange.algos.values.count {
                it.optString("closePosition")=="true" && it.optString("algoStatus")=="NEW"
            })
            assertEquals(0,exchange.posts("/fapi/v1/order"))
            // Foreign SOL limit order is never canceled or edited by BTC trailing.
            assertEquals("NEW",foreign.getString("status"))
        }
    }

    private fun existingFullStop(exchange:Exchange, direction:NativeFuturesCampaignCoordinator.Direction): JSONObject {
        val stop=JSONObject()
            .put("symbol","BTCUSDT").put("algoId","5001")
            .put("clientAlgoId","W2PS_BTCUSDT_LEGACY")
            .put("algoStatus","NEW").put("orderType","STOP_MARKET")
            .put("side",if(direction==NativeFuturesCampaignCoordinator.Direction.LONG) "SELL" else "BUY")
            .put("positionSide","BOTH").put("workingType","MARK_PRICE")
            .put("priceProtect",false).put("closePosition","true")
            .put("triggerPrice",if(direction==NativeFuturesCampaignCoordinator.Direction.LONG) "95" else "105")
        exchange.algos["5001"]=stop
        return stop
    }

    @Test fun operatorApprovedExistingPositionsCanOnlyTightenConfirmedStopsInBothDirections() {
        for(direction in NativeFuturesCampaignCoordinator.Direction.entries) {
            val exchange=Exchange(direction)
            exchange.rejectSecondCloseAll=true
            exchange.quantity=if(direction==NativeFuturesCampaignCoordinator.Direction.LONG) 1.0 else -1.0
            exchange.entry=if(exchange.quantity>0) 101.0 else 99.0
            exchange.mark=100.0
            val old=existingFullStop(exchange,direction)
            val store=Journal()
            val coordinator=NativeFuturesCampaignCoordinator(store) { exchange.adapter() }
            assertFalse(coordinator.reconcile().getBoolean("ok"))
            val approved=coordinator.approveOperatorStopSupervision(
                "BTCUSDT","1",exchange.entry.toString(),old.getString("triggerPrice"),
                "СОПРОВОЖДАТЬ ТОЛЬКО СТОП")
            assertTrue(approved.toString(),approved.getBoolean("ok"))
            assertFalse(approved.getBoolean("strategy_ownership_verified"))
            assertEquals(0,coordinator.intentsSnapshot().length())
            val restart=NativeFuturesCampaignCoordinator(store) { exchange.adapter() }
            assertEquals("ACTIVE",restart.operatorSupervisionsSnapshot().getJSONObject(0).getString("state"))
            val moved=restart.trailOperatorSupervisedStop(
                "BTCUSDT",direction,
                if(exchange.quantity>0) "96" else "104","W2T_BTC_SUPERVISED")
            assertTrue(moved.toString(),moved.getBoolean("ok"))
            assertEquals("CANCELED",old.getString("algoStatus"))
            assertEquals(1,exchange.posts("/fapi/v1/algoOrder"))
            val submitted=Exchange.params(exchange.requests.single {
                it.method=="POST" && it.url.encodedPath=="/fapi/v1/algoOrder"
            })
            assertEquals("1",submitted["quantity"])
            assertEquals("true",submitted["reduceOnly"])
            assertFalse(submitted.containsKey("closePosition"))
            assertEquals(0,exchange.posts("/fapi/v1/order"))
            assertEquals("ACTIVE",restart.operatorSupervisionsSnapshot().getJSONObject(0).getString("state"))
            assertFalse(restart.status().optBoolean("ready_for_new_entry"))
        }
    }

    @Test fun operatorTakeoverRequiresExactFreshExchangeProofAndDurableConsent() {
        val exchange=Exchange(NativeFuturesCampaignCoordinator.Direction.LONG)
        exchange.quantity=1.0;exchange.entry=101.0;exchange.mark=100.0
        existingFullStop(exchange,NativeFuturesCampaignCoordinator.Direction.LONG)
        val store=Journal()
        val coordinator=NativeFuturesCampaignCoordinator(store) { exchange.adapter() }
        for ((qty,stop,consent) in listOf(
            Triple("2","95","СОПРОВОЖДАТЬ ТОЛЬКО СТОП"),
            Triple("1","94","СОПРОВОЖДАТЬ ТОЛЬКО СТОП"),
            Triple("1","95","")
        )) {
            assertThrows(Exception::class.java) {
                coordinator.approveOperatorStopSupervision("BTCUSDT",qty,"101",stop,consent)
            }
        }
        assertEquals(0,coordinator.operatorSupervisionsSnapshot().length())
        assertEquals(0,exchange.posts("/fapi/v1/algoOrder"))
        store.rejectWrites=true
        assertThrows(Exception::class.java) {
            coordinator.approveOperatorStopSupervision("BTCUSDT","1","101","95","СОПРОВОЖДАТЬ ТОЛЬКО СТОП")
        }
        assertEquals(0,exchange.posts("/fapi/v1/algoOrder"))
    }

    @Test fun supervisedStopFailsClosedOnPositionIncreaseAndLostBinanceReply() {
        val exchange=Exchange(NativeFuturesCampaignCoordinator.Direction.LONG)
        exchange.quantity=1.0;exchange.entry=101.0;exchange.mark=100.0
        val old=existingFullStop(exchange,NativeFuturesCampaignCoordinator.Direction.LONG)
        val coordinator=NativeFuturesCampaignCoordinator(Journal()) { exchange.adapter() }
        coordinator.approveOperatorStopSupervision(
            "BTCUSDT","1","101","95","СОПРОВОЖДАТЬ ТОЛЬКО СТОП")
        exchange.quantity=2.0
        assertThrows(Exception::class.java) {
            coordinator.trailOperatorSupervisedStop("BTCUSDT",
                NativeFuturesCampaignCoordinator.Direction.LONG,"96","W2T_VOLUME_CHANGED")
        }
        assertEquals(0,exchange.posts("/fapi/v1/algoOrder"))
        exchange.quantity=1.0
        exchange.loseProtectionReply=true
        val ambiguous=coordinator.trailOperatorSupervisedStop("BTCUSDT",
            NativeFuturesCampaignCoordinator.Direction.LONG,"96","W2T_LOST_REPLY")
        assertFalse(ambiguous.toString(),ambiguous.getBoolean("ok"))
        assertEquals("REPLACEMENT_UNRESOLVED",
            coordinator.operatorSupervisionsSnapshot().getJSONObject(0).getString("state"))
        assertEquals("NEW",old.getString("algoStatus"))
        assertEquals(1,exchange.posts("/fapi/v1/algoOrder"))
        assertThrows(Exception::class.java) {
            coordinator.trailOperatorSupervisedStop("BTCUSDT",
                NativeFuturesCampaignCoordinator.Direction.LONG,"97","W2T_SECOND_ATTEMPT")
        }
        assertEquals(1,exchange.posts("/fapi/v1/algoOrder"))
        val recovered=coordinator.recoverOperatorSupervisedStop("BTCUSDT")
        assertTrue(recovered.toString(),recovered.getBoolean("ok"))
        assertEquals("ACTIVE",coordinator.operatorSupervisionsSnapshot().getJSONObject(0).getString("state"))
        assertEquals("CANCELED",old.getString("algoStatus"))
        assertEquals(1,exchange.posts("/fapi/v1/algoOrder"))
        assertEquals(0,exchange.posts("/fapi/v1/order"))
    }

    @Test fun supervisedStopRejectsReusedClientIdentityAndNewForeignOrdersBeforePost() {
        val exchange=Exchange(NativeFuturesCampaignCoordinator.Direction.LONG)
        exchange.quantity=1.0;exchange.entry=101.0;exchange.mark=100.0
        val old=existingFullStop(exchange,NativeFuturesCampaignCoordinator.Direction.LONG)
        val coordinator=NativeFuturesCampaignCoordinator(Journal()) { exchange.adapter() }
        coordinator.approveOperatorStopSupervision("BTCUSDT","1","101","95","СОПРОВОЖДАТЬ ТОЛЬКО СТОП")
        assertThrows(Exception::class.java) {
            coordinator.trailOperatorSupervisedStop("BTCUSDT",
                NativeFuturesCampaignCoordinator.Direction.LONG,"96",old.getString("clientAlgoId"))
        }
        exchange.orders["foreign"]=JSONObject().put("symbol","BTCUSDT").put("status","NEW")
        assertThrows(Exception::class.java) {
            coordinator.trailOperatorSupervisedStop("BTCUSDT",
                NativeFuturesCampaignCoordinator.Direction.LONG,"96","W2T_FOREIGN_ORDER")
        }
        assertEquals(0,exchange.posts("/fapi/v1/algoOrder"))
        assertEquals("NEW",old.getString("algoStatus"))
        assertEquals("ACTIVE",coordinator.operatorSupervisionsSnapshot().getJSONObject(0).getString("state"))
    }

    @Test fun uncertainSupervisedReplacementRechecksExposureImmediatelyBeforeOldStopCancellation() {
        for (foreignOrder in listOf(false,true)) {
            val exchange=Exchange(NativeFuturesCampaignCoordinator.Direction.LONG)
            exchange.quantity=1.0;exchange.entry=101.0;exchange.mark=100.0
            val old=existingFullStop(exchange,NativeFuturesCampaignCoordinator.Direction.LONG)
            val coordinator=NativeFuturesCampaignCoordinator(Journal()) { exchange.adapter() }
            coordinator.approveOperatorStopSupervision("BTCUSDT","1","101","95","СОПРОВОЖДАТЬ ТОЛЬКО СТОП")
            exchange.loseProtectionReply=true
            assertFalse(coordinator.trailOperatorSupervisedStop("BTCUSDT",
                NativeFuturesCampaignCoordinator.Direction.LONG,"96","W2T_LOST_RECHECK").getBoolean("ok"))
            exchange.beforeMarkRead={
                if(foreignOrder) exchange.orders["racing"]=JSONObject().put("symbol","BTCUSDT").put("status","NEW")
                else exchange.quantity=2.0
            }
            assertThrows(Exception::class.java) { coordinator.recoverOperatorSupervisedStop("BTCUSDT") }
            assertEquals("NEW",old.getString("algoStatus"))
            assertEquals(1,exchange.posts("/fapi/v1/algoOrder"))
            assertEquals(0,exchange.requests.count { it.method=="DELETE" })
            assertEquals("REPLACEMENT_UNRESOLVED",
                coordinator.operatorSupervisionsSnapshot().getJSONObject(0).getString("state"))
        }
    }

    @Test fun approvedSupervisionHasIndependentObservableAuthorityWithoutInventingEntryOwnership() {
        val exchange=Exchange(NativeFuturesCampaignCoordinator.Direction.LONG)
        exchange.quantity=1.0;exchange.entry=101.0;exchange.mark=100.0
        existingFullStop(exchange,NativeFuturesCampaignCoordinator.Direction.LONG)
        val store=Journal()
        val coordinator=NativeFuturesCampaignCoordinator(store) { exchange.adapter() }
        coordinator.approveOperatorStopSupervision("BTCUSDT","1","101","95","СОПРОВОЖДАТЬ ТОЛЬКО СТОП")
        assertFalse(coordinator.reconcile().getBoolean("ok"))
        val observation=coordinator.status().getJSONArray("exchange_protection_observations").getJSONObject(0)
        assertEquals("EXTERNAL_PROTECTED",observation.getString("stop_proof"))
        assertTrue(observation.getBoolean("automatic_trailing_authorized"))
        assertEquals("OPERATOR_APPROVED_STOP_ONLY",observation.getString("management_mode"))
        assertFalse(observation.getBoolean("strategy_ownership_verified"))
        coordinator.recordOperatorSupervisionObservation("BTCUSDT","WAITING_FOR_STRUCTURE","No improvement",1234L)
        val restored=NativeFuturesCampaignCoordinator(store) { exchange.adapter() }
            .operatorSupervisionsSnapshot().getJSONObject(0)
        assertEquals("WAITING_FOR_STRUCTURE",restored.getString("last_evaluation_status"))
        assertEquals(1234L,restored.getLong("last_evaluated_closed_bar_at_ms"))
        assertEquals("ACTIVE",restored.getString("state"))
        assertEquals(0,coordinator.intentsSnapshot().length())
        assertEquals(0,exchange.posts("/fapi/v1/algoOrder"))
        assertEquals(0,exchange.posts("/fapi/v1/order"))
    }

    @Test fun definiteSupervisedStopRejectionsPersistTheCauseAndResumeOnlyAfterSignedOriginalProof() {
        for(direction in NativeFuturesCampaignCoordinator.Direction.entries) for(code in listOf(-4130,-2021,-1111)) {
            val exchange=Exchange(direction)
            exchange.quantity=if(direction.name=="LONG") 1.0 else -1.0
            exchange.entry=101.0;exchange.mark=100.0
            val old=existingFullStop(exchange,direction)
            val journal=Journal()
            val coordinator=NativeFuturesCampaignCoordinator(journal) { exchange.adapter() }
            coordinator.approveOperatorStopSupervision("BTCUSDT","1","101",old.getString("triggerPrice"),
                "СОПРОВОЖДАТЬ ТОЛЬКО СТОП")
            val proposed=if(direction.name=="LONG") "96" else "104"
            coordinator.recordOperatorSupervisionObservation("BTCUSDT","STOP_PROPOSED","Closed H1",1234,proposed.toDouble())
            exchange.rejectProtectionCode=code
            assertFalse(coordinator.trailOperatorSupervisedStop("BTCUSDT",direction,proposed,"W2T_REJECTED").getBoolean("ok"))
            coordinator.recordOperatorSupervisionObservation("BTCUSDT","BLOCKED","Recovering")
            val restarted=NativeFuturesCampaignCoordinator(journal) { exchange.adapter() }
            val saved=restarted.operatorSupervisionsSnapshot().getJSONObject(0)
            assertEquals("REJECTED",saved.getString("pending_submission_outcome"))
            assertEquals(code,saved.getJSONObject("last_replacement_failure").getInt("exchange_code"))
            assertEquals(1234L,saved.getLong("last_evaluated_closed_bar_at_ms"))
            assertEquals(proposed.toDouble(),saved.getDouble("last_proposed_stop"),0.0)
            val recovered=restarted.recoverOperatorSupervisedStop("BTCUSDT")
            assertTrue(recovered.toString(),recovered.getBoolean("ok"))
            assertEquals("ORIGINAL_RETAINED",recovered.getString("recovery_status"))
            assertEquals("NEW",old.getString("algoStatus"))
            assertEquals(0,exchange.requests.count { it.method=="DELETE" })
            assertEquals(1,exchange.posts("/fapi/v1/algoOrder"))
            assertEquals("ACTIVE",restarted.operatorSupervisionsSnapshot().getJSONObject(0).getString("state"))
            exchange.rejectProtectionCode=null
            assertTrue(restarted.trailOperatorSupervisedStop("BTCUSDT",direction,proposed,"W2T_AFTER_REJECTION").getBoolean("ok"))
            assertEquals(2,exchange.posts("/fapi/v1/algoOrder"))
            assertEquals(0,exchange.posts("/fapi/v1/order"))
        }
    }

    @Test fun failedSupervisedStopPreflightIsNeverTreatedAsAnAcceptedPost() {
        val direction=NativeFuturesCampaignCoordinator.Direction.LONG
        val exchange=Exchange(direction)
        exchange.quantity=1.0;exchange.entry=101.0;exchange.mark=100.0
        val old=existingFullStop(exchange,direction)
        val coordinator=NativeFuturesCampaignCoordinator(Journal()) { exchange.adapter() }
        coordinator.approveOperatorStopSupervision("BTCUSDT","1","101","95","СОПРОВОЖДАТЬ ТОЛЬКО СТОП")
        var markReads=0
        exchange.beforeMarkRead={ if(++markReads==2) exchange.mark=95.5 }
        assertFalse(coordinator.trailOperatorSupervisedStop("BTCUSDT",direction,"96","W2T_PREFLIGHT").getBoolean("ok"))
        assertEquals("NOT_SUBMITTED",coordinator.operatorSupervisionsSnapshot().getJSONObject(0)
            .getString("pending_submission_outcome"))
        assertEquals(0,exchange.posts("/fapi/v1/algoOrder"))
        exchange.beforeMarkRead=null;exchange.mark=100.0
        assertTrue(coordinator.recoverOperatorSupervisedStop("BTCUSDT").getBoolean("ok"))
        assertEquals("NEW",old.getString("algoStatus"))
        assertEquals(0,exchange.requests.count { it.method=="DELETE" })
    }

    private fun legacyUncertainSupervision(journal:Journal, old:JSONObject) {
        val rows=JSONArray(requireNotNull(journal.readState("futures_operator_stop_supervision_v1")))
        rows.getJSONObject(0).put("state","REPLACEMENT_UNRESOLVED")
            .put("previous_protection_client_id",old.getString("clientAlgoId"))
            .put("pending_protection_client_id","W2T_LEGACY_UNKNOWN")
            .put("pending_stop",if(old.getString("side")=="SELL") "96" else "104")
        journal.writeState("futures_operator_stop_supervision_v1",rows.toString())
    }

    @Test fun legacyUnknownAbsenceNeedsSeparatedSignedQueriesAndExactPendingCancellationBeforeResume() {
        for(direction in NativeFuturesCampaignCoordinator.Direction.entries) {
            val exchange=Exchange(direction)
            exchange.quantity=if(direction.name=="LONG") 1.0 else -1.0
            exchange.entry=101.0;exchange.mark=100.0
            val old=existingFullStop(exchange,direction)
            val journal=Journal()
            var now=100_000L
            val coordinator=NativeFuturesCampaignCoordinator(journal,{now}) { exchange.adapter() }
            coordinator.approveOperatorStopSupervision("BTCUSDT","1","101",old.getString("triggerPrice"),
                "СОПРОВОЖДАТЬ ТОЛЬКО СТОП")
            legacyUncertainSupervision(journal,old)
            assertFalse(coordinator.recoverOperatorSupervisedStop("BTCUSDT").getBoolean("ok"))
            assertEquals(0,exchange.requests.count { it.method=="DELETE" })
            val restarted=NativeFuturesCampaignCoordinator(journal,{now}) { exchange.adapter() }
            now+=59_999L
            assertFalse(restarted.recoverOperatorSupervisedStop("BTCUSDT").getBoolean("ok"))
            now++
            val recovered=restarted.recoverOperatorSupervisedStop("BTCUSDT")
            assertTrue(recovered.toString(),recovered.getBoolean("ok"))
            assertEquals("ORIGINAL_RETAINED",recovered.getString("recovery_status"))
            val cancellation=exchange.requests.single { it.method=="DELETE" }
            assertEquals("W2T_LEGACY_UNKNOWN",Exchange.params(cancellation)["clientAlgoId"])
            assertEquals("NEW",old.getString("algoStatus"))
            assertEquals(0,exchange.posts("/fapi/v1/algoOrder"))
            val saved=restarted.operatorSupervisionsSnapshot().getJSONObject(0)
            assertEquals("ACTIVE",saved.getString("state"))
            assertFalse(saved.has("pending_protection_client_id"))
            assertFalse(saved.has("last_replacement_failure")) // Original failure was never recorded by 4.53.2.
            assertEquals("SEPARATED_SIGNED_NOT_FOUND_AND_EXACT_CANCEL_FENCE",
                saved.getJSONObject("last_replacement_resolution").getString("proof"))
        }
    }

    @Test fun pendingQueryTransportFailureCannotBeUsedAsProofOfAbsence() {
        val direction=NativeFuturesCampaignCoordinator.Direction.LONG
        val exchange=Exchange(direction)
        exchange.quantity=1.0;exchange.entry=101.0;exchange.mark=100.0
        val old=existingFullStop(exchange,direction)
        val journal=Journal()
        val coordinator=NativeFuturesCampaignCoordinator(journal) { exchange.adapter() }
        coordinator.approveOperatorStopSupervision("BTCUSDT","1","101","95","СОПРОВОЖДАТЬ ТОЛЬКО СТОП")
        legacyUncertainSupervision(journal,old)
        exchange.failPendingQueries=true
        assertThrows(FuturesHttpException::class.java) { coordinator.recoverOperatorSupervisedStop("BTCUSDT") }
        val saved=coordinator.operatorSupervisionsSnapshot().getJSONObject(0)
        assertEquals("REPLACEMENT_UNRESOLVED",saved.getString("state"))
        assertFalse(saved.has("pending_absent_since_ms"))
        assertEquals("NEW",old.getString("algoStatus"))
        assertEquals(0,exchange.requests.count { it.method=="DELETE" || it.method=="POST" })
    }

    @Test fun terminalPendingStopsWithChildrenOrWrongIdentityNeverResumeSupervision() {
        for(child in listOf(false,true)) for(wrongTrigger in listOf(false,true)) {
            val direction=NativeFuturesCampaignCoordinator.Direction.LONG
            val exchange=Exchange(direction)
            exchange.quantity=1.0;exchange.entry=101.0;exchange.mark=100.0
            val old=existingFullStop(exchange,direction)
            val journal=Journal()
            val coordinator=NativeFuturesCampaignCoordinator(journal) { exchange.adapter() }
            coordinator.approveOperatorStopSupervision("BTCUSDT","1","101","95","СОПРОВОЖДАТЬ ТОЛЬКО СТОП")
            legacyUncertainSupervision(journal,old)
            exchange.algos["6002"]=JSONObject(old.toString()).put("algoId","6002")
                .put("clientAlgoId","W2T_LEGACY_UNKNOWN").put("algoStatus","CANCELED")
                .put("triggerPrice",if(wrongTrigger) "97" else "96")
                .put("actualOrderId",if(child) "9001" else "").put("actualQty",if(child) "0.1" else "0")
            if(child || wrongTrigger) {
                assertThrows(Exception::class.java) { coordinator.recoverOperatorSupervisedStop("BTCUSDT") }
                assertEquals("REPLACEMENT_UNRESOLVED",coordinator.operatorSupervisionsSnapshot().getJSONObject(0).getString("state"))
            } else assertTrue(coordinator.recoverOperatorSupervisedStop("BTCUSDT").getBoolean("ok"))
            assertEquals("NEW",old.getString("algoStatus"))
            assertEquals(0,exchange.requests.count { it.method=="DELETE" || it.method=="POST" })
        }
    }

    @Test fun formerSupervisedPositionClosureSurvivesRestartWithExactExchangeHistoryAndNoMutations() {
        val direction=NativeFuturesCampaignCoordinator.Direction.LONG
        val exchange=Exchange(direction)
        exchange.quantity=1.0;exchange.entry=101.0;exchange.mark=100.0
        val old=existingFullStop(exchange,direction)
        val journal=Journal();var now=100_000L
        val coordinator=NativeFuturesCampaignCoordinator(journal,{now}) { exchange.adapter() }
        coordinator.approveOperatorStopSupervision("BTCUSDT","1","101","95","СОПРОВОЖДАТЬ ТОЛЬКО СТОП")
        old.put("algoStatus","FINISHED").put("actualOrderId",42L)
        exchange.quantity=0.0;now=102_000L
        exchange.orders["42"]=JSONObject().put("symbol","BTCUSDT").put("orderId",42L)
            .put("side","SELL").put("positionSide","BOTH").put("status","FILLED").put("executedQty","1")
        exchange.tradeFills.put(JSONObject().put("symbol","BTCUSDT").put("orderId",42L).put("id",777L)
            .put("side","SELL").put("positionSide","BOTH").put("qty","1").put("price","95.1")
            .put("realizedPnl","-5.9").put("commission","0.04").put("commissionAsset","USDT").put("time",101_000L))
        assertTrue(coordinator.reconcile().getBoolean("ok"))
        assertEquals("CLOSED_PENDING_EVIDENCE",coordinator.operatorSupervisionsSnapshot().getJSONObject(0).getString("state"))
        coordinator.refreshOperatorClosedTradeHistory()
        val restored=NativeFuturesCampaignCoordinator(journal,{now}) { exchange.adapter() }
        val r=restored.operatorSupervisionsSnapshot().getJSONObject(0)
        assertEquals("CLOSED_EXCHANGE_CONFIRMED",r.getString("state"))
        assertEquals(95.1,r.getJSONObject("confirmed_closure").getDouble("exit_price"),0.0)
        assertEquals(101_000L,r.getJSONObject("confirmed_closure").getLong("closed_at"))
        val requestsBefore=exchange.requests.size
        restored.refreshOperatorClosedTradeHistory()
        assertEquals(requestsBefore,exchange.requests.size)
        assertEquals(0,exchange.requests.count { it.method!="GET" })
        assertEquals(0,restored.intentsSnapshot().length())
    }

    @Test fun missingClosureEvidenceRemainsVisibleAndDoesNotHammerTheExchangeOrCancelTheStop() {
        val direction=NativeFuturesCampaignCoordinator.Direction.LONG
        val exchange=Exchange(direction)
        exchange.quantity=1.0;exchange.entry=101.0;exchange.mark=100.0
        val old=existingFullStop(exchange,direction)
        val journal=Journal();var now=100_000L
        val coordinator=NativeFuturesCampaignCoordinator(journal,{now}) { exchange.adapter() }
        coordinator.approveOperatorStopSupervision("BTCUSDT","1","101","95","СОПРОВОЖДАТЬ ТОЛЬКО СТОП")
        exchange.quantity=0.0;now=102_000L
        coordinator.reconcile()
        coordinator.refreshOperatorClosedTradeHistory()
        val checked=exchange.requests.size
        coordinator.refreshOperatorClosedTradeHistory()
        assertEquals(checked,exchange.requests.size)
        val r=coordinator.operatorSupervisionsSnapshot().getJSONObject(0)
        assertEquals("CLOSED_PENDING_EVIDENCE",r.getString("state"))
        assertTrue(r.getString("closure_history_detail").isNotBlank())
        val rows=futuresVisibleTradeHistory(JSONArray(),coordinator.operatorSupervisionsSnapshot(),JSONArray())
        assertEquals(1,rows.length());assertTrue(rows.getJSONObject(0).isNull("exit_price"))
        assertEquals("NEW",old.getString("algoStatus"))
        assertEquals(0,exchange.requests.count { it.method!="GET" })
    }

    private class SimulatedProcessDeath : Error("simulated process death")

    @Test fun nativeSwapBridgesProtectionAndNeverPostsTwoCloseAllStopsLongAndShort() {
        for (direction in NativeFuturesCampaignCoordinator.Direction.entries) {
            val (coordinator, exchange) = open(direction)
            exchange.rejectSecondCloseAll = true
            val operations = mutableListOf<String>()
            exchange.afterAlgoMutation = { request, row ->
                operations += "${request.method}:${row.optString("clientAlgoId")}"
                val active = exchange.algos.values.filter { it.optString("algoStatus") == "NEW" }
                assertTrue("Protection gap at $operations", active.any {
                    isFullPositionFuturesStop(it, "BTCUSDT", direction.name,
                        kotlin.math.abs(exchange.quantity).toString().toBigDecimal(), exchange.mark)
                })
                assertTrue(active.count { it.optString("closePosition") == "true" } <= 1)
            }
            val oldId = coordinator.intentsSnapshot().getJSONObject(0).getString("protection_client_id")
            val next = if (direction.name == "LONG") "96" else "104"
            val result = coordinator.trailProtectiveStop("BTCUSDT", direction, next, "W2T_NATIVE_${direction.name}")
            assertTrue(result.toString(), result.getBoolean("ok"))
            assertEquals(4, operations.size)
            assertTrue(operations[0].startsWith("POST:W2B_"))
            assertEquals("DELETE:$oldId", operations[1])
            assertEquals("POST:W2T_NATIVE_${direction.name}", operations[2])
            assertTrue(operations[3].startsWith("DELETE:W2B_"))
            val active = exchange.algos.values.single { it.optString("algoStatus") == "NEW" }
            assertTrue(active.optBoolean("closePosition", false))
            assertFalse(active.has("quantity"))
            assertFalse(coordinator.intentsSnapshot().getJSONObject(0).has("native_stop_replacement"))
            // No second account-wide reconciliation is needed to expose the
            // exchange-confirmed NEW stop; the old stop must not remain in
            // the cockpit's signed observations (Diagnostics 9).
            val stopProof = coordinator.status().getJSONArray("exchange_protection_observations")
            assertEquals(1, stopProof.length())
            val proof = stopProof.getJSONObject(0)
            assertEquals("OWNED_STOP_SEEN", proof.getString("stop_proof"))
            assertEquals("W2T_NATIVE_${direction.name}", proof.getString("protection_client_id"))
            assertEquals(0, proof.getString("stop").toBigDecimal().compareTo(next.toBigDecimal()))
            assertEquals(0, proof.getString("quantity").toBigDecimal()
                .compareTo(exchange.quantity.toString().toBigDecimal()))
            assertTrue(proof.getLong("observed_at_ms") > 0L)
            assertTrue(coordinator.reconcile().getBoolean("ok"))
            assertEquals(0, exchange.posts("/fapi/v1/order"))
        }
    }

    @Test fun nativeSwapRecoversProcessDeathAfterEveryMutationWithoutDuplicatePosts() {
        for (direction in NativeFuturesCampaignCoordinator.Direction.entries) for (deathAfter in 1..4) {
            val journal = Journal()
            val (coordinator, exchange) = open(direction, journal = journal)
            exchange.rejectSecondCloseAll = true
            var mutations = 0
            exchange.afterAlgoMutation = { _, _ -> if (++mutations == deathAfter) throw SimulatedProcessDeath() }
            val cid = "W2T_CRASH_${direction.name}_$deathAfter"
            assertThrows(SimulatedProcessDeath::class.java) {
                coordinator.trailProtectiveStop("BTCUSDT", direction,
                    if (direction.name == "LONG") "96" else "104", cid)
            }
            assertTrue(coordinator.intentsSnapshot().getJSONObject(0).has("native_stop_replacement"))
            exchange.afterAlgoMutation = null
            val restarted = NativeFuturesCampaignCoordinator(journal) { exchange.adapter() }
            val recovered = restarted.reconcile()
            assertTrue("$direction/$deathAfter: $recovered", recovered.getBoolean("ok"))
            val posts = exchange.requests.filter { it.method == "POST" && it.url.encodedPath == "/fapi/v1/algoOrder" }
                .map { Exchange.params(it) }
            assertEquals(1, posts.count { it["clientAlgoId"] == cid })
            assertEquals(1, posts.count { it["clientAlgoId"]?.startsWith("W2B_") == true })
            assertEquals(1, exchange.algos.values.count { it.optString("algoStatus") == "NEW" })
            assertEquals(cid, restarted.intentsSnapshot().getJSONObject(0).getString("protection_client_id"))
            assertEquals(0, exchange.posts("/fapi/v1/order"))
        }
    }

    @Test fun nativeSwapLostRepliesAtAllFourStagesAreResolvedByExactQueries() {
        for (direction in NativeFuturesCampaignCoordinator.Direction.entries) for (lostStage in 1..4) {
            val journal = Journal()
            val (coordinator, exchange) = open(direction, journal = journal)
            val oldId = coordinator.intentsSnapshot().getJSONObject(0).getString("protection_client_id")
            val cid = "W2T_LOST_${direction.name}_$lostStage"
            exchange.rejectSecondCloseAll = true
            exchange.beforeRequest = { request, params ->
                val id = params["clientAlgoId"].orEmpty()
                exchange.loseProtectionReply = request.method == "POST" &&
                    (lostStage == 1 && id.startsWith("W2B_") || lostStage == 3 && id == cid)
                exchange.loseCancelReply = request.method == "DELETE" &&
                    (lostStage == 2 && id == oldId || lostStage == 4 && id.startsWith("W2B_"))
            }
            val result = coordinator.trailProtectiveStop("BTCUSDT", direction,
                if (direction.name == "LONG") "96" else "104", cid)
            assertFalse("$direction/$lostStage: $result", result.getBoolean("ok"))
            assertTrue(exchange.algos.values.any { it.optString("algoStatus") == "NEW" })
            val failure = coordinator.status().getJSONArray("pending_intent_details").getJSONObject(0)
                .getJSONObject("last_native_stop_failure")
            assertEquals(503, failure.getInt("http_status"))
            exchange.beforeRequest = null; exchange.loseProtectionReply = false; exchange.loseCancelReply = false
            val restarted = NativeFuturesCampaignCoordinator(journal) { exchange.adapter() }
            val recovered = restarted.reconcile()
            assertTrue("$direction/$lostStage: $recovered", recovered.getBoolean("ok"))
            assertEquals(1, exchange.requests.count { it.method == "POST" && Exchange.params(it)["clientAlgoId"] == cid })
            assertEquals(1, exchange.requests.count { it.method == "POST" &&
                Exchange.params(it)["clientAlgoId"]?.startsWith("W2B_") == true })
            assertEquals(0, exchange.posts("/fapi/v1/order"))
        }
    }

    @Test fun nativeBridgeRejectionRetainsOldStopAndExportsFailureWithoutPostLoop() {
        for (direction in NativeFuturesCampaignCoordinator.Direction.entries) {
            var now = System.currentTimeMillis()
            val journal = Journal()
            val (coordinator, exchange) = open(direction, journal = journal, clock = { now })
            val old = exchange.algos.values.single { it.optString("closePosition") == "true" }
            exchange.rejectProtectionCode = -2022
            val result = coordinator.trailProtectiveStop("BTCUSDT", direction,
                if (direction.name == "LONG") "96" else "104", "W2T_REJECT_NATIVE")
            assertFalse(result.getBoolean("ok"))
            assertEquals("NEW", old.getString("algoStatus"))
            val tx = coordinator.intentsSnapshot().getJSONObject(0).getJSONObject("native_stop_replacement")
            assertEquals("REJECTED", tx.getString("bridge_outcome"))
            assertEquals(-2022, tx.getJSONObject("first_failure").getInt("exchange_code"))
            val posts = exchange.posts("/fapi/v1/algoOrder")
            exchange.rejectProtectionCode = null
            val restarted = NativeFuturesCampaignCoordinator(journal, clock = { now }) { exchange.adapter() }
            val retained = restarted.reconcile()
            assertTrue(retained.toString(), retained.getBoolean("ok"))
            assertFalse(restarted.intentsSnapshot().getJSONObject(0).has("native_stop_replacement"))
            assertFalse(restarted.trailProtectiveStop("BTCUSDT", direction,
                if (direction.name == "LONG") "96" else "104", "W2T_COOLDOWN").getBoolean("ok"))
            assertEquals(posts, exchange.posts("/fapi/v1/algoOrder"))
            now += 61_000L
            assertTrue(restarted.reconcile().getBoolean("ok"))
            assertTrue(restarted.trailProtectiveStop("BTCUSDT", direction,
                if (direction.name == "LONG") "96" else "104", "W2T_AFTER_COOLDOWN").getBoolean("ok"))
        }
    }

    @Test fun nativeFinalRejectionKeepsBridgeAndOnlyRetriesDefiniteFailureAfterCooldown() {
        for (direction in NativeFuturesCampaignCoordinator.Direction.entries) {
            var now = System.currentTimeMillis()
            val journal = Journal()
            val (coordinator, exchange) = open(direction, journal = journal, clock = { now })
            val cid = "W2T_FINAL_REJECT_${direction.name}"
            exchange.beforeRequest = { request, params ->
                exchange.rejectProtectionCode = if (request.method == "POST" && params["clientAlgoId"] == cid) -2022 else null
            }
            val result = coordinator.trailProtectiveStop("BTCUSDT", direction,
                if (direction.name == "LONG") "96" else "104", cid)
            assertFalse(result.getBoolean("ok"))
            // After the old close-all has been canceled, its earlier signed
            // proof must not be advertised as current during bridge recovery.
            assertEquals(0, coordinator.status()
                .getJSONArray("exchange_protection_observations").length())
            val bridge = exchange.algos.values.single { it.optString("algoStatus") == "NEW" }
            assertTrue(bridge.optBoolean("reduceOnly", false))
            exchange.beforeRequest = null; exchange.rejectProtectionCode = null
            val restarted = NativeFuturesCampaignCoordinator(journal, clock = { now }) { exchange.adapter() }
            val posts = exchange.posts("/fapi/v1/algoOrder")
            assertFalse(restarted.reconcile().getBoolean("ok"))
            assertEquals(posts, exchange.posts("/fapi/v1/algoOrder"))
            assertFalse(restarted.status().getBoolean("ready_for_new_entry"))
            now += 61_000L
            val recovered = restarted.reconcile()
            assertTrue(recovered.toString(), recovered.getBoolean("ok"))
            assertEquals("CANCELED", bridge.getString("algoStatus"))
            assertEquals(1, exchange.algos.values.count { it.optString("algoStatus") == "NEW" })
            assertEquals(0, exchange.posts("/fapi/v1/order"))
        }
    }

    @Test fun nativeSwapNeverReplaysUnknownPostThatHasNoExchangeRow() {
        for (direction in NativeFuturesCampaignCoordinator.Direction.entries) for (stage in listOf("bridge", "final")) {
            val journal = Journal()
            val (coordinator, exchange) = open(direction, journal = journal)
            journal.afterWrite = { key, value ->
                if (key == "futures_campaign_intents_v2" && JSONArray(value).getJSONObject(0)
                        .optJSONObject("native_stop_replacement")?.optString("phase") ==
                    if (stage == "bridge") "SUBMIT_BRIDGE" else "SUBMIT_FINAL") throw SimulatedProcessDeath()
            }
            assertThrows(SimulatedProcessDeath::class.java) {
                coordinator.trailProtectiveStop("BTCUSDT", direction,
                    if (direction.name == "LONG") "96" else "104", "W2T_NOT_SENT_$stage")
            }
            journal.afterWrite = null
            val posts = exchange.posts("/fapi/v1/algoOrder")
            val restarted = NativeFuturesCampaignCoordinator(journal) { exchange.adapter() }
            repeat(2) { assertFalse(restarted.reconcile().getBoolean("ok")) }
            assertEquals(posts, exchange.posts("/fapi/v1/algoOrder"))
            assertFalse(restarted.submitPendingEntry(plan(direction).copy(clientId = "W2H_BLOCKED_BY_UNKNOWN")).getBoolean("accepted"))
            assertTrue(exchange.algos.values.any { it.optString("algoStatus") == "NEW" })
            assertEquals(0, exchange.posts("/fapi/v1/order"))
        }
    }

    @Test fun nativeSwapRechecksQuantityEntryAndForeignOrdersBeforeDeletingOriginal() {
        for (direction in NativeFuturesCampaignCoordinator.Direction.entries) for (change in listOf("quantity", "entry", "ordinary", "algo")) {
            val (coordinator, exchange) = open(direction)
            val old = exchange.algos.values.single { it.optString("closePosition") == "true" }
            exchange.afterAlgoMutation = { request, row ->
                if (request.method == "POST" && row.optString("reduceOnly") == "true") when (change) {
                    "quantity" -> exchange.quantity *= 2
                    "entry" -> exchange.entry += 1
                    "ordinary" -> exchange.orders["foreign"] = JSONObject().put("symbol", "BTCUSDT")
                        .put("status", "NEW").put("clientOrderId", "USER_PENDING")
                    "algo" -> exchange.algos["foreign"] = JSONObject().put("symbol", "BTCUSDT")
                        .put("algoStatus", "NEW").put("clientAlgoId", "USER_PENDING_ALGO")
                }
            }
            val result = coordinator.trailProtectiveStop("BTCUSDT", direction,
                if (direction.name == "LONG") "96" else "104", "W2T_EXPOSURE_CHANGED")
            assertFalse("$direction/$change: $result", result.getBoolean("ok"))
            assertEquals("NEW", old.getString("algoStatus"))
            assertEquals(0, exchange.requests.count { it.method == "DELETE" })
            assertEquals(0, exchange.posts("/fapi/v1/order"))
        }
    }

    @Test fun legacyUnknownNativeReplacementRequiresSpacedSignedQueriesAndCancellationFence() {
        for (direction in NativeFuturesCampaignCoordinator.Direction.entries) {
            var now = System.currentTimeMillis()
            val journal = Journal()
            val (_, exchange) = open(direction, journal = journal, clock = { now })
            val rows = JSONArray(requireNotNull(journal.readState("futures_campaign_intents_v2")))
            rows.getJSONObject(0).put("previous_protection_client_id", "W2T_LEGACY_UNKNOWN")
                .put("previous_protective_stop", if (direction.name == "LONG") "96" else "104")
            journal.writeState("futures_campaign_intents_v2", rows.toString())
            val restarted = NativeFuturesCampaignCoordinator(journal, clock = { now }) { exchange.adapter() }
            val posts = exchange.posts("/fapi/v1/algoOrder")
            assertFalse(restarted.reconcile().getBoolean("ok"))
            assertTrue(restarted.intentsSnapshot().getJSONObject(0).has("previous_protection_client_id"))
            now += 59_999L
            assertFalse(restarted.reconcile().getBoolean("ok"))
            assertEquals(0, exchange.requests.count { it.method == "DELETE" })
            now += 1L
            val recovered = restarted.reconcile()
            assertTrue(recovered.toString(), recovered.getBoolean("ok"))
            assertFalse(restarted.intentsSnapshot().getJSONObject(0).has("previous_protection_client_id"))
            assertEquals(1, exchange.requests.count { it.method == "DELETE" && Exchange.params(it)["clientAlgoId"] == "W2T_LEGACY_UNKNOWN" })
            assertEquals(posts, exchange.posts("/fapi/v1/algoOrder"))
            assertEquals(0, exchange.posts("/fapi/v1/order"))
        }
    }


    @Test fun nativeBridgeCannotBeConfirmedWithChangedQuantitySideTriggerOrWorkingType() {
        for (direction in NativeFuturesCampaignCoordinator.Direction.entries) for (field in listOf("quantity", "side", "triggerPrice", "workingType", "algoStatus")) {
            val (coordinator, exchange) = open(direction)
            val old = exchange.algos.values.single { it.optString("closePosition") == "true" }
            exchange.afterAlgoMutation = { request, row ->
                if (request.method == "POST" && row.optString("reduceOnly") == "true") row.put(field, when (field) {
                    "quantity" -> "0.1"
                    "side" -> if (direction.name == "LONG") "BUY" else "SELL"
                    "triggerPrice" -> if (direction.name == "LONG") "95.9" else "104.1"
                    "workingType" -> "CONTRACT_PRICE"
                    else -> "TRIGGERING"
                })
            }
            val result = coordinator.trailProtectiveStop("BTCUSDT", direction,
                if (direction.name == "LONG") "96" else "104", "W2T_BAD_BRIDGE")
            assertFalse("$direction/$field: $result", result.getBoolean("ok"))
            assertEquals("NEW", old.getString("algoStatus"))
            assertEquals(0, exchange.requests.count { it.method == "DELETE" })
        }
    }

    @Test fun nativeSwapRejectsAnUnresolvedDurableAdditionEvenWhenNoOpenRowIsVisible() {
        for (direction in NativeFuturesCampaignCoordinator.Direction.entries) {
            val journal = Journal()
            val (coordinator, exchange) = open(direction, journal = journal)
            val rows = JSONArray(requireNotNull(journal.readState("futures_campaign_intents_v2")))
            rows.put(JSONObject().put("intent_role", "ADD_ON").put("symbol", "BTCUSDT")
                .put("entry_client_id", rows.getJSONObject(0).getString("client_id"))
                .put("client_id", "W2A_UNCERTAIN").put("exchange_status", "SUBMISSION_UNKNOWN")
                .put("order_status", "SUBMISSION_UNKNOWN"))
            journal.writeState("futures_campaign_intents_v2", rows.toString())
            val before = exchange.posts("/fapi/v1/algoOrder")
            assertFalse(coordinator.trailProtectiveStop("BTCUSDT", direction,
                if (direction.name == "LONG") "96" else "104", "W2T_BLOCK_PENDING_ADD").getBoolean("ok"))
            assertEquals(before, exchange.posts("/fapi/v1/algoOrder"))
            assertFalse(coordinator.intentsSnapshot().getJSONObject(0).has("native_stop_replacement"))
        }
    }

    @Test fun finalNativeCloseAllStillCoversANewlyFilledTc2PyramidAddition() {
        for (direction in NativeFuturesCampaignCoordinator.Direction.entries) {
            val exchange = Exchange(direction)
            var now = System.currentTimeMillis()
            val coordinator = NativeFuturesCampaignCoordinator(Journal(), clock = { now }) { exchange.adapter() }
            assertTrue(coordinator.reconcile().getBoolean("ok"))
            val initial = plan(direction).copy(strategyProfile = williamsTc2Profile,
                signalType = "FRACTAL", signalBarTimeMs = now - 7_200_000L)
            assertTrue(coordinator.submitPendingEntry(initial).getBoolean("accepted"))
            exchange.fill(); assertTrue(coordinator.reconcile().getBoolean("ok"))
            val next = if (direction.name == "LONG") "96" else "104"
            exchange.rejectSecondCloseAll = true
            assertTrue(coordinator.trailProtectiveStop("BTCUSDT", direction, next, "W2T_BEFORE_ADD").getBoolean("ok"))
            assertTrue(coordinator.reconcile().getBoolean("ok"))
            now += 3_600_000L
            val addition = initial.copy(quantity = "0.1", protectiveStop = next,
                entryPrice = (exchange.mark + if (direction.name == "LONG") 1 else -1).toString(),
                clientId = "W2A_AFTER_SWAP", riskPct = .001, entryClientId = initial.clientId,
                signalType = "SUPER_AO", executionSemantics = "STOP_ENTRY",
                referenceClose = exchange.mark, signalBarTimeMs = now - 3_601_000L)
            val accepted = coordinator.submitPendingEntry(addition)
            assertTrue(accepted.toString(), accepted.getBoolean("accepted"))
            exchange.fillAddition(addition.clientId)
            val reconciled = coordinator.reconcile()
            assertTrue(reconciled.toString(), reconciled.getBoolean("ok"))
            val stop = exchange.algos.values.single { it.optString("algoStatus") == "NEW" }
            assertTrue(stop.optBoolean("closePosition", false))
            assertTrue(isFullPositionFuturesStop(stop, "BTCUSDT", direction.name, "1.1".toBigDecimal(), exchange.mark))
            assertEquals("1.1", coordinator.intentsSnapshot().getJSONObject(0).getString("confirmed_position_qty"))
        }
    }

    @Test fun aTriggeredTemporaryStopClosesThroughExchangeAndLeavesNoArmedOrphan() {
        for (direction in NativeFuturesCampaignCoordinator.Direction.entries) {
            var now = System.currentTimeMillis()
            val journal = SettlementTestStore()
            val (coordinator, exchange) = open(direction, journal = journal, clock = { now }, settlementQualified=true)
            exchange.afterAlgoMutation = { request, row ->
                if (request.method == "POST" && row.optString("reduceOnly") == "true") throw SimulatedProcessDeath()
            }
            assertThrows(SimulatedProcessDeath::class.java) {
                coordinator.trailProtectiveStop("BTCUSDT", direction,
                    if (direction.name == "LONG") "96" else "104", "W2T_STOP_TRIGGERED")
            }
            exchange.afterAlgoMutation = null
            exchange.triggerTemporaryStop()
            val before = exchange.posts("/fapi/v1/algoOrder")
            // Flat and a terminal child alone do not release risk. Only the
            // signed trade page generated at execution can complete the ledger.
            exchange.tradePageTransform={ params,page -> if(params["orderId"]=="701") JSONArray() else page }
            var restarted = NativeFuturesCampaignCoordinator(journal, clock = { now }) { exchange.adapter() }
            restarted.reconcile(); now += 61_000L
            val blocked=restarted.reconcile()
            assertFalse(blocked.toString(),blocked.getBoolean("ok"))
            assertFalse(restarted.intentsSnapshot().getJSONObject(0).has(FuturesCampaignSettlement.KEY))
            assertFalse(restarted.status().getBoolean("ready_for_new_entry"))
            assertEquals(0,journal.successfulReleaseWrites)
            assertEquals(before,exchange.posts("/fapi/v1/algoOrder"))
            assertEquals(0,exchange.posts("/fapi/v1/order"))
            exchange.tradePageTransform=null
            restarted=NativeFuturesCampaignCoordinator(journal, clock = { now }) { exchange.adapter() }
            restarted.reconcile(); now+=61_000L
            val closed = restarted.reconcile()
            assertTrue(closed.toString(), closed.getBoolean("ok"))
            val rows=restarted.intentsSnapshot();val owner=rows.getJSONObject(0)
            assertEquals("CLOSED_OR_STOPPED", owner.getString("campaign_status"))
            assertFalse(owner.has("native_stop_replacement"))
            assertTrue(exchange.algos.values.none { it.optString("algoStatus") == "NEW" })
            assertEquals(before, exchange.posts("/fapi/v1/algoOrder"))
            assertEquals(0, exchange.posts("/fapi/v1/order"))
            assertEquals(1, futuresVisibleTradeHistory(JSONArray(), JSONArray(), rows).length())
            assertEquals(2,rows.length())
            val exit=rows.getJSONObject(1)
            assertEquals("701",exit.getString("exchange_order_id"))
            assertEquals("SIGNED_PROTECTIVE_CHILD",exit.getString("exit_authority"))
            assertEquals(1,journal.successfulReleaseWrites)
            assertTrue(owner.has(FuturesCampaignSettlement.KEY))
            val durable=FuturesReservationJournal.capture(journal,SettlementFixture.key,requireNotNull(journal.readState(SettlementFixture.key)),exchange.adapter().entryFinancialAccountFingerprint())
            assertEquals(SettlementRiskState.RELEASED,settlementRiskDecision(durable.getJSONObject(0),durable).state)
            restarted.reconcile()
            assertEquals(1,journal.successfulReleaseWrites)
            assertEquals(2,restarted.intentsSnapshot().length())
        }
    }

    @Test fun orphanStopCleanupOnFlatCancelsOnlyExactVerifiedProtectiveIdentity() {
        for (direction in NativeFuturesCampaignCoordinator.Direction.entries) {
            val (coordinator, exchange) = open(direction)
            val original = exchange.algos.values.single { it.optString("closePosition") == "true" }
            exchange.quantity = 0.0
            val result = coordinator.reconcile()
            // Flat/STOP cleanup without a signed exit is not settlement.
            assertFalse(result.toString(),result.getBoolean("ok"))
            assertTrue(result.toString(),result.optString("actual_risk_audit_blocker").contains("SETTLEMENT_LEGACY_RECEIPT_MISSING"))
            assertFalse(coordinator.status().getBoolean("ready_for_new_entry"))
            val view=coordinator.intentsSnapshot()
            assertTrue(isEntryCampaignReserved(view.getJSONObject(0),view))
            assertEquals("CANCELED", original.getString("algoStatus"))
            assertEquals(1, exchange.requests.count {
                it.method == "DELETE" && it.url.encodedPath == "/fapi/v1/algoOrder"
            })
        }
    }

    @Test fun orphanStopCleanupNeverCancelsAnUnexpectedSideOrTriggerOnAFlatSymbol() {
        for (direction in NativeFuturesCampaignCoordinator.Direction.entries) {
            val (coordinator, exchange) = open(direction)
            val original = exchange.algos.values.single { it.optString("closePosition") == "true" }
            original.put("side", if (direction.name == "LONG") "BUY" else "SELL")
            exchange.quantity = 0.0
            coordinator.reconcile()
            assertEquals("NEW", original.getString("algoStatus"))
            assertEquals(0, exchange.requests.count { it.method == "DELETE" &&
                it.url.encodedPath == "/fapi/v1/algoOrder" })
        }
    }

    @Test fun orphanStopCleanupCannotCancelAfterPositionReopensBetweenSignedReads() {
        for (direction in NativeFuturesCampaignCoordinator.Direction.entries) {
            val (coordinator, exchange) = open(direction)
            val original = exchange.algos.values.single { it.optString("closePosition") == "true" }
            exchange.quantity = 0.0
            var flatSnapshotWasRead = false
            var positionReopened = false
            exchange.beforeRequest = { request, _ ->
                when (request.url.encodedPath) {
                    "/fapi/v3/positionRisk" -> if (!positionReopened) flatSnapshotWasRead = true
                    "/fapi/v1/openAlgoOrders" -> if (flatSnapshotWasRead && !positionReopened) {
                        exchange.quantity = if (direction.name == "LONG") 1.0 else -1.0
                        positionReopened = true
                    }
                }
            }
            coordinator.reconcile()
            assertTrue("Expected a race after the first signed flat snapshot", positionReopened)
            assertEquals("NEW", original.getString("algoStatus"))
            assertEquals(0, exchange.requests.count {
                it.method == "DELETE" && it.url.encodedPath == "/fapi/v1/algoOrder"
            })
        }
    }

    @Test fun legacyNativeUnknownQueryTimeoutCannotBecomeProofOfOrderAbsence() {
        var now = System.currentTimeMillis()
        val journal = Journal()
        val (_, exchange) = open(NativeFuturesCampaignCoordinator.Direction.SHORT, journal = journal, clock = { now })
        val rows = JSONArray(requireNotNull(journal.readState("futures_campaign_intents_v2")))
        rows.getJSONObject(0).put("previous_protection_client_id", "W2T_TIMEOUT_UNKNOWN")
            .put("previous_protective_stop", "104")
        journal.writeState("futures_campaign_intents_v2", rows.toString())
        val restarted = NativeFuturesCampaignCoordinator(journal, clock = { now }) { exchange.adapter() }
        assertFalse(restarted.reconcile().getBoolean("ok"))
        now += 61_000L; exchange.failPendingQueries = true
        assertFalse(restarted.reconcile().getBoolean("ok"))
        assertTrue(restarted.intentsSnapshot().getJSONObject(0).has("previous_protection_client_id"))
        assertEquals(0, exchange.requests.count { it.method == "DELETE" })
        exchange.failPendingQueries = false
        assertTrue(restarted.reconcile().getBoolean("ok"))
    }


    @Test fun aDelayedAcceptedTighterLegacyStopIsPromotedBeforeOnlyTheWiderStopIsCancelled() {
        for (direction in NativeFuturesCampaignCoordinator.Direction.entries) {
            val journal = Journal()
            val (_, exchange) = open(direction, journal = journal)
            val old = exchange.algos.values.single { it.optString("closePosition") == "true" }
            val next = if (direction.name == "LONG") "96" else "104"
            val accepted = JSONObject(old.toString()).put("algoId", "901").put("clientAlgoId", "W2T_DELAYED_ACCEPTED")
                .put("triggerPrice", next)
            exchange.algos["901"] = accepted
            val rows = JSONArray(requireNotNull(journal.readState("futures_campaign_intents_v2")))
            rows.getJSONObject(0).put("previous_protection_client_id", "W2T_DELAYED_ACCEPTED")
                .put("previous_protective_stop", next).put("trail_attempt_reason", "TC2_LAST_5_CLOSED_BARS")
            journal.writeState("futures_campaign_intents_v2", rows.toString())
            val posts = exchange.posts("/fapi/v1/algoOrder")
            exchange.afterAlgoMutation = { _, _ ->
                assertEquals("Never remove the tighter accepted stop", "NEW", accepted.getString("algoStatus"))
                val persisted = JSONArray(requireNotNull(journal.readState("futures_campaign_intents_v2"))).getJSONObject(0)
                assertEquals("W2T_DELAYED_ACCEPTED", persisted.getString("protection_client_id"))
            }
            val restarted = NativeFuturesCampaignCoordinator(journal) { exchange.adapter() }
            val recovered = restarted.reconcile()
            assertTrue(recovered.toString(), recovered.getBoolean("ok"))
            assertEquals("CANCELED", old.getString("algoStatus"))
            assertEquals("NEW", accepted.getString("algoStatus"))
            val owner = restarted.intentsSnapshot().getJSONObject(0)
            assertEquals("W2T_DELAYED_ACCEPTED", owner.getString("protection_client_id"))
            assertEquals(next, owner.getString("protective_stop"))
            assertEquals(next, owner.getJSONObject("last_confirmed_trail").getString("new_stop"))
            assertFalse(owner.has("previous_protection_client_id"))
            val proof = recovered.getJSONArray("exchange_protection_observations").getJSONObject(0)
            assertEquals(next, proof.getString("stop"))
            assertEquals("OWNED_STOP_SEEN", proof.getString("stop_proof"))
            assertEquals(posts, exchange.posts("/fapi/v1/algoOrder"))
            assertEquals(0, exchange.posts("/fapi/v1/order"))
        }
    }


    @Test fun diagnostics19RecoveredStopIsPublishedInTheSameSignedAudit() {
        for (direction in NativeFuturesCampaignCoordinator.Direction.entries) {
            val journal=Journal()
            val (coordinator,exchange)=open(direction,journal=journal)
            // open() performs the first fill reconciliation and STOP POST.
            // Its proof must already reflect that newly confirmed STOP.
            val proof=coordinator.status().getJSONArray("exchange_protection_observations").getJSONObject(0)
            val owner=coordinator.intentsSnapshot().getJSONObject(0)
            assertEquals("OWNED_STOP_SEEN",proof.getString("stop_proof"))
            assertEquals(owner.getString("protection_client_id"),proof.getString("protection_client_id"))
            assertEquals(owner.getString("protective_stop"),proof.getString("stop"))
            assertTrue(proof.getBoolean("automatic_trailing_authorized"))
            val posts=exchange.posts("/fapi/v1/algoOrder")
            assertTrue(coordinator.reconcile().getBoolean("ok"))
            assertEquals(posts,exchange.posts("/fapi/v1/algoOrder"))
        }
    }

    @Test fun diagnostics19UnrelatedReversedCampaignCannotContaminateOwnedPositionRiskOrProof() {
        val journal=Journal()
        val (coordinator,exchange)=open(NativeFuturesCampaignCoordinator.Direction.LONG,journal=journal)
        val rows=coordinator.intentsSnapshot()
        val foreign=JSONObject(rows.getJSONObject(0).toString())
            .put("symbol","ETHUSDT").put("client_id","W2E_ETH_OLD_LONG")
        rows.put(foreign)
        journal.writeState("futures_campaign_intents_v2",rows.toString())
        exchange.positionSnapshotTransform={ positions -> positions.put(JSONObject()
            .put("symbol","ETHUSDT").put("positionSide","BOTH").put("positionAmt","-1")
            .put("entryPrice","99").put("markPrice","100").put("liquidationPrice","200")) }
        val before=exchange.posts("/fapi/v1/algoOrder")
        val result=coordinator.reconcile()
        assertFalse(result.getBoolean("ok"))
        assertEquals("POSITION_UNPROTECTED",result.getString("state"))
        val owned=coordinator.intentsSnapshot().getJSONObject(0)
        assertEquals("PASS",owned.getString("actual_risk_audit_status"))
        assertFalse(owned.has("actual_risk_audit_blocker"))
        val proofs=result.getJSONArray("exchange_protection_observations")
        assertEquals(2,proofs.length())
        assertEquals("OWNED_STOP_SEEN",proofs.getJSONObject(0).getString("stop_proof"))
        assertEquals("REVERSED_CAMPAIGN_QUARANTINE",proofs.getJSONObject(1).getString("management_mode"))
        assertEquals(before,exchange.posts("/fapi/v1/algoOrder"))
        assertEquals(0,exchange.posts("/fapi/v1/order"))
        val scope=result.getJSONArray("verified_external_stop_management_symbols")
        assertEquals(1,scope.length())
        assertEquals("BTCUSDT",scope.getString(0))
        val trail=coordinator.trailProtectiveStop("BTCUSDT",NativeFuturesCampaignCoordinator.Direction.LONG,
            "96","W2T_ISOLATED_BTC","TC2_LAST_5_CLOSED_BARS")
        assertTrue(trail.toString(),trail.getBoolean("ok"))
        assertEquals("POSITION_UNPROTECTED",coordinator.state.name)
        assertFalse(coordinator.status().getBoolean("ready_for_new_entry"))
        assertEquals(0,exchange.posts("/fapi/v1/order"))
    }

    @Test fun diagnostics19DuplicateSignedPositionRowsNeverOverwriteRealExposure() {
        val (coordinator,exchange)=open(NativeFuturesCampaignCoordinator.Direction.LONG)
        exchange.positionSnapshotTransform={ rows -> rows.put(JSONObject(rows.getJSONObject(0).toString())
            .put("positionAmt","0")) }
        val before=exchange.posts("/fapi/v1/algoOrder")
        val result=coordinator.reconcile()
        assertFalse(result.getBoolean("ok"))
        assertTrue(result.toString(),result.getString("blocker").contains("duplicate",ignoreCase=true))
        assertFalse(coordinator.status().getBoolean("ready_for_new_entry"))
        assertEquals(before,exchange.posts("/fapi/v1/algoOrder"))
        assertEquals(0,exchange.posts("/fapi/v1/order"))
    }

    @Test fun diagnostics18ReversedLivePositionNeverBelongsToOldCampaignAndDoesNotMutateOrders() {
        for (direction in NativeFuturesCampaignCoordinator.Direction.entries) {
            val (coordinator,exchange) = open(direction)
            val oldJournal=coordinator.intentsSnapshot().toString()
            val postsBefore=exchange.posts("/fapi/v1/algoOrder")
            val otherBefore=exchange.posts("/fapi/v1/order")
            val existingProtection=exchange.algos.values.single {
                it.optString("closePosition")=="true"
            }
            val oldSide=existingProtection.getString("side")
            exchange.quantity = -exchange.quantity
            exchange.mark = if (exchange.quantity>0.0) 102.0 else 98.0
            val first=coordinator.reconcile()
            assertFalse(first.toString(),first.getBoolean("ok"))
            assertEquals("POSITION_UNPROTECTED",first.getString("state"))
            assertEquals(1,first.getInt("positions_checked"))
            assertEquals(1,first.getJSONArray("exchange_protection_observations").length())
            val proof=first.getJSONArray("exchange_protection_observations").getJSONObject(0)
            assertEquals("STOP_UNCONFIRMED",proof.getString("stop_proof"))
            assertEquals("REVERSED_CAMPAIGN_QUARANTINE",proof.getString("management_mode"))
            assertFalse(proof.getBoolean("strategy_ownership_verified"))
            assertFalse(proof.getBoolean("automatic_trailing_authorized"))
            assertEquals(oldSide,existingProtection.getString("side"))
            assertEquals(oldJournal,coordinator.intentsSnapshot().toString())
            assertEquals(postsBefore,exchange.posts("/fapi/v1/algoOrder"))
            assertEquals(otherBefore,exchange.posts("/fapi/v1/order"))
            assertFalse(coordinator.status().getBoolean("ready_for_new_entry"))
            val again=coordinator.reconcile()
            assertFalse(again.getBoolean("ok"))
            assertEquals(0,again.getJSONArray("required_safety_exits").length())
            assertEquals(postsBefore,exchange.posts("/fapi/v1/algoOrder"))
            assertEquals(otherBefore,exchange.posts("/fapi/v1/order"))
        }
    }

    @Test fun diagnostics18GenuineExchangeStopForReversedPositionIsVisibleButNeverOwned() {
        val (coordinator,exchange)=open(NativeFuturesCampaignCoordinator.Direction.LONG)
        val old=coordinator.intentsSnapshot().toString()
        exchange.quantity=-exchange.quantity
        exchange.mark=98.0
        exchange.adapter().placeProtectiveStop("BTCUSDT","SHORT","105","MANUAL_SHORT_STOP")
        val before=exchange.posts("/fapi/v1/algoOrder")
        val result=coordinator.reconcile()
        assertFalse(result.toString(),result.getBoolean("ok"))
        assertEquals("RECONCILE_REQUIRED",result.getString("state"))
        val p=result.getJSONArray("exchange_protection_observations").getJSONObject(0)
        assertEquals("SHORT",p.getString("direction"))
        assertEquals("EXTERNAL_PROTECTED",p.getString("stop_proof"))
        assertEquals("MANUAL_SHORT_STOP",p.getString("protection_client_id"))
        assertEquals("REVERSED_CAMPAIGN_QUARANTINE",p.getString("management_mode"))
        assertFalse(p.getBoolean("automatic_trailing_authorized"))
        assertEquals(before,exchange.posts("/fapi/v1/algoOrder"))
        assertEquals(old,coordinator.intentsSnapshot().toString())
        assertFalse(coordinator.status().getBoolean("ready_for_new_entry"))
    }
    @Test fun diag8ReversedPositionWithoutAnyOpenAlgoGetsOnlyAnUnownedEmergencyH1Stop() {
        for (oldDirection in NativeFuturesCampaignCoordinator.Direction.entries) {
            val journal = Journal()
            val (_, exchange) = open(oldDirection, journal = journal)
            val oldOwner = JSONObject(JSONArray(journal.readState("futures_campaign_intents_v2")).getJSONObject(0).toString())
            exchange.quantity = -exchange.quantity
            exchange.mark = if (exchange.quantity > 0.0) 102.0 else 98.0
            // This is the exact DIAG8 class of incident: a signed LONG/SHORT
            // that conflicts with the durable old campaign, and ZERO open algos.
            exchange.algos.clear()
            val beforeStopPosts = exchange.posts("/fapi/v1/algoOrder")
            val recovered = NativeFuturesCampaignCoordinator(journal) { exchange.adapter() }
            var recoveryCalls = 0
            recovered.setStructuralStopRecoveryProvider { symbol, direction, _, qty, entry ->
                assertEquals("BTCUSDT", symbol)
                assertEquals(if (exchange.quantity > 0.0) "LONG" else "SHORT", direction)
                assertEquals(kotlin.math.abs(exchange.quantity), qty, 0.0)
                assertEquals(exchange.entry, entry, 0.0)
                recoveryCalls++
                RecoveredStructuralStop(if (direction == "LONG") "95" else "105", .002)
            }
            val first = recovered.reconcile()
            assertFalse(first.toString(), first.getBoolean("ok"))
            assertFalse(recovered.status().getBoolean("ready_for_new_entry"))
            assertEquals(1, recoveryCalls)
            assertEquals(beforeStopPosts + 1, exchange.posts("/fapi/v1/algoOrder"))
            assertEquals(0, exchange.posts("/fapi/v1/order"))
            val saved = recovered.intentsSnapshot()
            assertEquals(2, saved.length())
            assertEquals(oldOwner.toString(), saved.getJSONObject(0).toString())
            val emergency = saved.getJSONObject(1)
            assertEquals("RECOVERED_EXCHANGE_POSITION", emergency.getString("kind"))
            assertEquals("OPPOSITE_SIDE_POSITION_QUARANTINE", emergency.getString("recovery_origin"))
            assertEquals(oldOwner.getString("client_id"), emergency.getString("quarantined_old_campaign_id"))
            assertFalse(emergency.getBoolean("strategy_ownership_verified"))
            assertEquals("PROTECTED", emergency.getString("protection_status"))
            assertEquals("EXTERNAL_PROTECTED",
                first.getJSONArray("exchange_protection_observations").getJSONObject(0).getString("stop_proof"))
            // After Android reboot the same signed stop is rebound by exact ID.
            // Never resubmit on a new client id and never adopt strategy ownership.
            val restart = NativeFuturesCampaignCoordinator(journal) { exchange.adapter() }
            val second = restart.reconcile()
            assertFalse(second.toString(), second.getBoolean("ok"))
            assertEquals(beforeStopPosts + 1, exchange.posts("/fapi/v1/algoOrder"))
            assertEquals(0, exchange.posts("/fapi/v1/order"))
            assertEquals(2, restart.intentsSnapshot().length())
            assertEquals(oldOwner.toString(), restart.intentsSnapshot().getJSONObject(0).toString())
            assertFalse(restart.intentsSnapshot().getJSONObject(1).getBoolean("strategy_ownership_verified"))
            assertFalse(restart.status().getBoolean("ready_for_new_entry"))
        }
    }

    @Test fun diag8ReversedPositionWithoutH1OrStableSignedIdentityNeverPostsAnOrder() {
        for (failure in listOf("NO_H1", "POSITION_CHANGED_DURING_SIGNED_GET", "POSITION_CHANGED_AT_STOP_PREFLIGHT")) {
            val journal = Journal()
            val (_, exchange) = open(NativeFuturesCampaignCoordinator.Direction.SHORT, journal = journal)
            exchange.quantity = -exchange.quantity
            exchange.mark = 102.0
            exchange.algos.clear()
            val beforePosts = exchange.posts("/fapi/v1/algoOrder")
            val coordinator = NativeFuturesCampaignCoordinator(journal) { exchange.adapter() }
            if (failure != "NO_H1") {
                coordinator.setStructuralStopRecoveryProvider { _, _, _, _, _ ->
                    RecoveredStructuralStop("95", .002)
                }
                var positionReads = 0
                val driftOnRead = if (failure == "POSITION_CHANGED_DURING_SIGNED_GET") 2 else 3
                exchange.beforeRequest = { request, _ ->
                    if (request.method == "GET" && request.url.encodedPath == "/fapi/v3/positionRisk" &&
                        ++positionReads == driftOnRead) exchange.quantity *= 2.0
                }
            }
            val result = coordinator.reconcile()
            assertFalse("$failure: $result", result.getBoolean("ok"))
            assertFalse(coordinator.status().getBoolean("ready_for_new_entry"))
            assertEquals("$failure accidentally posted a STOP", beforePosts, exchange.posts("/fapi/v1/algoOrder"))
            assertEquals(0, exchange.posts("/fapi/v1/order"))
        }
    }

    @Test fun diag9ReversedLiveExposureWithCertifiedCloseOnlyTakeProfitGetsEmergencyStopOnce() {
        for (oldDirection in NativeFuturesCampaignCoordinator.Direction.entries) {
            val journal = Journal()
            val (_, exchange) = open(oldDirection, journal = journal)
            val oldCampaign = JSONArray(journal.readState("futures_campaign_intents_v2"))
                .getJSONObject(0).toString()
            exchange.quantity = -exchange.quantity
            exchange.mark = if (exchange.quantity > 0.0) 102.0 else 98.0
            exchange.algos.clear()
            val liveDirection = if (exchange.quantity > 0.0) "LONG" else "SHORT"
            val tp = JSONObject().put("symbol", "BTCUSDT").put("algoId", "901")
                .put("clientAlgoId", "aos_external_close_only_tp")
                .put("algoType", "CONDITIONAL").put("orderType", "TAKE_PROFIT_MARKET")
                .put("side", if (liveDirection == "LONG") "SELL" else "BUY")
                .put("positionSide", "BOTH").put("workingType", "MARK_PRICE")
                .put("closePosition", true).put("reduceOnly", false)
                .put("quantity", "0").put("algoStatus", "NEW")
                .put("triggerPrice", if (liveDirection == "LONG") "110" else "90")
            exchange.algos["901"] = tp
            val before = exchange.posts("/fapi/v1/algoOrder")
            val coordinator = NativeFuturesCampaignCoordinator(journal) { exchange.adapter() }
            coordinator.setStructuralStopRecoveryProvider { _, _, _, _, _ ->
                RecoveredStructuralStop(if (liveDirection == "LONG") "95" else "105", .002)
            }
            val result = coordinator.reconcile()
            assertFalse(result.toString(), result.getBoolean("ok"))
            assertEquals(before + 1, exchange.posts("/fapi/v1/algoOrder"))
            assertEquals(0, exchange.posts("/fapi/v1/order"))
            assertEquals("NEW", tp.getString("algoStatus"))
            assertEquals(oldCampaign, coordinator.intentsSnapshot().getJSONObject(0).toString())
            assertEquals("PROTECTED", coordinator.intentsSnapshot().getJSONObject(1)
                .getString("protection_status"))
            assertFalse(coordinator.intentsSnapshot().getJSONObject(1)
                .getBoolean("strategy_ownership_verified"))
            assertEquals("TAKE_PROFIT_MARKET", result.getJSONArray("external_open_orders")
                .getJSONObject(0).getString("order_type"))
            val restarted = NativeFuturesCampaignCoordinator(journal) { exchange.adapter() }
            assertFalse(restarted.reconcile().getBoolean("ok"))
            assertEquals(before + 1, exchange.posts("/fapi/v1/algoOrder"))
            assertFalse(restarted.status().getBoolean("ready_for_new_entry"))
        }
    }

    @Test fun diag9UnverifiedForeignAlgoOrChangedTakeProfitMustNeverAuthorizeStopPost() {
        for (mode in listOf("FOREIGN_ENTRY", "CLOSE_ONLY_WRONG_SIDE", "CLOSE_ONLY_MISSING_MODE",
            "CLOSE_ONLY_UNSAFE_TRIGGER", "CLOSE_ONLY_CHANGED_BEFORE_POST")) {
            val journal = Journal()
            val (_, exchange) = open(NativeFuturesCampaignCoordinator.Direction.SHORT, journal = journal)
            exchange.quantity = -exchange.quantity
            exchange.mark = 102.0
            exchange.algos.clear()
            val foreign = JSONObject().put("symbol", "BTCUSDT").put("algoId", "901")
                .put("clientAlgoId", "aos_external_conditional")
                .put("algoType", "CONDITIONAL").put("orderType", "TAKE_PROFIT_MARKET")
                .put("side", "SELL").put("positionSide", "BOTH")
                .put("workingType", "MARK_PRICE").put("closePosition", true)
                .put("reduceOnly", false).put("quantity", "0")
                .put("algoStatus", "NEW").put("triggerPrice", "110")
            when (mode) {
                "FOREIGN_ENTRY" -> foreign.put("orderType", "STOP_MARKET")
                    .put("closePosition", false).put("quantity", "1")
                "CLOSE_ONLY_WRONG_SIDE" -> foreign.put("side", "BUY")
                "CLOSE_ONLY_MISSING_MODE" -> foreign.remove("workingType")
                "CLOSE_ONLY_UNSAFE_TRIGGER" -> foreign.put("triggerPrice", "99")
            }
            exchange.algos["901"] = foreign
            if (mode == "CLOSE_ONLY_CHANGED_BEFORE_POST") {
                var symbolAlgoReads = 0
                exchange.beforeRequest = { request, params ->
                    if (request.method == "GET" && request.url.encodedPath == "/fapi/v1/openAlgoOrders" &&
                        params["symbol"] == "BTCUSDT" && ++symbolAlgoReads == 2) {
                        foreign.put("triggerPrice", "112")
                    }
                }
            }
            val before = exchange.posts("/fapi/v1/algoOrder")
            val coordinator = NativeFuturesCampaignCoordinator(journal) { exchange.adapter() }
            coordinator.setStructuralStopRecoveryProvider { _, _, _, _, _ ->
                RecoveredStructuralStop("95", .002)
            }
            val result = coordinator.reconcile()
            assertFalse("$mode: $result", result.getBoolean("ok"))
            assertEquals("$mode created a STOP", before, exchange.posts("/fapi/v1/algoOrder"))
            assertEquals(0, exchange.posts("/fapi/v1/order"))
            assertFalse(coordinator.status().getBoolean("ready_for_new_entry"))
        }
    }

    @Test fun diag9EmergencyStopPostNeedsFreshExposureAndForeignBookProofBeforeProtected() {
        for (mode in listOf("FLAT_AFTER_POST", "REVERSED_AFTER_POST",
            "NEW_FOREIGN_ALGO_AFTER_POST")) {
            val journal = Journal()
            val (_, exchange) = open(NativeFuturesCampaignCoordinator.Direction.SHORT, journal = journal)
            exchange.quantity = -exchange.quantity
            exchange.mark = 102.0
            exchange.algos.clear()
            val beforeStopPosts = exchange.posts("/fapi/v1/algoOrder")
            exchange.afterAlgoMutation = { request, row ->
                if (request.method == "POST" && row.optString("orderType") == "STOP_MARKET" &&
                    row.optString("closePosition") == "true") {
                    when (mode) {
                        "FLAT_AFTER_POST" -> exchange.quantity = 0.0
                        "REVERSED_AFTER_POST" -> exchange.quantity = -exchange.quantity
                        "NEW_FOREIGN_ALGO_AFTER_POST" ->
                            exchange.algos["905"] = JSONObject().put("symbol", "BTCUSDT")
                                .put("algoId", "905").put("clientAlgoId", "aos_raced_entry")
                                .put("algoType", "CONDITIONAL")
                                .put("orderType", "STOP_MARKET").put("side", "BUY")
                                .put("positionSide", "BOTH").put("workingType", "CONTRACT_PRICE")
                                .put("closePosition", false).put("reduceOnly", false)
                                .put("quantity", "1").put("triggerPrice", "105")
                                .put("algoStatus", "NEW")
                    }
                }
            }
            val coordinator = NativeFuturesCampaignCoordinator(journal) { exchange.adapter() }
            coordinator.setStructuralStopRecoveryProvider { _, _, _, _, _ ->
                RecoveredStructuralStop("95", .002)
            }
            val result = coordinator.reconcile()
            assertFalse("$mode: $result", result.getBoolean("ok"))
            assertEquals(beforeStopPosts + 1, exchange.posts("/fapi/v1/algoOrder"))
            assertEquals(0, exchange.posts("/fapi/v1/order"))
            val emergency = coordinator.intentsSnapshot().getJSONObject(1)
            assertEquals("SUBMISSION_UNKNOWN", emergency.getString("protection_status"))
            assertNotEquals("OPEN_PROTECTED", emergency.getString("campaign_status"))
            assertFalse(coordinator.status().getBoolean("ready_for_new_entry"))
        }
    }

    @Test fun diag10ForeignContractPriceStopProtectsExposureButCannotGrantOwnershipOrNewEntries() {
        for(oldDirection in NativeFuturesCampaignCoordinator.Direction.entries) {
            val journal=Journal()
            val (_,exchange)=open(oldDirection,journal=journal)
            val old=journal.readState("futures_campaign_intents_v2")
            exchange.quantity = -exchange.quantity
            exchange.mark=if(exchange.quantity>0.0) 102.0 else 98.0
            exchange.contract=exchange.mark
            exchange.algos.clear()
            val liveDirection=if(exchange.quantity>0.0) "LONG" else "SHORT"
            val foreign=JSONObject().put("symbol","BTCUSDT")
                .put("algoId","901").put("clientAlgoId","aos_diag10_foreign_sl")
                .put("algoType","CONDITIONAL").put("orderType","STOP_MARKET")
                .put("algoStatus","NEW").put("side",if(liveDirection=="LONG") "SELL" else "BUY")
                .put("positionSide","BOTH").put("workingType","CONTRACT_PRICE")
                .put("triggerPrice",if(liveDirection=="LONG") "95" else "105")
                .put("closePosition",false).put("reduceOnly",true)
                .put("quantity",kotlin.math.abs(exchange.quantity).toString())
                .put("priceProtect",false)
            exchange.algos["901"]=foreign
            val posts=exchange.posts("/fapi/v1/algoOrder")
            val coordinator=NativeFuturesCampaignCoordinator(journal) { exchange.adapter() }
            coordinator.setStructuralStopRecoveryProvider { _,_,_,_,_ ->
                error("No duplicate H1 STOP permitted when a complete external STOP exists")
            }
            val result=coordinator.reconcile()
            assertFalse(result.toString(),result.getBoolean("ok"))
            assertEquals("RECONCILE_REQUIRED",result.getString("state"))
            val p=result.getJSONArray("exchange_protection_observations").getJSONObject(0)
            assertEquals("EXTERNAL_PROTECTED",p.getString("stop_proof"))
            assertEquals(foreign.getString("triggerPrice"),p.getString("stop"))
            assertEquals("CONTRACT_PRICE_REDUCE_ONLY_EXACT_QTY",p.getString("protection_contract"))
            assertFalse(p.getBoolean("strategy_ownership_verified"))
            assertFalse(p.getBoolean("automatic_trailing_authorized"))
            assertEquals(posts,exchange.posts("/fapi/v1/algoOrder"))
            assertEquals(0,exchange.posts("/fapi/v1/order"))
            // The SQLite JSON projection can normalize 6.3535E-4 to
            // 0.00063535 when deserialized. Preserve EVERY historic field
            // semantically rather than comparing floating-point notation.
            val prior=JSONArray(checkNotNull(old)).getJSONObject(0)
            val retainedRows=JSONArray(checkNotNull(
                journal.readState("futures_campaign_intents_v2")))
            assertEquals(1,retainedRows.length())
            val retained=retainedRows.getJSONObject(0)
            assertEquals(prior.length(),retained.length())
            for(key in prior.keys()) {
                val before=prior.opt(key)
                val after=retained.opt(key)
                if(before is Number && after is Number) {
                    assertEquals("$key changed numerically",0,
                        java.math.BigDecimal(before.toString()).compareTo(
                            java.math.BigDecimal(after.toString())))
                } else assertEquals("$key changed",before?.toString(),after?.toString())
            }
            assertFalse(coordinator.status().getBoolean("ready_for_new_entry"))
            val restart=NativeFuturesCampaignCoordinator(journal) { exchange.adapter() }
            val repeated=restart.reconcile()
            assertEquals("EXTERNAL_PROTECTED",
                repeated.getJSONArray("exchange_protection_observations")
                    .getJSONObject(0).getString("stop_proof"))
            assertEquals(posts,exchange.posts("/fapi/v1/algoOrder"))
            assertFalse(restart.status().getBoolean("ready_for_new_entry"))
        }
    }

    @Test fun diag10ForeignContractStopUnknownOrMismatchStaysQuarantinedWithNoMutation() {
        for(fault in listOf("QTY","PRICE_PROTECT","PRICE_PROTECT_MISSING","SIDE",
            "STATUS","TRIGGER_CROSSED","EXTRA_ALGO","ENTRY_ORDER")) {
            val journal=Journal()
            val (_,exchange)=open(NativeFuturesCampaignCoordinator.Direction.SHORT,journal=journal)
            exchange.quantity = -exchange.quantity
            exchange.mark=102.0
            exchange.contract=102.0
            exchange.algos.clear()
            val foreign=JSONObject().put("symbol","BTCUSDT")
                .put("algoId","901").put("clientAlgoId","aos_diag10_foreign_sl")
                .put("algoType","CONDITIONAL").put("orderType","STOP_MARKET")
                .put("algoStatus","NEW").put("side","SELL")
                .put("positionSide","BOTH").put("workingType","CONTRACT_PRICE")
                .put("triggerPrice","95").put("closePosition",false)
                .put("reduceOnly",true).put("quantity","1").put("priceProtect",false)
            when(fault) {
                "QTY" -> foreign.put("quantity","0.7")
                "PRICE_PROTECT" -> foreign.put("priceProtect",true)
                "PRICE_PROTECT_MISSING" -> foreign.remove("priceProtect")
                "SIDE" -> foreign.put("side","BUY")
                "STATUS" -> foreign.put("algoStatus","CANCELED")
                "TRIGGER_CROSSED" -> exchange.contract=94.0
                "EXTRA_ALGO" -> exchange.algos["902"]=JSONObject(foreign.toString())
                    .put("algoId","902").put("clientAlgoId","another_external_algo")
                "ENTRY_ORDER" -> exchange.orders["999"]=JSONObject()
                    .put("symbol","BTCUSDT").put("orderId","999")
                    .put("status","NEW").put("side","BUY")
            }
            exchange.algos["901"]=foreign
            val posts=exchange.posts("/fapi/v1/algoOrder")
            val coordinator=NativeFuturesCampaignCoordinator(journal) { exchange.adapter() }
            val result=coordinator.reconcile()
            assertEquals("$fault: $result","POSITION_UNPROTECTED",result.getString("state"))
            assertEquals("$fault: $result","STOP_UNCONFIRMED",
                result.getJSONArray("exchange_protection_observations")
                    .getJSONObject(0).getString("stop_proof"))
            assertEquals(posts,exchange.posts("/fapi/v1/algoOrder"))
            assertEquals(0,exchange.posts("/fapi/v1/order"))
            assertFalse(coordinator.status().getBoolean("ready_for_new_entry"))
        }
    }

    @Test fun diag11PriceProtectedExternalStopIsNotFullProtectionOrAnEntryAuthority() {
        for(oldDirection in NativeFuturesCampaignCoordinator.Direction.entries) {
            val journal=Journal()
            val (_,exchange)=open(oldDirection,journal=journal)
            exchange.quantity = -exchange.quantity
            exchange.mark=if(exchange.quantity>0.0) 102.0 else 98.0
            exchange.contract=exchange.mark
            exchange.algos.clear()
            val direction=if(exchange.quantity>0.0) "LONG" else "SHORT"
            val foreign=JSONObject().put("symbol","BTCUSDT")
                .put("algoId","901").put("clientAlgoId","aos_diag11_priceprotected")
                .put("algoType","CONDITIONAL").put("orderType","STOP_MARKET")
                .put("algoStatus","NEW").put("side",if(direction=="LONG") "SELL" else "BUY")
                .put("positionSide","BOTH").put("workingType","CONTRACT_PRICE")
                .put("triggerPrice",if(direction=="LONG") "95" else "105")
                .put("closePosition",false).put("reduceOnly",true)
                .put("quantity",kotlin.math.abs(exchange.quantity).toString())
                .put("priceProtect",true)
            exchange.algos["901"]=foreign
            val beforePosts=exchange.posts("/fapi/v1/algoOrder")
            val c=NativeFuturesCampaignCoordinator(journal) { exchange.adapter() }
            c.setStructuralStopRecoveryProvider { _,_,_,_,_ ->
                error("Foreign price-protected STOP must never authorize blind H1 duplicate STOP")
            }
            val result=c.reconcile()
            assertFalse(result.toString(),result.getBoolean("ok"))
            assertEquals("POSITION_UNPROTECTED",result.getString("state"))
            val proof=result.getJSONArray("exchange_protection_observations")
                .getJSONObject(0)
            assertEquals("STOP_UNCONFIRMED",proof.getString("stop_proof"))
            assertEquals("SIGNED_STOP_PRICE_PROTECT_TRUE_TRIGGER_CAN_BE_DELAYED",
                proof.getString("stop_proof_rejection"))
            assertTrue(proof.isNull("stop"))
            assertTrue(proof.isNull("protection_client_id"))
            val observed=proof.getJSONObject("observed_conditional_stop")
            assertEquals("STOP_MARKET",observed.getString("order_type"))
            assertEquals("CONTRACT_PRICE",observed.getString("working_type"))
            assertTrue(observed.getBoolean("price_protect"))
            assertEquals(foreign.getString("triggerPrice"),observed.getString("trigger_price"))
            assertFalse(proof.getBoolean("strategy_ownership_verified"))
            assertFalse(proof.getBoolean("automatic_trailing_authorized"))
            assertEquals(beforePosts,exchange.posts("/fapi/v1/algoOrder"))
            assertEquals(0,exchange.posts("/fapi/v1/order"))
            assertFalse(c.status().getBoolean("ready_for_new_entry"))
            val restart=NativeFuturesCampaignCoordinator(journal) { exchange.adapter() }
            val repeated=restart.reconcile()
            assertFalse(repeated.getBoolean("ok"))
            assertEquals("STOP_UNCONFIRMED",repeated.getJSONArray(
                "exchange_protection_observations").getJSONObject(0).getString("stop_proof"))
            assertEquals(beforePosts,exchange.posts("/fapi/v1/algoOrder"))
            assertFalse(restart.status().getBoolean("ready_for_new_entry"))
        }
    }
    @Test fun symbolScopedProtectionFailureDoesNotHideOtherOpenPosition() {
        val (coordinator,exchange)=open(NativeFuturesCampaignCoordinator.Direction.LONG)
        exchange.positionSnapshotTransform = { rows ->
            JSONArray(rows.toString()).put(JSONObject().put("symbol","ETHUSDT")
                .put("positionSide","BOTH").put("positionAmt","-0.010")
                .put("entryPrice","2249.73").put("markPrice","2235.78")
                .put("leverage","2").put("marginType","ISOLATED"))
        }
        exchange.beforeRequest = { request, params ->
            if(request.url.encodedPath=="/fapi/v1/openAlgoOrders" && params["symbol"]=="ETHUSDT")
                throw java.io.IOException("ETH signed conditional-order read unavailable")
        }
        val algoPostsBefore=exchange.posts("/fapi/v1/algoOrder")
        val result=coordinator.reconcile()
        assertFalse(result.toString(),result.getBoolean("ok"))
        assertEquals("POSITION_UNPROTECTED",result.getString("state"))
        val observations=result.getJSONArray("exchange_protection_observations")
        val btc=(0 until observations.length()).map { observations.getJSONObject(it) }
            .single { it.optString("symbol")=="BTCUSDT" }
        val eth=(0 until observations.length()).map { observations.getJSONObject(it) }
            .single { it.optString("symbol")=="ETHUSDT" }
        assertEquals("OWNED_STOP_SEEN",btc.getString("stop_proof"))
        assertEquals("PROTECTED",btc.getString("supervisor_state"))
        assertEquals("PROTECTION_UNKNOWN",eth.getString("stop_proof"))
        assertEquals("PROTECTION_UNKNOWN",eth.getString("supervisor_state"))
        assertFalse(result.getBoolean("exchange_snapshot_complete"))
        assertEquals("DEGRADED_FAIL_CLOSED",result.getJSONObject("protection_supervisor").getString("state"))
        assertTrue(result.getJSONObject("symbol_reconciliation_failures").has("ETHUSDT"))
        assertTrue(eth.getString("protection_supervisor_error").contains("ETH signed"))
        assertEquals(algoPostsBefore,exchange.posts("/fapi/v1/algoOrder"))
        assertEquals(0,exchange.posts("/fapi/v1/order"))
        assertFalse(coordinator.status().getBoolean("ready_for_new_entry"))
    }

    @Test fun unknownPositionOutsideApprovedUniverseDoesNotAbortApprovedPositionProtection() {
        val (coordinator,exchange)=open(NativeFuturesCampaignCoordinator.Direction.LONG)
        exchange.positionSnapshotTransform = { rows ->
            JSONArray(rows.toString()).put(JSONObject().put("symbol","FOOUSDT")
                .put("positionSide","BOTH").put("positionAmt","2")
                .put("entryPrice","10").put("markPrice","10.5")
                .put("leverage","3").put("marginType","ISOLATED")
                .put("unRealizedProfit","1.0"))
        }
        val algoPostsBefore=exchange.posts("/fapi/v1/algoOrder")
        val result=coordinator.reconcile()
        assertFalse(result.toString(),result.getBoolean("ok"))
        assertEquals("POSITION_UNPROTECTED",result.getString("state"))
        assertEquals(2,result.getInt("open_positions"))
        assertEquals(1,result.getInt("managed_open_positions"))
        assertEquals(1,result.getInt("unmanaged_open_positions_count"))
        val unmanaged=result.getJSONArray("unmanaged_open_positions").getJSONObject(0)
        assertEquals("FOOUSDT",unmanaged.getString("symbol"))
        assertEquals("UNVERIFIED_EXTERNAL_OR_LEGACY",unmanaged.getString("origin"))
        assertEquals("RECOVERY_REQUIRED",unmanaged.getString("supervision_state"))
        val observations=result.getJSONArray("exchange_protection_observations")
        val btc=(0 until observations.length()).map { observations.getJSONObject(it) }
            .single { it.optString("symbol")=="BTCUSDT" }
        val foo=(0 until observations.length()).map { observations.getJSONObject(it) }
            .single { it.optString("symbol")=="FOOUSDT" }
        assertEquals("OWNED_STOP_SEEN",btc.getString("stop_proof"))
        assertEquals("PROTECTED",btc.getString("supervisor_state"))
        assertEquals("UNMANAGED_POSITION",foo.getString("stop_proof"))
        assertEquals("RECOVERY_REQUIRED",foo.getString("supervisor_state"))
        assertFalse(foo.getBoolean("strategy_ownership_verified"))
        assertFalse(foo.getBoolean("automatic_trailing_authorized"))
        assertEquals(algoPostsBefore,exchange.posts("/fapi/v1/algoOrder"))
        assertEquals(0,exchange.posts("/fapi/v1/order"))
        assertFalse(coordinator.status().getBoolean("ready_for_new_entry"))
    }

    @Test fun generalCoordinatorMonitorIsNotHeldDuringSignedNetworkReconciliation() {
        val (coordinator,exchange)=open(NativeFuturesCampaignCoordinator.Direction.LONG)
        val networkEntered=CountDownLatch(1)
        val releaseNetwork=CountDownLatch(1)
        val reconciliationResult=AtomicReference<JSONObject?>()
        exchange.beforeRequest = { request, _ ->
            if(request.url.encodedPath=="/fapi/v3/positionRisk") {
                networkEntered.countDown()
                if(!releaseNetwork.await(5,TimeUnit.SECONDS))
                    throw java.io.IOException("test network latch timed out")
            }
        }
        val reconciliation=Thread { reconciliationResult.set(coordinator.reconcile()) }
        reconciliation.start()
        assertTrue("signed REST call did not reach the network wait",
            networkEntered.await(2,TimeUnit.SECONDS))
        val probeDone=CountDownLatch(1)
        val probe=Thread {
            coordinator.recordReconciliationBlocker("general_monitor_nonblocking_probe")
            probeDone.countDown()
        }
        probe.start()
        val generalMonitorAvailable=probeDone.await(750,TimeUnit.MILLISECONDS)
        releaseNetwork.countDown()
        reconciliation.join(5_000)
        probe.join(5_000)
        assertTrue("general coordinator monitor remained held during signed REST I/O",
            generalMonitorAvailable)
        assertFalse("reconciliation thread did not finish",reconciliation.isAlive)
        assertFalse("general monitor probe did not finish",probe.isAlive)
        assertNotNull(reconciliationResult.get())
        val result = reconciliationResult.get()!!
        assertFalse(result.toString(), result.getBoolean("ok"))
        assertFalse(result.getBoolean("exchange_snapshot_complete"))
        assertTrue(result.getBoolean("reconciliation_fence_changed"))
        assertFalse(coordinator.status().getBoolean("ready_for_new_entry"))
        assertTrue(coordinator.reconcile().getBoolean("ok"))
    }

    @Test fun journalWriterCannotLoseUpdateBehindDelayedReconciliation() {
        val (coordinator, exchange) = open(NativeFuturesCampaignCoordinator.Direction.LONG)
        val owner = coordinator.intentsSnapshot().getJSONObject(0).getString("client_id")
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val writerStarted = CountDownLatch(1)
        val writerDone = CountDownLatch(1)
        val result = AtomicReference<JSONObject?>()
        val written = AtomicReference<Boolean?>()
        exchange.beforeRequest = { request, _ ->
            if (request.url.encodedPath == "/fapi/v3/positionRisk") {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            }
        }
        val sync = Thread { result.set(coordinator.reconcile()) }
        val writer = Thread {
            writerStarted.countDown()
            try {
                written.set(coordinator.markTradeJournalStatus(owner, "TEST_JOURNAL_UPDATE", "concurrent history"))
            } finally { writerDone.countDown() }
        }
        sync.start()
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            writer.start()
            assertTrue(writerStarted.await(2, TimeUnit.SECONDS))
            assertFalse("Ledger writer bypassed reconciliation mutation serialization",
                writerDone.await(300, TimeUnit.MILLISECONDS))
            assertEquals(owner, coordinator.intentsSnapshot().getJSONObject(0).getString("client_id"))
        } finally {
            release.countDown()
            sync.join(5000)
            writer.join(5000)
        }
        assertFalse(sync.isAlive)
        assertFalse(writer.isAlive)
        assertTrue(result.get()!!.getBoolean("ok"))
        assertEquals(true, written.get())
        assertEquals("TEST_JOURNAL_UPDATE", coordinator.intentsSnapshot().getJSONObject(0)
            .getString("trade_journal_status"))
    }


    @Test fun initialStopPrecisionRejectionRetriesOnceAfterRestartAndConfirmsProtection() {
        for (direction in NativeFuturesCampaignCoordinator.Direction.entries) {
            val exchange = Exchange(direction)
            val journal = Journal()
            val coordinator = NativeFuturesCampaignCoordinator(journal) { exchange.adapter() }
            assertTrue(coordinator.reconcile().getBoolean("ok"))
            assertTrue(coordinator.submitPendingEntry(plan(direction)).getBoolean("accepted"))
            exchange.fill()
            exchange.rejectProtectionCode = -1111
            val rejected = coordinator.reconcile()
            assertFalse(rejected.toString(), rejected.getBoolean("ok"))
            assertEquals(2, exchange.posts("/fapi/v1/algoOrder"))
            val owner = coordinator.intentsSnapshot().getJSONObject(0)
            assertEquals("NOT_SUBMITTED", owner.getString("protection_status"))
            assertEquals(-1111, owner.getInt("initial_stop_definitive_rejection_code"))
            assertEquals(1, owner.getInt("initial_stop_definitive_rejection_count"))
            assertTrue(owner.optString("initial_stop_rejection_id").isNotBlank())
            assertTrue(owner.optString("protection_client_id").isBlank())
            exchange.rejectProtectionCode = null
            val restarted = NativeFuturesCampaignCoordinator(journal) { exchange.adapter() }
            val recovered = restarted.reconcile()
            assertTrue(recovered.toString(), recovered.getBoolean("ok"))
            val protectedOwner = restarted.intentsSnapshot().getJSONObject(0)
            assertEquals("PROTECTED", protectedOwner.getString("protection_status"))
            assertFalse(protectedOwner.has("initial_stop_definitive_rejection_count"))
            assertEquals(3, exchange.posts("/fapi/v1/algoOrder"))
            assertEquals(1, exchange.algos.values.count { it.optString("closePosition") == "true" })
            assertEquals(0, exchange.posts("/fapi/v1/order"))
        }
    }

    @Test fun precisionRetryRefreshesDemoGridAndTightensOnlyBeforePosting() {
        for (direction in NativeFuturesCampaignCoordinator.Direction.entries) {
            val exchange = Exchange(direction)
            val journal = Journal()
            val coordinator = NativeFuturesCampaignCoordinator(journal) { exchange.adapter() }
            assertTrue(coordinator.reconcile().getBoolean("ok"))
            assertTrue(coordinator.submitPendingEntry(plan(direction)).getBoolean("accepted"))
            exchange.fill()
            exchange.rejectProtectionCode = -1111
            assertFalse(coordinator.reconcile().getBoolean("ok"))
            exchange.tickOverride = "0.3"
            exchange.rejectProtectionCode = null
            val restarted = NativeFuturesCampaignCoordinator(journal) { exchange.adapter() }
            val result = restarted.reconcile()
            assertTrue(result.toString(), result.getBoolean("ok"))
            val owner = restarted.intentsSnapshot().getJSONObject(0)
            val expected = if (direction.name == "LONG") "95.2" else "104.8"
            assertEquals(expected, owner.getString("protective_stop"))
            assertEquals(if (direction.name == "LONG") "95" else "105", owner.getString("initial_protective_stop"))
            assertEquals("0.3", owner.getJSONObject("initial_stop_precision_recovery").getString("tick_size"))
            assertEquals(expected, exchange.algos.values.single { it.optString("closePosition") == "true" }.getString("triggerPrice"))
            assertEquals(3, exchange.posts("/fapi/v1/algoOrder"))
            assertEquals(0, exchange.posts("/fapi/v1/order"))
        }
    }

    @Test fun impossiblePrecisionGridDoesNotPostOrCloseAfterGridRecovers() {
        for (direction in NativeFuturesCampaignCoordinator.Direction.entries) {
            val exchange = Exchange(direction)
            val journal = Journal()
            val coordinator = NativeFuturesCampaignCoordinator(journal) { exchange.adapter() }
            assertTrue(coordinator.reconcile().getBoolean("ok"))
            assertTrue(coordinator.submitPendingEntry(plan(direction)).getBoolean("accepted"))
            exchange.fill()
            exchange.rejectProtectionCode = -1111
            assertFalse(coordinator.reconcile().getBoolean("ok"))
            // 0.1 + multiples of 40 gives no grid point between 95 and
            // 105 with mark=100: no protective non-widening trigger.
            exchange.tickOverride = "40"
            val failed = coordinator.reconcile()
            val exits = failed.getJSONArray("required_safety_exits")
            assertEquals(failed.toString(), 1, exits.length())
            assertEquals(2, exchange.posts("/fapi/v1/algoOrder"))
            val owner = coordinator.intentsSnapshot().getJSONObject(0)
            assertTrue(owner.getBoolean("initial_stop_grid_unplaceable"))
            assertEquals(1, owner.getInt("initial_stop_definitive_rejection_count"))
            exchange.tickOverride = "0.1"
            exchange.rejectProtectionCode = null
            assertFalse(coordinator.executeRequiredUnprotectedSafetyExit(exits.getJSONObject(0)).getBoolean("ok"))
            assertEquals(0, exchange.posts("/fapi/v1/order"))
            val restarted = NativeFuturesCampaignCoordinator(journal) { exchange.adapter() }
            val recovered = restarted.reconcile()
            assertTrue(recovered.toString(), recovered.getBoolean("ok"))
            assertEquals("PROTECTED", restarted.intentsSnapshot().getJSONObject(0).getString("protection_status"))
            assertEquals(3, exchange.posts("/fapi/v1/algoOrder"))
        }
    }

    @Test fun repeatedInitialStopPrecisionRejectionRequiresVerifiedReduceOnlyEmergencyClose() {
        for (direction in NativeFuturesCampaignCoordinator.Direction.entries) {
            val exchange = Exchange(direction)
            val journal = SettlementTestStore()
            val coordinator = NativeFuturesCampaignCoordinator(journal) { exchange.adapter() }
            assertTrue(coordinator.reconcile().getBoolean("ok"))
            assertTrue(coordinator.submitPendingEntry(plan(direction)).getBoolean("accepted"))
            exchange.fill()
            // The signed child is a standard MARKET order; the peer supplies an
            // explicit zero position only after its modeled quantity reaches zero.
            exchange.orders.getValue("42").put("type", "MARKET")
            exchange.positionSnapshotTransform = { rows ->
                if (rows.length() == 0) SettlementFixture.flat() else rows
            }
            exchange.rejectProtectionCode = -1111
            assertFalse(coordinator.reconcile().getBoolean("ok"))
            val second = coordinator.reconcile()
            assertFalse(second.toString(), second.getBoolean("ok"))
            val owner = coordinator.intentsSnapshot().getJSONObject(0)
            assertEquals("INITIAL_STOP_TRIGGER_REJECTED", owner.getString("protection_status"))
            assertEquals(2, owner.getInt("initial_stop_definitive_rejection_count"))
            assertTrue(owner.optLong("unprotected_safety_exit_required_at_ms") > 0L)
            assertTrue(owner.optString("protection_client_id").isBlank())
            val exits = second.getJSONArray("required_safety_exits")
            assertEquals(1, exits.length())
            val request = exits.getJSONObject(0)
            assertEquals("INITIAL_STOP_TRIGGER_REJECTED", request.getString("guard_origin"))
            // A process restart must not lose the emergency request when mark
            // remains on the original protective side of the rejected trigger.
            val restarted = NativeFuturesCampaignCoordinator(journal) { exchange.adapter() }
            val recovered = restarted.reconcile()
            val recoveredExits = recovered.getJSONArray("required_safety_exits")
            assertEquals(recovered.toString(), 1, recoveredExits.length())
            assertEquals(request.getString("entry_client_id"), recoveredExits.getJSONObject(0).getString("entry_client_id"))
            assertEquals(3, exchange.posts("/fapi/v1/algoOrder"))
            exchange.rejectProtectionCode = null
            val closed = restarted.executeRequiredUnprotectedSafetyExit(recoveredExits.getJSONObject(0))
            assertTrue(closed.toString(), closed.getBoolean("ok"))
            assertEquals(1, journal.successfulReleaseWrites)
            assertNotNull(JSONArray(journal.readState(SettlementFixture.key)).getJSONObject(0).optJSONObject(FuturesCampaignSettlement.KEY))
            assertEquals(0.0, exchange.quantity, 1e-9)
            assertEquals(1, exchange.posts("/fapi/v1/order"))
            // The order history contains the filled entry child AND the emergency
            // exit. Identify the exit by the actual POST client ID, not map size.
            val closePost = exchange.requests.single { it.method == "POST" &&
                it.url.encodedPath == "/fapi/v1/order" }
            val closeParams = Exchange.params(closePost)
            assertEquals("true", closeParams["reduceOnly"])
            assertEquals(if (direction.name == "LONG") "SELL" else "BUY", closeParams["side"])
            val exit = exchange.orders.values.single {
                it.optString("clientOrderId") == closeParams["newClientOrderId"]
            }
            assertEquals("true", exit.optString("reduceOnly"))
            assertEquals("FILLED", exit.getString("status"))
            assertEquals(1.0, exit.getString("executedQty").toDouble(), 1e-9)
            assertEquals("false", exchange.orders.getValue("42").optString("reduceOnly"))
            assertEquals(2, exchange.orders.size)
            assertFalse(restarted.executeRequiredUnprotectedSafetyExit(request).getBoolean("ok"))
            assertEquals(1, exchange.posts("/fapi/v1/order"))
            assertEquals(3, exchange.posts("/fapi/v1/algoOrder"))
        }
    }

}
