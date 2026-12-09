package com.stayconnect.app.wifi

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.net.wifi.WifiManager
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import com.stayconnect.app.Graph
import com.stayconnect.app.crypto.Identity
import com.stayconnect.app.p2p.BinReader
import com.stayconnect.app.p2p.BinWriter
import com.stayconnect.app.p2p.CatalogEntity
import com.stayconnect.app.p2p.NetObject
import com.stayconnect.app.p2p.SampleEntity
import com.stayconnect.app.p2p.SampleZone
import com.stayconnect.app.p2p.TxBody
import com.stayconnect.app.p2p.TxType
import com.stayconnect.app.p2p.uuidFromBytes
import com.stayconnect.app.p2p.toHex
import com.stayconnect.app.p2p.hexToBytes
import com.google.crypto.tink.subtle.Random
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Точки доступа из базы: каталог и свои сети. Замеры делаются только для них — чужие точки рядом
 * не записываются и не отправляются. Свой роутер на 2,4 и 5 ГГц — по общему началу адреса (5 байт).
 */
class KnownPoints(private val full: Set<String>, private val prefixes: Set<String>) {
    fun contains(bssid: String): Boolean {
        val b = bssid.uppercase()
        return b in full || (b.length == 17 && b.substring(0, 14) in prefixes)
    }

    val isEmpty get() = full.isEmpty()

    companion object {
        suspend fun load(): KnownPoints {
            // Только адреса: тяжёлые строки каталога и сетей ради проверки «известна ли точка» не нужны.
            val all = (Graph.p2pDao.catalogBssids() + Graph.db.networks().activeBssids())
                .map { it.uppercase().replace('-', ':') }.filter { it.length == 17 && it != "00:00:00:00:00:00" }.toSet()
            return KnownPoints(all, all.map { it.substring(0, 14) }.toSet())
        }
    }
}

/** Зона покрытия точки доступа: центр, радиус до уровня −85 dBm, средний уровень по замерам. */
data class Zone(val bssid: String, val lat: Double, val lon: Double, val radiusM: Double, val avgRssi: Int, val samples: Int)

object Coverage {
    private const val EDGE_DBM = -85.0
    private const val PATH_LOSS_N = 3.0
    private const val P0_DEFAULT = -40.0 // уровень на расстоянии 1 м у типичного роутера

    fun distanceM(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val dy = (lat2 - lat1) * 111_320.0
        val dx = (lon2 - lon1) * 111_320.0 * cos(Math.toRadians((lat1 + lat2) / 2))
        return sqrt(dx * dx + dy * dy)
    }

    private fun modelDistance(rssi: Double, p0: Double) = 10.0.pow((p0 - rssi) / (10 * PATH_LOSS_N))

    /**
     * Центр — среднее мест замеров, взвешенное по силе сигнала; средний уровень — по всем замерам.
     * Радиус: по модели затухания (уровень на 1 м подбирается по замерам, если их достаточно и они разнесены)
     * и не меньше самого дальнего места, где сигнал был не хуже −85 dBm.
     */
    fun compute(samples: List<SampleEntity>): Map<String, Zone> = samples.groupBy { it.bssid }.mapValues { (bssid, cells) ->
        val weights = cells.map { it.count * 10.0.pow((it.rssi + 100) / 20.0) }
        val sw = weights.sum()
        val lat = cells.indices.sumOf { cells[it].lat * weights[it] } / sw
        val lon = cells.indices.sumOf { cells[it].lon * weights[it] } / sw
        val n = cells.sumOf { it.count }
        val avg = cells.sumOf { it.rssi.toDouble() * it.count } / n
        val dists = cells.map { distanceM(lat, lon, it.lat, it.lon) }
        // Подбор по замерам — только если они из разных мест (клетки ~11 м, разброс ≥ 30 м), а не дрожание GPS на месте.
        val places = cells.map { (it.lat * 1e4).roundToInt() to (it.lon * 1e4).roundToInt() }.distinct().size
        val spread = dists.maxOrNull() ?: 0.0
        val p0 = if (places >= 4 && spread >= 30) {
            cells.indices.map { cells[it].rssi + 10 * PATH_LOSS_N * log10(dists[it].coerceAtLeast(1.0)) }.sorted().let { it[it.size / 2] }
                .coerceIn(-60.0, -20.0)
        } else P0_DEFAULT
        val observed = cells.indices.filter { cells[it].rssi >= EDGE_DBM }.maxOfOrNull { dists[it] } ?: 0.0
        val radius = maxOf(modelDistance(EDGE_DBM, p0), observed).coerceIn(10.0, 250.0)
        Zone(bssid, lat, lon, radius, avg.roundToInt(), n)
    }

