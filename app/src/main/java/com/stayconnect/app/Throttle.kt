package com.stayconnect.app

/**
 * Ограничитель фоновых задач: задача не запускается чаще заданного интервала
 * и не запускается повторно, пока предыдущая ещё идёт (одна задача за раз).
 * Нужен, чтобы обновления не накладывались и не грузили телефон.
 */
class Throttle(private val minIntervalMs: Long) {
    private val lock = Any()
    private var last = 0L
    private var running = false

    /** Можно ли начинать: [force] игнорирует интервал, но не «занятость». */
    fun tryAcquire(nowMs: Long = System.currentTimeMillis(), force: Boolean = false): Boolean {
        synchronized(lock) {
            if (running) return false
            // Первый запуск всегда разрешён: ограничение — интервал между запусками.
            if (!force && last > 0L && nowMs - last < minIntervalMs) return false
            last = nowMs
            running = true
        }
        return true
    }

    /** Задача закончилась — следующую можно запускать. */
    fun release() {
        synchronized(lock) { running = false }
    }

    /** Когда последний раз запускалась (0 — ещё ни разу). */
    val lastRunMs: Long get() = synchronized(lock) { last }
}
