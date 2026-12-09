package com.stayconnect.app.wifi

import com.stayconnect.app.p2p.SampleEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CoverageTest {
    private fun s(lat: Double, lon: Double, rssi: Int, bssid: String = "AA:BB:CC:DD:EE:01") = SampleEntity(bssid = bssid, lat = lat, lon = lon, rssi = rssi, ts = 1)

    @Test
    fun centreLeansToStrongSignalAndAverageIsMean() {
        val base = 55.0
        val z = Coverage.compute(listOf(s(base, 37.0, -45), s(base + 0.0003, 37.0, -80), s(base, 37.0005, -78)))["AA:BB:CC:DD:EE:01"]!!
        assertEquals(-68, z.avgRssi)
        // Центр ближе к месту с −45 dBm, чем к остальным.
        assertTrue(Coverage.distanceM(z.lat, z.lon, base, 37.0) < Coverage.distanceM(z.lat, z.lon, base + 0.0003, 37.0))
        assertTrue(z.radiusM in 10.0..250.0)
        // Радиус не меньше самого дальнего места, где сигнал был лучше −85 dBm.
        assertTrue(z.radiusM >= Coverage.distanceM(z.lat, z.lon, base + 0.0003, 37.0) - 0.5)
    }

    @Test
    fun singleSampleGetsTypicalRadiusAndSiblingBssidMatches() {
        val zones = Coverage.compute(listOf(s(55.0, 37.0, -60)))
        val z = zones.values.single()
        assertTrue(z.radiusM in 25.0..40.0)
        assertNotNull(Coverage.zoneFor("aa:bb:cc:dd:ee:05", zones)) // тот же роутер, другой диапазон
    }

    @Test
    fun onlyDatabasePointsAreKnown() {
        val k = KnownPoints(setOf("AA:BB:CC:DD:EE:01"), setOf("AA:BB:CC:DD:EE"))
        assertTrue(k.contains("aa:bb:cc:dd:ee:01"))
        assertTrue(k.contains("AA:BB:CC:DD:EE:05")) // тот же роутер, другой диапазон
        assertTrue(!k.contains("11:22:33:44:55:66"))
    }
}
