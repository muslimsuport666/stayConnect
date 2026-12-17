package com.stayconnect.app.wifi

import com.stayconnect.app.data.WifiSecurity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class NearbyMatcherTest {
    private fun ap(ssid: String, bssid: String, level: Int = -60) = NearbyNetwork(ssid, WifiSecurity.WPA, level, bssid, 2437)

    @Test
    fun exactBssidWinsAndGroupsBands() {
        val scan = listOf(ap("Home", "AA:BB:CC:DD:EE:01", -70), ap("Home", "AA:BB:CC:DD:EE:02", -50), ap("Other", "11:22:33:44:55:66"))
        val m = NearbyMatcher.match(scan, listOf(LocalRef(1, "Home", "aa-bb-cc-dd-ee-01")), emptyList())
        val home = m.first { it.ssid == "Home" }
        assertEquals(MatchKind.BSSID, home.localKind)
        assertEquals(2, home.points.size)
        assertEquals(-50, home.best.level)
        assertEquals("Home", m.first().ssid) // известные сверху
    }

    @Test
    fun sameRouterOtherBand() {
        val scan = listOf(ap("Cafe_5G", "AA:BB:CC:DD:EE:05"))
        val m = NearbyMatcher.match(scan, emptyList(), listOf(CatalogRef("x", "Cafe_5G", "AA:BB:CC:DD:EE:04")))
        assertEquals(MatchKind.SAME_ROUTER, m.single().catalogKind)
    }

    @Test
    fun nameOnlyAndUnknown() {
        val scan = listOf(ap("MTS_Router", "10:00:00:00:00:01"), ap("Nobody", "20:00:00:00:00:01"))
        val m = NearbyMatcher.match(scan, emptyList(), listOf(CatalogRef("y", "MTS_Router", "")))
        assertEquals(MatchKind.NAME, m.first { it.ssid == "MTS_Router" }.catalogKind)
        val nobody = m.first { it.ssid == "Nobody" }
        assertFalse(nobody.known)
        assertNull(nobody.catalog)
    }

    @Test
    fun hiddenNetworksMatchedByBssidOnly() {
        val scan = listOf(ap("", "AA:AA:AA:AA:AA:01"), ap("", "BB:BB:BB:BB:BB:01"))
        val m = NearbyMatcher.match(scan, listOf(LocalRef(5, "Secret", "AA:AA:AA:AA:AA:01")), emptyList())
        assertEquals(2, m.size)
        assertEquals(5L, m.first().local?.id)
    }

    @Test
    fun keepsCatalogOrderForExactMatchesAndPrefersCompatibleNameRecords() {
        val exactScan = listOf(ap("Home", "AA:BB:CC:DD:EE:01"), ap("Home", "AA:BB:CC:DD:EE:02"))
        val exactCatalog = listOf(
            CatalogRef("first", "Home", "AA:BB:CC:DD:EE:02"),
            CatalogRef("second", "Home", "AA:BB:CC:DD:EE:01"),
        )
        assertEquals("first", NearbyMatcher.match(exactScan, emptyList(), exactCatalog).single().catalog?.id)

        val nameScan = listOf(ap("Home", "AA:BB:CC:DD:EE:05"))
        val nameCatalog = listOf(
            CatalogRef("contradictory", "Home", "11:22:33:44:55:66"),
            CatalogRef("no-bssid", "Home", ""),
        )
        assertEquals("no-bssid", NearbyMatcher.match(nameScan, emptyList(), nameCatalog).single().catalog?.id)
    }
}
