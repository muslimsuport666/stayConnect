package com.stayconnect.app.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(entities = [WifiNetwork::class, Contact::class, PhotoJob::class], version = 4, exportSchema = false)
abstract class AppDatabase : RoomDatabase() {
    abstract fun networks(): WifiNetworkDao
    abstract fun contacts(): ContactDao
    abstract fun photoJobs(): PhotoJobDao

    companion object {
        @Volatile private var instance: AppDatabase? = null

        fun get(context: Context): AppDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(context.applicationContext, AppDatabase::class.java, "stayconnect.db")
                    .addMigrations(MIGRATION_2_3, MIGRATION_3_4)
                    .fallbackToDestructiveMigrationFrom(1)
                    .build()
                    .also { instance = it }
            }
    }
}

/**
 * v4: индекс по имени сети без учёта регистра — по нему список и поиск берут первые строки,
 * а не сортируют всю таблицу. Данные не трогаем: только индекс.
 */
val MIGRATION_3_4 = object : androidx.room.migration.Migration(3, 4) {
    override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_networks_ssid` ON `networks` (`ssid` COLLATE NOCASE)")
    }
}

/**
 * v3: индексы на частые выборки — свои сети по владельцу и MAC+имени, «неразосланные» записи,
 * поиск по имени и очередь задач по фото. Данные не трогаем: только индексы.
 */
val MIGRATION_2_3 = object : androidx.room.migration.Migration(2, 3) {
    override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_networks_owner_bssid_ssid` ON `networks` (`owner`, `bssid`, `ssid`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_networks_owner_dirty` ON `networks` (`owner`, `dirty`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_networks_owner_ssid` ON `networks` (`owner`, `ssid`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_photo_jobs_status` ON `photo_jobs` (`status`)")
    }
}
