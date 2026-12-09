package com.stayconnect.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Перевод строки, табуляция и BOM — без escape-последовательностей в исходнике. */
private val nl = Char(10).toString()
private val tab = Char(9).toString()
private val bom = Char(0xFEFF).toString()

class CsvImportTest {
    @Test
    fun readsHeaderWithEnglishNames() {
        val r = CsvImport.parse(
            """
            MAC,SSID,Password
            AA:BB:CC:DD:EE:01,Home,pass1
            11:22:33:44:55:66,Cafe,pass2
            """.trimIndent()
        )
        assertEquals(2, r.networks.size)
        assertEquals("AA:BB:CC:DD:EE:01", r.networks[0].bssid)
        assertEquals("Home", r.networks[0].ssid)
        assertEquals("pass1", r.networks[0].password)
        assertEquals("Cafe", r.networks[1].ssid)
        assertEquals(0, r.skipped)
    }

    @Test
    fun readsSemicolonDelimiterAndRussianHeader() {
        val r = CsvImport.parse("MAC;Название;Пароль" + nl + "AA:BB:CC:DD:EE:01;Дом;пароль")
        assertEquals(1, r.networks.size)
        assertEquals("AA:BB:CC:DD:EE:01", r.networks[0].bssid)
        assertEquals("Дом", r.networks[0].ssid)
        assertEquals("пароль", r.networks[0].password)
    }

    @Test
    fun readsColumnsWithoutHeaderInOrderMacNamePassword() {
        val r = CsvImport.parse("AA:BB:CC:DD:EE:01,Home,pass1" + nl + "11:22:33:44:55:66,Cafe,pass2")
        assertEquals(2, r.networks.size)
        assertEquals("Home", r.networks[0].ssid)
        assertEquals("pass1", r.networks[0].password)
        assertEquals("Cafe", r.networks[1].ssid)
        assertEquals("pass2", r.networks[1].password)
    }

    @Test
    fun readsTabDelimiter() {
        val r = CsvImport.parse(
            "MAC" + tab + "SSID" + tab + "Password" + nl +
                "AA:BB:CC:DD:EE:01" + tab + "Home" + tab + "pass1"
        )
        assertEquals(1, r.networks.size)
        assertEquals("AA:BB:CC:DD:EE:01", r.networks[0].bssid)
        assertEquals("Home", r.networks[0].ssid)
        assertEquals("pass1", r.networks[0].password)
    }

    @Test
    fun keepsQuotedValuesWithCommasAndQuotes() {
        val csv = """
            MAC,SSID,Password
            AA:BB:CC:DD:EE:01,"Home, 5G","pa""ss"
        """.trimIndent()
        val r = CsvImport.parse(csv)
        assertEquals(1, r.networks.size)
        assertEquals("Home, 5G", r.networks[0].ssid)
        assertEquals("""pa"ss""", r.networks[0].password)
    }

    @Test
    fun skipsBomBeforeHeader() {
        val r = CsvImport.parse(bom + "MAC,SSID,Password" + nl + "AA:BB:CC:DD:EE:01,Home,pass1")
        assertEquals(1, r.networks.size)
        assertEquals("Home", r.networks[0].ssid)
    }

    @Test
    fun skipsEmptyLinesAndRowsWithoutName() {
        val r = CsvImport.parse(
            "MAC,SSID,Password" + nl + nl +
                "AA:BB:CC:DD:EE:01,Home,pass1" + nl +
                "AA:BB:CC:DD:EE:02,,pass2"
        )
        assertEquals(1, r.networks.size)
        assertEquals(1, r.skipped)
        assertTrue(r.problems.any { it.contains("no network name") })
    }

    @Test
    fun invalidMacIsImportedWithoutMac() {
        val r = CsvImport.parse("MAC,SSID,Password" + nl + "ZZ:ZZ,Home,pass1")
        assertEquals(1, r.networks.size)
        assertEquals("", r.networks[0].bssid)
        assertEquals("Home", r.networks[0].ssid)
        assertTrue(r.problems.any { it.contains("invalid MAC") })
    }

    @Test
    fun swappedColumnsAreDetected() {
        val r = CsvImport.parse("Home,AA:BB:CC:DD:EE:01")
        assertEquals(1, r.networks.size)
        assertEquals("AA:BB:CC:DD:EE:01", r.networks[0].bssid)
        assertEquals("Home", r.networks[0].ssid)
    }

    @Test
    fun readsHeaderWithRussianNames() {
        val r = CsvImport.parse(
            """
            MAC-адрес;Имя сети;Пароль
            aa:bb:cc:dd:ee:01;Дом;пароль
            """.trimIndent()
        )
        assertEquals(1, r.networks.size)
        assertEquals("AA:BB:CC:DD:EE:01", r.networks[0].bssid)
        assertEquals("Дом", r.networks[0].ssid)
        assertEquals("пароль", r.networks[0].password)
    }

    @Test
    fun readsHeaderWithReorderedColumns() {
        val r = CsvImport.parse("Пароль,Название,MAC" + nl + "pass1,Home,AA:BB:CC:DD:EE:01")
        assertEquals(1, r.networks.size)
        assertEquals("AA:BB:CC:DD:EE:01", r.networks[0].bssid)
        assertEquals("Home", r.networks[0].ssid)
        assertEquals("pass1", r.networks[0].password)
    }

    @Test
    fun dataRowIsNotMistakenForHeader() {
        // Пароль «пароль» в данных — это не заголовок.
        val r = CsvImport.parse("aa:bb:cc:dd:ee:01;Дом;пароль")
        assertEquals(1, r.networks.size)
        assertEquals("AA:BB:CC:DD:EE:01", r.networks[0].bssid)
        assertEquals("Дом", r.networks[0].ssid)
        assertEquals("пароль", r.networks[0].password)
    }

    @Test
    fun dataRowWithEnglishPasswordWordIsNotHeader() {
        val r = CsvImport.parse("AA:BB:CC:DD:EE:01,Home,password")
        assertEquals(1, r.networks.size)
        assertEquals("Home", r.networks[0].ssid)
        assertEquals("password", r.networks[0].password)
    }

    @Test
    fun normalizesMacFormats() {
        assertEquals("AA:BB:CC:DD:EE:FF", CsvImport.normalizeBssid("aa-bb-cc-dd-ee-ff"))
        assertEquals("AA:BB:CC:DD:EE:FF", CsvImport.normalizeBssid("aabb.ccdd.eeff"))
        assertEquals("AA:BB:CC:DD:EE:FF", CsvImport.normalizeBssid("AABBCCDDEEFF"))
        assertEquals("", CsvImport.normalizeBssid(""))
        assertEquals("", CsvImport.normalizeBssid("00:00:00:00:00:00"))
        assertEquals("", CsvImport.normalizeBssid("не mac"))
    }
}
