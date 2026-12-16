package com.stayconnect.app.p2p

import com.stayconnect.app.R
import com.stayconnect.app.str

import android.content.Context
import com.stayconnect.app.data.BlobCodec
import java.io.File

/**
 * Объекты сети в бинарном виде: files/blocks/<cid>, имя файла — хеш содержимого. Узел хранит и раздаёт всё:
 * каталог (SCR1), базу знаний (SCK2), личные записи (SCV1) и доступы (SCG1) — последнюю версию каждого id.
 * [allow] — автор объекта участник сети (по журналу); пока журнал неизвестен, чужие объекты не принимаются.
 */
class BlockStore(context: Context, private val dao: P2pDao, private val allow: (ByteArray) -> Boolean = { true }) {
    private val dir = File(context.filesDir, "blocks").apply { mkdirs() }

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
        tmp.renameTo(File(dir, "$cid.gz"))
    }

    /** Проверяет подпись и сохраняет, если версия новее известной. Возвращает разобранный блок или null. */
    suspend fun put(raw: ByteArray): RecordBlock? {
        val rec = RecordBlock.parse(raw)
        if (!allow(rec.owner)) throw IllegalStateException(str(R.string.s_be734bb3))
        val id = rec.id.toHex()
        val old = dao.catalog(id)
        if (old != null && old.owner != rec.owner.toHex()) return null
        if (rec.version > System.currentTimeMillis() + 10 * 60 * 1000) return null
        if (old != null && old.version >= rec.version) return null
        val cid = rec.cid.toHex()
        writeBlock(cid, raw)
        dao.upsertCatalog(
            CatalogEntity(
                id = id, cid = cid, version = rec.version, owner = rec.owner.toHex(), ssid = rec.ssid,
                bssid = rec.bssid.joinToString(":") { "%02X".format(it) }, security = rec.security,
                lat = if (rec.hasLocation) rec.latDeg else null, lon = if (rec.hasLocation) rec.lonDeg else null,
                price = rec.price, takenAt = rec.takenAt, storedAt = System.currentTimeMillis(),
            )
        )
        if (old != null && old.cid != cid) deleteBlock(old.cid)
        val magic = if (raw.size >= 4) String(raw, 0, 4) else "SCR1"
        dao.upsertObject(ObjectEntity(id, magic, cid, rec.version, rec.owner.toHex(), System.currentTimeMillis(), opened = true))
        return rec
    }

    /** Любой объект сети. Возвращает true, если он новый (или новее известного). */
    suspend fun putAny(raw: ByteArray): Boolean {
        if (raw.size >= 4 && (String(raw, 0, 4) == "SCR1" || String(raw, 0, 4) == "SCR2")) return put(raw) != null
        val obj = NetObject.parse(raw)
        // Замеры сигнала (SCM1) подписаны одноразовым ключом: автор не виден, проверять некого.
        if (obj.magic != "SCM1" && !allow(obj.signer)) throw IllegalStateException(str(R.string.s_be734bb3))
        val id = obj.id.toHex()
        val old = dao.objectById(id)
        if (old != null && old.version >= obj.version) return false
        val cid = obj.cid.toHex()
        writeBlock(cid, raw)
        dao.upsertObject(ObjectEntity(id, obj.magic, cid, obj.version, obj.signer.toHex(), System.currentTimeMillis()))
        if (old != null && old.cid != cid) deleteBlock(old.cid)
        return true
    }

    suspend fun record(id: String): RecordBlock? = dao.catalog(id)?.let { c -> read(c.cid)?.let(RecordBlock::parse) }
}
