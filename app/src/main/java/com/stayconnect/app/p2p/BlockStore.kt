package com.stayconnect.app.p2p

import android.content.Context
import com.stayconnect.app.data.BlobCodec
import com.stayconnect.app.crypto.sha256
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

/**
 * Объекты сети в бинарном виде: files/blocks/<cid>, имя файла — хеш содержимого. Узел хранит и раздаёт всё:
 * каталог (SCR1), базу знаний (SCK2), личные записи (SCV1) и доступы (SCG1) — последнюю версию каждого id.
 * Членство влияет на статус доверия, но не на приём объекта с корректной подписью.
 */
class BlockStore(
    context: Context,
    private val dao: P2pDao,
    private val membership: (ByteArray) -> Boolean? = { true },
    private val localSigner: () -> String? = { null },
    private val hasSavedDataKey: suspend (String) -> Boolean = { false },
) {
    private val dir = File(context.filesDir, "blocks").apply { mkdirs() }
    private val writesSinceQuotaCheck = AtomicInteger()

    /**
     * Блок лежит на диске сжатым (files/blocks/<cid>.gz): адрес блока — хеш несжатого содержимого,
     * поэтому имя остаётся прежним. Старые блоки без сжатия читаются как есть.
     */
    fun read(cid: String): ByteArray? {
        val gz = File(dir, "$cid.gz")
        if (gz.isFile) return runCatching { BlobCodec.decompressBytes(gz.readBytes()) }.getOrNull()
        val plain = File(dir, cid)
        return if (plain.isFile) plain.readBytes() else null
    }

    fun has(cid: String): Boolean = File(dir, "$cid.gz").isFile || File(dir, cid).isFile

    /** Удалить блок: и сжатую копию, и старую без сжатия. */
    private fun deleteBlock(cid: String) {
        File(dir, "$cid.gz").delete()
        File(dir, cid).delete()
    }

    /** Записать блок на диск сжатым. */
    private fun writeBlock(cid: String, raw: ByteArray) {
        val tmp = File(dir, "$cid.gz.tmp")
        tmp.writeBytes(BlobCodec.compressBytes(raw))
        if (!tmp.renameTo(File(dir, "$cid.gz"))) {
            tmp.delete()
            throw IOException("could not write block $cid")
        }
    }

    /** Проверяет подпись и сохраняет новый блок; членство задаёт только его статус доверия. */
    suspend fun put(raw: ByteArray): RecordBlock? {
        val rec = RecordBlock.parse(raw)
        val id = rec.id.toHex()
        val old = dao.objectById(id)
        if (old != null && old.version >= rec.version) return null
        if (old != null && old.signer != rec.owner.toHex()) return null
        if (rec.version > System.currentTimeMillis() + 10 * 60 * 1000) return null
        val cid = rec.cid.toHex()
        writeBlock(cid, raw)
        val trusted = membership(rec.owner) == true
        val storedAt = System.currentTimeMillis()
        dao.upsertObject(
            ObjectEntity(id, String(raw, 0, 4), cid, rec.version, rec.owner.toHex(), storedAt, opened = trusted, trusted = trusted)
        )
        if (trusted) dao.upsertCatalog(rec.toCatalog(id, cid, storedAt)) else dao.deleteCatalog(id)
        if (old != null && old.cid != cid) deleteBlock(old.cid)
        checkStorageQuotaAfterWrite(cid)
        return rec
    }

    /** Любой объект сети. Возвращает true, если он новый (или новее известного). */
    suspend fun putAny(raw: ByteArray): Boolean {
        if (raw.size >= 4 && (String(raw, 0, 4) == "SCR1" || String(raw, 0, 4) == "SCR2")) return put(raw) != null
        val obj = NetObject.parse(raw)
        // Замеры сигнала (SCM1) подписаны одноразовым ключом: автор не виден, проверять некого.
        val id = obj.id.toHex()
        val old = dao.objectById(id)
        if (old != null && old.version >= obj.version) return false
        val cid = obj.cid.toHex()
        writeBlock(cid, raw)
        val trusted = obj.magic == "SCM1" || membership(obj.signer) == true
        dao.upsertObject(
            ObjectEntity(id, obj.magic, cid, obj.version, obj.signer.toHex(), System.currentTimeMillis(), trusted = trusted)
        )
        if (old != null && old.cid != cid) deleteBlock(old.cid)
        checkStorageQuotaAfterWrite(cid)
        return true
    }

    /** Принимает только блок, совпадающий с объявлением индекса, и отделяет ошибки данных от сети. */
    suspend fun putIndexed(id: ByteArray, cid: ByteArray, version: Long, raw: ByteArray): Boolean {
        if (!sha256(raw).contentEquals(cid)) throw BinException("block CID does not match index")
        val actualId: ByteArray
        val actualVersion: Long
        if (raw.size >= 4 && (String(raw, 0, 4) == "SCR1" || String(raw, 0, 4) == "SCR2")) {
            val record = RecordBlock.parse(raw)
            actualId = record.id
            actualVersion = record.version
        } else {
            val obj = NetObject.parse(raw)
            actualId = obj.id
            actualVersion = obj.version
        }
        if (!actualId.contentEquals(id) || actualVersion != version) {
            throw BinException("block does not match index entry")
        }
        return putAny(raw)
    }

    /** Пересчитывает статусы после появления или обновления журнала. */
    suspend fun reconcileMembership(isMember: (ByteArray) -> Boolean?) {
        for (stored in dao.allObjects()) {
            val raw = read(stored.cid) ?: throw IOException("stored block ${stored.cid} is missing or corrupt")
            val signer: ByteArray
            val trusted: Boolean
            val record: RecordBlock?
            if (stored.magic == "SCR1" || stored.magic == "SCR2") {
                record = RecordBlock.parse(raw)
                signer = record.owner
                trusted = isMember(signer) == true
            } else {
                val obj = NetObject.parse(raw)
                signer = obj.signer
                trusted = obj.magic == "SCM1" || isMember(signer) == true
                record = null
            }
            if (stored.trusted == trusted) continue
            dao.upsertObject(stored.copy(trusted = trusted, opened = false))
            if (record != null) {
                if (trusted) dao.upsertCatalog(record.toCatalog(stored.id, stored.cid, stored.storedAt))
                else dao.deleteCatalog(stored.id)
            }
        }
    }

    suspend fun enforceStorageQuota(maxBytes: Long = MAX_BLOCK_STORAGE_BYTES, protectedCid: String? = null): Long {
        require(maxBytes >= 0)
        var storedBytes = blockStorageBytes()
        if (storedBytes <= maxBytes) return storedBytes
        val ownSigner = localSigner()
        for (candidate in dao.evictableRecordBlocks()) {
            if (candidate.cid == protectedCid) continue
            val stored = dao.objectById(candidate.id) ?: continue
            if (stored.signer == ownSigner) continue
            if (hasSavedDataKey(candidate.id)) continue
            val before = blockFileBytes(candidate.cid)
            if (before == 0L) continue
            deleteBlock(candidate.cid)
            val after = blockFileBytes(candidate.cid)
            if (after > 0) throw IOException("could not evict block ${candidate.cid}")
            dao.deleteCatalog(candidate.id)
            dao.deleteObject(candidate.id)
            storedBytes -= before
            if (storedBytes <= maxBytes) break
        }
        return storedBytes
    }

    private suspend fun checkStorageQuotaAfterWrite(cid: String) {
        if (writesSinceQuotaCheck.incrementAndGet() % QUOTA_CHECK_INTERVAL == 0) {
            enforceStorageQuota(protectedCid = cid)
        }
    }

    suspend fun record(id: String): RecordBlock? = dao.catalog(id)?.let { c -> read(c.cid)?.let(RecordBlock::parse) }

    private fun blockStorageBytes(): Long {
        val files = dir.listFiles() ?: throw IOException("could not list block directory")
        return files.filter { BLOCK_FILE.matches(it.name) }.sumOf(File::length)
    }

    private fun blockFileBytes(cid: String): Long =
        listOf(File(dir, "$cid.gz"), File(dir, cid)).sumOf { if (it.isFile) it.length() else 0L }

    private fun RecordBlock.toCatalog(id: String, cid: String, storedAt: Long) = CatalogEntity(
        id = id, cid = cid, version = version, owner = owner.toHex(), ssid = ssid,
        bssid = bssid.joinToString(":") { "%02X".format(it) }, security = security,
        lat = if (hasLocation) latDeg else null, lon = if (hasLocation) lonDeg else null,
        price = price, takenAt = takenAt, storedAt = storedAt,
    )

    companion object {
        private const val MAX_BLOCK_STORAGE_BYTES = 5_000_000_000L
        private const val QUOTA_CHECK_INTERVAL = 128
        private val BLOCK_FILE = Regex("[0-9a-f]{64}(?:\\.gz)?")
    }
}
