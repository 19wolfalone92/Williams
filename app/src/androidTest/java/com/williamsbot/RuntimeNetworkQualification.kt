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
import java.net.InetAddress
import java.net.Proxy
import java.net.URLEncoder
import java.net.UnknownHostException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * R63 runtime boundary qualification. Real production FGS, NativeEngine,
 * OkHttp WebSocket TLS handshakes and handlers. Only the transport dependency
 * is replaced BEFORE the singleton creates its engine. No readiness, worker,
 * risk, history or stream flags are assigned. Trading mutations fail closed.
 * Quotes/book data are modeled connectivity inputs, not recorded historical ticks.
 * The only exchange time source is an advancing original-history cutoff.
 */
internal class RuntimeNetworkQualification(private val instrumentation: Instrumentation, private val replayCase:String?=null) {
    private val app = instrumentation.targetContext
    private val fakeKey = "R63_SYNTHETIC_OFFLINE_KEY"
    private val fakeSecret = "R63_SYNTHETIC_OFFLINE_SECRET"
    private val listen = "R63_LOCAL_LISTEN"
    private val tape = replayCase?.let { id -> R65CausalMarketTape(JSONObject(File(app.filesDir,"r65-replay-observations.json").readText()).getJSONObject("cases").getJSONObject(id)) }
    private val epoch = tape?.epoch ?: 1732726830000L
    private val elapsedStart = SystemClock.elapsedRealtime()
    private fun now() = epoch + SystemClock.elapsedRealtime() - elapsedStart
    private val symbols = BinanceUsdMFuturesTestnetAdapter.APPROVED_SYMBOLS.toList()
    // Exercise mixed V3 shape: canTrade present, collateral mode absent.
    // The production daily-risk adapter must obtain the mode from signed V1.
    private val peer = CoordinatorTestExchange(NativeFuturesCampaignCoordinator.Direction.LONG)
    private val lock = Any()
    private val modeledLeverage = mutableMapOf<String,Int>()
    private val journal = CopyOnWriteArrayList<JSONObject>()
    private val snapshots = JSONArray()
    private val forbidden = AtomicInteger()
    private val deniedMutations = AtomicInteger()
    private val unsupported = AtomicInteger()
    private val connected = ConcurrentHashMap<String,WebSocket>()
    private val socketLifecycle = Any()
    private var socketShutdown = false
    private val connects = ConcurrentHashMap<String,AtomicInteger>()
    private val frames = JSONObject(File(app.filesDir,"r63-original-history.json").readText())
    private val reportFile = File(app.filesDir,if(replayCase==null) "r63-runtime.json" else "r65-$replayCase.json")
    private val prices = symbols.associateWith { s ->
        val a = frames.getJSONArray("$s:1h")
        a.getJSONArray(a.length()-1).getString(4)
    }
    private fun price(s:String)=tape?.price(s,now()) ?: prices.getValue(s)
    private fun mark(s:String)=tape?.price(s,now(),true) ?: prices.getValue(s)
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
        val valid=(0 until a.length()).map { a.getJSONArray(it) }
            .filter { it.getLong(0) in start..end && it.getLong(6)<now() }.toMutableList()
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
    private fun pulse() {
        for(s in symbols) {
            connected["market"]?.send(envelope(JSONObject().put("e","aggTrade").put("s",s)
                .put("p",price(s)).put("q","0.001").put("m",false).put("T",now())))
            connected["public"]?.send(envelope(JSONObject().put("e","bookTicker").put("s",s)
                .put("b",price(s)).put("a",price(s)).put("B","1").put("A","1").put("E",now())))
        }
    }

