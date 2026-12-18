package com.stayconnect.app.p2p

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "peers")
data class PeerEntity(
    @PrimaryKey val signKey: String,
    val boxKey: String,
    val ygg: String,
    val port: Int,
    val persistent: Boolean,
    val ts: Long,
    val raw: ByteArray,
    val lastOk: Long = 0,
    val lastTry: Long = 0,
    val failures: Int = 0,
    val indexSince: Long = 0,
)

/** Публичная часть записи из сети; сам блок лежит в files/blocks/<cid>. */
@Entity(tableName = "catalog", indices = [androidx.room.Index("storedAt")])
data class CatalogEntity(
    @PrimaryKey val id: String,
    val cid: String,
    val version: Long,
    val owner: String,
    val ssid: String,
    val bssid: String,
    val security: Int,
    val lat: Double?,
    val lon: Double?,
    val price: Int,
    val takenAt: Long,
    val storedAt: Long,
)

/**
 * Любой подписанный объект сети: каталог (SCR1), база знаний (SCK2), личная запись (SCV1), доступ (SCG1).
 * Узел хранит и раздаёт все объекты целиком; opened — объект уже разобран (расшифрован, если есть ключ).
 */
@Entity(tableName = "objects", indices = [androidx.room.Index("magic"), androidx.room.Index("storedAt")])
data class ObjectEntity(
    @PrimaryKey val id: String,
    val magic: String,
    val cid: String,
    val version: Long,
    val signer: String,
    val storedAt: Long,
    val opened: Boolean = false,
    @androidx.room.ColumnInfo(defaultValue = "1")
    val trusted: Boolean = true,
)

@Entity(tableName = "rejected_blocks")
data class RejectedBlockEntity(
    @PrimaryKey val cid: String,
    val reason: String,
    val rejectedAt: Long,
)

@Entity(tableName = "pending_blocks", indices = [androidx.room.Index("lastAttemptAt")])
data class PendingBlockEntity(
    @PrimaryKey val cid: String,
    val id: String,
    val version: Long,
    val base: String,
    val lastAttemptAt: Long,
    val failures: Int,
)

/**
 * Расшифрованная запись базы знаний — есть только у тех, у кого есть ключ.
 * [json] — сжатый gzip JSON (в базе лежит BLOB): база знаний занимает в разы меньше места,
 * а распаковывается только когда запись реально читают.
 */
@Entity(tableName = "lib_entries", indices = [androidx.room.Index("received")])
data class LibEntryEntity(@PrimaryKey val id: String, val json: ByteArray, val received: Long, val signer: String)

/** Доступ к чужой (или своей) личной записи: ключ записи, полученный по SCG1. */
@Entity(tableName = "keys_in")
data class KeyInEntity(@PrimaryKey val recordId: String, val owner: String, val dataKey: String, val active: Boolean, val version: Long)

/** Кому я выдал доступ к своим записям (знаю только я). */
@Entity(tableName = "grants_out")
data class GrantOutEntity(@PrimaryKey val gid: String, val recordId: String, val recipient: String, val name: String, val grantedAt: Long, val active: Boolean)

/** Краткая строка каталога: идентификатор, MAC, владелец. */
data class CatalogBrief(val id: String, val bssid: String, val owner: String)

data class EvictableBlock(val id: String, val cid: String)

/** Номер и MAC замера — для чистки без чтения всех полей. */
data class SampleId(val id: Long, val bssid: String)

/**
 * Сводка замеров по точке доступа: одна строка на BSSID вместо тысяч строк замеров.
 * Центр — средний по замерам, уровень — средний взвешенный по числу замеров.
 */
data class SampleZone(val bssid: String, val lat: Double, val lon: Double, val rssi: Double, val count: Int)

/** Накопленные данные клетки замера: номер строки, средний уровень, число замеров. */
data class SampleCell(val id: Long, val rssi: Int, val count: Int)

/** Замер сигнала Wi-Fi: свой (ts > 0, shared — уже отдан в сеть) или из сети (ts = 0). */
@Entity(tableName = "samples", indices = [androidx.room.Index("bssid"), androidx.room.Index("ts")])
data class SampleEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val bssid: String,
    val lat: Double,
    val lon: Double,
    val rssi: Int,
    val count: Int = 1,
    val ts: Long,
    val shared: Boolean = false,
)

