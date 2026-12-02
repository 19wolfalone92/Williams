package com.williamsbot

import java.util.ArrayDeque
import java.util.Collections
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.security.MessageDigest

internal const val WILLIAMS_ALLIGATOR_WARMUP_BARS = 500
internal fun canonicalAlligatorWarmupReady(closedBars: Int): Boolean =
    closedBars >= WILLIAMS_ALLIGATOR_WARMUP_BARS

internal data class ClosedMedianBar(val openMs:Long,val median:Double)
internal data class WilliamsMathPoint(val ao:Double,val ac:Double,
    val jaw:Double?,val teeth:Double?,val lips:Double?)

/** Constant-size sliding windows. Resum the 5/34/5 values in their canonical
 * order, rather than accumulating subtraction rounding drift across years.
 * That preserves the existing exact AO zero/colour comparison semantics. */
private class ExactRollingWindow(private val length:Int) {
    private val values=ArrayDeque<Double>(length)
    fun push(value:Double) {
        if(values.size==length) values.removeFirst()
        values.addLast(value)
    }
    fun writeTo(out:DataOutputStream) {
        out.writeInt(values.size)
        values.forEach { out.writeDouble(it) }
    }
    fun readFrom(input:DataInputStream) {
        val n=input.readInt()
        require(n in 0..length)
        values.clear()
        repeat(n) {
            val value=input.readDouble()
            require(!value.isInfinite())
            values.addLast(value)
        }
    }
    fun mean():Double {
        if(values.size!=length) return Double.NaN
        var sum=0.0
        for(value in values) {
            if(!value.isFinite()) return Double.NaN
            sum+=value
        }
        return (sum/length).takeIf { it.isFinite() } ?: Double.NaN
    }
}

private class ShiftedSmma(private val period:Int,private val displacement:Int) {
    private var count=0
    private var seed=0.0
    private var raw=Double.NaN
    private val tail=ArrayDeque<Double>(displacement+1)
    fun writeTo(out:DataOutputStream) {
        out.writeInt(count)
        out.writeDouble(seed)
        out.writeDouble(raw)
        out.writeInt(tail.size)
        tail.forEach { out.writeDouble(it) }
    }
    fun readFrom(input:DataInputStream) {
        count=input.readInt()
        seed=input.readDouble()
        raw=input.readDouble()
        val n=input.readInt()
        require(count>=0 && seed.isFinite() && seed>=0.0 && !raw.isInfinite())
        require(n==minOf(count,displacement))
        require(if(count<period) raw.isNaN() else raw.isFinite() && raw>0.0)
        tail.clear()
        repeat(n) {
            val value=input.readDouble()
            require(!value.isInfinite() && (value.isNaN() || value>0.0))
            tail.addLast(value)
        }
    }
    fun push(median:Double):Double? {
        count++
        if(count<=period) {
            seed+=median
            if(count==period && seed.isFinite()) raw=seed/period
        } else if(raw.isFinite()) raw=(raw*(period-1)+median)/period
        tail.addLast(raw)
        return if(tail.size>displacement) tail.removeFirst().takeIf { it.isFinite() } else null
    }
}

/** One new confirmed candle advances bounded indicator state; no historical
 * look-ahead and no previous point is changed. The seed is the first input
 * bar; a shifted window/correction must explicitly rebuild from its own seed. */
internal class WilliamsMathAccumulator {
    private val fast=ExactRollingWindow(5)
    private val slow=ExactRollingWindow(34)
    private val acceleration=ExactRollingWindow(5)
    private val jaw=ShiftedSmma(13,8)
    private val teeth=ShiftedSmma(8,5)
    private val lips=ShiftedSmma(5,3)
    private var lastOpen=Long.MIN_VALUE
    internal fun writeTo(out:DataOutputStream) {
        out.writeLong(lastOpen)
        fast.writeTo(out);slow.writeTo(out);acceleration.writeTo(out)
        jaw.writeTo(out);teeth.writeTo(out);lips.writeTo(out)
    }
    internal fun readFrom(input:DataInputStream,expectedLast:Long) {
        lastOpen=input.readLong()
        require(lastOpen==expectedLast)
        fast.readFrom(input);slow.readFrom(input);acceleration.readFrom(input)
        jaw.readFrom(input);teeth.readFrom(input);lips.readFrom(input)
    }
    fun append(bar:ClosedMedianBar):WilliamsMathPoint {
        require(bar.openMs>lastOpen && bar.median.isFinite() && bar.median>0.0)
        lastOpen=bar.openMs
        fast.push(bar.median); slow.push(bar.median)
        val ao=(fast.mean()-slow.mean()).takeIf { it.isFinite() } ?: Double.NaN
        acceleration.push(ao)
        val ac=ao-acceleration.mean()
        return WilliamsMathPoint(ao,ac,jaw.push(bar.median),teeth.push(bar.median),lips.push(bar.median))
    }
}

/** Bounded current chart window. An exact overlapping suffix plus new closed
 * candles advances the existing accumulator; corrections/prepends/key changes
 * rebuild from the supplied seed. A shorter historical viewport does not
 * rewind the live recursive state. */
internal class IncrementalWilliamsMath {
    private var key=""
    private var input:List<ClosedMedianBar> = emptyList()
    private var output:List<WilliamsMathPoint> = emptyList()
    private var accumulator=WilliamsMathAccumulator()
    var seedOpenMs:Long?=null
        private set
    var appendedPoints:Long=0L
        private set
    var rebuilds:Long=0L
        private set
    @Synchronized fun isForKey(expectedKey:String):Boolean = key==expectedKey && input.isNotEmpty()

