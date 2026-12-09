package com.stayconnect.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ThrottleTest {
    @Test
    fun firstRunIsAllowed() {
        val t = Throttle(60_000)
        assertTrue(t.tryAcquire(nowMs = 1_000L))
    }

    @Test
    fun secondRunInsideIntervalIsBlocked() {
        val t = Throttle(60_000)
        assertTrue(t.tryAcquire(nowMs = 1_000L))
        t.release()
        assertFalse(t.tryAcquire(nowMs = 30_000L))
    }

    @Test
    fun runAfterIntervalIsAllowed() {
        val t = Throttle(60_000)
        assertTrue(t.tryAcquire(nowMs = 1_000L))
        t.release()
        assertTrue(t.tryAcquire(nowMs = 61_000L))
    }

    @Test
    fun forceIgnoresIntervalButNotBusy() {
        val t = Throttle(60_000)
        assertTrue(t.tryAcquire(nowMs = 1_000L))
        assertFalse(t.tryAcquire(nowMs = 2_000L, force = true))
        t.release()
        assertTrue(t.tryAcquire(nowMs = 2_000L, force = true))
    }

    @Test
    fun busyTaskBlocksNextRun() {
        val t = Throttle(1_000L)
        assertTrue(t.tryAcquire(nowMs = 1_000L))
        assertFalse(t.tryAcquire(nowMs = 100_000L))
        t.release()
        assertTrue(t.tryAcquire(nowMs = 100_000L))
    }

    @Test
    fun keepsTimeOfLastRun() {
        val t = Throttle(60_000)
        assertEquals(0L, t.lastRunMs)
        assertTrue(t.tryAcquire(nowMs = 5_000L))
        assertEquals(5_000L, t.lastRunMs)
    }
}
