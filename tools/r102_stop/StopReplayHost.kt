package com.williamsbot

import java.io.File

/** Host transport for the existing typed reviewer; no exchange or Android lifecycle. */
fun main(args: Array<String>) {
    require(args.size == 1)
    val root = File(args[0])
    val cache = mutableMapOf<Pair<String,String>,List<WilliamsWaveBar>>()
    fun bars(symbol:String, frame:String, asof:Long):List<WilliamsWaveBar> {
        require(symbol.matches(Regex("[A-Z]+USDT")))
        val input = cache.getOrPut(symbol to frame) {
            File(root,"${symbol}_${frame}.tsv").readLines().map { row ->
                val v = row.split('\t');require(v.size==6)
                WilliamsWaveBar(v[0].toLong(),v[1].toDouble(),v[2].toDouble(),v[3].toDouble(),v[4].toDouble(),v[5].toDouble())
            }
        }
        val duration=if(frame=="H1") WILLIAMS_H1_MS else 4*WILLIAMS_H1_MS
        // Current fetchCandles expands H1/H4 to 500 closed bars, not 179/49.
        var lo=0;var hi=input.size
        while(lo<hi) {val mid=(lo+hi)/2;if(input[mid].t<=asof-duration) lo=mid+1 else hi=mid}
        return input.subList((lo-500).coerceAtLeast(0),lo)
    }
    generateSequence(::readLine).forEach { line ->
        val v=line.split('\t');require(v.size==10)
        val s=v[0];val direction=v[1];val asof=v[7].toLong()
        val r=reviewTc2StopCore(direction,v[2].toDouble(),v[3].toDouble(),v[4].toDouble(),v[5].toDouble(),v[6].toDouble(),v[8].toLong(),asof,bars(s,"H1",asof),bars(s,"H4",asof),campaignQuantity=v[9].toDouble())
        println(listOf(r.choice?.window?:0,r.choice?.reason?:"NONE",r.candidate?.stop?:"NONE",r.candidate?.reason?:"NONE",r.candidate?.fractalAtMs?:"NONE",if(r.blocker.isEmpty())"PROPOSE" else "DEFER",r.blocker.ifEmpty{"NONE"},r.knownAtMs?:"NONE",r.earliestPostEntryWindowCloseMs?:"NONE").joinToString("\t"))
        System.out.flush()
    }
}
