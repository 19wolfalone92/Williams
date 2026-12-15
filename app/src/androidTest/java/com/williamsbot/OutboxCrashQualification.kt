package com.williamsbot

import android.content.Context
import android.os.Bundle
import android.os.Process
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.math.BigDecimal
import java.util.concurrent.CountDownLatch

/**
 * Runs in the actual target app process with the production coordinator,
 * transport adapter and SQLite store. Only the exchange peer is modeled.
 * At a named boundary this thread parks; a host-side ADB orchestrator kills
 * the process. It never simulates death by catching an exception.
 */
internal class OutboxCrashQualification(private val app: Context, args: Bundle) {
    private val direction = NativeFuturesCampaignCoordinator.Direction.valueOf(
        requireNotNull(args.getString("direction")))
    private val window = requireNotNull(args.getString("window")).toInt().also { require(it in 1..9) }
    private val mode = requireNotNull(args.getString("r58_mode")).also { require(it in setOf("crash","recover")) }
    private val tag = "r58_${window}_${direction.name}"
    private val dbName = "$tag.db"
    private val key = "futures_campaign_intents_v2"
    private val marker = File(app.filesDir, "$tag.marker.json")
    private val peerFile = File(app.filesDir, "$tag.peer.json")
    private val resultFile = File(app.filesDir, "$tag.result.json")
    private val peer = CoordinatorTestExchange(direction)
    private var entryPosts = 0
    private var stopPosts = 0
    private var otherPosts = 0
    private var deletes = 0
    private var fillStarted = false
    private lateinit var store: FuturesExecutionStore

    private fun write(file: File, value: JSONObject) {
        val atomic = AtomicFile(file)
        val out = atomic.startWrite()
        try {
            out.write(value.toString().toByteArray(Charsets.UTF_8))
            atomic.finishWrite(out)
        } catch (failure: Throwable) {
            atomic.failWrite(out)
            throw failure
        }
    }
    private fun read(file: File) = JSONObject(String(AtomicFile(file).readFully(), Charsets.UTF_8))
    private fun rowArray(rows: Collection<JSONObject>) = JSONArray().apply { rows.forEach { put(it) } }
    private fun savePeer() {
        write(peerFile, JSONObject().put("entry_posts",entryPosts).put("stop_posts",stopPosts)
            .put("other_posts",otherPosts).put("deletes",deletes)
            .put("quantity",peer.quantity).put("entry",peer.entry).put("mark",peer.mark)
            .put("leverage",peer.leverage)
            .put("algos",rowArray(peer.algos.values)).put("orders",rowArray(peer.orders.values))
            .put("trade_fills",JSONArray(peer.tradeFills.toString())))
    }
    private fun restorePeer() {
        val saved=read(peerFile)
        entryPosts=saved.getInt("entry_posts");stopPosts=saved.getInt("stop_posts")
        otherPosts=saved.getInt("other_posts");deletes=saved.getInt("deletes")
        peer.quantity=saved.getDouble("quantity");peer.entry=saved.getDouble("entry")
        peer.mark=saved.getDouble("mark");peer.leverage=saved.getInt("leverage")
        for (i in 0 until saved.getJSONArray("algos").length()) {
            val row=saved.getJSONArray("algos").getJSONObject(i)
            peer.algos[row.getString("algoId")]=row
        }
        for (i in 0 until saved.getJSONArray("orders").length()) {
            val row=saved.getJSONArray("orders").getJSONObject(i)
            peer.orders[row.getString("orderId")]=row
        }
        // A new Android process must see the same exchange trade history.
        // A missing snapshot is not replaced with synthetic financial evidence.
        val trades=saved.getJSONArray("trade_fills")
        for (i in 0 until trades.length()) peer.tradeFills.put(trades.getJSONObject(i))
    }
    private fun snapshot()=store.readVersionedState(key)
    private fun row(value:String?):JSONObject? = JSONArray(value ?: "[]").optJSONObject(0)
    private fun park(boundary: String): Nothing {
        check(mode=="crash")
        savePeer()
        val state=snapshot()
        write(marker,JSONObject().put("pid",Process.myPid()).put("window",window)
            .put("direction",direction.name).put("boundary",boundary)
            .put("revision",state.revision ?: JSONObject.NULL)
            .put("raw",state.value ?: JSONObject.NULL)
            .put("exchange",read(peerFile)))
        // Host must observe this marker and kill this process. No finally,
        // close(), injected JVM Error or successful instrumentation finish.
        CountDownLatch(1).await()
        error("Crash boundary resumed unexpectedly")
    }
    private fun phase(value: String?) = row(value)?.optString("entry_dispatch_phase").orEmpty()

