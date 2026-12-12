package com.stayconnect.app.p2p

import org.junit.Assert.assertEquals
import org.junit.Test

class CrawlerTuningTest {
    @Test
    fun yggPeerHealthLimitsCrawlConcurrency() {
        assertEquals(1, crawlConcurrency(peersUp = 0, bestPeerRttMs = null))
        assertEquals(1, crawlConcurrency(peersUp = 3, bestPeerRttMs = 300))
        assertEquals(2, crawlConcurrency(peersUp = 2, bestPeerRttMs = 50))
        assertEquals(4, crawlConcurrency(peersUp = 3, bestPeerRttMs = 80))
    }

    @Test
    fun failedPeersReceiveExponentialRetryDelay() {
        assertEquals(30_000L, peerRetryDelayMs(1))
        assertEquals(60_000L, peerRetryDelayMs(2))
        assertEquals(3_840_000L, peerRetryDelayMs(99))
    }
}
