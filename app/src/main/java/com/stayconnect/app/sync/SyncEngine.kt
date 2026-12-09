package com.stayconnect.app.sync

import com.stayconnect.app.R
import com.stayconnect.app.str

import android.util.Log
import com.stayconnect.app.AppLog
import com.stayconnect.app.Settings
import com.stayconnect.app.crypto.B64
import com.stayconnect.app.crypto.Identity
import com.stayconnect.app.data.AppDatabase
import com.stayconnect.app.data.Contact
import com.stayconnect.app.data.DbProgress
import com.stayconnect.app.data.LocationSource
import com.stayconnect.app.data.RecordSource
import com.stayconnect.app.data.WifiNetwork
import com.stayconnect.app.data.WifiSecurity
import com.stayconnect.app.net.GrantInfo
import com.stayconnect.app.net.json
import com.stayconnect.app.p2p.BlockStore
import com.stayconnect.app.p2p.BinReader
import com.stayconnect.app.p2p.DistService
import com.stayconnect.app.p2p.GrantOutEntity
import com.stayconnect.app.p2p.KeyInEntity
import com.stayconnect.app.p2p.NetObject
import com.stayconnect.app.p2p.P2pDao
import com.stayconnect.app.p2p.hexToBytes
import com.stayconnect.app.p2p.toHex
import com.stayconnect.app.p2p.uuidBytes
import com.stayconnect.app.p2p.uuidFromBytes
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.Serializable

/** Содержимое записи, которое шифруется. Владелец и id — снаружи, в подписи. */
@Serializable
data class RecordPayload(
    val v: Int = 1,
    val ssid: String,
    val password: String,
    val security: String,
    val hidden: Boolean,
    val note: String,
    val bssid: String,
    val lat: Double? = null,
    val lon: Double? = null,
    val locationSource: String? = null,
    val source: String,
    val photoTakenAt: Long? = null,
    val camera: String = "",
    val createdAt: Long,
    val updatedAt: Long,
    /** Запись удалена владельцем: у получателей она тоже пропадает. */
    val deleted: Boolean = false,
)

private fun WifiNetwork.toPayload() = RecordPayload(
    ssid = ssid, password = password, security = security.name, hidden = hidden, note = note, bssid = bssid,
    lat = lat, lon = lon, locationSource = locationSource?.name, source = source.name,
    photoTakenAt = photoTakenAt, camera = camera, createdAt = createdAt, updatedAt = updatedAt,
)

private inline fun <reified E : Enum<E>> enumOr(name: String?, default: E): E =
    enumValues<E>().firstOrNull { it.name == name } ?: default

/**
 * Личные записи и доступ к ним — без центрального сервера. Запись (SCV1) зашифрована своим ключом и подписана
 * владельцем; доступ (SCG1) — ключ записи, завёрнутый для получателя. Оба объекта расходятся по всем узлам,
 * но прочитать их может только тот, у кого есть ключ: каждый телефон видит лишь то, к чему ему дали доступ.
 */
