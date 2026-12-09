package com.stayconnect.app.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenRouterTest {
    @Test
    fun parsesAndNormalizesModelOutput() {
        val r = OpenRouterClient.parseModelOutput(
            "```json\n{\"is_router_label\":true,\"networks\":[" +
                "{\"ssid\":\"TP-Link_1A2B\",\"password\":\"12345678\",\"security\":\"UNKNOWN\",\"bssid\":\"aa-bb-cc-dd-ee-ff\",\"band\":\"2.4\",\"confidence\":0.9}," +
                "{\"ssid\":\"\",\"password\":null,\"security\":\"OPEN\",\"bssid\":null,\"band\":null,\"confidence\":0}," +
                "{\"ssid\":\"Guest\",\"password\":null,\"security\":\"OPEN\",\"bssid\":\"not-a-mac\",\"band\":null,\"confidence\":0.5}]}\n```",
            "m",
        )
        assertTrue(r.isRouterLabel)
        assertEquals(2, r.networks.size)
        assertEquals("WPA", r.networks[0].security)
        assertEquals("AA:BB:CC:DD:EE:FF", r.networks[0].bssid)
        assertEquals("OPEN", r.networks[1].security)
        assertNull(r.networks[1].bssid)
    }

    @Test
    fun toleratesTextAroundJson() {
        val r = OpenRouterClient.parseModelOutput("Here you go: {\"is_router_label\":false,\"networks\":[]} done", "m")
        assertEquals(0, r.networks.size)
    }
}
