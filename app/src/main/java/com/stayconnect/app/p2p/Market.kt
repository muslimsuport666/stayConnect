package com.stayconnect.app.p2p

import com.stayconnect.app.AppLog
import com.stayconnect.app.R
import com.stayconnect.app.str

import android.content.Context
import com.stayconnect.app.Settings
import com.stayconnect.app.crypto.B64
import com.stayconnect.app.crypto.Identity
import com.stayconnect.app.data.DbProgress
import com.stayconnect.app.data.AppDatabase
import com.stayconnect.app.data.LocationSource
import com.stayconnect.app.data.RecordSource
import com.stayconnect.app.data.WifiNetwork
import com.stayconnect.app.data.WifiSecurity
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.roundToInt

/**
 * Рынок записей: публикация с разделением ключа между хранителями, бесплатная
 * однократная проверка, покупка за баллы и возврат. Балансы ведёт нотариус.
 */
class Market(
    private val context: Context,
    private val dao: P2pDao,
    private val blocks: BlockStore,
    private val client: P2pClient,
    private val notary: NotaryClient,
    private val settings: Settings,
    private val db: AppDatabase,
    private val identity: () -> Identity,
    private val crawler: () -> Crawler,
    private val registry: () -> ServerRegistry,
) {
    private val _ledger = MutableStateFlow<LedgerState?>(null)

    /** Обновление журнала баллов — по одному разу за раз. */
    private val ledgerMutex = Mutex()

    /** Отпечаток последнего записанного состояния журнала: чтобы не повторять запись. */
    private var ledgerStamp: String? = null
    val ledger: StateFlow<LedgerState?> = _ledger

    val me: String get() = identity().signPub.toHex()

    /** Общие секреты участника (эпохи) — если есть, записи SCR2 открываются офлайн, без хранителей. */
    private fun memberSecrets(): Collection<ByteArray> = com.stayconnect.app.Graph.dist.keys.libSecrets.values

    /** Публичный box последнего общего ключа участника для конверта SCR2; пусто — общего ключа нет. */
    private fun memberBox(): ByteArray =
        com.stayconnect.app.Graph.dist.keys.libSecrets.maxByOrNull { it.key }?.value?.let { KeyGen.boxOf(it) } ?: ByteArray(0)

    /** Сохранить расшифрованную запись в локальную БД сетей; вернуть id. */
    private suspend fun storeDecrypted(rec: RecordBlock, key: ByteArray): Long {
        val private = rec.decrypt(key)
        val networks = db.networks()
        val uuid = uuidFromBytes(rec.id)
        val existing = networks.getByUuid(uuid)
        val local = WifiNetwork(
            id = existing?.id ?: 0, uuid = uuid, owner = B64.enc(rec.owner), ssid = rec.ssid, password = private.password,
            security = WifiSecurity.entries.getOrElse(rec.security) { WifiSecurity.WPA }, hidden = rec.flags and 1 != 0,
            note = private.note, bssid = rec.bssid.joinToString(":") { "%02X".format(it) },
            lat = if (rec.hasLocation) rec.latDeg else null, lon = if (rec.hasLocation) rec.lonDeg else null,
            locationSource = if (rec.hasLocation) LocationSource.entries.getOrElse(rec.locSource) { LocationSource.MANUAL } else null,
            source = RecordSource.PHOTO.takeIf { rec.takenAt > 0 } ?: RecordSource.MANUAL,
            photoTakenAt = rec.takenAt.takeIf { it > 0 }, camera = private.camera, dataKey = B64.enc(key), dirty = false,
        )
        return networks.upsert(local).let { if (existing != null) existing.id else it }
    }

    /**
     * Обновление журнала баллов: запросы идут по одному (журнал общий, а сеть медленная),
     * а запись в журнал работы — только когда журнал действительно изменился:
     * иначе одно и то же сообщение повторяется десятки раз за минуту.
     */
    suspend fun refreshLedger(): LedgerState = ledgerMutex.withLock {
        val state = notary.syncLedger(dao)
        _ledger.value = state
        val stamp = listOf(state.history.size, state.history.lastOrNull()?.seq ?: 0L, state.market.size, state.balances.size).joinToString(":")
        if (stamp != ledgerStamp) {
            ledgerStamp = stamp
            AppLog.i("ledger", "журнал баллов обновлён")
        }
        state
    }

    /** Журнал без сети — из локальной копии. */
    suspend fun loadLocalLedger() {
        val info = notary.cachedInfo() ?: return
        val key = settings.notaryKey?.hexToBytes() ?: return
        _ledger.value = LedgerState.replay(notary.entries(dao, key.toHex(), key), info)
    }

    private fun guardianBase(g: Guardian, peers: Map<String, PeerEntity>): String =
        client.nodeUrl(yggText(g.ygg), peers[g.sign.toHex()]?.port ?: YggNode.STORE_PORT)

    data class PublishResult(val guardians: Int, val threshold: Int, val onlyServer: Boolean, val cid: String)

    class PublishContext internal constructor(
        internal val memberBox: ByteArray,
        internal val candidates: List<Guardian>,
        internal val serverKeys: Set<String>,
        internal val peerPorts: Map<String, PeerEntity>,
    )

    /** Подготавливает узлы-хранители один раз, чтобы пакетная публикация не опрашивала их для каждой сети. */
    suspend fun preparePublishContext(): PublishContext = YggNode.use(context) {
        notary.register()
        preparePublishContextInner()
    }

    /** [finish] = false — отложить разноску блока и обновление журнала до отдельного шага вызывающего кода. */
    suspend fun publish(
        network: WifiNetwork,
        price: Int,
        finish: Boolean = true,
        preparedContext: PublishContext? = null,
    ): PublishResult = YggNode.use(context) {
        DbProgress.begin(KEY, str(R.string.dbstate_task_publish))
        try {
            require(network.owner == B64.enc(identity().signPub)) { str(R.string.s_aa7316be) }
            if (preparedContext == null) notary.register()
            publishInner(network, price, finish, preparedContext ?: preparePublishContextInner())
        } finally {
            DbProgress.finish(KEY)
        }
    }

    private suspend fun preparePublishContextInner(): PublishContext {
        val memberBox = memberBox()
        val me = identity()
        // Хранители — только запасной путь, когда общего ключа участника ещё нет.
        val candidates = mutableListOf<Guardian>()
        var serverKeys = emptySet<String>()
        if (memberBox.isEmpty()) {
            // Каждый сервер кластера — отдельный хранитель со своим ключом.
            // Объявления серверов забираем одновременно: по очереди публикация ждала каждый узел.
            val serverNodes = coroutineScope {
                registry().activeServers().take(MAX_GUARDIANS)
                    .map { url -> async { runCatching { client.node(url) }.getOrNull() } }
                    .awaitAll()
            }.filterNotNull().distinctBy { it.sign.toHex() }
            serverNodes.take(MAX_GUARDIANS).forEach { crawler().rememberPeer(it); candidates += Guardian(it.sign, it.box, it.ygg, 0) }
            serverKeys = serverNodes.map { it.sign.toHex() }.toSet()
            val peerCandidates = dao.alivePeers(System.currentTimeMillis() - 2 * 3600_000L)
                .filter { it.signKey != me.signPub.toHex() && it.signKey !in serverKeys }
                .distinctBy { it.signKey }
                .take((MAX_GUARDIANS - candidates.size) * 3)
            val probeGate = Semaphore(3)
            val reachablePeers = coroutineScope {
                peerCandidates.map { peer ->
                    async {
                        probeGate.withPermit {
                            try {
                                val node = client.node(client.nodeUrl(peer.ygg, peer.port))
                                if (node.sign.toHex() != peer.signKey) {
                                    AppLog.w("market", "guardian identity mismatch for ${peer.signKey.take(12)}")
                                    null
                                } else {
                                    node
                                }
                            } catch (e: kotlinx.coroutines.CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                AppLog.w("market", "guardian ${peer.signKey.take(12)} unavailable: ${e.message}")
                                null
                            }
                        }
                    }
                }.awaitAll()
            }
            reachablePeers.filterNotNull().distinctBy { it.sign.toHex() }
                .take(MAX_GUARDIANS - candidates.size)
                .forEach { node ->
                    crawler().rememberPeer(node)
                    candidates += Guardian(node.sign, node.box, node.ygg, 0)
                }
            if (candidates.isEmpty()) error(str(R.string.s_2f9498f8))
        }

        return PublishContext(
            memberBox = memberBox,
            candidates = candidates,
            serverKeys = serverKeys,
            peerPorts = dao.peers().associateBy { it.signKey },
        )
    }

    private suspend fun publishInner(
        network: WifiNetwork,
        price: Int,
        finish: Boolean,
        context: PublishContext,
    ): PublishResult {
        val me = identity()
        val key = B64.dec(network.dataKey ?: error(str(R.string.s_35b75e64)))
        val recordId = uuidBytes(network.uuid)
        val memberBox = context.memberBox
        val candidates = context.candidates
        val serverKeys = context.serverKeys

        val n = candidates.size
        val k = if (n >= 3) n / 2 + 1 else n
        val placed = if (candidates.isEmpty()) emptyList() else {
            val shares = Shamir.split(key, n, k)
            val successful = coroutineScope {
                candidates.mapIndexed { i, g ->
                    async {
                        val index = i + 1
                        val blob = ShareBlob.build(me, recordId, index, k, shares.getValue(index), g.box)
                        runCatching { client.putShare(guardianBase(g, context.peerPorts), blob.raw) }
                            .map { g.copy(index = index) }.getOrNull()
                    }
                }.awaitAll().filterNotNull()
            }
            if (successful.size < k) error(str(R.string.s_face2a6c, successful.size, n, k))
            successful
        }

        require(network.bssid.isNotBlank()) { str(R.string.csv_nothing, 0) }
        val bssid = network.bssid.split(':').map { it.toInt(16).toByte() }.toByteArray()
        val flags = (if (network.hidden) 1 else 0) or (if (network.hasLocation) 2 else 0)
        val rec = RecordBlock.build(
            me, recordId, System.currentTimeMillis(), flags, network.security.ordinal, network.ssid, bssid,
            ((network.lat ?: 0.0) * 1e7).roundToInt(), ((network.lon ?: 0.0) * 1e7).roundToInt(),
            network.locationSource?.ordinal ?: 0, network.photoTakenAt ?: 0, price, k, placed, key,
            PrivatePayload(network.password, network.note, network.camera), memberBox,
        )
        blocks.put(rec.raw)
        notary.submit(TxType.PUBLISH, TxBody.publish(recordId, rec.cid, rec.version, price, notary.newNonce()))
        dao.upsertPublished(
            PublishedEntity(network.uuid, rec.cid.toHex(), rec.version, price, placed.joinToString(",") { it.sign.toHex() }, k,
                System.currentTimeMillis(), network.updatedAt)
        )
        if (finish) {
            replicate()
            runCatching { refreshLedger() }
        }
        return PublishResult(placed.size, k, placed.all { it.sign.toHex() in serverKeys }, rec.cid.toHex())
    }

    /** Разносит свои опубликованные блоки по серверу и нескольким живым узлам. */
    suspend fun replicate() {
        // Свои записи каталога и свои объекты (база знаний, личные записи, доступы).
        val mine = dao.allPublished().mapNotNull { p -> blocks.read(p.cid) } +
            dao.objectsBy(identity().signPub.toHex()).mapNotNull { blocks.read(it.cid) }
        replicateBlocks(mine)
    }

    /** Разносит только блоки, опубликованные в текущей пакетной операции. */
    suspend fun replicatePublished(cids: Collection<String>) {
        val mine = cids.distinct().map { cid ->
            blocks.read(cid) ?: error("published block $cid is missing from local storage")
        }
        replicateBlocks(mine)
    }

    private suspend fun replicateBlocks(mine: List<ByteArray>) {
        if (mine.isEmpty()) return
        val targets = buildList {
            addAll(registry().p2pServers())
            dao.alivePeers(System.currentTimeMillis() - 2 * 3600_000L).shuffled().take(6).forEach { add(client.nodeUrl(it.ygg, it.port)) }
        }
        // Блоки и узлы — одновременно, но с ограничением: раздача по очереди тянулась на минуты.
        val gate = Semaphore(6)
        coroutineScope {
            targets.map { base ->
                async {
                    for (batch in mine.chunked(64)) {
                        batch.map { raw ->
                            async { gate.withPermit { runCatching { client.putBlock(base, raw) } } }
                        }.awaitAll()
                    }
                }
            }.awaitAll()
        }
    }

    data class Acquired(val networkId: Long, val receiptSeq: Long)

    /** Получить пароль: verify=true — бесплатная проверка (билет), false — покупка. */
    /** nearby=true — бесплатный доступ к сети, которую телефон видит рядом (квитанция NEARBY). */
    suspend fun acquire(recordId: String, verify: Boolean, nearby: Boolean = false): Acquired = YggNode.use(context) {
        val rec = blocks.record(recordId) ?: error(str(R.string.s_6641b840))
        // Участник с общим ключом — открываем пароль офлайн из локальной записи (без заявки нотариусу и хранителей).
        memberSecrets().firstNotNullOfOrNull { rec.memberDataKey(it) }?.let { mk ->
            // Пароль — только для сети, которую телефон видит сейчас по Wi-Fi (владельцу записи — всегда).
            val mineOwn = rec.owner.toHex() == me
            val bssidHex = rec.bssid.joinToString(":") { "%02X".format(it) }
            val seen = rec.bssid.isNotEmpty() &&
                com.stayconnect.app.wifi.SignalRecorder.lastScan.value.any { it.bssid.equals(bssidHex, true) }
            if (!mineOwn && !seen) error(str(R.string.s_pw_only_nearby))
            val id = storeDecrypted(rec, mk)
            runCatching { refreshLedger() }
            return@use Acquired(id, 0)
        }
        notary.register()
        val me = identity()
        // Если квитанция уже есть (хранители не ответили в прошлый раз) — используем её повторно.
        val state = runCatching { refreshLedger() }.getOrNull() ?: ledger.value
        val existingSeq = when {
            // Доступ рядом: квитанция NEARBY действует 90 минут — не просим новую, если хранители не ответили.
            nearby -> state?.history?.lastOrNull { e ->
                e.type == TxType.NEARBY && e.actor.contentEquals(me.signPub) && System.currentTimeMillis() - e.ts < 80 * 60_000 &&
                    runCatching { TxBody.parseAccess(e.body).recordId.toHex() == recordId }.getOrDefault(false)
            }?.seq
            verify -> state?.market?.get(recordId)?.takeIf { it.ticketHolder == me.signPub.toHex() && System.currentTimeMillis() < it.ticketExp }?.ticketSeq
            else -> state?.purchases?.get(recordId to me.signPub.toHex())
        }
        val receipt = existingSeq?.let { seq -> dao.ledgerEntry(settings.notaryKey!!, seq)?.let { LedgerEntry.parse(it.raw, settings.notaryKey!!.hexToBytes()) } }
            ?: notary.submit(when { nearby -> TxType.NEARBY; verify -> TxType.TICKET; else -> TxType.PURCHASE }, TxBody.access(rec.id, me.boxPub, rec.owner, notary.newNonce()))
        val key = collectKey(rec, receipt)
        val id = storeDecrypted(rec, key)
        runCatching { refreshLedger() }
        Acquired(id, receipt.seq)
    }

    private suspend fun collectKey(rec: RecordBlock, receipt: LedgerEntry): ByteArray = coroutineScope {
        val me = identity()
        val peers = dao.peers().associateBy { it.signKey }
        val got = rec.guardians.map { g ->
            async {
                runCatching {
                    val wrapped = client.release(guardianBase(g, peers), releaseRequest(me, receipt.raw, g.index))
                    g.index to me.unwrapShare(wrapped, ShareBlob.info(rec.id, g.index))
                }.getOrNull()
            }
        }.awaitAll().filterNotNull().toMap()
        if (got.size < rec.threshold) {
            error(str(R.string.s_83d9d8fc, got.size, rec.guardians.size, rec.threshold))
        }
        Shamir.combine(got.entries.take(rec.threshold).associate { it.key to it.value }).also {
            // Проверяем ключ: блок должен расшифроваться.
            rec.decrypt(it)
        }
    }

    suspend fun confirm(recordId: String, ticketSeq: Long, ok: Boolean) {
        notary.submit(TxType.CONFIRM, TxBody.confirm(recordId.hexToBytes(), ticketSeq, ok, notary.newNonce()))
        runCatching { refreshLedger() }
    }

    suspend fun refund(purchaseSeq: Long) {
        notary.submit(TxType.REFUND, TxBody.refund(purchaseSeq, notary.newNonce()))
        runCatching { refreshLedger() }
    }

    companion object {
        private const val MAX_GUARDIANS = 5

        /** Ключ счётчика хода работы. */
        const val KEY = "publish"
    }
}
