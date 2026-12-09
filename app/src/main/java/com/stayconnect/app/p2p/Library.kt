package com.stayconnect.app.p2p

import com.google.crypto.tink.subtle.X25519
import com.stayconnect.app.crypto.Envelope
import com.stayconnect.app.data.BlobCodec
import com.stayconnect.app.net.json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlin.math.sqrt

data class LibHit(
    val id: String,
    val score: Double,
    val manufacturer: String,
    val model: String,
    val deviceType: String,
    val isp: String,
    val hardwareVersion: String,
    val firmwareVersion: String,
    val description: String,
    val received: Long,
)

data class FacetValue(val key: String, val count: Int)

data class SearchResult(val hits: List<LibHit>, val mode: String, val matched: Int, val total: Int)

/**
 * База знаний на этом телефоне: записи SCK2 приходят от всех узлов зашифрованными, здесь их открывает
 * ключ базы знаний (если он выдан). Поиск, фильтры и сводки — локально, без сервера.
 */
class LibraryIndex(private val dao: P2pDao, private val blocks: BlockStore) {
    private class Item(val e: LibEntryEntity, val router: JsonObject, val full: JsonObject, val text: String, val ngram: FloatArray)

    @Volatile private var cache: List<Item>? = null

    /** Открыть новые записи имеющимися ключами. reopen=true — ключи изменились, пробуем все заново. */
    suspend fun refresh(secrets: Map<Int, ByteArray>, reopen: Boolean = false): Int {
        if (secrets.isEmpty()) return 0
        if (reopen) dao.reopen("SCK2")
        var opened = 0
        for (o in dao.unopened("SCK2")) {
            val raw = blocks.read(o.cid) ?: continue
            val obj = runCatching { NetObject.parse(raw) }.getOrNull() ?: continue
            val secret = secrets[obj.libEpoch]
            if (secret == null) continue // ключа этой эпохи у нас нет: попробуем, когда выдадут
            val plain = runCatching {
                Envelope.unwrapShare(secret, X25519.publicFromPrivate(secret), obj.sealed, NetObject.libInfo(obj.id))
            }.getOrNull()
            if (plain != null) {
                val received = runCatching { (json.parseToJsonElement(String(plain)) as JsonObject)["received"]?.let { (it as JsonPrimitive).longOrNull } }
                    .getOrNull() ?: obj.version
                // В базе знаний хранится сжатым: распаковывается только при чтении.
                dao.upsertLibEntry(LibEntryEntity(o.id, BlobCodec.compress(String(plain)), received, obj.signer.toHex()))
                opened++
            }
            dao.markOpened(o.id)
        }
        if (opened > 0 || reopen) cache = null
        return opened
    }

    /**
     * Записи базы знаний читаются страницами и в память попадают не все:
     * вектор поиска на запись — килобайты, миллион записей в память не влезет.
     */
    private suspend fun items(): List<Item> = cache ?: buildList {
        var offset = 0
        while (size < MEMORY_LIMIT) {
            val page = dao.libEntriesPage(offset, PAGE)
            if (page.isEmpty()) break
            for (e in page) {
                val full = runCatching { json.parseToJsonElement(BlobCodec.decompress(e.json)) as JsonObject }.getOrNull() ?: continue
                val router = full["router"] as? JsonObject ?: continue
                val text = searchText(router)
                add(Item(e, router, full, text, ngram(text)))
            }
            offset += page.size
            if (page.size < PAGE) break
        }
    }.also { cache = it }

    suspend fun count(): Int = items().size

    suspend fun entry(id: String): JsonObject? = dao.libEntry(id)?.let {
        runCatching { json.parseToJsonElement(BlobCodec.decompress(it.json)) as JsonObject }.getOrNull()
    }

    suspend fun search(query: String, filters: Map<String, String>, limit: Int = 200): SearchResult {
        val all = items()
        val pool = all.filter { matches(it.router, filters) }.sortedByDescending { it.e.received }
        val q = query.trim()
        if (q.isEmpty()) return SearchResult(pool.take(limit).map { hit(it, 0.0) }, "recent", pool.size, all.size)
        val qv = ngram(q)
        val scored = pool.map { it to dot(qv, it.ngram) }.filter { it.second > 0.05 }.sortedByDescending { it.second }
        return SearchResult(scored.take(limit).map { hit(it.first, it.second) }, "ngram", scored.size, all.size)
    }

