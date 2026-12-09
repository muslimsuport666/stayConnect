package com.stayconnect.app.wifi

import com.stayconnect.app.data.WifiSecurity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WifiQrTest {
    @Test
    fun buildsStandardString() {
        assertEquals(
            "WIFI:T:WPA;S:Home;P:secret123;;",
            WifiQr.build("Home", "secret123", WifiSecurity.WPA, hidden = false),
        )
        assertEquals("WIFI:T:nopass;S:Cafe;H:true;;", WifiQr.build("Cafe", "x", WifiSecurity.OPEN, hidden = true))
    }

    @Test
    fun escapesAndRoundTrips() {
        val qr = WifiQr.build("My;Net:1", "p\\a,s\"s", WifiSecurity.WPA, hidden = true)
        assertEquals("WIFI:T:WPA;S:My\\;Net\\:1;P:p\\\\a\\,s\\\"s;H:true;;", qr)
        assertEquals(WifiQr.Payload("My;Net:1", "p\\a,s\"s", WifiSecurity.WPA, true), WifiQr.parse(qr))
    }

    @Test
    fun parsesAnyFieldOrderAndVariants() {
        assertEquals(
            WifiQr.Payload("Офис", "пароль", WifiSecurity.WPA, false),
            WifiQr.parse("WIFI:S:Офис;T:WPA2;P:пароль;;"),
        )
        assertEquals(
            WifiQr.Payload("Guest", "", WifiSecurity.OPEN, false),
            WifiQr.parse("wifi:T:nopass;S:\"Guest\";;"),
        )
        assertEquals(WifiSecurity.WEP, WifiQr.parse("WIFI:T:WEP;S:old;P:12345;;")?.security)
        assertEquals(WifiSecurity.WPA, WifiQr.parse("WIFI:S:x;P:12345678;;")?.security)
    }

    @Test
    fun rejectsNonWifi() {
        assertNull(WifiQr.parse("https://example.com"))
        assertNull(WifiQr.parse("WIFI:T:WPA;P:abc;;"))
    }
}
