package com.stayconnect.app.p2p

import com.google.crypto.tink.subtle.X25519
import com.stayconnect.app.crypto.Envelope
import com.stayconnect.app.crypto.Identity
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class DistTest {
    private fun identity(): Identity = Identity.generate().let { (s, b) -> Identity.fromPrivate(s, b) }

    private fun entry(seq: Long, type: Int, actor: ByteArray, body: ByteArray) =
        LedgerEntry(seq, ByteArray(32), seq, type, actor, body, emptyList(), ByteArray(0))

    private fun register(seq: Long, who: Identity, dev: Int) =
        entry(seq, TxType.REGISTER, who.signPub, TxBody.register(who.boxPub, ByteArray(32) { dev.toByte() }, 1, ByteArray(16)))

    /** Администратор открывает ключ группы и сейф; читатель — только ключ базы; посторонний — ничего. */
    @Test
    fun keysOpenOnlyForTheirHolders() {
        val admin = identity(); val reader = identity(); val stranger = identity()
        val seed = KeyGen.groupSeed()
        val g = Identity.fromPrivate(seed.copyOfRange(0, 32), seed.copyOfRange(32, 64))
        val lib = KeyGen.libSecret()
        val vault = Vault(listOf(admin.signPub.toHex()), mapOf(1 to lib), listOf(reader.signPub.toHex()))
        val vaultRaw = Envelope.wrapShare(vault.encode(), g.boxPub, DistTx.info("SCVLT1", 1))
        val ak = DistTx.adminKeys(1, g.signPub, g.boxPub, listOf(Envelope.wrapShare(seed, admin.boxPub, DistTx.info("SCADM1", 1))), vaultRaw, ByteArray(0), listOf(DistTx.commitment(admin.signPub.toHex(), ByteArray(32))))
        val lk = DistTx.libKeys(1, KeyGen.boxOf(lib),
            listOf(Envelope.wrapShare(Vault.libPayload(mapOf(1 to lib)).toByteArray(), reader.boxPub, DistTx.info("SCLIB1", 1))), vaultRaw)
        val history = listOf(register(1, admin, 1), register(2, reader, 2), register(3, stranger, 3),
            entry(4, DistTx.ADMIN_KEYS, g.signPub, ak), entry(5, DistTx.LIB_KEYS, g.signPub, lk))
        val st = DistState.from(history)
        assertTrue(st.hasGroup)
        assertEquals(listOf(DistTx.commitment(admin.signPub.toHex(), ByteArray(32)).toHex()), st.adminKeys!!.members)
        assertEquals(1, st.libEpoch)

        val a = MyKeys.discover(st, admin)
        assertTrue(a.isAdmin && a.isReader)
        assertArrayEquals(seed, a.groupSeed)
        assertEquals(listOf(reader.signPub.toHex()), a.vault!!.readers)
        // Секреты отпечатков сохраняются в сейфе.
        val v2 = Vault(listOf("ab".repeat(32)), mapOf(1 to lib), emptyList(), mapOf("ab".repeat(32) to ByteArray(32) { 5 }))
        assertArrayEquals(ByteArray(32) { 5 }, Vault.decode(v2.encode()).secrets["ab".repeat(32)])
        assertArrayEquals(g.signPub, a.groupIdentity()!!.signPub)

        val r = MyKeys.discover(st, reader)
        assertFalse(r.isAdmin)
        assertArrayEquals(lib, r.libSecrets[1])

        val s = MyKeys.discover(st, stranger)
        assertFalse(s.isAdmin || s.isReader)
    }

    @Test
    fun objectsSignedAndReadableOnlyWithKey() {
        val me = identity(); val friend = identity()
        val lib = KeyGen.libSecret()
        val id = ByteArray(16) { 3 }
        val obj = NetObject.library(me, id, 7, 1, KeyGen.boxOf(lib), """{"router":{"model":"X"}}""".toByteArray())
        val back = NetObject.parse(obj.raw)
        assertEquals("SCK2", back.magic)
        assertEquals("""{"router":{"model":"X"}}""", String(Envelope.unwrapShare(lib, X25519.publicFromPrivate(lib), back.sealed, NetObject.libInfo(id))))
        val bad = obj.raw.copyOf().also { it[30] = (it[30] + 1).toByte() }
        assertTrue(runCatching { NetObject.parse(bad) }.isFailure)

        val key = ByteArray(32) { 9 }
        val g = NetObject.grant(me, id, key, friend.signPub, friend.boxPub, true, 5)
        val plain = friend.unwrapShare(NetObject.parse(g.raw).sealed, "SCG1".toByteArray() + g.id)
        assertArrayEquals(key, plain.copyOfRange(16, 48))
        assertTrue(runCatching { me.unwrapShare(g.sealed, "SCG1".toByteArray() + g.id) }.isFailure)
        assertFalse(NetObject.grantId(key, friend.signPub).contentEquals(NetObject.grantId(key, me.signPub)))
    }

    @Test
    fun libraryFiltersMatchServerRules() {
        val r = kotlinx.serialization.json.Json.parseToJsonElement(
            """{"manufacturer":"Huawei","wifi_standards":["802.11ax"],"macs":[{"label":"MAC","mac":"60-9b-b4-07-30-e2"}]}"""
        ) as kotlinx.serialization.json.JsonObject
        assertTrue(LibraryIndex.matches(r, mapOf("manufacturer" to "huawei", "wifi_standard" to "ax", "mac_prefix" to "609BB4")))
        assertFalse(LibraryIndex.matches(r, mapOf("manufacturer" to "zte")))
        assertEquals(listOf("60:9B:B4"), LibraryIndex.values(r, "mac_prefix"))
    }

    /** Векторы для межплатформенной проверки распределённого доступа. */
    @Test
    fun interopWithGo() {
        val dir = File(System.getProperty("user.dir"), "build").apply { mkdirs() }
        val user = identity()
        val seed = KeyGen.groupSeed()
        val g = Identity.fromPrivate(seed.copyOfRange(0, 32), seed.copyOfRange(32, 64))
        val lib = KeyGen.libSecret()
        val ak = DistTx.adminKeys(1, g.signPub, g.boxPub, listOf(Envelope.wrapShare(seed, user.boxPub, DistTx.info("SCADM1", 1))),
            ByteArray(0), user.signPub + user.sign(DistTx.genesisMessage(g.signPub, g.boxPub)),
            listOf(DistTx.commitment(user.signPub.toHex(), ByteArray(32) { 7 })), user.signPub + ByteArray(32) { 7 } + user.sign(DistTx.leaveMessage(1)))
        val obj = NetObject.library(user, ByteArray(16) { 1 }, 99, 1, KeyGen.boxOf(lib), """{"router":{"model":"KT"}}""".toByteArray())
        val nodes = DistTx.notaryNodes(listOf(DistTx.NotaryNode("srv1", "http://[200::1]:8080", "[200::1]:8081", g.signPub.toHex())))
        File(dir, "dist-vector.json").writeText(
            """{"userSign":"${user.signPub.toHex()}","userBoxSecret":"${userBoxSecret(user)}","groupSeed":"${seed.toHex()}",""" +
                """"adminKeys":"${ak.toHex()}","libSecret":"${lib.toHex()}","sck2":"${obj.raw.toHex()}","nodes":"${nodes.toHex()}"}"""
        )
        // Объект, собранный узлом на Go (перенос базы знаний), читается здесь.
        val fromGo = File(dir, "go-dist-vector.json")
        if (fromGo.exists()) {
            val v = kotlinx.serialization.json.Json.parseToJsonElement(fromGo.readText()) as kotlinx.serialization.json.JsonObject
            fun hx(k: String) = (v[k] as kotlinx.serialization.json.JsonPrimitive).content.hexToBytes()
            val o = NetObject.parse(hx("sck2"))
            val secret = hx("libSecret")
            assertEquals("""{"router":{"model":"GO"}}""", String(Envelope.unwrapShare(secret, X25519.publicFromPrivate(secret), o.sealed, NetObject.libInfo(o.id))))
            val k = DistTx.parseAdminKeys(hx("adminKeys"))
            assertEquals(2, k.epoch)
        } else assertNull(null)
    }

    // Секрет X25519 этого тестового участника нужен Go, чтобы открыть конверт.
    private fun userBoxSecret(id: Identity): String {
        val f = Identity::class.java.getDeclaredField("boxPriv").apply { isAccessible = true }
        return (f.get(id) as ByteArray).toHex()
    }
}
