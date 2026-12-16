package com.stayconnect.app.p2p

import com.stayconnect.app.crypto.Envelope
import com.stayconnect.app.crypto.Identity
import com.stayconnect.app.crypto.sha256
import com.google.crypto.tink.subtle.Random
import com.google.crypto.tink.subtle.X25519
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/*
 * Распределённая администрация и доступ по ключам:
 *  - ADMIN_KEYS — ключ группы администраторов (seed64 = Ed25519 ‖ X25519), конверты участникам, «сейф» группы;
 *  - LIB_KEYS   — ключ базы знаний: конверты читателям, сейф обновляется;
 *  - NOTARY_NODES — узлы, которые ведут журнал.
 * Действия администрации подписаны ключом группы: видно, что это администратор, но не кто именно.
 */

object DistTx {
    const val ADMIN_KEYS = 9
    const val LIB_KEYS = 10
    const val NOTARY_NODES = 11

    fun info(tag: String, epoch: Int): ByteArray = BinWriter().fixed(tag.toByteArray()).u32(epoch.toLong()).toByteArray()

    class AdminKeys(val epoch: Int, val sign: ByteArray, val box: ByteArray, val envelopes: List<ByteArray>, val vault: ByteArray,
                    val members: List<String>? = null)

    /**
     * commitments — скрытые отпечатки состава (узлы проверяют, что убрать можно только себя, но не видят ключей);
     * leave — уход: ключ ‖ секрет отпечатка ‖ подпись.
     */
    fun adminKeys(epoch: Int, sign: ByteArray, box: ByteArray, envelopes: List<ByteArray>, vault: ByteArray, proof: ByteArray,
                  commitments: List<ByteArray>, leave: ByteArray = ByteArray(0)) =
        BinWriter().u32(epoch.toLong()).fixed(sign).fixed(box).uv(envelopes.size.toLong())
            .apply { envelopes.forEach { bytes(it) } }.bytes(vault).bytes(Random.randBytes(16)).bytes(proof)
            .uv(commitments.size.toLong()).apply { commitments.forEach { fixed(it) } }.bytes(leave).toByteArray()

    fun commitment(adminHex: String, secret: ByteArray): ByteArray = sha256("SCADMC1".toByteArray() + adminHex.hexToBytes() + secret)

    fun leaveMessage(epoch: Int) = "SCLEAVE1".toByteArray() + BinWriter().u32(epoch.toLong()).toByteArray()

    fun parseAdminKeys(b: ByteArray): AdminKeys {
        val r = BinReader(b)
        val epoch = r.u32().toInt()
        val sign = r.fixed(32)
        val box = r.fixed(32)
        val envs = (0 until r.uv().toInt().coerceAtMost(256)).map { r.bytes(256) }
        val vault = r.bytes(64 * 1024)
        r.bytes(64); r.bytes(96)
        val members = if (r.hasMore()) (0 until r.uv().toInt().coerceAtMost(256)).map { r.fixed(32).toHex() } else null
        return AdminKeys(epoch, sign, box, envs, vault, members)
    }

    class LibKeys(val epoch: Int, val box: ByteArray, val envelopes: List<ByteArray>, val vault: ByteArray)

    fun libKeys(epoch: Int, box: ByteArray, envelopes: List<ByteArray>, vault: ByteArray) =
        BinWriter().u32(epoch.toLong()).fixed(box).uv(envelopes.size.toLong())
            .apply { envelopes.forEach { bytes(it) } }.bytes(vault).bytes(Random.randBytes(16)).toByteArray()

    fun parseLibKeys(b: ByteArray): LibKeys {
        val r = BinReader(b)
        val epoch = r.u32().toInt()
        val box = r.fixed(32)
        val envs = (0 until r.uv().toInt().coerceAtMost(4096)).map { r.bytes(4096) }
        return LibKeys(epoch, box, envs, r.bytes(256 * 1024))
    }

    data class NotaryNode(val id: String, val http: String, val raft: String, val sign: String)

    fun notaryNodes(nodes: List<NotaryNode>) = BinWriter().uv(nodes.size.toLong())
        .apply { nodes.forEach { str(it.id).str(it.http).str(it.raft).fixed(it.sign.hexToBytes()) } }
        .bytes(Random.randBytes(16)).toByteArray()

