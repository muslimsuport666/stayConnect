package com.stayconnect.app.data

import java.util.Locale

/** Сеть из CSV: MAC (BSSID), название (SSID) и пароль. */
data class CsvNetwork(val bssid: String = "", val ssid: String = "", val password: String = "")

/** Результат разбора CSV: сети, число пропущенных строк и замечания (несколько первых). */
data class CsvParseResult(
    val networks: List<CsvNetwork> = emptyList(),
    val skipped: Int = 0,
    val problems: List<String> = emptyList(),
)

/** Итог импорта: сколько сетей добавлено, сколько обновлено, сколько строк пропущено. */
data class CsvImportStats(val added: Int = 0, val updated: Int = 0, val skipped: Int = 0)

/**
 * Разбор CSV со списком сетей: колонки MAC, название и пароль.
 *
 * Файл может быть с заголовком (MAC/SSID/Password, «Имя Wi-Fi», «Пароль» и т. п.) или без него —
 * тогда колонки читаются в порядке MAC, название, пароль. Разделитель определяется сам:
 * запятая, точка с запятой или табуляция. Значения в кавычках читаются как есть,
 * в том числе с запятыми и переносами строк внутри.
 */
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

    /** Разбирает содержимое CSV-файла. */
    fun parse(text: String): CsvParseResult {
        val clean = text.removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n')
        val records = splitRecords(clean, detectDelimiter(clean)).filter { r -> r.any { it.isNotBlank() } }
        if (records.isEmpty()) return CsvParseResult()

        // Заголовок ищем в первых строках: иногда сверху идёт название файла.
        var headerAt = -1
        var roles: Roles? = null
        for (i in records.indices.take(3)) {
            val r = rolesOf(records[i])
            if (r != null) { headerAt = i; roles = r; break }
        }

        val map: Roles
        val dataFrom: Int
        if (headerAt >= 0 && roles != null) {
            map = roles
            dataFrom = headerAt + 1
        } else {
            // Без заголовка: колонки по порядку — MAC, название, пароль.
            map = Roles(0, 1, 2)
            dataFrom = 0
        }

        val networks = mutableListOf<CsvNetwork>()
        var skipped = 0
        val problems = mutableListOf<String>()
        for (i in dataFrom until records.size) {
            val row = records[i]
            val rawMac = row.valueAt(map.mac)
            val rawSsid = row.valueAt(map.ssid)
            val rawPass = row.valueAt(map.password)

            var bssid = normalizeBssid(rawMac)
            var ssid = rawSsid.trim()
            val password = rawPass.trim()

            if (bssid.isEmpty() && rawMac.isNotBlank()) {
                // Колонки могли поменяться местами: MAC лежит в графе «название».
                val swapped = normalizeBssid(rawSsid)
                if (swapped.isNotEmpty()) {
                    bssid = swapped
                    ssid = rawMac.trim()
                } else {
                    addProblem(problems, "row " + (i + 1) + ": invalid MAC “" + rawMac.trim() + "” — imported without MAC")
                }
            }
            if (ssid.isEmpty()) {
                skipped++
                addProblem(problems, "row " + (i + 1) + ": no network name")
                continue
            }
            networks += CsvNetwork(bssid = bssid, ssid = ssid, password = password)
        }
        return CsvParseResult(networks, skipped, problems)
    }

    /**
     * Приводит MAC к виду AA:BB:CC:DD:EE:FF. Пустая строка — если адрес не похож на MAC
     * (в том числе пустой или нулевой 00:00:00:00:00:00).
     */
    fun normalizeBssid(raw: String): String {
        val hex = raw.trim().filter { it.isLetterOrDigit() }.uppercase(Locale.ROOT)
        if (hex.length != 12 || !hex.all { it in '0'..'9' || it in 'A'..'F' }) return ""
        if (hex == "000000000000") return ""
        return hex.chunked(2).joinToString(":")
    }

    private fun addProblem(problems: MutableList<String>, text: String) {
        if (problems.size < MAX_PROBLEMS) problems += text
    }

    private data class Roles(val mac: Int, val ssid: Int, val password: Int)

    /** Роли колонок по заголовку; null — если заголовка нет. */
    private fun rolesOf(row: List<String>): Roles? {
        var mac = -1
        var ssid = -1
        var password = -1
        row.forEachIndexed { index, cell ->
            val key = key(cell)
            when {
                mac < 0 && key in macAliases -> mac = index
                ssid < 0 && key in ssidAliases -> ssid = index
                password < 0 && key in passwordAliases -> password = index
            }
        }
        // Заголовок — строка с несколькими знакомыми названиями колонок.
        // Одна «похожая» ячейка (например, пароль «пароль» в данных) — это не заголовок.
        if (listOf(mac, ssid, password).count { it >= 0 } < 2) return null
        // Строка с MAC-адресом — данные, даже если что-то в ней похоже на заголовок.
        if (row.any { normalizeBssid(it).isNotEmpty() }) return null
        return Roles(mac, ssid, password)
    }

    /** Имя колонки без пробелов, знаков и регистра: «Wi-Fi name (SSID)» → «wifinamessid». */
    private fun key(cell: String): String =
        cell.trim().lowercase(Locale.ROOT).filter { it.isLetterOrDigit() }

    private fun List<String>.valueAt(index: Int): String = if (index in indices) this[index] else ""

    /** Разделитель: табуляция, запятая или точка с запятой — по большему числу вхождений вне кавычек. */
    private fun detectDelimiter(text: String): Char {
        var best = ','
        var bestCount = 0
        for (d in charArrayOf('\t', ',', ';')) {
            val count = countOutsideQuotes(text, d)
            if (count > bestCount) {
                bestCount = count
                best = d
            }
        }
        return best
    }

    private fun countOutsideQuotes(text: String, delimiter: Char): Int {
        var count = 0
        var inQuotes = false
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (inQuotes) {
                if (c == '"') {
                    if (i + 1 < text.length && text[i + 1] == '"') i++ else inQuotes = false
                }
            } else {
                when (c) {
                    '"' -> inQuotes = true
                    delimiter -> count++
                }
            }
            i++
        }
        return count
    }

    /**
     * Разбор CSV по RFC 4180: значения в кавычках, кавычка внутри значения удваивается,
     * перевод строки внутри значения остаётся частью значения.
     */
    private fun splitRecords(text: String, delimiter: Char): List<List<String>> {
        val out = mutableListOf<List<String>>()
        var row = mutableListOf<String>()
        val field = StringBuilder()
        var inQuotes = false
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (inQuotes) {
                when {
                    c == '"' && i + 1 < text.length && text[i + 1] == '"' -> {
                        field.append('"')
                        i++
                    }
                    c == '"' -> inQuotes = false
                    else -> field.append(c)
                }
            } else {
                when (c) {
                    '"' -> inQuotes = true
                    delimiter -> {
                        row.add(field.toString())
                        field.setLength(0)
                    }
                    '\n' -> {
                        row.add(field.toString())
                        field.setLength(0)
                        out.add(row)
                        row = mutableListOf()
                    }
                    else -> field.append(c)
                }
            }
            i++
        }
        if (field.isNotEmpty() || row.isNotEmpty()) {
            row.add(field.toString())
            out.add(row)
        }
        return out
    }
}
