package com.stayconnect.app.p2p

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class YggPeersTest {
    @Test
    fun parsesAndDeduplicatesTcpPeers() {
        assertEquals(
            listOf("tcp://peer.example:1514", "tcp://[2001:db8::1]:1514"),
            parseYggPeerUris(
                """
                tcp://peer.example:1514
                tcp://peer.example:1514
                tcp://[2001:db8::1]:1514
                """.trimIndent(),
            ),
        )
    }

    @Test
    fun rejectsUnsupportedOrInvalidPeerAddresses() {
        assertThrows(IllegalArgumentException::class.java) {
            parseYggPeerUris("tls://peer.example:443")
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseYggPeerUris("peer.example:1514")
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseYggPeerUris("tcp://peer.example:65536")
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseYggPeerUris("tcp://peer.example:1514/path")
        }
    }
}
