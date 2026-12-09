package com.stayconnect.app.wifi

import com.stayconnect.app.R
import com.stayconnect.app.str

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSuggestion
import android.os.Build
import android.provider.Settings
import com.stayconnect.app.data.WifiNetwork
import com.stayconnect.app.data.WifiSecurity

data class NearbyNetwork(
    val ssid: String,
    val security: WifiSecurity,
    val level: Int,
    val bssid: String,
    val frequency: Int = 0,
    /** Когда точка найдена сканированием, мкс с загрузки (ScanResult.timestamp). 0 — неизвестно. */
    val seenAtUs: Long = 0L,
) {
    /** Когда точка найдена (epoch, мс); 0 — неизвестно. */
    fun seenAtEpochMs(): Long {
        if (seenAtUs <= 0L) return 0L
        return System.currentTimeMillis() - (android.os.SystemClock.elapsedRealtime() - seenAtUs / 1000L)
    }
    val band: String get() = when (frequency) {
        in 2400..2500 -> str(R.string.s_393c62f4)
        in 4900..5900 -> str(R.string.s_c7e489a5)
        in 5925..7125 -> str(R.string.s_e8ab312f)
        else -> ""
    }

    /** Уровень сигнала 0..4 по dBm. */
    val bars: Int get() = when {
        level >= -55 -> 4
        level >= -65 -> 3
        level >= -75 -> 2
        level >= -85 -> 1
        else -> 0
    }
}

object WifiTools {
    /** Окно свежести результатов сканирования для списка сетей рядом, мс. */
    const val SCAN_FRESH_MS = 90_000L

    /** Окно свежести для фоновых задач (доступ рядом, замеры) — Android ограничивает частоту сканирования. */
    const val SCAN_FRESH_BACKGROUND_MS = 180_000L

    /**
     * Свежесть результата сканирования: [seenAtUs] — время получения в микросекундах с загрузки
     * (ScanResult.timestamp), [nowUs] — текущее время в тех же единицах.
     *
     * Android отдаёт и закешированные результаты (особенно при троттлинге сканирования), поэтому
     * сети, найденные давно, убираем: в «Сетях рядом» должны быть только те, что видны сейчас.
     * Время неизвестно или из другого источника — считаем результат свежим.
     */
    fun isFreshScanResult(seenAtUs: Long, nowUs: Long, maxAgeMs: Long): Boolean {
        if (seenAtUs <= 0L || maxAgeMs <= 0L) return true
        val ageUs = nowUs - seenAtUs
        if (ageUs < 0L) return true
        return ageUs <= maxAgeMs * 1000L
    }


