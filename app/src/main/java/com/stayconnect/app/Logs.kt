package com.stayconnect.app

import android.content.Context
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.snapshots.Snapshot
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Уровень записи журнала работы приложения. */
enum class LogLevel(val badge: String) {
    DEBUG("DBG"),
    INFO("INF"),
    WARN("WRN"),
    ERROR("ERR"),
}

/** Запись журнала: время, уровень, источник и сообщение. */
data class LogEntry(val at: Long, val level: LogLevel, val tag: String, val message: String)

/**
 * Журнал работы приложения: кольцевой буфер в памяти (последние [LIMIT] записей) и зеркало в logcat.
 * Страница «Журнал» показывает этот буфер, кнопка «Поделиться» выгружает его в файл.
 */
object AppLog {
    /** Сколько записей держим в памяти. */
    const val LIMIT = 1000

    private val _entries = mutableStateListOf<LogEntry>()
    private val entriesLock = Any()

    /**
     * Одинаковое сообщение подряд (тот же уровень, источник и текст) не пишем: фоновое обновление
     * дёргает журнал баллов и синхронизацию по нескольку раз подряд, и в журнале остаётся один шум.
     */
    private const val DUP_WINDOW_MS = 3_000L
    private val recent = linkedMapOf<String, Long>()

    /** Записи журнала по порядку поступления. */
    val entries: List<LogEntry> get() = _entries

    fun log(level: LogLevel, tag: String, message: String) {
        val now = System.currentTimeMillis()
        val key = level.name + '|' + tag + '|' + message
        synchronized(recent) {
            val last = recent[key]
            if (last != null && now - last < DUP_WINDOW_MS) return
            recent[key] = now
            // Подчищаем старые записи, чтобы карта не росла.
            val it = recent.entries.iterator()
            while (it.hasNext()) {
                if (now - it.next().value >= DUP_WINDOW_MS) it.remove() else break
            }
        }
        val entry = LogEntry(now, level, tag, message)
        synchronized(entriesLock) {
            Snapshot.withMutableSnapshot {
                _entries.add(entry)
                while (_entries.size > LIMIT) _entries.removeAt(0)
            }
        }
        when (level) {
            LogLevel.DEBUG -> android.util.Log.d("sc/" + tag, message)
            LogLevel.INFO -> android.util.Log.i("sc/" + tag, message)
            LogLevel.WARN -> android.util.Log.w("sc/" + tag, message)
            LogLevel.ERROR -> android.util.Log.e("sc/" + tag, message)
        }
    }

    fun d(tag: String, message: String) = log(LogLevel.DEBUG, tag, message)
    fun i(tag: String, message: String) = log(LogLevel.INFO, tag, message)
    fun w(tag: String, message: String) = log(LogLevel.WARN, tag, message)
    fun e(tag: String, message: String) = log(LogLevel.ERROR, tag, message)

    fun clear() {
        synchronized(entriesLock) {
            Snapshot.withMutableSnapshot { _entries.clear() }
        }
    }

    /** Журнал текстом — для файла и «Поделиться». */
    fun export(): String =
        _entries.joinToString(Char(10).toString()) { e -> stamp(e.at) + " " + e.level.badge + " " + e.tag + ": " + e.message }

    /** Сохраняет журнал в файл (для отправки) и возвращает его. */
    fun exportFile(context: Context): File {
        val dir = File(context.cacheDir, "exports").apply { mkdirs() }
        val file = File(dir, "stayconnect-log-" + SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date()) + ".txt")
        file.writeText(export())
        return file
    }

    private fun stamp(at: Long): String = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(at))
}
