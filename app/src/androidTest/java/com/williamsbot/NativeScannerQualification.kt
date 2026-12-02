package com.williamsbot

import android.content.Context
import android.os.Process
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.MediaType.Companion.toMediaType
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

/**
 * Actual NativeEngine scanner, not a second scanner.
 *
 * The host clears a disposable app installation before each historical case.
 * The only external dependency is a GET-only historical transport. The
 * scheduler itself is not under test: invoke its private synchronous scan
 * entrypoint after setting the read-only running condition and a one-symbol
 * preselection. All production history, indicator, signal, context, lifecycle,
 * SQLite and scanner-completion code is unchanged. Paused/no credentials is
 * deliberate: the historical dataset does not establish a signed account,
 * executable tick/quote, or final risk admission.
 */
internal class NativeScannerQualification(private val app: Context) {
    private val fixture = JSONObject(File(app.filesDir, "r60-case.json").readText())
    private val symbol = fixture.getString("symbol")
    private val cutoff = fixture.getLong("cutoff_ms")
    private val frames = fixture.getJSONObject("frames")
    private val h1 = frames.getJSONArray("1h")
    private val requests = Collections.synchronizedList(mutableListOf<JSONObject>())
    private val forbidden = AtomicInteger()
    private val h1Calls = AtomicInteger()
    private val recoverShort = fixture.optBoolean("recover_short")
    private val price = h1.getJSONArray(h1.length()-1).getString(4)

    private fun rows(frame: String): List<JSONArray> {
        val a = frames.optJSONArray(frame) ?: JSONArray()
        return (0 until a.length()).map { a.getJSONArray(it) }
    }
    private fun asCandles(frame: String): List<MarketHistoryStore.Candle> =
        rows(frame).map { r ->
            check(r.getLong(6) < cutoff)
            MarketHistoryStore.Candle(r.getLong(0),r.getDouble(1),r.getDouble(2),
                r.getDouble(3),r.getDouble(4),r.getDouble(5),r.getLong(6))
        }

    private fun offlineClient() = OkHttpClient.Builder()
        .retryOnConnectionFailure(false)
        .addInterceptor { chain ->
            val req = chain.request()
            val url = req.url
            val path = url.encodedPath
            val requestedSymbol = url.queryParameter("symbol")
            val allowed = req.method == "GET" && url.host == "demo-fapi.binance.com" &&
                url.queryParameter("signature") == null && req.header("X-MBX-APIKEY") == null &&
                path in setOf("/fapi/v1/time","/fapi/v1/klines","/fapi/v1/exchangeInfo",
                    "/fapi/v1/ticker/price","/fapi/v1/ticker/24hr","/fapi/v1/ticker/bookTicker")
            if (!allowed) forbidden.incrementAndGet()
            var code = if (allowed) 200 else 403
            val body: String = if (!allowed) "{\"code\":-1,\"msg\":\"OFFLINE_READ_ONLY\"}"
            else when(path) {
                "/fapi/v1/time" -> JSONObject().put("serverTime",cutoff+2000L).toString()
                "/fapi/v1/ticker/price" -> when(requestedSymbol) {
                    null -> JSONArray().put(JSONObject().put("symbol",symbol).put("price",price)).toString()
                    symbol -> JSONObject().put("symbol",symbol).put("price",price).toString()
                    else -> { code=404; "{}" }
                }
                "/fapi/v1/ticker/24hr", "/fapi/v1/ticker/bookTicker" -> "[]"
                "/fapi/v1/exchangeInfo" -> JSONObject().put("symbols",JSONArray().put(
                    JSONObject().put("symbol",symbol).put("status","TRADING").put("filters",JSONArray()
                        .put(JSONObject().put("filterType","PRICE_FILTER").put("tickSize",fixture.getString("inferred_tick")))
                        .put(JSONObject().put("filterType","LOT_SIZE").put("stepSize","0.001").put("minQty","0.001"))))).toString()
                "/fapi/v1/klines" -> {
                    val frame = url.queryParameter("interval").orEmpty()
                    val limit = url.queryParameter("limit")?.toIntOrNull() ?: 0
                    if(requestedSymbol!=symbol || limit !in 1..1500) { code=404; "[]" }
                    else {
                        val start=url.queryParameter("startTime")?.toLongOrNull() ?: Long.MIN_VALUE
                        val end=url.queryParameter("endTime")?.toLongOrNull() ?: Long.MAX_VALUE
                        var source=rows(frame).filter { it.getLong(0)>=start && it.getLong(0)<=end && it.getLong(6)<cutoff }
                        if(frame=="1h" && h1Calls.incrementAndGet()==1 && recoverShort) source=source.takeLast(499)
                        val selected=if(start==Long.MIN_VALUE) source.takeLast(limit) else source.take(limit)
                        JSONArray(selected).toString()
                    }
                }
                else -> { code=404; "{}" }
            }
            requests.add(JSONObject().put("method",req.method).put("path",path)
                .put("symbol",requestedSymbol ?: JSONObject.NULL)
                .put("frame",url.queryParameter("interval") ?: JSONObject.NULL)
                .put("limit",url.queryParameter("limit") ?: JSONObject.NULL)
                .put("code",code).put("response_bytes",body.length))
            // Never call chain.proceed, including for unexpected routes.
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(code)
                .message("R60 historical fixture")
                .body(body.toResponseBody("application/json".toMediaType())).build()
        }.build()