    /**
     * Versioned, checksummed checkpoint of the actual recursive accumulator
     * and its bounded output window. Binary doubles retain the exact bits;
     * JSON rounding or reseeding at a shifted viewport would change math.
     * The caller must fence storage by the authoritative OHLCV revision.
     */
    @Synchronized fun checkpoint():ByteArray? {
        if(input.size !in 1..6000 || output.size!=input.size || key.length>512) return null
        val body=ByteArrayOutputStream()
        DataOutputStream(body).use { out ->
            out.writeInt(1)
            out.writeUTF(key)
            out.writeLong(requireNotNull(seedOpenMs))
            out.writeInt(input.size)
            input.forEachIndexed { i,bar ->
                out.writeLong(bar.openMs);out.writeDouble(bar.median)
                val p=output[i]
                out.writeDouble(p.ao);out.writeDouble(p.ac)
                out.writeDouble(p.jaw ?: Double.NaN)
                out.writeDouble(p.teeth ?: Double.NaN)
                out.writeDouble(p.lips ?: Double.NaN)
            }
            accumulator.writeTo(out)
        }
        val payload=body.toByteArray()
        return MessageDigest.getInstance("SHA-256").digest(payload)+payload
    }

    /** Parse into temporary objects; failure leaves the existing state intact. */
    @Synchronized fun restore(expectedKey:String,checkpoint:ByteArray):Boolean {
        if(checkpoint.size !in 33..400_000 || expectedKey.length>512) return false
        return try {
            val body=checkpoint.copyOfRange(32,checkpoint.size)
            require(MessageDigest.isEqual(checkpoint.copyOfRange(0,32),
                MessageDigest.getInstance("SHA-256").digest(body)))
            DataInputStream(ByteArrayInputStream(body)).use { data ->
                require(data.readInt()==1 && data.readUTF()==expectedKey)
                val seed=data.readLong()
                val n=data.readInt()
                require(n in 1..6000 && seed>0)
                val bars=ArrayList<ClosedMedianBar>(n)
                val points=ArrayList<WilliamsMathPoint>(n)
                fun readValue():Double = data.readDouble().also { require(!it.isInfinite()) }
                fun readLine():Double? = readValue().let { if(it.isNaN()) null else it.also { v -> require(v>0.0) } }
                repeat(n) {
                    val open=data.readLong()
                    val median=readValue()
                    require(open>=seed && open>(bars.lastOrNull()?.openMs ?: 0L) && median.isFinite() && median>0.0)
                    bars.add(ClosedMedianBar(open,median))
                    points.add(WilliamsMathPoint(readValue(),readValue(),readLine(),readLine(),readLine()))
                }
                val state=WilliamsMathAccumulator()
                state.readFrom(data,bars.last().openMs)
                require(data.read()==-1)
                key=expectedKey
                input=bars
                output=Collections.unmodifiableList(points)
                accumulator=state
                seedOpenMs=seed
                true
            }
        } catch (_:Exception) { false }
    }

    @Synchronized fun update(nextKey:String,bars:List<ClosedMedianBar>):List<WilliamsMathPoint> {
        val next=bars.toList()
        require(next.all { it.openMs>0L && it.median.isFinite() && it.median>0.0 })
        require(next.zipWithNext().all { (a,b)->b.openMs>a.openMs })
        if(next.isEmpty()) return emptyList()
        if(nextKey==key && next==input) return output

        // The chart is a moving bounded window. When its first candle rolls
        // forward, retain the recursive SMMA/rolling-window state if the new
        // input is an exact suffix of the previous snapshot plus new bars.
        // Re-seeding at the new first visible candle changes Alligator values
        // and needlessly recalculates every point on each candle close.
        val overlapStart=if(nextKey==key && input.isNotEmpty())
            input.binarySearchBy(next.first().openMs) { it.openMs }.takeIf { it>=0 }
        else null
        if(overlapStart!=null) {
            val overlapCount=minOf(input.size-overlapStart,next.size)
            val matches=(0 until overlapCount).all { offset ->
                input[overlapStart+offset]==next[offset]
            }
            if(matches) {
                // A historical chart viewport may request only a subrange.
                // Return its existing projection without rewinding the live
                // accumulator or changing the latest processed candle.
                if(overlapCount==next.size) {
                    return Collections.unmodifiableList(
                        ArrayList(output.subList(overlapStart,overlapStart+overlapCount))
                    )
                }
                val result=ArrayList<WilliamsMathPoint>(next.size)
                result.addAll(output.subList(overlapStart,input.size))
                for(i in overlapCount until next.size) result.add(accumulator.append(next[i]))
                appendedPoints+=(next.size-overlapCount).toLong()
                input=next
                output=Collections.unmodifiableList(result)
                return output
            }
        }

        // A correction, prepend, symbol/frame change or non-overlapping range
        // invalidates the recursive seed. Rebuild once from the supplied
        // closed snapshot; later appends/slides remain incremental.
        val state=WilliamsMathAccumulator()
        val result=ArrayList<WilliamsMathPoint>(next.size)
        next.forEach { result+=state.append(it) }
        key=nextKey
        input=next
        accumulator=state
        seedOpenMs=next.first().openMs
        output=Collections.unmodifiableList(result)
        rebuilds++
        appendedPoints+=next.size.toLong()
        return output
    }
}
