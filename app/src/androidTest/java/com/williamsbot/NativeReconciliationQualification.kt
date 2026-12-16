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
internal class NativeReconciliationQualification(
    private val app: Context,
    private val writerDirection: NativeFuturesCampaignCoordinator.Direction? = null
) {
    private val fakeKey = "R61_OFFLINE_FIXTURE_KEY"
    private val fakeSecret = "R61_OFFLINE_FIXTURE_SECRET"
    private val peer = CoordinatorTestExchange(writerDirection ?: NativeFuturesCampaignCoordinator.Direction.LONG)
    // Only the separate instrumentation mode enables these routes.
    private var writerPhase = "NONE"
    private val walletStart = java.math.BigDecimal("10000")
    private val feeRate = java.math.BigDecimal("0.0004")
    private var wallet = walletStart
    private var realized = java.math.BigDecimal.ZERO
    private var fees = java.math.BigDecimal.ZERO
    private val decimalZero = java.math.BigDecimal.ZERO
    private val writerStages = JSONArray()
    private fun report(status: String) = synchronized(lock) {
        JSONObject().put("status",status).put("direction",writerDirection?.name)
            .put("scope","Component pending setup; actual stopped NativeEngine recovery and manual exit; signed fixture; not canonical entry, natural readiness or full campaign qualification")
            .put("pid",Process.myPid()).put("version",BuildConfig.VERSION_NAME)
            .put("stages",writerStages).put("requests",JSONArray(journal.map { JSONObject(it.toString()) }))
            .put("forbidden",forbidden).put("fills",JSONArray(peer.tradeFills.toString()))
            .put("wallet",wallet.toPlainString()).put("gross",realized.toPlainString()).put("fees",fees.toPlainString())
    }
    private val entryKey = "futures_campaign_intents_v2"
    private fun intents(): List<JSONObject> {
        val a = JSONArray(store.readState(entryKey) ?: "[]")
        return (0 until a.length()).map { a.getJSONObject(it) }
    }
    private fun decimal(s: String?) = s?.toBigDecimalOrNull()
    private fun grid(value: java.math.BigDecimal?, step: String): Boolean =
        value != null && value.signum() > 0 && value.remainder(java.math.BigDecimal(step)).signum() == 0

    // Independently validate the bounded modeled writer contract; no exposure
    // POST is permitted from the stopped runtime or without durable preparation.
    private fun writerMutationValid(r: okhttp3.Request, p: Map<String, String>, door: String): Boolean {
        val d = writerDirection ?: return false
        if (p["symbol"] != peer.symbol) return false
        val buy = d == NativeFuturesCampaignCoordinator.Direction.LONG
        val entrySide = if (buy) "BUY" else "SELL"
        val closeSide = if (buy) "SELL" else "BUY"
        val path = r.url.encodedPath
        val setup = writerPhase == "SETUP" && door.isEmpty()
        val protection = writerPhase == "RECOVERY" && door == "RECOVERY_RECONCILIATION"
        val exit = writerPhase == "EXIT" && door == "MANUAL_FUTURES_EXIT"
        val rows = intents()
        val q = decimal(p["quantity"])
        val trigger = decimal(p["triggerPrice"])
        val mark = peer.mark.toString().toBigDecimal()
        val validId = { id: String? -> id != null && id.matches(Regex("[A-Za-z0-9_./:-]{1,36}")) }
        if (r.method == "POST") {
            return when (path) {
                "/fapi/v1/marginType" -> setup && peer.quantity == 0.0 && p["marginType"] == "ISOLATED"
                "/fapi/v1/leverage" -> setup && peer.quantity == 0.0 && p["leverage"]?.toIntOrNull() in 1..125
                "/fapi/v1/algoOrder" -> {
                    val id = p["clientAlgoId"]
                    val common = validId(id) && peer.algos.values.none { it.optString("clientAlgoId") == id } &&
                        p["algoType"] == "CONDITIONAL" && p["type"] == "STOP_MARKET" && grid(trigger, "0.1")
                    if (!common || trigger == null) false
                    else if (p["closePosition"] == "true") {
                        protection && peer.quantity != 0.0 && p["side"] == closeSide &&
                            p["workingType"] == "MARK_PRICE" && p["priceProtect"] == "false" &&
                            p["quantity"] == null && p["reduceOnly"] != "true" &&
                            (if (buy) trigger < mark else trigger > mark) &&
                            rows.any { it.optString("protection_client_id") == id &&
                                it.optString("protective_stop").toBigDecimalOrNull()?.compareTo(trigger) == 0 }
                    } else {
                        setup && peer.quantity == 0.0 && p["reduceOnly"] != "true" &&
                            p["side"] == entrySide && p["workingType"] == "CONTRACT_PRICE" &&
                            grid(q, "0.001") && q != null && q * trigger >= java.math.BigDecimal("5") &&
                            (if (buy) trigger > mark else trigger < mark) &&
                            rows.any { it.optString("client_id") == id &&
                                it.optString("entry_dispatch_phase") == "DISPATCH_ARMED_V1" &&
                                isEntryCampaignReserved(it) }
                    }
                }
                "/fapi/v1/order" -> {
                    val id = p["newClientOrderId"]
                    exit && validId(id) && peer.orders.values.none { it.optString("clientOrderId") == id } &&
                        p["type"] == "MARKET" && p["reduceOnly"] == "true" && p["side"] == closeSide &&
                        grid(q, "0.001") && q?.compareTo(peer.quantity.toString().toBigDecimal().abs()) == 0 &&
                        rows.any { it.optString("client_id") == id && it.optString("intent_role") == "EXIT" }
                }
                else -> false
            }
        }
        if (r.method == "DELETE" && (exit || protection)) {
            if (path != "/fapi/v1/algoOrder" || peer.quantity != 0.0) return false
            val row = peer.algos.values.singleOrNull { it.optString("algoId") == p["algoId"] ||
                it.optString("clientAlgoId") == p["clientAlgoId"] } ?: return false
            return row.optString("algoStatus") == "NEW" && row.optBoolean("closePosition") &&
                rows.any { it.optString("protection_client_id") == row.optString("clientAlgoId") }
        }
        return false
    }

    /** The fixture ledger, not the application, determines the cash movement. */
    private fun recordFill(order: JSONObject, isEntry: Boolean) {
        val q = order.getString("executedQty").toBigDecimal()
        val px = order.getString("avgPrice").toBigDecimal()
        val orderId = order.getString("orderId")
        check(q.signum() > 0 && px.signum() > 0 && order.getString("status") == "FILLED")
        // The shared peer now emits execution receipts at the mutation
        // boundary. Independently validate its exact financial result; do not
        // inject a second receipt or count its fee twice.
        val receipt = (0 until peer.tradeFills.length()).map { peer.tradeFills.getJSONObject(it) }
            .single { it.getString("orderId") == orderId }
        check(receipt.getString("symbol") == peer.symbol && receipt.getString("side") == order.getString("side"))
        check(receipt.getString("positionSide") == "BOTH" && receipt.getString("commissionAsset") == "USDT")
        check(receipt.getString("qty").toBigDecimal().compareTo(q) == 0 &&
            receipt.getString("price").toBigDecimal().compareTo(px) == 0)
        val fee = q * px * feeRate
        val entry = peer.entry.toString().toBigDecimal()
        val pnl = if (isEntry) decimalZero else q * (if (writerDirection!!.name == "LONG") px - entry else entry - px)
        check(receipt.getString("commission").toBigDecimal().compareTo(fee) == 0 &&
            receipt.getString("realizedPnl").toBigDecimal().compareTo(pnl) == 0)
        fees += fee
        realized += pnl
        wallet = wallet + pnl - fee
    }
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
            val writer = writerDirection != null
            val public = path in setOf("/fapi/v1/time", "/fapi/v1/ticker/price") ||
                (writer && path in setOf("/fapi/v2/ticker/price", "/fapi/v1/premiumIndex",
                    "/fapi/v1/ticker/bookTicker", "/fapi/v1/exchangeInfo"))
            val signed = path in setOf("/fapi/v1/positionSide/dual", "/fapi/v3/account",
                "/fapi/v1/accountConfig", "/fapi/v3/positionRisk", "/fapi/v1/openOrders", "/fapi/v1/openAlgoOrders") ||
                (writer && path in setOf("/fapi/v1/leverageBracket", "/fapi/v1/symbolConfig",
                    "/fapi/v1/order", "/fapi/v1/algoOrder", "/fapi/v1/userTrades", "/fapi/v1/income",
                    "/fapi/v1/marginType", "/fapi/v1/leverage"))
            val params = CoordinatorTestExchange.params(r)
            val door = store.readState("execution_gate_purpose").orEmpty()
            val valid = r.url.scheme == "https" && r.url.host == "demo-fapi.binance.com" &&
                if (r.method == "GET") {
                    (public && r.header("X-MBX-APIKEY") == null && params["signature"] == null) ||
                        (signed && signatureValid(r) && (!writer || params["symbol"] == null || params["symbol"] == peer.symbol))
                } else writer && signed && signatureValid(r) && writerMutationValid(r, params, door)
            val row = JSONObject().put("scenario", scenario).put("method", r.method).put("path", path)
                .put("time_ms", System.currentTimeMillis()).put("signature_verified", signed && valid)
                .put("door", door)
            if (writer) {
                row.put("parameters", JSONObject(params.filterKeys { it !in setOf("signature","timestamp","recvWindow") }))
                row.put("writer_phase", writerPhase)
                row.put("intent_revision", store.readVersionedState(entryKey).revision ?: JSONObject.NULL)
                if (r.method != "GET") row.put("intent_before", JSONArray(store.readState(entryKey) ?: "[]"))
            }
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
                } else if (writer && path == "/fapi/v1/income") {
                    // This bounded fixture has no funding or external wallet flows.
                    response(r, 200, "[]")
                } else if (writer && path == "/fapi/v1/userTrades") {
                    val start = params["startTime"]?.toLongOrNull() ?: Long.MIN_VALUE
                    val end = params["endTime"]?.toLongOrNull() ?: Long.MAX_VALUE
                    response(r, 200, JSONArray((0 until peer.tradeFills.length()).map { peer.tradeFills.getJSONObject(it) }
                        .filter { it.optString("symbol") == params["symbol"] &&
                            (params["orderId"] == null || params["orderId"] == it.optString("orderId")) &&
                            it.optLong("time") in start..end }
                        .take(params["limit"]?.toIntOrNull() ?: 1000)).toString())
                } else chain.proceed(r) // Next interceptor is the existing offline peer; never the network.
                row.put("http", result.code)
                if (writer && r.method == "POST" && path == "/fapi/v1/order" && result.isSuccessful) {
                    val order = peer.orders.values.single { it.optString("clientOrderId") == params["newClientOrderId"] }
                    order.put("positionSide","BOTH")
                    recordFill(order, false)
                    row.put("result", JSONObject(order.toString()))
                    result.close()
                    response(r, 200, order.toString())
                } else result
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
    /**
     * R62 bounded writer slice. The existing coordinator creates the prior
     * pending-order fixture using its actual durable PREPARE/ARM. It is not
     * an admission test; the real NativeEngine stays stopped/paused and
     * must refuse new exposure. Only recovery and the existing explicit
     * operator exit are tested through the actual account-wide Door.
     */
    fun runWriter(): JSONObject {
        val d = requireNotNull(writerDirection)
        check(Build.HARDWARE in setOf("ranchu", "goldfish"))
        val prefs = app.getSharedPreferences("r62_writer_fixture", Context.MODE_PRIVATE)
        check(prefs.edit().clear().putString("api_key", fakeKey).putString("api_secret", fakeSecret)
            .putBoolean("operator_entries_paused", true).commit())
        val db = "r62_writer_fixture.db"
        app.deleteDatabase(db)
        store = FuturesExecutionStore(app, db)
        val http = client()
        val stages = writerStages
        val reportFile = File(app.filesDir, "r62-writer.json")
        fun snapshot(stage: String, result: JSONObject = JSONObject()) {
            stages.put(JSONObject().put("stage",stage).put("result",result)
                .put("revision",store.readVersionedState(entryKey).revision ?: JSONObject.NULL)
                .put("intents",JSONArray(store.readState(entryKey) ?: "[]"))
                .put("orders",JSONArray(peer.orders.values.map { JSONObject(it.toString()) }))
                .put("algos",JSONArray(peer.algos.values.map { JSONObject(it.toString()) }))
                .put("quantity",peer.quantity.toString()).put("wallet",wallet.toPlainString()))
            reportFile.writeText(report("IN_PROGRESS").toString())
        }
        // The modeled one-way position endpoint knows the exact quantity.
        // Supply explicit signed-shaped zero only when its own ledger is flat;
        // an empty response is not a settlement proof.
        peer.positionSnapshotTransform = { rows ->
            if (peer.quantity == 0.0 && rows.length() == 0)
                JSONArray().put(JSONObject().put("symbol",peer.symbol)
                    .put("positionSide","BOTH").put("positionAmt","0"))
            else rows
        }
        // Keep account cash and PnL consistent with the independently modeled fills.
        peer.accountTransform = { account ->
            val upnl = (peer.mark.toString().toBigDecimal() - peer.entry.toString().toBigDecimal()) *
                peer.quantity.toString().toBigDecimal()
            val equity = wallet + upnl
            val margin = account.getString("totalInitialMargin").toBigDecimal()
            account.put("totalWalletBalance",wallet.toPlainString()).put("totalMarginBalance",equity.toPlainString())
                .put("totalUnrealizedProfit",upnl.toPlainString()).put("availableBalance",(equity-margin).toPlainString())
            account.getJSONArray("assets").getJSONObject(0).put("walletBalance",wallet.toPlainString())
            account
        }
        writerPhase = "SETUP"
        scenario = "coordinator_pending_fixture"
        val coordinator = NativeFuturesCampaignCoordinator(store) {
            BinanceUsdMFuturesTestnetAdapter(fakeKey,fakeSecret,http)
        }
        check(coordinator.reconcile().getBoolean("ok"))
        val plan = NativeFuturesCampaignCoordinator.EntryPlan(
            peer.symbol,d,NativeFuturesCampaignCoordinator.EntryKind.STOP,"1",
            if (d.name == "LONG") "101" else "99",if (d.name == "LONG") "95" else "105",
            "W2E_R62_FIXTURE_" + d.name,0.002,leverage=2,signalId="R62_COMPONENT_FIXTURE_" + d.name)
        val accepted = coordinator.submitPendingEntry(plan)
        snapshot("component_pending_setup",accepted)
        check(accepted.getBoolean("accepted")) { accepted.toString() }
        val pending = intents().single()
        check(pending.optString("entry_dispatch_phase") == "ACKNOWLEDGED_V1" && isEntryCampaignReserved(pending))
        check(futuresQuoteRiskDecimal(pending)?.compareTo(java.math.BigDecimal("20")) == 0)
        check(peer.algos.size == 1 && peer.quantity == 0.0)
        writerPhase = "RECOVERY"
        scenario = "native_recover_pending"
        val type = Class.forName("com.williamsbot.NativeEngine")
        val engine = type.getDeclaredConstructor(Context::class.java,android.content.SharedPreferences::class.java,
            OkHttpClient::class.java,FuturesExecutionStore::class.java).apply { isAccessible = true }
            .newInstance(app,prefs,http,store)
        val recover = type.getDeclaredMethod("recover").apply { isAccessible = true }
        val entryReady = type.getDeclaredMethod("executionReady").apply { isAccessible = true }
        val blockers = type.getDeclaredMethod("executionBlockers").apply { isAccessible = true }
        val sale = type.getDeclaredMethod("sellFuturesPosition",String::class.java).apply { isAccessible = true }
        val financial = type.getDeclaredMethod("journalClosedNativeFuturesTrades").apply { isAccessible = true }
        val recoveredPending = recover.invoke(engine) as JSONObject
        snapshot("native_pending_reconciled",recoveredPending)
        check(recoveredPending.getBoolean("recovered")) { recoveredPending.toString() }
        check(entryReady.invoke(engine) == false)
        val admissionBlockers = blockers.invoke(engine) as List<*>
        check(admissionBlockers.contains("runtime_not_running") && admissionBlockers.contains("paused"))
        scenario = "entry_fill_and_protect"
        synchronized(lock) {
            val parent = peer.algos.values.single()
            check(parent.getString("algoStatus") == "NEW")
            val trigger = parent.getString("triggerPrice").toBigDecimal()
            check(if (d.name == "LONG") trigger > peer.mark.toString().toBigDecimal() else trigger < peer.mark.toString().toBigDecimal())
            peer.mark = trigger.toDouble()
            peer.fill(childClientId="R62_CHILD_" + d.name)
            // The triggered STOP_MARKET executes as a standard MARKET order.
            // Complete the test-only execution record before any signed GET.
            val child = peer.orders.getValue("42").put("type","MARKET")
            recordFill(child,true)
        }
        val protected = recover.invoke(engine) as JSONObject
        snapshot("native_protection_after_fill",protected)
        check(protected.getBoolean("recovered") && protected.getString("state") == "OPEN_PROTECTED") { protected.toString() }
        val owner = intents().single { it.optString("intent_role","ENTRY") == "ENTRY" }
        val stop = peer.algos.values.single { it.optBoolean("closePosition") && it.optString("algoStatus") == "NEW" }
        check(owner.getString("protection_status") == "PROTECTED" &&
            stop.getString("clientAlgoId") == owner.getString("protection_client_id") &&
            stop.getString("triggerPrice").toBigDecimal().compareTo(plan.protectiveStop.toBigDecimal()) == 0 &&
            isFullPositionFuturesStop(stop,peer.symbol,d.name,java.math.BigDecimal.ONE,peer.mark))
        check(entryReady.invoke(engine) == false)
        val protectivePosts = peer.posts("/fapi/v1/algoOrder")
        val repeated = recover.invoke(engine) as JSONObject
        snapshot("native_protection_repeat",repeated)
        check(repeated.getBoolean("recovered") && peer.posts("/fapi/v1/algoOrder") == protectivePosts)
        writerPhase = "EXIT"
        scenario = "native_explicit_manual_exit"
        synchronized(lock) { peer.mark = if (d.name == "LONG") 103.0 else 97.0 }
        val closed = sale.invoke(engine,peer.symbol) as JSONObject
        snapshot("native_manual_exit",closed)
        check(closed.getBoolean("sold") && closed.getBoolean("flat_confirmed") && !closed.getBoolean("reconcile_required")) { closed.toString() }
        check(peer.quantity == 0.0 && peer.algos.values.none { it.optString("algoStatus") == "NEW" })
        writerPhase = "RECOVERY"
        scenario = "native_final_reconcile"
        val final = recover.invoke(engine) as JSONObject
        snapshot("native_flat_reconciled",final)
        check(final.getBoolean("recovered")) { final.toString() }
        financial.invoke(engine)
        val trade = TradeJournal.tradesForRisk(prefs) ?: error("Financial journal unreadable")
        check(trade.length() == 1)
        val t = trade.getJSONObject(0)
        check(t.getString("id") == "FUTURES:" + plan.clientId && t.getString("exit_reason") == "MANUAL_EXIT")
        check(t.getBoolean("fee_known") && t.getInt("fill_count") == 2)
        fun equal(actual: Double, expected: java.math.BigDecimal) =
            (actual.toString().toBigDecimal() - expected).abs() <= java.math.BigDecimal("0.000000001")
        check(equal(t.getDouble("gross_pnl_usdt"),realized) && equal(t.getDouble("fee_usdt"),fees) &&
            equal(t.getDouble("net_pnl_usdt"),realized-fees))
        check(realized.compareTo(java.math.BigDecimal("2")) == 0)
        check(wallet.compareTo(walletStart + realized-fees) == 0)
        val paired = coordinator.intentsSnapshot()
        check(paired is FuturesReservationJournal)
        val pairedOwner = (0 until paired.length()).map { paired.getJSONObject(it) }
            .single { it.optString("intent_role","ENTRY") == "ENTRY" }
        check(settlementRiskDecision(pairedOwner,paired).state==SettlementRiskState.RELEASED) {
            settlementRiskDecision(pairedOwner,paired).toString()
        }
        check(!isEntryCampaignReserved(pairedOwner,paired))
        check(isEntryCampaignReserved(pairedOwner)) { "Unpaired receipt must remain fail-closed" }
        check(intents().single { it.optString("intent_role","ENTRY") == "ENTRY" }.optString("trade_journal_status") == "RECORDED")
        val rev = store.readVersionedState(entryKey)
        financial.invoke(engine)
        check(TradeJournal.tradesForRisk(prefs)?.length() == 1)
        FuturesExecutionStore(app,db).use { reopened ->
            check(reopened.readVersionedState(entryKey) == rev)
            check(reopened.healthSnapshot().getBoolean("ok"))
            check(reopened.campaignIntentShadowSnapshot().getBoolean("parity"))
        }
        check(store.readState("execution_gate_purpose").orEmpty().isEmpty())
        check(forbidden == 0)
        val writes = synchronized(lock) { journal.filter { it.optString("method") != "GET" } }
        check(writes.count { it.optString("path") == "/fapi/v1/algoOrder" && it.optString("method") == "POST" } == 2)
        check(writes.count { it.optString("path") == "/fapi/v1/order" && it.optString("method") == "POST" } == 1)
        check(writes.count { it.optString("method") == "DELETE" } == 1)
        check(writes.filter { it.optString("writer_phase") != "SETUP" }.all {
            it.optBoolean("signature_verified") && it.optString("door").isNotBlank() })
        snapshot("financial_journal_verified",t)
        check(prefs.edit().remove("api_key").remove("api_secret").commit())
        return report("PASS").put("runtime_execution_ready",false).put("execution_blockers",JSONArray(admissionBlockers))
            .put("financial_trade",t).also { reportFile.writeText(it.toString()) }
    }

}
