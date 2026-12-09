package com.stayconnect.app.data

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * Сжатое хранение содержимого базы: gzip вместо открытого текста.
 * Места занимает в разы меньше, а распаковка — только когда содержимое реально читают.
 * Старые записи (обычный текст) читаются как есть: по первому байту видно, сжато это или нет.
 */
object BlobCodec {
    private const val GZIP_MAGIC = 0x1f

    /** Сжать текст в gzip. */
    fun compress(text: String): ByteArray {
        val out = ByteArrayOutputStream(text.length / 4 + 32)
        GZIPOutputStream(out).use { it.write(text.toByteArray(Charsets.UTF_8)) }
        return out.toByteArray()
    }

    /** Распаковать содержимое; обычный текст (старый формат) возвращается как есть. */
    fun decompress(data: ByteArray): String {
        if (data.isEmpty()) return ""
        if (data[0] != GZIP_MAGIC.toByte()) return String(data, Charsets.UTF_8)
        return GZIPInputStream(ByteArrayInputStream(data)).use { String(it.readBytes(), Charsets.UTF_8) }
    }

    /** Сжать байты (блоки сети: адрес блока — хеш несжатого содержимого). */
    fun compressBytes(data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(data.size / 3 + 32)
        GZIPOutputStream(out).use { it.write(data) }
        return out.toByteArray()
    }

    /** Распаковать байты; несжатые данные (старый формат) возвращаются как есть. */
    fun decompressBytes(data: ByteArray): ByteArray {
        if (data.isEmpty()) return data
        if (data[0] != GZIP_MAGIC.toByte()) return data
        return GZIPInputStream(ByteArrayInputStream(data)).use { it.readBytes() }
    }
}
