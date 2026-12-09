package com.stayconnect.app.wifi

import com.stayconnect.app.R
import com.stayconnect.app.str

/** Насколько уверенно точка доступа рядом совпала с записью в базе. */
enum class MatchKind(private val labelRes: Int) {
    BSSID(R.string.s_2413b6b0),
    SAME_ROUTER(R.string.s_cf5fb4e2),
    NAME(R.string.s_deea8a21),;
    val label: String get() = str(labelRes)
}

data class LocalRef(val id: Long, val ssid: String, val bssid: String)
data class CatalogRef(val id: String, val ssid: String, val bssid: String)

data class NearbyMatch(
    val ssid: String,
    /** Все BSSID этой сети рядом, лучший сигнал первым. */
    val points: List<NearbyNetwork>,
    val local: LocalRef?,
    val localKind: MatchKind?,
    val catalog: CatalogRef?,
    val catalogKind: MatchKind?,
) {
    val best: NearbyNetwork get() = points.first()
    val known: Boolean get() = local != null || catalog != null
}

/**
 * Сопоставление сетей рядом с базой. BSSID у разных диапазонов одного роутера обычно отличаются
 * только последним байтом, поэтому совпадение первых пяти байт считается «тем же роутером».
 * Совпадение одного имени слабее: одинаковые имена у разных роутеров встречаются часто.
 */
object NearbyMatcher {
    private fun norm(mac: String) = mac.uppercase().replace('-', ':').trim()
    private fun prefix(mac: String) = norm(mac).substringBeforeLast(':')
    private fun valid(mac: String) = norm(mac).matches(Regex("^[0-9A-F]{2}(:[0-9A-F]{2}){5}$")) && norm(mac) != "00:00:00:00:00:00"

    private fun <T> find(points: List<NearbyNetwork>, ssid: String, items: List<T>, bssidOf: (T) -> String, ssidOf: (T) -> String): Pair<T, MatchKind>? {
        val macs = points.map { norm(it.bssid) }.filter(::valid)
        items.firstOrNull { valid(bssidOf(it)) && norm(bssidOf(it)) in macs }?.let { return it to MatchKind.BSSID }
        val prefixes = macs.map(::prefix).toSet()
        items.firstOrNull { valid(bssidOf(it)) && prefix(bssidOf(it)) in prefixes && ssidOf(it) == ssid }?.let { return it to MatchKind.SAME_ROUTER }
        if (ssid.isEmpty()) return null
        // По имени — только если у записи нет BSSID или он не противоречит увиденному.
        items.firstOrNull { ssidOf(it) == ssid && (!valid(bssidOf(it)) || prefix(bssidOf(it)) in prefixes) }
            ?.let { return it to MatchKind.NAME }
        return items.firstOrNull { ssidOf(it) == ssid }?.let { it to MatchKind.NAME }
    }

    fun match(scan: List<NearbyNetwork>, locals: List<LocalRef>, catalog: List<CatalogRef>): List<NearbyMatch> {
        // Скрытые сети (без имени) группируем по BSSID, остальные — по имени.
        val groups = scan.groupBy { it.ssid.ifEmpty { "\u0000" + it.bssid } }
        return groups.map { (key, pts) ->
            val ssid = if (key.startsWith("\u0000")) "" else key
            val points = pts.sortedByDescending { it.level }
            val l = find(points, ssid, locals, { it.bssid }, { it.ssid })
            val c = find(points, ssid, catalog, { it.bssid }, { it.ssid })
            NearbyMatch(ssid, points, l?.first, l?.second, c?.first, c?.second)
        }.sortedWith(compareByDescending<NearbyMatch> { it.known }.thenByDescending { it.best.level })
    }
}
