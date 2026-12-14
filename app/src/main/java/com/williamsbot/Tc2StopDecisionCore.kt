package com.williamsbot

import kotlin.math.max

internal data class WilliamsH1ShockVeto(
    val block: Boolean, val freshCounterExtreme: Boolean,
    val rangeOverMedian: Double, val closeLocation: Double
)
internal fun williamsH1CounterImpulseVeto(
    direction:String, lastFive:List<WilliamsWaveBar>, lastTwelve:List<WilliamsWaveBar>
):WilliamsH1ShockVeto {
    require(direction in setOf("LONG","SHORT") && lastFive.size==5 && lastTwelve.size==12)
    val recent=lastFive.last()
    val previous=lastFive.dropLast(1)
    val ranges=lastTwelve.map { it.h-it.l }.sorted()
    val median=(ranges[5]+ranges[6])/2.0
    val range=recent.h-recent.l
    val closeLocation=if(range>0) ((recent.c-recent.l)/range).coerceIn(0.0,1.0) else 0.5
    val freshCounterExtreme=if(direction=="LONG") recent.l<previous.minOf { it.l }
        else recent.h>previous.maxOf { it.h }
    val ratio=if(median>0) range/median else 0.0
    return WilliamsH1ShockVeto(freshCounterExtreme && ratio>=1.5 &&
        (if(direction=="LONG") closeLocation<=0.25 else closeLocation>=0.75),
        freshCounterExtreme,ratio,closeLocation)
}


/** Shared typed review filters. Same rules as the existing production JSON reviewer.
 * No order authority; no wave hypothesis is used as a decision input. */
internal data class Tc2StopFilters(val fiveAfterEntry:Boolean,val chosenAfterEntry:Boolean,
    val h4Adverse:Boolean,val median:Double,val fullRangeGuard:Double,val minDistance:Double,
    val distance:Double,val shock:WilliamsH1ShockVeto,val closeMedian:Double,val adverseMomentum:Boolean)
internal fun tc2StopReviewFilters(direction:String,openedAtMs:Long,mark:Double,tick:Double,
    h1:List<WilliamsWaveBar>,h4:List<WilliamsWaveBar>,window:Int,candidate:FuturesStopTrailProposal):Tc2StopFilters {
    val lastFive=h1.takeLast(5);val lastH4=h4.takeLast(2);val last12H1=h1.takeLast(12)
    val a=lastH4[0];val b=lastH4[1]
    val bar=candidate.reason.startsWith("TC2_LAST_")
    val ranges=last12H1.map { it.h-it.l }.sorted();val med=(ranges[5]+ranges[6])/2.0
    val fullRangeGuard=if(bar) 1.1 else 0.5
    val closeMedian=lastFive.map { it.c }.sorted()[2];val lastClose=lastFive.last().c;val priorClose=lastFive[lastFive.lastIndex-1].c
    return Tc2StopFilters(lastFive.all { it.t>=openedAtMs },h1.takeLast(window).all { it.t>=openedAtMs },
        if(direction=="LONG") b.l<a.l && b.c<a.c else b.h>a.h && b.c>a.c,
        med,fullRangeGuard,max(2.0*tick,med*fullRangeGuard),if(direction=="LONG") mark-candidate.stop else candidate.stop-mark,
        williamsH1CounterImpulseVeto(direction,lastFive,last12H1),closeMedian,
        if(direction=="LONG") lastClose<=closeMedian && lastClose<priorClose else lastClose>=closeMedian && lastClose>priorClose)
}
internal data class Tc2StopCoreResult(val choice:Tc2AdaptiveBarChoice?,val candidate:FuturesStopTrailProposal?,
    val blocker:String,val knownAtMs:Long?,val earliestPostEntryWindowCloseMs:Long?)
/** JSON-free research evaluation of the same original policy. Both basis variants
 * are supported explicitly for comparison; production planner default is unchanged. */
