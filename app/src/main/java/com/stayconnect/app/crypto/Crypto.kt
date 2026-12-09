package com.stayconnect.app.crypto

import com.google.crypto.tink.subtle.Ed25519Sign
import com.google.crypto.tink.subtle.Ed25519Verify
import com.google.crypto.tink.subtle.Hkdf
import com.google.crypto.tink.subtle.Random
import com.google.crypto.tink.subtle.X25519
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

object B64 {
    fun enc(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    fun dec(s: String): ByteArray = Base64.getUrlDecoder().decode(s)
}

fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

fun ByteArray.hex(): String = joinToString("") { "%02x".format(it) }

/** Сообщение, которое подписывается в каждом запросе к серверу (см. server/crypto.go). */
fun requestMessage(method: String, uri: String, timeMs: Long, nonce: String, body: ByteArray): ByteArray =
    "SC1\n$method\n$uri\n$timeMs\n$nonce\n${sha256(body).hex()}".toByteArray()

/** Короткий отпечаток ключа для сверки глазами: «a1b2 c3d4 e5f6». */
fun fingerprint(key: String): String =
    sha256(B64.dec(key)).copyOf(6).hex().chunked(4).joinToString(" ")

/**
 * Личность пользователя: ключ подписи Ed25519 (им подписываются записи и запросы к серверу)
 * и ключ шифрования X25519 (им расшифровываются выданные доступы).
 */
class Identity(
    private val signPriv: ByteArray,
    val signPub: ByteArray,
    private val boxPriv: ByteArray,
    val boxPub: ByteArray,
) {
    val id: String = B64.enc(signPub)
    val boxId: String = B64.enc(boxPub)

    fun sign(message: ByteArray): ByteArray = Ed25519Sign(signPriv).sign(message)

    fun unwrapKey(wrapped: ByteArray, recordId: String): ByteArray =
        Envelope.unwrap(boxPriv, boxPub, wrapped, recordId)

    /** Открывает долю ключа, завёрнутую для этого узла (хранителя или покупателя). */
    fun unwrapShare(wrapped: ByteArray, info: ByteArray): ByteArray =
        Envelope.unwrapShare(boxPriv, boxPub, wrapped, info)

    companion object {
        fun generate(): Pair<ByteArray, ByteArray> {
            val kp = Ed25519Sign.KeyPair.newKeyPair()
            return kp.privateKey to X25519.generatePrivateKey()
        }

        fun fromPrivate(signPriv: ByteArray, boxPriv: ByteArray): Identity {
            val signPub = Ed25519Sign.KeyPair.newKeyPairFromSeed(signPriv).publicKey
            return Identity(signPriv, signPub, boxPriv, X25519.publicFromPrivate(boxPriv))
        }
    }
}

/**
 * Формат записи на сервере:
 *  ciphertext = AES-256-GCM(dataKey, payload, aad = "SCREC1\n{id}\n{owner}")
 *  signature  = Ed25519(owner, "SCREC1\n{id}\n{owner}\n" || nonce || ciphertext)
 *  wrappedKey = ephPub(32) || nonce(12) || AES-GCM(HKDF(X25519(eph, recipient)), dataKey)
 * Сервер видит только шифротекст; доступ = наличие у получателя wrappedKey.
 */
object Envelope {
    private const val WRAP_INFO = "stayconnect wrap v1"

    fun recordAad(id: String, owner: String) = "SCREC1\n$id\n$owner".toByteArray()

    fun recordSigMessage(id: String, owner: String, nonce: ByteArray, ciphertext: ByteArray) =
        "SCREC1\n$id\n$owner\n".toByteArray() + nonce + ciphertext

    fun newDataKey(): ByteArray = Random.randBytes(32)

    fun encrypt(key: ByteArray, plaintext: ByteArray, aad: ByteArray): Pair<ByteArray, ByteArray> {
        val nonce = Random.randBytes(12)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD(aad)
        return nonce to cipher.doFinal(plaintext)
    }

    fun decrypt(key: ByteArray, nonce: ByteArray, ciphertext: ByteArray, aad: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD(aad)
        return cipher.doFinal(ciphertext)
    }

    private fun wrapAad(recordId: String, recipientBox: ByteArray) =
        "SCWRAP1\n$recordId\n${B64.enc(recipientBox)}".toByteArray()

    fun wrap(dataKey: ByteArray, recipientBox: ByteArray, recordId: String): ByteArray {
        val ephPriv = X25519.generatePrivateKey()
        val ephPub = X25519.publicFromPrivate(ephPriv)
        val shared = X25519.computeSharedSecret(ephPriv, recipientBox)
        val k = Hkdf.computeHkdf("HMACSHA256", shared, ephPub + recipientBox, WRAP_INFO.toByteArray(), 32)
        val (nonce, ct) = encrypt(k, dataKey, wrapAad(recordId, recipientBox))
        return ephPub + nonce + ct
    }

    fun unwrap(boxPriv: ByteArray, boxPub: ByteArray, wrapped: ByteArray, recordId: String): ByteArray {
        if (wrapped.size < 32 + 12 + 16) throw GeneralSecurityException("wrapped key too short")
        val ephPub = wrapped.copyOfRange(0, 32)
        val nonce = wrapped.copyOfRange(32, 44)
        val shared = X25519.computeSharedSecret(boxPriv, ephPub)
        val k = Hkdf.computeHkdf("HMACSHA256", shared, ephPub + boxPub, WRAP_INFO.toByteArray(), 32)
        return decrypt(k, nonce, wrapped.copyOfRange(44, wrapped.size), wrapAad(recordId, boxPub))
    }

    private const val SHARE_INFO = "stayconnect share v1"

    /** Формат обёртки долей из docs/PROTOCOL.md (совместим с server/wrap.go). */
    fun wrapShare(m: ByteArray, recipientBox: ByteArray, info: ByteArray): ByteArray {
        val ephPriv = X25519.generatePrivateKey()
        val ephPub = X25519.publicFromPrivate(ephPriv)
        val shared = X25519.computeSharedSecret(ephPriv, recipientBox)
        val k = Hkdf.computeHkdf("HMACSHA256", shared, ephPub + recipientBox, SHARE_INFO.toByteArray() + info, 32)
        val (nonce, ct) = encrypt(k, m, info)
        return ephPub + nonce + ct
    }

    fun unwrapShare(boxPriv: ByteArray, boxPub: ByteArray, wrapped: ByteArray, info: ByteArray): ByteArray {
        if (wrapped.size < 32 + 12 + 16) throw GeneralSecurityException("wrapped share too short")
        val ephPub = wrapped.copyOfRange(0, 32)
        val shared = X25519.computeSharedSecret(boxPriv, ephPub)
        val k = Hkdf.computeHkdf("HMACSHA256", shared, ephPub + boxPub, SHARE_INFO.toByteArray() + info, 32)
        return decrypt(k, wrapped.copyOfRange(32, 44), wrapped.copyOfRange(44, wrapped.size), info)
    }

    fun verify(ownerKey: String, message: ByteArray, signature: ByteArray): Boolean = try {
        Ed25519Verify(B64.dec(ownerKey)).verify(signature, message)
        true
    } catch (e: GeneralSecurityException) {
        false
    } catch (e: IllegalArgumentException) {
        false
    }
}
