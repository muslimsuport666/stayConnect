package com.stayconnect.app.net

import com.stayconnect.app.R
import com.stayconnect.app.str

import com.stayconnect.app.Graph
import com.stayconnect.app.Settings
import com.stayconnect.app.p2p.P2pClient
import com.stayconnect.app.p2p.YggNode
import com.stayconnect.app.crypto.B64
import com.stayconnect.app.crypto.Identity
import com.stayconnect.app.crypto.requestMessage
import com.google.crypto.tink.subtle.Random
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

class ApiException(val code: Int, message: String) : Exception(message)

val json = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
    encodeDefaults = true
}

@Serializable data class RegisterReq(val boxKey: String, val name: String, val token: String)
@Serializable data class PutRecordReq(val nonce: String, val ciphertext: String, val signature: String, val wrappedKey: String)
@Serializable data class PutRecordResp(val seq: Long)
@Serializable data class GrantReq(val wrappedKey: String)
@Serializable data class GrantInfo(val recipient: String, val name: String = "", val grantedAt: Long = 0)
@Serializable data class UserInfo(val signKey: String, val boxKey: String, val name: String = "")
@Serializable data class SyncRecord(
    val id: String,
    val owner: String,
    val nonce: String? = null,
    val ciphertext: String? = null,
    val signature: String? = null,
    val wrappedKey: String? = null,
    val deleted: Boolean = false,
    val seq: Long,
)
@Serializable data class SyncResp(val seq: Long, val records: List<SyncRecord>, val accessible: List<String>)
@Serializable data class ExtractedNetwork(
    val ssid: String,
    val password: String? = null,
    val security: String = "UNKNOWN",
    val bssid: String? = null,
    val band: String? = null,
    val confidence: Double = 0.0,
)
@Serializable data class ExtractResp(
    val isRouterLabel: Boolean,
    val networks: List<ExtractedNetwork>,
    val model: String = "",
    /** Сведения об устройстве для библиотеки знаний (как ответила модель). */
    val router: kotlinx.serialization.json.JsonObject? = null,
)
@Serializable private data class ErrorResp(val error: String = "")

/** Клиент сервера stayConnect. Каждый запрос подписывается ключом пользователя. */
class Api(private val settings: Settings, private val identity: () -> Identity) {
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(150, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()

    private suspend fun call(
        method: String, path: String, body: ByteArray? = null, contentType: String = "application/json",
        extraHeaders: Map<String, String> = emptyMap(),
    ): String {
        val servers = Graph.servers.activeServers().ifEmpty { listOf(settings.serverUrl).filter { it.isNotBlank() } }
        var last: Exception? = null
        for (base in servers) {
            try {
                val result = String(callAt(base, method, path, body, contentType, extraHeaders))
                Graph.servers.report(base, true)
                return result
            } catch (e: ApiException) {
                if (e.code != 502 && e.code != 503 && e.code != 504) throw e
                Graph.servers.report(base, false)
                last = e
            } catch (e: java.io.IOException) {
                Graph.servers.report(base, false)
                last = e
            }
        }
        throw last ?: ApiException(0, str(R.string.s_05b25543))
    }

    /** Подписанный запрос к любому серверу (библиотека, администрирование). */
    suspend fun callAt(
        base: String, method: String, path: String, body: ByteArray? = null, contentType: String = "application/json",
        extraHeaders: Map<String, String> = emptyMap(),
    ): ByteArray =
        withContext(Dispatchers.IO) {
            if (base.isBlank()) throw ApiException(0, str(R.string.s_05b25543))
            val url = (base + path).toHttpUrlOrNull() ?: throw ApiException(0, str(R.string.s_ee10d26a))
            val me = identity()
            val ts = System.currentTimeMillis()
            val nonce = B64.enc(Random.randBytes(16))
            val uri = url.encodedPath + (url.encodedQuery?.let { "?$it" } ?: "")
            val msg = requestMessage(method, uri, ts, nonce, body ?: ByteArray(0))
            val request = Request.Builder()
                .url(url)
                .header("X-SC-Key", me.id)
                .header("X-SC-Time", ts.toString())
                .header("X-SC-Nonce", nonce)
                .header("X-SC-Sig", B64.enc(me.sign(msg)))
                .method(method, body?.toRequestBody(contentType.toMediaType()))
                .apply { extraHeaders.forEach { (k, v) -> header(k, v) } }
                .build()
            val http = if (P2pClient.isYggUrl(base)) Graph.p2pClient.clientFor(base).newBuilder()
                .readTimeout(150, TimeUnit.SECONDS).writeTimeout(60, TimeUnit.SECONDS).build() else client
            val exec = suspend {
                http.newCall(request).execute()
            }
            val response = if (P2pClient.isYggUrl(base)) YggNode.use(Graph.app) { exec() } else exec()
            response.use { resp ->
                val bytes = resp.body?.bytes() ?: ByteArray(0)
                if (!resp.isSuccessful) {
                    val err = runCatching { json.decodeFromString<ErrorResp>(String(bytes)).error }.getOrNull()
                    throw ApiException(resp.code, err?.ifBlank { null } ?: "HTTP ${resp.code}")
                }
                bytes
            }
        }

    private suspend inline fun <reified T> send(method: String, path: String, body: Any?): String =
        call(method, path, body?.let { json.encodeToString(kotlinx.serialization.serializer<T>(), it as T).toByteArray() })

    suspend fun register(boxKey: String, name: String, token: String) {
        send<RegisterReq>("POST", "/v1/register", RegisterReq(boxKey, name, token))
    }

    suspend fun user(key: String): UserInfo = json.decodeFromString(call("GET", "/v1/users/$key"))

    suspend fun putRecord(id: String, req: PutRecordReq): Long =
        json.decodeFromString<PutRecordResp>(send<PutRecordReq>("PUT", "/v1/records/$id", req)).seq

    suspend fun deleteRecord(id: String) {
        call("DELETE", "/v1/records/$id")
    }

    suspend fun grants(id: String): List<GrantInfo> = json.decodeFromString(call("GET", "/v1/records/$id/grants"))

    suspend fun grant(id: String, recipient: String, wrappedKey: String) {
        send<GrantReq>("PUT", "/v1/records/$id/grants/$recipient", GrantReq(wrappedKey))
    }

    suspend fun revoke(id: String, recipient: String) {
        call("DELETE", "/v1/records/$id/grants/$recipient")
    }

    suspend fun sync(since: Long): SyncResp = json.decodeFromString(call("GET", "/v1/sync?since=$since"))

    /** Распознавание через любой узел сети, у которого есть ключ OpenRouter (главного сервера нет). */
    suspend fun extract(jpeg: ByteArray): ExtractResp {
        val nodes = Graph.servers.activeServers().ifEmpty { throw ApiException(0, str(R.string.s_a50a01f6)) }
        var last: Exception? = null
        for (base in nodes) {
            try {
                return json.decodeFromString(String(callAt(base, "POST", "/v1/extract", jpeg, "image/jpeg", mapOf("X-SC-Model" to settings.ocrModel))))
            } catch (e: ApiException) {
                last = e
                if (e.code != 503 && e.code != 502 && e.code != 429) throw e
            } catch (e: java.io.IOException) {
                last = e
            }
        }
        throw ApiException(503, str(R.string.s_4ef7aae2) + (last?.message?.let { " ($it)" } ?: ""))
    }
}
