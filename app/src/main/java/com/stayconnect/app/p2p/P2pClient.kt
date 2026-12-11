package com.stayconnect.app.p2p

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit

class P2pException(val code: Int, message: String) : IOException(message)

data class IndexItem(val id: ByteArray, val cid: ByteArray, val version: Long)

/** HTTP поверх Yggdrasil: все запросы к адресам 200::/7 идут через SOCKS локального узла. */
class P2pClient {
    private val direct = OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build()
    private val viaYgg = direct.newBuilder()
        .proxy(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", YggNode.SOCKS_PORT)))
        // Узел оверлея либо отвечает сразу, либо его нет: дольше 12 секунд ждать бессмысленно,
        // иначе весь цикл обновления растягивается на минуты.
        .connectTimeout(12, TimeUnit.SECONDS)
        .build()

    private val octet = "application/octet-stream".toMediaType()

    fun clientFor(url: String): OkHttpClient = if (isYggUrl(url)) viaYgg else direct

    /** Долгий запрос (распознавание фото на другом узле): до 2 минут на ответ. */
    private val slowYgg by lazy { viaYgg.newBuilder().readTimeout(120, TimeUnit.SECONDS).writeTimeout(60, TimeUnit.SECONDS).build() }

    suspend fun callSlow(method: String, url: String, body: ByteArray): ByteArray = withContext(Dispatchers.IO) {
        val req = Request.Builder().url(url).method(method, body.toRequestBody(octet)).build()
        slowYgg.newCall(req).execute().use { r ->
            val bytes = r.body?.bytes() ?: ByteArray(0)
            if (!r.isSuccessful) throw P2pException(r.code, String(bytes).trim().ifBlank { "HTTP ${r.code}" }.take(200))
            bytes
        }
    }

    suspend fun call(method: String, url: String, body: ByteArray? = null): ByteArray {
        val exec: suspend () -> ByteArray = {
            withContext(Dispatchers.IO) {
                // OkHttp требует тело у POST/PUT, даже пустое.
                val payload = body ?: if (method == "POST" || method == "PUT") ByteArray(0) else null
                val req = Request.Builder().url(url).method(method, payload?.toRequestBody(octet)).build()
                clientFor(url).newCall(req).execute().use { r ->
                    val bytes = r.body?.bytes() ?: ByteArray(0)
                    if (!r.isSuccessful) throw P2pException(r.code, String(bytes).trim().ifBlank { "HTTP ${r.code}" }.take(200))
                    bytes
                }
            }
        }
        // Адреса Yggdrasil доступны только через локальный узел: поднимаем его на время запроса.
        return if (isYggUrl(url)) YggNode.use(com.stayconnect.app.Graph.app) { exec() } else exec()
    }

    fun nodeUrl(ygg: String, port: Int) = "http://[$ygg]:$port"

    suspend fun node(base: String): NodeRecord = NodeRecord.parse(call("GET", "$base/p2p/v1/node"))

    suspend fun peers(base: String): List<ByteArray> {
        val r = BinReader(call("GET", "$base/p2p/v1/peers"))
        val n = r.uv().coerceAtMost(1000)
        return (0 until n.toInt()).map { r.bytes(512) }
    }

    suspend fun announce(base: String, rec: NodeRecord) {
        call("POST", "$base/p2p/v1/announce", rec.raw)
    }

    suspend fun index(base: String, since: Long, offset: Int = 0): List<IndexItem> {
        val r = BinReader(call("GET", "$base/p2p/v1/index?since=$since&offset=$offset"))
        val n = r.uv()
        if (n > 20_000) throw BinException("index page too large")
        return (0 until n.toInt()).map { IndexItem(r.fixed(16), r.fixed(32), r.u64()) }
    }

    suspend fun block(base: String, cid: String): ByteArray = call("GET", "$base/p2p/v1/block/$cid")
    suspend fun putBlock(base: String, raw: ByteArray) { call("PUT", "$base/p2p/v1/block", raw) }
    suspend fun putShare(base: String, raw: ByteArray) { call("PUT", "$base/p2p/v1/share", raw) }
    suspend fun release(base: String, req: ByteArray): ByteArray = call("POST", "$base/p2p/v1/release", req)

    companion object {
        /** http://[2xx:…]:port или http://[3xx:…]:port — адрес в сети Yggdrasil. */
        fun isYggUrl(url: String): Boolean {
            val host = url.substringAfter("://").substringBefore('/').substringAfter('[', "").substringBefore(']', "")
            if (host.isEmpty()) return false
            return runCatching { (yggBytes(host)[0].toInt() and 0xfe) == 0x02 }.getOrDefault(false)
        }
    }
}
