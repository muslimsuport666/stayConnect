package com.stayconnect.app.crypto

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class CryptoTest {
    private fun newIdentity(): Identity {
        val (s, b) = Identity.generate()
        return Identity.fromPrivate(s, b)
    }

    @Test
    fun recordEncryptSignAndGrantRoundTrip() {
        val owner = newIdentity()
        val friend = newIdentity()
        val stranger = newIdentity()
        val id = "11111111-2222-3333-4444-555555555555"
        val key = Envelope.newDataKey()
        val (nonce, ct) = Envelope.encrypt(key, "secret".toByteArray(), Envelope.recordAad(id, owner.id))
        val sig = owner.sign(Envelope.recordSigMessage(id, owner.id, nonce, ct))

        assertTrue(Envelope.verify(owner.id, Envelope.recordSigMessage(id, owner.id, nonce, ct), sig))
        assertFalse(Envelope.verify(stranger.id, Envelope.recordSigMessage(id, owner.id, nonce, ct), sig))
        ct[0] = (ct[0].toInt() xor 1).toByte()
        assertFalse(Envelope.verify(owner.id, Envelope.recordSigMessage(id, owner.id, nonce, ct), sig))
        ct[0] = (ct[0].toInt() xor 1).toByte()

        val wrapped = Envelope.wrap(key, friend.boxPub, id)
        val unwrapped = friend.unwrapKey(wrapped, id)
        assertArrayEquals(key, unwrapped)
        assertArrayEquals("secret".toByteArray(), Envelope.decrypt(unwrapped, nonce, ct, Envelope.recordAad(id, owner.id)))

        // Ключ, завёрнутый для друга, не открывается чужим ключом и не подходит к другой записи.
        assertTrue(runCatching { stranger.unwrapKey(wrapped, id) }.isFailure)
        assertTrue(runCatching { friend.unwrapKey(wrapped, "other-record-id") }.isFailure)
    }

    @Test
    fun identityRestoresFromPrivateKeys() {
        val (s, b) = Identity.generate()
        val a = Identity.fromPrivate(s, b)
        val c = Identity.fromPrivate(s, b)
        assertTrue(a.id == c.id && a.boxId == c.boxId)
    }

    /** Пишет тестовый вектор, который проверяет Go-сервер (server/interop_test.go). */
    @Test
    fun writeInteropVector() {
        val me = newIdentity()
        val body = """{"boxKey":"${me.boxId}","name":"тест"}""".toByteArray()
        val ts = 1_700_000_000_000L
        val nonce = "AAAAAAAAAAAAAAAAAAAAAA"
        val reqSig = me.sign(requestMessage("PUT", "/v1/records/abc-12345?x=1", ts, nonce, body))
        val id = "abc-12345"
        val (rn, rct) = Envelope.encrypt(Envelope.newDataKey(), "x".toByteArray(), Envelope.recordAad(id, me.id))
        val recSig = me.sign(Envelope.recordSigMessage(id, me.id, rn, rct))
        val out = File(System.getProperty("user.dir"), "build/interop-vector.json")
        out.parentFile?.mkdirs()
        out.writeText(
            """{"key":"${me.id}","ts":$ts,"nonce":"$nonce","body":"${B64.enc(body)}","reqSig":"${B64.enc(reqSig)}",""" +
                """"recId":"$id","recNonce":"${B64.enc(rn)}","recCt":"${B64.enc(rct)}","recSig":"${B64.enc(recSig)}"}"""
        )
    }
}
