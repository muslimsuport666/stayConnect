package com.stayconnect.app.photo

import com.stayconnect.app.R
import com.stayconnect.app.str

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.stayconnect.app.Graph
import com.stayconnect.app.net.ApiException
import com.stayconnect.app.net.ExtractResp
import com.stayconnect.app.p2p.BinWriter
import com.stayconnect.app.p2p.hexToBytes
import com.stayconnect.app.p2p.toHex
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/**
 * Библиотека знаний о роутерах: на сервер уходит только то, что модель узнала об устройстве, и его описание —
 * само изображение не отправляется и нигде не хранится. Только с согласия пользователя (или у администратора).
 * Заводские SSID и пароль Wi-Fi с наклейки сохраняются в записи базы знаний (её читают только держатели ключа базы —
 * администраторы и те, кому ключ выдали). Заявки складываются в очередь files/libq и отправляются в фоне.
 */
object Knowledge {
    private const val TAG = "Knowledge"
    /** Очередь: данные об устройстве до шифрования; файлы прежних версий удаляются. */
    private const val SUFFIX = ".k.json"

    fun isAdmin(): Boolean = Graph.dist.keys.isAdmin

    fun sharing(): Boolean = Graph.settings.libraryShare || isAdmin()

    fun queueDir(context: Context) = File(context.filesDir, "libq").apply {
        mkdirs()
        listFiles { f -> !f.name.endsWith(SUFFIX) }?.forEach { it.delete() }
    }

    fun pending(context: Context): Int = queueDir(context).listFiles()?.size ?: 0

    /** Поставить снимок в очередь, если на нём сетевое устройство. Ошибки не мешают распознаванию. */
    suspend fun offer(context: Context, uri: Uri, meta: PhotoMeta, resp: ExtractResp) {
        val router = resp.router ?: return
        if ((router["is_network_device"] as? JsonPrimitive)?.content != "true" || !sharing()) return
        runCatching { withContext(Dispatchers.IO) { enqueue(context, uri, meta, resp, router) } }
            .onFailure { Log.w(TAG, "не удалось подготовить снимок: ${it.message}", it) }
    }

    private fun enqueue(context: Context, uri: Uri, meta: PhotoMeta, resp: ExtractResp, router: JsonObject) {
        val md = MessageDigest.getInstance("SHA-256")
        context.contentResolver.openInputStream(uri)?.use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        } ?: return
        val id = md.digest().copyOf(16) // id записи — от хеша снимка: тот же снимок не создаст дубль
        val file = File(queueDir(context), id.toHex() + SUFFIX)
        if (file.exists()) return
        // Данные об устройстве плюс заводские SSID и пароль Wi-Fi с наклейки (для базы знаний администратора).
        val ssid = resp.networks.map { it.ssid }.filter { it.isNotBlank() }.distinct().joinToString("; ")
        val wifiPassword = resp.networks.mapNotNull { it.password }.filter { it.isNotBlank() }.distinct().joinToString("; ")
        val enriched = buildJsonObject {
            router.forEach { (k, v) -> put(k, v) }
            if (ssid.isNotBlank()) put("ssid", ssid)
            if (wifiPassword.isNotBlank()) put("wifi_password", wifiPassword)
        }
        // Очередь — на этом телефоне до шифрования ключом базы знаний.
        val payload = buildJsonObject {
            put("router", enriched)
            put("received", System.currentTimeMillis())
            put("llm", resp.model.take(200))
        }
        val tmp = File(file.path + ".tmp")
        tmp.writeText(payload.toString())
        tmp.renameTo(file)
        KnowledgeUploadWorker.start(context)
    }

    /** Зашифровать очередь ключом базы знаний и отдать в сеть. Без ключа базы (администрация не создана) — ждём. */
    suspend fun upload(context: Context): Int {
        val files = queueDir(context).listFiles { f -> f.name.endsWith(SUFFIX) }?.sortedBy { it.lastModified() }.orEmpty()
        var sent = 0
        for (f in files) {
            val id = f.name.removeSuffix(SUFFIX).hexToBytes()
            if (!Graph.dist.publishKnowledge(id, f.readBytes())) throw IllegalStateException(str(R.string.s_4e1b8c5a))
            f.delete()
            sent++
        }
        return sent
    }
}

class KnowledgeUploadWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = try {
        Knowledge.upload(applicationContext)
        Result.success()
    } catch (e: Exception) {
        Log.w("Knowledge", "отправка в библиотеку: ${e.message}")
        if (runAttemptCount < 8) Result.retry() else Result.failure()
    }

    companion object {
        fun start(context: Context) {
            WorkManager.getInstance(context).enqueueUniqueWork(
                "knowledge-upload", ExistingWorkPolicy.KEEP,
                OneTimeWorkRequestBuilder<KnowledgeUploadWorker>()
                    .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
                    .build(),
            )
        }
    }
}
