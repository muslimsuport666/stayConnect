package com.stayconnect.app.p2p

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

class BinException(message: String) : Exception(message)

/** Бинарная запись по docs/PROTOCOL.md: big-endian, длины в LEB128. */
class BinWriter {
    private val out = ByteArrayOutputStream()

    fun u8(v: Int) = apply { out.write(v and 0xff) }
    fun u16(v: Int) = apply { u8(v ushr 8); u8(v) }
    fun u32(v: Long) = apply { for (s in 24 downTo 0 step 8) u8((v ushr s).toInt()) }
    fun i32(v: Int) = u32(v.toLong() and 0xffffffffL)
    fun u64(v: Long) = apply { for (s in 56 downTo 0 step 8) u8((v ushr s).toInt()) }
    fun uv(value: Long) = apply {
        var v = value
        while (v and 0x7fL.inv() != 0L) {
            u8(((v and 0x7f) or 0x80).toInt())
            v = v ushr 7
        }
        u8(v.toInt())
    }
    fun fixed(b: ByteArray) = apply { out.write(b) }
    fun bytes(b: ByteArray) = apply { uv(b.size.toLong()); out.write(b) }
    fun str(s: String) = bytes(s.toByteArray(Charsets.UTF_8))
    fun size(): Int = out.size()
    fun toByteArray(): ByteArray = out.toByteArray()
}

class BinReader(private val b: ByteArray) {
    var pos = 0
        private set

    private fun take(n: Int): ByteArray {
        if (n < 0 || pos + n > b.size) throw BinException("truncated")
        return b.copyOfRange(pos, pos + n).also { pos += n }
    }

    fun u8(): Int = take(1)[0].toInt() and 0xff
    fun u16(): Int = (u8() shl 8) or u8()
    fun u32(): Long {
        var v = 0L
        repeat(4) { v = (v shl 8) or u8().toLong() }
        return v
    }
    fun i32(): Int = u32().toInt()
    fun u64(): Long {
        var v = 0L
        repeat(8) { v = (v shl 8) or u8().toLong() }
        return v
    }
    fun uv(): Long {
        var result = 0L
        var shift = 0
        while (true) {
            val x = u8()
            result = result or ((x and 0x7f).toLong() shl shift)
            if (x and 0x80 == 0) return result
            shift += 7
            if (shift > 63) throw BinException("varint too long")
        }
    }
    fun fixed(n: Int): ByteArray = take(n)
    fun bytes(limit: Int): ByteArray {
        val n = uv()
        if (n > limit) throw BinException("field too long")
        return take(n.toInt())
    }
    fun str(limit: Int): String = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes(limit)))
            .toString()
    } catch (_: CharacterCodingException) {
        throw BinException("invalid UTF-8")
    }
    fun magic(m: String) {
        if (!take(m.length).contentEquals(m.toByteArray())) throw BinException("bad magic, want $m")
    }
    fun hasMore(): Boolean = pos < b.size

    fun done() {
        if (pos != b.size) throw BinException("trailing bytes")
    }
    fun slice(from: Int, to: Int): ByteArray = b.copyOfRange(from, to)
}

private const val HEX = "0123456789abcdef"

fun ByteArray.toHex(): String = buildString(size * 2) {
    for (x in this@toHex) {
        append(HEX[(x.toInt() shr 4) and 0xf]); append(HEX[x.toInt() and 0xf])
    }
}

fun String.hexToBytes(): ByteArray {
    require(length % 2 == 0) { "odd hex length" }
    return ByteArray(length / 2) { ((Character.digit(this[it * 2], 16) shl 4) or Character.digit(this[it * 2 + 1], 16)).toByte() }
}
