package com.stayconnect.app.p2p

import com.stayconnect.app.crypto.Envelope
import com.stayconnect.app.crypto.Identity
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.security.SecureRandom

class P2pTest {
    private fun identity(): Identity = Identity.generate().let { (s, b) -> Identity.fromPrivate(s, b) }

    @Test
    fun shamirAnyKSharesRecoverSecret() {
        val secret = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val shares = Shamir.split(secret, 5, 3)
        val keys = shares.keys.toList()
        for (a in keys) for (b in keys) for (c in keys) {
            if (a < b && b < c) {
                assertArrayEquals(secret, Shamir.combine(mapOf(a to shares[a]!!, b to shares[b]!!, c to shares[c]!!)))
            }
        }
        assertFalse(secret.contentEquals(Shamir.combine(mapOf(1 to shares[1]!!, 2 to shares[2]!!))))
        assertArrayEquals(secret, Shamir.combine(Shamir.split(secret, 1, 1)))
    }

    @Test
    fun shamirResamplesZeroLeadingCoefficient() {
        val random = object : SecureRandom() {
            var calls = 0

            override fun nextBytes(bytes: ByteArray) {
                calls++
                bytes.fill(if (calls == 1) 0 else 1)
            }
        }

        Shamir.split(byteArrayOf(7), 2, 2, random)

        assertEquals(2, random.calls)
    }

    @Test
    fun varintAndFieldsRoundTrip() {
        val w = BinWriter().uv(0).uv(127).uv(128).uv(300).uv(Long.MAX_VALUE).i32(-5).u64(-1L).str("сеть")
        val r = BinReader(w.toByteArray())
        assertEquals(0L, r.uv()); assertEquals(127L, r.uv()); assertEquals(128L, r.uv()); assertEquals(300L, r.uv())
        assertEquals(Long.MAX_VALUE, r.uv()); assertEquals(-5, r.i32()); assertEquals(-1L, r.u64()); assertEquals("сеть", r.str(100))
        r.done()
    }

    @Test
    fun recordSignedAndTamperDetected() {
        val me = identity()
        val key = Envelope.newDataKey()
        val g = Guardian(identity().signPub, identity().boxPub, yggBytes("200:1::1"), 1)
        val rec = RecordBlock.build(me, uuidBytes("11111111-2222-3333-4444-555555555555"), 7, 2, 0, "Кафе", ByteArray(6) { it.toByte() },
            557_558_000, 376_173_000, 0, 0, 3, 1, listOf(g), key, PrivatePayload("pass1234", "у окна", ""))
        val back = RecordBlock.parse(rec.raw)
        assertEquals("Кафе", back.ssid)
        assertEquals("pass1234", back.decrypt(key).password)
        val tampered = rec.raw.copyOf().also { it[30] = (it[30].toInt() xor 1).toByte() }
        assertTrue(runCatching { RecordBlock.parse(tampered) }.isFailure)
    }

    @Test
    fun persistentNotaryNodeIsAdvertisedWithBothFlags() {
        val node = NodeRecord.build(identity(), yggBytes("202:1:2::3"), 7700, persistent = true, notary = true)

        assertTrue(node.persistent)
        assertTrue(node.notary)

        val parsed = NodeRecord.parse(node.raw)
        assertTrue(parsed.persistent)
        assertTrue(parsed.notary)
    }

    /** Векторы для межплатформенной проверки P2P-форматов. */
    @Test
    fun interopWithGo() {
        val dir = File(System.getProperty("user.dir"), "build").apply { mkdirs() }
        val (signSeed, boxPriv) = Identity.generate()
        val me = Identity.fromPrivate(signSeed, boxPriv)
        val (gSign, gBox) = Identity.generate()
        val guardian = Identity.fromPrivate(gSign, gBox)
        val key = Envelope.newDataKey()
        val id = uuidBytes("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee")
        val rec = RecordBlock.build(me, id, 42, 2, 0, "HomeNet", ByteArray(0), 1, -2, 0, 0, 2, 1,
            listOf(Guardian(guardian.signPub, guardian.boxPub, yggBytes("201:abcd::1"), 1)), key, PrivatePayload("secret!", "", ""))
        val share = ShareBlob.build(me, id, 1, 1, byteArrayOf(9, 8, 7), guardian.boxPub)
        val node = NodeRecord.build(me, yggBytes("202:1:2::3"), 7700, true)
        val tx = txRequest(me, TxType.PUBLISH, TxBody.publish(id, rec.cid, 42, 2, ByteArray(16) { 1 }))
        File(dir, "p2p-vector.json").writeText(
            """{"record":"${rec.raw.toHex()}","share":"${share.raw.toHex()}","node":"${node.raw.toHex()}","tx":"${tx.toHex()}",""" +
                """"guardianBoxPriv":"${gBox.toHex()}","guardianSignSeed":"${gSign.toHex()}","myBoxPriv":"${boxPriv.toHex()}","myBoxPub":"${me.boxPub.toHex()}"}"""
        )

        val fromGo = File(dir, "go-vector.json")
        if (!fromGo.exists()) return
        val v = Regex("\"(\\w+)\":\"([0-9a-f]*)\"").findAll(fromGo.readText()).associate { it.groupValues[1] to it.groupValues[2] }
        val goBoxPriv = v.getValue("recipientBoxPriv").hexToBytes()
        val recipient = Identity.fromPrivate(Identity.generate().first, goBoxPriv)
        val entry = LedgerEntry.parse(v.getValue("entry").hexToBytes(), v.getValue("notary").hexToBytes())
        assertEquals(TxType.REGISTER, entry.type)
        val opened = recipient.unwrapShare(v.getValue("wrapped").hexToBytes(), ShareBlob.info(v.getValue("recordId").hexToBytes(), 2))
        assertArrayEquals("from go".toByteArray(), opened)
    }

    /** Клиентский пересчёт журнала совпадает с балансами нотариуса. */
    @Test
    fun ledgerReplayMatchesNotary() {
        val f = File(System.getProperty("user.dir"), "build/go-ledger.json")
        if (!f.exists()) return
        val text = f.readText()
        fun str(k: String) = Regex("\"$k\":\"([0-9a-f]*)\"").find(text)!!.groupValues[1]
        fun num(k: String) = Regex("\"$k\":(-?\\d+)").find(text)!!.groupValues[1].toLong()
        val notary = str("notary").hexToBytes()
        val entries = Regex("\"([0-9a-f]{100,})\"").findAll(text.substringAfter("\"entries\":[").substringBefore("]"))
            .map { LedgerEntry.parse(it.groupValues[1].hexToBytes(), notary) }.toList()
        var prev = ByteArray(32)
        for (e in entries) {
            assertArrayEquals("hash chain at ${e.seq}", prev, e.prev)
            prev = e.hash
        }
        val info = NotaryInfo(notary, 10, 5, 2, 20, 3600_000, 86_400_000, 2)
        val state = LedgerState.replay(entries, info)
        assertEquals(num("balPub"), state.balance(str("pub")))
        assertEquals(num("balVerifier"), state.balance(str("verifier")))
        assertEquals(num("balBuyer"), state.balance(str("buyer")))
        assertEquals(MarketState.CONFIRMED, state.state(str("record")))
        assertTrue(state.purchases.containsKey(str("record") to str("buyer")))
    }
}
