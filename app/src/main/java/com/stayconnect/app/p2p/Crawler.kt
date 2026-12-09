package com.stayconnect.app.p2p

import com.stayconnect.app.AppLog
import com.stayconnect.app.R
import com.stayconnect.app.str

import android.content.Context
import android.util.Log
import com.stayconnect.app.Settings
import com.stayconnect.app.crypto.Identity
import com.stayconnect.app.data.DbProgress
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Обход сети: от сервера и известных узлов по спискам их соседей (как в BitTorrent/IPFS),
 * у каждого узла — новые записи по индексу. Запускается раз в час и вручную.
 */
class Crawler(
    private val context: Context,
    private val dao: P2pDao,
    private val blocks: BlockStore,
    private val client: P2pClient,
    private val settings: Settings,
    private val identity: () -> Identity,
    private val market: () -> Market,
    private val registry: () -> ServerRegistry,
    /** После обхода: открыть новые объекты (база знаний, личные записи, доступы). */
    private val onCrawled: suspend () -> Unit = {},
) {
    private val mutex = Mutex()

    data class Result(val visited: Int, val reachable: Int, val newRecords: Int, val tookMs: Long) {
        override fun toString() = str(R.string.s_f0f3f547, reachable, visited, newRecords, tookMs / 1000)
    }

    suspend fun rememberPeer(n: NodeRecord): Boolean {
        val key = n.sign.toHex()
        if (key == identity().signPub.toHex()) return false
        val old = dao.peer(key)
        if (old != null && old.ts >= n.ts) return false
        dao.upsertPeer(
            PeerEntity(key, n.box.toHex(), yggText(n.ygg), n.port, n.persistent, n.ts, n.raw,
                old?.lastOk ?: 0, old?.lastTry ?: 0, old?.failures ?: 0, old?.indexSince ?: 0)
        )
        return old == null
    }

    suspend fun crawl(): Result = mutex.withLock {
        DbProgress.begin(KEY, str(R.string.dbstate_task_crawl))
        try {
            YggNode.use(context) { crawlLocked() }
        } finally {
            DbProgress.finish(KEY)
        }
    }

    private suspend fun crawlLocked(): Result {
        val started = System.currentTimeMillis()
        val me = NodeRecord.build(identity(), yggBytes(YggNode.address!!), YggNode.STORE_PORT, YggNode.persistent)
        val newRecords = AtomicInteger(0)
        val reachable = AtomicInteger(0)
        val visited = HashSet<String>()
        val queue = ArrayDeque<PeerEntity>()

        // Сначала журнал: по нему проверяется, что авторы объектов — участники сети.
        registry().ensureSeeded()
        runCatching { market().refreshLedger() }.onFailure { Log.w(TAG, "ledger", it) }
        val servers = registry().p2pServers()
        val server = servers.firstOrNull()
        for (s in servers) if (visit(s, null, me, newRecords)) reachable.incrementAndGet()
        dao.peers().sortedWith(compareByDescending<PeerEntity> { it.persistent }.thenByDescending { it.lastOk }).forEach(queue::addLast)

        while (queue.isNotEmpty() && visited.size < MAX_PEERS && System.currentTimeMillis() - started < MAX_TIME) {
            val batch = generateSequence { queue.removeFirstOrNull() }.filter { visited.add(it.signKey) }.take(PARALLEL).toList()
            if (batch.isEmpty()) break
            coroutineScope {
                batch.map { p ->
                    async {
                        val ok = visit(client.nodeUrl(p.ygg, p.port), p, me, newRecords)
                        if (ok) reachable.incrementAndGet()
                    }
                }.awaitAll()
            }
            DbProgress.step(KEY, visited.size, MAX_PEERS, str(R.string.dbstate_task_crawl_nodes, visited.size))
            // Новые узлы, о которых узнали от соседей, тоже обходим.
            dao.peers().filter { it.signKey !in visited && queue.none { q -> q.signKey == it.signKey } && it.lastTry < started }
                .forEach(queue::addLast)
        }
        dao.prunePeers(24, System.currentTimeMillis() - 3 * 24 * 3600_000L)

        // Нотариусы, найденные среди узлов, попадают в реестр серверов.
        runCatching { registry().discover() }.onFailure { Log.w(TAG, "discover", it) }
        runCatching { market().replicate() }.onFailure { Log.w(TAG, "replicate", it) }
        runCatching { market().refreshLedger() }.onFailure { Log.w(TAG, "ledger", it) }
        runCatching { onCrawled() }.onFailure { Log.w(TAG, "after crawl", it) }

        val result = Result(visited.size + servers.size, reachable.get(), newRecords.get(), System.currentTimeMillis() - started)
        AppLog.i(
            "net",
            "обход сети: посещено " + result.visited + ", доступно " + result.reachable +
                ", новых записей " + result.newRecords + ", " + result.tookMs + " мс"
        )
        settings.lastCrawlAt = System.currentTimeMillis()
        settings.lastCrawlSummary = result.toString()
        return result
    }

    /** Один узел: соседи, новые записи, объявление о себе. */
    private suspend fun visit(base: String, peer: PeerEntity?, me: NodeRecord, newRecords: AtomicInteger): Boolean {
        val now = System.currentTimeMillis()
        return try {
            client.peers(base).forEach { raw -> runCatching { rememberPeer(NodeRecord.parse(raw)) } }
            val since = peer?.indexSince ?: settings.serverIndexSince
            // Полная копия: забираем все объекты сети, которых у нас нет или есть старее.
            // Сначала отсекаем уже известное — качать зря нечего.
            val wanted = client.index(base, since)
                .filter { item ->
                    val known = dao.objectById(item.id.toHex())
                    known == null || known.version < item.version
                }
                .take(maxOf(0, MAX_NEW_RECORDS - newRecords.get()))
            if (wanted.isNotEmpty()) {
                // Блоки качаем одновременно: по очереди обход одного узла с сотней объектов тянулся минутами.
                val gate = Semaphore(6)
                coroutineScope {
                    wanted.map { item ->
                        async {
                            gate.withPermit {
                                runCatching { blocks.putAny(client.block(base, item.cid.toHex())) }
                                    .onSuccess { if (it) newRecords.incrementAndGet() }
                            }
                        }
                    }.awaitAll()
                }
            }
            runCatching { client.announce(base, me) }
            if (peer != null) {
                dao.upsertPeer((dao.peer(peer.signKey) ?: peer).copy(lastOk = now, lastTry = now, failures = 0, indexSince = now - 60_000))
            } else {
                settings.serverIndexSince = now - 60_000
            }
            true
        } catch (e: Exception) {
            if (peer != null) {
                val cur = dao.peer(peer.signKey) ?: peer
                dao.upsertPeer(cur.copy(lastTry = now, failures = cur.failures + 1))
            }
            false
        }
    }

    companion object {
        private const val TAG = "Crawler"

        /** Ключ счётчика хода работы. */
        const val KEY = "crawl"
        private const val MAX_PEERS = 500
        private const val MAX_TIME = 10 * 60_000L
        private const val PARALLEL = 6
        private const val MAX_NEW_RECORDS = 5000
    }
}
