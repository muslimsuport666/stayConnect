package com.stayconnect.app.p2p

import com.stayconnect.app.str

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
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
import com.stayconnect.app.Graph
import com.stayconnect.app.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit

/**
 * Раз в час: поднять узел, обойти сеть, обновить журнал, разнести свои записи.
 * Тяжёлая задача: работает в фоне, только при заряженном телефоне и с сетью,
 * в экономном режиме на низком заряде пропускается.
 */
class CrawlWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        if (com.stayconnect.app.Battery.shouldSkipHeavy(applicationContext)) {
            AppLog.d("net", "обход сети пропущен: экономичный режим, низкий заряд")
            return Result.success()
        }
        return runCatching { Graph.crawler.crawl() }.fold(
            onSuccess = { Result.success() },
            onFailure = {
                Graph.settings.lastCrawlSummary = str(R.string.s_2b9e32fe, it.message)
                if (runAttemptCount < 2) Result.retry() else Result.failure()
            },
        )
    }

    companion object {
        private val online = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .setRequiresBatteryNotLow(true)
            .build()

        fun schedule(context: Context) {
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                "crawl-hourly", ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<CrawlWorker>(1, TimeUnit.HOURS)
                    .setConstraints(online)
                    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 10, TimeUnit.MINUTES)
                    .build(),
            )
        }

        fun runNow(context: Context) {
            WorkManager.getInstance(context).enqueueUniqueWork(
                "crawl-now", ExistingWorkPolicy.KEEP,
                OneTimeWorkRequestBuilder<CrawlWorker>().setConstraints(online).build(),
            )
        }
    }
}

/** Постоянный узел: телефон всё время хранит и раздаёт данные, как узел IPFS. */
class NodeService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, str(R.string.s_3662906e), NotificationManager.IMPORTANCE_MIN))
        val n = notification(str(R.string.s_be87c312))
        if (Build.VERSION.SDK_INT >= 34) startForeground(ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        else startForeground(ID, n)
        scope.launch(Dispatchers.IO) { YggNode.setPersistent(this@NodeService, true) }
        scope.launch {
            YggNode.status.collectLatest { s ->
                val text = when {
                    s.error != null -> s.error
                    s.address != null -> str(R.string.s_1e5376d1, s.address, s.peersUp)
                    else -> str(R.string.s_2d3f73a3)
                }
                nm.notify(ID, notification(text))
            }
        }
    }

    private fun notification(text: String): Notification = NotificationCompat.Builder(this, CHANNEL)
        .setSmallIcon(R.drawable.ic_stat_wifi)
        .setContentTitle(str(R.string.s_25ffe816))
        .setContentText(text)
        .setOngoing(true)
        .setSilent(true)
        .build()

    override fun onDestroy() {
        scope.launch(Dispatchers.IO) { YggNode.setPersistent(this@NodeService, false) }
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "node"
        private const val ID = 77

        fun setEnabled(context: Context, on: Boolean) {
            Graph.settings.nodePersistent = on
            val intent = Intent(context, NodeService::class.java)
            if (on) context.startForegroundService(intent) else context.stopService(intent)
        }
    }
}
