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
}
