package com.stayconnect.app.p2p

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerRegistryTest {
    @Test
    fun normalizesAddresses() {
        assertEquals("http://[200:1::1]:8080", ServerRegistry.normalizeUrl("200:1::1"))
        assertEquals("http://[200:1::1]:9000", ServerRegistry.normalizeUrl("[200:1::1]:9000"))
        assertEquals("http://[201:ab::2]:8080", ServerRegistry.normalizeUrl(" http://[201:ab::2]:8080/ "))
        assertEquals("https://wifi.example.com", ServerRegistry.normalizeUrl("https://wifi.example.com/"))
    }

    @Test
    fun bootstrapIsYggdrasil() {
        assertTrue(ServerRegistry.BOOTSTRAP.all { P2pClient.isYggUrl(it) })
    }

    @Test
    fun switchesAwayFromOfflineRegisteredNetwork() {
        val offline = ServerNetwork("offline", listOf(
            ServerEntity("http://offline", "offline", ServerRegistry.SOURCE_MANUAL)
        ))
        val live = ServerNetwork("live", listOf(
            ServerEntity("http://live", "live", ServerRegistry.SOURCE_CLUSTER, lastOk = 1, lastTry = 1)
        ))

        assertEquals("live", ServerRegistry.selectActiveNetwork(listOf(offline, live), "offline"))
    }

    @Test
    fun keepsLiveCurrentNetwork() {
        val current = ServerNetwork("current", listOf(
            ServerEntity("http://current", "current", ServerRegistry.SOURCE_MANUAL, lastOk = 1, lastTry = 1)
        ))
        val live = ServerNetwork("live", listOf(
            ServerEntity("http://live", "live", ServerRegistry.SOURCE_CLUSTER, lastOk = 1, lastTry = 1)
        ))

        assertEquals("current", ServerRegistry.selectActiveNetwork(listOf(current, live), "current"))
    }
}
