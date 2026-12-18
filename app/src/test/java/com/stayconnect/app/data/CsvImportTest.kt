package com.stayconnect.app.data

import java.nio.charset.Charset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Перевод строки, табуляция и BOM — без escape-последовательностей в исходнике. */
private val nl = Char(10).toString()
private val tab = Char(9).toString()
private val bom = Char(0xFEFF).toString()

class CsvImportTest {
    @Test
    fun networksWithoutMacHaveStableDistinctDatabaseIds() {
        val first = networkUuid("owner", "", "Home")
        val duplicate = networkUuid("owner", "", "Home")
        val second = networkUuid("owner", "", "Cafe")

        assertTrue(first.isNotBlank())
        assertEquals(first, duplicate)
        assertNotEquals(first, second)
    }

    @Test
    fun readsHeaderWithEnglishNames() {
        val r = CsvImport.parse(
            """
            MAC,SSID,Password
            AA:BB:CC:DD:EE:01,Home,pass1234
            11:22:33:44:55:66,Cafe,pass5678
            """.trimIndent()
        )
        assertEquals(2, r.networks.size)
        assertEquals("AA:BB:CC:DD:EE:01", r.networks[0].bssid)
        assertEquals("Home", r.networks[0].ssid)
        assertEquals("pass1234", r.networks[0].password)
        assertEquals("Cafe", r.networks[1].ssid)
        assertEquals(0, r.skipped)
    }

    @Test
    fun readsSemicolonDelimiterAndRussianHeader() {
        val r = CsvImport.parse("MAC;Название;Пароль" + nl + "AA:BB:CC:DD:EE:01;Дом;пароль123")
        assertEquals(1, r.networks.size)
        assertEquals("AA:BB:CC:DD:EE:01", r.networks[0].bssid)
        assertEquals("Дом", r.networks[0].ssid)
        assertEquals("пароль123", r.networks[0].password)
    }

    @Test
    fun readsColumnsWithoutHeaderInOrderMacNamePassword() {
        val r = CsvImport.parse("AA:BB:CC:DD:EE:01,Home,pass1234" + nl + "11:22:33:44:55:66,Cafe,pass5678")
        assertEquals(2, r.networks.size)
        assertEquals("Home", r.networks[0].ssid)
        assertEquals("pass1234", r.networks[0].password)
        assertEquals("Cafe", r.networks[1].ssid)
        assertEquals("pass5678", r.networks[1].password)
    }

    @Test
    fun readsTabDelimiter() {
        val r = CsvImport.parse(
            "MAC" + tab + "SSID" + tab + "Password" + nl +
                "AA:BB:CC:DD:EE:01" + tab + "Home" + tab + "pass1234"
        )
        assertEquals(1, r.networks.size)
        assertEquals("AA:BB:CC:DD:EE:01", r.networks[0].bssid)
        assertEquals("Home", r.networks[0].ssid)
        assertEquals("pass1234", r.networks[0].password)
    }

    @Test
    fun keepsQuotedValuesWithCommasAndQuotes() {
        val csv = """
            MAC,SSID,Password
            AA:BB:CC:DD:EE:01,"Home, 5G","pa""ss123"
        """.trimIndent()
        val r = CsvImport.parse(csv)
        assertEquals(1, r.networks.size)
        assertEquals("Home, 5G", r.networks[0].ssid)
        assertEquals("""pa"ss123""", r.networks[0].password)
    }

    @Test
    fun skipsBomBeforeHeader() {
        val r = CsvImport.parse(bom + "MAC,SSID,Password" + nl + "AA:BB:CC:DD:EE:01,Home,pass1234")
        assertEquals(1, r.networks.size)
        assertEquals("Home", r.networks[0].ssid)
    }

    @Test
    fun skipsEmptyLinesAndRowsWithoutName() {
        val r = CsvImport.parse(
            "MAC,SSID,Password" + nl + nl +
                "AA:BB:CC:DD:EE:01,Home,pass1234" + nl +
                "AA:BB:CC:DD:EE:02,,pass2"
        )
        assertEquals(1, r.networks.size)
        assertEquals(1, r.skipped)
        assertTrue(r.problems.any { it.contains("no network name") })
    }

    @Test
    fun invalidMacIsImportedWithoutMac() {
        val r = CsvImport.parse("MAC,SSID,Password" + nl + "ZZ:ZZ,Home,pass1234")
        assertEquals(1, r.networks.size)
        assertEquals("", r.networks[0].bssid)
        assertEquals("Home", r.networks[0].ssid)
        assertTrue(r.problems.any { it.contains("invalid MAC") })
    }

