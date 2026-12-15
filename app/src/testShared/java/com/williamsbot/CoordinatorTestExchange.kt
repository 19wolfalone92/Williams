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
import java.math.BigDecimal

/** Shared deterministic exchange peer for JVM and actual Android instrumentation.
 * Every request is intercepted; no network or credentials are used. */
internal class CoordinatorTestExchange(val direction: NativeFuturesCampaignCoordinator.Direction, val symbol:String="BTCUSDT") {
    val requests = mutableListOf<Request>()
    val algos = linkedMapOf<String, JSONObject>()
    val orders = linkedMapOf<String, JSONObject>()
    val tradeFills = JSONArray()
    // Faults alter the returned page only; the modeled exchange's execution
    // ledger remains immutable. No trade may be manufactured during a GET.
    var tradePageTransform: ((Map<String, String>, JSONArray) -> JSONArray)? = null
    private val executionFeeRate = BigDecimal("0.0004")

    private fun recordExecution(order: JSONObject, realizedPnl: BigDecimal = BigDecimal.ZERO) {
        val q = order.getString("executedQty").toBigDecimal()
        if (q.signum() == 0) return
        val price = order.getString("avgPrice").toBigDecimal()
        val orderId = order.getString("orderId")
        check(q.signum() > 0 && price.signum() > 0 && orderId.toLong() > 0L)
        check(order.getString("symbol") == symbol && order.getString("positionSide") == "BOTH")
        check(order.getString("side") in setOf("BUY", "SELL"))
        val existing = (0 until tradeFills.length()).map { tradeFills.getJSONObject(it) }
        // Each modeled mutation below emits one individual fill. A duplicate
        // order execution is a fixture error, never a second financial effect.
        check(existing.none { it.optString("symbol") == symbol && it.optString("orderId") == orderId })
        val tradeId = Math.addExact(maxOf(999L, existing.maxOfOrNull { it.getString("id").toLong() } ?: 0L), 1L)
        val notional = q * price
        tradeFills.put(JSONObject().put("symbol", symbol).put("side", order.getString("side"))
            .put("positionSide", "BOTH").put("orderId", orderId).put("id", tradeId.toString())
            .put("time", System.currentTimeMillis()).put("qty", q.toPlainString())
            .put("price", price.toPlainString()).put("quoteQty", notional.toPlainString())
            .put("commission", (notional * executionFeeRate).toPlainString()).put("commissionAsset", "USDT")
            .put("realizedPnl", realizedPnl.toPlainString()).put("buyer", order.getString("side") == "BUY"))
    }
    var quantity = 0.0
    var entry = if (direction == NativeFuturesCampaignCoordinator.Direction.LONG) 101.0 else 99.0
    var mark = 100.0
    var contract: Double? = null
    var liquidation = if (direction == NativeFuturesCampaignCoordinator.Direction.LONG) "50" else "200"
    var leverage = 2
    var badConfirmation = false
    var loseCloseReply = false
    var loseAdditionReply = false
    var loseCancelReply = false
    var afterLeverage:(()->Unit)?=null
    var afterSymbolConfig:(()->Unit)?=null
    var queriedStopTransform:((JSONObject)->JSONObject)?=null
    var beforeMarkRead:(()->Unit)?=null
    // Opt-in R88 fixture only. Default behavior is byte-for-byte unchanged
    // on all existing test routes. No request can leave this interceptor.
    var r88QuoteUniverse: List<String>? = null
    var r88InvalidLtcMark: String? = null
    private fun r88MarkFor(requested:String):String = if (requested==symbol) mark.toString() else "100"
    private fun r88RouteSymbol(requested:String?):String = if (r88QuoteUniverse!=null && requested!=null) {
        require(requested in r88QuoteUniverse.orEmpty()); requested
    } else symbol
    var loseProtectionReply=false
    var rejectProtectionCode:Int?=null
    var tickOverride: String? = null
    var rejectSecondCloseAll=false
    var failPendingQueries=false
    var beforeRequest: ((Request, Map<String, String>) -> Unit)? = null
    var afterAlgoMutation: ((Request, JSONObject) -> Unit)? = null
    var algoAcknowledgementTransform: ((JSONObject) -> JSONObject)? = null
    var additionFraction = 1.0
    var closeFraction = 1.0
    var closeStatus = "FILLED"
    var positionSide = "BOTH"
    var positionSnapshotTransform: ((JSONArray) -> JSONArray)? = null
    var accountTransform: ((JSONObject) -> JSONObject)? = null
    val client = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        requests += request
        val p = params(request)
        beforeRequest?.invoke(request, p)
        var code = 200
        val response: Any = when (request.url.encodedPath) {
            "/fapi/v1/time" -> JSONObject().put("serverTime", System.currentTimeMillis())
            "/fapi/v1/positionSide/dual" -> JSONObject().put("dualSidePosition", false)
            "/fapi/v3/account" -> JSONObject().put("canTrade", true).put("totalWalletBalance", "10000")
                .put("totalMarginBalance", "10000").put("totalUnrealizedProfit", "0")
                .put("availableBalance", "10000").apply {
                    val margin = kotlin.math.abs(quantity) * mark / leverage
                    put("totalInitialMargin", margin.toString()).put("totalPositionInitialMargin", margin.toString())
                        .put("totalOpenOrderInitialMargin", "0")
                        .put("assets", JSONArray().put(JSONObject().put("asset", "USDT").put("walletBalance", "10000")
                            .put("initialMargin", margin.toString()).put("positionInitialMargin", margin.toString())
                            .put("openOrderInitialMargin", "0")))
                        .put("positions", JSONArray().apply {
                            if (quantity != 0.0) put(JSONObject().put("symbol", symbol).put("positionSide", "BOTH")
                                .put("positionAmt", quantity.toString()).put("initialMargin", margin.toString())
                                .put("isolatedWallet", margin.toString()).put("isolatedMargin", margin.toString()).put("updateTime", 100))
                        })
                }.let { accountTransform?.invoke(it) ?: it }
            "/fapi/v1/accountConfig" -> JSONObject().put("canTrade", true)
                .put("dualSidePosition", false).put("multiAssetsMargin", false)
            "/fapi/v3/positionRisk" -> positions()
            "/fapi/v1/premiumIndex" -> { beforeMarkRead?.invoke()
                val universe=r88QuoteUniverse
                if (universe==null) JSONObject().put("symbol", symbol).put("markPrice", mark.toString())
                else {
                    val rows=r86PremiumIndexRows(p["symbol"],universe,::r88MarkFor).map { quote ->
                        JSONObject(quote).apply {
                            // Inject corruption AFTER the valid fixture projection so the
                            // real adapter/margin gate sees the malformed HTTP payload.
                            if (getString("symbol")=="LTCUSDT" && r88InvalidLtcMark!=null)
                                put("markPrice",r88InvalidLtcMark)
                        }
                    }
                    if (p["symbol"]==null) JSONArray(rows) else rows.single()
                }
            }
            "/fapi/v2/ticker/price" -> {
                val requested=r88RouteSymbol(p["symbol"])
                JSONObject().put("symbol",requested).put("price",if(requested==symbol) (contract ?: mark).toString() else r88MarkFor(requested))
            }
            "/fapi/v1/ticker/bookTicker" -> {
                val requested=r88RouteSymbol(p["symbol"])
                val price=if(requested==symbol) (contract ?: mark).toString() else r88MarkFor(requested)
                JSONObject().put("symbol",requested).put("bidPrice",price).put("askPrice",price)
            }
            "/fapi/v1/exchangeInfo" -> JSONObject("""{"symbols":[{"symbol":"$symbol","status":"TRADING","filters":[
                {"filterType":"LOT_SIZE","minQty":"0.001","maxQty":"1000","stepSize":"0.001"},
                {"filterType":"MARKET_LOT_SIZE","minQty":"0.001","maxQty":"1000","stepSize":"0.001"},
                {"filterType":"PRICE_FILTER","minPrice":"0.1","maxPrice":"1000000","tickSize":"${tickOverride ?: if(symbol=="ETHUSDT") "0.01" else "0.1"}"},
                {"filterType":"MIN_NOTIONAL","notional":"5"}]}]}""").apply {
                r88QuoteUniverse?.let { universe ->
                    val base=getJSONArray("symbols").getJSONObject(0)
                    put("symbols",JSONArray(universe.map { JSONObject(base.toString()).put("symbol",it) }))
                }
            }
            "/fapi/v1/leverageBracket" -> JSONObject("""{"symbol":"${r88RouteSymbol(p["symbol"])}","brackets":[
                {"notionalFloor":0,"notionalCap":1000000,"initialLeverage":125,"maintMarginRatio":0.005}]}""")
            "/fapi/v1/marginType" -> JSONObject().put("code", 200)
            "/fapi/v1/leverage" -> {
                leverage = p.getValue("leverage").toInt()
                afterLeverage?.invoke()
                JSONObject().put("symbol", r88RouteSymbol(p["symbol"])).put("leverage", if (badConfirmation) 1 else leverage)
                    .put("maxNotionalValue", "1000000")
            }
            "/fapi/v1/symbolConfig" -> { afterSymbolConfig?.invoke()
                val requested=if(r88QuoteUniverse!=null && p["symbol"]==null) r88QuoteUniverse.orEmpty()
                    else listOf(r88RouteSymbol(p["symbol"]))
                JSONArray(requested.map { JSONObject().put("symbol",it)
                    .put("marginType", "ISOLATED").put("leverage", leverage).put("maxNotionalValue", "1000000") })
            }
            "/fapi/v1/openOrders" -> JSONArray(orders.values.filter {
                it.optString("status") in setOf("NEW", "PARTIALLY_FILLED") &&
                    (p["symbol"] == null || it.optString("symbol") == p["symbol"])
            }.map { JSONObject(it.toString()).apply { if (!has("price")) put("price", "0") } })
            "/fapi/v1/userTrades" -> {
                val page = JSONArray((0 until tradeFills.length()).map { tradeFills.getJSONObject(it) }
                    .filter { (p["symbol"] == null || it.optString("symbol") == p["symbol"]) &&
                        (p["orderId"] == null || it.optString("orderId") == p["orderId"]) }
                    .filter { it.optLong("time") >= (p["startTime"]?.toLongOrNull() ?: Long.MIN_VALUE) &&
                        it.optLong("time") <= (p["endTime"]?.toLongOrNull() ?: Long.MAX_VALUE) }
                    .take(p["limit"]?.toIntOrNull() ?: 1000).map { JSONObject(it.toString()) })
                tradePageTransform?.invoke(p, page) ?: page
            }
            "/fapi/v1/openAlgoOrders" -> JSONArray(algos.values.filter {
                it.optString("algoStatus") == "NEW" && (p["symbol"] == null || it.optString("symbol") == p["symbol"])
            }.map { JSONObject(it.toString()).apply {
                if (!has("positionSide")) put("positionSide", "BOTH")
                if (!has("reduceOnly")) put("reduceOnly", false)
                if (!has("closePosition")) put("closePosition", false)
            } })
            "/fapi/v1/algoOrder" -> when (request.method) {
                "POST" -> {
                    val protective=p["closePosition"]=="true" || p["reduceOnly"]=="true"
                    val rejected=rejectProtectionCode?.takeIf { protective } ?: (-4130).takeIf {
                        rejectSecondCloseAll && p["closePosition"]=="true" && algos.values.any {
                            it.optString("closePosition")=="true" && it.optString("algoStatus")=="NEW"
                        }
                    }
                    if(rejected!=null) {
                        code=400;JSONObject().put("code",rejected).put("msg","simulated protective order rejection")
                    } else {
                        val id = (algos.size + 1).toString()
                        // Binance signed POST /algoOrder includes explicit
                        // one-way positionSide even when the POST omitted
                        // the default BOTH parameter. Never feed an
                        // incomplete synthetic stop to full-coverage checks.
                        val row = JSONObject(p).put("algoId", id).put("algoStatus", "NEW")
                            .put("orderType", p.getValue("type")).put("actualOrderId", "")
                            .put("positionSide", p["positionSide"] ?: "BOTH")
                            // Signed Binance POST includes these booleans.
                            // Missing flags are UNKNOWN to the safety door.
                            .put("closePosition", p["closePosition"] == "true")
                            .put("reduceOnly", p["reduceOnly"] == "true")
                            .put("priceProtect", p["priceProtect"] == "true")
                        algos[id] = row
                        afterAlgoMutation?.invoke(request, row)
                        if(loseProtectionReply && protective) {
                            code=503;JSONObject().put("code",-1000).put("msg","lost protection reply")
                        } else algoAcknowledgementTransform?.invoke(JSONObject(row.toString())) ?: row
                    }
                }
                else -> {
                    val row = algos.values.singleOrNull { it.optString("algoId") == p["algoId"] ||
                        it.optString("clientAlgoId") == p["clientAlgoId"] }
                    if(request.method=="GET" && failPendingQueries && p["clientAlgoId"]?.startsWith("W2T_")==true) {
                        code=400;JSONObject().put("code",-1007).put("msg","query execution status unknown")
                    }
                    else if (row == null) { code = 400; JSONObject().put("code", -2013).put("msg", "Order does not exist.") }
                    else { if (request.method == "DELETE") {
                            row.put("algoStatus", "CANCELED")
                            afterAlgoMutation?.invoke(request, row)
                        }
                        if(request.method=="DELETE" && loseCancelReply) { code=503;JSONObject().put("code",-1000).put("msg","lost cancellation reply") }
                        else if(request.method=="GET" && row.optString("closePosition")=="true")
                            queriedStopTransform?.invoke(JSONObject(row.toString())) ?: row
                        else row }
                }
            }
            "/fapi/v1/order" -> if (request.method == "POST" && p["reduceOnly"]!="true") {
                check(quantity==0.0 || p["side"]==if(quantity>0) "BUY" else "SELL")
                val executed=p.getValue("quantity").toBigDecimal()*additionFraction.toString().toBigDecimal()
                val added=executed.toDouble()
                val id=(100+orders.size).toString()
                val old=kotlin.math.abs(quantity)
                entry=(entry*old+mark*added)/(old+added)
                quantity=(quantity.toString().toBigDecimal()+(if(p["side"]=="BUY") executed else -executed)).toDouble()
                // Signed Binance GET /fapi/v1/order provides the actual
                // one-way positionSide. Our mock must not omit this field,
                // or a legitimate signed entry fill will fail the new P0
                // identity check because the fixture is incomplete.
                val row=JSONObject(p).put("orderId",id).put("status",if(additionFraction==1.0) "FILLED" else "PARTIALLY_FILLED")
                    .put("clientOrderId",p.getValue("newClientOrderId")).put("origQty",p.getValue("quantity"))
                    .put("executedQty",executed.toPlainString()).put("avgPrice",mark.toString())
                    .put("positionSide","BOTH")
                orders[id]=row
                recordExecution(row)
                if(loseAdditionReply) { code=503;JSONObject().put("code",-1000).put("msg","lost addition reply") } else row
            } else if (request.method == "POST") {
                check(p["reduceOnly"] == "true")
                check(p["side"] == if (quantity > 0) "SELL" else "BUY")
                val requested=p.getValue("quantity").toDouble()
                check(requested<=kotlin.math.abs(quantity))
                val exitId=(90+orders.size).toString()
                val executed=p.getValue("quantity").toBigDecimal()*closeFraction.toString().toBigDecimal()
                val signedDirection=if(quantity>0) BigDecimal.ONE else BigDecimal.ONE.negate()
                val pnl=executed*(mark.toString().toBigDecimal()-entry.toString().toBigDecimal())*signedDirection
                val row = JSONObject(p).put("orderId", exitId).put("status", closeStatus)
                    .put("clientOrderId", p.getValue("newClientOrderId"))
                    .put("origQty", requested.toString())
                    .put("executedQty", executed.toPlainString()).put("avgPrice", mark.toString())
                    .put("positionSide", "BOTH")
                orders[exitId] = row
                quantity=(quantity.toString().toBigDecimal()-signedDirection*executed).toDouble()
                recordExecution(row,pnl)
                if (loseCloseReply) { code = 503; JSONObject().put("code", -1000).put("msg", "lost close reply") } else row
            } else {
                orders.values.singleOrNull { it.optString("orderId") == p["orderId"] ||
                    it.optString("clientOrderId") == p["origClientOrderId"] }
                    ?.also { if (request.method == "DELETE") it.put("status", "CANCELED") }
                    ?: run { code = 400; JSONObject().put("code", -2013).put("msg", "Order does not exist.") }
            }
            else -> throw AssertionError("Unexpected exchange route ${request.method} ${request.url.encodedPath}")
        }
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("model")
            .body(response.toString().toResponseBody("application/json".toMediaType())).build()
    }.build()

    fun positions(): JSONArray = JSONArray().apply {
        if (quantity != 0.0) put(JSONObject().put("symbol", symbol).put("positionSide", positionSide)
            .put("positionAmt", quantity.toString()).put("entryPrice", entry.toString())
            .put("markPrice", mark.toString()).put("liquidationPrice", liquidation))
    }.let { positionSnapshotTransform?.invoke(it) ?: it }
    fun fill(fraction: Double = 1.0, childClientId: String? = null,
        pendingClientId: String? = null, childOrderId: String = "42") {
        val pending = algos.values.single { it.optString("closePosition") != "true" &&
            (pendingClientId == null || it.optString("clientAlgoId") == pendingClientId) }
        entry = pending.getString("triggerPrice").toDouble()
        quantity = pending.getString("quantity").toBigDecimal().multiply(fraction.toBigDecimal()).toDouble() *
            if (pending.getString("side") == "BUY") 1.0 else -1.0
        mark = if (quantity > 0) 102.0 else 98.0
        pending.put("algoStatus", "FINISHED").put("actualOrderId", childOrderId)
        orders[childOrderId] = JSONObject().put("symbol", symbol).put("orderId", childOrderId)
            .put("clientOrderId", childClientId ?: pending.getString("clientAlgoId"))
            .put("status", if (fraction == 1.0) "FILLED" else "PARTIALLY_FILLED")
            .put("origQty", pending.getString("quantity")).put("executedQty", kotlin.math.abs(quantity).toString())
            .put("side", pending.getString("side")).put("avgPrice", entry.toString()).put("reduceOnly",false).put("positionSide","BOTH")
        recordExecution(orders.getValue(childOrderId))
    }
    /** The modeled exchange executes the already-armed temporary STOP once.
     * Its child order and trade page are emitted at execution, never on a GET. */
    fun triggerTemporaryStop(childOrderId:String="701") {
        val bridge=algos.values.single { it.optString("reduceOnly")=="true" && it.optString("algoStatus")=="NEW" }
        val q=bridge.getString("quantity").toBigDecimal()
        val price=bridge.getString("triggerPrice").toBigDecimal()
        val sign=if(quantity>0) BigDecimal.ONE else BigDecimal.ONE.negate()
        check(q.signum()>0 && q.compareTo(quantity.toString().toBigDecimal().abs())==0 &&
            bridge.getString("side")==if(quantity>0) "SELL" else "BUY")
        check(childOrderId !in orders)
        val child=JSONObject().put("symbol",symbol).put("orderId",childOrderId)
            .put("clientOrderId",bridge.getString("clientAlgoId")).put("status","FILLED")
            .put("side",bridge.getString("side")).put("positionSide","BOTH").put("type","MARKET")
            .put("reduceOnly",true).put("executedQty",q.toPlainString()).put("origQty",q.toPlainString())
            .put("avgPrice",price.toPlainString())
        bridge.put("algoStatus","FINISHED").put("actualOrderId",childOrderId)
        orders[childOrderId]=child
        recordExecution(child,q*(price-entry.toString().toBigDecimal())*sign)
        quantity=0.0
    }

    fun fillAddition(clientId:String) {
        val parent=algos.values.single { it.optString("clientAlgoId")==clientId }
        val qty=parent.getString("quantity").toDouble();val price=parent.getString("triggerPrice").toDouble()
        val old=kotlin.math.abs(quantity);entry=(entry*old+price*qty)/(old+qty)
        quantity=(quantity.toString().toBigDecimal()+(if(quantity>0) qty else -qty).toString().toBigDecimal()).toDouble();mark=price+(if(quantity>0) 1 else -1)
        val id=(200+orders.size).toString()
        parent.put("algoStatus","FINISHED").put("actualOrderId",id)
        orders[id]=JSONObject().put("symbol",symbol).put("orderId",id).put("clientOrderId",clientId)
            .put("status","FILLED").put("origQty",qty.toString()).put("executedQty",qty.toString())
            .put("side",parent.getString("side")).put("avgPrice",price.toString()).put("reduceOnly",false).put("positionSide","BOTH")
        recordExecution(orders.getValue(id))
    }
    fun posts(path: String) = requests.count { it.method == "POST" && it.url.encodedPath == path }
    fun adapter(admission: () -> Unit = {}) = BinanceUsdMFuturesTestnetAdapter("key", "secret", client,
        beforeExposureMutation = admission)
    companion object {
        fun params(r: Request): Map<String, String> = if (r.body is FormBody) {
            val body = r.body as FormBody
            (0 until body.size).associate { body.name(it) to body.value(it) }
        } else r.url.queryParameterNames.associateWith { r.url.queryParameter(it).orEmpty() }
    }
}
