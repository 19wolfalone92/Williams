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
    val cutoff=fixture.getLong("cutoff_ms")
    val endExclusive=fixture.optLong("end_exclusive_ms",(epoch/300000L+1)*300000L)
    private val cachedRows=mutableMapOf<Pair<String,String>,List<JSONArray>>()
    private val h1=3_600_000L
    private val m5=300_000L
    private fun rows(s:String,kind:String):List<JSONArray> {
        return cachedRows.getOrPut(s to kind) {
            val a=symbols.getJSONObject(s).getJSONObject(kind).getJSONArray("rows")
            (0 until a.length()).map { a.getJSONArray(it) }
        }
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
    /** Exact paired original market bars at a closed boundary. Only the
     * replay session may consume these, once that boundary is due. */
    fun batchAt(boundary:Long,approved:Set<String>):List<R65CausalExchangeLedger.Bar> {
        require(boundary% m5==0L && boundary>epoch && boundary<=endExclusive)
        require(symbols.keys().asSequence().toSet()==approved)
        fun source(s:String,kind:String):R65CausalExchangeLedger.Ohlc {
            val r=rows(s,kind).single{it.getLong(0)==boundary-m5 && it.getLong(6)==boundary-1}
            return R65CausalExchangeLedger.Ohlc(r.getString(1).toBigDecimal(),r.getString(2).toBigDecimal(),
                r.getString(3).toBigDecimal(),r.getString(4).toBigDecimal())
        }
        return approved.sorted().map{s->R65CausalExchangeLedger.Bar(s,boundary-m5,boundary-1,
            source(s,"klines"),source(s,"markPriceKlines"))}
    }
    private fun aggregate(rows:List<JSONArray>,start:Long,duration:Long,step:Long):JSONArray? {
        if(rows.size.toLong()!=duration/step || rows.withIndex().any{(i,r)->
            r.getLong(0)!=start+i*step || r.getLong(6)!=r.getLong(0)+step-1})return null
        fun d(r:JSONArray,i:Int)=r.getString(i).toBigDecimal()
        fun sum(i:Int)=rows.fold(BigDecimal.ZERO){acc,r->acc+d(r,i)}.toPlainString()
        return JSONArray().put(start).put(rows.first().getString(1))
            .put(rows.maxOf{d(it,2)}.toPlainString()).put(rows.minOf{d(it,3)}.toPlainString())
            .put(rows.last().getString(4)).put(sum(5)).put(start+duration-1).put(sum(7))
            .put(rows.sumOf{it.getLong(8)}).put(sum(9)).put(sum(10)).put("0")
    }
    /** Merge original prefix with authenticated tape, not a precomputed future
     * frame. Original H1 rows are replaced only in the tape's own time range.
     * Context blocks spanning cutoff use the original prefix + observed H1.
     */
    fun lifecycleRows(s:String,interval:String,at:Long,history:JSONObject):List<JSONArray> {
        require(at in epoch..endExclusive)
        fun historical(frame:String)=history.optJSONArray("$s:$frame")?.let{a->
            (0 until a.length()).map{a.getJSONArray(it)}.filter{it.getLong(6)<cutoff && it.getLong(6)<at}
        }.orEmpty()
        fun completedH1()=historical("1h")+observed(s,"closed_h1",at)
        val frame=when(interval) {
            "1h" -> completedH1()
            "5m" -> historical(interval)+observed(s,"klines",at)
            "15m","4h","6h","1d" -> {
                val duration=when(interval){"15m"->3*m5;"4h"->4*h1;"6h"->6*h1;else->24*h1}
                val step=if(interval=="15m")m5 else h1
                val source=if(step==m5)historical("5m")+observed(s,"klines",at) else completedH1()
                val extended=source.groupBy{it.getLong(0)/duration*duration}.toSortedMap().mapNotNull{(t,rs)->
                    if(t+duration<=cutoff || t+duration>at)null else aggregate(rs,t,duration,step)
                }
                historical(interval)+extended
            }
            else -> error("R67_UNSUPPORTED_CAUSAL_INTERVAL $interval")
        }
        check(frame.zipWithNext().all{(a,b)->a.getLong(0)<b.getLong(0)} && frame.all{it.getLong(6)<at})
        return frame
    }
    fun markRows(s:String,at:Long):List<JSONArray> = observed(s,"markPriceKlines",at)
    /** Model price increments, not historical exchangeInfo claims. Infer the
     * greatest power-of-ten quantum supported by original observed OHLC. */
    fun modeledTick(s:String,at:Long,history:JSONArray):String {
        val a=(0 until history.length()).map{history.getJSONArray(it)}.filter{it.getLong(6)<at}
        val scale=a.flatMap{r->(1..4).map{r.getString(it).toBigDecimal().stripTrailingZeros().scale()}}
            .maxOrNull()?.coerceAtLeast(0) ?: error("No observed price increments for $s")
        return BigDecimal.ONE.movePointLeft(scale).toPlainString()
    }
}
