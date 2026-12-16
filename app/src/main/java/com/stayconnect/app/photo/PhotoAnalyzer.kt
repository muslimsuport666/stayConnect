package com.stayconnect.app.photo

import com.stayconnect.app.R
import com.stayconnect.app.str

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import androidx.exifinterface.media.ExifInterface
import com.google.android.gms.tasks.Task
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.HybridBinarizer
import com.stayconnect.app.Graph
import com.stayconnect.app.Settings
import com.stayconnect.app.data.WifiSecurity
import com.stayconnect.app.net.ApiException
import com.stayconnect.app.wifi.WifiQr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.max
import kotlin.math.roundToInt

data class PhotoMeta(
    val lat: Double? = null,
    val lon: Double? = null,
    val takenAt: Long? = null,
    val camera: String = "",
)

data class AnalyzedNetwork(
    val ssid: String,
    val password: String,
    val security: WifiSecurity,
    val bssid: String = "",
    val hidden: Boolean = false,
    val note: String = "",
)

sealed interface Analysis {
    val meta: PhotoMeta

    data class Found(val networks: List<AnalyzedNetwork>, override val meta: PhotoMeta, val via: String) : Analysis
    data class NotLabel(override val meta: PhotoMeta) : Analysis
}

/**
 * Разбор фото роутера: метаданные EXIF → QR-код на наклейке (локально, бесплатно) →
 * быстрый фильтр текста на устройстве → распознавание моделью OpenRouter через сервер.
 */
class PhotoAnalyzer(
    private val context: Context,
    private val settings: Settings,
) {
    private val recognizer by lazy { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }

    suspend fun analyze(uri: Uri): Analysis = withContext(Dispatchers.IO) {
        val meta = readMeta(uri)
        val bitmap = loadBitmap(uri, 1600)

        decodeWifiQr(bitmap)?.let { qr ->
            return@withContext Analysis.Found(
                listOf(AnalyzedNetwork(qr.ssid, qr.password, qr.security, hidden = qr.hidden)), meta, "QR",
            )
        }
        if (settings.ocrPrefilter && !looksLikeLabel(bitmap)) return@withContext Analysis.NotLabel(meta)

        val jpeg = ByteArrayOutputStream().use {
            bitmap.compress(Bitmap.CompressFormat.JPEG, 88, it)
            it.toByteArray()
        }
        // Свой API используется напрямую; отправка снимка узлу сети требует отдельного согласия.
        val resp = if (settings.openRouterKey.isNotBlank() || settings.ocrBaseUrl.isNotBlank()) Graph.openRouter.extract(jpeg)
        else {
            if (!settings.ocrNetworkEnabled) {
                throw ApiException(0, str(R.string.ocr_network_disabled))
            }
            OcrService.extractViaNetwork(jpeg)
                ?: throw ApiException(503, str(R.string.s_a50a01f6))
        }
        Knowledge.offer(context, uri, meta, resp)
        val networks = resp.networks.mapNotNull { n ->
            val ssid = n.ssid.trim().takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val password = n.password.orEmpty()
            val security = when {
                n.security == "WEP" -> WifiSecurity.WEP
                n.security == "OPEN" && password.isEmpty() -> WifiSecurity.OPEN
                password.isNotEmpty() -> WifiSecurity.WPA
                else -> WifiSecurity.OPEN
            }
            val notes = listOfNotNull(
                n.band?.let { str(R.string.s_044f1d3f, it) },
                str(R.string.s_2e9d7483).takeIf { n.confidence in 0.0..0.6 },
            )
            AnalyzedNetwork(ssid, password, security, n.bssid.orEmpty(), note = notes.joinToString(", "))
        }
        if (networks.isEmpty()) Analysis.NotLabel(meta) else Analysis.Found(networks, meta, resp.model)
    }

    /** EXIF: координаты, время съёмки, камера. Для координат нужен ACCESS_MEDIA_LOCATION. */
    fun readMeta(uri: Uri): PhotoMeta {
        val canReadLocation = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_MEDIA_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        val target = if (canReadLocation && uri.authority == MediaStore.AUTHORITY) {
            runCatching { MediaStore.setRequireOriginal(uri) }.getOrDefault(uri)
        } else uri
        val stream = runCatching { context.contentResolver.openInputStream(target) }.getOrNull()
            ?: runCatching { context.contentResolver.openInputStream(uri) }.getOrNull()
            ?: return PhotoMeta()
        return stream.use { input ->
            val exif = runCatching { ExifInterface(input) }.getOrNull() ?: return PhotoMeta()
            val latLon = exif.latLong?.takeIf { it[0] != 0.0 || it[1] != 0.0 }
            val date = (exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL) ?: exif.getAttribute(ExifInterface.TAG_DATETIME))
                ?.let { runCatching { SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).parse(it)?.time }.getOrNull() }
            val camera = listOfNotNull(exif.getAttribute(ExifInterface.TAG_MAKE), exif.getAttribute(ExifInterface.TAG_MODEL))
                .map { it.trim() }.filter { it.isNotEmpty() }.distinct().joinToString(" ")
            PhotoMeta(latLon?.get(0), latLon?.get(1), date, camera)
        }
    }

    /** Декодирует с уменьшением; ImageDecoder сам учитывает поворот из EXIF и умеет HEIC. */
    private fun loadBitmap(uri: Uri, maxSide: Int): Bitmap =
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri)) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            val side = max(info.size.width, info.size.height)
            if (side > maxSide) {
                val scale = maxSide.toFloat() / side
                decoder.setTargetSize((info.size.width * scale).roundToInt(), (info.size.height * scale).roundToInt())
            }
        }

    private fun decodeWifiQr(bitmap: Bitmap): WifiQr.Payload? = QrDecoder.decode(bitmap)?.let(WifiQr::parse)

    /** Дешёвый локальный фильтр: есть ли на фото слова, типичные для наклейки роутера. */
    private suspend fun looksLikeLabel(bitmap: Bitmap): Boolean = try {
        LABEL_WORDS.containsMatchIn(recognizer.process(InputImage.fromBitmap(bitmap, 0)).await().text)
    } catch (e: Exception) {
        true // нет Google Play Services или модель ещё скачивается — отправляем без фильтра
    }

    companion object {
        val LABEL_WORDS = Regex(
            "(?i)(ssid|wlan|wi-?fi|wpa|wep|psk|passw|pass:|key|pin|mac|network|router|сеть|пароль|ключ|роутер)",
        )
    }
}

private suspend fun <T> Task<T>.await(): T = suspendCancellableCoroutine { cont ->
    addOnSuccessListener { cont.resume(it) }
    addOnFailureListener { cont.resumeWithException(it) }
    addOnCanceledListener { cont.cancel() }
}
