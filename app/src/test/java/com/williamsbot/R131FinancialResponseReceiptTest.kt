package com.williamsbot

import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.security.MessageDigest
import java.util.Base64
import java.nio.file.Files

class R131FinancialResponseReceiptTest {
    private val fakeKey = "fixture-only"
    private fun get(path: String, key: String = fakeKey) = Request.Builder()
        .url("https://demo-fapi.binance.com$path").header("X-MBX-APIKEY", key).build()
    private fun post(path: String, form: FormBody) = get(path).newBuilder().post(form).build()
    private fun response(request: Request, raw: ByteArray, code: Int = 200) = Response.Builder()
        .request(request).protocol(Protocol.HTTP_1_1).code(code).message("fixture")
        .body(raw.toResponseBody("application/json".toMediaType())).build()
    private fun receipt(request: Request, raw: ByteArray, code: Int = 200, verified: Boolean = true): JSONObject {
        val row = JSONObject().put("signature_verified", verified)
        response(request,raw,code).use { r ->
            R131FinancialResponseReceipt.capture(row,request,r,fakeKey)
            assertArrayEquals("Evidence must not consume production response",raw,r.body!!.bytes())
        }
        return row.getJSONObject("r131_financial_receipt")
    }
    private fun exact(q: JSONObject, raw: ByteArray) {
        assertEquals("CAPTURED",q.getString("status"))
        assertEquals(raw.size,q.getInt("response_bytes"))
        assertArrayEquals(raw,Base64.getDecoder().decode(q.getString("response_body_base64")))
        assertEquals(MessageDigest.getInstance("SHA-256").digest(raw).joinToString(""){ "%02x".format(it.toInt() and 255) },q.getString("response_sha256"))
    }
    @Test fun allEightRoutesCaptureExactBody() {
        val cases=listOf(
            get("/fapi/v1/positionSide/dual?timestamp=123&recvWindow=5000&signature=fixture-signature"),
            get("/fapi/v1/accountConfig?timestamp=123&signature=fixture-signature"),
            get("/fapi/v1/symbolConfig?symbol=BTCUSDT"),
            get("/fapi/v1/leverageBracket?symbol=BTCUSDT"),
            post("/fapi/v1/marginType",FormBody.Builder().add("symbol","BTCUSDT").add("marginType","ISOLATED").build()),
            post("/fapi/v1/leverage",FormBody.Builder().add("symbol","BTCUSDT").add("leverage","2").build()),
            get("/fapi/v1/income?startTime=1&endTime=2&page=1&limit=1000&incomeType=FUNDING_FEE"),
            get("/fapi/v1/userTrades?symbol=BTCUSDT&orderId=7&fromId=4&startTime=1&endTime=2&limit=99")
        )
        for (r in cases) {
            val raw="{\"x\":\"0.0000\",\"text\":\"проверка\"}\n".toByteArray()
            val q=receipt(r,raw);exact(q,raw);assertTrue(q.getBoolean("parameters_complete"))
            assertFalse(q.toString().contains("fixture-signature"));assertFalse(q.toString().contains(fakeKey))
        }
    }
    @Test fun formCapturesLeverageAndPreservesBody() {
        val r=post("/fapi/v1/leverage",FormBody.Builder().add("symbol","SOLUSDT").add("leverage","7").add("timestamp","1234").add("signature","never-store").build())
        val q=receipt(r,"{\"symbol\":\"SOLUSDT\",\"leverage\":7}".toByteArray())
        val a=q.getJSONArray("form_parameters");assertEquals(3,a.length());assertEquals("7",a.getJSONObject(1).getString("value"));assertTrue(q.getBoolean("signature_present"));assertFalse(q.toString().contains("never-store"))
    }
    @Test fun capturesQueryLimitsAndBoundsWithoutSignature() {
        val q=receipt(get("/fapi/v1/income?symbol=ETHUSDT&startTime=1&endTime=5&page=2&limit=17&signature=secret-value"),"[]".toByteArray())
        val a=q.getJSONArray("query_parameters");val m=(0 until a.length()).associate{a.getJSONObject(it).getString("name") to a.getJSONObject(it).getString("value")}
        assertEquals(mapOf("symbol" to "ETHUSDT","startTime" to "1","endTime" to "5","page" to "2","limit" to "17"),m);assertFalse(q.toString().contains("secret-value"))
    }
    @Test fun missingOrDuplicateFieldsAreNotClaimedComplete() {
        val q=receipt(get("/fapi/v1/userTrades?symbol=BTCUSDT&limit=1&limit=2&unexpected=do-not-log"),"[]".toByteArray())
        assertFalse(q.getBoolean("parameters_complete"));assertEquals(1,q.getInt("omitted_fields"));assertEquals(1,q.getInt("duplicate_fields"));assertFalse(q.toString().contains("do-not-log"))
    }
    @Test fun differentCredentialIsWithheld() {
        val q=receipt(get("/fapi/v1/accountConfig?signature=do-not-log", "different"),"{\"private\":1}".toByteArray(),403,false)
        assertEquals("NOT_CAPTURED_NON_SYNTHETIC",q.getString("status"));assertEquals(1,q.length())
    }
    @Test fun authFailureResponseNotMislabeledVerified() {
        val raw="{\"msg\":\"HMAC denied\"}".toByteArray();val q=receipt(get("/fapi/v1/accountConfig?signature=invalid"),raw,403,false)
        exact(q,raw);assertEquals(403,q.getInt("http_status"));assertFalse(q.getBoolean("signature_verified"))
    }
    @Test fun unsupportedRouteDoesNotCreateReceipt() {
        val r=get("/fapi/v1/time");val row=JSONObject();response(r,"{}".toByteArray()).use{R131FinancialResponseReceipt.capture(row,r,it,fakeKey)};assertFalse(row.has("r131_financial_receipt"))
    }
    @Test fun oversizedBodyFailsWithoutPartialReceipt() {
        val r=get("/fapi/v1/accountConfig");val row=JSONObject();response(r,ByteArray(2*1024*1024+1)).use {
            val ex=assertThrows(IllegalStateException::class.java){R131FinancialResponseReceipt.capture(row,r,it,fakeKey)}
            assertEquals("R131_RESPONSE_BODY_TOO_LARGE",ex.message);assertFalse(row.has("r131_financial_receipt"))
        }
    }
    @Test fun actualEvidenceSpoolCommitsExactReceiptBeforeWatermark() {
        val temp=Files.createTempFile("wb131-receipt", ".jsonl").toFile()
        try {
            val spool=R71EvidenceSpool(temp); val raw="[ { \"leverage\": 7 } ]".toByteArray();val r=get("/fapi/v1/symbolConfig?symbol=SOLUSDT");val row=JSONObject().put("signature_verified",true)
            response(r,raw).use { R131FinancialResponseReceipt.capture(row,r,it,fakeKey) }
            spool.append(row.toString(),r.url.encodedPath);val mark=spool.count
            spool.append(JSONObject().put("future",true).toString(),r.url.encodedPath)
            val read=spool.readIndexed(r.url.encodedPath,mark){it.toList()};assertEquals(1,read.size);exact(JSONObject(read.single()).getJSONObject("r131_financial_receipt"),raw)
        } finally { temp.delete() }
    }
}
