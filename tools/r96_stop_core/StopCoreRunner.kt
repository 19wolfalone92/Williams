package com.williamsbot
import java.io.File
fun main(args:Array<String>){
    val root=File(args[0]);val h1cache=mutableMapOf<String,List<WilliamsWaveBar>>();val h4cache=mutableMapOf<String,List<WilliamsWaveBar>>()
    fun load(s:String,f:String)=File(root,"${s}_${f}.tsv").readLines().map{val x=it.split('\t');WilliamsWaveBar(x[0].toLong(),x[1].toDouble(),x[2].toDouble(),x[3].toDouble(),x[4].toDouble(),x[5].toDouble())}
    fun fields(r:Tc2StopCoreResult):List<Any> = listOf(r.choice?.window?:0,r.choice?.reason?:"NONE",r.candidate?.stop?:"NONE",r.candidate?.reason?:"NONE",r.candidate?.fractalAtMs?:"NONE",if(r.blocker.isEmpty())"PROPOSE" else "DEFER",r.blocker.ifEmpty{"NONE"},r.knownAtMs?:"NONE",r.earliestPostEntryWindowCloseMs?:"NONE")
    File(root,"fixtures.tsv").forEachLine { row ->
        val v=row.split('\t');val h1=h1cache.getOrPut(v[2]){load(v[2],"H1")};val h4=h4cache.getOrPut(v[2]){load(v[2],"H4")};val asof=v[3].toLong();val end=v[12].toInt()
        require(h1[end-1].t+WILLIAMS_H1_MS<=asof && (end==h1.size || h1[end].t+WILLIAMS_H1_MS>asof))
        val h1runtime=h1.subList(v[11].toInt(),end).takeLast(179);val h4runtime=h4.filter{it.t+4*WILLIAMS_H1_MS<=asof}.takeLast(49)
        fun eval(a:Boolean)=reviewTc2StopCore(v[4],v[5].toDouble(),v[6].toDouble(),v[7].toDouble(),v[8].toDouble(),v[9].toDouble(),v[10].toLong(),asof,h1runtime,h4runtime,fractalFirst=a)
        println((listOf(v[0],v[1])+fields(eval(true))+fields(eval(false))).joinToString("\t"))
    }
}
