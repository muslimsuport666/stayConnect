package com.stayconnect.app.p2p

/** Отказ нотариуса по правилам: code — тот же HTTP-код, что вернул бы сервер. */
class NotaryReject(val code: Int, message: String) : Exception(message)

/**
 * Мост к общему Rust-ядру (core, libsccore.so): движок нотариуса — журнал баллов и правила экономики.
 * Состояние живёт в нативном объекте (handle); хранилище журнала — снаружи (Room): load() получает записи,
 * submit() возвращает новую подписанную запись, которую Kotlin сохраняет в базу.
 */
class NotaryCore private constructor(private val handle: Long, val notaryHex: String) {

    fun load(rows: List<ByteArray>) = nload(handle, rows.toTypedArray())

    fun info(): ByteArray = ninfo(handle)

    fun challenge(): ByteArray = nchallenge(handle)

    fun lastSeq(): Long = nlastSeq(handle)

    /** Подписать заявку; бросает [NotaryReject] с кодом при отказе по правилам. */
    fun submit(req: ByteArray): ByteArray {
        val out = nsubmit(handle, req)
        if (out.isEmpty()) throw NotaryReject(500, "core error")
        return if (out[0].toInt() == 1) {
            out.copyOfRange(1, out.size)
        } else {
            val code = ((out[1].toInt() and 0xff) shl 8) or (out[2].toInt() and 0xff)
            throw NotaryReject(code, String(out, 3, out.size - 3))
        }
    }

    fun close() = ndestroy(handle)

    companion object {
        init { System.loadLibrary("sccore") }

        /** Создать движок с seed нотариуса (32 байта) и ключом администратора (hex, владелец сети). */
        fun open(seed: ByteArray, adminHex: String): NotaryCore {
            val h = ncreate(seed, adminHex)
            require(h != 0L) { "sccore: cannot create notary engine" }
            return NotaryCore(h, nnotaryHex(h))
        }

        @JvmStatic private external fun ncreate(seed: ByteArray, adminHex: String): Long
        @JvmStatic private external fun ndestroy(handle: Long)
        @JvmStatic private external fun nload(handle: Long, rows: Array<ByteArray>)
        @JvmStatic private external fun nsubmit(handle: Long, req: ByteArray): ByteArray
        @JvmStatic private external fun ninfo(handle: Long): ByteArray
        @JvmStatic private external fun nchallenge(handle: Long): ByteArray
        @JvmStatic private external fun nlastSeq(handle: Long): Long
        @JvmStatic private external fun nnotaryHex(handle: Long): String
    }
}
