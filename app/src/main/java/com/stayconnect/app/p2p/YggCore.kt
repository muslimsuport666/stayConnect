package com.stayconnect.app.p2p

class YggCore private constructor(private val handle: Long) {
    val address: String
        get() = naddress(handle).chunked(4).joinToString(":")

    val peerCount: Int
        get() = npeerCount(handle)

    fun listen(port: Int) = nlisten(handle, port)

    fun importPeerList(json: ByteArray): Int = nimportPeerList(handle, json)

    fun addPeer(uri: String, lan: Boolean): Boolean = naddPeer(handle, uri, if (lan) 1 else 0).firstOrNull() == 1.toByte()

    fun close() = ndestroy(handle)

    companion object {
        init { System.loadLibrary("sccore") }

        fun open(seed: ByteArray, targetPeers: Int, lanSlots: Int): YggCore {
            require(seed.size == 32) { "Yggdrasil seed must be 32 bytes" }
            val handle = ncreate(seed, targetPeers, lanSlots)
            require(handle != 0L) { "sccore: cannot create Yggdrasil-lite runtime" }
            return YggCore(handle)
        }

        @JvmStatic private external fun ncreate(seed: ByteArray, targetPeers: Int, lanSlots: Int): Long
        @JvmStatic private external fun ndestroy(handle: Long)
        @JvmStatic private external fun naddress(handle: Long): String
        @JvmStatic private external fun nlisten(handle: Long, port: Int)
        @JvmStatic private external fun nimportPeerList(handle: Long, json: ByteArray): Int
        @JvmStatic private external fun npeerCount(handle: Long): Int
        @JvmStatic private external fun naddPeer(handle: Long, uri: String, lan: Int): ByteArray
    }
}
