package com.stayconnect.app.data

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

/** Только id, имя, MAC и владелец — для сопоставления с точками рядом: без паролей и заметок. */
data class NetworkRef(val id: Long, val ssid: String, val bssid: String, val owner: String)

@Dao
interface WifiNetworkDao {

    /** Список сетей порциями по запросу пользователя. */
    @Query("SELECT * FROM networks WHERE deleted = 0 ORDER BY ssid COLLATE NOCASE, id LIMIT :limit")
    fun observeLimit(limit: Int): Flow<List<WifiNetwork>>

    /** Поиск делает сама база, а не загруженный список. */
    @Query(
        "SELECT * FROM networks WHERE deleted = 0 AND (ssid LIKE :q OR note LIKE :q OR bssid LIKE :q) " +
            "ORDER BY ssid COLLATE NOCASE, id LIMIT :limit"
    )
    fun observeSearch(q: String, limit: Int): Flow<List<WifiNetwork>>

    @Query("SELECT COUNT(*) FROM networks WHERE deleted = 0 AND (ssid LIKE :q OR note LIKE :q OR bssid LIKE :q)")
    fun observeSearchCount(q: String): Flow<Int>

    /** Сколько живых сетей — чтобы знать, пора ли догружать страницы. */
    @Query("SELECT COUNT(*) FROM networks WHERE deleted = 0")
    fun observeCount(): Flow<Int>

    /** Только id, имя, MAC и владелец всех сетей — для сопоставления с точками рядом. */
    @Query("SELECT id, ssid, bssid, owner FROM networks WHERE deleted = 0")
    fun observeRefs(): Flow<List<NetworkRef>>

    /** Свои сети — для массовой публикации. */
    @Query("SELECT * FROM networks WHERE deleted = 0 AND owner = :owner ORDER BY ssid COLLATE NOCASE")
    fun observeOwned(owner: String): Flow<List<WifiNetwork>>

    /** Сеть по идентификатору записи — следить за её появлением. */
    @Query("SELECT * FROM networks WHERE uuid = :uuid")
    fun observeByUuid(uuid: String): Flow<WifiNetwork?>

    @Query("SELECT COUNT(*) FROM networks")
    suspend fun countAll(): Int

    @Query("SELECT COUNT(*) FROM networks WHERE deleted = 0 AND owner = :owner")
    suspend fun countOwned(owner: String): Int

    @Query("SELECT COUNT(*) FROM networks WHERE deleted = 1")
    suspend fun countDeleted(): Int

    @Query("SELECT * FROM networks WHERE id = :id AND deleted = 0")
    fun observe(id: Long): Flow<WifiNetwork?>

    @Query("SELECT * FROM networks WHERE id = :id")
    suspend fun get(id: Long): WifiNetwork?

    @Query("SELECT * FROM networks WHERE uuid = :uuid")
    suspend fun getByUuid(uuid: String): WifiNetwork?

    @Query("SELECT EXISTS(SELECT 1 FROM networks WHERE uuid = :uuid AND deleted = 0 AND dataKey IS NOT NULL AND dataKey != '')")
    suspend fun hasSavedDataKey(uuid: String): Boolean

    /** Своя сеть с тем же MAC и именем — для уникальности по BSSID+SSID. */
    @Query("SELECT * FROM networks WHERE deleted = 0 AND owner = :owner AND bssid = :bssid AND ssid = :ssid LIMIT 1")
    suspend fun findByBssidSsid(owner: String, bssid: String, ssid: String): WifiNetwork?

    @Query("SELECT * FROM networks WHERE deleted = 0")
    suspend fun allActive(): List<WifiNetwork>

    /** Только MAC своих сетей — проверка «известна ли точка», без тяжёлых строк. */
    @Query("SELECT bssid FROM networks WHERE deleted = 0")
    suspend fun activeBssids(): List<String>

    @Upsert
    suspend fun upsert(network: WifiNetwork): Long

