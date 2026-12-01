package com.williamsbot

import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal

/** Historical, observation-only exchange view. No signal/direction is a fixture input.
 * Each M5 row becomes observable at its close, never at the open of that row. */
internal class R65CausalMarketTape(private val fixture:JSONObject) {
    val caseId=fixture.getString("case_id")
    val symbol=fixture.getString("symbol")
    val epoch=fixture.getLong("observed_at_ms")
    private val symbols=fixture.getJSONObject("symbols")
    private val h1=3_600_000L
    private val m5=300_000L
    private fun rows(s:String,kind:String):List<JSONArray> {
        val a=symbols.getJSONObject(s).getJSONObject(kind).getJSONArray("rows")
        return (0 until a.length()).map { a.getJSONArray(it) }
    }
    private fun observed(s:String,kind:String,at:Long)=rows(s,kind).filter { it.getLong(6)<at }
    fun price(s:String,at:Long,mark:Boolean=false):String =
        checkNotNull(observed(s,if(mark) "markPriceKlines" else "klines",at).lastOrNull()) {
            "$s missing observed quote"
        }.getString(4)
    fun partialHour(s:String,at:Long):JSONArray? {
        val start=at/h1*h1
        val rows=observed(s,"klines",at).filter { it.getLong(0)>=start }
        if(rows.isEmpty())return null
        check(rows.withIndex().all { (i,r)->r.getLong(0)==start+i*m5 && r.getLong(6)==r.getLong(0)+m5-1 })
        fun d(r:JSONArray,i:Int)=r.getString(i).toBigDecimal()
        fun sum(i:Int)=rows.fold(BigDecimal.ZERO){acc,r->acc+d(r,i)}.toPlainString()
        return JSONArray().put(start).put(rows.first().getString(1))
            .put(rows.maxOf{d(it,2)}.toPlainString()).put(rows.minOf{d(it,3)}.toPlainString())
            .put(rows.last().getString(4)).put(sum(5)).put(start+h1-1).put(sum(7))
            .put(rows.sumOf{it.getLong(8)}).put(sum(9)).put(sum(10)).put("0")
    }
    /** Model price increments, not historical exchangeInfo claims. Infer the
     * greatest power-of-ten quantum supported by original observed OHLC. */
    fun modeledTick(s:String,at:Long,history:JSONArray):String {
        val a=(0 until history.length()).map{history.getJSONArray(it)}.filter{it.getLong(6)<at}
        val scale=a.flatMap{r->(1..4).map{r.getString(it).toBigDecimal().stripTrailingZeros().scale()}}
            .maxOrNull()?.coerceAtLeast(0) ?: error("No observed price increments for $s")
        return BigDecimal.ONE.movePointLeft(scale).toPlainString()
    }
}
