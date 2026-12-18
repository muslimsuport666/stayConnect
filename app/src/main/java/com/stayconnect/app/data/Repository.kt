package com.stayconnect.app.data

import com.stayconnect.app.R
import com.stayconnect.app.str

import com.stayconnect.app.AppLog
import com.stayconnect.app.Settings
import com.stayconnect.app.crypto.B64
import com.stayconnect.app.crypto.Envelope
import com.stayconnect.app.crypto.Identity
import com.stayconnect.app.photo.AnalyzedNetwork
import com.stayconnect.app.photo.PhotoMeta
import androidx.room.withTransaction
import kotlinx.coroutines.flow.Flow

class Repository(
    private val db: AppDatabase,
    private val settings: Settings,
    private val identity: () -> Identity,
) {
    private val dao = db.networks()
    val me: String get() = identity().id

    fun observeLimit(limit: Int): Flow<List<WifiNetwork>> = dao.observeLimit(limit)
    fun observeSearch(q: String, limit: Int): Flow<List<WifiNetwork>> = dao.observeSearch("%$q%", limit)
    fun observeSearchCount(q: String): Flow<Int> = dao.observeSearchCount("%$q%")
    fun observeCount(): Flow<Int> = dao.observeCount()
    fun observeOwned(owner: String): Flow<List<WifiNetwork>> = dao.observeOwned(owner)
    fun observeByUuid(uuid: String): Flow<WifiNetwork?> = dao.observeByUuid(uuid)
    fun observeRefs(): Flow<List<NetworkRef>> = dao.observeRefs()
    fun observe(id: Long): Flow<WifiNetwork?> = dao.observe(id)
    suspend fun get(id: Long): WifiNetwork? = dao.get(id)

    /** Сохраняет свою запись: она будет подписана и отправлена на сервер при синхронизации. */
    suspend fun saveOwned(network: WifiNetwork): Long {
        require(network.owner.isEmpty() || network.owner == me) { str(R.string.s_bca21f80) }
        // Уникальность по BSSID+SSID: одна сеть (MAC+имя) — одна запись. Повторное добавление обновляет пароль.
        if (network.id == 0L && network.bssid.isNotBlank()) {
            val existing = dao.getByUuid(netUuid(network.bssid, network.ssid))
                ?: dao.findByBssidSsid(me, network.bssid, network.ssid)
            if (existing != null) {
                dao.upsert(existing.copy(
                    password = network.password,
                    security = network.security,
                    note = network.note.ifBlank { existing.note },
                    lat = network.lat ?: existing.lat,
                    lon = network.lon ?: existing.lon,
                    updatedAt = System.currentTimeMillis(),
                    dirty = true,
                ))
                AppLog.i("db", "обновлена сеть " + network.ssid + " (та же MAC и имя, новый пароль)")
                return existing.id
            }
        }
        val toSave = network.copy(
            // Новой сети с MAC присваиваем детерминированный uuid — та же сеть на разных устройствах = одна запись.
            uuid = if (network.id == 0L && network.bssid.isNotBlank()) netUuid(network.bssid, network.ssid) else network.uuid,
            owner = me,
            dataKey = network.dataKey ?: B64.enc(Envelope.newDataKey()),
            updatedAt = System.currentTimeMillis(),
            dirty = true,
        )
        val rowId = dao.upsert(toSave)
        AppLog.i("db", "сохранена сеть " + toSave.ssid + (if (toSave.bssid.isNotBlank()) " (" + toSave.bssid + ")" else ""))
        return if (network.id == 0L) rowId else network.id
    }

    /** Детерминированный id записи привязан к владельцу, MAC и имени. */
    private fun netUuid(bssid: String, ssid: String): String = networkUuid(me, bssid, ssid)

    suspend fun delete(network: WifiNetwork) {
        if (network.owner != me) return
        AppLog.i("db", "удалена сеть " + network.ssid)
        if (network.remoteSeq > 0) {
            dao.upsert(network.copy(deleted = true, dirty = true, updatedAt = System.currentTimeMillis()))
        } else {
            dao.hardDelete(network.id)
        }
    }

    /** Сохраняет сети, найденные на фото. Повторы (та же сеть и пароль) не дублируются. */
    suspend fun importFromPhoto(found: List<AnalyzedNetwork>, meta: PhotoMeta, photoUri: String?, source: RecordSource): List<Long> {
        val ids = mutableListOf<Long>()
        for (n in found) {
            val existing = dao.findSame(me, n.ssid, n.password)
            if (existing != null) {
                if (!existing.hasLocation && meta.lat != null) {
                    saveOwned(existing.copy(lat = meta.lat, lon = meta.lon, locationSource = LocationSource.EXIF))
                }
                ids += existing.id
                continue
            }
            ids += saveOwned(
                WifiNetwork(
                    ssid = n.ssid,
                    password = n.password,
                    security = n.security,
                    hidden = n.hidden,
                    bssid = n.bssid,
                    lat = meta.lat,
                    lon = meta.lon,
                    locationSource = if (meta.lat != null) LocationSource.EXIF else null,
                    source = source,
                    photoTakenAt = meta.takenAt,
                    camera = meta.camera,
                    photoUri = photoUri,
                    note = n.note,
                )
            )
        }
        return ids
    }

    /** Импорт CSV как локальных записей; публикация остаётся отдельным подтверждаемым шагом. */
    suspend fun importNetworks(rows: List<CsvNetwork>): CsvImportStats {
        var added = 0
        var updated = 0
        var unchanged = 0
        db.withTransaction {
            for (batch in rows.chunked(500)) {
                for (row in batch) {
                    val uuid = netUuid(row.bssid, row.ssid)
                    val existing = dao.getByUuid(uuid)?.takeIf { it.owner == me }
                        ?: if (row.bssid.isNotBlank()) {
                            dao.findByBssidSsid(me, row.bssid, row.ssid)
                        } else {
                            dao.findSame(me, row.ssid, row.password)
                        }
                    val security = if (row.password.isBlank()) WifiSecurity.OPEN else WifiSecurity.WPA
                    if (existing != null) {
                        if (existing.password == row.password && existing.security == security) {
                            unchanged++
                        } else {
                            dao.upsert(existing.copy(
                                password = row.password,
                                security = security,
                                updatedAt = System.currentTimeMillis(),
                                dirty = false,
                            ))
                            updated++
                        }
                    } else {
                        dao.upsert(WifiNetwork(
                            uuid = uuid,
                            ssid = row.ssid,
                            password = row.password,
                            security = security,
                            bssid = row.bssid,
                            source = RecordSource.CSV,
                            owner = me,
                            dataKey = B64.enc(Envelope.newDataKey()),
                            updatedAt = System.currentTimeMillis(),
                            dirty = false,
                        ))
                        added++
                    }
                }
            }
        }
        AppLog.i("db", "импорт CSV: добавлено $added, обновлено $updated, без изменений $unchanged")
        return CsvImportStats(added = added, updated = updated, unchanged = unchanged)
    }

    suspend fun setLocation(network: WifiNetwork, lat: Double, lon: Double, source: LocationSource) {
        saveOwned(network.copy(lat = lat, lon = lon, locationSource = source))
    }

    /** Переход на сеть без центрального сервера: свои записи заново публикуются объектами сети. */
    suspend fun migrateToNetworkRecords() {
        if (settings.networkRecords) return
        dao.resetOwnedForNewServer(me)
        settings.networkRecords = true
    }

    fun observeContacts() = db.contacts().observeAll()
    suspend fun contacts() = db.contacts().all()
    suspend fun addContact(contact: Contact) = db.contacts().upsert(contact)
    suspend fun deleteContact(contact: Contact) = db.contacts().delete(contact)
}

internal fun networkUuid(owner: String, bssid: String, ssid: String): String =
    com.stayconnect.app.p2p.uuidFromBytes(
        com.stayconnect.app.crypto.sha256("SCNET2|$owner|${bssid.uppercase()}|$ssid".toByteArray()).copyOf(16),
    )
