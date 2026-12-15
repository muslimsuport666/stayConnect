package com.stayconnect.app.p2p

import android.util.Log
import com.stayconnect.app.Settings
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/** Сеть баллов: серверы с одним ключом нотариуса (кластер). */
data class ServerNetwork(val notaryKey: String, val servers: List<ServerEntity>) {
    val online: Int get() = servers.count { it.enabled && it.online }
}

/**
 * Реестр серверов: встроенные, введённые вручную, из списков кластеров и найденные при обходе сети.
 * Запросы к нотариусу идут к серверам активной сети по очереди — от живого и быстрого к остальным.
 */
class ServerRegistry(private val dao: P2pDao, private val client: P2pClient, private val settings: Settings) {

    fun observe(): Flow<List<ServerEntity>> = dao.observeServers()

    suspend fun ensureSeeded() {
        BOOTSTRAP.forEach { dao.insertServer(ServerEntity(normalize(it), null, SOURCE_DEFAULT)) }
    }

    fun normalize(url: String): String = normalizeUrl(url)

    suspend fun add(url: String, source: String = SOURCE_MANUAL): ServerEntity {
        val u = normalize(url)
        dao.insertServer(ServerEntity(u, null, source))
        return probe(dao.server(u)!!)
    }

    suspend fun remove(url: String) = dao.deleteServer(url)

    suspend fun setEnabled(url: String, on: Boolean) {
        dao.server(url)?.let { dao.upsertServer(it.copy(enabled = on)) }
    }

    /** Сеть баллов, с которой сейчас работает приложение. */
    val activeNotary: String? get() = settings.notaryKey

    /** Серверы активной сети: живые и быстрые первыми. */
    suspend fun activeServers(): List<String> {
        val active = activeNotary
        val list = dao.servers().filter { it.enabled && !it.keyChanged && (active == null || it.notaryKey == active) }
        val urls = list.sortedWith(compareBy<ServerEntity> { !it.online }.thenBy { it.failures }.thenBy { if (it.rttMs > 0) it.rttMs else Int.MAX_VALUE })
            .map { it.url }
        settings.serverUrl = urls.firstOrNull().orEmpty()
        return urls
    }

    /** Все рабочие серверы любых сетей — для обмена каталогом и узлами. */
    suspend fun p2pServers(): List<String> =
        dao.servers().filter { it.enabled && !it.keyChanged && (it.online || it.lastTry == 0L) }.map { it.url }

    /** Все ключи нотариусов, которым доверяем как хранитель (для проверки квитанций). */
    suspend fun knownNotaryKeys(): List<String> =
        dao.servers().filter { it.enabled && !it.keyChanged }.mapNotNull { it.notaryKey }.distinct()

    suspend fun networks(): List<ServerNetwork> =
        dao.servers().filter { it.notaryKey != null }.groupBy { it.notaryKey!! }.map { (k, v) -> ServerNetwork(k, v) }
            .sortedByDescending { it.online }

    suspend fun report(url: String, ok: Boolean, rttMs: Int = 0) {
        val s = dao.server(url) ?: return
        val now = System.currentTimeMillis()
        dao.upsertServer(
            if (ok) s.copy(lastOk = now, lastTry = now, failures = 0, rttMs = if (rttMs > 0) rttMs else s.rttMs)
            else s.copy(lastTry = now, failures = s.failures + 1)
        )
    }

    /** Проверка сервера: ключ нотариуса, время отклика, список кластера. */
    suspend fun probe(s: ServerEntity): ServerEntity {
        val started = System.currentTimeMillis()
        val raw = try {
            client.call("GET", "${s.url}/n/v1/info")
        } catch (e: Exception) {
            Log.w(TAG, "probe ${s.url} failed: ${e.javaClass.simpleName}: ${e.message}", e)
            report(s.url, false)
            return dao.server(s.url) ?: s
        }
        val rtt = (System.currentTimeMillis() - started).toInt().coerceAtLeast(1)
        val r = BinReader(raw)
        val key = r.fixed(32).toHex()
        repeat(6) { r.u32() }
        r.u8()
        val cluster = if (r.hasMore()) (0 until r.uv().toInt().coerceAtMost(32)).map { r.str(256) } else emptyList()
        val now = System.currentTimeMillis()
        val changed = s.notaryKey != null && s.notaryKey != key
        if (changed) Log.w(TAG, "notary key of ${s.url} changed — server disabled")
        val updated = s.copy(
            notaryKey = if (changed) s.notaryKey else key, keyChanged = s.keyChanged || changed,
            lastOk = now, lastTry = now, failures = 0, rttMs = rtt,
        )
        dao.upsertServer(updated)
        if (!changed) for (u in cluster) {
            val n = runCatching { normalize(u) }.getOrNull() ?: continue
            if (n.startsWith("http") && dao.server(n) == null) dao.insertServer(ServerEntity(n, key, SOURCE_CLUSTER))
        }
        return updated
    }

