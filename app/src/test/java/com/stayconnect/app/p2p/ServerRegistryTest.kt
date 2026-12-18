package com.stayconnect.app.p2p

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
    fun configuredPrimaryServerIsTheFirstBootstrap() {
        assertEquals(
            "http://[200:dbe:4236:634d:a1d1:c770:decd:c74b]:7700",
            ServerRegistry.BOOTSTRAP.first(),
        )
    }

    @Test
    fun cleartextIsLimitedToYggdrasilAndPrivateAddresses() {
        assertTrue(P2pClient.allowsCleartextHost("200:1::1"))
        assertTrue(P2pClient.allowsCleartextHost("192.168.1.20"))
        assertTrue(P2pClient.allowsCleartextHost("localhost"))
        assertFalse(P2pClient.allowsCleartextHost("8.8.8.8"))
        assertFalse(P2pClient.allowsCleartextHost("example.com"))
    }

    @Test
    fun unifiedServerPoolIncludesDifferentNotaryKeys() {
        val servers = listOf(
            ServerEntity("http://server-a", "key-a", ServerRegistry.SOURCE_MANUAL),
            ServerEntity("http://server-b", "key-b", ServerRegistry.SOURCE_CLUSTER),
        )

        assertEquals(servers, ServerRegistry.unifiedServerCandidates(servers))
    }
}