    fun parseNotaryNodes(b: ByteArray): List<NotaryNode> {
        val r = BinReader(b)
        return (0 until r.uv().toInt().coerceAtMost(15)).map { NotaryNode(r.str(64), r.str(256), r.str(256), r.fixed(32).toHex()) }
    }

    fun genesisMessage(sign: ByteArray, box: ByteArray) = "SCGEN1".toByteArray() + sign + box
}

/**
 * Содержимое сейфа группы: состав администрации, все ключи базы знаний, читатели и секреты отпечатков
 * администраторов (по ним в журнале лежат скрытые отпечатки вместо ключей). Видно только администраторам.
 */
data class Vault(
    val admins: List<String>, val libSecrets: Map<Int, ByteArray>, val readers: List<String>,
    val secrets: Map<String, ByteArray> = emptyMap(),
) {
    fun encode(): ByteArray = BinWriter()
        .uv(admins.size.toLong()).apply { admins.forEach { fixed(it.hexToBytes()) } }
        .let { libPayload(libSecrets, it) }
        .uv(readers.size.toLong()).apply { readers.forEach { fixed(it.hexToBytes()) } }
        .uv(secrets.size.toLong()).apply { secrets.forEach { (k, r) -> fixed(k.hexToBytes()).fixed(r) } }.toByteArray()

    /** Секрет администратора: из сейфа или новый (для только что назначенного). */
    fun secretFor(admin: String): ByteArray = secrets[admin] ?: Random.randBytes(32)

    companion object {
        fun decode(b: ByteArray): Vault {
            val r = BinReader(b)
            val admins = (0 until r.uv().toInt()).map { r.fixed(32).toHex() }
            val lib = readLib(r)
            val readers = (0 until r.uv().toInt()).map { r.fixed(32).toHex() }
            val secrets = if (r.hasMore()) (0 until r.uv().toInt()).associate { r.fixed(32).toHex() to r.fixed(32) } else emptyMap()
            return Vault(admins, lib, readers, secrets)
        }

        fun libPayload(secrets: Map<Int, ByteArray>, w: BinWriter = BinWriter()): BinWriter =
            w.uv(secrets.size.toLong()).apply { secrets.toSortedMap().forEach { (e, s) -> u32(e.toLong()).fixed(s) } }

        fun readLib(r: BinReader): Map<Int, ByteArray> = (0 until r.uv().toInt()).associate { r.u32().toInt() to r.fixed(32) }
    }
}