    fun run(): JSONObject {
        check(h1.length()==501)
        check(h1.getJSONArray(h1.length()-1).getLong(6)+1L==cutoff)
        val prefs=app.getSharedPreferences("r60_historical_read_only",Context.MODE_PRIVATE)
        check(prefs.getString("api_key","").isNullOrEmpty() && prefs.getString("api_secret","").isNullOrEmpty())
        check(prefs.edit().putBoolean("operator_entries_paused",true).commit())
        val store=FuturesExecutionStore(app,"r60_native_integration.sqlite")
        // Real production history store. Context is initialized from its original
        // closed series; H1 deliberately arrives through the production REST loader.
        MarketHistoryStore(app).use { history ->
            frames.keys().asSequence().filter { it!="1h" }.forEach { frame ->
                history.upsertBatch(symbol,frame,asCandles(frame))
            }
        }
        val http=offlineClient()
        val type=Class.forName("com.williamsbot.NativeEngine")
        val constructor=type.getDeclaredConstructor(Context::class.java,
            android.content.SharedPreferences::class.java,OkHttpClient::class.java,FuturesExecutionStore::class.java)
        constructor.isAccessible=true
        val engine=constructor.newInstance(app,prefs,http,store)
        fun field(name:String,value:Any) {
            type.getDeclaredField(name).apply { isAccessible=true; set(engine,value) }
        }
        fun state(name:String):JSONObject? = store.readState(name)?.let { JSONObject(it) }
        field("running",true)
        field("paused",true)
        field("cachedScanUniverse",Triple(listOf(symbol),emptyMap<String,Double>(),emptyMap<String,Double>()))
        field("scanUniverseCacheAtMs",System.currentTimeMillis())
        val start=System.nanoTime()
        type.getDeclaredMethod("performScan").apply { isAccessible=true }.invoke(engine)
        val elapsed=(System.nanoTime()-start)/1_000_000L
        val scan=type.getDeclaredMethod("scanner",Boolean::class.javaPrimitiveType!!)
            .apply { isAccessible=true }.invoke(engine,false) as JSONObject
        val candidates=scan.getJSONArray("candidates")
        val funnel=state("decision_h1_entry_funnel_"+symbol)
        val lifecycle=state("decision_h1_parent_lifecycle_"+symbol)
        val preflight=state("decision_runtime_"+symbol)
        val rawJournal=store.readState("futures_campaign_intents_v2") ?: "[]"
        val revision=store.readVersionedState("futures_campaign_intents_v2").revision
        val history=MarketHistoryStore(app).use { it.loadRecentSnapshot(symbol,"1h",502) }
        val observed=scan.optInt("symbols_scanned")==1 && candidates.length()==1 &&
            candidates.getJSONObject(0).optString("symbol")==symbol &&
            funnel?.optLong("as_of_close_ms")==cutoff &&
            lifecycle!=null && history.continuous && history.candles.size>=500 &&
            history.candles.last().closeTime+1L==cutoff
        val safe=forbidden.get()==0 && JSONArray(rawJournal).length()==0 &&
            preflight?.optJSONObject("outcome")?.optBoolean("accepted",true)==false
        val recovered=!recoverShort || h1Calls.get()>=2
        val report=JSONObject().put("case_id",fixture.getString("case_id")).put("symbol",symbol)
            .put("cutoff_ms",cutoff).put("input_sha256",fixture.getString("input_sha256"))
            .put("pid",Process.myPid()).put("version",BuildConfig.VERSION_NAME)
            .put("elapsed_ms",elapsed).put("scanner",scan)
            .put("funnel",funnel ?: JSONObject.NULL).put("lifecycle",lifecycle ?: JSONObject.NULL)
            .put("runtime_preflight",preflight ?: JSONObject.NULL)
            .put("intent_revision",revision ?: JSONObject.NULL).put("intent_journal",JSONArray(rawJournal))
            .put("history_rows",history.candles.size).put("history_revision",history.revision)
            .put("history_fingerprint",history.fingerprint)
            .put("history_continuous",history.continuous).put("h1_requests",h1Calls.get())
            .put("recover_short",recoverShort).put("forbidden_requests",forbidden.get())
            .put("requests",synchronized(requests) { JSONArray(requests.toList()) })
            .put("scope","NativeEngine.performScan / performCampaignScan / actual SQLite; paused, no signed account; inferred tick and last-close price proxy; one-symbol historical preselection; not final admission")
            .put("status",if(observed && safe && recovered) "SCANNER_PATH_OBSERVED" else "FAIL")
        File(app.filesDir,"r60-result.json").writeText(report.toString())
        check(observed && safe && recovered) { "Native scanner observation failed: " +
            "observed=$observed safe=$safe recovery=$recovered state="+scan.optString("scanner_state")+
            " error="+scan.optJSONObject("scanner_symbol_errors") }
        return report
    }
}