    /**
     * Поиск серверов: проверяет известные, добавляет нотариусов, найденных среди узлов сети,
     * и при необходимости выбирает активную сеть. Возвращает число серверов на связи.
     * [force] — проверить и те серверы, что недавно не ответили (ручной поиск).
     */
    suspend fun discover(force: Boolean = false): Int = coroutineScope {
        ensureSeeded()
        // Узлы с флагом «нотариус» из обхода сети.
        for (p in dao.peers()) {
            val node = runCatching { NodeRecord.parse(p.raw) }.getOrNull() ?: continue
            if (node.flags and FLAG_NOTARY != 0) {
                dao.insertServer(ServerEntity(client.nodeUrl(p.ygg, p.port), null, SOURCE_FOUND))
            }
        }
        val gate = Semaphore(4)
        val now = System.currentTimeMillis()
        // Два прохода: первый может добавить серверы из списков кластеров — второй проверяет только новые.
        // Раньше проверялись все серверы дважды: недоступный сервер стоит до 25 с ожидания, и обход вставал.
        var probed = emptySet<String>()
        repeat(2) {
            val targets = dao.servers().filter { s ->
                s.enabled && !s.keyChanged && s.url !in probed &&
                    (force || s.lastTry == 0L || s.online || now - s.lastTry > DEAD_RETRY_MS)
            }
            if (targets.isEmpty()) return@repeat
            targets.map { s -> async { gate.withPermit { probe(s) } } }.awaitAll()
            probed = probed + targets.map { it.url }
        }
        chooseActiveIfNeeded()
        dao.servers().count { it.enabled && it.online }
    }

    /** Без активной сети (или если в ней никого нет на связи) — берём сеть с наибольшим числом живых серверов. */
    suspend fun chooseActiveIfNeeded(): String? {
        val nets = networks()
        val current = activeNotary
        val selected = selectActiveNetwork(nets, current)
        if (selected != null && selected != current) activate(selected)
        return selected
    }

    suspend fun activate(notaryKey: String) {
        if (settings.notaryKey != notaryKey) {
            settings.notaryKey = notaryKey
            settings.notaryInfoHex = null
        }
    }

    companion object {
        /** Keep an online current network; switch immediately when it has no reachable servers. */
        fun selectActiveNetwork(nets: List<ServerNetwork>, current: String?): String? {
            if (current != null && nets.any { it.notaryKey == current && it.online > 0 }) return current
            return nets.filter { it.online > 0 }.maxWithOrNull(
                compareBy<ServerNetwork> { n -> n.servers.any { it.source == SOURCE_DEFAULT || it.source == SOURCE_MANUAL } }.thenBy { it.online }
            )?.notaryKey ?: current
        }

        /** «200:1::1», «[200:1::1]:9000», «http://[…]:8080/» → http://[…]:порт без «/» в конце. */
        fun normalizeUrl(url: String): String {
        var u = url.trim().trimEnd('/')
        if (!u.startsWith("http://") && !u.startsWith("https://")) {
            // «200:1::1» или «[200:1::1]:8080» → http://[…]:8080
            val host = u.removePrefix("[").substringBefore("]")
            val port = u.substringAfter("]:", "").ifBlank { "8080" }
            u = if (host.contains(':')) "http://[$host]:$port" else "http://$u"
        }
        return u
        }

        private const val TAG = "ServerRegistry"
        const val FLAG_NOTARY = 2
        const val SOURCE_DEFAULT = "default"
        const val SOURCE_MANUAL = "manual"
        const val SOURCE_CLUSTER = "cluster"
        const val SOURCE_FOUND = "found"

        /** Недоступный сервер не опрашиваем заново раньше этого срока: запрос стоит до 25 с ожидания. */
        const val DEAD_RETRY_MS = 5 * 60_000L

        /** Встроенный стартовый список: с него новый телефон входит в сеть без настройки. */
        val BOOTSTRAP = listOf("http://[200:7fb3:b0f5:93e:c854:de56:ae41:df58]:8080")
    }
}
