package com.stayconnect.app.p2p

import com.google.crypto.tink.subtle.Ed25519Sign
import com.google.crypto.tink.subtle.X25519
import com.stayconnect.app.crypto.Envelope
import com.stayconnect.app.crypto.Identity
import com.stayconnect.app.crypto.sha256
import java.net.Inet6Address
import java.net.InetAddress
import java.nio.ByteBuffer
import java.util.UUID

/** Форматы из docs/PROTOCOL.md. Всё, что пришло из сети, проверяется по подписи при разборе. */

fun ed25519Verify(pub: ByteArray, msg: ByteArray, sig: ByteArray): Boolean =
    Envelope.verify(com.stayconnect.app.crypto.B64.enc(pub), msg, sig)

fun uuidBytes(uuid: String): ByteArray {
    val u = UUID.fromString(uuid)
    return ByteBuffer.allocate(16).putLong(u.mostSignificantBits).putLong(u.leastSignificantBits).array()
}

fun uuidFromBytes(b: ByteArray): String {
    val bb = ByteBuffer.wrap(b)
    return UUID(bb.long, bb.long).toString()
}

fun yggText(addr: ByteArray): String = (InetAddress.getByAddress(addr) as Inet6Address).hostAddress!!.substringBefore('%')

fun yggBytes(text: String): ByteArray = InetAddress.getByName(text).address.also {
    require(it.size == 16 && (it[0].toInt() and 0xfe) == 0x02) { "not a Yggdrasil address: $text" }
}

data class Guardian(val sign: ByteArray, val box: ByteArray, val ygg: ByteArray, val index: Int)

class PrivatePayload(val password: String, val note: String, val camera: String) {
    fun encode(): ByteArray = BinWriter().fixed("SCP1".toByteArray()).str(password).str(note).str(camera).toByteArray()

    companion object {
        fun parse(b: ByteArray): PrivatePayload {
            val r = BinReader(b)
            r.magic("SCP1")
            return PrivatePayload(r.str(128), r.str(4096), r.str(256))
        }
    }
}