    private fun wrapJournal(): FuturesCampaignStateStore = object : FuturesCampaignStateStore by store {
        override fun compareAndSwapState(key: String, expected: FuturesStateSnapshot, value: String): FuturesStateSnapshot? {
            val state=phase(value)
            if (key==this@OutboxCrashQualification.key) {
                if (window==1 && state=="PREPARED_NO_DISPATCH_V1") park("BEFORE_DURABLE_PREPARE")
                if (window==7 && state=="ACKNOWLEDGED_V1") park("BEFORE_ACK_COMMIT")
            }
            val written=store.compareAndSwapState(key,expected,value)
            if (written!=null && key==this@OutboxCrashQualification.key) {
                if(window==2 && state=="PREPARED_NO_DISPATCH_V1") park("AFTER_DURABLE_PREPARE")
                if(window==3 && state=="DISPATCH_ARMED_V1") park("AFTER_ARM_BEFORE_ORDER_POST")
                if(window==6 && row(value)?.has("failed_at_ms")==true) park("AFTER_LOST_REPLY_UNKNOWN_COMMIT")
            }
            return written
        }
    }

    private fun configurePeer() {
        peer.beforeRequest = { request, params ->
            if(request.method=="POST") {
                when(request.url.encodedPath) {
                    "/fapi/v1/algoOrder" -> {
                        if(params["closePosition"]=="true" || params["reduceOnly"]=="true") stopPosts++
                        else entryPosts++
                    }
                    "/fapi/v1/order" -> otherPosts++
                }
            }
            if(request.method=="DELETE") deletes++
            savePeer()
            if(mode=="crash" && window==4 && request.method=="POST" &&
                request.url.encodedPath=="/fapi/v1/algoOrder" && params["closePosition"]!="true")
                park("ORDER_TRANSPORT_ENTERED_BEFORE_PEER_ACCEPTANCE")
            if(mode=="crash" && window==8 && fillStarted && request.method=="GET" &&
                request.url.encodedPath=="/fapi/v1/order")
                park("PARTIAL_FILL_CHILD_QUERY")
        }
        peer.afterAlgoMutation={ request, result ->
            savePeer()
            if(mode=="crash" && request.method=="POST") {
                val protective=result.optBoolean("closePosition") || result.optBoolean("reduceOnly")
                if(window==5 && !protective) park("ENTRY_ACCEPTED_BEFORE_RESPONSE")
                if(window==6 && !protective) throw IOException("R58 simulated reply lost after acceptance")
                if(window==9 && protective) park("PROTECTION_ACCEPTED_BEFORE_LOCAL_CONFIRMATION")
            }
        }
    }
    private fun plan()=NativeFuturesCampaignCoordinator.EntryPlan(
        "BTCUSDT",direction,NativeFuturesCampaignCoordinator.EntryKind.STOP,"1",
        if(direction.name=="LONG") "101" else "99",if(direction.name=="LONG") "95" else "105",
        "W2E_R58_${direction.name}_$window",0.002,leverage=2,
        signalId="R58-${direction.name}-$window")
    fun run():JSONObject {
        if(mode=="crash") {
            app.deleteDatabase(dbName)
            listOf(marker,peerFile,resultFile).forEach { AtomicFile(it).delete() }
        }
        store=FuturesExecutionStore(app,dbName)
        if(mode=="recover") restorePeer() else savePeer()
        configurePeer()
        if(mode=="crash") {
            val coordinator=NativeFuturesCampaignCoordinator(wrapJournal()) { peer.adapter() }
            check(coordinator.reconcile().getBoolean("ok"))
            val result=coordinator.submitPendingEntry(plan())
            check(window in 8..9 && result.getBoolean("accepted")) {
                "Boundary not reached: $window: $result"
            }
            peer.fill(fraction=0.4,childClientId="SIGNED_CHILD_ONLY")
            fillStarted=true
            savePeer()
            coordinator.reconcile()
            error("Fill/protection crash boundary not reached: $window")
        }
        val before=read(marker)
        check(before.getInt("pid")!=Process.myPid()) { "Expected a new OS process" }
        val actual=snapshot()
        check(actual.revision==before.getLong("revision"))
        check(actual.value==(if(before.isNull("raw")) null else before.getString("raw"))) {
            "Journal bytes changed after OS death"
        }
        check(store.healthSnapshot().getBoolean("ok"))
        val coordinator=NativeFuturesCampaignCoordinator(store) { peer.adapter() }
        val originalPosts=entryPosts
        val originalStops=stopPosts
        val originalDeletes=deletes
        if(window in 2..4) {
            val cancelled=coordinator.cancelPendingEntries("R58_CANCEL_BEFORE_RECONCILE")
            check(!cancelled.getBoolean("ok"))
            check(snapshot()==actual) { "Cancel destroyed uncertain/prepared proof" }
            check(deletes==originalDeletes) { "Unverified cancellation reached peer" }
        }
        val resolved=coordinator.reconcile()
        val after=coordinator.intentsSnapshot()
        val intent=after.optJSONObject(0)
        check(entryPosts==originalPosts && otherPosts==0) { "Repeated entry/market POST" }
        when(window) {
            1 -> { check(after.length()==0 && resolved.getBoolean("ok"));check(entryPosts==0) }
            2 -> {
                check(resolved.getBoolean("ok"))
                check(futuresEntryNeverDispatched(checkNotNull(intent),recovered=true))
                // The recovered row alone is not financial proof. The actual
                // coordinator snapshot contains the version-bound journal/ledger pair.
                check(after is FuturesReservationJournal)
                check(settlementRiskDecision(intent,after).state==SettlementRiskState.RELEASED) {
                    settlementRiskDecision(intent,after).toString()
                }
                check(!isEntryCampaignReserved(intent,after))
                check(isEntryCampaignReserved(intent)) { "Unpaired receipt must remain fail-closed" }
                check(entryPosts==0)
            }
            3,4 -> {
                check(!resolved.getBoolean("ok"))
                check(isEntryCampaignReserved(checkNotNull(intent),after))
                check(intent.getString("order_status")=="SUBMISSION_UNKNOWN")
                check(futuresQuoteRiskDecimal(intent)?.compareTo(BigDecimal("20"))==0)
                check(!coordinator.status().getBoolean("ready_for_new_entry"))
            }
            5,6,7 -> {
                check(resolved.getBoolean("ok")) { resolved.toString() }
                check(isEntryCampaignReserved(checkNotNull(intent),after))
                check(intent.getString("order_status")=="NEW")
                check(futuresQuoteRiskDecimal(intent)?.compareTo(BigDecimal("20"))==0)
                check(entryPosts==1)
            }
            8,9 -> {
                check(resolved.getBoolean("ok")) { resolved.toString() }
                check(coordinator.state==NativeFuturesCampaignCoordinator.State.OPEN_PROTECTED)
                check(checkNotNull(intent).optString("protection_status")=="PROTECTED")
                check(peer.orders.getValue("42").getString("status")=="CANCELED")
                val live=peer.algos.values.filter { it.optBoolean("closePosition") &&
                    it.optString("algoStatus")=="NEW" }
                check(live.size==1 && live.single().getString("clientAlgoId")==intent.optString("protection_client_id"))
                check(kotlin.math.abs(peer.quantity)==0.4)
                check(entryPosts==1 && stopPosts==1)
                if(window==9) check(stopPosts==originalStops)
            }
        }
        check(store.healthSnapshot().getBoolean("ok"))
        val parity=store.campaignIntentShadowSnapshot()
        check(parity.optBoolean("parity")) { parity.toString() }
        savePeer()
        val final=snapshot()
        val report=JSONObject().put("window",window).put("direction",direction.name)
            .put("before",before).put("new_pid",Process.myPid()).put("after_revision",final.revision ?: JSONObject.NULL)
            .put("after_raw",final.value ?: JSONObject.NULL).put("after_exchange",read(peerFile))
            .put("shadow_parity",parity).put("reconciliation",resolved)
            .put("status","PASS").put("scope","Android process death; deterministic exchange; coordinator and SQLite")
        write(resultFile,report)
        store.close()
        return report
    }
}
