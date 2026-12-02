package com.williamsbot

import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/** Read-only public historical inputs. They contain no account, order or signal.
 * SHA binds the original response bytes; generated funding payments remain a
 * model, not Binance private-account receipts. Full M1 candles appear at close.
 */
internal class R68OriginalFinancialTape private constructor(mark:JSONObject,funding:JSONObject) {
    val startMs=mark.getLong("start_ms")
    val endExclusiveMs=mark.getLong("end_exclusive_ms")
    private val rows=linkedMapOf<String,MutableList<JSONArray>>()
    val fundingInputs:List<R65CausalExchangeLedger.Funding>
    val symbols:Set<String> get()=rows.keys.toSet()
    init {
        require(startMs>0 && startMs%60_000L==0L && endExclusiveMs>startMs &&
            endExclusiveMs%60_000L==0L && mark.getString("interval")=="1m")
        require(funding.getLong("start_ms")==startMs && funding.getLong("end_exclusive_ms")==endExclusiveMs)
        val requests=mark.getJSONArray("requests")
        for(i in 0 until requests.length()) {
            val r=requests.getJSONObject(i);require(!r.getBoolean("isError"))
            val symbol=r.getJSONObject("request").getString("symbol")
            val data=r.getJSONArray("result")
            for(j in 0 until data.length())rows.getOrPut(symbol){mutableListOf()}.add(data.getJSONArray(j))
        }
        require(rows.size==15)
        for((_,data) in rows) {
            require(data.size.toLong()==(endExclusiveMs-startMs)/60_000L)
            for((i,r) in data.withIndex()) {
                require(r.length()==12 && r.getLong(0)==startMs+i*60_000L && r.getLong(6)==r.getLong(0)+59_999L)
                R65CausalExchangeLedger.Ohlc(r.getString(1).toBigDecimal(),r.getString(2).toBigDecimal(),
                    r.getString(3).toBigDecimal(),r.getString(4).toBigDecimal())
            }
        }
        val observedSymbols=mutableSetOf<String>()
        val inputs=mutableListOf<R65CausalExchangeLedger.Funding>()
        val rates=funding.getJSONArray("requests")
        for(i in 0 until rates.length()) {
            val r=rates.getJSONObject(i);require(!r.getBoolean("isError"))
            val symbol=r.getString("symbol");require(observedSymbols.add(symbol) && symbol in symbols)
            val data=r.getJSONArray("result")
            for(j in 0 until data.length()) {
                val f=data.getJSONObject(j);require(f.getString("symbol")==symbol)
                val item=R65CausalExchangeLedger.Funding(symbol,f.getLong("fundingTime"),
                    f.getString("fundingRate").toBigDecimal(),f.getString("markPrice").toBigDecimal())
                require(item.timeMs in startMs until endExclusiveMs && item.mark.signum()>0 && item.rate.abs()<=java.math.BigDecimal.ONE)
                inputs.add(item)
            }
        }
        require(observedSymbols==symbols && inputs.map{it.symbol to it.timeMs}.distinct().size==inputs.size)
        fundingInputs=inputs.sortedWith(compareBy({it.timeMs},{it.symbol}))
    }
    fun markRows(symbol:String,at:Long):List<JSONArray> {
        require(at in startMs..endExclusiveMs)
        return rows.getValue(symbol).filter{it.getLong(6)<at}.map{JSONArray(it.toString())}
    }
    companion object {
        const val MARK_SHA="93abdf6006b7c1e2c8d1418f854df6da0c210fea08114e1e5a73c38435589451"
        const val FUNDING_SHA="f46ddea60bdc3e31fd749ccd15e132b0be924e5815dd28865b29e1a3bae78750"
        fun original(mark:ByteArray,funding:ByteArray):R68OriginalFinancialTape = checked(mark,funding,MARK_SHA,FUNDING_SHA)
        // Extended test inputs are verified against original archives by the host builder.
        fun checked(mark:ByteArray,funding:ByteArray,markSha:String,fundingSha:String):R68OriginalFinancialTape {
            require(listOf(markSha,fundingSha).all { it.matches(Regex("[0-9a-f]{64}")) })
            fun hash(raw:ByteArray)=MessageDigest.getInstance("SHA-256").digest(raw)
                .joinToString(""){"%02x".format(it.toInt() and 255)}
            require(hash(mark)==markSha && hash(funding)==fundingSha) { "R68_ORIGINAL_FINANCIAL_DIGEST" }
            return R68OriginalFinancialTape(JSONObject(String(mark,Charsets.UTF_8)),JSONObject(String(funding,Charsets.UTF_8)))
        }
    }
}
