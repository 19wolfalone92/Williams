package com.williamsbot
import java.io.File
fun main(args:Array<String>){
 var key="";val rows=ArrayList<ClosedMedianBar>();val expected=ArrayList<DoubleArray>();var total=0;var streams=0;var diff=0;var directionDiff=0;var restart=0
 fun flush(){if(rows.isEmpty())return
  val actual=exactSourceOscillators(rows.size,{rows[it].high!!},{rows[it].low!!});val accum=WilliamsMathAccumulator();var previous:ExactOscillatorPoint?=null
  for(i in rows.indices){val p=actual[i];val q=accum.append(rows[i]);val w=expected[i];val a=doubleArrayOf(p.ao,p.signal,p.ac)
   check(p.ao.toBits()==q.ao.toBits()&&p.ac.toBits()==q.ac.toBits());if(rows[i].openMs>=1730419200000L){total++;for(j in 0..2)if(a[j].toBits()!=w[j].toBits())diff++
    if(previous!=null&&i>0){val prev=expected[i-1];if(p.ao.compareTo(previous!!.ao)!=w[0].compareTo(prev[0])||p.ac.compareTo(previous!!.ac)!=w[2].compareTo(prev[2]))directionDiff++}}
   previous=p
  }
  val cut=rows.size-10;val a=IncrementalWilliamsMath();val b=IncrementalWilliamsMath();val initial=rows.subList(maxOf(0,cut-500),cut);a.update(key,initial);val ck=a.checkpoint()!!;check(b.restore(key,ck)){"restore $key"};val next=rows.subList(maxOf(0,cut-500),rows.size);check(a.update(key,next)==b.update(key,next)){"update $key"};check(a.checkpoint()!!.contentEquals(b.checkpoint()!!)){"checkpoint bytes $key"};val bad=ck.clone();bad[35]=(bad[35].toInt() xor 1).toByte();check(!b.restore(key,bad));restart++;streams++
 }
 File(args[0]).useLines{lines->lines.forEach{line->val x=line.split('\t');if(x[0]!=key){flush();key=x[0];rows.clear();expected.clear()};val h=x[2].toDouble();val l=x[3].toDouble();rows.add(ClosedMedianBar(x[1].toLong(),(h+l)/2,h,l));expected.add(doubleArrayOf(x[4].replace("nan","NaN").toDouble(),x[5].replace("nan","NaN").toDouble(),x[6].replace("nan","NaN").toDouble()))}};flush();println("streams=$streams bars=$total numeric_field_differences=$diff direction_differences=$directionDiff incremental_direct=EXACT restarts_corruption=$restart");check(diff==0&&directionDiff==0)
}
