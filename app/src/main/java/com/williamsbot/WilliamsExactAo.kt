package com.williamsbot
import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode

// Exact source-price AO arithmetic. Candidate only until full runtime qualification.
internal fun exactAoAt(candles: List<CandleN>, index: Int): Double {
    if (index < 33 || index >= candles.size) return Double.NaN
    var fast = BigDecimal.ZERO
    var slow = BigDecimal.ZERO
    for (i in index - 33..index) {
        val h = candles[i].h
        val l = candles[i].l
        if (!h.isFinite() || !l.isFinite()) return Double.NaN
        val sum = BigDecimal.valueOf(h).add(BigDecimal.valueOf(l))
        slow = slow.add(sum)
        if (i >= index - 4) fast = fast.add(sum)
    }
    return fast.multiply(BigDecimal.valueOf(34)).subtract(slow.multiply(BigDecimal.valueOf(5)))
        .divide(BigDecimal.valueOf(340), MathContext(80, RoundingMode.HALF_EVEN)).toDouble()
}

// Sliding exact source-price sums. Null inputs invalidate only their window.
internal class ExactSourceAoWindow {
    private val ring = java.util.ArrayDeque<BigDecimal>(34)
    private var fast = BigDecimal.ZERO
    private var slow = BigDecimal.ZERO
    fun push(sum: BigDecimal): Double = numerator(sum)?.let { oscillatorDouble(it,340) } ?: Double.NaN
    fun numerator(sum: BigDecimal): BigDecimal? {
        if (ring.size >= 5) fast = fast.subtract(ring.elementAt(ring.size - 5))
        if (ring.size == 34) slow = slow.subtract(ring.removeFirst())
        ring.addLast(sum); fast = fast.add(sum); slow = slow.add(sum)
        return if (ring.size == 34) fast.multiply(BigDecimal.valueOf(34))
            .subtract(slow.multiply(BigDecimal.valueOf(5))) else null
    }
    fun writeTo(out: java.io.DataOutputStream) {
        out.writeInt(ring.size); ring.forEach { out.writeUTF(it.toString()) }
    }
    fun readFrom(input: java.io.DataInputStream) {
        val n=input.readInt(); require(n in 0..34)
        ring.clear(); fast=BigDecimal.ZERO; slow=BigDecimal.ZERO
        repeat(n) {
            val raw=input.readUTF(); require(raw.length<=1024)
            val v=BigDecimal(raw); require(v.signum()>0 && v.toDouble().isFinite())
            push(v)
        }
    }
}
internal fun exactMedianAoAt(values: List<Double>, index: Int): Double {
    if(index<33 || index>=values.size) return Double.NaN
    val window=values.subList(index-33,index+1)
    if(window.any { !it.isFinite() } || !window.sum().isFinite() || !window.takeLast(5).sum().isFinite()) return Double.NaN
    val state=ExactSourceAoWindow(); var result=Double.NaN
    for(v in window) result=state.push(BigDecimal.valueOf(v).multiply(BigDecimal.valueOf(2)))
    return result
}

// A fresh series for one immutable snapshot; no cross-snapshot cache or stale data.
internal fun exactAoSeries(candles: List<CandleN>): DoubleArray {
    val out = DoubleArray(candles.size) { Double.NaN }
    val ring = arrayOfNulls<BigDecimal>(34)
    val mc = MathContext(80, RoundingMode.HALF_EVEN)
    val five = BigDecimal.valueOf(5); val thirtyFour = BigDecimal.valueOf(34)
    val divisor = BigDecimal.valueOf(340)
    var fast = BigDecimal.ZERO; var slow = BigDecimal.ZERO
    var valid = 0
    for (i in candles.indices) {
        val h = candles[i].h; val l = candles[i].l
        val current = if (h.isFinite() && l.isFinite()) BigDecimal.valueOf(h).add(BigDecimal.valueOf(l)) else null
        if (i >= 5) ring[(i - 5) % 34]?.let { fast = fast.subtract(it) }
        if (i >= 34) ring[i % 34]?.let { slow = slow.subtract(it); valid-- }
        ring[i % 34] = current
        if (current != null) { fast = fast.add(current); slow = slow.add(current); valid++ }
        if (i >= 33 && valid == 34) out[i] = fast.multiply(thirtyFour).subtract(slow.multiply(five)).divide(divisor, mc).toDouble()
    }
    return out
}

// Keep the shared AO numerator through AC, so a mathematically flat AC bar
// cannot acquire a direction by subtracting two separately rounded doubles.
internal data class ExactOscillatorPoint(val ao:Double,val signal:Double,val ac:Double)
private val oscillatorMc = MathContext(80, RoundingMode.HALF_EVEN)
private fun oscillatorDouble(n:BigDecimal,d:Long)=n.divide(BigDecimal.valueOf(d),oscillatorMc).toDouble()
internal class ExactAcNumeratorWindow {
    private val values=java.util.ArrayDeque<BigDecimal>(5)
    fun push(n:BigDecimal?):ExactOscillatorPoint {
        if(n==null) { values.clear(); return ExactOscillatorPoint(Double.NaN,Double.NaN,Double.NaN) }
        if(values.size==5) values.removeFirst()
        values.addLast(n)
        val ao=oscillatorDouble(n,340)
        if(values.size!=5) return ExactOscillatorPoint(ao,Double.NaN,Double.NaN)
        val total=values.fold(BigDecimal.ZERO,BigDecimal::add)
        return ExactOscillatorPoint(ao,oscillatorDouble(total,1700),oscillatorDouble(n.multiply(BigDecimal.valueOf(5)).subtract(total),1700))
    }
    fun writeTo(out:java.io.DataOutputStream) { out.writeInt(values.size); values.forEach { out.writeUTF(it.stripTrailingZeros().toString()) } }
    fun readFrom(input:java.io.DataInputStream) {
        val count=input.readInt(); require(count in 0..5); values.clear()
        repeat(count) { val raw=input.readUTF(); require(raw.length<=1024); val n=BigDecimal(raw); require(n.toDouble().isFinite()); values.addLast(n) }
    }
}
internal fun exactSourceOscillators(size:Int,high:(Int)->Double,low:(Int)->Double):List<ExactOscillatorPoint> {
    val ring=arrayOfNulls<BigDecimal>(34); var fast=BigDecimal.ZERO; var slow=BigDecimal.ZERO; var valid=0
    val acceleration=ExactAcNumeratorWindow()
    return List(size) { i ->
        val h=high(i); val l=low(i)
        val cur=if(h.isFinite()&&l.isFinite()) BigDecimal.valueOf(h).add(BigDecimal.valueOf(l)) else null
        if(i>=5) ring[(i-5)%34]?.let { fast=fast.subtract(it) }
        if(i>=34) ring[i%34]?.let { slow=slow.subtract(it); valid-- }
        ring[i%34]=cur
        if(cur!=null) { fast=fast.add(cur); slow=slow.add(cur); valid++ }
        acceleration.push(if(i>=33&&valid==34) fast.multiply(BigDecimal.valueOf(34)).subtract(slow.multiply(BigDecimal.valueOf(5))) else null)
    }
}
internal fun exactWaveOscillators(bars:List<WilliamsWaveBar>)=exactSourceOscillators(bars.size,{bars[it].h},{bars[it].l})
internal fun exactCandleOscillators(bars:List<CandleN>)=exactSourceOscillators(bars.size,{bars[it].h},{bars[it].l})
internal fun exactAcAt(bars:List<CandleN>,index:Int):Double {
    if(index<37 || index>=bars.size) return Double.NaN
    return exactCandleOscillators(bars.subList(index-37,index+1)).last().ac
}
