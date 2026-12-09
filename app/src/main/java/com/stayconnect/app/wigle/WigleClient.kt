package com.stayconnect.app.wigle

import com.stayconnect.app.R
import com.stayconnect.app.str

import android.os.Build
import com.stayconnect.app.Settings
import com.stayconnect.app.data.WifiNetwork
import com.stayconnect.app.data.WifiSecurity
import com.stayconnect.app.net.json
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import okhttp3.Credentials
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit

class WigleException(message: String) : Exception(message)

@Serializable
data class WigleHit(
    val trilat: Double? = null,
    val trilong: Double? = null,
    val ssid: String? = null,
    val netid: String? = null,
    val lastupdt: String? = null,
    val city: String? = null,
)

@Serializable
private data class SearchResp(val success: Boolean = false, val message: String? = null, val results: List<WigleHit> = emptyList())

@Serializable
private data class UploadResp(val success: Boolean = false, val message: String? = null)

/** WiGLE API v2: поиск координат сети и загрузка своих наблюдений. Пароли в WiGLE не отправляются никогда. */
class WigleClient(private val settings: Settings) {
    private val client = OkHttpClient.Builder().readTimeout(60, TimeUnit.SECONDS).build()
    private val base = "https://api.wigle.net/api/v2"

    private fun auth(): String {
        if (!settings.wigleConfigured) throw WigleException(str(R.string.s_b358da22))
        return Credentials.basic(settings.wigleName, settings.wigleToken)
    }

    private suspend fun execute(request: Request): String = withContext(Dispatchers.IO) {
        client.newCall(request).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            when {
                resp.code == 401 -> throw WigleException(str(R.string.s_787ee81a))
                resp.code == 429 -> throw WigleException(str(R.string.s_d70caed9))
                !resp.isSuccessful -> throw WigleException("WiGLE: HTTP ${resp.code}")
            }
            body
        }
    }

    suspend fun search(bssid: String?, ssid: String?): List<WigleHit> {
        val url = "$base/network/search".toHttpUrl().newBuilder().apply {
            addQueryParameter("resultsPerPage", "25")
            if (!bssid.isNullOrBlank()) addQueryParameter("netid", bssid) else addQueryParameter("ssid", ssid)
        }.build()
        val resp = json.decodeFromString<SearchResp>(execute(Request.Builder().url(url).header("Authorization", auth()).build()))
        if (!resp.success) throw WigleException("WiGLE: ${resp.message ?: "ошибка поиска"}")
        return resp.results.filter { it.trilat != null && it.trilong != null }
    }

    /**
     * Координаты сети: точный поиск по BSSID, иначе по имени — только если оно уникально,
     * чтобы не поставить точку на чужую одноимённую сеть.
     */
    suspend fun locate(network: WifiNetwork): WigleHit? {
        if (network.bssid.isNotBlank()) return search(network.bssid, null).firstOrNull()
        return search(null, network.ssid).filter { it.ssid == network.ssid }.singleOrNull()
    }

    /** Загружает наблюдения (MAC, имя, тип защиты, координаты) в формате WigleWifi CSV. */
    suspend fun upload(networks: List<WifiNetwork>): String {
        val csv = buildCsv(networks)
        val body = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("file", "stayconnect-${System.currentTimeMillis()}.csv", csv.toRequestBody("text/csv".toMediaType()))
            .addFormDataPart("donate", "off")
            .build()
        val raw = execute(Request.Builder().url("$base/file/upload").header("Authorization", auth()).post(body).build())
        val resp = runCatching { json.decodeFromString<UploadResp>(raw) }.getOrDefault(UploadResp(true))
        if (!resp.success) throw WigleException("WiGLE: ${resp.message ?: "загрузка не принята"}")
        return resp.message ?: str(R.string.s_1fb96ed1)
    }

    companion object {
        fun buildCsv(networks: List<WifiNetwork>): String {
            val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
            return buildString {
                append("WigleWifi-1.4,appRelease=stayConnect,model=${Build.MODEL},release=${Build.VERSION.RELEASE},")
                append("device=${Build.DEVICE},display=stayConnect,board=${Build.BOARD},brand=${Build.BRAND}\n")
                append("MAC,SSID,AuthMode,FirstSeen,Channel,RSSI,CurrentLatitude,CurrentLongitude,AltitudeMeters,AccuracyMeters,Type\n")
                for (n in networks) {
                    val auth = when (n.security) {
                        WifiSecurity.WPA -> "[WPA2-PSK-CCMP][ESS]"
                        WifiSecurity.WEP -> "[WEP][ESS]"
                        WifiSecurity.OPEN -> "[ESS]"
                    }
                    val seen = fmt.format(n.photoTakenAt ?: n.createdAt)
                    append(n.bssid.lowercase()).append(',')
                    append(csvField(n.ssid)).append(',')
                    append(auth).append(',').append(seen).append(",0,0,")
                    append(n.lat).append(',').append(n.lon).append(",0,30,WIFI\n")
                }
            }
        }

        private fun csvField(s: String): String =
            if (s.any { it == ',' || it == '"' || it == '\n' }) "\"" + s.replace("\"", "\"\"") + "\"" else s
    }
}
