package com.williamsbot

import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Process
import android.os.SystemClock
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.Dispatcher
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.math.BigDecimal
import java.net.InetAddress
import java.net.Proxy
import java.net.URLEncoder
import java.net.UnknownHostException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * R63 runtime boundary qualification. Real production FGS, NativeEngine,
 * OkHttp WebSocket TLS handshakes and handlers. Only the transport dependency
 * is replaced BEFORE the singleton creates its engine. No readiness, worker,
 * risk, history or stream flags are assigned. R63 denies all trading mutations;
 * R65 accepts only causal pending orders during a bounded observation interval.
 * Quotes/book data are modeled connectivity inputs, not recorded historical ticks.
 * The only exchange time source is an advancing original-history cutoff.
 */
internal class RuntimeNetworkQualification(private val instrumentation: Instrumentation, private val replayCase:String?=null, private val lifecycle:Boolean=false, private val observationMs:Long=180_000L, private val replayStartMs:Long?=null, private val clockHandshake:Boolean=false, private val extendedDigests:Map<String,String>?=null, private val extendedRuntime:Boolean=false, private val r7Mode:String?=null) {
    private val app = instrumentation.targetContext
    private val r7 = r7Mode != null
    private val r7Ops = JSONArray()
    private val r7Checkpoint = File(app.filesDir,"r7-peer-checkpoint.json")
    private val r7Restore = if(r7Mode=="resume") JSONObject(r7Checkpoint.readText()) else null
    private val fakeKey = "R63_SYNTHETIC_OFFLINE_KEY"
    private val fakeSecret = "R63_SYNTHETIC_OFFLINE_SECRET"
    private val listen = "R63_LOCAL_LISTEN"
    private fun sha(raw:ByteArray)=MessageDigest.getInstance("SHA-256").digest(raw).joinToString(""){"%02x".format(it.toInt() and 255)}
    private val tapeSha=extendedDigests?.getValue("r65-synchronized-tape-24h.json") ?: "755ef9f827c22e87effa8ed52e30d284662cf93a635352dc4612b458e96a933e"
    private val markSha=extendedDigests?.getValue("original-mark1m-15-symbols.json") ?: R68OriginalFinancialTape.MARK_SHA
    private val fundingSha=extendedDigests?.getValue("original-funding-15-symbols.json") ?: R68OriginalFinancialTape.FUNDING_SHA
    init {
        if(extendedDigests!=null) {
            require(lifecycle && clockHandshake && (replayCase in setOf("R44-053","R44-125") || r7 && replayCase=="WB-R7-20251110"))
            require(extendedDigests.size==4 && extendedDigests.values.all{it.matches(Regex("[0-9a-f]{64}"))})
            if(r7) require(r7Mode in setOf("continuous","checkpoint","resume") && observationMs==600_000L)
            else require(observationMs==if(replayCase=="R44-053")7_200_000L else 11_400_000L)
            require(sha(File(app.filesDir,"r63-original-history.json").readBytes())==extendedDigests.getValue("r63-original-history.json"))
        } else require(replayCase !in setOf("R44-053","R44-125"))
    }
    private val tape = replayCase?.let { id ->
        val file=File(app.filesDir,if(lifecycle) "r65-synchronized-tape-24h.json" else "r65-replay-observations.json")
        val raw=file.readBytes()
        if(lifecycle) check(sha(raw)==tapeSha) { "R67 source tape mismatch" }
        R65CausalMarketTape(JSONObject(String(raw,Charsets.UTF_8)).getJSONObject("cases").getJSONObject(id))
    }
    init {
        require(!lifecycle || tape!=null)
        require(replayStartMs==null || (lifecycle && replayStartMs in checkNotNull(tape).epoch until tape.endExclusive))
    }
    private val epoch = if(r7) checkNotNull(tape).epoch else replayStartMs ?: tape?.epoch ?: 1732726830000L
    private val clockTarget = r7Restore?.getLong("at")?.let { ((it+999L)/1000L)*1000L } ?: epoch
    private val financialTape=if(!lifecycle)null else R68OriginalFinancialTape.checked(
        File(app.filesDir,"original-mark1m-15-symbols.json").readBytes(),
        File(app.filesDir,"original-funding-15-symbols.json").readBytes(),markSha,fundingSha)
    init {
        if(clockHandshake) {
            check(lifecycle && Build.HARDWARE in setOf("ranchu","goldfish"))
            // Source parsing and cold process startup finish BEFORE the host
            // sets UTC. No production runtime, service or transport is started
            // until the host releases this constructor. Keep the existing
            // 15s alignment and 1s clock-continuity checks unchanged.
            val release=File(app.filesDir,"r68-clock-release.json")
            check(!release.exists()) { "R68_STALE_CLOCK_RELEASE" }
            val ready=File(app.filesDir,"r68-clock-ready.json")
            val preparing=File(app.filesDir,"r68-clock-ready.json.tmp")
            preparing.writeText(JSONObject()
                .put("schema","R68_PRE_RUNTIME_CLOCK_V1").put("pid",Process.myPid())
                .put("case_id",replayCase).put("target_epoch_ms",clockTarget).toString())
            check(preparing.renameTo(ready)) { "R68_CLOCK_READY_ATOMIC_PUBLICATION" }
            val deadline=SystemClock.elapsedRealtime()+90_000L
            while(!release.isFile && SystemClock.elapsedRealtime()<deadline) Thread.sleep(50L)
            check(release.isFile) { "R68_HOST_CLOCK_RELEASE_TIMEOUT" }
            val receipt=JSONObject(release.readText())
            check(receipt.optString("schema")=="R68_PRE_RUNTIME_CLOCK_V1" &&
                receipt.optString("case_id")==replayCase && receipt.optLong("pid")==Process.myPid().toLong() &&
                receipt.optLong("target_epoch_ms")==clockTarget) { "R68_CLOCK_RELEASE_IDENTITY" }
            check(release.delete())
        }
    }
    private val elapsedStart = SystemClock.elapsedRealtime()
    private val wallStart = System.currentTimeMillis()
    private fun elapsedNow():Long {
        val elapsed=SystemClock.elapsedRealtime()-elapsedStart
        if(!lifecycle)return epoch+elapsed
        // The native coordinator persists Android UTC timestamps, while the
        // exchange supplies historical UTC. A disposable emulator MUST start
        // with that UTC clock. Never relabel fills or alter production clocks.
        val target=wallStart+elapsed
        check(kotlin.math.abs(System.currentTimeMillis()-target)<=1000L) { "R67_DEVICE_CLOCK_DISCONTINUITY" }
        return target
    }
    @Volatile private var modelNow=epoch
    private var lastModelElapsed=0L
    private fun now() = if(lifecycle) modelNow else elapsedNow()
    private val symbols = BinanceUsdMFuturesTestnetAdapter.APPROVED_SYMBOLS.toList()
    // Exercise mixed V3 shape: canTrade present, collateral mode absent.
    // The production daily-risk adapter must obtain the mode from signed V1.
    private val peer = CoordinatorTestExchange(NativeFuturesCampaignCoordinator.Direction.LONG)
    private val lock = Any()
    private val modeledLeverage = mutableMapOf<String,Int>()
    private val forbidden = AtomicInteger()
    private val deniedMutations = AtomicInteger()
    private val unsupported = AtomicInteger()
    private val connected = ConcurrentHashMap<String,WebSocket>()
    private val socketLifecycle = Any()
    private val extendedPrivateRejectUntil=java.util.concurrent.atomic.AtomicLong(0L)
    private val extendedPrivateRejected=AtomicInteger(0)
    private var socketShutdown = false
    private val connects = ConcurrentHashMap<String,AtomicInteger>()
    private val frames = JSONObject(File(app.filesDir,"r63-original-history.json").readText())
    private val reportFile = File(app.filesDir,if(lifecycle) "r67-$replayCase.json" else if(replayCase==null) "r63-runtime.json" else "r65-$replayCase.json")
    private val journal = R71EvidenceSpool(File(reportFile.path+".requests.jsonl"))
    private val snapshotSpool = R71EvidenceSpool(File(reportFile.path+".snapshots.jsonl"))
    // Request rows are mutable until the interceptor returns. Buffer only the
    // current request and its nested private events, preserving original order.
    private var inFlightJournal: MutableList<JSONObject>? = null
    private fun recordRequest(row:JSONObject) {
        val active=inFlightJournal
        if(active!=null) active.add(row) else journal.append(row.toString(),row.optString("path"))
    }
    private fun beginRequest(row:JSONObject) {
        check(inFlightJournal==null)
        inFlightJournal=mutableListOf(row)
    }
    private fun endRequest() {
        val rows=checkNotNull(inFlightJournal)
        inFlightJournal=null
        rows.forEach { journal.append(it.toString(),it.optString("path")) }
    }
    private fun recordSnapshot(row:JSONObject) = snapshotSpool.append(row.toString())
    private fun <T> readRequests(path:String, watermark:Long=journal.count, block:(Sequence<JSONObject>)->T):T =
        journal.readIndexed(path,watermark) { lines -> block(lines.map { JSONObject(it) }) }
    private var observationStartElapsed:Long?=null
    private var observationStartMarket:Long?=null
    private var observationEndElapsed:Long?=null
    private var observationEndMarket:Long?=null
    private var terminationReason="PRE_OBSERVATION"
    private var firstFailure:String?=null
    private var cleanupResult="NOT_STARTED"
    private fun finishObservation(reason:String) = synchronized(lock) {
        if(observationStartElapsed!=null && observationEndElapsed==null) {
            observationEndElapsed=SystemClock.elapsedRealtime()
            observationEndMarket=now()
        }
        terminationReason=reason
    }

