package com.williamsbot

/**
 * Exchange-observed protection state. These labels are diagnostic state only:
 * they never grant order ownership, trailing authority, or permission to mutate.
 */
internal enum class FuturesProtectionSupervisorState {
    PROTECTED,
    UNPROTECTED,
    PROTECTION_PENDING,
    PROTECTION_UNKNOWN,
    RECOVERY_REQUIRED,
    CLOSED
}

internal fun futuresProtectionSupervisorState(
    signedSnapshotComplete: Boolean,
    positionOpen: Boolean,
    matchingFullStops: Int,
    mutationPending: Boolean = false,
    recoveryRequired: Boolean = false
): FuturesProtectionSupervisorState {
    require(matchingFullStops >= 0) { "Negative signed protective STOP count" }
    if (!signedSnapshotComplete) return FuturesProtectionSupervisorState.PROTECTION_UNKNOWN
    if (!positionOpen) return FuturesProtectionSupervisorState.CLOSED
    if (matchingFullStops > 1) return FuturesProtectionSupervisorState.PROTECTION_UNKNOWN
    if (matchingFullStops == 1) return FuturesProtectionSupervisorState.PROTECTED
    if (mutationPending) return FuturesProtectionSupervisorState.PROTECTION_PENDING
    if (recoveryRequired) return FuturesProtectionSupervisorState.RECOVERY_REQUIRED
    return FuturesProtectionSupervisorState.UNPROTECTED
}

/** A single generation-bound tick lane, not the scanner or position analytics executor.
 * The callback still uses the existing signed reconciliation and execution door.
 * Cancellation never interrupts an in-flight exchange operation. */
internal class FuturesProtectionSupervisor(
    private val active:(Long)->Boolean,
    private val tick:(Long)->Unit,
    private val failure:(Exception)->Unit,
    private val intervalMs:Long=1000L
):AutoCloseable {
    init { require(intervalMs>0L) }
    private val executor=java.util.concurrent.ScheduledThreadPoolExecutor(1) { task ->
        Thread(task,"williams-independent-protection").apply { isDaemon=true }
    }.apply {
        removeOnCancelPolicy=true
        setKeepAliveTime(30L,java.util.concurrent.TimeUnit.SECONDS)
        allowCoreThreadTimeOut(true)
    }
    private var task:java.util.concurrent.ScheduledFuture<*>?=null
    @Synchronized fun start(generation:Long) {
        task?.cancel(false)
        task=executor.scheduleWithFixedDelay({
            if(active(generation)) {
                try { tick(generation) } catch(error:Exception) {
                    if(active(generation)) failure(error)
                }
            }
        },0L,intervalMs,java.util.concurrent.TimeUnit.MILLISECONDS)
    }
    @Synchronized fun stop() { task?.cancel(false);task=null }
    override fun close() { stop();executor.shutdown() }
}