internal fun reviewTc2StopCore(direction:String,oldStop:Double,entry:Double,initialStop:Double?,mark:Double,tick:Double,
    openedAtMs:Long,asOfMs:Long,h1Input:List<WilliamsWaveBar>,h4Input:List<WilliamsWaveBar>,
    feeAndSlippagePct:Double=.0035,campaignQuantity:Double?=null,fractalFirst:Boolean=true):Tc2StopCoreResult {
    fun refuse(reason:String,choice:Tc2AdaptiveBarChoice?=null,candidate:FuturesStopTrailProposal?=null,
        known:Long?=null,earliest:Long?=null)=Tc2StopCoreResult(choice,candidate,reason,known,earliest)
    if(direction !in setOf("LONG","SHORT") || openedAtMs<=0L || asOfMs<=0L ||
        !listOf(oldStop,entry,mark,tick,feeAndSlippagePct).all { it.isFinite() } ||
        oldStop<=0.0 || entry<=0.0 || mark<=0.0 || tick<=0.0 || feeAndSlippagePct<0.0 || feeAndSlippagePct>0.1)
        return refuse("INVALID_STOP_REVIEW_INPUT")
    if(campaignQuantity!=null && (!campaignQuantity.isFinite() || campaignQuantity<=0.0))
        return refuse("INVALID_EXCHANGE_CAMPAIGN_QUANTITY")
    val h1=runCatching { closedWilliamsWaveBars(h1Input,"1h",asOfMs) }.getOrNull()
        ?:return refuse("CLOSED_H1_HISTORY_NOT_VERIFIED")
    val h4=runCatching { closedWilliamsWaveBars(h4Input,"4h",asOfMs) }.getOrNull()
        ?:return refuse("CLOSED_H4_HISTORY_NOT_VERIFIED")
    val choice=chooseTc2AdaptiveBarWindow(direction,openedAtMs,h1,h4)
    val candidate=planWilliamsCampaignStop(direction,oldStop,entry,initialStop,mark,tick,openedAtMs,
        h1.map { FuturesTrailBar(it.t,it.h,it.l) },window=choice.window,feeAllowance=feeAndSlippagePct,
        fractalFirst=fractalFirst)?:return refuse("NO_NEW_CONFIRMED_H1_PROTECTION_STRUCTURE",choice)
    val bar=candidate.reason.startsWith("TC2_LAST_")
    val known=candidate.fractalAtMs?.let { it+3*WILLIAMS_H1_MS }?: (h1.last().t+WILLIAMS_H1_MS)
    val earliest=if(bar) ((openedAtMs+WILLIAMS_H1_MS-1)/WILLIAMS_H1_MS+choice.window)*WILLIAMS_H1_MS else known
    val f=tc2StopReviewFilters(direction,openedAtMs,mark,tick,h1,h4,choice.window,candidate)
    val sign=if(direction=="LONG") 1.0 else -1.0
    val oldNet=sign*(oldStop-entry)-entry*feeAndSlippagePct
    val newNet=sign*(candidate.stop-entry)-entry*feeAndSlippagePct
    val reason=when {
        bar && !f.chosenAfterEntry -> if(choice.window==5) "FIVE_CLOSED_H1_BARS_AFTER_ENTRY_NOT_YET_AVAILABLE" else "SELECTED_${choice.window}_CLOSED_H1_BARS_AFTER_ENTRY_NOT_YET_AVAILABLE"
        bar && f.h4Adverse -> "H4_CORRECTION_CAUTION_RETAIN_EXCHANGE_STOP"
        !f.median.isFinite() || f.median<=0.0 || f.distance<=f.minDistance -> "CANDIDATE_STOP_INSIDE_H1_PRICE_NOISE"
        bar && f.shock.block -> "UNCONFIRMED_H1_COUNTER_IMPULSE_RETAIN_SIGNED_STOP"
        bar && f.adverseMomentum -> "H1_ADVERSE_FIVE_BAR_CORRECTION_RETAIN_SIGNED_STOP"
        newNet+1e-12<oldNet -> "STOP_MUST_NEVER_WIDEN_TOTAL_CAMPAIGN_RISK"
        else -> ""
    }
    return Tc2StopCoreResult(choice,candidate,reason,known,earliest)
}
