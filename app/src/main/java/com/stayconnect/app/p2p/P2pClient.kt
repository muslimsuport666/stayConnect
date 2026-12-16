package com.stayconnect.app.p2p

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

class P2pException(val code: Int, message: String) : IOException(message)

data class IndexItem(val id: ByteArray, val cid: ByteArray, val version: Long)

/** HTTP поверх Yggdrasil: адреса удалённых узлов пробрасываются на локальные TCP-порты. */
class P2pClient {
    private val direct = OkHttpClient.Builder()
        .addNetworkInterceptor(cleartextGuard)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()
    private val viaYgg = direct.newBuilder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .build()

    private val octet = "application/octet-stream".toMediaType()

    fun clientFor(url: String): OkHttpClient = if (isYggUrl(url)) viaYgg else direct

    /** Долгий запрос (распознавание фото на другом узле): до 2 минут на ответ. */
    private val slowYgg by lazy { viaYgg.newBuilder().readTimeout(120, TimeUnit.SECONDS).writeTimeout(60, TimeUnit.SECONDS).build() }

    suspend fun callSlow(method: String, url: String, body: ByteArray): ByteArray = withContext(Dispatchers.IO) {
        val target = yggTarget(url)
        if (target == null) {
            val req = Request.Builder().url(url).method(method, body.toRequestBody(octet)).build()
            slowYgg.newCall(req).execute().use { r ->
                val bytes = r.body?.bytes() ?: ByteArray(0)
                if (!r.isSuccessful) throw P2pException(r.code, String(bytes).trim().ifBlank { "HTTP ${r.code}" }.take(200))
                bytes
            }
        } else if (YggNode.address == target.first) {
            YggNode.use(com.stayconnect.app.Graph.app) {
                val localUrl = localNodeUrl(url, target.second)
                val req = Request.Builder().url(localUrl).method(method, body.toRequestBody(octet)).build()
                slowYgg.newCall(req).execute().use { r ->
                    val bytes = r.body?.bytes() ?: ByteArray(0)
                    if (!r.isSuccessful) throw P2pException(r.code, String(bytes).trim().ifBlank { "HTTP ${r.code}" }.take(200))
                    bytes
                }
            }
        } else {
            val localPort = YggNode.ensureForward(com.stayconnect.app.Graph.app, target.first, target.second)
            YggNode.use(com.stayconnect.app.Graph.app) {
                val req = Request.Builder().url(forwardedUrl(url, localPort)).method(method, body.toRequestBody(octet)).build()
                slowYgg.newCall(req).execute().use { r ->
                    val bytes = r.body?.bytes() ?: ByteArray(0)
                    if (!r.isSuccessful) throw P2pException(r.code, String(bytes).trim().ifBlank { "HTTP ${r.code}" }.take(200))
                    bytes
                }
            }
        }
    }

    suspend fun call(method: String, url: String, body: ByteArray? = null): ByteArray {
        val exec: suspend (String) -> ByteArray = { requestUrl ->
            withContext(Dispatchers.IO) {
                // OkHttp требует тело у POST/PUT, даже пустое.
                val payload = body ?: if (method == "POST" || method == "PUT") ByteArray(0) else null
                val req = Request.Builder().url(requestUrl).method(method, payload?.toRequestBody(octet)).build()
                clientFor(requestUrl).newCall(req).execute().use { r ->
                    val bytes = r.body?.bytes() ?: ByteArray(0)
                    if (!r.isSuccessful) throw P2pException(r.code, String(bytes).trim().ifBlank { "HTTP ${r.code}" }.take(200))
                    bytes
                }
            }
        }
        // Адреса Yggdrasil доступны только через локальный узел: поднимаем его на время запроса.
        val target = yggTarget(url)
        if (target == null) return exec(url)
        if (YggNode.address == target.first) {
            return YggNode.use(com.stayconnect.app.Graph.app) {
                exec(localNodeUrl(url, target.second))
            }
        }
        val localPort = YggNode.ensureForward(com.stayconnect.app.Graph.app, target.first, target.second)
        return YggNode.use(com.stayconnect.app.Graph.app) {
            exec(forwardedUrl(url, localPort))
        }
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
        internal val cleartextGuard = Interceptor { chain ->
            val url = chain.request().url
            if (url.isHttps || allowsCleartextHost(url.host)) {
                chain.proceed(chain.request())
            } else {
                throw IOException("Cleartext HTTP is only allowed for Yggdrasil or private LAN addresses")
            }
        }

        fun allowsCleartextHost(host: String): Boolean {
            if (host.equals("localhost", ignoreCase = true)) return true
            if (':' !in host) {
                val octets = host.split('.')
                if (octets.size != 4 || octets.any { it.isEmpty() || it.any { c -> !c.isDigit() } }) return false
                val address = octets.map { it.toIntOrNull()?.takeIf { value -> value in 0..255 } ?: return false }
                val first = address[0]
                val second = address[1]
                return first == 10 ||
                    first == 172 && second in 16..31 ||
                    first == 192 && second == 168 ||
                    first == 169 && second == 254 ||
                    first == 127
            }

            val bytes = runCatching { java.net.InetAddress.getByName(host).address }.getOrNull()
                ?: return false
            if (bytes.size != 16) return false
            val first = bytes[0].toInt() and 0xff
            val second = bytes[1].toInt() and 0xff
            val yggdrasil = first and 0xfe == 0x02
            val uniqueLocal = first and 0xfe == 0xfc
            val linkLocal = first == 0xfe && second and 0xc0 == 0x80
            val loopback = bytes.take(15).all { it == 0.toByte() } && bytes[15] == 1.toByte()
            return yggdrasil || uniqueLocal || linkLocal || loopback
        }

        /** http://[2xx:…]:port или http://[3xx:…]:port — адрес в сети Yggdrasil. */
        fun isYggUrl(url: String): Boolean {
            val host = url.substringAfter("://").substringBefore('/').substringAfter('[', "").substringBefore(']', "")
            if (host.isEmpty()) return false
            return runCatching { (yggBytes(host)[0].toInt() and 0xfe) == 0x02 }.getOrDefault(false)
        }

        private fun yggTarget(url: String): Pair<String, Int>? {
            if (!isYggUrl(url)) return null
            val authority = url.substringAfter("://").substringBefore('/')
            val ygg = authority.substringAfter('[').substringBefore(']')
            val port = authority.substringAfter("]:", "").toIntOrNull()
                ?: authority.substringAfter(':', "").toIntOrNull()
                ?: YggNode.STORE_PORT
            return ygg to port
        }

        private fun forwardedUrl(url: String, localPort: Int): String {
            val rest = url.substringAfter("://")
            val authority = rest.substringBefore('/')
            val suffix = rest.removePrefix(authority)
            return "http://127.0.0.1:$localPort$suffix"
        }

        private fun localNodeUrl(url: String, port: Int): String {
            val rest = url.substringAfter("://")
            val authority = rest.substringBefore('/')
            val suffix = rest.removePrefix(authority)
            return "http://127.0.0.1:$port$suffix"
        }
    }
}
