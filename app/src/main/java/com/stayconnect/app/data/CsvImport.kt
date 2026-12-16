package com.stayconnect.app.data

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.Locale

/** Сеть из CSV: MAC (BSSID), название (SSID) и пароль. */
data class CsvNetwork(
    val bssid: String = "",
    val ssid: String = "",
    val password: String = "",
    val sourceLine: Int = 0,
)

/** Результат разбора CSV: сети, число пропущенных строк и замечания (несколько первых). */
data class CsvParseResult(
    val networks: List<CsvNetwork> = emptyList(),
    val skipped: Int = 0,
    val problems: List<String> = emptyList(),
)

/** Итог импорта: сколько сетей добавлено, обновлено, пропущено и не изменено. */
data class CsvImportStats(
    val added: Int = 0,
    val updated: Int = 0,
    val skipped: Int = 0,
    val unchanged: Int = 0,
)

object CsvImport {
    private const val MAX_PROBLEMS = 5

    private val macAliases = setOf(
        "bssid", "mac", "macaddress", "macadress", "macaddr", "macap", "hwaddr",
        "hardwareaddress", "deviceid", "devaddr", "адресmac", "macадрес", "мак", "hwадрес",
    )
    private val ssidAliases = setOf(
        "ssid", "name", "network", "networkname", "wifiname", "wifisname", "wifi", "essid",
        "title", "имя", "название", "сеть", "имясети", "названиесети", "наименование", "названиеwifi",
        "наименованиесети", "имяwifi",
    )
    private val passwordAliases = setOf(
        "password", "pass", "passwd", "pwd", "passphrase", "key", "psk", "secret",
        "пароль", "парольwifi", "wifipassword", "парольсети", "wifiпароль", "код", "ключ",
    )

    private data class CsvCell(val value: String, val quoted: Boolean)
    private data class CsvRecord(val line: Int, val cells: List<CsvCell>)
    private data class Roles(val mac: Int, val ssid: Int, val password: Int)