    @Query("DELETE FROM networks WHERE id = :id")
    suspend fun hardDelete(id: Long)

    @Query("SELECT * FROM networks WHERE owner = :owner AND dirty = 1")
    suspend fun dirtyOwned(owner: String): List<WifiNetwork>

    @Query("UPDATE networks SET dirty = 0, remoteSeq = :seq WHERE id = :id AND updatedAt = :updatedAt")
    suspend fun markSynced(id: Long, updatedAt: Long, seq: Long)

    @Query("SELECT * FROM networks WHERE remoteSeq > 0 AND dirty = 0")
    suspend fun synced(): List<WifiNetwork>

    @Query("SELECT * FROM networks WHERE deleted = 0 AND owner = :owner AND ssid = :ssid AND password = :password LIMIT 1")
    suspend fun findSame(owner: String, ssid: String, password: String): WifiNetwork?

    @Query("SELECT * FROM networks WHERE deleted = 0 AND owner = :owner AND lat IS NULL")
    suspend fun ownedWithoutLocation(owner: String): List<WifiNetwork>

    @Query(
        "SELECT * FROM networks WHERE deleted = 0 AND owner = :owner AND bssid != '' AND lat IS NOT NULL " +
            "AND locationSource != 'WIGLE' AND wigleUploadedAt IS NULL"
    )
    suspend fun wigleUploadCandidates(owner: String): List<WifiNetwork>

    @Query("UPDATE networks SET wigleUploadedAt = :at WHERE id IN (:ids)")
    suspend fun markWigleUploaded(ids: List<Long>, at: Long)

    /** Смена сервера: свои записи отправятся заново, чужие исчезнут до следующей синхронизации. */
    @Query("UPDATE networks SET remoteSeq = 0, dirty = 1 WHERE owner = :owner")
    suspend fun resetOwnedForNewServer(owner: String)

    @Query("DELETE FROM networks WHERE owner != :owner OR deleted = 1")
    suspend fun dropForeignAndDeleted(owner: String)
}

@Dao
interface ContactDao {
    @Query("SELECT COUNT(*) FROM contacts")
    suspend fun count(): Int

    @Query("SELECT * FROM contacts ORDER BY name COLLATE NOCASE")
    fun observeAll(): Flow<List<Contact>>

    @Query("SELECT * FROM contacts")
    suspend fun all(): List<Contact>

    @Upsert
    suspend fun upsert(contact: Contact)

    @Delete
    suspend fun delete(contact: Contact)
}

@Dao
interface PhotoJobDao {
    @Query("SELECT COUNT(*) FROM photo_jobs")
    suspend fun count(): Int

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertNew(jobs: List<PhotoJob>): List<Long>

    @Query("SELECT status, COUNT(*) AS count, SUM(found) AS found FROM photo_jobs GROUP BY status")
    fun observeCounts(): Flow<List<StatusCount>>

    @Query("SELECT * FROM photo_jobs WHERE status = 'PENDING' ORDER BY takenAt DESC LIMIT :limit")
    suspend fun nextPending(limit: Int): List<PhotoJob>

    @Query("SELECT COUNT(*) FROM photo_jobs WHERE status = 'PENDING'")
    suspend fun pendingCount(): Int

    @Upsert
    suspend fun update(job: PhotoJob)

    @Query("UPDATE photo_jobs SET status = 'PENDING' WHERE status = 'PROCESSING'")
    suspend fun resetProcessing()

    @Query("UPDATE photo_jobs SET status = 'PENDING', error = NULL WHERE status = 'FAILED'")
    suspend fun retryFailed()

    @Query("SELECT * FROM photo_jobs WHERE status = 'FAILED' ORDER BY updatedAt DESC LIMIT 50")
    fun observeFailed(): Flow<List<PhotoJob>>

    @Query("DELETE FROM photo_jobs")
    suspend fun clear()
}