    private val prices = symbols.associateWith { s ->
        val a = frames.getJSONArray("$s:1h")
        a.getJSONArray(a.length()-1).getString(4)
    }
    private val pendingPeer:R65PendingExchange? by lazy {
        tape?.let { source ->
            val rules=symbols.associateWith { s ->
                R65CausalExchangeLedger.Rules(source.modeledTick(s,epoch,frames.getJSONArray("$s:1h")).toBigDecimal(),
                    BigDecimal("0.001"),BigDecimal("0.001"),BigDecimal("1000000000"),BigDecimal("5"))
            }
            val ledger=R65CausalExchangeLedger(BigDecimal("10000"),BigDecimal("0.0004"),rules)
            for(s in symbols) ledger.seedQuote(s,R65CausalExchangeLedger.Quote(
                source.price(s,epoch).toBigDecimal(),source.price(s,epoch,true).toBigDecimal(),epoch))
            R65PendingExchange(ledger,symbols.toSet(),epoch,if(lifecycle) source.endExclusive+1 else (epoch/300000L+1)*300000L,lifecycle)
        }
    }
    private val session:R67CausalReplaySession? by lazy {
        if(!lifecycle)null else {
            val source=checkNotNull(tape)
            val finance=checkNotNull(financialTape)
            check(finance.symbols==symbols.toSet() && epoch>=finance.startMs && source.endExclusive<=finance.endExclusiveMs)
            val model=checkNotNull(pendingPeer)
            R67CausalReplaySession(model,epoch,source.endExclusive+1,
                { boundary -> source.batchAt(boundary,symbols.toSet()) },finance.fundingInputs).also { replay ->
                r7Restore?.let { saved ->
                    check(saved.getJSONObject("source_digests").toString()==JSONObject(checkNotNull(extendedDigests).toSortedMap()).toString()) { "R7_RESTORE_SOURCE_MISMATCH" }
                    val operations=saved.getJSONArray("operations")
                    for(i in 0 until operations.length()) {
                        val op=operations.getJSONObject(i);val at=op.getLong("at");replay.advanceTo(at)
                        val params=op.getJSONObject("parameters").let { x -> x.keys().asSequence().associateWith { x.getString(it) } }
                        if(op.getString("route")=="leverage") {
                            val symbol=params.getValue("symbol");val leverage=params.getValue("leverage").toInt()
                            model.leverage(symbol,leverage,at);modeledLeverage[symbol]=leverage
                        } else {
                            val result=if(op.getString("route")=="algo") replay.order(op.getString("method"),params) else replay.standardOrder(op.getString("method"),params)
                            check(result.code==op.getInt("code") && JSONObject(result.body).toString()==op.getJSONObject("response").toString()) { "R7_PEER_RESTORE_RESPONSE_DIVERGENCE_INDEX_$i" }
                        }
                        r7Ops.put(op)
                    }
                    replay.advanceTo(saved.getLong("at"));modelNow=replay.nowMs
                    check(r7PeerState(model,modelNow).toString()==saved.getJSONObject("peer").toString()) { "R7_PEER_RESTORE_STATE_DIVERGENCE" }
                    check(sha(JSONArray(replay.privateFrames().map{JSONObject(it)}).toString().toByteArray())==saved.getString("frames_sha256")) { "R7_PEER_RESTORE_FRAMES_DIVERGENCE" }
                    val queued=saved.getInt("queued");var skipped=0
                    replay.flush { if(skipped<queued){skipped++;true}else false }
                    check(skipped==queued) { "R7_PEER_RESTORE_QUEUE_DIVERGENCE" }
                    File(app.filesDir,"r7-peer-restored.json").writeText(JSONObject().put("status","PEER_STATE_EXACT_MATCH").put("at",modelNow).put("operations",operations.length()).put("previous_pid",saved.getInt("pid")).put("pid",Process.myPid()).toString())
                }
            }
        }
    }
    /** Must be called under the shared transport lock, before any REST/WS
     * projection. The production signed clock sees real elapsed time, not an
     * accelerated virtual timestamp or readiness override. */
    private fun refreshLifecycle() {
        val replay=session ?: return
        replay.advanceTo(elapsedNow())
        modelNow=replay.nowMs
        lastModelElapsed=SystemClock.elapsedRealtime()-elapsedStart
        flushPrivate()
    }
    private fun flushPrivate() {
        session?.flush { frame ->
            val socket=connected["private"] ?: return@flush false
            val accepted=socket.send(JSONObject(frame).toString())
            if(accepted) recordRequest(JSONObject().put("method","WS_ENQUEUED").put("path","/private/ws")
                .put("at",now()).put("event",JSONObject(frame)).put("elapsed_ms",SystemClock.elapsedRealtime()-elapsedStart))
            accepted
        }
    }
    private fun price(s:String)=tape?.price(s,now()) ?: prices.getValue(s)
    private fun mark(s:String,at:Long)=tape?.price(s,at,true) ?: prices.getValue(s)
    private fun reply(r:Request, value:Any, code:Int=200):Response =
        Response.Builder().request(r).protocol(Protocol.HTTP_1_1).code(code).message("isolated R63")
            .body(value.toString().toResponseBody("application/json".toMediaType())).build()

