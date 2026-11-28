package com.williamsbot

import org.junit.Assert.assertEquals
import org.junit.Test

class FuturesProtectionSupervisorTest {
    @Test fun classifiesEveryRequiredProtectionStateWithoutGrantingMutationAuthority() {
        assertEquals(FuturesProtectionSupervisorState.PROTECTED,
            futuresProtectionSupervisorState(true,true,1))
        assertEquals(FuturesProtectionSupervisorState.UNPROTECTED,
            futuresProtectionSupervisorState(true,true,0))
        assertEquals(FuturesProtectionSupervisorState.PROTECTION_PENDING,
            futuresProtectionSupervisorState(true,true,0,mutationPending=true))
        assertEquals(FuturesProtectionSupervisorState.PROTECTION_UNKNOWN,
            futuresProtectionSupervisorState(false,true,0))
        assertEquals(FuturesProtectionSupervisorState.PROTECTION_UNKNOWN,
            futuresProtectionSupervisorState(true,true,2))
        assertEquals(FuturesProtectionSupervisorState.RECOVERY_REQUIRED,
            futuresProtectionSupervisorState(true,true,0,recoveryRequired=true))
        assertEquals(FuturesProtectionSupervisorState.CLOSED,
            futuresProtectionSupervisorState(true,false,0))
    }

    @Test fun independentTickLaneSurvivesBlockedAnalyticsAndRejectsOldGeneration() {
        val analyticsBlocked=java.util.concurrent.CountDownLatch(1)
        val analyticsEntered=java.util.concurrent.CountDownLatch(1)
        val analytics=Thread { analyticsEntered.countDown();analyticsBlocked.await() }.apply { isDaemon=true;start() }
        val generation=java.util.concurrent.atomic.AtomicLong(1L)
        val ticked=java.util.concurrent.CountDownLatch(3)
        val next=java.util.concurrent.CountDownLatch(2)
        val wrong=java.util.concurrent.atomic.AtomicInteger(0)
        val supervisor=FuturesProtectionSupervisor(
            active={ it==generation.get() },
            tick={ if(it!=generation.get()) wrong.incrementAndGet()
                else if(it==1L) ticked.countDown() else next.countDown() },
            failure={ wrong.incrementAndGet() },intervalMs=10L)
        try {
            org.junit.Assert.assertTrue(analyticsEntered.await(2,java.util.concurrent.TimeUnit.SECONDS))
            supervisor.start(1L)
            org.junit.Assert.assertTrue(ticked.await(2,java.util.concurrent.TimeUnit.SECONDS))
            org.junit.Assert.assertEquals(1L,analyticsBlocked.count)
            supervisor.stop()
            generation.set(2L)
            supervisor.start(2L)
            org.junit.Assert.assertTrue(next.await(2,java.util.concurrent.TimeUnit.SECONDS))
            assertEquals(0,wrong.get())
        } finally { supervisor.close();analyticsBlocked.countDown();analytics.join(2000L) }
    }

    @Test(expected=IllegalArgumentException::class)
    fun negativeStopCountIsRejected() {
        futuresProtectionSupervisorState(true,true,-1)
    }
}
