package com.williamsbot
import java.math.BigDecimal

fun main() {
    var count=0;var fail=0
    generateSequence(::readLine).forEach { line ->
        val f=line.split('|');val side=f[0];val h=BigDecimal(f[2]);val l=BigDecimal(f[3]);val c=BigDecimal(f[4]);val step=BigDecimal.ONE.scaleByPowerOfTen(-c.scale())
        val prior=h.add(l).divide(BigDecimal.valueOf(2L)).toDouble()
        for (off in -1..1) {
            val x=c.add(step.multiply(BigDecimal.valueOf(off.toLong()))).toDouble()
            val bar=WilliamsWaveBar(3600000L,f[1].toDouble(),h.toDouble(),l.toDouble(),x)
            val mouth=if(side=="LONG") listOf(h.toDouble()*2,h.toDouble()*3,h.toDouble()*4) else listOf(l.toDouble()/2,l.toDouble()/3,l.toDouble()/4)
            val expected=off==(if(side=="LONG") 1 else -1)
            val actual=validWilliamsReversalBar(side,bar,prior,mouth,1.0)
            if(actual!=expected){fail++;println("FAIL $line offset=$off expected=$expected actual=$actual")}
            count++
        }
    }
    println("Kotlin extracted production WM1 predicate: ${count-fail}/$count PASS; $fail FAIL")
    check(fail==0)
}