class SyncEngine(
    private val db: AppDatabase,
    private val settings: Settings,
    private val p2p: P2pDao,
    private val blocks: () -> BlockStore,
    private val dist: () -> DistService,
    private val identity: () -> Identity,
) {
    private val dao = db.networks()
    private val mutex = Mutex()

    companion object {
        /** Ключ счётчика хода работы. */
        const val KEY = "sync"
    }

    suspend fun syncNow(): Result<Unit> = mutex.withLock {
        AppLog.i("sync", "синхронизация: начало")
        DbProgress.begin(KEY, str(R.string.dbstate_task_sync))
        try {
        runCatching {
            push()
            pull()
        }.onSuccess {
            settings.lastSyncAt = System.currentTimeMillis()
            settings.lastSyncError = null
            AppLog.i("sync", "синхронизация завершена")
        }.onFailure {
            Log.w("Sync", "sync failed", it)
            settings.lastSyncError = it.message ?: it.javaClass.simpleName
            AppLog.e("sync", "синхронизация не удалась: " + (it.message ?: it.javaClass.simpleName))
        }
        } finally {
            DbProgress.finish(KEY)
        }
    }

    private suspend fun publish(obj: NetObject) {
        blocks().putAny(obj.raw)
        runCatching { dist().pushToNodes(obj.raw) }
    }

    private suspend fun push() {
        val me = identity()
        val dirty = dao.dirtyOwned(me.id)
        if (dirty.isEmpty()) return
        // Записи разошлём одновременно: по очереди каждая ждала ответа каждого узла —
        // синхронизация десятка записей растягивалась на минуты.
        val gate = Semaphore(4)
        val total = dirty.size
        val sent = java.util.concurrent.atomic.AtomicInteger(0)
        DbProgress.step(KEY, 0, total, str(R.string.dbstate_task_sync_push))
        coroutineScope {
            dirty.map { n ->
                async {
                    gate.withPermit {
                        val key = B64.dec(n.dataKey ?: error("record without data key"))
                        val payload = if (n.deleted) n.toPayload().copy(deleted = true, password = "", note = "") else n.toPayload()
                        val obj = NetObject.record(me, uuidBytes(n.uuid), System.currentTimeMillis(), key,
                            json.encodeToString(RecordPayload.serializer(), payload).toByteArray())
                        publish(obj)
                        if (n.deleted) {
                            dao.hardDelete(n.id)
                            return@withPermit
                        }
                        // Доступ самому себе: запись восстановится на этом ключе, ключ записи нигде не лежит открыто.
                        val gid = NetObject.grantId(key, me.signPub).toHex()
                        if (p2p.allGrantsOut(n.uuid).none { it.gid == gid }) {
                            publish(NetObject.grant(me, uuidBytes(n.uuid), key, me.signPub, me.boxPub, true, System.currentTimeMillis()))
                            p2p.upsertGrantOut(GrantOutEntity(gid, n.uuid, me.id, "", System.currentTimeMillis(), active = false))
                        }
                        dao.markSynced(n.id, n.updatedAt, obj.version)
                    }
                    DbProgress.step(KEY, sent.incrementAndGet(), total, str(R.string.dbstate_task_sync_push))
                }
            }.awaitAll()
        }
    }

    private suspend fun pull() {
        val me = identity()
        DbProgress.step(KEY, 0, -1, str(R.string.dbstate_task_sync_pull))
        // 1. Новые доступы: пробуем открыть каждый своим ключом.
        for (o in p2p.unopened("SCG1")) {
            val obj = blocks().read(o.cid)?.let { runCatching { NetObject.parse(it) }.getOrNull() }
            val plain = obj?.let { runCatching { me.unwrapShare(it.sealed, "SCG1".toByteArray() + it.id) }.getOrNull() }
            if (obj != null && plain != null) {
                val r = BinReader(plain)
                val recordId = uuidFromBytes(r.fixed(16))
                val key = r.fixed(32)
                val active = r.u8() == 1
                val old = p2p.keyIn(recordId)
                if (old == null || old.version < obj.version) {
                    p2p.upsertKeyIn(KeyInEntity(recordId, B64.enc(obj.signer), B64.enc(key), active, obj.version))
                }
            }
            p2p.markOpened(o.id)
        }
        // 2. Записи, к которым есть доступ.
        for (k in p2p.keysIn()) {
            val local = dao.getByUuid(k.recordId)
            if (!k.active) {
                if (local != null && local.owner != me.id) dao.hardDelete(local.id)
                continue
            }
            val o = p2p.objectById(uuidBytes(k.recordId).toHex()) ?: continue
            if (o.magic != "SCV1" || B64.enc(o.signer.hexToBytes()) != k.owner) continue
            if (local != null && (local.remoteSeq >= o.version || (local.owner == me.id && local.dirty))) continue
            val obj = blocks().read(o.cid)?.let { runCatching { NetObject.parse(it) }.getOrNull() } ?: continue
            val key = B64.dec(k.dataKey)
            val p = runCatching {
                val plain = com.stayconnect.app.crypto.Envelope.decrypt(key, obj.sealed.copyOfRange(0, 12),
                    obj.sealed.copyOfRange(12, obj.sealed.size), NetObject.recordAad(obj.id, obj.signer))
                json.decodeFromString(RecordPayload.serializer(), String(plain))
            }.onFailure { Log.w("Sync", "cannot decrypt ${k.recordId}", it) }.getOrNull() ?: continue
            if (p.deleted) {
                if (local != null) dao.hardDelete(local.id)
                continue
            }
            dao.upsert(
                WifiNetwork(
                    id = local?.id ?: 0, uuid = k.recordId, owner = k.owner, ssid = p.ssid, password = p.password,
                    security = enumOr(p.security, WifiSecurity.WPA), hidden = p.hidden, note = p.note, bssid = p.bssid,
                    lat = p.lat, lon = p.lon,
                    locationSource = p.locationSource?.let { enumOr<LocationSource>(it, LocationSource.MANUAL) },
                    source = enumOr(p.source, RecordSource.MANUAL), photoTakenAt = p.photoTakenAt, camera = p.camera,
                    photoUri = local?.photoUri, createdAt = p.createdAt, updatedAt = p.updatedAt, dataKey = k.dataKey,
                    dirty = false, remoteSeq = o.version, wigleUploadedAt = local?.wigleUploadedAt,
                )
            )
        }
    }

    suspend fun grants(network: WifiNetwork): List<GrantInfo> =
        p2p.grantsOut(network.uuid).filter { it.recipient != identity().id }.map { GrantInfo(it.recipient, it.name, it.grantedAt) }

    /** Выдаёт контакту доступ: ключ записи заворачивается его открытым ключом. */
    suspend fun grant(network: WifiNetwork, contact: Contact) {
        syncNow().getOrThrow()
        val n = dao.get(network.id) ?: error(str(R.string.s_6654c98f))
        val key = B64.dec(n.dataKey ?: error("record without data key"))
        val sign = B64.dec(contact.signKey)
        publish(NetObject.grant(identity(), uuidBytes(n.uuid), key, sign, B64.dec(contact.boxKey), true, System.currentTimeMillis()))
        p2p.upsertGrantOut(GrantOutEntity(NetObject.grantId(key, sign).toHex(), n.uuid, contact.signKey, contact.name, System.currentTimeMillis(), true))
    }

    /** Отзыв: новая версия доступа «закрыт» — у получателя запись удалится при синхронизации. */
    suspend fun revoke(network: WifiNetwork, recipient: String) {
        val key = B64.dec(network.dataKey ?: error("record without data key"))
        val sign = B64.dec(recipient)
        val g = p2p.allGrantsOut(network.uuid).firstOrNull { it.recipient == recipient } ?: error(str(R.string.s_006a383c))
        val box = db.contacts().all().firstOrNull { it.signKey == recipient }?.boxKey?.let(B64::dec)
            ?: error(str(R.string.s_56a28e37))
        publish(NetObject.grant(identity(), uuidBytes(network.uuid), key, sign, box, false, System.currentTimeMillis()))
        p2p.upsertGrantOut(g.copy(active = false))
    }
}
