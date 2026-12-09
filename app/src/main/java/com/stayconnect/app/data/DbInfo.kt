package com.stayconnect.app.data

import android.content.Context
import com.stayconnect.app.Graph
import java.io.File
import java.util.Locale

/** Строка раздела «База данных»: название и значение. */
data class DbRow(val title: String, val value: String)

/** Снимок состояния базы: где лежат файлы и сколько в них данных. */
data class DbInfo(
    val files: List<DbRow> = emptyList(),
    val tables: List<DbRow> = emptyList(),
)

/**
 * Собирает сведения о базе приложения: файлы SQLite и папки блоков, а также наполненность
 * таблиц (свои сети, контакты, узлы, каталог, объекты сети, журнал баллов).
 */
object DbInspector {
    suspend fun collect(context: Context): DbInfo {
        val me = Graph.repo.me
        val dao = Graph.db.networks()
        val p2p = Graph.p2pDao
        val blocks = File(context.filesDir, "blocks")
        val photos = File(context.filesDir, "photos")
        val blockFiles = blocks.listFiles()
        val photoFiles = photos.listFiles()

        val files = listOf(
            DbRow("stayconnect.db", fileSize(context.getDatabasePath("stayconnect.db"))),
            DbRow("p2p.db", fileSize(context.getDatabasePath("p2p.db"))),
            DbRow("files/blocks", (blockFiles?.size ?: 0).toString() + " · " + human(blockFiles?.sumOf { it.length() } ?: 0L)),
            DbRow("files/photos", (photoFiles?.size ?: 0).toString() + " · " + human(photoFiles?.sumOf { it.length() } ?: 0L)),
        )

        val total = dao.countAll()
        val mine = dao.countOwned(me)
        val tables = listOf(
            DbRow("networks", total.toString()),
            DbRow("networks (mine)", mine.toString()),
            DbRow("networks (foreign)", (total - mine).toString()),
            DbRow("networks (deleted)", dao.countDeleted().toString()),
            DbRow("contacts", Graph.db.contacts().count().toString()),
            DbRow("photo_jobs", Graph.db.photoJobs().count().toString()),
            DbRow("peers (nodes)", p2p.peerCount().toString()),
            DbRow("catalog", p2p.catalogCount().toString()),
            DbRow("objects (network objects)", p2p.objectCountAll().toString()),
            DbRow("shares (key shares)", p2p.shareCount().toString()),
            DbRow("ledger (points log)", p2p.ledgerCount().toString()),
            DbRow("servers", p2p.serverCount().toString()),
            DbRow("lib_entries (knowledge base)", p2p.libCount().toString()),
            DbRow("keys_in (keys to me)", p2p.keysInCount().toString()),
            DbRow("grants_out (accesses)", p2p.grantsOutCount().toString()),
            DbRow("samples (signal)", p2p.sampleCount().toString()),
            DbRow("published", p2p.publishedCount().toString()),
        )
        return DbInfo(files, tables)
    }

    /** Размер файла базы вместе с журналом WAL. */
    private fun fileSize(file: File): String {
        val main = if (file.isFile) file.length() else 0L
        val wal = File(file.path + "-wal")
        val walSize = if (wal.isFile) wal.length() else 0L
        return human(main) + (if (walSize > 0) " + " + human(walSize) + " WAL" else "")
    }

    private fun human(bytes: Long): String = when {
        bytes >= 1024L * 1024L -> String.format(Locale.US, "%.1f MB", bytes / 1024.0 / 1024.0)
        bytes >= 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
        else -> bytes.toString() + " B"
    }
}