/** Опубликованная запись (SCR1). */
class RecordBlock(
    val id: ByteArray,
    val version: Long,
    val owner: ByteArray,
    val flags: Int,
    val security: Int,
    val ssid: String,
    val bssid: ByteArray,
    val lat: Int,
    val lon: Int,
    val locSource: Int,
    val takenAt: Long,
    val price: Int,
    val threshold: Int,
    val guardians: List<Guardian>,
    val nonce: ByteArray,
    val cipher: ByteArray,
    val raw: ByteArray,
    val memberKey: ByteArray = ByteArray(0), // SCR2: ключ данных под общим ключом участника (офлайн-доступ)
) {
    val cid: ByteArray by lazy { sha256(raw) }
    val hasLocation get() = flags and 2 != 0
    val latDeg get() = lat / 1e7
    val lonDeg get() = lon / 1e7

    fun decrypt(key: ByteArray): PrivatePayload =
        PrivatePayload.parse(Envelope.decrypt(key, nonce, cipher, aad(id, owner)))

    /** Ключ данных из конверта участника (SCR2) своим общим секретом — для офлайн-расшифровки без хранителей. */
    fun memberDataKey(memberSecret: ByteArray): ByteArray? =
        memberKey.takeIf { it.isNotEmpty() }?.let {
            runCatching { Envelope.unwrapShare(memberSecret, X25519.publicFromPrivate(memberSecret), it, memberAad(id)) }.getOrNull()
        }

    companion object {
        const val MAX = 16 * 1024

        fun aad(id: ByteArray, owner: ByteArray) = "SCR1".toByteArray() + id + owner
        fun memberAad(id: ByteArray) = "SCRM".toByteArray() + id

        fun build(
            identity: Identity, id: ByteArray, version: Long, flags: Int, security: Int, ssid: String, bssid: ByteArray,
            lat: Int, lon: Int, locSource: Int, takenAt: Long, price: Int, threshold: Int, guardians: List<Guardian>,
            key: ByteArray, private: PrivatePayload, memberBox: ByteArray = ByteArray(0),
        ): RecordBlock {
            val (nonce, ct) = Envelope.encrypt(key, private.encode(), aad(id, identity.signPub))
            // Есть общий ключ участника — кладём копию ключа данных под него (SCR2): участники открывают офлайн.
            val memberKey = if (memberBox.isNotEmpty()) Envelope.wrapShare(key, memberBox, memberAad(id)) else ByteArray(0)
            val magic = if (memberKey.isNotEmpty()) "SCR2" else "SCR1"
            val w = BinWriter().fixed(magic.toByteArray()).fixed(id).u64(version).fixed(identity.signPub)
                .u8(flags).u8(security).str(ssid).bytes(bssid).i32(lat).i32(lon).u8(locSource)
                .u64(takenAt).u32(price.toLong()).u8(threshold).uv(guardians.size.toLong())
            guardians.forEach { w.fixed(it.sign).fixed(it.box).fixed(it.ygg).u8(it.index) }
            w.bytes(nonce).bytes(ct)
            if (magic == "SCR2") w.bytes(memberKey)
            val unsigned = w.toByteArray()
            return parse(unsigned + identity.sign(unsigned))
        }

        fun parse(b: ByteArray): RecordBlock {
            if (b.size > MAX) throw BinException("record too big")
            val r = BinReader(b)
            val magic = String(r.fixed(4))
            if (magic != "SCR1" && magic != "SCR2") throw BinException("bad record magic")
            val id = r.fixed(16)
            val version = r.u64()
            val owner = r.fixed(32)
            val flags = r.u8()
            val security = r.u8()
            val ssid = r.str(32)
            val bssid = r.bytes(6)
            val lat = r.i32()
            val lon = r.i32()
            val locSource = r.u8()
            val takenAt = r.u64()
            val price = r.u32().toInt()
            val threshold = r.u8()
            val n = r.uv()
            if (n > 16) throw BinException("too many guardians")
            val guardians = (0 until n.toInt()).map { Guardian(r.fixed(32), r.fixed(32), r.fixed(16), r.u8()) }
            val nonce = r.bytes(12)
            val cipher = r.bytes(MAX)
            val memberKey = if (magic == "SCR2") r.bytes(1024) else ByteArray(0)
            val signed = r.pos
            val sig = r.fixed(64)
            r.done()
            if (
                nonce.size != 12 || (bssid.isNotEmpty() && bssid.size != 6) || ssid.isEmpty() ||
                security > 2 || threshold > guardians.size || (flags and 0xfc) != 0
            ) {
                throw BinException("bad record fields")
            }
            if (!ed25519Verify(owner, r.slice(0, signed), sig)) throw BinException("bad record signature")
            return RecordBlock(id, version, owner, flags, security, ssid, bssid, lat, lon, locSource, takenAt, price,
                threshold, guardians, nonce, cipher, b, memberKey)
        }
    }
}

/** Объявление узла (SCN1). */
class NodeRecord(val sign: ByteArray, val box: ByteArray, val ygg: ByteArray, val port: Int, val flags: Int, val ts: Long, val raw: ByteArray) {
    val persistent get() = flags and 1 != 0
    val notary get() = flags and 2 != 0

    companion object {
        private const val MAX_AGE = 7L * 24 * 3600 * 1000

        fun build(identity: Identity, ygg: ByteArray, port: Int, persistent: Boolean, notary: Boolean = false): NodeRecord {
            val flags = (if (persistent) 1 else 0) or
                (if (notary) 2 else 0) or
                (if (persistent && com.stayconnect.app.photo.OcrService.serving()) 4 else 0)
            val w = BinWriter().fixed("SCN1".toByteArray()).fixed(identity.signPub).fixed(identity.boxPub).fixed(ygg)
                .u16(port).u8(flags)
                .u64(System.currentTimeMillis())
            val unsigned = w.toByteArray()
            return parse(unsigned + identity.sign(unsigned))
        }

        fun parse(b: ByteArray, now: Long = System.currentTimeMillis()): NodeRecord {
            val r = BinReader(b)
            r.magic("SCN1")
            val n = NodeRecord(r.fixed(32), r.fixed(32), r.fixed(16), r.u16(), r.u8(), r.u64(), b)
            val signed = r.pos
            val sig = r.fixed(64)
            r.done()
            if (!ed25519Verify(n.sign, r.slice(0, signed), sig)) throw BinException("bad node signature")
            if (now - n.ts > MAX_AGE || n.ts - now > 3600_000 || (n.ygg[0].toInt() and 0xfe) != 0x02 || n.port == 0) {
                throw BinException("stale or invalid node record")
            }
            return n
        }
    }
}

