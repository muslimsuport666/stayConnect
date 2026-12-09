package com.stayconnect.app.photo

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.LuminanceSource
import com.google.zxing.MultiFormatReader
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.GlobalHistogramBinarizer
import com.google.zxing.common.HybridBinarizer
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * QR-код на снимке или скриншоте (экран «Поделиться Wi-Fi», фото наклейки, картинка из мессенджера).
 * Пробует несколько масштабов, оба бинаризатора и инверсию: на скриншотах QR бывает мелким, тёмным
 * (тёмная тема) или окружён большим полем.
 */
object QrDecoder {
    private val hints = mapOf(
        DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
        DecodeHintType.TRY_HARDER to true,
    )

    fun decode(context: Context, uri: Uri): String? {
        val full = load(context, uri, 2400)
        try {
            return decode(full)
        } finally {
            full.recycle()
        }
    }

    fun decode(bitmap: Bitmap): String? {
        val side = max(bitmap.width, bitmap.height)
        for (target in listOf(side, 1600, 1000, 640)) {
            if (target > side) continue
            val scaled = if (target == side) bitmap else Bitmap.createScaledBitmap(
                bitmap, (bitmap.width * target.toFloat() / side).roundToInt(), (bitmap.height * target.toFloat() / side).roundToInt(), true,
            )
            try {
                val src = luminance(scaled)
                for (s in listOf(src, src.invert())) {
                    attempt(BinaryBitmap(HybridBinarizer(s)))?.let { return it }
                    attempt(BinaryBitmap(GlobalHistogramBinarizer(s)))?.let { return it }
                }
            } finally {
                if (scaled !== bitmap) scaled.recycle()
            }
        }
        return null
    }

    private fun attempt(b: BinaryBitmap): String? = try {
        MultiFormatReader().apply { setHints(hints) }.decodeWithState(b).text
    } catch (e: ReaderException) {
        null
    }

    private fun luminance(bitmap: Bitmap): LuminanceSource {
        val w = bitmap.width
        val h = bitmap.height
        val pixels = IntArray(w * h).also { bitmap.getPixels(it, 0, w, 0, 0, w, h) }
        return RGBLuminanceSource(w, h, pixels)
    }

    fun load(context: Context, uri: Uri, maxSide: Int): Bitmap =
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri)) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            val side = max(info.size.width, info.size.height)
            if (side > maxSide) {
                val k = maxSide.toFloat() / side
                decoder.setTargetSize((info.size.width * k).roundToInt(), (info.size.height * k).roundToInt())
            }
        }
}
