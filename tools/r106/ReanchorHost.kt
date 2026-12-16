package com.williamsbot

fun main() {
    var count=0
    generateSequence(::readLine).forEach { line ->
        val f=line.split('|')
        val actual=provenTc2ReanchorPivot(f[0]=="1",f[1].toLong(),f[2].takeUnless { it=="null" }?.toLong())
        val expected=f[3].takeUnless { it=="null" }?.toLong()
        check(actual==expected) { "$line actual=$actual" }
        count++
    }
    println("Kotlin production chronology helper $count/$count PASS")
}
