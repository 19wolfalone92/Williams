package com.williamsbot

import android.content.Context
import android.os.Build
import android.os.Process
import okhttp3.Dns
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.URLEncoder
import java.net.UnknownHostException
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** Actual NativeEngine.recover -> durable Execution Door -> coordinator -> signed REST.
 * Uses the existing shared exchange peer, strictly read-only in this first slice.
 * Does not start streams, set READY, submit entries or certify full admission.
 */
internal class NativeReconciliationQualification(private val app: Context) {
    private val fakeKey = "R61_OFFLINE_FIXTURE_KEY"
    private val fakeSecret = "R61_OFFLINE_FIXTURE_SECRET"
    private val peer = CoordinatorTestExchange(NativeFuturesCampaignCoordinator.Direction.LONG)
    private val lock = Any()
    private val journal = mutableListOf<JSONObject>()
    private val results = JSONArray()
    private var scenario = "initial"
    private var fault = 0
    private var remaining = 0
    private var forbidden = 0
    private lateinit var store: FuturesExecutionStore

    private fun response(request: okhttp3.Request, code: Int, body: String): Response =
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code)
            .message("offline qualification").header("Retry-After", "1")
            .body(body.toResponseBody("application/json".toMediaType())).build()

    private fun signatureValid(request: okhttp3.Request): Boolean {
        val p = CoordinatorTestExchange.params(request)
        val timestamp = p["timestamp"]?.toLongOrNull() ?: return false
        val window = p["recvWindow"]?.toLongOrNull() ?: return false
        if (window !in 1L..10000L || kotlin.math.abs(System.currentTimeMillis() - timestamp) > window) return false
        val query = p.filterKeys { it != "signature" }.entries.joinToString("&") {
            "${it.key}=${URLEncoder.encode(it.value, "UTF-8")}"
        }
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(fakeSecret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        val expected = mac.doFinal(query.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 255) }
        return request.header("X-MBX-APIKEY") == fakeKey && MessageDigest.isEqual(
            expected.toByteArray(Charsets.UTF_8), p["signature"].orEmpty().toByteArray(Charsets.UTF_8))
    }

    private fun client(): OkHttpClient = peer.client.newBuilder().apply {
        proxy(Proxy.NO_PROXY)
        dns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> =
                throw UnknownHostException("R61 network forbidden")
        })
        retryOnConnectionFailure(false)
        interceptors().add(0, Interceptor { chain -> synchronized(lock) {
            val r = chain.request()
            val path = r.url.encodedPath
            val public = path in setOf("/fapi/v1/time", "/fapi/v1/ticker/price")
            val signed = path in setOf("/fapi/v1/positionSide/dual", "/fapi/v3/account",
                "/fapi/v1/accountConfig", "/fapi/v3/positionRisk", "/fapi/v1/openOrders", "/fapi/v1/openAlgoOrders")
            val valid = r.method == "GET" && r.url.host == "demo-fapi.binance.com" &&
                ((public && r.header("X-MBX-APIKEY") == null && r.url.queryParameter("signature") == null) ||
                    (signed && signatureValid(r)))
            val row = JSONObject().put("scenario", scenario).put("method", r.method).put("path", path)
                .put("time_ms", System.currentTimeMillis()).put("signature_verified", signed && valid)
                .put("door", store.readState("execution_gate_purpose") ?: "")
            journal.add(row)
            if (!valid) {
                forbidden++
                row.put("http", 403)
                response(r, 403, "{\"code\":-1,\"msg\":\"R61_OFFLINE_FORBIDDEN\"}")
            } else if (path == "/fapi/v3/positionRisk" && remaining > 0) {
                remaining--
                row.put("fault", fault)
                if (fault == -1) throw IOException("R61 injected transport loss")
                row.put("http", fault)
                response(r, fault, "{\"code\":-1000,\"msg\":\"R61 injected HTTP failure\"}")
            } else {
                val result = if (path == "/fapi/v1/ticker/price") {
                    response(r, 200, JSONArray(BinanceUsdMFuturesTestnetAdapter.APPROVED_SYMBOLS.map {
                        JSONObject().put("symbol", it).put("price", "100")
                    }).toString())
                } else chain.proceed(r) // Next interceptor is the existing offline peer; never the network.
                row.put("http", result.code)
                result
            }
        } })
    }.build()

    fun run(): JSONObject {
        check(Build.HARDWARE in setOf("ranchu", "goldfish")) { "Disposable emulator required" }
        val prefs = app.getSharedPreferences("r61_reconciliation_fixture", Context.MODE_PRIVATE)
        check(prefs.edit().clear().putString("api_key", fakeKey).putString("api_secret", fakeSecret)
            .putBoolean("operator_entries_paused", true).commit())
        val db = "r61_reconciliation_fixture.db"
        app.deleteDatabase(db)
        store = FuturesExecutionStore(app, db)
        val type = Class.forName("com.williamsbot.NativeEngine")
        val engine = type.getDeclaredConstructor(Context::class.java, android.content.SharedPreferences::class.java,
            OkHttpClient::class.java, FuturesExecutionStore::class.java).apply { isAccessible = true }
            .newInstance(app, prefs, client(), store)
        val recover = type.getDeclaredMethod("recover").apply { isAccessible = true }
        val entryReady = type.getDeclaredMethod("executionReady").apply { isAccessible = true }
        val reportFile = File(app.filesDir, "r61-reconciliation.json")
        fun report() = JSONObject().put("version", BuildConfig.VERSION_NAME).put("pid", Process.myPid())
            .put("scope", "NativeEngine.recover, production Door and SQLite, signed deterministic GET only; runtime stopped, no final admission")
            .put("cases", results).put("forbidden", forbidden)
            .put("requests", synchronized(lock) { JSONArray(journal.map { JSONObject(it.toString()) }) })
        fun runCase(name: String, expectReady: Boolean, setup: () -> Unit = {}) {
            synchronized(lock) { scenario = name; setup() }
            val begin = System.nanoTime()
            val actual = recover.invoke(engine) as JSONObject
            val lease = store.readState("execution_gate_purpose").orEmpty()
            val latch = store.readState("reconcile_required")
            val intentCount = JSONArray(store.readState("futures_campaign_intents_v2") ?: "[]").length()
            val runtimeReady = entryReady.invoke(engine) as Boolean
            val scoped = synchronized(lock) { journal.filter { it.optString("scenario") == name } }
            val doorReads = scoped.filter { it.optString("door") == "RECOVERY_RECONCILIATION" && it.optBoolean("signature_verified") }
            val paths = doorReads.map { it.optString("path") }.toSet()
            val complete = !expectReady || paths.containsAll(setOf("/fapi/v3/account", "/fapi/v3/positionRisk",
                "/fapi/v1/openOrders", "/fapi/v1/openAlgoOrders"))
            val pass = actual.optBoolean("recovered") == expectReady &&
                actual.optBoolean("execution_enabled") == expectReady &&
                (actual.optString("state") == "READY") == expectReady && latch == (!expectReady).toString() &&
                lease.isEmpty() && intentCount == 0 && !runtimeReady && complete &&
                doorReads.isNotEmpty() && forbidden == 0 && store.healthSnapshot().optBoolean("ok")
            results.put(JSONObject().put("id", name).put("expected_coordinator_ready", expectReady)
                .put("result", actual).put("latch", latch ?: JSONObject.NULL).put("lease", lease)
                .put("intent_count", intentCount).put("runtime_ready", runtimeReady)
                .put("door_signed_reads", doorReads.size).put("elapsed_ms", (System.nanoTime()-begin)/1_000_000L)
                .put("status", if (pass) "PASS" else "FAIL"))
            reportFile.writeText(report().toString())
            check(pass) { "R61 reconciliation failure: $name: $actual; latch=$latch; lease=$lease; forbidden=$forbidden" }
        }
        runCase("flat", true)
        runCase("unknown_standard_long", false) {
            peer.orders["901"] = JSONObject().put("symbol", "BTCUSDT").put("orderId", "901")
                .put("clientOrderId", "EXTERNAL_R61").put("status", "NEW").put("side", "BUY")
                .put("type", "LIMIT").put("origQty", "1").put("executedQty", "0").put("price", "99")
        }
        runCase("flat_after_standard", true) { peer.orders.clear() }
        runCase("unknown_conditional_short", false) {
            peer.algos["902"] = JSONObject().put("symbol", "BTCUSDT").put("algoId", "902")
                .put("clientAlgoId", "EXTERNAL_R61_SHORT").put("algoStatus", "NEW").put("side", "SELL")
                .put("algoType", "CONDITIONAL").put("orderType", "STOP_MARKET").put("triggerPrice", "99")
                .put("quantity", "1").put("positionSide", "BOTH").put("workingType", "CONTRACT_PRICE")
                .put("closePosition", false).put("reduceOnly", false).put("priceProtect", false)
        }
        runCase("flat_after_conditional", true) { peer.algos.clear() }
        runCase("invalid_account_permission", false) { peer.accountTransform = { it.put("canTrade", "invalid") } }
        runCase("flat_after_account", true) { peer.accountTransform = null }
        runCase("duplicate_position", false) {
            peer.positionSnapshotTransform = { JSONArray().put(JSONObject().put("symbol", "BTCUSDT").put("positionAmt", "0"))
                .put(JSONObject().put("symbol", "BTCUSDT").put("positionAmt", "0")) }
        }
        runCase("flat_after_duplicate", true) { peer.positionSnapshotTransform = null }
        runCase("http_503_persistent", false) { fault = 503; remaining = 10 }
        runCase("http_503_transient", true) { fault = 503; remaining = 1 }
        runCase("transport_loss", false) { fault = -1; remaining = 10 }
        runCase("flat_after_loss", true) { remaining = 0 }
        runCase("http_429", false) { fault = 429; remaining = 1 }
        runCase("flat_after_429", true)
        check(results.length() == 15 && forbidden == 0)
        check(prefs.edit().remove("api_key").remove("api_secret").commit())
        // Probe threads remain scoped to this disposable process; host force-stops it.
        return report().put("status", "PASS").also { reportFile.writeText(it.toString()) }
    }
}
