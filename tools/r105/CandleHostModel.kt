package com.williamsbot
internal data class CandleN(
    val t: Long,
    val o: Double,
    val h: Double,
    val l: Double,
    val c: Double,
    val v: Double,
    val exchangeClosed: Boolean = true // REST/history defaults; WS must provide k.x
)