    /** Значения полей с числом записей; фильтр по самому полю не сужает его список. */
    suspend fun facets(filters: Map<String, String>): Map<String, List<FacetValue>> {
        val all = items()
        return FIELDS.associateWith { field ->
            val others = filters - field
            val count = HashMap<String, Int>()
            val shown = HashMap<String, String>()
            for (it in all) {
                if (!matches(it.router, others)) continue
                values(it.router, field).map { v -> v.lowercase() to v }.distinctBy { it.first }.forEach { (k, v) ->
                    shown.putIfAbsent(k, if (field == "manufacturer") v.replaceFirstChar(Char::uppercase) else v)
                    count.merge(k, 1, Int::plus)
                }
            }
            count.entries.sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { shown[it.key] })
                .take(100).map { FacetValue(shown[it.key]!!, it.value) }
        }
    }

    suspend fun stats(): Map<String, Any> {
        val all = items()
        val f = facets(emptyMap())
        val models = HashMap<String, Int>()
        val months = HashMap<String, Int>()
        all.forEach {
            val md = str(it.router, "model")
            if (md.isNotBlank()) models.merge((str(it.router, "manufacturer").replaceFirstChar(Char::uppercase) + " " + md).trim(), 1, Int::plus)
            months.merge(java.text.SimpleDateFormat("yyyy-MM", java.util.Locale.US).format(java.util.Date(it.e.received)), 1, Int::plus)
        }
        fun top(m: Map<String, Int>, n: Int) = m.entries.sortedByDescending { it.value }.take(n).map { FacetValue(it.key, it.value) }
        return mapOf(
            "entries" to all.size, "contributors" to all.map { it.e.signer }.distinct().size,
            "manufacturers" to f["manufacturer"].orEmpty(), "models" to top(models, 50), "isps" to f["isp"].orEmpty(),
            "deviceTypes" to f["device_type"].orEmpty(), "wifiStandards" to f["wifi_standard"].orEmpty(), "bands" to f["band"].orEmpty(),
            "macPrefixes" to f["mac_prefix"].orEmpty(), "months" to top(months, 24),
        )
    }

    /**
     * Таблица для анализа (CSV, UTF-8 с BOM — открывается в Excel, LibreOffice, Google Таблицах): все записи,
     * подходящие под запрос и фильтры, по столбцу на поле. Возвращает число строк.
     */
    /** \u0417\u043D\u0430\u0447\u0435\u043D\u0438\u044F \u0441\u0442\u0440\u043E\u043A\u0438 \u043F\u043E \u0438\u043C\u0435\u043D\u0430\u043C \u0441\u0442\u043E\u043B\u0431\u0446\u043E\u0432 (\u043A\u043B\u044E\u0447\u0438 \u2014 \u0438\u0437 [CSV_COLUMNS]). */
    private fun rowValues(it: Item): Map<String, String> {
        val r = it.router
        val llm = (it.full["llm"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        val macs = ((r["macs"] as? JsonArray).orEmpty()).joinToString("; ") { m ->
            val o = m as? JsonObject
            listOfNotNull(str(o ?: JsonObject(emptyMap()), "label").ifBlank { null }, str(o ?: JsonObject(emptyMap()), "mac")).joinToString(": ")
        }
        return mapOf(
            "id" to it.e.id, "received" to java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.US).format(java.util.Date(it.e.received)),
            "manufacturer" to str(r, "manufacturer"), "model" to str(r, "model"), "ssid" to str(r, "ssid"),
            "wifi_password" to str(r, "wifi_password"), "device_type" to str(r, "device_type"),
            "isp" to str(r, "isp"), "hardware_version" to str(r, "hardware_version"), "firmware_version" to str(r, "firmware_version"),
            "wifi_standards" to values(r, "wifi_standard").joinToString("; "), "bands" to values(r, "band").joinToString("; "),
            "mac_prefixes" to values(r, "mac_prefix").joinToString("; "), "macs" to macs, "default_admin_url" to str(r, "default_admin_url"),
            "default_admin_login" to str(r, "default_admin_login"), "default_admin_password" to str(r, "default_admin_password"),
            "serial_number" to str(r, "serial_number"), "product_code" to str(r, "product_code"), "fcc_id" to str(r, "fcc_id"),
            "manufacture_date" to str(r, "manufacture_date"), "country_of_origin" to str(r, "country_of_origin"),
            "power_input" to str(r, "power_input"), "ports" to str(r, "ports"), "description" to str(r, "description"),
            "other_text" to str(r, "other_text"), "llm" to llm,
        )
    }

    /** [columns] \u2014 \u043A\u0430\u043A\u0438\u0435 \u0441\u0442\u043E\u043B\u0431\u0446\u044B \u0432\u043A\u043B\u044E\u0447\u0438\u0442\u044C (\u0432 \u043F\u043E\u0440\u044F\u0434\u043A\u0435 [CSV_COLUMNS]); \u043F\u0443\u0441\u0442\u043E \u2014 \u0432\u0441\u0435. */
    suspend fun exportCsv(query: String, filters: Map<String, String>, columns: Set<String>, out: java.io.Writer): Int {
        val all = items().filter { matches(it.router, filters) }
        val rows = if (query.isBlank()) all.sortedByDescending { it.e.received }
        else { val qv = ngram(query.trim()); all.map { it to dot(qv, it.ngram) }.filter { it.second > 0.05 }.sortedByDescending { it.second }.map { it.first } }
        val cols = CSV_COLUMNS.filter { columns.isEmpty() || it in columns }
        fun cell(v: String): String = if (v.any { it == ',' || it == '"' || it == '\n' || it == '\r' }) "\"" + v.replace("\"", "\"\"") + "\"" else v
        out.write("\uFEFF")
        out.write(cols.joinToString(",") + "\r\n")
        for (it in rows) {
            val vals = rowValues(it)
            out.write(cols.joinToString(",") { c -> cell(vals[c].orEmpty()) } + "\r\n")
        }
        out.flush()
        return rows.size
    }

    private fun hit(it: Item, score: Double) = LibHit(
        it.e.id, score, str(it.router, "manufacturer"), str(it.router, "model"), str(it.router, "device_type"), str(it.router, "isp"),
        str(it.router, "hardware_version"), str(it.router, "firmware_version"), str(it.router, "description"), it.e.received,
    )

    companion object {
        /** Сколько записей базы знаний держим в памяти: больше телефон не потянет. */
        const val MEMORY_LIMIT = 5000

        /** Размер страницы чтения. */
        const val PAGE = 500

        /** Столбцы таблицы для анализа (названия — как поля сведений, чтобы их было удобно обрабатывать). */
        val CSV_COLUMNS = listOf(
            "id", "received", "manufacturer", "model", "ssid", "wifi_password", "device_type", "isp", "hardware_version", "firmware_version",
            "wifi_standards", "bands", "mac_prefixes", "macs", "default_admin_url", "default_admin_login",
            "default_admin_password", "serial_number", "product_code", "fcc_id", "manufacture_date", "country_of_origin",
            "power_input", "ports", "description", "other_text", "llm",
        )

        /** Поля, по которым можно искать. */
        val FIELDS = listOf(
            "manufacturer", "model", "device_type", "isp", "hardware_version", "firmware_version",
            "wifi_standard", "band", "mac_prefix", "default_admin_url", "country_of_origin", "power_input", "ssid",
        )

        fun str(r: JsonObject, k: String): String = (r[k] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()

        private fun hexOnly(s: String) = s.uppercase().filter { it in '0'..'9' || it in 'A'..'F' }

        fun values(r: JsonObject, field: String): List<String> = when (field) {
            "wifi_standard", "band" -> ((r[if (field == "band") "bands" else "wifi_standards"] as? JsonArray).orEmpty())
                .mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.ifBlank { null } }
            "mac_prefix" -> ((r["macs"] as? JsonArray).orEmpty()).mapNotNull { m ->
                val h = hexOnly(((m as? JsonObject)?.get("mac") as? JsonPrimitive)?.contentOrNull.orEmpty())
                if (h.length >= 6) "${h.substring(0, 2)}:${h.substring(2, 4)}:${h.substring(4, 6)}" else null
            }
            else -> listOfNotNull(str(r, field).ifBlank { null })
        }

        fun matches(r: JsonObject, filters: Map<String, String>): Boolean = filters.all { (field, raw) ->
            val want = raw.trim().lowercase()
            want.isEmpty() || values(r, field).any { v ->
                if (field == "mac_prefix") hexOnly(v).startsWith(hexOnly(want)) || hexOnly(want).startsWith(hexOnly(v))
                else v.lowercase().contains(want)
            }
        }

        private fun searchText(r: JsonObject): String = buildString {
            fun walk(key: String, v: Any?) {
                when (v) {
                    is JsonObject -> v.toSortedMap().forEach { (k, x) -> walk(k, x) }
                    is JsonArray -> v.forEach { walk(key, it) }
                    is JsonPrimitive -> if (v.isString && v.content.isNotBlank()) append(key).append(": ").append(v.content).append('\n')
                }
            }
            walk("", r)
        }

        private const val DIM = 512

        /** «Эмбеддинг» без внешней модели: слова и триграммы, хешированные в 512 измерений (как на сервере раньше). */
        fun ngram(text: String): FloatArray {
            val v = FloatArray(DIM)
            fun add(tok: String, w: Float) {
                var h = -0x340d631b7bdddcdbL // FNV-1a 64
                for (b in tok.toByteArray()) {
                    h = h xor (b.toLong() and 0xff)
                    h *= 0x100000001b3L
                }
                val idx = java.lang.Long.remainderUnsigned(h, DIM.toLong()).toInt()
                v[idx] += if (h < 0) -w else w
            }
            text.lowercase().split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotEmpty() }.forEach { word ->
                add("w:$word", 2f)
                val rs = "#$word#"
                val cps = rs.codePoints().toArray()
                for (i in 0..cps.size - 3) add(String(cps, i, 3), 1f)
            }
            val n = sqrt(v.sumOf { (it * it).toDouble() }).toFloat()
            if (n > 0) for (i in v.indices) v[i] /= n
            return v
        }

        private fun dot(a: FloatArray, b: FloatArray): Double = a.indices.sumOf { (a[it] * b[it]).toDouble() }
    }
}