@Entity(tableName = "shares", primaryKeys = ["recordId", "owner", "idx"])
data class ShareEntity(val recordId: String, val owner: String, val idx: Int, val raw: ByteArray)

/** Журнал нотариуса; у каждой сети баллов (ключа нотариуса) — свой. */
@Entity(tableName = "ledger", primaryKeys = ["notary", "seq"])
data class LedgerRow(val notary: String, val seq: Long, val raw: ByteArray)

/** Известный сервер stayConnect. notaryKey — его сеть баллов (кластер). */
@Entity(tableName = "servers")
data class ServerEntity(
    @PrimaryKey val url: String,
    val notaryKey: String?,
    /** default — встроенный, manual — добавлен вручную, cluster — из списка кластера, found — найден при обходе. */
    val source: String,
    val enabled: Boolean = true,
    val lastOk: Long = 0,
    val lastTry: Long = 0,
    val rttMs: Int = 0,
    val failures: Int = 0,
    val keyChanged: Boolean = false,
) {
    val online: Boolean get() = lastOk > 0 && lastOk >= lastTry
}

/** Мои публикации: какая версия записи и у каких хранителей лежат доли. */
@Entity(tableName = "published")
data class PublishedEntity(
    @PrimaryKey val uuid: String,
    val cid: String,
    val version: Long,
    val price: Int,
    val guardians: String,
    val threshold: Int,
    val publishedAt: Long,
    val sourceUpdatedAt: Long,
)

@Dao
interface P2pDao {
    @Upsert suspend fun upsertPeer(p: PeerEntity)
    @Query("SELECT * FROM peers WHERE signKey = :key") suspend fun peer(key: String): PeerEntity?
    @Query("SELECT * FROM peers ORDER BY lastOk DESC") suspend fun peers(): List<PeerEntity>
    @Query("SELECT * FROM peers WHERE lastOk > :since ORDER BY persistent DESC, lastOk DESC") suspend fun alivePeers(since: Long): List<PeerEntity>
    @Query("SELECT COUNT(*) FROM peers WHERE lastOk > :since") fun observeAlive(since: Long): Flow<Int>
    @Query("DELETE FROM peers WHERE failures >= :maxFailures AND lastOk < :before") suspend fun prunePeers(maxFailures: Int, before: Long)

    @Upsert suspend fun upsertCatalog(c: CatalogEntity)
    @Query("SELECT * FROM catalog WHERE id = :id") suspend fun catalog(id: String): CatalogEntity?
    @Query("DELETE FROM catalog WHERE id = :id") suspend fun deleteCatalog(id: String)
    @Query("SELECT * FROM catalog WHERE id = :id") fun observeCatalog(id: String): Flow<CatalogEntity?>
    @Query("SELECT * FROM catalog ORDER BY ssid COLLATE NOCASE") fun observeCatalog(): Flow<List<CatalogEntity>>
    @Query("SELECT * FROM catalog WHERE storedAt > :since") suspend fun catalogSince(since: Long): List<CatalogEntity>
    @Query("SELECT COUNT(*) FROM catalog") suspend fun catalogCount(): Int
    @Query("SELECT COUNT(*) FROM catalog") fun observeCatalogCount(): Flow<Int>
    @Query("SELECT * FROM catalog") suspend fun catalogAll(): List<CatalogEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun putShare(s: ShareEntity)
    @Query("SELECT * FROM shares WHERE recordId = :recordId AND owner = :owner AND idx = :idx")
    suspend fun share(recordId: String, owner: String, idx: Int): ShareEntity?
    @Query("SELECT COUNT(*) FROM shares") suspend fun shareCount(): Int

    @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun putLedger(rows: List<LedgerRow>)
    @Query("SELECT * FROM ledger WHERE notary = :notary ORDER BY seq") suspend fun ledger(notary: String): List<LedgerRow>
    @Query("SELECT * FROM ledger WHERE notary = :notary AND seq = :seq") suspend fun ledgerEntry(notary: String, seq: Long): LedgerRow?
    @Query("SELECT MAX(seq) FROM ledger WHERE notary = :notary") suspend fun maxSeq(notary: String): Long?