/** Доля ключа у хранителя (SCS1). */
class ShareBlob(val recordId: ByteArray, val owner: ByteArray, val index: Int, val threshold: Int, val wrapped: ByteArray, val raw: ByteArray) {
    companion object {
        fun info(recordId: ByteArray, index: Int) = recordId + byteArrayOf(index.toByte())

        fun build(identity: Identity, recordId: ByteArray, index: Int, threshold: Int, share: ByteArray, guardianBox: ByteArray): ShareBlob {
            val wrapped = Envelope.wrapShare(share, guardianBox, info(recordId, index))
            val w = BinWriter().fixed("SCS1".toByteArray()).fixed(recordId).fixed(identity.signPub).u8(index).u8(threshold).bytes(wrapped)
            val unsigned = w.toByteArray()
            return parse(unsigned + identity.sign(unsigned))
        }

        fun parse(b: ByteArray): ShareBlob {
            val r = BinReader(b)
            r.magic("SCS1")
            val s = ShareBlob(r.fixed(16), r.fixed(32), r.u8(), r.u8(), r.bytes(256), b)
            val signed = r.pos
            val sig = r.fixed(64)
            r.done()
            if (s.index == 0 || s.threshold == 0) throw BinException("bad share")
            if (!ed25519Verify(s.owner, r.slice(0, signed), sig)) throw BinException("bad share signature")
            return s
        }
    }
}

object TxType {
    const val REGISTER = 1
    const val PUBLISH = 2
    const val TICKET = 3
    const val CONFIRM = 4
    const val PURCHASE = 5
    const val REFUND = 6
    const val GRANT = 7 // начисление администратором
    const val ADMIN = 8 // назначение или снятие администратора
    const val USE = 12 // подключились по выданному паролю: автору новые баллы
    const val NEARBY = 13 // бесплатный доступ к сети, которую телефон видит рядом
    const val MEMBER_BUY = 14 // купить обычный доступ (полный каталог), баллы сгорают
    const val MEMBER_SET = 15 // администратор даёт или забирает обычный доступ
    const val REPORT = 16 // пароль не подошёл
    const val REPLACE = 17 // другой участник опубликовал рабочий пароль вместо нерабочего
    const val OCR_SERVED = 18 // узел распознал мой снимок: узлу балл
}

class Transfer(val from: ByteArray, val to: ByteArray, val amount: Long)

/** Запись журнала нотариуса: SCL1 — один нотариус (term 0); SCL2 — с номером срока (сменяемый нотариус). */
class LedgerEntry(
    val seq: Long, val prev: ByteArray, val ts: Long, val type: Int, val actor: ByteArray, val body: ByteArray,
    val transfers: List<Transfer>, val raw: ByteArray, val term: Long = 0,
) {
    val hash: ByteArray by lazy { sha256(raw) }

    companion object {
        fun actorMessage(type: Int, actor: ByteArray, body: ByteArray): ByteArray =
            BinWriter().fixed("SCQ1".toByteArray()).u8(type).fixed(actor).bytes(body).toByteArray()

        fun parse(b: ByteArray, notary: ByteArray): LedgerEntry {
            val r = BinReader(b)
            val magic = String(r.fixed(4))
            val v2 = magic == "SCL2"
            if (!v2 && magic != "SCL1") throw BinException("bad ledger magic: $magic")
            val seq = r.u64()
            val prev = r.fixed(32)
            val ts = r.u64()
            val term = if (v2) r.u64() else 0L
            val type = r.u8()
            val actor = r.fixed(32)
            val body = r.bytes(128 * 1024)
            val actorSig = r.fixed(64)
            val n = r.uv()
            if (n > 16) throw BinException("too many transfers")
            val transfers = (0 until n.toInt()).map { Transfer(r.fixed(32), r.fixed(32), r.u32()) }
            val signed = r.pos
            val sig = r.fixed(64)
            r.done()
            if (!ed25519Verify(notary, r.slice(0, signed), sig)) throw BinException("entry is not signed by the notary")
            if (!ed25519Verify(actor, actorMessage(type, actor, body), actorSig)) throw BinException("bad actor signature")
            return LedgerEntry(seq, prev, ts, type, actor, body, transfers, b, term)
        }
    }
}

object TxBody {
    fun register(box: ByteArray, deviceHash: ByteArray, secLevel: Int, nonce: ByteArray) =
        BinWriter().fixed(box).fixed(deviceHash).u8(secLevel).bytes(nonce).toByteArray()

    fun publish(recordId: ByteArray, cid: ByteArray, version: Long, price: Int, nonce: ByteArray) =
        BinWriter().fixed(recordId).fixed(cid).u64(version).u32(price.toLong()).bytes(nonce).toByteArray()

