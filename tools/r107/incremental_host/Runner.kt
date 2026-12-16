package com.williamsbot
fun main() {
 var pass=0; var fail=0
 for (method in IncrementalWilliamsMathTest::class.java.declaredMethods.filter { it.isAnnotationPresent(org.junit.Test::class.java) }.sortedBy { it.name }) {
  try { method.invoke(IncrementalWilliamsMathTest()); println("PASS ${method.name}"); pass++ }
  catch (e:Throwable) { println("FAIL ${method.name}: ${e.cause ?: e}"); fail++ }
 }
 println("PASS=$pass FAIL=$fail"); if(fail>0) kotlin.system.exitProcess(1)
}