    @Query("SELECT * FROM servers ORDER BY url") fun observeServers(): Flow<List<ServerEntity>>
    @Query("SELECT * FROM servers") suspend fun servers(): List<ServerEntity>
    @Query("SELECT * FROM servers WHERE url = :url") suspend fun server(url: String): ServerEntity?
    @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun insertServer(s: ServerEntity): Long
    @Upsert suspend fun upsertServer(s: ServerEntity)
    @Query("DELETE FROM servers WHERE url = :url") suspend fun deleteServer(url: String)

    @Upsert suspend fun upsertObject(o: ObjectEntity)
    @Query("SELECT * FROM objects WHERE id = :id") suspend fun objectById(id: String): ObjectEntity?
    @Query("SELECT * FROM objects") suspend fun allObjects(): List<ObjectEntity>
    @Query(
        "SELECT id, cid FROM objects WHERE magic IN ('SCR1', 'SCR2') " +
            "AND id NOT IN (SELECT uuid FROM published) AND id NOT IN (SELECT recordId FROM keys_in) " +
            "ORDER BY storedAt ASC"
    )
    suspend fun evictableRecordBlocks(): List<EvictableBlock>
    @Query("DELETE FROM objects WHERE id = :id") suspend fun deleteObject(id: String)
    @Query("SELECT * FROM objects WHERE storedAt > :since ORDER BY storedAt, id LIMIT :limit OFFSET :offset")
    suspend fun objectsSince(since: Long, limit: Int, offset: Int): List<ObjectEntity>
    @Query("SELECT * FROM objects WHERE magic = :magic AND opened = 0 AND trusted = 1") suspend fun unopened(magic: String): List<ObjectEntity>
    @Query("SELECT * FROM objects WHERE magic = :magic") suspend fun objectsOf(magic: String): List<ObjectEntity>
    @Query("SELECT * FROM objects WHERE signer = :signer AND magic != 'SCR1' AND trusted = 1") suspend fun objectsBy(signer: String): List<ObjectEntity>
    @Query("UPDATE objects SET opened = 1 WHERE id = :id") suspend fun markOpened(id: String)
    @Query("UPDATE objects SET opened = 0 WHERE magic = :magic") suspend fun reopen(magic: String)
    @Query("SELECT COUNT(*) FROM objects WHERE magic = :magic") suspend fun objectCount(magic: String): Int

    @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun rejectBlock(block: RejectedBlockEntity)
    @Query("SELECT cid FROM rejected_blocks") suspend fun rejectedBlockCids(): List<String>

    @Upsert suspend fun upsertPendingBlock(block: PendingBlockEntity)
    @Query("SELECT * FROM pending_blocks WHERE cid = :cid") suspend fun pendingBlock(cid: String): PendingBlockEntity?
    @Query("SELECT cid FROM pending_blocks") suspend fun pendingBlockCids(): List<String>
    @Query("SELECT * FROM pending_blocks ORDER BY lastAttemptAt LIMIT :limit") suspend fun pendingBlocks(limit: Int): List<PendingBlockEntity>
    @Query("DELETE FROM pending_blocks WHERE cid = :cid") suspend fun deletePendingBlock(cid: String)

    @Insert suspend fun insertSamples(s: List<SampleEntity>)
    @Query("UPDATE samples SET shared = 1 WHERE id IN (:ids)") suspend fun markShared(ids: List<Long>)
    @Query("SELECT * FROM samples") suspend fun allSamples(): List<SampleEntity>
    @Query("SELECT * FROM samples") fun observeSamples(): Flow<List<SampleEntity>>

    /** Замеры только за последнее время: карте нужны свежие, старые в зоны покрытия не идут. */
    @Query("SELECT * FROM samples WHERE ts >= :since") fun observeSamplesSince(since: Long): Flow<List<SampleEntity>>

    /** Только MAC точек каталога — проверка «известна ли сеть», без тяжёлых строк. */
    @Query("SELECT bssid FROM catalog") suspend fun catalogBssids(): List<String>

    /** Краткая выборка каталога: идентификатор, MAC и владелец. */
    @Query("SELECT id, bssid, owner FROM catalog") suspend fun catalogBrief(): List<CatalogBrief>