    private fun signed(r:Request,p:Map<String,String>):Boolean {
        val t = p["timestamp"]?.toLongOrNull() ?: return false
        val w = p["recvWindow"]?.toLongOrNull() ?: return false
        if(w !in 1L..10000L || kotlin.math.abs(now()-t)>w) return false
        val data = p.filterKeys { it!="signature" }.entries.joinToString("&") {
            "${it.key}=${URLEncoder.encode(it.value,"UTF-8")}"
        }
        val mac=Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(fakeSecret.toByteArray(),"HmacSHA256"))
        val sig=mac.doFinal(data.toByteArray()).joinToString("") { "%02x".format(it.toInt() and 255) }
        return r.header("X-MBX-APIKEY")==fakeKey &&
            MessageDigest.isEqual(sig.toByteArray(),p["signature"].orEmpty().toByteArray())
    }
    private fun rows(p:Map<String,String>): JSONArray {
        val a=frames.optJSONArray("${p["symbol"]}:${p["interval"]}") ?: return JSONArray()
        val start=p["startTime"]?.toLongOrNull() ?: Long.MIN_VALUE
        val end=p["endTime"]?.toLongOrNull() ?: Long.MAX_VALUE
        val limit=(p["limit"]?.toIntOrNull() ?: 500).coerceIn(1,1500)
        val visible=if(lifecycle) checkNotNull(tape).lifecycleRows(p.getValue("symbol"),p.getValue("interval"),now(),frames)
            else (0 until a.length()).map { a.getJSONArray(it) }
        val valid=visible.filter { it.getLong(0) in start..end && it.getLong(6)<now() }.toMutableList()
        if(p["interval"]=="1h") tape?.partialHour(p.getValue("symbol"),now())
            ?.takeIf { it.getLong(0) in start..end }?.let { valid.add(it) }
        return JSONArray(if(p.containsKey("startTime")) valid.take(limit) else valid.takeLast(limit))
    }
    private fun book(s:String) = JSONObject().put("symbol",s).put("bidPrice",price(s))
        .put("askPrice",price(s)).put("bidQty","1").put("askQty","1")
    private fun ticker(s:String) = JSONObject().put("symbol",s).put("price",price(s))
        .put("lastPrice",price(s)).put("quoteVolume","10000000").put("priceChangePercent","0")
    private fun snapshotBook(s:String)=JSONObject().put("lastUpdateId",1)
        .put("bids",JSONArray().put(JSONArray().put(price(s)).put("1")))
        .put("asks",JSONArray().put(JSONArray().put(price(s)).put("1")))
    private fun streamListener(kind:String)=object:WebSocketListener() {
        override fun onOpen(webSocket:WebSocket,response:Response) {
            synchronized(socketLifecycle) {
                if (!socketShutdown) {
                    connected[kind]=webSocket
                    connects.computeIfAbsent(kind){AtomicInteger()}.incrementAndGet()
                }
            }
        }
        override fun onClosing(webSocket:WebSocket,code:Int,reason:String) {
            // Reply to peer close; this is a MockWebServer socket, not an OkHttp client call.
            webSocket.close(code,reason)
        }
        override fun onClosed(webSocket:WebSocket,code:Int,reason:String) { connected.remove(kind,webSocket) }
        override fun onFailure(webSocket:WebSocket,t:Throwable,response:Response?) { connected.remove(kind,webSocket) }
    }
    private fun envelope(data:JSONObject)=JSONObject().put("data",data).toString()
    private fun pulse() = synchronized(lock) {
        refreshLifecycle()
        pendingPeer?.checkTime(now())
        for(s in symbols) {
            connected["market"]?.send(envelope(JSONObject().put("e","aggTrade").put("s",s)
                .put("p",price(s)).put("q","0.001").put("m",false).put("T",now())))
            connected["public"]?.send(envelope(JSONObject().put("e","bookTicker").put("s",s)
                .put("b",price(s)).put("a",price(s)).put("B","1").put("A","1").put("E",now())))
        }
    }

    private fun r7Operation(route:String,method:String,params:Map<String,String>,result:R65PendingExchange.Result) {
        r7Ops.put(JSONObject().put("at",now()).put("route",route).put("method",method)
            .put("parameters",JSONObject(params.filterKeys{it !in setOf("signature","timestamp","recvWindow")}))
            .put("code",result.code).put("response",JSONObject(result.body)))
    }
    private fun r7PeerState(model:R65PendingExchange,at:Long):JSONObject = JSONObject()
        .put("account",JSONObject(model.account(at))).put("positions",JSONArray(model.positions(at).map{JSONObject(it)}))
        .put("orders",JSONArray(model.all().map{JSONObject(it)})).put("income",JSONArray(model.income(epoch,at).map{JSONObject(it)}))
        .put("trades",JSONObject(symbols.sorted().associateWith { sym -> JSONArray(model.trades(sym,epoch,at,null).map{JSONObject(it)}) }))
        .put("events",JSONArray(model.events().map{e->JSONObject().put("seq",e.seq).put("type",e.type).put("symbol",e.symbol).put("client_id",e.clientId).put("at",e.timeMs).put("order_id",e.orderId)}))
    private fun r7Capture(stage:String,complete:Boolean,model:R65PendingExchange) {
        val observed=StandaloneRuntime.cockpitSnapshot(app,true,null,false)
        val dbFile=app.getDatabasePath("williams_futures_execution.sqlite")
        val states=JSONObject()
        android.database.sqlite.SQLiteDatabase.openDatabase(dbFile.absolutePath,null,android.database.sqlite.SQLiteDatabase.OPEN_READONLY).use { db ->
            db.rawQuery("PRAGMA quick_check(1)",null).use { check(it.moveToFirst() && it.getString(0)=="ok") }
            db.rawQuery("SELECT state_key,state_value FROM runtime_state WHERE state_key LIKE 'decision_%' OR state_key LIKE 'futures_%' ORDER BY state_key",null).use { c ->
                while(c.moveToNext()) states.put(c.getString(0),c.getString(1))
            }
        }
        synchronized(lock) {
            val row=JSONObject().put("stage",stage).put("complete",complete).put("at",now()).put("pid",Process.myPid())
                .put("scanner",observed.getJSONObject("scanner")).put("status",observed.getJSONObject("status"))
                .put("states",states).put("peer",r7PeerState(model,now()))
            recordSnapshot(row);File(app.filesDir,"r7-$stage.json").writeText(row.toString());report("IN_PROGRESS")
        }
    }
    private fun report(status:String) {
        synchronized(lock) {
        check(inFlightJournal==null)
        val progress=status=="IN_PROGRESS"
        val reportTarget=if(progress) File(reportFile.path+".progress.json") else reportFile
        val raw=JSONObject().put("status",status).put("api",Build.VERSION.SDK_INT)
            .put("pid",Process.myPid()).put("version",BuildConfig.VERSION_NAME)
            .put("scope",if(lifecycle) "R67 causal Android transport qualification; OBSERVED is not full campaign PASS" else if(tape==null) "Actual foreground service, worker, TLS WebSocket and signed REST; mutations denied; not automatic campaign qualification" else "R65 actual autonomous conditional entry, signed ACK/query/cancel in one observed M5 interval; no fills or full campaign proof")
            .put("case_id",replayCase ?: JSONObject.NULL)
            .put("lifecycle_mode",lifecycle).put("model_now_ms",now())
            .put("private_events_queued",session?.queuedCount() ?: 0)
            .put("private_events_generated",session?.privateFrames()?.size ?: 0)
            .put("historical_clock_start_ms",epoch).put("source_tape_epoch_ms",tape?.epoch ?: epoch).put("android_wall_start_ms",wallStart)
            .put("elapsed_ms",SystemClock.elapsedRealtime()-elapsedStart)
            .put("request_count",journal.count).put("snapshot_count",snapshotSpool.count)
            .put("requested_observation_ms",observationMs).put("effective_observation_ms",observationMs)
            .put("observation_start_monotonic_ms",observationStartElapsed ?: JSONObject.NULL)
            .put("observation_end_monotonic_ms",observationEndElapsed ?: JSONObject.NULL)
            .put("observation_start_market_ms",observationStartMarket ?: JSONObject.NULL)
            .put("observation_end_market_ms",observationEndMarket ?: JSONObject.NULL)
            .put("expected_terminal_market_ms",observationStartMarket?.plus(observationMs) ?: JSONObject.NULL)
            .put("termination_reason",terminationReason).put("first_failure",firstFailure ?: JSONObject.NULL)
            .put("cleanup_result",cleanupResult)
            .put("connections",JSONObject(connects.mapValues { it.value.get() }))
            .put("forbidden",forbidden.get()).put("denied_mutations",deniedMutations.get())
            .put("unsupported_public_reads",unsupported.get())
            .put("modeled_pending_orders",pendingPeer?.let { JSONArray(it.all().map { row -> JSONObject(row) }) } ?: JSONArray())
            .put("modeled_exchange_events",pendingPeer?.let { model -> JSONArray(model.events().map { e ->
                JSONObject().put("seq",e.seq).put("type",e.type).put("symbol",e.symbol).put("client_id",e.clientId)
                    .put("at",e.timeMs).put("order_id",e.orderId)
            }) } ?: JSONArray())
            .put("r70_source_digests",extendedDigests?.let{JSONObject(it)} ?: JSONObject.NULL)
            .put("r70_model_elapsed_ms",lastModelElapsed)
            .put("r70_committed_boundaries",JSONArray(session?.committedBoundaries().orEmpty()))
            .put("r70_committed_funding",JSONArray(session?.committedFundingTimes().orEmpty())).toString()
        val tmp=File(reportTarget.parentFile,reportTarget.name+".tmp")
        // Progress metadata is small. Final report streams the exact original
        // arrays from disk, avoiding quadratic snapshots and giant strings.
        tmp.bufferedWriter(Charsets.UTF_8).use { writer ->
            if(progress) writer.write(raw) else {
                writer.write(raw.dropLast(1))
                writer.write(",\"snapshots\":");snapshotSpool.writeArray(writer)
                writer.write(",\"requests\":");journal.writeArray(writer)
                writer.write("}")
            }
        }
        check(tmp.renameTo(reportTarget)) { "R71_ATOMIC_REPORT" }
        }
    }

    fun run() {
        check(Build.HARDWARE in setOf("ranchu","goldfish"))
        if(lifecycle) {
            check(wallStart in clockTarget..clockTarget+15_000L) { "R67_DISPOSABLE_EMULATOR_UTC_NOT_ALIGNED" }
            check(observationMs in 1_000L..86_400_000L)
        }
        check(!extendedRuntime || (!lifecycle && tape==null && observationMs==180_000L))
        check(symbols.size==15 && symbols.all { frames.getJSONArray("$it:1h").length()>=500 })
        val cert=HeldCertificate.Builder().commonName("R63 loopback").addSubjectAlternativeName("localhost").build()
        val serverTls=HandshakeCertificates.Builder().heldCertificate(cert).build()
        val clientTls=HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
        val ws=MockWebServer()
        ws.useHttps(serverTls.sslSocketFactory(),false)
        ws.dispatcher=object:Dispatcher() {
            override fun dispatch(request:RecordedRequest):MockResponse {
                val url=request.requestUrl ?: return MockResponse().setResponseCode(400)
                val path=url.encodedPath
                val stream=when(path) {
                    "/market/stream" -> "market"
                    "/public/stream" -> "public"
                    "/private/ws" -> "private"
                    else -> ""
                }
                val valid=when(stream) {
                    "market" -> symbols.all { url.queryParameter("streams").orEmpty().contains(it.lowercase()+"@aggTrade") }
                    "public" -> symbols.all { url.queryParameter("streams").orEmpty().contains(it.lowercase()+"@bookTicker") &&
                        url.queryParameter("streams").orEmpty().contains(it.lowercase()+"@depth@100ms") }
                    "private" -> url.queryParameter("listenKey")==listen && url.queryParameter("events")==FUTURES_USER_STREAM_EVENT_FILTER
                    else -> false
                }
                if(!valid || request.getHeader("Upgrade")?.lowercase()!="websocket") {
                    forbidden.incrementAndGet()
                    return MockResponse().setResponseCode(403)
                }
                if(extendedRuntime && stream=="private" && SystemClock.elapsedRealtime()<extendedPrivateRejectUntil.get()) {
                    extendedPrivateRejected.incrementAndGet()
                    return MockResponse().setResponseCode(503)
                }
                synchronized(lock) { recordRequest(JSONObject().put("method","WS_UPGRADE").put("path",path).put("at",now())) }
                return MockResponse().withWebSocketUpgrade(streamListener(stream))
            }
        }
        ws.start(InetAddress.getByName("127.0.0.1"),0)
        val client=OkHttpClient.Builder().proxy(Proxy.NO_PROXY).dns(object:Dns {
            override fun lookup(hostname:String):List<InetAddress> {
                if(hostname!="localhost") { forbidden.incrementAndGet();throw UnknownHostException("R63 egress denied") }
                return listOf(InetAddress.getByName("127.0.0.1"))
            }
        }).sslSocketFactory(clientTls.sslSocketFactory(),clientTls.trustManager)
            .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
            .connectTimeout(3,TimeUnit.SECONDS).readTimeout(10,TimeUnit.SECONDS).pingInterval(5,TimeUnit.SECONDS)
            .addInterceptor { chain ->
                val r=chain.request()
                val path=r.url.encodedPath
                val p=CoordinatorTestExchange.params(r)
                if(r.url.host=="demo-fstream.binance.com" && r.url.scheme=="https" &&
                    r.method=="GET" && path in setOf("/market/stream","/public/stream","/private/ws")) {
                    // Rewrite only the transport address. The production URL path and
                    // subscription are independently checked in the TLS server dispatcher.
                    return@addInterceptor chain.proceed(r.newBuilder().url(r.url.newBuilder()
                        .host("localhost").port(ws.port).build()).build())
                }
                synchronized(lock) {
                    refreshLifecycle()
                    val row=JSONObject().put("method",r.method).put("path",path).put("at",now())
                        .put("symbol",p["symbol"] ?: JSONObject.NULL)
                        .put("interval",p["interval"] ?: JSONObject.NULL)
                    beginRequest(row)
                    try {
                    val response = run observedResponse@{
                    if(r.url.host!="demo-fapi.binance.com" || r.url.scheme!="https") {
                        forbidden.incrementAndGet()
                        return@observedResponse reply(r,JSONObject().put("msg","host denied"),403)
                    }
                    val signedRoutes=setOf("/fapi/v1/positionSide/dual","/fapi/v3/account","/fapi/v1/accountConfig",
                        "/fapi/v3/positionRisk","/fapi/v1/openOrders","/fapi/v1/openAlgoOrders",
                        "/fapi/v1/income","/fapi/v1/userTrades","/fapi/v1/symbolConfig","/fapi/v1/leverageBracket")
                    if(path=="/fapi/v1/listenKey" && r.method in setOf("POST","PUT") &&
                        r.header("X-MBX-APIKEY")==fakeKey) {
                        row.put("listen_key_control_only",true)
                        return@observedResponse reply(r,JSONObject().put("listenKey",listen))
                    }
                    if(tape!=null && r.method=="POST" && path in setOf("/fapi/v1/marginType","/fapi/v1/leverage")) {
                        val authenticated=signed(r,p)
                        row.put("signature_verified",authenticated).put("isolated_configuration_only",true)
                        if(!authenticated) { forbidden.incrementAndGet();return@observedResponse reply(r,JSONObject().put("msg","HMAC denied"),403) }
                        val symbol=p["symbol"]
                        if(symbol !in symbols) return@observedResponse reply(r,JSONObject().put("code",-1121),400)
                        if(path=="/fapi/v1/marginType") {
                            if(p["marginType"]!="ISOLATED") return@observedResponse reply(r,JSONObject().put("code",-4046),400)
                            return@observedResponse reply(r,JSONObject().put("code",200))
                        }
                        val leverage=p["leverage"]?.toIntOrNull()
                        if(leverage==null || leverage !in 1..125) return@observedResponse reply(r,JSONObject().put("code",-4028),400)
                        val configuredSymbol=checkNotNull(symbol)
                        pendingPeer!!.leverage(configuredSymbol,leverage,now())
                        if(r7) r7Ops.put(JSONObject().put("at",now()).put("route","leverage").put("parameters",JSONObject(mapOf("symbol" to configuredSymbol,"leverage" to leverage.toString()))))
                        modeledLeverage[configuredSymbol]=leverage
                        return@observedResponse reply(r,JSONObject().put("symbol",symbol).put("leverage",leverage).put("maxNotionalValue","1000000"))
                    }
                    if(tape!=null && path=="/fapi/v1/algoOrder" && r.method in setOf("POST","GET","DELETE")) {
                        val authenticated=signed(r,p)
                        row.put("signature_verified",authenticated)
                            .put("order_parameters",JSONObject(p.filterKeys { it in setOf("symbol","side","type","algoType","quantity","triggerPrice","workingType","clientAlgoId","algoId","positionSide","reduceOnly","closePosition","priceProtect","timeInForce") }))
                        if(!authenticated) { forbidden.incrementAndGet();return@observedResponse reply(r,JSONObject().put("msg","HMAC denied"),403) }
                        val result=if(lifecycle) checkNotNull(session).order(r.method,p) else pendingPeer!!.order(r.method,p,now())
                        if(r7 && r.method!="GET") r7Operation("algo",r.method,p,result)
                        flushPrivate()
                        if(result.code!=200 && r.method!="GET") deniedMutations.incrementAndGet()
                        row.put("http_status",result.code).put("order_response",JSONObject(result.body))
                        return@observedResponse reply(r,JSONObject(result.body),result.code)
                    }
                    if(lifecycle && path=="/fapi/v1/order" && r.method in setOf("POST","GET")) {
                        val authenticated=signed(r,p);row.put("signature_verified",authenticated)
                            .put("order_parameters",JSONObject(p.filterKeys{it in setOf("symbol","side","type","quantity","newClientOrderId","origClientOrderId","orderId","reduceOnly","positionSide","newOrderRespType")}))
                        if(!authenticated) { forbidden.incrementAndGet();return@observedResponse reply(r,JSONObject().put("msg","HMAC denied"),403) }
                        val result=checkNotNull(session).standardOrder(r.method,p)
                        if(r7 && r.method!="GET") r7Operation("standard",r.method,p,result)
                        flushPrivate()
                        if(result.code!=200 && r.method!="GET")deniedMutations.incrementAndGet()
                        row.put("http_status",result.code).put("order_response",JSONObject(result.body))
                        return@observedResponse reply(r,JSONObject(result.body),result.code)
                    }
                    if(r.method!="GET") {
                        deniedMutations.incrementAndGet()
                        row.put("rejected",true)
                        if(tape!=null) {
                            val authenticated=signed(r,p)
                            row.put("signature_verified",authenticated)
                            if(!authenticated) forbidden.incrementAndGet()
                            // Sanitize the observation. Never record a signature, credential, or listen key.
                            row.put("order_parameters",JSONObject(p.filterKeys { it in setOf("symbol","side","type","algoType","quantity","triggerPrice","workingType","clientAlgoId","newClientOrderId","reduceOnly","closePosition","leverage","marginType") }))
                        }
                        return@observedResponse reply(r,JSONObject().put("code",-1).put("msg","R63 trading mutation denied"),403)
                    }
                    if(path in signedRoutes || (tape!=null && path in setOf("/fapi/v1/order","/fapi/v1/algoOrder"))) {
                        val ok=signed(r,p)
                        row.put("signature_verified",ok)
                        if(!ok){forbidden.incrementAndGet();return@observedResponse reply(r,JSONObject().put("msg","HMAC denied"),403)}
                        if(tape!=null && path=="/fapi/v1/order")
                            return@observedResponse reply(r,JSONObject().put("code",-2013).put("msg","Order does not exist."),400)
                        if(tape!=null && path=="/fapi/v1/openAlgoOrders") {
                            val data=JSONArray(pendingPeer!!.open(p["symbol"],now()).map{JSONObject(it)})
                            if(lifecycle)row.put("http_status",200).put("projection_response",data)
                            return@observedResponse reply(r,data)
                        }
                        if(tape!=null && path=="/fapi/v3/account") {
                            val data=JSONObject(pendingPeer!!.account(now()))
                            if(lifecycle)row.put("http_status",200).put("projection_response",data)
                            return@observedResponse reply(r,data)
                        }
                        if(tape!=null && !lifecycle && path=="/fapi/v3/positionRisk") {
                            // Explicit zero rows only for modeled never-triggered canceled parents.
                            // The isolated model owns the underlying ledger, not the live exchange.
                            val model=checkNotNull(pendingPeer)
                            val live=model.positions(now())
                            val present=live.map { it.getValue("symbol") }.toSet()
                            val canceled=model.all().filter { it["algoStatus"]=="CANCELED" &&
                                it["actualOrderId"]=="" && it["triggerTime"]==0L &&
                                it["executedQty"].toString().toBigDecimalOrNull()?.signum()==0 }
                                .map { it.getValue("symbol").toString() }.distinct().filter { it !in present }
                            val data=JSONArray(live.map{JSONObject(it)})
                            canceled.forEach { data.put(JSONObject().put("symbol",it).put("positionSide","BOTH").put("positionAmt","0")) }
                            row.put("http_status",200).put("projection_response",data)
                            return@observedResponse reply(r,data)
                        }
                        if(lifecycle) {
                            val model=checkNotNull(pendingPeer)
                            val start=p["startTime"]?.toLongOrNull() ?: 0L
                            val end=minOf(p["endTime"]?.toLongOrNull() ?: now(),now())
                            val limit=(p["limit"]?.toIntOrNull() ?: 1000).coerceIn(1,1000)
                            val projection=when(path) {
                                "/fapi/v3/positionRisk" -> model.positions(now())
                                "/fapi/v1/openOrders" -> emptyList() // synchronous full MARKET only
                                "/fapi/v1/income" -> if(start>end)emptyList() else model.income(start,end).take(limit)
                                "/fapi/v1/userTrades" -> if(start>end)emptyList() else model.trades(p.getValue("symbol"),start,end,p["orderId"]).take(limit)
                                else -> null
                            }
                            if(projection!=null) {
                                val data=JSONArray(projection.map{JSONObject(it)})
                                row.put("http_status",200).put("projection_response",data)
                                return@observedResponse reply(r,data)
                            }
                        }
                        if(path in setOf("/fapi/v1/income","/fapi/v1/userTrades"))
                            return@observedResponse reply(r,JSONArray())
                        if(path=="/fapi/v1/symbolConfig")
                            return@observedResponse reply(r,JSONArray(symbols.filter{p["symbol"]==null||it==p["symbol"]}.map {
                                JSONObject().put("symbol",it).put("marginType","ISOLATED").put("leverage",modeledLeverage[it] ?: 2).put("maxNotionalValue","1000000")
                            }))
                        if(path=="/fapi/v1/leverageBracket")
                            return@observedResponse reply(r,JSONObject().put("symbol",p["symbol"]).put("brackets",
                                JSONArray().put(JSONObject().put("notionalFloor",0).put("notionalCap",1000000).put("initialLeverage",125).put("maintMarginRatio",0.005))))
                        return@observedResponse peer.client.newCall(r).execute()
                    }
                    if(r.header("X-MBX-APIKEY")!=null || p.containsKey("signature")) {
                        forbidden.incrementAndGet()
                        return@observedResponse reply(r,JSONObject().put("msg","unapproved signed route"),403)
                    }
                    val s=p["symbol"]
                    when(path) {
                        "/fapi/v1/time" -> reply(r,JSONObject().put("serverTime",now()))
                        "/fapi/v1/klines" -> {
                            val a=rows(p);row.put("rows",a.length())
                            if(a.length()>0) {
                                row.put("last_close_ms",a.getJSONArray(a.length()-1).getLong(6))
                                if(tape!=null && p["interval"]=="1h" && a.getJSONArray(a.length()-1).getLong(6)>=now()) {
                                    row.put("forming_h1",a.getJSONArray(a.length()-1)).put("observation_source","CLOSED_M5_ONLY")
                                }
                            }
                            reply(r,a)
                        }
                        "/fapi/v1/markPriceKlines" -> {
                            if(!lifecycle || s !in symbols || p["interval"] !in setOf("1m","5m")) {
                                unsupported.incrementAndGet();row.put("unsupported",true)
                                reply(r,JSONObject().put("msg","No authenticated original Mark Price interval"),400)
                            } else {
                                val start=p["startTime"]?.toLongOrNull() ?: Long.MIN_VALUE
                                val end=p["endTime"]?.toLongOrNull() ?: Long.MAX_VALUE
                                val limit=(p["limit"]?.toIntOrNull() ?: 500).coerceIn(1,1500)
                                val original=if(p["interval"]=="1m")checkNotNull(financialTape).markRows(s!!,now())
                                    else checkNotNull(tape).markRows(s!!,now())
                                val visible=original.filter{it.getLong(0) in start..end}
                                row.put("original_interval",p["interval"]).put("source_sha256",
                                    if(p["interval"]=="1m")markSha else tapeSha)
                                reply(r,JSONArray(if(p.containsKey("startTime"))visible.take(limit) else visible.takeLast(limit)))
                            }
                        }
                        "/fapi/v1/ticker/price","/fapi/v2/ticker/price","/fapi/v1/ticker/24hr" ->
                            reply(r,if(s in symbols) ticker(s!!) else JSONArray(symbols.map(::ticker)))
                        "/fapi/v1/ticker/bookTicker" -> reply(r,if(s in symbols) book(s!!) else JSONArray(symbols.map(::book)))
                        "/fapi/v1/depth" -> if(s in symbols) reply(r,snapshotBook(s!!)) else reply(r,JSONObject(),400)
                        "/fapi/v1/premiumIndex" -> {
                            if(s!=null && s !in symbols) reply(r,JSONObject().put("code",-1121),400)
                            else {
                                // The shared transport lock pins the observation for every symbol.
                                val at=row.getLong("at")
                                val quotes=r86PremiumIndexRows(s,symbols) { symbol -> mark(symbol,at) }
                                val payload=if(s==null) JSONArray(quotes.map { JSONObject(it) })
                                    else JSONObject(quotes.single())
                                row.put("projection_response",payload)
                                    .put("quote_observed_at_ms",at)
                                    .put("quote_source",if(tape!=null) "CLOSED_MARK_M5_TAPE" else "MODELED_H1_PROXY")
                                    .put("source_sha256",if(lifecycle) tapeSha else JSONObject.NULL)
                                reply(r,payload)
                            }
                        }
                        "/fapi/v1/exchangeInfo" -> {
                            // Existing modeled metadata is not evidence of live Binance filters.
                            val all=JSONArray()
                            for(sym in symbols) {
                                val model=CoordinatorTestExchange(NativeFuturesCampaignCoordinator.Direction.LONG,sym)
                                if(tape!=null) model.tickOverride=tape.modeledTick(sym,now(),frames.getJSONArray("$sym:1h"))
                                model.client.newCall(r).execute().use { x ->
                                    val info=JSONObject(x.body!!.string()).getJSONArray("symbols").getJSONObject(0)
                                    if(tape!=null) {
                                        // A modeled filter set, explicitly not a historic Binance exchangeInfo snapshot.
                                        val filters=info.getJSONArray("filters")
                                        for(i in 0 until filters.length()) {
                                            val f=filters.getJSONObject(i)
                                            if(f.optString("filterType")=="PRICE_FILTER") f.put("minPrice",model.tickOverride)
                                            if(f.optString("filterType") in setOf("LOT_SIZE","MARKET_LOT_SIZE")) f.put("maxQty","1000000000")
                                        }
                                    }
                                    all.put(info)
                                }
                            }
                            reply(r,JSONObject().put("symbols",all))
                        }
                        else -> { unsupported.incrementAndGet();row.put("unsupported",true);reply(r,JSONObject().put("msg","no original fixture for route"),400) }
                    }
                    }
                    try {
                        R131FinancialResponseReceipt.capture(row, r, response, fakeKey)
                    } catch (failure: Throwable) {
                        // The caller never received this response; close it on evidence failure.
                        runCatching { response.close() }
                        throw failure
                    }
                    response
                    } finally { endRequest() }
                }
            }.build()

        fun command(path:String)=JSONObject(StandaloneRuntime.request(app,"POST",path,"{}"))
        fun health()=JSONObject(StandaloneRuntime.request(app,"GET","/api/v1/health"))
        fun observe(stage:String):JSONObject {
            val h=health()
            val status=StandaloneRuntime.cockpitSnapshot(app,false,null,false).getJSONObject("status")
            val bg=StandaloneRuntime.backgroundSnapshot()
            val row=JSONObject().put("stage",stage).put("elapsed_ms",SystemClock.elapsedRealtime()-elapsedStart)
                .put("health",h).put("daily_risk_baseline_source",status.optString("daily_risk_baseline_source"))
                .put("paused",status.optString("trading_mode")=="PAUSED").put("history_state",status.optString("history_state"))
                .put("h1_ready_symbol_count",status.optInt("h1_ready_symbol_count"))
                .put("daily_entry_halt",status.optJSONObject("daily_entry_halt"))
                .put("daily_loss_pct",status.opt("daily_loss_pct"))
                .put("daily_pnl_usdt",status.opt("daily_pnl_usdt"))
                .put("consecutive_losses_available",status.optBoolean("consecutive_losses_available"))
                .put("scanner_state",status.optString("scanner_state"))
                .put("scanner_error",status.opt("scanner_error"))
                .put("history_last_error",status.opt("history_last_error"))
                .put("running",bg.running).put("worker_alive",bg.workerAlive).put("generation",bg.generation)
                .put("worker_heartbeat",bg.lastWorkerLoopElapsedMs)
            recordSnapshot(row)
            report("IN_PROGRESS")
            return row
        }
        fun await(stage:String,timeout:Long,checkState:(JSONObject)->Boolean):JSONObject {
            val deadline=SystemClock.elapsedRealtime()+timeout
            var latest:JSONObject
            do {
                pulse()
                latest=observe(stage)
                if(checkState(latest)) return latest
                Thread.sleep(2000)
            } while(SystemClock.elapsedRealtime()<deadline)
            return latest
        }
        var primaryFailure: Throwable? = null
        var runtimeStarted = false
        var runtimeStopped = false
        try {
            // Do not touch any readiness or runtime field. Only install the isolated
            // transport before configure() creates the production engine singleton.
            StandaloneRuntime.start(app)
            runtimeStarted = true
            val f=StandaloneRuntime::class.java.getDeclaredField("server").apply{isAccessible=true}
            val server=checkNotNull(f.get(StandaloneRuntime))
            val engine=server.javaClass.getDeclaredField("engine").apply{isAccessible=true}
            val prematureEngine=engine.get(server)
            android.util.Log.i("WB_R7_INIT", "before_transport pid=${android.os.Process.myPid()} elapsed_ns=${SystemClock.elapsedRealtimeNanos()} tid=${android.os.Process.myTid()} application=${app.applicationContext.javaClass.name} engine_present=${prematureEngine!=null} mode=$r7Mode")
            check(engine.get(server) == null)
            val transport=server.javaClass.getDeclaredField("client").apply{isAccessible=true}
            transport.set(server,client)
            check(transport.get(server)===client)
            android.util.Log.i("WB_R7_INIT", "transport_installed pid=${android.os.Process.myPid()} elapsed_ns=${SystemClock.elapsedRealtimeNanos()} tid=${android.os.Process.myTid()}")
            if(r7Restore==null) {
                val configured=StandaloneRuntime.configureCredentials(app,fakeKey,fakeSecret)
                check(configured.optString("validation")=="FUTURES_CREDENTIALS_AND_ONE_WAY_MODE_PASS"){configured.toString()}
            }
            // Same real Android ACTION_START service path used by MainActivity.
            // Instrumentation first pauses entries with the normal operator API.
            // Do not wait on Compose first-draw/permission UI inside instrumentation.
            if(r7Restore==null) check(command("/api/v1/control/pause").optBoolean("paused"))
            val activity=instrumentation.startActivitySync(Intent(app,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            instrumentation.runOnMainSync {
                activity.startForegroundService(Intent(activity,TradingForegroundService::class.java)
                    .setAction(TradingForegroundService.ACTION_START))
            }
            val serviceDeadline=SystemClock.elapsedRealtime()+30_000
            while(!RuntimeServiceState.active && SystemClock.elapsedRealtime()<serviceDeadline) Thread.sleep(200)
            val systemServices=android.os.ParcelFileDescriptor.AutoCloseInputStream(
                instrumentation.uiAutomation.executeShellCommand("dumpsys activity services "+app.packageName)
            ).bufferedReader().use { it.readText() }
            File(app.filesDir,"r63-services-active.txt").writeText(systemServices)
            check(RuntimeServiceState.active && systemServices.contains("TradingForegroundService") &&
                systemServices.contains("isForeground=true")){"Foreground service not observed by Android: "+RuntimeServiceState.lastError}
            recordSnapshot(JSONObject().put("stage","android_service_started").put("active",true).put("system_services",systemServices))
            report("IN_PROGRESS")
            if(r7Restore==null) {
                val start=command("/api/v1/control/start")
                recordSnapshot(JSONObject().put("stage","operator_start").put("result",start))
                report("IN_PROGRESS")
                check(start.optBoolean("started")){start.toString()}
            } else {
                // Cold service autostart reads the persisted operator state.
                recordSnapshot(JSONObject().put("stage","r7_autostart_requested_by_service"))
            }
            instrumentation.runOnMainSync { activity.finish() }
            val first=await(if(r7Restore==null)"paused_runtime_sync" else "r7_restored_runtime_sync",90_000) {
                val x=it.getJSONObject("health")
                it.optBoolean("worker_alive") && x.optBoolean("websocket") && x.optBoolean("public_websocket") &&
                    x.optBoolean("user_stream_connected") && !x.optBoolean("user_stream_sync_required") &&
                    x.optBoolean("history_ready") && it.optString("daily_risk_baseline_source")=="BINANCE_INCOME_USER_TRADES_MARK_PRICE_1M"
            }
            val hh=first.getJSONObject("health")
            check(first.optBoolean("worker_alive") && first.optBoolean("running")){first.toString()}
            check(hh.getJSONObject("android_runtime").optBoolean("foreground_service_active"))
            check(hh.optBoolean("websocket") && hh.optBoolean("public_websocket") && hh.optBoolean("user_stream_connected")){hh.toString()}
            if(r7Restore==null) check(!hh.optBoolean("execution_ready")) // explicit operator pause remains authoritative
            // Separate test-only mode. Remain operator-paused throughout; no resume or financial mutations.
            if(extendedRuntime) {
                val dbFile=app.getDatabasePath("williams_trading_audit.db")
                val account=futuresApiKeyFingerprint(fakeKey)
                fun receipt(payload:String):JSONObject? {
                    check(dbFile.isFile)
                    val fingerprint=privateUserEventFingerprint(payload)
                    return android.database.sqlite.SQLiteDatabase.openDatabase(dbFile.absolutePath,null,
                        android.database.sqlite.SQLiteDatabase.OPEN_READONLY).use { db ->
                        db.rawQuery("SELECT i.event_id,i.status,i.attempt_count,i.processed_at_ms,e.raw_json FROM private_user_event_inbox i JOIN events e ON e.id=i.event_id WHERE i.account_fingerprint=? AND i.event_key=?",arrayOf(account,fingerprint)).use { c ->
                            if(!c.moveToFirst()) null else {
                                val value=JSONObject().put("id",c.getLong(0)).put("status",c.getString(1))
                                    .put("attempts",c.getInt(2)).put("processed_at_ms",c.getLong(3))
                                    .put("raw_matches",c.getString(4)==payload)
                                check(!c.moveToNext()) { "R63_DUPLICATE_INBOX_ROW" }
                                value
                            }
                        }
                    }
                }
                // Read-only observation of the original engine's durable-receipt counter.
                // Do not assign fields or call any event handler directly.
                val nativeEngine=checkNotNull(engine.get(server))
                val receiptGeneration=nativeEngine.javaClass.getDeclaredField("privateEventReceiveGeneration").apply{isAccessible=true}
                    .get(nativeEngine) as java.util.concurrent.atomic.AtomicLong
                fun send(payload:String) {
                    val previous=receiptGeneration.get()
                    check(checkNotNull(connected["private"]).send(payload))
                    val until=SystemClock.elapsedRealtime()+15_000L
                    while(receiptGeneration.get()==previous && SystemClock.elapsedRealtime()<until) Thread.sleep(100L)
                    check(receiptGeneration.get()==previous+1L) { "R63_PRIVATE_RECEIVE_COUNT_MISMATCH" }
                }
                fun event():String = JSONObject().put("e","ACCOUNT_UPDATE").put("E",now()).put("T",now())
                    .put("a",JSONObject().put("m","ORDER").put("B",JSONArray()).put("P",JSONArray())).toString()
                fun awaitProcessed(payload:String):JSONObject {
                    val until=SystemClock.elapsedRealtime()+30_000L
                    do {
                        pulse()
                        val r=receipt(payload)
                        if(r!=null && r.optString("status")=="PROCESSED") {
                            check(r.optBoolean("raw_matches") && r.optInt("attempts")==0 && r.optLong("processed_at_ms")>0)
                            return r
                        }
                        Thread.sleep(250L)
                    } while(SystemClock.elapsedRealtime()<until)
                    error("R63_PRIVATE_EVENT_NOT_PROCESSED")
                }
                fun safeExtended(row:JSONObject):Boolean {
                    val h=row.getJSONObject("health")
                    check(row.optBoolean("worker_alive") && row.optBoolean("running") && row.optBoolean("paused") &&
                        h.has("execution_ready") && !h.optBoolean("execution_ready") &&
                        row.optLong("generation")==first.optLong("generation")) { "R63_EXTENDED_SAFETY_STATE" }
                    return true
                }
                fun healthy(row:JSONObject):Boolean {
                    val h=row.getJSONObject("health")
                    return safeExtended(row) && h.optBoolean("user_stream_connected") &&
                        h.has("user_stream_sync_required") && !h.optBoolean("user_stream_sync_required") && h.optBoolean("history_ready")
                }
                safeExtended(first)
                synchronized(lock) {
                    observationStartElapsed=SystemClock.elapsedRealtime(); observationStartMarket=now()
                    terminationReason="OBSERVING"
                }
                val deadline=checkNotNull(observationStartElapsed)+observationMs
                val before=event(); send(before); val beforeReceipt=awaitProcessed(before)
                check(healthy(await("extended_before_disconnect",30_000L,::healthy)))
                val initialGeneration=health().optLong("user_stream_connection_generation")
                val socket=checkNotNull(connected["private"])
                // Measure the actual observed disconnected interval, not time since requesting close.
                // Reject every private upgrade until the last disconnected sample is recorded.
                extendedPrivateRejectUntil.set(Long.MAX_VALUE)
                check(socket.close(1000,"R63 qualification disconnect"))
                val disconnected=await("extended_disconnect_pending",15_000L) {
                    safeExtended(it) && it.getJSONObject("health").has("user_stream_connected") &&
                        !it.getJSONObject("health").optBoolean("user_stream_connected")
                }
                check(safeExtended(disconnected) && !disconnected.getJSONObject("health").getBoolean("user_stream_connected"))
                var outageFirst:Long?=null
                var outageLast:Long
                do {
                    pulse()
                    val row=observe("extended_private_outage")
                    check(safeExtended(row) && !row.getJSONObject("health").getBoolean("user_stream_connected")) { "R63_PRIVATE_OUTAGE_INTERRUPTED" }
                    outageLast=row.getLong("elapsed_ms")
                    if(outageFirst==null) outageFirst=outageLast
                    if(outageLast-checkNotNull(outageFirst)>=30_000L) break
                    Thread.sleep(500L)
                } while(true)
                val outageObservedMs=outageLast-checkNotNull(outageFirst)
                extendedPrivateRejectUntil.set(0L)
                val disconnectedObserved=true
                val restored=await("extended_private_reconnect",60_000L) {
                    healthy(it) && it.getJSONObject("health").optLong("user_stream_connection_generation")>initialGeneration
                }
                check(healthy(restored))
                val restoredGeneration=restored.getJSONObject("health").optLong("user_stream_connection_generation")
                check(restoredGeneration>initialGeneration)
                val after=event(); check(after!=before); send(after); val afterReceipt=awaitProcessed(after)
                check(beforeReceipt.optLong("id")!=afterReceipt.optLong("id"))
                // Duplicate delivery across a new connection. A durable receipt is not a trade-fill proof.
                val beforeDuplicates=receiptGeneration.get()
                send(before); send(after)
                val afterDuplicates=receiptGeneration.get()
                check(afterDuplicates-beforeDuplicates==2L)
                val duplicate=await("extended_duplicate_resync",30_000L,::healthy)
                check(healthy(duplicate))
                do {
                    pulse()
                    val row=observe("extended_sustained_observation")
                    check(row.optBoolean("running") && row.optBoolean("worker_alive") && row.optBoolean("paused"))
                    check(!row.getJSONObject("health").optBoolean("execution_ready"))
                    check(row.optLong("generation")==first.optLong("generation")) { "R63_WORKER_GENERATION_CHANGED" }
                    if(SystemClock.elapsedRealtime()>=deadline) break
                    Thread.sleep(1000L)
                } while(true)
                check(healthy(await("extended_terminal_resync",30_000L,::healthy)))
                val beforeFinal=checkNotNull(receipt(before)); val afterFinal=checkNotNull(receipt(after))
                check(beforeFinal.toString()==beforeReceipt.toString() && afterFinal.toString()==afterReceipt.toString())
                finishObservation("R63_FULL_HORIZON_OBSERVED")
                check(checkNotNull(observationEndElapsed)-checkNotNull(observationStartElapsed)>=observationMs)
                check(forbidden.get()==0 && deniedMutations.get()==0)
                recordSnapshot(JSONObject().put("stage","r63_extended_receipts")
                    .put("unique_account_events",2).put("duplicate_send_attempts",2)
                    .put("duplicate_durable_receives",afterDuplicates-beforeDuplicates)
                    .put("outage_observed_ms",outageObservedMs).put("private_upgrade_rejections",extendedPrivateRejected.get())
                    .put("disconnected_observed",disconnectedObserved)
                    .put("before",beforeReceipt).put("after",afterReceipt)
                    .put("before_final",beforeFinal).put("after_final",afterFinal)
                    .put("outage_first_elapsed_ms",checkNotNull(outageFirst)).put("outage_last_elapsed_ms",outageLast)
                    .put("initial_generation",initialGeneration).put("restored_generation",restoredGeneration)
                    .put("scope","EXACT_PAYLOAD_INBOX_RECEIPTS_ONLY; no fill or missing exchange event proof"))
                val stop=command("/api/v1/control/shutdown")
                recordSnapshot(JSONObject().put("stage","shutdown").put("result",stop))
                check(stop.optBoolean("stopped")); runtimeStopped=true
                app.stopService(Intent(app,TradingForegroundService::class.java))
                return
            }
            // Close a real private socket; require a new generation and signed resync.
            val generation=hh.optLong("user_stream_connection_generation")
            val second=if(r7Restore==null) {
                connected["private"]?.send(JSONObject().put("e","listenKeyExpired").put("E",now()).toString())
                await("private_stream_reconnect",30_000) {
                    val x=it.getJSONObject("health")
                    x.optLong("user_stream_connection_generation")>generation && x.optBoolean("user_stream_connected") &&
                        !x.optBoolean("user_stream_sync_required")
                }
            } else first
            val ss=second.getJSONObject("health")
            check((r7Restore!=null || ss.optLong("user_stream_connection_generation")>generation) && ss.optBoolean("user_stream_connected") &&
                !ss.optBoolean("user_stream_sync_required"))
            // Resume using normal operator API, only after the actual runtime has
            // proven full history and baseline readiness. Only the isolated R65
            // pending-order model may accept a trading mutation.
            check(ss.optBoolean("history_ready") && second.optString("daily_risk_baseline_source")=="BINANCE_INCOME_USER_TRADES_MARK_PRICE_1M") { second.toString() }
            val scanBeforeResume=StandaloneRuntime.cockpitSnapshot(app,false,null,false).getJSONObject("scanner").optLong("last_scan_at")
            if(r7Restore==null) {
                check(command("/api/v1/control/resume").optBoolean("resumed"))
                val resumed=await("normal_resume_gate",15_000){it.getJSONObject("health").optBoolean("execution_ready")}
                check(resumed.getJSONObject("health").optBoolean("execution_ready")){resumed.toString()}
            } else {
                recordSnapshot(JSONObject().put("stage","r7_restored_autostart_gate").put("observation",second))
            }
            if(r7) {
                val model=checkNotNull(pendingPeer)
                val deadline=SystemClock.elapsedRealtime()+95_000L
                var complete=false
                do {
                    pulse()
                    val scan=StandaloneRuntime.cockpitSnapshot(app,false,null,false).getJSONObject("scanner")
                    if(!scan.optBoolean("scanning") && scan.optLong("last_scan_at")>scanBeforeResume && scan.optInt("symbols_scanned")==15) { complete=true;break }
                    Thread.sleep(1000L)
                } while(SystemClock.elapsedRealtime()<deadline)
                r7Capture("FIRST_AUTONOMOUS_SCAN",complete,model)
                check(complete) { "R7_FIRST_POST_RESUME_SCAN_INCOMPLETE" }
                val stopAt=epoch+if(r7Mode=="checkpoint")300_000L else 600_000L
                check(now()<stopAt) { "R7_STARTUP_EXCEEDED_CHECKPOINT" }
                while(now()<stopAt) { pulse();Thread.sleep(500L) }
                r7Capture("TERMINAL_MARKET_OBSERVATION",true,model)
                check(forbidden.get()==0) { "R7_FORBIDDEN_ROUTE_OR_SIGNATURE" }
                // Persist the test peer and stop the process externally, without a manual close or shutdown.
                synchronized(lock) {
                    val replay=checkNotNull(session);val checkpoint=JSONObject().put("at",now()).put("pid",Process.myPid())
                        .put("source_digests",JSONObject(checkNotNull(extendedDigests).toSortedMap())).put("operations",r7Ops)
                        .put("peer",r7PeerState(model,now())).put("queued",replay.queuedCount())
                        .put("frames_sha256",sha(JSONArray(replay.privateFrames().map{JSONObject(it)}).toString().toByteArray()))
                    val tmp=File(r7Checkpoint.path+".tmp");tmp.writeText(checkpoint.toString());check(tmp.renameTo(r7Checkpoint))
                    terminationReason="R7_BOUNDED_OBSERVATION_ONLY";report("R7_OBSERVED")
                    val ready=File(app.filesDir,"r7-phase-ready.json")
                    val readyTmp=File(ready.path+".tmp");readyTmp.writeText(JSONObject().put("pid",Process.myPid()).put("at",now()).put("mode",r7Mode).toString())
                    check(readyTmp.renameTo(ready))
                    // Host must force-stop this disposable process. The transport lock freezes peer mutations.
                    // No production stop/cancel/order action is invoked by the test at the checkpoint.
                    while(true) Thread.sleep(1000L)
                }
            }
            if(tape!=null) {
                // No scanner refresh command, no direct writer call, no readiness override.
                // Wait for the autonomous worker to finish a NEW scan after normal resume.
                val before=scanBeforeResume
                val deadline=SystemClock.elapsedRealtime()+95_000L
                var complete=false
                do {
                    pulse()
                    val scan=StandaloneRuntime.cockpitSnapshot(app,false,null,false).getJSONObject("scanner")
                    if(!scan.optBoolean("scanning") && scan.optLong("last_scan_at")>before && pendingPeer!!.all().isNotEmpty()) { complete=true;break }
                    Thread.sleep(1000L)
                } while(SystemClock.elapsedRealtime()<deadline)
                val observed=StandaloneRuntime.cockpitSnapshot(app,true,tape.symbol,false)
                recordSnapshot(JSONObject().put("stage","r65_autonomous_scan_observed")
                    .put("new_scan_completed",complete).put("symbol",tape.symbol)
                    .put("scanner",observed.getJSONObject("scanner"))
                    .put("decision_traces",observed.getJSONObject("status").optJSONObject("decision_traces")))
                report("IN_PROGRESS")
                if(!complete) terminationReason="INITIAL_SCAN_OR_ACK_NOT_OBSERVED"
                check(complete){"Autonomous post-resume scan and accepted pending entry were not observed"}
            }
            if(!lifecycle) check(command("/api/v1/control/pause").optBoolean("paused"))
            fun durableIntents():JSONArray {
                // The qualification must not create, migrate or update this database.
                val dbFile=app.getDatabasePath("williams_futures_execution.sqlite")
                check(dbFile.isFile)
                return android.database.sqlite.SQLiteDatabase.openDatabase(dbFile.absolutePath,null,
                    android.database.sqlite.SQLiteDatabase.OPEN_READONLY).use { db ->
                    db.rawQuery("PRAGMA quick_check(1)",null).use { check(it.moveToFirst() && it.getString(0)=="ok") }
                    db.rawQuery("SELECT state_value FROM runtime_state WHERE state_key=?",arrayOf("futures_campaign_intents_v2")).use {
                        if(it.moveToFirst()) JSONArray(it.getString(0)) else JSONArray()
                    }
                }
            }
            if(tape!=null && !lifecycle) {
                val model=checkNotNull(pendingPeer)
                // Wait for durable ACK, never write SQLite or invoke a writer from the test.
                val deadline=SystemClock.elapsedRealtime()+10_000L
                var durable:JSONArray
                do {
                    durable=durableIntents()
                    val accepted=model.all()
                    if(accepted.isNotEmpty() && accepted.all { a -> (0 until durable.length()).any { i ->
                        val d=durable.getJSONObject(i)
                        d.optString("client_id")==a["clientAlgoId"] && d.optString("symbol")==a["symbol"] &&
                            d.optString("entry_dispatch_phase")=="ACKNOWLEDGED_V1" && d.optString("exchange_order_id")==a["algoId"].toString()
                    } }) break
                    Thread.sleep(100)
                } while(SystemClock.elapsedRealtime()<deadline)
                val accepted=model.all()
                check(accepted.isNotEmpty()) { "No autonomous order accepted" }
                for(a in accepted) {
                    val d=(0 until durable.length()).map { durable.getJSONObject(it) }.single { it.optString("client_id")==a["clientAlgoId"] }
                    check(d.optString("entry_dispatch_phase")=="ACKNOWLEDGED_V1" && d.optString("symbol")==a["symbol"] &&
                        d.optString("exchange_order_id")==a["algoId"].toString() && d.optString("signal_id").isNotBlank() &&
                        d.optString("signal_type")!="OPERATOR_FORCED_DIRECTION" &&
                        d.optString("quantity").toBigDecimal().compareTo(a["quantity"].toString().toBigDecimal())==0)
                }
                recordSnapshot(JSONObject().put("stage","r65_durable_acknowledgement").put("intents",durable)
                    .put("exchange_orders",JSONArray(accepted.map { JSONObject(it) })))
                report("IN_PROGRESS")
            }
            if(lifecycle) {
                val model=checkNotNull(pendingPeer)
                // Read-only observation of the normal service. Never invoke a
                // writer, scanner refresh, manual close or pause before proof.
                pulse()
                synchronized(lock) {
                    refreshLifecycle()
                    observationStartElapsed=SystemClock.elapsedRealtime()
                    observationStartMarket=now()
                    terminationReason="OBSERVING"
                    check(checkNotNull(observationStartMarket)+observationMs < checkNotNull(tape).endExclusive) { "R71_OBSERVATION_OUTSIDE_SOURCE" }
                }
                val deadline=R71ObservationControl.deadline(checkNotNull(observationStartElapsed),observationMs)
                val expectedDirection=if(replayCase in setOf("R44-079","R44-125"))"LONG" else "SHORT"
                var lastProgressReport=0L
                val protected=linkedMapOf<String,JSONObject>()
                val closedScan=mutableMapOf<String,Long>()
                var verified:JSONObject?=null
                fun objects(a:JSONArray)=(0 until a.length()).map{a.getJSONObject(it)}
                fun decimal(v:Any?)=v.toString().toBigDecimalOrNull()
                fun exact8(v:Any?,expected:BigDecimal)=decimal(v)?.setScale(8,java.math.RoundingMode.HALF_UP)
                    ?.compareTo(expected.setScale(8,java.math.RoundingMode.HALF_UP))==0
                fun processedFill(orderId:String,symbol:String):Boolean {
                    val dbFile=app.getDatabasePath("williams_trading_audit.db")
                    if(!dbFile.isFile)return false
                    return android.database.sqlite.SQLiteDatabase.openDatabase(dbFile.absolutePath,null,
                        android.database.sqlite.SQLiteDatabase.OPEN_READONLY).use { db ->
                        db.rawQuery("SELECT e.raw_json FROM events e JOIN private_user_event_inbox i ON i.event_id=e.id WHERE i.status='PROCESSED' AND e.event_type='ORDER_TRADE_UPDATE'",null).use { c ->
                            var found=false
                            while(c.moveToNext()) {
                                val o=JSONObject(c.getString(0)).optJSONObject("o") ?: continue
                                if(o.optString("i")==orderId && o.optString("s")==symbol && o.optString("X")=="FILLED")found=true
                            }
                            found
                        }
                    }
                }
                do {
                    pulse()
                    val at=now()
                    val intents=durableIntents()
                    val scan=StandaloneRuntime.cockpitSnapshot(app,false,null,false).getJSONObject("scanner")
                    val scanAt=scan.optLong("last_scan_at")
                    // Read a consistent peer snapshot, along with signed request
                    // evidence, under the same lock as market updates.
                    val observation=synchronized(lock) {
                        val stamp=now()
                        Triple(model.all(),model.positions(stamp),journal.count)
                    }
                    val orders=observation.first;val positions=observation.second;val watermark=observation.third
                    val owners=objects(intents).filter{it.optString("intent_role","ENTRY")=="ENTRY" &&
                        it.optString("direction")==expectedDirection && it.optString("signal_id").isNotBlank() &&
                        it.optString("signal_type")!="OPERATOR_FORCED_DIRECTION"}
                    for(owner in owners) {
                        val id=owner.optString("client_id");val symbol=owner.optString("symbol")
                        val entry=orders.singleOrNull{it["clientAlgoId"]==id && it["symbol"]==symbol && it["workingType"]=="CONTRACT_PRICE"} ?: continue
                        val child=entry["actualOrderId"].toString().takeIf{it.toLongOrNull()?.let{v->v>0}==true} ?: continue
                        if(!processedFill(child,symbol))continue
                        val post=readRequests("/fapi/v1/algoOrder",watermark) { rows -> rows.singleOrNull{it.optBoolean("signature_verified") && it.optString("method")=="POST" &&
                            it.optJSONObject("order_response")?.optString("clientAlgoId")==id} } ?: continue
                        if(post.optJSONObject("order_response")?.optString("algoStatus")!="NEW")continue
                        val stopId=owner.optString("protection_client_id")
                        val proof=readRequests("/fapi/v1/algoOrder",watermark) { rows -> rows.firstOrNull{r->
                            val q=r.optJSONObject("order_response")
                            r.optBoolean("signature_verified") && r.optString("method")=="GET" &&
                                q!=null && q.optString("clientAlgoId")==stopId && q.optString("symbol")==symbol &&
                                q.optString("algoStatus")=="NEW" && q.optString("workingType")=="MARK_PRICE" &&
                                (q.optBoolean("closePosition")||q.optBoolean("reduceOnly")) &&
                                q.optString("side")== (if(expectedDirection=="LONG")"SELL" else "BUY")
                        } }
                        if(owner.optString("campaign_status")=="OPEN_PROTECTED" && owner.optString("protection_status")=="PROTECTED" &&
                            owner.optBoolean("strategy_ownership_verified") && owner.optLong("first_signed_stop_observed_at_ms")>0 &&
                            proof!=null && positions.any{it["symbol"]==symbol && decimal(it["positionAmt"])?.signum()== (if(expectedDirection=="LONG")1 else -1)}) {
                            protected.putIfAbsent(id,JSONObject().put("owner",JSONObject(owner.toString())).put("signed_stop_get",proof)
                                .put("elapsed_ms",SystemClock.elapsedRealtime()-elapsedStart))
                        }
                        if(id !in protected || owner.optString("campaign_status")!="CLOSED_OR_STOPPED" ||
                            owner.optString("trade_journal_status")!="RECORDED" || !owner.optBoolean("net_result_fees_known") ||
                            owner.optString("net_result_source")!="BINANCE_USER_TRADES" || positions.any{it["symbol"]==symbol} ||
                            orders.any{it["symbol"]==symbol && it["algoStatus"]=="NEW"})continue
                        val closedAt=owner.optLong("closed_observed_at_ms")
                        val createdAt=owner.optLong("created_at_ms")
                        if(createdAt<=0 || closedAt<createdAt)continue
                        val ledgerSnapshot=synchronized(lock) {
                            val stamp=now()
                            Triple(model.trades(symbol,createdAt,minOf(stamp,closedAt)),model.income(epoch,stamp),model.account(stamp))
                        }
                        val fills=ledgerSnapshot.first;val income=ledgerSnapshot.second;val account=ledgerSnapshot.third
                        if(fills.size<2 || fills.any{it["commissionAsset"]!="USDT" || !processedFill(it.getValue("orderId").toString(),symbol)})continue
                        val net=fills.sumOf{decimal(it["realizedPnl"])!!-decimal(it["commission"])!!}
                        if(!exact8(owner.opt("verified_net_pnl_usdt"),net) || owner.optInt("net_result_fill_count")!=fills.size)continue
                        val history=objects(JSONArray(StandaloneRuntime.request(app,"GET","/api/v1/trades")))
                            .singleOrNull{it.optString("id")=="FUTURES:$id" && it.optString("status")=="CLOSED"} ?: continue
                        if(!history.optBoolean("pnl_complete") || !exact8(history.opt("net_pnl_usdt"),net))continue
                        val requiredFillIds=fills.map { it["id"].toString() to it["orderId"].toString() }.toMutableSet()
                        readRequests("/fapi/v1/userTrades",watermark) { rows -> rows.filter{it.optBoolean("signature_verified") && it.optString("path")=="/fapi/v1/userTrades"}
                            .flatMap{r->r.optJSONArray("projection_response")?.let(::objects).orEmpty().asSequence()}
                            .takeWhile { requiredFillIds.isNotEmpty() }.forEach { r -> if(r.optString("symbol")==symbol)
                                requiredFillIds.remove(r.optString("id") to r.optString("orderId")) } }
                        if(requiredFillIds.isNotEmpty())continue
                        val signedFlat=readRequests("/fapi/v3/positionRisk",watermark) { rows -> rows.any{r->r.optBoolean("signature_verified") && r.optString("path")=="/fapi/v3/positionRisk" &&
                            r.optLong("at")>=closedAt && r.optJSONArray("projection_response")?.let{a->objects(a).none{it.optString("symbol")==symbol}}==true} }
                        if(!signedFlat)continue
                        val wallet=BigDecimal("10000")+income.sumOf{decimal(it["income"])!!}
                        if(decimal(account["totalWalletBalance"])?.compareTo(wallet)!=0)continue
                        val prior=closedScan.getOrPut(id){scanAt}
                        if(scan.optBoolean("scanning") || scanAt<=prior)continue
                        verified=JSONObject().put("campaign_id",id).put("direction",expectedDirection).put("symbol",symbol)
                            .put("entry",JSONObject(entry)).put("entry_post",post).put("protected",protected.getValue(id))
                            .put("closed_owner",owner).put("history",history).put("fills",JSONArray(fills.map{JSONObject(it)}))
                            .put("income",JSONArray(income.map{JSONObject(it)})).put("account",JSONObject(account))
                            .put("net_decimal",net.toPlainString()).put("next_scan_at",scanAt)
                            .put("scope","bounded core lifecycle; funding, partial fills, STOP25/15 and full acceptance not proven")
                        break
                    }
                    recordSnapshot(JSONObject().put("stage","r67_lifecycle_observation").put("model_ms",at)
                        .put("elapsed_ms",SystemClock.elapsedRealtime()-elapsedStart).put("intents",intents)
                        .put("positions",JSONArray(positions.map{JSONObject(it)})).put("orders",JSONArray(orders.map{JSONObject(it)})))
                    if(verified!=null)break
                    val reportAt=SystemClock.elapsedRealtime()
                    if(extendedDigests==null || reportAt-lastProgressReport>=30_000L) {
                        report("IN_PROGRESS");lastProgressReport=reportAt
                    }
                    Thread.sleep(1000L)
                } while(SystemClock.elapsedRealtime()<deadline)
                pulse()
                finishObservation(if(verified==null) "FULL_HORIZON_NO_CAMPAIGN" else "CORE_CAMPAIGN_OBSERVED")
                if(verified==null) check(R71ObservationControl.horizonReached(checkNotNull(observationStartElapsed),checkNotNull(observationEndElapsed),observationMs))
                recordSnapshot(JSONObject().put("stage","r67_bounded_probe_result").put("proof",verified ?: JSONObject.NULL)
                    .put("core_campaign_observed",verified!=null))
                report("IN_PROGRESS")
                check(verified!=null){"R67_CORE_CAMPAIGN_NOT_OBSERVED; see causal observations"}
                // Only after verified closure and next scan can operator cleanup
                // begin; cleanup is not part of the proof above.
                check(command("/api/v1/control/pause").optBoolean("paused"))
            }
            check(forbidden.get()==0){"Unexpected route or signature"}
            val final=observe("before_shutdown")
            check(final.optBoolean("worker_alive"))
            val stop=command("/api/v1/control/shutdown")
            recordSnapshot(JSONObject().put("stage","shutdown").put("result",stop))
            check(stop.optBoolean("stopped")){stop.toString()}
            runtimeStopped = true
            if(tape!=null && !lifecycle) {
                val model=checkNotNull(pendingPeer)
                check(model.isFlatAndNoOrders()) { "Pending-only exchange is not proven flat/canceled" }
                check(deniedMutations.get()==0) { "Unexpected mutation in pending-only probe" }
                val closed=durableIntents()
                for(a in model.all()) {
                    val id=a["clientAlgoId"]
                    val d=(0 until closed.length()).map { closed.getJSONObject(it) }.single { it.optString("client_id")==id }
                    check(d.optString("campaign_status")=="CLOSED_OR_STOPPED" && d.optString("order_status") in setOf("CANCELED","CANCELLED"))
                    val exact=readRequests("/fapi/v1/algoOrder") { rows -> rows.filter { it.optBoolean("signature_verified") &&
                        it.optJSONObject("order_response")?.optString("clientAlgoId")==id &&
                        it.optJSONObject("order_response")?.optString("algoId")==a["algoId"].toString() }.toList() }
                    check(exact.count { it.optString("method")=="POST" }==1)
                    val canceled=exact.indexOfFirst { it.optString("method")=="DELETE" && it.optJSONObject("order_response")?.optString("algoStatus")=="CANCELED" }
                    check(canceled>0 && exact.take(canceled).any { it.optString("method")=="GET" && it.optJSONObject("order_response")?.optString("algoStatus")=="NEW" })
                    check(exact.drop(canceled+1).any { it.optString("method")=="GET" && it.optJSONObject("order_response")?.optString("algoStatus")=="CANCELED" })
                }
                recordSnapshot(JSONObject().put("stage","r65_terminal_cancel_verified").put("intents",closed)
                    .put("exchange_orders",JSONArray(model.all().map { JSONObject(it) })).put("fills",0))
            }
            app.stopService(Intent(app,TradingForegroundService::class.java))
        } catch(t:Throwable) {
            primaryFailure = t
            firstFailure=t.javaClass.simpleName+": "+(t.message ?: "")
            if(terminationReason !in setOf("FULL_HORIZON_NO_CAMPAIGN","CORE_CAMPAIGN_OBSERVED","INITIAL_SCAN_OR_ACK_NOT_OBSERVED"))finishObservation("TECHNICAL_FAILURE")
            recordSnapshot(JSONObject().put("stage","failure").put("type",t.javaClass.simpleName).put("detail",t.message))
            throw t
        } finally {
            val cleanupFailures = mutableListOf<Throwable>()
            fun cleanup(stage:String, action:()->Unit) {
                try { action() } catch(t:Throwable) {
                    cleanupFailures.add(t)
                    recordSnapshot(JSONObject().put("stage","cleanup_failure").put("operation",stage)
                        .put("type",t.javaClass.simpleName).put("detail",t.message))
                }
            }
            synchronized(socketLifecycle) {
                socketShutdown = true
                connected.clear()
            }
            if (runtimeStarted && !runtimeStopped) {
                cleanup("pause") { command("/api/v1/control/pause") }
                cleanup("runtime_shutdown") {
                    val result = command("/api/v1/control/shutdown")
                    check(result.optBoolean("stopped")) { result.toString() }
                }
            }
            cleanup("service_stop") { app.stopService(Intent(app,TradingForegroundService::class.java)) }
            // Cancel client-owned Calls first. MockWebServer owns server-side TCP sockets;
            // RealWebSocket.cancel() dereferences a client-only Call and is invalid on them.
            cleanup("client_calls") { client.dispatcher.cancelAll() }
            cleanup("server_shutdown") { ws.shutdown() }
            cleanup("client_pool") { client.connectionPool.evictAll() }
            cleanup("client_executor") { client.dispatcher.executorService.shutdown() }
            cleanup("peer_pool") { peer.client.connectionPool.evictAll() }
            cleanup("peer_executor") { peer.client.dispatcher.executorService.shutdown() }
            cleanupResult=if(cleanupFailures.isEmpty()) "COMPLETE" else "FAILED"
            cleanup("report") { report(if(primaryFailure == null && cleanupFailures.isEmpty()) "OBSERVED" else "FAIL") }
            val failure = primaryFailure ?: cleanupFailures.firstOrNull()
            if (failure != null) {
                cleanupFailures.filter { it !== failure }.forEach { failure.addSuppressed(it) }
                if (primaryFailure == null) throw failure
            }
        }
    }
}
