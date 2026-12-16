package com.williamsbot

import okhttp3.FormBody
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.Base64

/** Evidence only for the existing disposable Android historical test peer.
 * Never used by production code. Do not turn a reconstructed response into an
 * original receipt: capture the response actually returned by the peer.
 */
internal object R131FinancialResponseReceipt {
    private const val MAX_BYTES = 2 * 1024 * 1024L
    private val fields = mapOf(
        "GET /fapi/v1/positionSide/dual" to emptySet(),
        "GET /fapi/v1/accountConfig" to emptySet(),
        "GET /fapi/v1/symbolConfig" to setOf("symbol"),
        "GET /fapi/v1/leverageBracket" to setOf("symbol"),
        "POST /fapi/v1/marginType" to setOf("symbol", "marginType"),
        "POST /fapi/v1/leverage" to setOf("symbol", "leverage"),
        "GET /fapi/v1/income" to setOf("symbol", "incomeType", "startTime", "endTime", "page", "limit"),
        "GET /fapi/v1/userTrades" to setOf("symbol", "startTime", "endTime", "fromId", "orderId", "limit")
    )

    fun capture(row: JSONObject, request: Request, response: Response, syntheticKey: String) {
        val route = "${request.method} ${request.url.encodedPath}"
        val routeFields = fields[route] ?: return
        check(!row.has("r131_financial_receipt")) { "R131_DUPLICATE_RECEIPT" }
        // An unexpected credential or destination must never enter evidence.
        if (request.url.scheme != "https" || request.url.host != "demo-fapi.binance.com" ||
            request.header("X-MBX-APIKEY") != syntheticKey) {
            row.put("r131_financial_receipt", JSONObject().put("status", "NOT_CAPTURED_NON_SYNTHETIC"))
            return
        }
        val allowed = routeFields + setOf("timestamp", "recvWindow")
        val query = JSONArray()
        val form = JSONArray()
        var signaturePresent = false
        var omittedFields = 0
        val occurrences = mutableMapOf<String, Int>()
        fun add(target: JSONArray, name: String, value: String?) {
            when {
                name == "signature" -> signaturePresent = true
                name in allowed -> {
                    occurrences[name] = (occurrences[name] ?: 0) + 1
                    target.put(JSONObject().put("name", name).put("value", value ?: JSONObject.NULL))
                }
                else -> omittedFields++ // Never persist unexpected values or credentials.
            }
        }
        for (i in 0 until request.url.querySize) {
            add(query, request.url.queryParameterName(i), request.url.queryParameterValue(i))
        }
        val body = request.body
        if (body is FormBody) for (i in 0 until body.size) add(form, body.name(i), body.value(i))
        val unsupportedBody = body != null && body !is FormBody
        val duplicateFields = occurrences.values.count { it > 1 }
        val receipt = JSONObject().put("schema", "R131_FINANCIAL_RESPONSE_V1")
            .put("scope", "ISOLATED_MODEL_RESPONSE_NOT_HISTORIC_BINANCE")
            .put("query_parameters", query).put("form_parameters", form)
            .put("signature_present", signaturePresent)
            .put("signature_verified", row.optBoolean("signature_verified", false))
            .put("omitted_fields", omittedFields).put("duplicate_fields", duplicateFields)
            .put("parameters_complete", omittedFields == 0 && duplicateFields == 0 && !unsupportedBody)
            .put("http_status", response.code)
        // peekBody leaves the actual response available to the production caller.
        // A missing or oversized body fails the test instead of recording a truncated receipt.
        val responseBody = checkNotNull(response.body) { "R131_RESPONSE_BODY_MISSING" }
        val bytes = response.peekBody(MAX_BYTES + 1).bytes()
        check(bytes.size.toLong() <= MAX_BYTES) { "R131_RESPONSE_BODY_TOO_LARGE" }
        val declared = responseBody.contentLength()
        check(declared < 0 || declared == bytes.size.toLong()) { "R131_RESPONSE_BODY_LENGTH" }
        val sha = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }
        receipt.put("response_bytes", bytes.size).put("response_sha256", sha)
            .put("response_body_base64", Base64.getEncoder().encodeToString(bytes))
            .put("status", "CAPTURED")
        row.put("r131_financial_receipt", receipt)
    }
}
