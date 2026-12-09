package com.stayconnect.app.p2p

/**
 * Мост к машине выборов нотариуса в Rust-ядре (core/src/consensus.rs).
 * Все вызовы сериализованы: нативный объект не потокобезопасен.
 */
class ElectionCore private constructor(private val h: Long) {

    @Synchronized fun heartbeat(now: Long): ByteArray = eheartbeat(h, now)
    @Synchronized fun addHeartbeat(raw: ByteArray, now: Long): Boolean = eaddHeartbeat(h, raw, now)
    @Synchronized fun needsElection(now: Long): Boolean = eneeds(h, now)

    /** Свой голос и (если он добрал кворум) итог выборов; null — голосовать не за кого. */
    @Synchronized fun voteSelf(now: Long): Pair<ByteArray, ByteArray?>? {
        val out = evote(h, now)
        if (out.size < 4) return null
        val len = ((out[0].toInt() and 0xff) shl 24) or ((out[1].toInt() and 0xff) shl 16) or
            ((out[2].toInt() and 0xff) shl 8) or (out[3].toInt() and 0xff)
        val vote = out.copyOfRange(4, 4 + len)
        val elect = out.copyOfRange(4 + len, out.size).takeIf { it.isNotEmpty() }
        return vote to elect
    }

    /** Чужой голос; возвращает итог выборов, если набрался кворум. */
    @Synchronized fun addVote(raw: ByteArray, now: Long): ByteArray? = eaddVote(h, raw, now).takeIf { it.isNotEmpty() }
    @Synchronized fun applyElect(raw: ByteArray, now: Long): Boolean = eapply(h, raw, now)
    @Synchronized fun term(): Long = eterm(h)
    @Synchronized fun notary(): ByteArray? = enotary(h).takeIf { it.size == 32 }
    @Synchronized fun me(): ByteArray = eme(h)
    @Synchronized fun lastElect(): ByteArray = elastElect(h)
    @Synchronized fun live(now: Long): Int = elive(h, now)
    @Synchronized fun behind(): Boolean = ebehind(h)
    @Synchronized fun close() = edestroy(h)

    companion object {
        init { System.loadLibrary("sccore") }

        fun open(seed: ByteArray): ElectionCore {
            val h = ecreate(seed)
            require(h != 0L) { "sccore: cannot create election" }
            return ElectionCore(h)
        }

        @JvmStatic private external fun ecreate(seed: ByteArray): Long
        @JvmStatic private external fun edestroy(h: Long)
        @JvmStatic private external fun eheartbeat(h: Long, now: Long): ByteArray
        @JvmStatic private external fun eaddHeartbeat(h: Long, raw: ByteArray, now: Long): Boolean
        @JvmStatic private external fun eneeds(h: Long, now: Long): Boolean
        @JvmStatic private external fun evote(h: Long, now: Long): ByteArray
        @JvmStatic private external fun eaddVote(h: Long, raw: ByteArray, now: Long): ByteArray
        @JvmStatic private external fun eapply(h: Long, raw: ByteArray, now: Long): Boolean
        @JvmStatic private external fun eterm(h: Long): Long
        @JvmStatic private external fun enotary(h: Long): ByteArray
        @JvmStatic private external fun eme(h: Long): ByteArray
        @JvmStatic private external fun elastElect(h: Long): ByteArray
        @JvmStatic private external fun elive(h: Long, now: Long): Int
        @JvmStatic private external fun ebehind(h: Long): Boolean
    }
}
