package com.stayconnect.app.data

import android.content.Context
import com.stayconnect.app.Graph
import java.io.File

/** Результат обслуживания базы: что и сколько освободили. */
data class DbMaintenanceResult(
    val removedSamples: Long,
    val removedShared: Long,
    val beforeBytes: Long,
    val afterBytes: Long,
) {
    val freedBytes: Long get() = (beforeBytes - afterBytes).coerceAtLeast(0)
}

/**
 * Обслуживание базы: чистка старых замеров и упаковка файла SQLite.
 *
 * Замеров signal накапливаются миллионы строк, а удалённые строки в SQLite место
 * не освобождают: файл базы раздувается. [compact] удаляет лишнее и пересобирает
 * файл (VACUUM) — освобождённое место возвращается системе.
 */
object DbMaintenance {
    /** Сколько дней хранить свои замеры. */
    const val KEEP_DAYS = 30

    /**
     * Почистить базу: удалить замеры старше [keepDays] и замеры, пришедшие из сети
     * (у них нет времени, иначе они копятся вечно), затем упаковать файл базы.
     */
    suspend fun compact(context: Context, keepDays: Int = KEEP_DAYS): DbMaintenanceResult {
        val dao = Graph.p2pDao
        val before = dbBytes(context)
        val cutoff = System.currentTimeMillis() - keepDays * 24L * 3600_000
        val removed = dao.countSamplesBefore(cutoff).toLong()
        dao.pruneSamples(cutoff)
        val shared = dao.countSharedSamples().toLong()
        dao.deleteSharedSamples()
        // Упаковка файла: SQLite освобождает место только при пересборке.
        val p2pFile = context.getDatabasePath("p2p.db")
        runCatching { Graph.p2pDatabase.openHelper.writableDatabase.execSQL("VACUUM") }
        val after = dbBytes(context)
        return DbMaintenanceResult(removed, shared, before, after)
    }

    /** Размер файлов баз вместе с журналом WAL. */
    fun dbBytes(context: Context): Long {
        fun size(name: String): Long {
            val f = context.getDatabasePath(name)
            val main = if (f.isFile) f.length() else 0L
            val wal = File(f.path + "-wal")
            return main + if (wal.isFile) wal.length() else 0L
        }
        return size("stayconnect.db") + size("p2p.db")
    }
}
