package com.stayconnect.app.p2p

import com.stayconnect.app.R
import com.stayconnect.app.str

import android.content.Context
import android.util.Log
import com.stayconnect.app.AppLog
import com.stayconnect.app.Graph
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.TimeUnit

/**
 * Узел Yggdrasil (yggdrasil-lite tcp_node) как дочерний процесс.
 * Исходящие соединения — через его SOCKS5, входящие с оверлейного порта 7700 — на StorageServer.
 * Узел работает, пока он кому-то нужен (acquire/release) или включён постоянный режим.
 */
object YggNode {
    const val STORE_PORT = 7700
    const val SOCKS_PORT = 17710
    private const val TAG = "YggNode"
    private const val PEERS_URL = "https://publicpeers.neilalexander.dev/publicnodes.json"

    /** [transit] — режим узла: null — неизвестно, false — лист (только подключение). */
    data class Status(
        val running: Boolean = false,
        val address: String? = null,
        val peersUp: Int = 0,
        val bestPeerRttMs: Int? = null,
        val error: String? = null,
        val transit: Boolean? = null,
    )

    private val _status = MutableStateFlow(Status())
    val status: StateFlow<Status> = _status

    // Обработчик на всякий случай: сбой фоновой задачи узла не должен ронять приложение.
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO + kotlinx.coroutines.CoroutineExceptionHandler { _, e -> Log.w(TAG, "node task failed", e) }
    )
    private val lock = Mutex()
    private var process: Process? = null
    private var users = 0
    private var stopJob: Job? = null
    @Volatile var persistent = false
    @Volatile var notary = false

    val address: String? get() = _status.value.address
    val log = ArrayDeque<String>()

    suspend fun acquire(context: Context): Boolean {
        lock.withLock {
            users++
            stopJob?.cancel()
            if (process?.isAlive != true) start(context.applicationContext)
        }
        // Проверка SOCKS — это сетевой сокет: только не в главном потоке (иначе NetworkOnMainThreadException).
        return withContext(Dispatchers.IO) { awaitReady() }
    }

    suspend fun release() = lock.withLock {
        users = (users - 1).coerceAtLeast(0)
        if (users == 0 && !persistent) {
            stopJob?.cancel()
            stopJob = scope.launch {
                delay(30_000)
                lock.withLock { if (users == 0 && !persistent) stopLocked() }
            }
        }
    }

    suspend fun <T> use(context: Context, block: suspend () -> T): T {
        if (!acquire(context)) {
            release()
            throw IllegalStateException(status.value.error ?: str(R.string.s_68490bde))
        }
        try {
            return block()
        } finally {
            release()
        }
    }

    suspend fun setPersistent(context: Context, on: Boolean): Boolean {
        persistent = on
        return if (on) {
            acquire(context).also { release() }
        } else {
            lock.withLock { if (users == 0) stopLocked() }
            true
        }
    }

    suspend fun restart(context: Context): Boolean {
        val restarted = lock.withLock {
            val oldProcess = process
            if (oldProcess?.isAlive != true) return@withLock false
            stopLocked()
            withContext(Dispatchers.IO) {
                if (!oldProcess.waitFor(5, TimeUnit.SECONDS)) {
                    oldProcess.destroyForcibly()
                    if (!oldProcess.waitFor(5, TimeUnit.SECONDS)) {
                        error("Timed out stopping the Yggdrasil process")
                    }
                }
            }
            start(context.applicationContext)
            true
        }
        return !restarted || awaitReady()
    }

    private suspend fun start(context: Context) = withContext(Dispatchers.IO) {
        val exe = File(context.applicationInfo.nativeLibraryDir, "libyggnode.so")
        if (!exe.canExecute()) {
            _status.value = Status(error = str(R.string.s_75097640))
            return@withContext
        }
        val settings = Graph.settings
        val publicPeers = if (settings.yggUsePublicPeers) ensurePeers(context) else null
        val customPeers = parseYggPeerUris(settings.yggManualPeers)
        val peers = buildPeerFile(context, publicPeers, customPeers)
        val key = File(context.filesDir, "ygg.key")
        val cmd = mutableListOf(
            exe.absolutePath, "--key", key.absolutePath,
            "--socks", "127.0.0.1:$SOCKS_PORT", "--forward", "$STORE_PORT", "--open", "$STORE_PORT",
            "--target", settings.yggTargetPeers.toString(),
            "--peer-timeout", settings.yggPeerTimeoutSeconds.toString(),
            "--quality-interval", settings.yggQualityIntervalSeconds.toString(),
        )
        if (!settings.yggUsePublicPeers) cmd += "--no-public"
        if (settings.yggRespondToPings) cmd += "--ping-replies"
        if (peers != null) cmd += listOf("--peers", peers.absolutePath)
        StorageServer.start(context)
        val p = ProcessBuilder(cmd).directory(context.filesDir).redirectErrorStream(true).start()
        process = p
        _status.value = Status(running = true)
        scope.launch { readOutput(p) }
    }

    private val peersLine = Regex("""^peers: (\d+)\s+sockets:""")
    private val peerRttLine = Regex("""\brtt=(\d+)\s+ms\b""")

    private fun readOutput(p: Process) {
        // При остановке узла поток вывода закрывается и чтение бросает IOException — это штатно,
        // но непойманное исключение в корутине роняет всё приложение.
        try {
            readLines(p)
        } catch (e: java.io.IOException) {
            Log.i(TAG, "tcp_node output closed: ${e.message}")
        }
        val code = runCatching { p.waitFor() }.getOrDefault(-1)
        Log.i(TAG, "tcp_node exited with $code")
        if (process === p) {
            process = null
            _status.value = Status(error = if (code == 0) null else str(R.string.s_9a08b7c6, code))
        }
    }

    private fun readLines(p: Process) {
        p.inputStream.bufferedReader().forEachLine { line ->
            synchronized(log) {
                log.addLast(line)
                while (log.size > 200) log.removeFirst()
            }
            if (line.startsWith("device address:")) {
                _status.value = _status.value.copy(address = line.substringAfter(':').trim())
            }
            // Режим узла: транзит выключен — узел только подключается и отдаёт своё.
            if (line.startsWith("transit:")) {
                val on = line.substringAfter(':').trim().startsWith("on")
                _status.value = _status.value.copy(transit = on)
                AppLog.i(
                    "node",
                    if (on) "транзит включён: узел пересылает чужой трафик"
                    else "транзит выключен: узел только подключается и отдаёт своё",
                )
            }
            // Периодическая сводка tcp_node: «peers: N  sockets: M  candidates: K».
            peersLine.find(line)?.let {
                _status.value = _status.value.copy(
                    peersUp = it.groupValues[1].toInt(),
                    bestPeerRttMs = null,
                )
            }
            if (line.trimStart().startsWith("out ")) {
                peerRttLine.find(line)?.groupValues?.get(1)?.toIntOrNull()?.let { rtt ->
                    val best = _status.value.bestPeerRttMs
                    _status.value = _status.value.copy(bestPeerRttMs = best?.coerceAtMost(rtt) ?: rtt)
                }
            }
        }
    }

    /** Готов, когда известен адрес и слушает SOCKS. Пиры подключаются ещё несколько секунд. */
    private suspend fun awaitReady(): Boolean = withTimeoutOrNull(30_000) {
        while (true) {
            if (process?.isAlive != true) return@withTimeoutOrNull false
            if (address != null && socksOpen()) return@withTimeoutOrNull true
            delay(300)
        }
        @Suppress("UNREACHABLE_CODE") false
    } ?: false

    private fun socksOpen(): Boolean = runCatching {
        Socket().use { it.connect(InetSocketAddress("127.0.0.1", SOCKS_PORT), 300) }
        true
    }.getOrDefault(false)

    private fun stopLocked() {
        process?.destroy()
        process = null
        StorageServer.stop()
        _status.value = Status()
    }

    /** Список публичных пиров Yggdrasil; на Android нет curl, поэтому качаем сами раз в сутки. */
    private fun ensurePeers(context: Context): File? {
        val file = File(context.filesDir, "peers.json")
        if (file.isFile && System.currentTimeMillis() - file.lastModified() < 24 * 3600_000L) return file
        return runCatching {
            val client = OkHttpClient.Builder().callTimeout(20, TimeUnit.SECONDS).build()
            client.newCall(Request.Builder().url(PEERS_URL).build()).execute().use { r ->
                if (!r.isSuccessful) error("HTTP ${r.code}")
                file.writeBytes(r.body!!.bytes())
            }
            file
        }.getOrElse {
            Log.w(TAG, "peers list download failed", it)
            file.takeIf { it.isFile }
        }
    }

    private fun buildPeerFile(context: Context, publicPeers: File?, customPeers: List<String>): File? {
        if (customPeers.isEmpty()) return publicPeers
        val publicList = publicPeers?.let { file ->
            val parsed = Json.parseToJsonElement(file.readText()) as? JsonObject
                ?: error("Public peer list must be a JSON object")
            parsed
        }
        val customList = buildJsonObject {
            customPeers.forEach { uri ->
                put(uri, buildJsonObject { put("up", true) })
            }
        }
        val combined = buildJsonObject {
            publicList?.forEach { (key, value) -> put(key, value) }
            put("stayConnect-manual-peers", customList)
        }
        return File(context.filesDir, "peers-active.json").apply {
            writeText(combined.toString())
        }
    }

    fun logText(): String = synchronized(log) { log.joinToString("\n") }

    @Suppress("unused")
    private val graph get() = Graph
}