    private fun report(status:String) {
        reportFile.writeText(JSONObject().put("status",status).put("api",Build.VERSION.SDK_INT)
            .put("pid",Process.myPid()).put("version",BuildConfig.VERSION_NAME)
            .put("scope",if(tape==null) "Actual foreground service, worker, TLS WebSocket and signed REST; mutations denied; not automatic campaign qualification" else "R65 actual automatic scanner/admission observation with causal closed-M5 tape; all trade mutations denied; no fills or full campaign proof")
            .put("case_id",replayCase ?: JSONObject.NULL)
            .put("historical_clock_start_ms",epoch).put("elapsed_ms",SystemClock.elapsedRealtime()-elapsedStart)
            .put("snapshots",snapshots).put("requests",JSONArray(journal.toList()))
            .put("connections",JSONObject(connects.mapValues { it.value.get() }))
            .put("forbidden",forbidden.get()).put("denied_mutations",deniedMutations.get())
            .put("unsupported_public_reads",unsupported.get()).toString())
    }

    fun run() {
        check(Build.HARDWARE in setOf("ranchu","goldfish"))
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
                journal.add(JSONObject().put("method","WS_UPGRADE").put("path",path).put("at",now()))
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
                    val row=JSONObject().put("method",r.method).put("path",path).put("at",now())
                        .put("symbol",p["symbol"] ?: JSONObject.NULL)
                        .put("interval",p["interval"] ?: JSONObject.NULL)
                    journal.add(row)
                    if(r.url.host!="demo-fapi.binance.com" || r.url.scheme!="https") {
                        forbidden.incrementAndGet()
                        return@synchronized reply(r,JSONObject().put("msg","host denied"),403)
                    }
                    val signedRoutes=setOf("/fapi/v1/positionSide/dual","/fapi/v3/account","/fapi/v1/accountConfig",
                        "/fapi/v3/positionRisk","/fapi/v1/openOrders","/fapi/v1/openAlgoOrders",
                        "/fapi/v1/income","/fapi/v1/userTrades","/fapi/v1/symbolConfig","/fapi/v1/leverageBracket")
                    if(path=="/fapi/v1/listenKey" && r.method in setOf("POST","PUT") &&
                        r.header("X-MBX-APIKEY")==fakeKey) {
                        row.put("listen_key_control_only",true)
                        return@synchronized reply(r,JSONObject().put("listenKey",listen))
                    }
                    if(tape!=null && r.method=="POST" && path in setOf("/fapi/v1/marginType","/fapi/v1/leverage")) {
                        val authenticated=signed(r,p)
                        row.put("signature_verified",authenticated).put("isolated_configuration_only",true)
                        if(!authenticated) { forbidden.incrementAndGet();return@synchronized reply(r,JSONObject().put("msg","HMAC denied"),403) }
                        val symbol=p["symbol"]
                        if(symbol !in symbols) return@synchronized reply(r,JSONObject().put("code",-1121),400)
                        if(path=="/fapi/v1/marginType") {
                            if(p["marginType"]!="ISOLATED") return@synchronized reply(r,JSONObject().put("code",-4046),400)
                            return@synchronized reply(r,JSONObject().put("code",200))
                        }
                        val leverage=p["leverage"]?.toIntOrNull()
                        if(leverage==null || leverage !in 1..125) return@synchronized reply(r,JSONObject().put("code",-4028),400)
                        modeledLeverage[symbol!!]=leverage
                        return@synchronized reply(r,JSONObject().put("symbol",symbol).put("leverage",leverage).put("maxNotionalValue","1000000"))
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
                        return@synchronized reply(r,JSONObject().put("code",-1).put("msg","R63 trading mutation denied"),403)
                    }
                    if(path in signedRoutes || (tape!=null && path in setOf("/fapi/v1/order","/fapi/v1/algoOrder"))) {
                        val ok=signed(r,p)
                        row.put("signature_verified",ok)
                        if(!ok){forbidden.incrementAndGet();return@synchronized reply(r,JSONObject().put("msg","HMAC denied"),403)}
                        if(tape!=null && path in setOf("/fapi/v1/order","/fapi/v1/algoOrder"))
                            return@synchronized reply(r,JSONObject().put("code",-2013).put("msg","Order does not exist."),400)
                        if(path in setOf("/fapi/v1/income","/fapi/v1/userTrades"))
                            return@synchronized reply(r,JSONArray())
                        if(path=="/fapi/v1/symbolConfig")
                            return@synchronized reply(r,JSONArray(symbols.filter{p["symbol"]==null||it==p["symbol"]}.map {
                                JSONObject().put("symbol",it).put("marginType","ISOLATED").put("leverage",modeledLeverage[it] ?: 2).put("maxNotionalValue","1000000")
                            }))
                        if(path=="/fapi/v1/leverageBracket")
                            return@synchronized reply(r,JSONObject().put("symbol",p["symbol"]).put("brackets",
                                JSONArray().put(JSONObject().put("notionalFloor",0).put("notionalCap",1000000).put("initialLeverage",125).put("maintMarginRatio",0.005))))
                        return@synchronized peer.client.newCall(r).execute()
                    }
                    if(r.header("X-MBX-APIKEY")!=null || p.containsKey("signature")) {
                        forbidden.incrementAndGet()
                        return@synchronized reply(r,JSONObject().put("msg","unapproved signed route"),403)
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
                        "/fapi/v1/ticker/price","/fapi/v2/ticker/price","/fapi/v1/ticker/24hr" ->
                            reply(r,if(s in symbols) ticker(s!!) else JSONArray(symbols.map(::ticker)))
                        "/fapi/v1/ticker/bookTicker" -> reply(r,if(s in symbols) book(s!!) else JSONArray(symbols.map(::book)))
                        "/fapi/v1/depth" -> if(s in symbols) reply(r,snapshotBook(s!!)) else reply(r,JSONObject(),400)
                        "/fapi/v1/premiumIndex" -> if(s in symbols) reply(r,JSONObject().put("symbol",s).put("markPrice",mark(s!!))) else reply(r,JSONArray())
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
            snapshots.put(row)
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
            check(engine.get(server)==null)
            val transport=server.javaClass.getDeclaredField("client").apply{isAccessible=true}
            transport.set(server,client)
            check(transport.get(server)===client)
            val configured=StandaloneRuntime.configureCredentials(app,fakeKey,fakeSecret)
            check(configured.optString("validation")=="FUTURES_CREDENTIALS_AND_ONE_WAY_MODE_PASS"){configured.toString()}
            // Same real Android ACTION_START service path used by MainActivity.
            // Instrumentation first pauses entries with the normal operator API.
            // Do not wait on Compose first-draw/permission UI inside instrumentation.
            check(command("/api/v1/control/pause").optBoolean("paused"))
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
            snapshots.put(JSONObject().put("stage","android_service_started").put("active",true).put("system_services",systemServices))
            report("IN_PROGRESS")
            val start=command("/api/v1/control/start")
            snapshots.put(JSONObject().put("stage","operator_start").put("result",start))
            report("IN_PROGRESS")
            check(start.optBoolean("started")){start.toString()}
            instrumentation.runOnMainSync { activity.finish() }
            val first=await("paused_runtime_sync",90_000) {
                val x=it.getJSONObject("health")
                it.optBoolean("worker_alive") && x.optBoolean("websocket") && x.optBoolean("public_websocket") &&
                    x.optBoolean("user_stream_connected") && !x.optBoolean("user_stream_sync_required") &&
                    x.optBoolean("history_ready") && it.optString("daily_risk_baseline_source")=="BINANCE_INCOME_USER_TRADES_MARK_PRICE_1M"
            }
            val hh=first.getJSONObject("health")
            check(first.optBoolean("worker_alive") && first.optBoolean("running")){first.toString()}
            check(hh.getJSONObject("android_runtime").optBoolean("foreground_service_active"))
            check(hh.optBoolean("websocket") && hh.optBoolean("public_websocket") && hh.optBoolean("user_stream_connected")){hh.toString()}
            check(!hh.optBoolean("execution_ready")) // explicit operator pause remains authoritative
            // Close a real private socket; require a new generation and signed resync.
            val generation=hh.optLong("user_stream_connection_generation")
            connected["private"]?.send(JSONObject().put("e","listenKeyExpired").put("E",now()).toString())
            val second=await("private_stream_reconnect",30_000) {
                val x=it.getJSONObject("health")
                x.optLong("user_stream_connection_generation")>generation && x.optBoolean("user_stream_connected") &&
                    !x.optBoolean("user_stream_sync_required")
            }
            val ss=second.getJSONObject("health")
            check(ss.optLong("user_stream_connection_generation")>generation && ss.optBoolean("user_stream_connected") &&
                !ss.optBoolean("user_stream_sync_required"))
            // Resume using normal operator API, only after the actual runtime has
            // proven full history and baseline readiness. No mutation is accepted.
            check(ss.optBoolean("history_ready") && second.optString("daily_risk_baseline_source")=="BINANCE_INCOME_USER_TRADES_MARK_PRICE_1M") { second.toString() }
            check(command("/api/v1/control/resume").optBoolean("resumed"))
            val resumed=await("normal_resume_gate",15_000){it.getJSONObject("health").optBoolean("execution_ready")}
            check(resumed.getJSONObject("health").optBoolean("execution_ready")){resumed.toString()}
            if(tape!=null) {
                // No scanner refresh command, no direct writer call, no readiness override.
                // Wait for the autonomous worker to finish a NEW scan after normal resume.
                val before=StandaloneRuntime.cockpitSnapshot(app,false,null,false).getJSONObject("scanner").optLong("last_scan_at")
                val deadline=SystemClock.elapsedRealtime()+95_000L
                var complete=false
                do {
                    pulse()
                    val scan=StandaloneRuntime.cockpitSnapshot(app,false,null,false).getJSONObject("scanner")
                    if(!scan.optBoolean("scanning") && scan.optLong("last_scan_at")>before) { complete=true;break }
                    Thread.sleep(1000L)
                } while(SystemClock.elapsedRealtime()<deadline)
                val observed=StandaloneRuntime.cockpitSnapshot(app,true,tape.symbol,false)
                snapshots.put(JSONObject().put("stage","r65_autonomous_scan_observed")
                    .put("new_scan_completed",complete).put("symbol",tape.symbol)
                    .put("scanner",observed.getJSONObject("scanner"))
                    .put("decision_traces",observed.getJSONObject("status").optJSONObject("decision_traces")))
                report("IN_PROGRESS")
                check(complete){"Autonomous post-resume scan was not observed"}
            }
            check(command("/api/v1/control/pause").optBoolean("paused"))
            check(forbidden.get()==0){"Unexpected route or signature"}
            val final=observe("before_shutdown")
            check(final.optBoolean("worker_alive"))
            val stop=command("/api/v1/control/shutdown")
            snapshots.put(JSONObject().put("stage","shutdown").put("result",stop))
            check(stop.optBoolean("stopped")){stop.toString()}
            runtimeStopped = true
            app.stopService(Intent(app,TradingForegroundService::class.java))
        } catch(t:Throwable) {
            primaryFailure = t
            snapshots.put(JSONObject().put("stage","failure").put("type",t.javaClass.simpleName).put("detail",t.message))
            throw t
        } finally {
            val cleanupFailures = mutableListOf<Throwable>()
            fun cleanup(stage:String, action:()->Unit) {
                try { action() } catch(t:Throwable) {
                    cleanupFailures.add(t)
                    snapshots.put(JSONObject().put("stage","cleanup_failure").put("operation",stage)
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
            cleanup("report") { report(if(primaryFailure == null && cleanupFailures.isEmpty()) "OBSERVED" else "FAIL") }
            val failure = primaryFailure ?: cleanupFailures.firstOrNull()
            if (failure != null) {
                cleanupFailures.filter { it !== failure }.forEach { failure.addSuppressed(it) }
                if (primaryFailure == null) throw failure
            }
        }
    }
}
