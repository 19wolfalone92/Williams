package com.williamsbot

/** Test-only orchestration of the EXISTING peer. The caller serializes the
 * transport and market publication under one lock. Model time progresses at
 * real elapsed speed in Android, preserving production clock freshness checks.
 * No scanner decisions, production state or order parameters are injected here.
 */
internal class R67CausalReplaySession(
    private val peer:R65PendingExchange,
    val startMs:Long,
    private val endExclusiveMs:Long,
    private val batchAt:(Long)->List<R65CausalExchangeLedger.Bar>,
    funding:List<R65CausalExchangeLedger.Funding>
) {
    constructor(peer:R65PendingExchange,startMs:Long,endExclusiveMs:Long,
                batchAt:(Long)->List<R65CausalExchangeLedger.Bar>):this(peer,startMs,endExclusiveMs,batchAt,emptyList())
    var nowMs=startMs
        private set
    private var nextBoundary=(startMs/300_000L+1)*300_000L
    private var observedSeq=0L
    private var sent=0
    private val settlements=funding.filter{it.timeMs>=startMs && it.timeMs<endExclusiveMs}
        .groupBy{it.timeMs}.toSortedMap().entries.toList()
    private var nextSettlement=0
    private val boundaries=mutableListOf<Long>()
    private val fundingTimes=mutableListOf<Long>()
    private val frames=mutableListOf<Map<String,Any>>()
    init { require(startMs>0 && startMs<endExclusiveMs) }

    /** Each complete boundary commits before it is exposed to readers. A failed
     * boundary leaves the clock at the last successful observation. No skipping.
     * Capture per boundary, not just at the end of a delayed multi-bar tick.
     */
    @Synchronized fun advanceTo(targetMs:Long) {
        require(targetMs>=nowMs && targetMs<endExclusiveMs) { "R67_REPLAY_CLOCK_RANGE" }
        while(true) {
            val settlement=settlements.getOrNull(nextSettlement)
            if(settlement!=null && settlement.key<=minOf(nextBoundary,targetMs)) {
                val atBoundary=settlement.key==nextBoundary
                val batch=if(atBoundary)peer.advanceWithFunding(batchAt(nextBoundary),settlement.value,settlement.key,observedSeq)
                    else peer.settleFunding(settlement.value,settlement.key,observedSeq)
                frames.addAll(batch.frames);observedSeq=batch.lastSequence
                nowMs=settlement.key;nextSettlement++
                fundingTimes.add(settlement.key)
                if(atBoundary){ boundaries.add(nextBoundary);nextBoundary+=300_000L }
                continue
            }
            if(nextBoundary>targetMs)break
            peer.advance(batchAt(nextBoundary),nextBoundary)
            nowMs=nextBoundary
            boundaries.add(nextBoundary)
            nextBoundary+=300_000L
            capture()
        }
        nowMs=targetMs
        peer.checkTime(nowMs)
    }
    @Synchronized fun order(method:String,parameters:Map<String,String>):R65PendingExchange.Result =
        peer.order(method,parameters,nowMs).also { capture() }
    @Synchronized fun standardOrder(method:String,parameters:Map<String,String>):R65PendingExchange.Result =
        peer.standardOrder(method,parameters,nowMs).also { capture() }
    private fun capture() {
        val next=peer.privateFramesAfter(observedSeq,nowMs)
        frames.addAll(next.frames)
        observedSeq=next.lastSequence
    }
    /** A true return from send only means queued to a WebSocket; it is NOT
     * receipt or independent reconciliation proof. Failed enqueue retains the
     * suffix for a reconnect; the production signed REST path remains decisive.
     */
    @Synchronized fun flush(send:(Map<String,Any>)->Boolean):Int {
        val before=sent
        while(sent<frames.size && send(frames[sent])) sent++
        return sent-before
    }
    @Synchronized fun privateFrames()=frames.toList()
    @Synchronized fun queuedCount()=sent
    @Synchronized fun committedBoundaries()=boundaries.toList()
    @Synchronized fun committedFundingTimes()=fundingTimes.toList()
}
