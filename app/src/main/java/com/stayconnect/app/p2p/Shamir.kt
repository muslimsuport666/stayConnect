package com.stayconnect.app.p2p

import java.security.SecureRandom

/**
 * Схема разделения секрета Шамира над GF(256) (многочлен x^8+x^4+x^3+x+1).
 * Доля = индекс (1..255) и байты той же длины, что секрет; любые k долей восстанавливают секрет,
 * k−1 долей не дают о нём никакой информации.
 */
object Shamir {
    private val exp = IntArray(512)
    private val log = IntArray(256)

    init {
        var x = 1
        for (i in 0 until 255) {
            exp[i] = x
            log[x] = i
            x = x xor (x shl 1) // умножение на генератор 3
            if (x and 0x100 != 0) x = x xor 0x11b
        }
        for (i in 255 until 512) exp[i] = exp[i - 255]
    }

    private fun mul(a: Int, b: Int): Int = if (a == 0 || b == 0) 0 else exp[log[a] + log[b]]
    private fun div(a: Int, b: Int): Int {
        require(b != 0)
        return if (a == 0) 0 else exp[(log[a] + 255 - log[b]) % 255]
    }

    fun split(secret: ByteArray, n: Int, k: Int, random: SecureRandom = SecureRandom()): Map<Int, ByteArray> {
        require(k in 1..n && n in 1..255)
        val shares = (1..n).associateWith { ByteArray(secret.size) }
        val coeffs = ByteArray(k - 1)
        for (pos in secret.indices) {
            random.nextBytes(coeffs)
            // Старший коэффициент не должен быть нулём, иначе степень многочлена падает.
            if (k > 1 && coeffs[k - 2].toInt() == 0) coeffs[k - 2] = 1
            for ((x, share) in shares) {
                // Схема Горнера: a0 + a1*x + ... + a(k-1)*x^(k-1)
                var y = 0
                for (c in coeffs.reversed()) y = mul(y xor (c.toInt() and 0xff), x)
                share[pos] = (y xor (secret[pos].toInt() and 0xff)).toByte()
            }
        }
        return shares
    }

    fun combine(shares: Map<Int, ByteArray>): ByteArray {
        require(shares.isNotEmpty())
        val size = shares.values.first().size
        require(shares.values.all { it.size == size }) { "shares differ in length" }
        val xs = shares.keys.toList()
        val out = ByteArray(size)
        for (pos in 0 until size) {
            var acc = 0
            for (xi in xs) {
                // Интерполяция Лагранжа в точке 0.
                var num = 1
                var den = 1
                for (xj in xs) if (xj != xi) {
                    num = mul(num, xj)
                    den = mul(den, xj xor xi)
                }
                acc = acc xor mul(shares.getValue(xi)[pos].toInt() and 0xff, div(num, den))
            }
            out[pos] = acc.toByte()
        }
        return out
    }
}
