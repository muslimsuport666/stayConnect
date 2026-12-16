package com.stayconnect.app.sync

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.stayconnect.app.AppLog
import com.stayconnect.app.Battery
import com.stayconnect.app.Graph
import com.stayconnect.app.data.DbMaintenance
import com.stayconnect.app.net.ApiException
import java.util.concurrent.TimeUnit

/**
 * Фоновая синхронизация: журнал баллов, свои записи, роли.
 *
 * Работает в фоновом потоке WorkManager, а не в процессе интерфейса: с ограничениями
 * (сеть, заряд, свободное место) и не чаще заданного интервала. Повторный запрос, пока
 * задача уже стоит в очереди, игнорируется — очередь не растёт.
 */
class SyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        if (Battery.shouldSkipHeavy(applicationContext, minLevel = 10)) {
            AppLog.d("sync", "фоновая синхронизация пропущена: экономичный режим, критически низкий заряд")
            return Result.success()
        }
        return runCatching {
            Graph.market.loadLocalLedger()
            runCatching { Graph.notary.info() }
            runCatching { Graph.market.refreshLedger() }
            runCatching { Graph.dist.update() }
            runCatching { Graph.crawler.crawl() }
                .onFailure { AppLog.w("sync", "P2P database crawl failed: " + it.message) }
            Graph.sync.syncNow().getOrThrow()
            // Старые замеры чистим в фоне: пока приложение не открывают, таблица растёт сама.
            runCatching {
                Graph.p2pDao.pruneSamples(System.currentTimeMillis() - DbMaintenance.KEEP_DAYS * 24L * 3600_000)
                Graph.p2pDao.trimSharedSamples(SHARED_KEEP)
            }.onFailure { AppLog.w("sync", "чистка замеров: " + (it.message ?: it.javaClass.simpleName)) }
        }.fold(
            onSuccess = { Result.success() },
            onFailure = {
                AppLog.e("sync", "фоновая синхронизация не удалась: " + (it.message ?: it.javaClass.simpleName))
                if (it is ApiException && it.code in 400..499) Result.failure() else Result.retry()
            },
        )
    }

    companion object {
        /** Сколько замеров из сети храним (остальные — перебор). */
        private const val SHARED_KEEP = 200_000

        /** Минимальный интервал между запусками: экран обновляется часто, а синхронизация тяжёлая. */
        private const val MIN_INTERVAL_MS = 30_000L

        /** Когда последний раз ставили задачу в очередь. */
        private var lastRequest = 0L

        private fun online() = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .setRequiresBatteryNotLow(true)
            .setRequiresStorageNotLow(true)
            .build()

        /** Разовое обновление: не копим очередь, если задача уже стоит или идёт. */
        fun request(context: Context) {
            val now = System.currentTimeMillis()
            synchronized(this) {
                if (now - lastRequest < MIN_INTERVAL_MS) return
                lastRequest = now
            }
            WorkManager.getInstance(context).enqueueUniqueWork(
                "sync",
                ExistingWorkPolicy.KEEP,
                OneTimeWorkRequestBuilder<SyncWorker>().setConstraints(online()).build(),
            )
        }

        /** Периодическая задача: интервал из настроек (по умолчанию 15 минут). */
        fun schedulePeriodic(context: Context) {
            val minutes = Graph.settings.backgroundIntervalMin.toLong().coerceAtLeast(5L)
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                "sync-periodic",
                ExistingPeriodicWorkPolicy.UPDATE,
                PeriodicWorkRequestBuilder<SyncWorker>(minutes, TimeUnit.MINUTES)
                    .setConstraints(online())
                    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 5, TimeUnit.MINUTES)
                    .build(),
            )
        }
    }
}