/** Что известно из журнала: текущие ключи группы и базы знаний, нотариусы, ключи шифрования участников. */
class DistState(
    val groupEpoch: Int,
    val groupSign: ByteArray?,
    val groupBox: ByteArray?,
    val adminKeys: DistTx.AdminKeys?,
    val vault: Pair<ByteArray, Int>?, // последний сейф и эпоха группы, к которой он обращён
    val libEpoch: Int,
    val libBox: ByteArray?,
    val libKeys: List<DistTx.LibKeys>,
    val notaryNodes: List<DistTx.NotaryNode>,
    val legacyAdmins: Set<String>,
    val boxKeys: Map<String, ByteArray>,
    val active: Set<String>,
    /** Обычный доступ (полный каталог): купили за баллы или выдал администратор. */
    val members: Set<String> = emptySet(),
    /** Из них доступ куплен за баллы — администратор не может его отобрать. */
    val boughtMembers: Set<String> = emptySet(),
) {
    val hasGroup get() = groupSign != null

    companion object {
        fun from(history: List<LedgerEntry>): DistState {
            var groupEpoch = 0
            var gSign: ByteArray? = null
            var gBox: ByteArray? = null
            var ak: DistTx.AdminKeys? = null
            var vault: Pair<ByteArray, Int>? = null
            var libEpoch = 0
            var libBox: ByteArray? = null
            val libKeys = mutableListOf<DistTx.LibKeys>()
            var nodes = emptyList<DistTx.NotaryNode>()
            val legacy = LinkedHashSet<String>()
            val boxKeys = HashMap<String, ByteArray>()
            val deviceOwner = HashMap<String, String>()
            val active = HashSet<String>()
            val members = LinkedHashSet<String>()
            val bought = LinkedHashSet<String>()
            for (e in history) runCatching {
                val actor = e.actor.toHex()
                when (e.type) {
                    TxType.REGISTER -> {
                        val reg = TxBody.parseRegister(e.body)
                        boxKeys[actor] = reg.box
                        deviceOwner.put(reg.deviceHash.toHex(), actor)?.let { active.remove(it) }
                        active += actor
                    }
                    TxType.ADMIN -> {
                        val a = TxBody.parseAdmin(e.body)
                        if (a.add) legacy += a.target.toHex() else legacy -= a.target.toHex()
                    }
                    DistTx.ADMIN_KEYS -> {
                        val k = DistTx.parseAdminKeys(e.body)
                        groupEpoch = k.epoch; gSign = k.sign; gBox = k.box; ak = k
                        vault = k.vault to k.epoch
                    }
                    DistTx.LIB_KEYS -> {
                        val k = DistTx.parseLibKeys(e.body)
                        libEpoch = k.epoch; libBox = k.box
                        libKeys += k
                        vault = k.vault to groupEpoch
                    }
                    DistTx.NOTARY_NODES -> nodes = DistTx.parseNotaryNodes(e.body)
                    TxType.MEMBER_BUY -> {
                        // bytes nonce [K32 получатель]: доступ себе или в подарок другому участнику.
                        val r = BinReader(e.body)
                        r.bytes(64)
                        val target = if (r.hasMore()) r.fixed(32).toHex() else actor
                        members += target
                        bought += target // куплен — администратор отобрать не может
                    }
                    TxType.MEMBER_SET -> {
                        val r = BinReader(e.body)
                        val target = r.fixed(32).toHex()
                        // Купленный доступ снять нельзя (сервер такую запись отклоняет).
                        if (r.u8() == 1) members += target else if (target !in bought) members -= target
                    }
                }
            }
            return DistState(groupEpoch, gSign, gBox, ak, vault, libEpoch, libBox, libKeys, nodes, legacy, boxKeys, active, members, bought)
        }
    }
}

/** Подписанные объекты сети: база знаний SCK2, личные записи SCV1, доступы SCG1. */
class NetObject(val magic: String, val id: ByteArray, val signer: ByteArray, val version: Long, val libEpoch: Int, val sealed: ByteArray, val raw: ByteArray) {
    val cid: ByteArray by lazy { sha256(raw) }

    companion object {
        val MAGICS = setOf("SCK2", "SCV1", "SCG1", "SCM1")

        fun parse(raw: ByteArray): NetObject {
            if (raw.size > MAX_BLOCK) throw BinException("block too big")
            val r = BinReader(raw)
            val magic = String(r.fixed(4))
            if (magic !in MAGICS) throw BinException("unknown object $magic")
            val id = r.fixed(16)
            val signer = r.fixed(32)
            val version = r.u64()
            val libEpoch = if (magic == "SCK2") r.u32().toInt() else 0
            val sealedLimit = when (magic) {
                "SCK2" -> 64 * 1024
                "SCV1" -> 16 * 1024
                "SCG1" -> 2 * 1024
                "SCM1" -> 8 * 1024
                else -> throw BinException("unknown object $magic")
            }
            val sealed = r.bytes(sealedLimit)
            val signed = r.pos
            val sig = r.fixed(64)
            r.done()
            if (!ed25519Verify(signer, r.slice(0, signed), sig)) throw BinException("bad object signature")
            return NetObject(magic, id, signer, version, libEpoch, sealed, raw)
        }

        fun build(me: Identity, magic: String, id: ByteArray, version: Long, sealed: ByteArray, libEpoch: Int = 0): NetObject {
            val w = BinWriter().fixed(magic.toByteArray()).fixed(id).fixed(me.signPub).u64(version)
            if (magic == "SCK2") w.u32(libEpoch.toLong())
            w.bytes(sealed)
            val body = w.toByteArray()
            return parse(body + me.sign(body))
        }

        // --- База знаний ---
        fun libInfo(id: ByteArray) = "SCK2".toByteArray() + id

        fun library(me: Identity, id: ByteArray, version: Long, libEpoch: Int, libBox: ByteArray, json: ByteArray) =
            build(me, "SCK2", id, version, Envelope.wrapShare(json, libBox, libInfo(id)), libEpoch)

        // --- Личные записи и доступы ---
        fun recordAad(id: ByteArray, owner: ByteArray) = "SCV1".toByteArray() + id + owner

        fun record(me: Identity, id: ByteArray, version: Long, dataKey: ByteArray, payload: ByteArray): NetObject {
            val (nonce, ct) = Envelope.encrypt(dataKey, payload, recordAad(id, me.signPub))
            return build(me, "SCV1", id, version, nonce + ct)
        }

        /** id доступа: из ключа записи и получателя — посторонний не свяжет доступ с человеком. */
        fun grantId(dataKey: ByteArray, recipientSign: ByteArray): ByteArray =
            Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(dataKey, "HmacSHA256")) }.doFinal("SCG1".toByteArray() + recipientSign).copyOf(16)

        fun grant(me: Identity, recordId: ByteArray, dataKey: ByteArray, recipientSign: ByteArray, recipientBox: ByteArray, active: Boolean, version: Long): NetObject {
            val gid = grantId(dataKey, recipientSign)
            val payload = BinWriter().fixed(recordId).fixed(dataKey).u8(if (active) 1 else 0).toByteArray()
            return build(me, "SCG1", gid, version, Envelope.wrapShare(payload, recipientBox, "SCG1".toByteArray() + gid))
        }

        private const val MAX_BLOCK = 64 * 1024 + 256
    }
}