    /**
     * Разрешения для списка сетей рядом. Результаты сканирования Android отдаёт только с геолокацией
     * (проверено на Android 15: одного NEARBY_WIFI_DEVICES мало), на 13+ нужен ещё NEARBY_WIFI_DEVICES.
     */
    val scanPermissions: Array<String> =
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            arrayOf(android.Manifest.permission.ACCESS_FINE_LOCATION, android.Manifest.permission.NEARBY_WIFI_DEVICES)
        } else {
            arrayOf(android.Manifest.permission.ACCESS_FINE_LOCATION)
        }

    fun hasScanPermission(context: Context): Boolean = scanPermissions.all {
        androidx.core.content.ContextCompat.checkSelfPermission(context, it) == android.content.pm.PackageManager.PERMISSION_GRANTED
    }

    /** Запросить новое сканирование. Android разрешает около 4 запросов за 2 минуты, иначе вернёт старые результаты. */
    @Suppress("DEPRECATION")
    fun requestScan(context: Context): Boolean =
        context.applicationContext.getSystemService(WifiManager::class.java).startScan()

    /**
     * Все точки доступа из последнего сканирования (каждый BSSID отдельно).
     * Устаревшие результаты отбрасываются: [maxAgeMs] — окно свежести, 0 — не фильтровать.
     */
    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    fun scanResults(context: Context, maxAgeMs: Long = SCAN_FRESH_MS): List<NearbyNetwork> {
        val wm = context.applicationContext.getSystemService(WifiManager::class.java)
        val nowUs = android.os.SystemClock.elapsedRealtime() * 1000L
        return wm.scanResults
            .filter { isFreshScanResult(it.timestamp, nowUs, maxAgeMs) }
            .map { r ->
                val caps = r.capabilities.orEmpty()
                val sec = when {
                    "WEP" in caps -> WifiSecurity.WEP
                    "PSK" in caps || "SAE" in caps || "EAP" in caps -> WifiSecurity.WPA
                    else -> WifiSecurity.OPEN
                }
                NearbyNetwork(r.SSID.orEmpty(), sec, r.level, r.BSSID.orEmpty().uppercase(), r.frequency, r.timestamp)
            }
            .sortedByDescending { it.level }
    }

    /** Сети поблизости из последнего сканирования. Требует разрешения на поиск Wi-Fi. */
    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    fun nearby(context: Context, maxAgeMs: Long = SCAN_FRESH_MS): List<NearbyNetwork> {
        val wm = context.applicationContext.getSystemService(WifiManager::class.java)
        wm.startScan() // может быть ограничено системой, тогда вернутся кешированные результаты
        val nowUs = android.os.SystemClock.elapsedRealtime() * 1000L
        return wm.scanResults
            .filter { isFreshScanResult(it.timestamp, nowUs, maxAgeMs) }
            .filter { it.SSID.isNotBlank() }
            .map { r ->
                val caps = r.capabilities.orEmpty()
                val sec = when {
                    "WEP" in caps -> WifiSecurity.WEP
                    "PSK" in caps || "SAE" in caps || "EAP" in caps -> WifiSecurity.WPA
                    else -> WifiSecurity.OPEN
                }
                NearbyNetwork(r.SSID, sec, r.level, r.BSSID.orEmpty().uppercase(), r.frequency, r.timestamp)
            }
            .sortedByDescending { it.level }
            .distinctBy { it.ssid }
    }

    fun isWifiEnabled(context: Context): Boolean =
        context.applicationContext.getSystemService(WifiManager::class.java).isWifiEnabled

    /**
     * Предлагает системе подключиться к сети. На Android 11+ показывается
     * системный диалог «Сохранить сеть?», на Android 10 — уведомление-подсказка.
     * Возвращает текст ошибки или null при успехе.
     */
    fun connect(context: Context, network: WifiNetwork): String? {
        val builder = WifiNetworkSuggestion.Builder().setSsid(network.ssid)
        when (network.security) {
            WifiSecurity.WPA -> builder.setWpa2Passphrase(network.password)
            WifiSecurity.WEP -> return str(R.string.s_d0b72ff9) +
                str(R.string.s_0623148e)
            WifiSecurity.OPEN -> Unit
        }
        if (network.hidden) builder.setIsHiddenSsid(true)
        val suggestion = try {
            builder.build()
        } catch (e: IllegalArgumentException) {
            return str(R.string.s_95ed4a47, e.message)
        }

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val intent = Intent(Settings.ACTION_WIFI_ADD_NETWORKS)
                .putParcelableArrayListExtra(Settings.EXTRA_WIFI_NETWORK_LIST, arrayListOf(suggestion))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            null
        } else {
            val wm = context.applicationContext.getSystemService(WifiManager::class.java)
            val status = wm.addNetworkSuggestions(listOf(suggestion))
            if (status == WifiManager.STATUS_NETWORK_SUGGESTIONS_SUCCESS ||
                status == WifiManager.STATUS_NETWORK_SUGGESTIONS_ERROR_ADD_DUPLICATE
            ) null else str(R.string.s_59c7cc76, status)
        }
    }

    fun shareText(network: WifiNetwork): String = buildString {
        append("Wi-Fi: ").append(network.ssid).append('\n')
        if (network.security != WifiSecurity.OPEN) append(str(R.string.s_503e6b2a)).append(network.password).append('\n')
        append(str(R.string.s_b736e640)).append(network.security.label)
        if (network.hidden) append(str(R.string.s_15443b49))
        if (network.note.isNotBlank()) append('\n').append(network.note)
    }
}