    /**
     * Зоны по сводке из базы: центр и уровень уже посчитаны, осталось оценить радиус.
     * Радиус — по модели затухания от среднего уровня; разброса по клеткам здесь нет,
     * зато строк в разы меньше, чем самих замеров.
     */
    fun zonesFrom(rows: List<SampleZone>): Map<String, Zone> {
        val out = HashMap<String, Zone>()
        for (r in rows) {
            val bssid = r.bssid.uppercase()
            val avg = r.rssi.roundToInt()
            val radius = modelDistance(avg.coerceAtLeast(EDGE_DBM.toInt()).toDouble(), P0_DEFAULT).coerceIn(10.0, 250.0)
            out[bssid] = Zone(bssid, r.lat, r.lon, radius, avg, r.count)
        }
        return out
    }

    /** Зона сети по её BSSID; у роутера с 2,4 и 5 ГГц адреса отличаются последним байтом — берём ближайшего «соседа». */
    fun zoneFor(bssid: String, zones: Map<String, Zone>): Zone? {
        val b = bssid.uppercase()
        zones[b]?.let { return it }
        if (b.length != 17) return null
        val prefix = b.substring(0, 14)
        return zones.values.filter { it.bssid.startsWith(prefix) }.maxByOrNull { it.samples }
    }
}

/**
 * Пока приложение открыто: замеры сигнала (сканирование Wi-Fi + координаты), бесплатный доступ к сетям каталога,
 * которые телефон видит рядом, и отметка «использовано», когда телефон подключился по выданному паролю.
 */
object SignalRecorder {
    private const val TAG = "Signal"

    /** Размер страницы чтения замеров. */
    private const val PAGE = 5000

    /** Сколько чужих замеров удаляем за раз. */
    private const val DELETE_BATCH = 500

    /** Сколько своих замеров отдаём по сети за раз. */
    private const val MAX_SHARE = 5000

    /** Сколько замеров перечитываем, пока ищем свои (защита от долгого сканирования). */
    private const val MAX_SCAN = 50000

    /** Клетка места: округление до ~11 м, чтобы замеры одного места копились в одну строку. */
    private fun cell(v: Double): Double = Math.round(v * 1e4) / 1e4
    private val mutex = Mutex()
    private val tried = HashMap<String, Long>()

    /** Сети из последнего сканирования — по ним каталог показывает «что рядом». */
    val lastScan = kotlinx.coroutines.flow.MutableStateFlow<List<NearbyNetwork>>(emptyList())