    /** Только пары «номер — MAC»: чистка замеров чужих точек. */
    /** Номера и MAC замеров — страницей: миллионы строк в память не грузим. */
    @Query("SELECT id, bssid FROM samples WHERE id > :afterId ORDER BY id LIMIT :limit")
    suspend fun sampleIdsPage(afterId: Long, limit: Int): List<SampleId>

    /** Свои неразосланные замеры — страницей. */
    @Query("SELECT * FROM samples WHERE ts > 0 AND shared = 0 AND id > :afterId ORDER BY id LIMIT :limit")
    suspend fun unsharedSamplesPage(afterId: Long, limit: Int): List<SampleEntity>

    /** Сколько своих замеров ждёт разноса по сети. */
    @Query("SELECT COUNT(*) FROM samples WHERE ts > 0 AND shared = 0")
    suspend fun unsharedSampleCount(): Int

    /** Сколько замеров старше указанного времени — их чистим. */
    @Query("SELECT COUNT(*) FROM samples WHERE ts < :before")
    suspend fun countSamplesBefore(before: Long): Int

    /**
     * Сводка замеров для карты: одна строка на точку доступа вместо миллиона строк замеров.
    */
    @Query(
        "SELECT bssid, CAST(SUM(lat * count) AS REAL) / SUM(count) AS lat, " +
            "CAST(SUM(lon * count) AS REAL) / SUM(count) AS lon, " +
            "CAST(SUM(rssi * count) AS REAL) / SUM(count) AS rssi, SUM(count) AS count " +
            "FROM samples WHERE ts >= :since GROUP BY bssid"
    )
    fun observeSampleZones(since: Long): Flow<List<SampleZone>>

    /** Клетка замера: та же точка в том же месте — счётчик и средний уровень накапливаем здесь. */
    @Query("SELECT id, rssi, count FROM samples WHERE bssid = :bssid AND lat = :lat AND lon = :lon AND shared = 0 LIMIT 1")
    suspend fun cellAt(bssid: String, lat: Double, lon: Double): SampleCell?
    /** Накопить замер в клетку: средний уровень, число замеров и время последнего. */
    @Query("UPDATE samples SET rssi = :rssi, count = :count, ts = :ts WHERE id = :id")
    suspend fun updateCell(id: Long, rssi: Int, count: Int, ts: Long)
    @Query("DELETE FROM samples WHERE ts > 0 AND ts < :before") suspend fun pruneSamples(before: Long)

    /** Замеры, пришедшие из сети: у них нет времени, иначе копятся вечно. */
    @Query("SELECT COUNT(*) FROM samples WHERE ts = 0") suspend fun countSharedSamples(): Int

    @Query("DELETE FROM samples WHERE ts = 0") suspend fun deleteSharedSamples()

    /** Оставить только последние [keep] замеров из сети — остальные иначе копятся вечно. */
    @Query(
        "DELETE FROM samples WHERE ts = 0 AND id NOT IN " +
            "(SELECT id FROM samples WHERE ts = 0 ORDER BY id DESC LIMIT :keep)"
    )
    suspend fun trimSharedSamples(keep: Int)
    @Query("DELETE FROM samples WHERE id IN (:ids)") suspend fun deleteSamples(ids: List<Long>)

    @Upsert suspend fun upsertLibEntry(e: LibEntryEntity)
    /** Записи базы знаний — страницей: в память грузим не всё. */
    @Query("SELECT * FROM lib_entries ORDER BY received DESC LIMIT :limit OFFSET :offset")
    suspend fun libEntriesPage(offset: Int, limit: Int): List<LibEntryEntity>
    @Query("SELECT * FROM lib_entries WHERE id = :id") suspend fun libEntry(id: String): LibEntryEntity?
    @Query("DELETE FROM lib_entries") suspend fun clearLibEntries()

    @Upsert suspend fun upsertKeyIn(k: KeyInEntity)
    @Query("SELECT * FROM keys_in WHERE recordId = :recordId") suspend fun keyIn(recordId: String): KeyInEntity?
    @Query("SELECT * FROM keys_in") suspend fun keysIn(): List<KeyInEntity>

