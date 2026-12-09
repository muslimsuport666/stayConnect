package com.stayconnect.app.photo

import android.util.Log
import com.stayconnect.app.Graph
import com.stayconnect.app.crypto.sha256
import com.stayconnect.app.net.ExtractResp
import com.stayconnect.app.net.json
import com.stayconnect.app.p2p.BinReader
import com.stayconnect.app.p2p.BinWriter
import com.stayconnect.app.p2p.NodeRecord
import com.stayconnect.app.p2p.TxBody
import com.stayconnect.app.p2p.TxType
import com.stayconnect.app.p2p.YggNode
import com.stayconnect.app.p2p.ed25519Verify
import com.stayconnect.app.p2p.toHex
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/**
 * Распознавание фото для других участников. Постоянный узел со своим ключом OpenRouter может включить услугу:
 * он принимает снимки (не больше N в сутки от одного участника), распознаёт своим ключом и получает 1 балл за снимок —
 * участник подтверждает обработку записью OCR_SERVED в журнале. Без своего ключа телефон ищет такие узлы в сети.
 *
 * Запрос: "SCOCR1" K32 участник  u64 ts  bytes jpeg  S64 подпись участника.
 */
object OcrService {
    const val FLAG_OCR = 4
    private const val TAG = "Ocr"
    private val counts = ConcurrentHashMap<String, Int>()
    @Volatile private var day = ""
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Узел сейчас принимает снимки: постоянный, включена услуга, есть свой ключ или свой адрес API. */
    fun serving(): Boolean = YggNode.persistent && Graph.settings.ocrServe &&
        (Graph.settings.openRouterKey.isNotBlank() || Graph.settings.ocrBaseUrl.isNotBlank())

    /** Обработка запроса на узле. Ответ — JSON распознавания. */
    suspend fun handle(body: ByteArray): Pair<Int, ByteArray> {
        if (!serving()) return 503 to "recognition is not offered by this node".toByteArray()
        val r = BinReader(body)
        if (String(r.fixed(6)) != "SCOCR1") return 400 to "bad request".toByteArray()
        val client = r.fixed(32)
        val ts = r.u64()
        val jpeg = r.bytes(4 * 1024 * 1024)
        val signed = r.pos
        val sig = r.fixed(64)
        r.done()
        if (!ed25519Verify(client, body.copyOfRange(0, signed), sig)) return 403 to "bad signature".toByteArray()
        if (Math.abs(System.currentTimeMillis() - ts) > 5 * 60_000) return 400 to "stale request".toByteArray()
        val who = client.toHex()
        if (who == Graph.identity.signPub.toHex()) return 400 to "own request".toByteArray()
        if (Graph.dist.state?.active?.contains(who) != true) return 403 to "not a confirmed participant".toByteArray()
        val today = java.time.LocalDate.now().toString()
        if (today != day) { day = today; counts.clear() }
        val used = counts.merge(who, 1, Int::plus)!!
        if (used > Graph.settings.ocrServePerUser.coerceAtLeast(1)) {
            counts.merge(who, -1, Int::plus)
            return 429 to "daily limit for this participant reached".toByteArray()
        }
        return try {
            val resp = Graph.openRouter.extract(jpeg)
            200 to json.encodeToString(ExtractResp.serializer(), resp).toByteArray()
        } catch (e: Exception) {
            counts.merge(who, -1, Int::plus)
            502 to (e.message ?: "recognition failed").toByteArray()
        }
    }

    /** Найти в сети узлы, которые распознают фото, и отдать снимок первому ответившему. null — таких узлов нет. */
    suspend fun extractViaNetwork(jpeg: ByteArray): ExtractResp? {
        val me = Graph.identity
        val since = System.currentTimeMillis() - 24 * 3600_000L
        val nodes = Graph.p2pDao.peers()
            .filter { it.signKey != me.signPub.toHex() && (it.lastOk > since || it.lastTry == 0L) }
            .mapNotNull { p -> runCatching { NodeRecord.parse(p.raw) }.getOrNull()?.takeIf { it.flags and FLAG_OCR != 0 }?.let { p to it } }
        if (nodes.isEmpty()) return null
        val ts = System.currentTimeMillis()
        val w = BinWriter().fixed("SCOCR1".toByteArray()).fixed(me.signPub).u64(ts).bytes(jpeg)
        val unsigned = w.toByteArray()
        val req = unsigned + me.sign(unsigned)
        var last: Exception? = null
        for ((peer, node) in nodes) {
            try {
                val raw = YggNode.use(Graph.app) {
                    Graph.p2pClient.callSlow("POST", Graph.p2pClient.nodeUrl(peer.ygg, peer.port) + "/p2p/v1/ocr", req)
                }
                val resp = json.decodeFromString(ExtractResp.serializer(), String(raw))
                // Подтверждение для журнала: узлу — балл за снимок.
                scope.launch {
                    runCatching { Graph.notary.submit(TxType.OCR_SERVED, TxBody.ocrServed(node.sign, sha256(jpeg), Graph.notary.newNonce())) }
                        .onFailure { Log.w(TAG, "ocr reward: ${it.message}") }
                }
                return resp
            } catch (e: Exception) {
                Log.w(TAG, "node ${peer.signKey.take(8)}: ${e.message}")
                last = e
            }
        }
        throw last ?: IllegalStateException("no recognition nodes")
    }
}