/** Ключи, найденные в журнале этим телефоном: группы (если он администратор) и базы знаний (если читатель). */
data class MyKeys(val groupEpoch: Int, val groupSeed: ByteArray?, val vault: Vault?, val libSecrets: Map<Int, ByteArray>, val inAdminList: Boolean = false) {
    // Администратор: мой ключ в распределённом списке (записи ADMIN в журнале) либо есть групповой seed.
    val isAdmin get() = inAdminList || groupSeed != null
    val isReader get() = libSecrets.isNotEmpty()
    fun groupIdentity(): Identity? = groupSeed?.let { Identity.fromPrivate(it.copyOfRange(0, 32), it.copyOfRange(32, 64)) }

    companion object {
        val NONE = MyKeys(0, null, null, emptyMap())

        /** Пробует открыть конверты своим ключом: администратор ли я, какие ключи базы знаний мне выданы. */
        fun discover(st: DistState, me: Identity): MyKeys {
            var seed: ByteArray? = null
            st.adminKeys?.let { k ->
                val info = DistTx.info("SCADM1", k.epoch)
                seed = k.envelopes.firstNotNullOfOrNull { env -> runCatching { me.unwrapShare(env, info) }.getOrNull()?.takeIf { it.size == 64 } }
            }
            var vault: Vault? = null
            val s = seed
            if (s != null) {
                val (raw, epoch) = st.vault ?: (null to 0)
                if (raw != null) vault = runCatching {
                    val gBox = s.copyOfRange(32, 64)
                    Vault.decode(Envelope.unwrapShare(gBox, X25519.publicFromPrivate(gBox), raw, DistTx.info("SCVLT1", epoch)))
                }.getOrNull()
            }
            val lib = HashMap<Int, ByteArray>()
            vault?.libSecrets?.let(lib::putAll)
            for (k in st.libKeys.asReversed()) {
                val info = DistTx.info("SCLIB1", k.epoch)
                val got = k.envelopes.firstNotNullOfOrNull { env -> runCatching { Vault.readLib(BinReader(me.unwrapShare(env, info))) }.getOrNull() }
                if (got != null) {
                    lib.putAll(got)
                    break
                }
            }
            val inList = st.legacyAdmins.contains(me.signPub.toHex())
            return MyKeys(st.groupEpoch, seed, vault, lib, inList)
        }
    }
}

/** Новый ключ группы или базы знаний. */
object KeyGen {
    fun groupSeed(): ByteArray = Random.randBytes(32) + X25519.generatePrivateKey()
    fun libSecret(): ByteArray = X25519.generatePrivateKey()
    fun boxOf(secret: ByteArray): ByteArray = X25519.publicFromPrivate(secret)
}
