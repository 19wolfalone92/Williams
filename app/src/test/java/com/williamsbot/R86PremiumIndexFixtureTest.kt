package com.williamsbot

import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class R86PremiumIndexFixtureTest {
    private data class Quote(val state:String,val at:Long,val symbol:String,val close:Long,val price:String)
    private fun saved():Map<String,List<Quote>> = javaClass.classLoader!!
        .getResourceAsStream("r86_premium_index_saved_quotes.tsv")!!.bufferedReader().useLines { lines ->
            lines.drop(1).map { line ->
                val a=line.split('\t'); assertEquals(7,a.size)
                assertEquals("05dd6a9ce112c062ca802b305e47492691af6c75e978c346e21fed6207959e25",a[6])
                assertEquals(a[3].toLong()+299999L,a[4].toLong())
                Quote(a[0],a[1].toLong(),a[2],a[4].toLong(),a[5]).also { assertTrue(it.close<it.at) }
            }.toList().groupBy { it.state }
        }

    @Test fun allQuotesHaveUniqueIdentityAndSameCausalCutoff() {
        assertEquals(setOf("pending_actual","open_saved_state"),saved().keys)
        for ((_,rows) in saved()) {
            assertEquals(15,rows.size);assertEquals(1,rows.map { it.at }.toSet().size)
            val marks=rows.associate { it.symbol to it.price }
            assertEquals(15,marks.size)
            val calls=mutableListOf<String>()
            val all=r86PremiumIndexRows(null,marks.keys.toList()) { calls+=it;marks.getValue(it) }
            assertEquals(marks,all.associate { it.getValue("symbol") to it.getValue("markPrice") })
            assertEquals(marks.keys.toList(),calls)
            for (s in marks.keys) assertEquals(all.single { it["symbol"]==s },
                r86PremiumIndexRows(s,marks.keys.toList(),marks::getValue).single())
            assertTrue(runCatching { r86PremiumIndexRows(null,listOf("SOLUSDT","SOLUSDT"),marks::getValue) }.isFailure)
            assertTrue(runCatching { r86PremiumIndexRows("UNKNOWNUSDT",marks.keys.toList(),marks::getValue) }.isFailure)
            assertTrue(runCatching { r86PremiumIndexRows(null,marks.keys.toList()) { if(it=="SOLUSDT") "0" else marks.getValue(it) } }.isFailure)
            assertTrue(runCatching { r86PremiumIndexRows(null,marks.keys.toList()) { if(it=="SOLUSDT") error("missing source") else marks.getValue(it) } }.isFailure)
        }
    }

    @Test fun r88InvalidMarkValuesRejectEachSymbolInBulkAndSingleProjection() {
        for ((state,rows) in saved()) {
            val marks=rows.associate { it.symbol to it.price }
            for (symbol in marks.keys) for (fault in listOf("", "not-a-number", "-1")) {
                for (requested in listOf<String?>(null,symbol)) {
                    val failure=runCatching { r86PremiumIndexRows(requested,marks.keys.toList()) {
                        if (it==symbol) fault else marks.getValue(it)
                    } }.exceptionOrNull()
                    assertEquals("$state/$symbol/$fault/$requested", "R86_INVALID_MARK $symbol",failure?.message)
                }
            }
        }
    }

    @Test fun actualAdapterAcceptsCompleteBulkAndRejectsEmptyMissingOrDuplicateIdentities() {
        val required=setOf("SOLUSDT","LTCUSDT")
        for ((state,rows) in saved()) {
            val marks=rows.associate { it.symbol to it.price }
            val complete=r86PremiumIndexRows(null,marks.keys.toList(),marks::getValue)
            val settings=JSONArray(marks.keys.map { JSONObject().put("symbol",it)
                .put("leverage",2).put("marginType","ISOLATED").put("maxNotionalValue","1000000") })
            for (fault in listOf("complete","empty","missing_open_or_pending","missing_proposal","duplicate_open_or_pending","duplicate_proposal")) {
                val response=when(fault) {
                    "empty" -> emptyList()
                    "missing_open_or_pending" -> complete.filter { it["symbol"]!="SOLUSDT" }
                    "missing_proposal" -> complete.filter { it["symbol"]!="LTCUSDT" }
                    "duplicate_open_or_pending" -> complete+complete.single { it["symbol"]=="SOLUSDT" }
                    "duplicate_proposal" -> complete+complete.single { it["symbol"]=="LTCUSDT" }
                    else -> complete
                }
                val reads=mutableListOf<String>()
                val client=OkHttpClient.Builder().addInterceptor { chain ->
                    val request=chain.request()
                    assertEquals("GET",request.method)
                    assertEquals("demo-fapi.binance.com",request.url.host)
                    val body=when(request.url.encodedPath) {
                        "/fapi/v1/time" -> JSONObject().put("serverTime",System.currentTimeMillis()).toString()
                        "/fapi/v1/symbolConfig" -> {
                            assertNull(request.url.queryParameter("symbol"));reads+="settings";settings.toString()
                        }
                        "/fapi/v1/premiumIndex" -> {
                            assertNull(request.url.queryParameter("symbol"));reads+="marks"
                            JSONArray(response.map { JSONObject(it) }).toString()
                        }
                        else -> error("unexpected ${request.url.encodedPath}")
                    }
                    Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .body(body.toResponseBody()).build()
                }.build()
                val result=runCatching { BinanceUsdMFuturesTestnetAdapter("test-key","test-secret",client)
                    .halfMarginSymbolConfigurations(required) }
                assertEquals(listOf("settings","marks"),reads)
                if(fault=="complete") {
                    val got=result.getOrThrow();assertEquals(required,got.keys)
                    required.forEach { assertEquals(marks.getValue(it),got.getValue(it).getString("mark_price")) }
                } else assertTrue("$state/$fault: $result",result.exceptionOrNull()?.message
                    ?.contains("Missing or ambiguous half-margin symbol identity")==true)
            }
        }
    }
}
