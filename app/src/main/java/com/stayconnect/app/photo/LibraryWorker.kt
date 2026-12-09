package com.stayconnect.app.photo

import com.stayconnect.app.str

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.net.Uri
import androidx.core.app.NotificationCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.stayconnect.app.Graph
import com.stayconnect.app.R
import com.stayconnect.app.data.DbProgress
import com.stayconnect.app.data.JobStatus
import com.stayconnect.app.data.RecordSource
import com.stayconnect.app.net.ApiException
import com.stayconnect.app.sync.SyncWorker
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

/** Фоновая обработка библиотеки снимков: продолжает с места остановки, переживает перезапуск. */
class LibraryWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    private val jobs = Graph.db.photoJobs()

    private class Stop(message: String) : Exception(message)

    override suspend fun doWork(): Result {
        val settings = Graph.settings
        settings.libraryStopReason = null
        jobs.resetProcessing()
        val total = jobs.pendingCount()
        val done = AtomicInteger(0)
        var foundAny = false
        DbProgress.begin(KEY, str(R.string.dbstate_task_photos), total)
        setForeground(foreground(str(R.string.s_75a0227f), 0, total))

        try {
            while (true) {
                val batch = jobs.nextPending(PARALLEL)
                if (batch.isEmpty()) break
                coroutineScope {
                    batch.map { job ->
                        async {
                            jobs.update(job.copy(status = JobStatus.PROCESSING, updatedAt = now()))
                            val updated = try {
                                when (val a = Graph.analyzer.analyze(Uri.parse(job.uri))) {
                                    is Analysis.Found -> {
                                        val ids = Graph.repo.importFromPhoto(a.networks, a.meta, job.uri, RecordSource.PHOTO)
                                        foundAny = true
                                        job.copy(status = JobStatus.DONE, found = ids.size, error = null)
                                    }
                                    is Analysis.NotLabel -> job.copy(status = JobStatus.NOT_LABEL, error = null)
                                }
                            } catch (e: ApiException) {
                                // Лимит, сервер не настроен, OCR выключен — дальше продолжать бессмысленно.
                                if (e.code == 0 || e.code == 401 || e.code == 402 || e.code == 403 || e.code == 429 || e.code == 503) {
                                    jobs.update(job.copy(status = JobStatus.PENDING))
                                    throw Stop(e.message ?: str(R.string.s_21630e3f))
                                }
                                job.copy(status = JobStatus.FAILED, error = e.message)
                            } catch (e: IOException) {
                                jobs.update(job.copy(status = JobStatus.PENDING))
                                throw e
                            } catch (e: Exception) {
                                job.copy(status = JobStatus.FAILED, error = e.message ?: e.javaClass.simpleName)
                            }
                            jobs.update(updated.copy(updatedAt = now()))
                            val n = done.incrementAndGet()
                            DbProgress.step(KEY, n, total)
                            setForeground(foreground(str(R.string.s_9f37ac8c, n, total), n, total))
                        }
                    }.awaitAll()
                }
            }
        } catch (e: Stop) {
            settings.libraryStopReason = e.message
            return Result.failure()
        } catch (e: IOException) {
            settings.libraryStopReason = str(R.string.s_ddce59e1)
            return Result.retry()
        } finally {
            DbProgress.finish(KEY)
            if (foundAny) SyncWorker.request(applicationContext)
        }
        return Result.success()
    }

    private fun now() = System.currentTimeMillis()

    private fun foreground(text: String, progress: Int, max: Int): ForegroundInfo {
        val nm = applicationContext.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, str(R.string.s_eedbd48e), NotificationManager.IMPORTANCE_LOW))
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_wifi)
            .setContentTitle("stayConnect")
            .setContentText(text)
            .setProgress(max, progress, max == 0)
            .setOngoing(true)
            .setSilent(true)
            .addAction(0, str(R.string.s_b3d0be75), WorkManager.getInstance(applicationContext).createCancelPendingIntent(id))
            .build()
        return ForegroundInfo(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
    }

    companion object {
        const val NAME = "library"

        /** Ключ счётчика хода работы. */
        const val KEY = "library"
        private const val CHANNEL = "library"
        private const val NOTIFICATION_ID = 42
        private const val PARALLEL = 3

        fun start(context: Context) {
            WorkManager.getInstance(context).enqueueUniqueWork(
                NAME,
                ExistingWorkPolicy.APPEND_OR_REPLACE,
                OneTimeWorkRequestBuilder<LibraryWorker>()
                    .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                    .build(),
            )
        }

        fun stop(context: Context) = WorkManager.getInstance(context).cancelUniqueWork(NAME)
    }
}
