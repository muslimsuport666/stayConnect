package com.stayconnect.app.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

/**
 * Ход работы с базой: что сейчас распознаётся, добавляется, синхронизируется и обходится.
 * Показывается в полном режиме — «Профиль» → «Состояние базы».
 */
data class DbTask(
    val key: String,
    val title: String,
    val done: Int,
    val total: Int,
    val detail: String? = null,
    val startedAt: Long = System.currentTimeMillis(),
) {
    /** Процент готовности; total = 0 — сколько именно, неизвестно. */
    val percent: Int get() = if (total > 0) (done * 100 / total).coerceIn(0, 100) else 0

    /** Ещё идёт (неизвестно сколько — тоже идёт). */
    val running: Boolean get() = total <= 0 || done < total
}

/**
 * Общий счётчик хода работы: операции отчитываются сюда, экран за ними следит.
 * Обновления безопасны из любого потока — список пересобирается целиком.
 */
object DbProgress {
    private val _tasks = MutableStateFlow<List<DbTask>>(emptyList())
    val tasks: StateFlow<List<DbTask>> = _tasks

    /** Начать операцию. [total] = 0, если размер работы неизвестен. */
    fun begin(key: String, title: String, total: Int = 0) {
        _tasks.update { list -> list.filterNot { it.key == key } + DbTask(key, title, 0, total) }
    }

    /** Продвинуть операцию: сделано [done] из [total] (total < 0 — не меняем прежнее). */
    fun step(key: String, done: Int, total: Int = -1, detail: String? = null) {
        _tasks.update { list ->
            list.map {
                if (it.key != key) it
                else it.copy(
                    done = done.coerceAtLeast(0),
                    total = if (total >= 0) total else it.total,
                    detail = detail ?: it.detail,
                )
            }
        }
    }

    /** Операция закончилась — убираем её из списка. */
    fun finish(key: String) {
        _tasks.update { list -> list.filterNot { it.key == key } }
    }

    /** Заголовок операции — поменять, если он не был известен заранее. */
    fun title(key: String, title: String) {
        _tasks.update { list -> list.map { if (it.key == key) it.copy(title = title) else it } }
    }
}