    @Upsert suspend fun upsertGrantOut(g: GrantOutEntity)
    @Query("SELECT * FROM grants_out WHERE recordId = :recordId AND active = 1") suspend fun grantsOut(recordId: String): List<GrantOutEntity>
    @Query("SELECT * FROM grants_out WHERE recordId = :recordId") suspend fun allGrantsOut(recordId: String): List<GrantOutEntity>

    @Upsert suspend fun upsertPublished(p: PublishedEntity)
    @Query("SELECT * FROM published WHERE uuid = :uuid") suspend fun published(uuid: String): PublishedEntity?
    @Query("SELECT * FROM published WHERE uuid = :uuid") fun observePublished(uuid: String): Flow<PublishedEntity?>
    @Query("SELECT * FROM published") suspend fun allPublished(): List<PublishedEntity>
    @Query("SELECT * FROM published") fun observeAllPublished(): Flow<List<PublishedEntity>>

    // Счётчики для страницы «Журнал и база данных».
    @Query("SELECT COUNT(*) FROM peers") suspend fun peerCount(): Int
    @Query("SELECT COUNT(*) FROM objects") suspend fun objectCountAll(): Int
    @Query("SELECT COUNT(*) FROM ledger") suspend fun ledgerCount(): Int
    @Query("SELECT COUNT(*) FROM servers") suspend fun serverCount(): Int
    @Query("SELECT COUNT(*) FROM lib_entries") suspend fun libCount(): Int
    @Query("SELECT COUNT(*) FROM keys_in") suspend fun keysInCount(): Int
    @Query("SELECT COUNT(*) FROM grants_out") suspend fun grantsOutCount(): Int
    @Query("SELECT COUNT(*) FROM samples") suspend fun sampleCount(): Int
    @Query("SELECT COUNT(*) FROM published") suspend fun publishedCount(): Int
}

@Database(
    entities = [
        PeerEntity::class, CatalogEntity::class, ShareEntity::class, LedgerRow::class, PublishedEntity::class, ServerEntity::class,
        ObjectEntity::class, RejectedBlockEntity::class, PendingBlockEntity::class, LibEntryEntity::class, KeyInEntity::class,
        GrantOutEntity::class, SampleEntity::class,
    ],
    version = 8,
    exportSchema = true,
)
abstract class P2pDatabase : RoomDatabase() {
    abstract fun dao(): P2pDao

    companion object {
        @Volatile private var instance: P2pDatabase? = null
        fun get(context: Context): P2pDatabase = instance ?: synchronized(this) {
            instance ?: Room.databaseBuilder(context.applicationContext, P2pDatabase::class.java, "p2p.db")
                .addMigrations(
                    MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_8
                )
                .build().also { instance = it }
        }
    }
}

