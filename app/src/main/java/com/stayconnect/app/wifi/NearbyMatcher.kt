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
    private val macPattern = Regex("^[0-9A-F]{2}(:[0-9A-F]{2}){5}$")

    private fun norm(mac: String) = mac.uppercase().replace('-', ':').trim()
    private fun prefix(mac: String) = mac.substringBeforeLast(':')
    private fun valid(mac: String) = mac.matches(macPattern) && mac != "00:00:00:00:00:00"

    private data class Indexed<T>(val position: Int, val item: T, val ssid: String)

    fun match(scan: List<NearbyNetwork>, locals: List<LocalRef>, catalog: List<CatalogRef>): List<NearbyMatch> {
        val localIndex = Index(locals, LocalRef::bssid, LocalRef::ssid)
        val catalogIndex = Index(catalog, CatalogRef::bssid, CatalogRef::ssid)
        // Скрытые сети (без имени) группируем по BSSID, остальные — по имени.
        val groups = scan.groupBy { it.ssid.ifEmpty { "\u0000" + it.bssid } }
        return groups.map { (key, pts) ->
            val ssid = if (key.startsWith("\u0000")) "" else key
            val points = pts.sortedByDescending { it.level }
            val l = localIndex.find(points, ssid)
            val c = catalogIndex.find(points, ssid)
            NearbyMatch(ssid, points, l?.first, l?.second, c?.first, c?.second)
        }.sortedWith(compareByDescending<NearbyMatch> { it.known }.thenByDescending { it.best.level })
    }

    private class Index<T>(items: List<T>, bssidOf: (T) -> String, ssidOf: (T) -> String) {
        private val byBssid = HashMap<String, Indexed<T>>()
        private val firstBySsid = HashMap<String, Indexed<T>>()
        private val invalidBssidBySsid = HashMap<String, Indexed<T>>()
        private val byPrefixAndSsid = HashMap<String, HashMap<String, Indexed<T>>>()

        init {
            items.forEachIndexed { position, item ->
                val ssid = ssidOf(item)
                val mac = norm(bssidOf(item))
                val validMac = mac.takeIf(::valid)
                val indexed = Indexed(position, item, ssid)
                firstBySsid.putIfAbsent(ssid, indexed)
                if (validMac == null) {
                    invalidBssidBySsid.putIfAbsent(ssid, indexed)
                } else {
                    byBssid.putIfAbsent(validMac, indexed)
                    byPrefixAndSsid.getOrPut(ssid, ::HashMap).putIfAbsent(prefix(validMac), indexed)
                }
            }
        }

        fun find(points: List<NearbyNetwork>, ssid: String): Pair<T, MatchKind>? {
            val macs = points.asSequence().map { norm(it.bssid) }.filter(::valid).distinct().toList()
            val prefixes = macs.asSequence().map(::prefix).toSet()

            val exact = macs.mapNotNull(byBssid::get).minByOrNull { it.position }
            if (exact != null) return exact.item to MatchKind.BSSID

            val sameRouter = prefixes.mapNotNull { byPrefixAndSsid[ssid]?.get(it) }
                .minByOrNull { it.position }
            if (sameRouter != null) return sameRouter.item to MatchKind.SAME_ROUTER

            if (ssid.isEmpty()) return null

            val compatibleName = sequenceOf(invalidBssidBySsid[ssid])
                .plus(prefixes.asSequence().mapNotNull { byPrefixAndSsid[ssid]?.get(it) })
                .filterNotNull()
                .minByOrNull { it.position }
            if (compatibleName != null) return compatibleName.item to MatchKind.NAME

            return firstBySsid[ssid]?.item?.let { it to MatchKind.NAME }
        }
    }
}
