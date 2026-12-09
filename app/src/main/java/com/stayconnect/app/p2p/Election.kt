package com.stayconnect.app.p2p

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
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/**
 * Выборы нотариуса между живыми узлами (машина состояний — в Rust-ядре).
 * Каждые несколько секунд узел рассылает пульс; если нотариуса нет, он молчит > 10 с или наступили
 * новые сутки — голосует за детерминированного кандидата и рассылает голос. Набравший кворум итог
 * рассылается всем. Избранный узел запускает у себя движок нотариуса, остальные — останавливают.
 */
object Election {
    private const val TAG = "Election"
    private const val TICK_MS = 3_000L

    data class Status(
        val running: Boolean = false,
        val term: Long = 0,
        val notary: String? = null, // hex ключа выборов нотариуса
        val iAm: Boolean = false,
        val live: Int = 0,
    )

    private val _status = MutableStateFlow(Status())
    val status: StateFlow<Status> = _status

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO +
        kotlinx.coroutines.CoroutineExceptionHandler { _, e -> Log.w(TAG, "election task failed", e) })
    private var job: Job? = null
    @Volatile var core: ElectionCore? = null
        private set

    private val fast by lazy {
        Graph.p2pClient.clientFor("http://[200::1]:1").newBuilder()
            .connectTimeout(5, TimeUnit.SECONDS).readTimeout(5, TimeUnit.SECONDS).callTimeout(7, TimeUnit.SECONDS)
            .build()
    }

    @Synchronized
    fun start(context: Context) {
        if (job?.isActive == true) return
        val s = Graph.settings
        val seed = s.electionSeed?.hexToBytes() ?: com.google.crypto.tink.subtle.Random.randBytes(32).also {
            s.electionSeed = it.toHex()
        }
        core = ElectionCore.open(seed)
        job = scope.launch {
            YggNode.setPersistent(context.applicationContext, true)
            while (isActive) {
                runCatching { tick() }.onFailure { Log.w(TAG, "tick failed", it) }
                delay(TICK_MS)
            }
        }
    }

    @Synchronized
    fun stop() {
        job?.cancel()
        job = null
        core?.close()
        core = null
        _status.value = Status()
    }

    private suspend fun tick() {
        val c = core ?: return
        val now = System.currentTimeMillis()
        val peers = peerUrls()
        broadcast(peers, "/p2p/v1/hb", c.heartbeat(now))

        // Новичок или отставший узел забирает текущий итог выборов у соседей.
        if (c.term() == 0L || c.behind()) {
            for (u in peers.take(6)) {
                val e = get("$u/p2p/v1/elect") ?: continue
                if (c.applyElect(e, now)) break
            }
        }

        if (c.needsElection(now)) {
            c.voteSelf(now)?.let { (vote, elect) ->
                broadcast(peers, "/p2p/v1/vote", vote)
                if (elect != null) adopt(elect, peers, now)
            }
        }
        updateRole()
    }

    /** Применить итог и разослать его. */
    fun adopt(elect: ByteArray, peers: List<String>? = null, now: Long = System.currentTimeMillis()) {
        val c = core ?: return
        if (c.applyElect(elect, now)) {
            AppLog.i("election", "избран нотариус: срок " + c.term() + ", ключ " + (c.notary()?.toHex()?.take(12) ?: "?"))
            Log.i(TAG, "elected notary for term ${c.term()}: ${c.notary()?.toHex()?.take(12)}")
            scope.launch { broadcast(peers ?: peerUrls(), "/p2p/v1/elect", elect) }
            updateRole()
        }
    }

    // --- входящие (StorageServer) ---
    fun onHeartbeat(raw: ByteArray): Boolean = core?.addHeartbeat(raw, System.currentTimeMillis()) ?: false

    fun onVote(raw: ByteArray): Boolean {
        val c = core ?: return false
        c.addVote(raw, System.currentTimeMillis())?.let { adopt(it) }
        return true
    }

    fun onElect(raw: ByteArray): Boolean {
        val c = core ?: return false
        val before = c.term()
        adopt(raw)
        return c.term() > before
    }

    fun lastElect(): ByteArray? = core?.lastElect()?.takeIf { it.isNotEmpty() }

    /** Избранный узел ведёт журнал, остальные — нет. */
    private fun updateRole() {
        val c = core ?: return
        val now = System.currentTimeMillis()
        val notary = c.notary()
        val iAm = notary != null && notary.contentEquals(c.me())
        _status.value = Status(true, c.term(), notary?.toHex(), iAm, c.live(now))
        AppLog.d("election", "статус: срок " + c.term() + ", живых узлов " + c.live(now) + (if (iAm) ", я нотариус" else ""))
        if (iAm && Graph.notaryEngine == null) scope.launch { runCatching { Graph.becomeNotary() }.onFailure { Log.w(TAG, "become notary", it) } }
        if (!iAm && notary != null && Graph.notaryEngine != null) Graph.stopNotaryEngine()
    }

    private suspend fun peerUrls(): List<String> {
        val now = System.currentTimeMillis()
        val myAddr = YggNode.address
        return Graph.p2pDao.peers()
            .filter { it.persistent && now - it.lastOk < 2 * 3600_000L && it.ygg != myAddr }
            .take(30)
            .map { Graph.p2pClient.nodeUrl(it.ygg, it.port) }
    }

    private fun broadcast(peers: List<String>, path: String, body: ByteArray) {
        if (body.isEmpty()) return
        for (u in peers) scope.launch {
            runCatching {
                fast.newCall(
                    Request.Builder().url("$u$path")
                        .post(body.toRequestBody("application/octet-stream".toMediaType())).build()
                ).execute().close()
            }
        }
    }

    private fun get(url: String): ByteArray? = runCatching {
        fast.newCall(Request.Builder().url(url).build()).execute().use { r ->
            if (r.isSuccessful) r.body?.bytes()?.takeIf { it.isNotEmpty() } else null
        }
    }.getOrNull()
}
