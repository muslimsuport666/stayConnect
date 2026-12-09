package com.stayconnect.app.wifi

import com.stayconnect.app.wifi.WifiTools.isFreshScanResult
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScanFreshTest {
    /** Тысяча секунд с загрузки в микросекундах. */
    private val nowUs = 1_000_000_000L

    @Test
    fun freshResultIsKept() {
        assertTrue(isFreshScanResult(nowUs - 5_000_000L, nowUs, 90_000L))
    }

    @Test
    fun staleResultIsDropped() {
        assertFalse(isFreshScanResult(nowUs - 120_000_000L, nowUs, 90_000L))
    }

    @Test
    fun unknownTimeIsKept() {
        assertTrue(isFreshScanResult(0L, nowUs, 90_000L))
    }

    @Test
    fun foreignClockIsKept() {
        assertTrue(isFreshScanResult(nowUs + 5_000_000L, nowUs, 90_000L))
    }

    @Test
    fun zeroWindowDisablesFilter() {
        assertTrue(isFreshScanResult(nowUs - 120_000_000L, nowUs, 0L))
    }

    @Test
    fun boundaryIsInclusive() {
        assertTrue(isFreshScanResult(nowUs - 90_000_000L, nowUs, 90_000L))
        assertFalse(isFreshScanResult(nowUs - 90_001_000L, nowUs, 90_000L))
    }
}