    fun decodeBytes(bytes: ByteArray): String {
        if (bytes.size >= 2) {
            if (bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) {
                return String(bytes.copyOfRange(2, bytes.size), Charsets.UTF_16LE)
            }
            if (bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
                return String(bytes.copyOfRange(2, bytes.size), Charsets.UTF_16BE)
            }
        }
        val bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
        val body = if (bytes.size >= 3 && bytes[0] == bom[0] && bytes[1] == bom[1] && bytes[2] == bom[2]) {
            bytes.copyOfRange(3, bytes.size)
        } else bytes
        return try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(body))
                .toString()
        } catch (_: CharacterCodingException) {
            String(body, Charset.forName("windows-1251"))
        }
    }

    fun parse(text: String): CsvParseResult {
        val clean = text.removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n')
        val delimiter = detectDelimiter(clean)
        val split = splitRecords(clean, delimiter)
        val records = split.records.filter { r -> r.cells.any { it.value.isNotBlank() } }
        val problems = mutableListOf<String>()
        split.unclosedLine?.let { addProblem(problems, "row $it: unterminated quoted field") }
        if (records.isEmpty()) return CsvParseResult(emptyList(), 0, problems)

        var headerAt = -1
        var roles: Roles? = null
        for (i in records.indices.take(3)) {
            val r = rolesOf(records[i].cells)
            if (r != null) { headerAt = i; roles = r; break }
        }

        val map: Roles
        val dataFrom: Int
        if (headerAt >= 0 && roles != null) {
            map = roles
            dataFrom = headerAt + 1
        } else {
            val first = records.first().cells.map { it.value }
            val hasMac = first.any { normalizeBssid(it).isNotEmpty() }
            map = if (!hasMac && first.size >= 2) Roles(-1, 0, 1) else Roles(0, 1, 2)
            dataFrom = 0
        }

        val networks = mutableListOf<CsvNetwork>()
        var skipped = 0
        for (i in dataFrom until records.size) {
            val record = records[i]
            val row = record.cells
            val rawMac = row.valueAt(map.mac)
            val rawSsid = row.valueAt(map.ssid)
            val rawPass = row.valueAt(map.password)

            var bssid = normalizeBssid(rawMac.value)
            var ssid = if (rawSsid.quoted) rawSsid.value else rawSsid.value.trim()
            var password = if (rawPass.quoted) rawPass.value else rawPass.value.trim()

            if (bssid.isEmpty() && rawMac.value.isNotBlank()) {
                val swapped = normalizeBssid(rawSsid.value)
                if (swapped.isNotEmpty()) {
                    bssid = swapped
                    ssid = if (rawMac.quoted) rawMac.value else rawMac.value.trim()
                } else {
                    addProblem(problems, "row ${record.line}: invalid MAC “${rawMac.value.trim()}” — imported without MAC")
                }
            }
            if (ssid.isEmpty()) {
                skipped++
                addProblem(problems, "row ${record.line}: no network name")
                continue
            }

            val ssidBytes = ssid.toByteArray(StandardCharsets.UTF_8).size
            if (ssidBytes > 32) {
                skipped++
                addProblem(problems, "row ${record.line}: SSID > 32 bytes")
                continue
            }

            val openPasswords = setOf("-", "n/a", "none", "нет", "open")
            if (password.lowercase(Locale.ROOT) in openPasswords) password = ""
            val validation = passwordError(password)
            if (validation != null) {
                skipped++
                addProblem(problems, "row ${record.line}: $validation")
                continue
            }

            networks += CsvNetwork(bssid = bssid, ssid = ssid, password = password, sourceLine = record.line)
        }
        return CsvParseResult(networks, skipped, problems)
    }

    fun passwordError(password: String): String? {
        if (password.isEmpty()) return null
        val hex = password.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }
        return if (password.length in 8..63 || (password.length == 64 && hex)) null
        else "WPA password must be 8–63 chars or 64 hex chars"
    }

    fun normalizeBssid(raw: String): String {
        val hex = raw.trim().filter { it.isLetterOrDigit() }.uppercase(Locale.ROOT)
        if (hex.length != 12 || !hex.all { it in '0'..'9' || it in 'A'..'F' }) return ""
        if (hex == "000000000000") return ""
        return hex.chunked(2).joinToString(":")
    }

    private fun addProblem(problems: MutableList<String>, text: String) {
        if (problems.size < MAX_PROBLEMS) problems += text
    }

    private fun rolesOf(row: List<CsvCell>): Roles? {
        var mac = -1
        var ssid = -1
        var password = -1
        row.forEachIndexed { index, cell ->
            val key = key(cell.value)
            when {
                mac < 0 && key in macAliases -> mac = index
                ssid < 0 && key in ssidAliases -> ssid = index
                password < 0 && key in passwordAliases -> password = index
            }
        }
        if (listOf(mac, ssid, password).count { it >= 0 } < 2) return null
        if (row.any { normalizeBssid(it.value).isNotEmpty() }) return null
        return Roles(mac, ssid, password)
    }

    private fun key(cell: String): String =
        cell.trim().lowercase(Locale.ROOT).filter { it.isLetterOrDigit() }

    private fun List<CsvCell>.valueAt(index: Int): CsvCell =
        if (index in indices) this[index] else CsvCell("", false)

    private fun detectDelimiter(text: String): Char {
        var best = ','
        var bestCount = 0
        for (d in charArrayOf('\t', ',', ';')) {
            val count = countOutsideQuotes(text, d)
            if (count > bestCount) { bestCount = count; best = d }
        }
        return best
    }

    private fun countOutsideQuotes(text: String, delimiter: Char): Int {
        var count = 0
        var inQuotes = false
        var fieldStart = true
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (inQuotes) {
                if (c == '"') {
                    if (i + 1 < text.length && text[i + 1] == '"') i++ else inQuotes = false
                }
            } else {
                when {
                    c == '"' && fieldStart -> inQuotes = true
                    c == '"' -> Unit
                    c == delimiter -> count++
                }
            }
            if (!inQuotes) {
                fieldStart = c == delimiter || c == '\n'
            }
            i++
        }
        return count
    }

    private data class SplitResult(val records: List<CsvRecord>, val unclosedLine: Int?)

    private fun splitRecords(text: String, delimiter: Char): SplitResult {
        val out = mutableListOf<CsvRecord>()
        var row = mutableListOf<CsvCell>()
        val field = StringBuilder()
        var inQuotes = false
        var fieldQuoted = false
        var fieldStart = true
        var line = 1
        var recordLine = 1
        var unclosedLine: Int? = null
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (inQuotes) {
                when {
                    c == '"' && i + 1 < text.length && text[i + 1] == '"' -> { field.append('"'); i++ }
                    c == '"' -> inQuotes = false
                    else -> field.append(c)
                }
            } else {
                when (c) {
                    '"' -> if (fieldStart) { inQuotes = true; fieldQuoted = true }
                        else field.append(c)
                    delimiter -> {
                        row += CsvCell(field.toString(), fieldQuoted)
                        field.setLength(0); fieldQuoted = false; fieldStart = true
                    }
                    '\n' -> {
                        row += CsvCell(field.toString(), fieldQuoted)
                        field.setLength(0); fieldQuoted = false; fieldStart = true
                        out += CsvRecord(recordLine, row)
                        row = mutableListOf(); recordLine = ++line
                    }
                    else -> { field.append(c); fieldStart = false }
                }
            }
            i++
        }
        if (inQuotes) unclosedLine = recordLine
        if (field.isNotEmpty() || row.isNotEmpty()) {
            row += CsvCell(field.toString(), fieldQuoted)
            out += CsvRecord(recordLine, row)
        }
        return SplitResult(out, unclosedLine)
    }
}