/** v8: отдельно храним статус доверия, постоянные отказы и временные ошибки скачивания. */
val MIGRATION_6_8 = object : androidx.room.migration.Migration(6, 8) {
    override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE `objects` ADD COLUMN `trusted` INTEGER NOT NULL DEFAULT 1")
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `rejected_blocks` (`cid` TEXT NOT NULL, `reason` TEXT NOT NULL, " +
                "`rejectedAt` INTEGER NOT NULL, PRIMARY KEY(`cid`))"
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `pending_blocks` (`cid` TEXT NOT NULL, `id` TEXT NOT NULL, `version` INTEGER NOT NULL, " +
                "`base` TEXT NOT NULL, `lastAttemptAt` INTEGER NOT NULL, `failures` INTEGER NOT NULL, PRIMARY KEY(`cid`))"
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_pending_blocks_lastAttemptAt` ON `pending_blocks` (`lastAttemptAt`)")
    }
}

/** v2: журнал разделён по нотариусам (старый перекачается с сервера), добавлен реестр серверов. Доли ключей сохраняются. */
val MIGRATION_1_2 = object : androidx.room.migration.Migration(1, 2) {
    override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
        db.execSQL("DROP TABLE IF EXISTS `ledger`")
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `ledger` (`notary` TEXT NOT NULL, `seq` INTEGER NOT NULL, `raw` BLOB NOT NULL, " +
                "PRIMARY KEY(`notary`, `seq`))"
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `servers` (`url` TEXT NOT NULL, `notaryKey` TEXT, `source` TEXT NOT NULL, " +
                "`enabled` INTEGER NOT NULL, `lastOk` INTEGER NOT NULL, `lastTry` INTEGER NOT NULL, `rttMs` INTEGER NOT NULL, " +
                "`failures` INTEGER NOT NULL, `keyChanged` INTEGER NOT NULL, PRIMARY KEY(`url`))"
        )
    }
}

/** v3: объекты сети всех типов (полная репликация), база знаний по ключу, доступы к личным записям. */
val MIGRATION_2_3 = object : androidx.room.migration.Migration(2, 3) {
    override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `objects` (`id` TEXT NOT NULL, `magic` TEXT NOT NULL, `cid` TEXT NOT NULL, `version` INTEGER NOT NULL, " +
                "`signer` TEXT NOT NULL, `storedAt` INTEGER NOT NULL, `opened` INTEGER NOT NULL, PRIMARY KEY(`id`))"
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `lib_entries` (`id` TEXT NOT NULL, `json` TEXT NOT NULL, `received` INTEGER NOT NULL, " +
                "`signer` TEXT NOT NULL, PRIMARY KEY(`id`))"
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `keys_in` (`recordId` TEXT NOT NULL, `owner` TEXT NOT NULL, `dataKey` TEXT NOT NULL, " +
                "`active` INTEGER NOT NULL, `version` INTEGER NOT NULL, PRIMARY KEY(`recordId`))"
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `grants_out` (`gid` TEXT NOT NULL, `recordId` TEXT NOT NULL, `recipient` TEXT NOT NULL, " +
                "`name` TEXT NOT NULL, `grantedAt` INTEGER NOT NULL, `active` INTEGER NOT NULL, PRIMARY KEY(`gid`))"
        )
        // Записи каталога, которые уже есть на телефоне, тоже раздаются другим узлам.
        db.execSQL("INSERT OR IGNORE INTO `objects` SELECT `id`, 'SCR1', `cid`, `version`, `owner`, `storedAt`, 1 FROM `catalog`")
    }
}

/** v4: замеры сигнала Wi-Fi для зон покрытия. */
val MIGRATION_3_4 = object : androidx.room.migration.Migration(3, 4) {
    override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `samples` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `bssid` TEXT NOT NULL, " +
                "`lat` REAL NOT NULL, `lon` REAL NOT NULL, `rssi` INTEGER NOT NULL, `count` INTEGER NOT NULL, `ts` INTEGER NOT NULL, `shared` INTEGER NOT NULL)"
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_samples_bssid` ON `samples` (`bssid`)")
    }
}

/**
 * v6: база знаний хранится сжатым (BLOB вместо текста), индекс на выборку своих замеров.
 * Данные не теряются: старый текст переносится как есть и распознаётся при чтении.
 */
val MIGRATION_5_6 = object : androidx.room.migration.Migration(5, 6) {
    override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_samples_shared_ts` ON `samples` (`shared`, `ts`)")
        db.execSQL("ALTER TABLE `lib_entries` RENAME TO `lib_entries_old`")
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `lib_entries` (`id` TEXT NOT NULL, `json` BLOB NOT NULL, " +
                "`received` INTEGER NOT NULL, `signer` TEXT NOT NULL, PRIMARY KEY(`id`))"
        )
        db.execSQL(
            "INSERT OR REPLACE INTO `lib_entries` (`id`, `json`, `received`, `signer`) " +
                "SELECT `id`, CAST(`json` AS BLOB), `received`, `signer` FROM `lib_entries_old`"
        )
        db.execSQL("DROP TABLE `lib_entries_old`")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_lib_entries_received` ON `lib_entries` (`received`)")
    }
}

/** v5: индексы на частые выборки — объекты по типу и времени, замеры по времени, каталог по времени. */
val MIGRATION_4_5 = object : androidx.room.migration.Migration(4, 5) {
    override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_samples_ts` ON `samples` (`ts`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_objects_magic` ON `objects` (`magic`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_objects_storedAt` ON `objects` (`storedAt`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_catalog_storedAt` ON `catalog` (`storedAt`)")
    }
}