    private fun hasLocation(context: Context) =
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    suspend fun location(context: Context): Location? {
        if (!hasLocation(context)) return null
        val lm = context.getSystemService(LocationManager::class.java)
        val providers = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER).filter { runCatching { lm.isProviderEnabled(it) }.getOrDefault(false) }
        if (Build.VERSION.SDK_INT >= 30) {
            for (p in providers) {
                val fix = withTimeoutOrNull(12_000) {
                    suspendCancellableCoroutine<Location?> { cont ->
                        lm.getCurrentLocation(p, null, context.mainExecutor) { cont.resume(it) }
                    }
                }
                if (fix != null) return fix
            }
        }
        return providers.mapNotNull { runCatching { lm.getLastKnownLocation(it) }.getOrNull() }
            .filter { System.currentTimeMillis() - it.time < 60_000 }.minByOrNull { it.accuracy }
    }

    /** Один шаг: сканирование, замеры, доступ к сетям рядом, засчитать использование. Возвращает число новых замеров. */
    suspend fun tick(context: Context): Int = mutex.withLock {
        if (!WifiTools.hasScanPermission(context)) return 0
        runCatching { WifiTools.requestScan(context) }
        // Для фоновых задач окно шире: Android ограничивает частоту сканирования.
        val scan = WifiTools.scanResults(context, maxAgeMs = WifiTools.SCAN_FRESH_BACKGROUND_MS)
            .filter { it.bssid.length == 17 && it.bssid != "00:00:00:00:00:00" }
        lastScan.value = scan
        var stored = 0
        // Замеряем только точки из базы (каталог и свои сети).
        val known = KnownPoints.load()
        val inBase = scan.filter { known.contains(it.bssid) }
        if (Graph.settings.signalRecording && inBase.isNotEmpty()) {
            val loc = location(context)
            if (loc != null && loc.accuracy <= 40f) {
                val now = System.currentTimeMillis()
                // Замеры копим по клеткам ~11 м: строка одна на клетку, в ней счётчик и средний уровень.
                val lat = cell(loc.latitude)
                val lon = cell(loc.longitude)
                for (n in inBase) {
                    val c = Graph.p2pDao.cellAt(n.bssid, lat, lon)
                    if (c == null) {
                        Graph.p2pDao.insertSamples(listOf(SampleEntity(bssid = n.bssid, lat = lat, lon = lon, rssi = n.level, count = 1, ts = now)))
                    } else {
                        val count = c.count + 1
                        val avg = ((c.rssi * c.count + n.level).toDouble() / count).roundToInt()
                        Graph.p2pDao.updateCell(c.id, avg, count, now)
                    }
                }
                stored = inBase.size
            }
        }
        runCatching { autoAccess(scan) }.onFailure { Log.w(TAG, "nearby access", it) }
        runCatching { reportUseIfConnected(context) }.onFailure { Log.w(TAG, "use", it) }
        stored
    }

    /** С обычным доступом: пароли сетей каталога, которые телефон реально видит рядом, — сами, не больше 3 за шаг. */
    private suspend fun autoAccess(scan: List<NearbyNetwork>) {
        // Пароли — только с обычным доступом; без него сети рядом видны лишь как «есть в базе».
        if (scan.isEmpty() || !Graph.notary.registered || !Graph.dist.isMember) return
        val locals = Graph.db.networks().allActive()
        val localUuids = locals.map { it.uuid }.toSet()
        val catalog: List<CatalogEntity> = Graph.p2pDao.catalogAll()
            .filter { uuidFromBytes(it.id.hexToBytes()) !in localUuids && it.bssid.length == 17 && Graph.market.ledger.value?.state(it.id)?.let { s -> s.name != "FAILED" && s.name != "STALE" && s.name != "REPLACED" } != false }
        if (catalog.isEmpty()) return
        val matches = NearbyMatcher.match(scan,
            locals.map { LocalRef(it.id, it.ssid, it.bssid) },
            catalog.map { CatalogRef(it.id, it.ssid, it.bssid) })
            .filter { it.catalog != null && it.local == null && it.catalogKind != MatchKind.NAME && it.best.level >= -85 }
        val now = System.currentTimeMillis()
        for (m in matches.take(3)) {
            val id = m.catalog!!.id
            if ((tried[id] ?: 0) > now - 3600_000) continue
            tried[id] = now
            val acquired = runCatching { Graph.market.acquire(id, verify = false, nearby = true) }
                .onFailure { Log.w(TAG, "access ${m.ssid}: ${it.message}") }.getOrNull() ?: continue
            val uuid = uuidFromBytes(id.hexToBytes())
            Graph.settings.pendingUses = Graph.settings.pendingUses + (uuid to acquired.receiptSeq)
        }
    }

    /** Телефон подключён к сети, пароль которой получен доступом рядом: автору — баллы (один раз на доступ). */
    @Suppress("DEPRECATION")
    private suspend fun reportUseIfConnected(context: Context) {
        val pending = Graph.settings.pendingUses
        if (pending.isEmpty()) return
        val info = context.applicationContext.getSystemService(WifiManager::class.java).connectionInfo ?: return
        val ssid = info.ssid?.removeSurrounding("\"").orEmpty()
        val bssid = info.bssid?.uppercase().orEmpty()
        if (ssid.isEmpty() || ssid == "<unknown ssid>") return
        for ((uuid, seq) in pending) {
            val n = Graph.db.networks().getByUuid(uuid) ?: continue
            val same = (n.bssid.isNotBlank() && n.bssid.uppercase().substring(0, minOf(14, n.bssid.length)) == bssid.take(14)) || n.ssid == ssid
            if (!same) continue
            runCatching { Graph.notary.submit(TxType.USE, TxBody.use(seq, Graph.notary.newNonce())) }
                .onSuccess { Log.i(TAG, "use of ${n.ssid} reported") }
                .onFailure { if (it.message?.contains("already") != true && it.message?.contains("too old") != true) return }
            Graph.settings.pendingUses = Graph.settings.pendingUses - uuid
        }
    }

    /**
     * Отдать свои замеры сети: по клеткам ~11 м, средний уровень и число замеров, без времени.
     * Подписаны одноразовым ключом — по объекту нельзя узнать, чей это телефон.
     */
    suspend fun share(): Int = withContext(Dispatchers.IO) {
        val known = KnownPoints.load()
        // Свои замеры читаем страницами: их бывают миллионы, в память всё не влезет.
        val mine = ArrayList<SampleEntity>()
        var after = 0L
        var scanned = 0
        while (mine.size < MAX_SHARE && scanned < MAX_SCAN) {
            val page = Graph.p2pDao.unsharedSamplesPage(after, PAGE)
            if (page.isEmpty()) break
            after = page.last().id
            scanned += page.size
            mine += page.filter { known.contains(it.bssid) }
        }
        if (mine.isEmpty()) return@withContext 0
        val cells = mine.groupBy { Triple(it.bssid, (it.lat * 1e4).roundToInt(), (it.lon * 1e4).roundToInt()) }
            .map { (k, v) -> Triple(k, v.sumOf { it.rssi * it.count } / v.sumOf { it.count }, v.sumOf { it.count }) }
        cells.chunked(400).forEach { chunk ->
            val w = BinWriter().uv(chunk.size.toLong())
            chunk.forEach { (k, rssi, count) ->
                w.fixed(k.first.split(':').map { it.toInt(16).toByte() }.toByteArray())
                    .i32(k.second * 1000).i32(k.third * 1000).u8((-rssi).coerceIn(0, 255)).u16(count.coerceAtMost(65535))
            }
            val anon = Identity.generate().let { (s, b) -> Identity.fromPrivate(s, b) }
            val obj = NetObject.build(anon, "SCM1", Random.randBytes(16), 1, w.toByteArray())
            Graph.blocks.putAny(obj.raw)
            Graph.p2pDao.markOpened(obj.id.toHex()) // свои замеры уже есть в таблице
            runCatching { Graph.dist.pushToNodes(obj.raw) }
        }
        Graph.p2pDao.markShared(mine.map { it.id })
        mine.size
    }

    /** Замеры других телефонов из сети (SCM1) — в общую таблицу замеров. */
    suspend fun ingest(): Int = withContext(Dispatchers.IO) {
        val known = KnownPoints.load()
        var added = 0
        for (o in Graph.p2pDao.unopened("SCM1")) {
            val raw = Graph.blocks.read(o.cid)
            val obj = raw?.let { runCatching { NetObject.parse(it) }.getOrNull() }
            if (obj != null) runCatching {
                val r = BinReader(obj.sealed)
                val n = r.uv().toInt().coerceAtMost(1000)
                val rows = (0 until n).map {
                    val mac = r.fixed(6).joinToString(":") { b -> "%02X".format(b) }
                    SampleEntity(bssid = mac, lat = r.i32() / 1e7, lon = r.i32() / 1e7, rssi = -r.u8(), count = r.u16(), ts = 0, shared = true)
                }.filter { known.contains(it.bssid) } // замеры других точек (старые версии) не берём
                Graph.p2pDao.insertSamples(rows)
                added += rows.size
            }
            Graph.p2pDao.markOpened(o.id)
        }
        added
    }

    /** Удалить замеры точек, которых нет в базе (сделанные до версии 4.7 или ставшие лишними). */
    suspend fun pruneUnknown(): Int = withContext(Dispatchers.IO) {
        val known = KnownPoints.load()
        if (known.isEmpty) return@withContext 0
        // Замеры листаем страницами: только номера и MAC, полные строки читать незачем.
        var after = 0L
        var removed = 0
        val extra = ArrayList<Long>()
        while (true) {
            val page = Graph.p2pDao.sampleIdsPage(after, PAGE)
            if (page.isEmpty()) break
            after = page.last().id
            for (s in page) if (!known.contains(s.bssid)) extra += s.id
            if (extra.size >= DELETE_BATCH) {
                Graph.p2pDao.deleteSamples(extra.toList())
                removed += extra.size
                extra.clear()
            }
        }
        if (extra.isNotEmpty()) {
            Graph.p2pDao.deleteSamples(extra.toList())
            removed += extra.size
        }
        removed
    }
}