    fun access(recordId: ByteArray, buyerBox: ByteArray, publisher: ByteArray, nonce: ByteArray) =
        BinWriter().fixed(recordId).fixed(buyerBox).fixed(publisher).bytes(nonce).toByteArray()

    fun confirm(recordId: ByteArray, ticketSeq: Long, ok: Boolean, nonce: ByteArray) =
        BinWriter().fixed(recordId).u64(ticketSeq).u8(if (ok) 1 else 0).bytes(nonce).toByteArray()

    fun refund(purchaseSeq: Long, nonce: ByteArray) = BinWriter().u64(purchaseSeq).bytes(nonce).toByteArray()

    fun ocrServed(node: ByteArray, imageHash: ByteArray, nonce: ByteArray) = BinWriter().fixed(node).fixed(imageHash).bytes(nonce).toByteArray()

    fun report(recordId: ByteArray, nonce: ByteArray) = BinWriter().fixed(recordId).bytes(nonce).toByteArray()

    fun replace(oldId: ByteArray, newId: ByteArray, nonce: ByteArray) = BinWriter().fixed(oldId).fixed(newId).bytes(nonce).toByteArray()

    fun use(accessSeq: Long, nonce: ByteArray) = BinWriter().u64(accessSeq).bytes(nonce).toByteArray()

    fun grant(to: ByteArray, amount: Long, memo: String, nonce: ByteArray) =
        BinWriter().fixed(to).u32(amount).str(memo).bytes(nonce).toByteArray()

    fun admin(target: ByteArray, add: Boolean, note: String, nonce: ByteArray) =
        BinWriter().fixed(target).u8(if (add) 1 else 0).str(note).bytes(nonce).toByteArray()

    class Admin(val target: ByteArray, val add: Boolean)
    fun parseAdmin(b: ByteArray): Admin {
        val r = BinReader(b)
        return Admin(r.fixed(32), r.u8() == 1)
    }

    class Grant(val to: ByteArray, val amount: Long, val memo: String)
    fun parseGrant(b: ByteArray): Grant {
        val r = BinReader(b)
        return Grant(r.fixed(32), r.u32(), r.str(200))
    }

    class Access(val recordId: ByteArray, val buyerBox: ByteArray, val publisher: ByteArray)

    fun parseAccess(b: ByteArray): Access {
        val r = BinReader(b)
        val a = Access(r.fixed(16), r.fixed(32), r.fixed(32))
        r.bytes(64)
        r.done()
        return a
    }

    class Register(val box: ByteArray, val deviceHash: ByteArray)
    fun parseRegister(b: ByteArray): Register {
        val r = BinReader(b)
        return Register(r.fixed(32), r.fixed(32))
    }

    class Publish(val recordId: ByteArray, val cid: ByteArray, val version: Long, val price: Int)
    fun parsePublish(b: ByteArray): Publish {
        val r = BinReader(b)
        return Publish(r.fixed(16), r.fixed(32), r.u64(), r.u32().toInt())
    }

    class Confirm(val recordId: ByteArray, val ticketSeq: Long, val ok: Boolean)
    fun parseConfirm(b: ByteArray): Confirm {
        val r = BinReader(b)
        return Confirm(r.fixed(16), r.u64(), r.u8() == 1)
    }

    fun parseRefundSeq(b: ByteArray): Long = BinReader(b).u64()
}

/** Подписанная заявка нотариусу: тип, участник, тело, подпись, вложение. */
fun txRequest(identity: Identity, type: Int, body: ByteArray, attachment: ByteArray = ByteArray(0)): ByteArray =
    BinWriter().u8(type).fixed(identity.signPub).bytes(body)
        .fixed(identity.sign(LedgerEntry.actorMessage(type, identity.signPub, body))).bytes(attachment).toByteArray()

fun releaseMessage(receipt: ByteArray, index: Int, ts: Long): ByteArray =
    BinWriter().fixed("SCREL1".toByteArray()).bytes(receipt).u8(index).u64(ts).toByteArray()

fun releaseRequest(identity: Identity, receipt: ByteArray, index: Int): ByteArray {
    val ts = System.currentTimeMillis()
    return BinWriter().bytes(receipt).u8(index).u64(ts).fixed(identity.sign(releaseMessage(receipt, index, ts))).toByteArray()
}

@Suppress("unused")
private val keepEd25519 = Ed25519Sign::class
