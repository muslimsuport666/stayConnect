package com.stayconnect.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Executors

class LogsTest {
    @Test
    fun keepsLastEntriesOnly() {
        AppLog.clear()
        repeat(AppLog.LIMIT + 50) { AppLog.i("test", "entry " + it) }
        assertEquals(AppLog.LIMIT, AppLog.entries.size)
        assertEquals("entry " + (AppLog.LIMIT + 49), AppLog.entries.last().message)
        AppLog.clear()
    }

    @Test
    fun exportContainsLevelAndTag() {
        AppLog.clear()
        AppLog.w("sync", "предупреждение")
        AppLog.e("db", "ошибка")
        val text = AppLog.export()
        assertTrue(text.contains("WRN sync: предупреждение"))
        assertTrue(text.contains("ERR db: ошибка"))
        AppLog.clear()
    }

    @Test
    fun concurrentWritersDoNotConflictWhileAppending() {
        AppLog.clear()
        val executor = Executors.newFixedThreadPool(8)
        try {
            val tasks = (0 until 8).map { worker ->
                executor.submit {
                    repeat(200) { index -> AppLog.i("worker-$worker", "event-$index") }
                }
            }
            tasks.forEach { it.get() }
            assertEquals(AppLog.LIMIT, AppLog.entries.size)
        } finally {
            executor.shutdownNow()
            AppLog.clear()
        }
    }

    @Test
    fun levelsHaveShortBadges() {
        assertEquals("DBG", LogLevel.DEBUG.badge)
        assertEquals("INF", LogLevel.INFO.badge)
        assertEquals("WRN", LogLevel.WARN.badge)
        assertEquals("ERR", LogLevel.ERROR.badge)
    }
}