    @Test
    fun parsesProvidedRealWorldSample() {
        val r = CsvImport.parse("""
            bssid,essid,key
            C0:25:E9:4E:80:71,UKrtelecom_4E8071,UKR_7967
            E4:C3:2A:F5:17:4A,"Coral Travel",34426401
            EC:08:6B:26:1B:B8,Viktoria,zolika0728
            80:26:89:1B:84:01,Kyivstar49,1205121984
            90:F6:52:A9:C2:E4,wifi,53636089
        """.trimIndent())
        assertEquals(5, r.networks.size)
        assertEquals("C0:25:E9:4E:80:71", r.networks[0].bssid)
        assertEquals("UKrtelecom_4E8071", r.networks[0].ssid)
        assertEquals("UKR_7967", r.networks[0].password)
        assertEquals("Coral Travel", r.networks[1].ssid)
        assertEquals("34426401", r.networks[1].password)
        assertEquals(0, r.skipped)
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
            aa:bb:cc:dd:ee:01;Дом;пароль123
            """.trimIndent()
        )
        assertEquals(1, r.networks.size)
        assertEquals("AA:BB:CC:DD:EE:01", r.networks[0].bssid)
        assertEquals("Дом", r.networks[0].ssid)
        assertEquals("пароль123", r.networks[0].password)
    }

    @Test
    fun readsHeaderWithReorderedColumns() {
        val r = CsvImport.parse("Пароль,Название,MAC" + nl + "pass1234,Home,AA:BB:CC:DD:EE:01")
        assertEquals(1, r.networks.size)
        assertEquals("AA:BB:CC:DD:EE:01", r.networks[0].bssid)
        assertEquals("Home", r.networks[0].ssid)
        assertEquals("pass1234", r.networks[0].password)
    }

    @Test
    fun dataRowIsNotMistakenForHeader() {
        // Пароль «пароль» в данных — это не заголовок.
        val r = CsvImport.parse("aa:bb:cc:dd:ee:01;Дом;пароль123")
        assertEquals(1, r.networks.size)
        assertEquals("AA:BB:CC:DD:EE:01", r.networks[0].bssid)
        assertEquals("Дом", r.networks[0].ssid)
        assertEquals("пароль123", r.networks[0].password)
    }

    @Test
    fun dataRowWithEnglishPasswordWordIsNotHeader() {
        val r = CsvImport.parse("AA:BB:CC:DD:EE:01,Home,password")
        assertEquals(1, r.networks.size)
        assertEquals("Home", r.networks[0].ssid)
        assertEquals("password", r.networks[0].password)
    }

    @Test
    fun keepsUnmatchedQuoteInsidePassword() {
        val r = CsvImport.parse("MAC,SSID,Password\nAA:BB:CC:DD:EE:01,Home,abc\"def123")
        assertEquals(1, r.networks.size)
        assertEquals("abc\"def123", r.networks[0].password)
    }

    @Test
    fun readsTwoColumnFileWithoutHeaderAsSsidAndPassword() {
        val r = CsvImport.parse("Home,pass1234\nCafe,pass5678")
        assertEquals(2, r.networks.size)
        assertEquals("", r.networks[0].bssid)
        assertEquals("Home", r.networks[0].ssid)
        assertEquals("pass1234", r.networks[0].password)
    }

    @Test
    fun skipsSsidLongerThan32Utf8Bytes() {
        val r = CsvImport.parse("MAC,SSID,Password\nAA:BB:CC:DD:EE:01," + "й".repeat(17) + ",pass1234")
        assertEquals(0, r.networks.size)
        assertEquals(1, r.skipped)
        assertTrue(r.problems.any { it.contains("SSID > 32 bytes") })
    }

    @Test
    fun convertsOpenPasswordMarkersToBlankPassword() {
        for (marker in listOf("-", "n/a", "none", "нет", "open", "OPEN")) {
            val r = CsvImport.parse("MAC,SSID,Password\nAA:BB:CC:DD:EE:01,Home,$marker")
            assertEquals(1, r.networks.size)
            assertEquals("", r.networks[0].password)
        }
    }

    @Test
    fun preservesSpacesInQuotedFields() {
        val r = CsvImport.parse("MAC,SSID,Password\nAA:BB:CC:DD:EE:01,\"Home \",\"pass1234 \"")
        assertEquals(1, r.networks.size)
        assertEquals("Home ", r.networks[0].ssid)
        assertEquals("pass1234 ", r.networks[0].password)
    }

    @Test
    fun decodesUtf16WithBom() {
        val csv = "bssid,essid,key\nAA:BB:CC:DD:EE:01,Дом,pass1234"
        val le = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + csv.toByteArray(Charsets.UTF_16LE)
        assertTrue(CsvImport.decodeBytes(le).contains("Дом"))
        val be = byteArrayOf(0xFE.toByte(), 0xFF.toByte()) + csv.toByteArray(Charsets.UTF_16BE)
        assertTrue(CsvImport.decodeBytes(be).contains("Дом"))
    }

    @Test
    fun decodesWindows1251WhenUtf8IsInvalid() {
        val csv = "bssid,essid,key\nAA:BB:CC:DD:EE:01,Дом,pass1234"
        val encoded = csv.toByteArray(Charset.forName("windows-1251"))
        assertEquals(csv, CsvImport.decodeBytes(encoded))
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
