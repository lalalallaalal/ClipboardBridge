package com.lala.clipboardbridge.protocol

/** Version 2 added phone→Mac sending. Version 3 means both sides also accept JPEG photos in image frames. */
class LanOffer(val address: ByteArray, val port: Int, val certificateHash: ByteArray, val token: ByteArray, val version: Int = 1) {
    init {
        require(version in 1..3)
        require(address.size == 4 && (address[0].toInt() and 255) in 1..223 && address[0] != 127.toByte())
        require(port in 1..65535 && certificateHash.size == 32 && token.size == 32)
    }
    fun body() = byteArrayOf(version.toByte()) + address + SecureProtocol.u16(port) + certificateHash + token
    companion object {
        fun decode(bytes: ByteArray): LanOffer {
            require(bytes.size == 71 && bytes[0].toInt() in 1..3)
            return LanOffer(bytes.copyOfRange(1, 5), SecureProtocol.read16(bytes, 5), bytes.copyOfRange(7, 39), bytes.copyOfRange(39, 71), bytes[0].toInt())
        }
    }
}

class LanTicket(val offer: LanOffer, val expires: Long) {
    private var consumed = false
    @Synchronized fun accept(token: ByteArray, now: Long): Boolean {
        if (consumed || now >= expires || !java.security.MessageDigest.isEqual(token, offer.token)) return false
        consumed = true
        return true
    }
}

/** Position of one item among those the user shared together. */
class ShareGroup(val id: ByteArray, val total: Int, val index: Int) {
    init { require(id.size == ID_SIZE && total in 1..MAX_ITEMS && index in 0 until total) }
    fun body() = id + SecureProtocol.u16(total) + SecureProtocol.u16(index)
    companion object {
        const val ID_SIZE = 8
        const val SIZE = 12
        const val MAX_ITEMS = 100
        fun decode(bytes: ByteArray): ShareGroup {
            require(bytes.size == SIZE)
            return ShareGroup(bytes.copyOfRange(0, 8), SecureProtocol.read16(bytes, 8), SecureProtocol.read16(bytes, 10))
        }
    }
}

/** Announces one file. The contents follow in parts and are never in memory as a whole. */
class ShareFile(val group: ShareGroup, val name: String, val size: Long?) {
    data class End(val complete: Boolean, val size: Long)
    init { require(name.toByteArray().size in 1..MAX_NAME && (size == null || size in 0..MAX_SIZE)) }
    fun body() = group.body() + u64(size ?: UNKNOWN) + name.toByteArray()
    companion object {
        const val MAX_SIZE = 1024L * 1024 * 1024
        const val MAX_NAME = 255
        const val END_SIZE = 9
        /** Receipt status: the other device could not store the file. */
        const val NOT_SAVED = 4
        private const val UNKNOWN = -1L
        private fun u64(value: Long) = ByteArray(8) { (value ushr (it * 8)).toByte() }
        /** `size` is what was really sent, because some apps do not know it before. */
        fun end(complete: Boolean, size: Long) = byteArrayOf(if (complete) 1 else 0) + u64(size)
        private fun read64(bytes: ByteArray, at: Int) = (0..7).fold(0L) { value, i -> value or ((bytes[at + i].toLong() and 255) shl (8 * i)) }
        fun decodeEnd(bytes: ByteArray): End {
            require(bytes.size == END_SIZE && bytes[0].toInt() in 0..1)
            return End(bytes[0].toInt() == 1, read64(bytes, 1)).also { require(it.size in 0..MAX_SIZE) }
        }
        fun decode(bytes: ByteArray): ShareFile {
            require(bytes.size in 21..20 + MAX_NAME)
            val size = read64(bytes, 12)
            return ShareFile(ShareGroup.decode(bytes.copyOf(12)), SecureProtocol.strictText(bytes.copyOfRange(20, bytes.size)), size.takeIf { it != UNKNOWN })
        }
    }
}

/**
 * What a newer Mac understands beyond the offer version. It arrives as a small PROBE, which every phone version
 * answers, so older phones stay connected. Unknown bits are ignored.
 */
object LanFeatures {
    const val PHOTO_GROUPS = 1
    const val FILES = 2
    /** The Mac reads PHONE_FEATURES. An older one would end the link. */
    const val ASKS_PHONE = 4
    /** What this phone understands, sent in PHONE_FEATURES. */
    const val PHONE_FILES = 1
    val PHONE_BODY: ByteArray get() = SecureProtocol.u32(PHONE_FILES)
    private val PREFIX = "CBLFEAT1".toByteArray(Charsets.US_ASCII)
    fun body(features: Int) = PREFIX + SecureProtocol.u32(features)
    fun decode(probe: ByteArray): Int? =
        if (probe.size == 12 && probe.copyOf(8).contentEquals(PREFIX)) (0..3).fold(0) { value, i -> value or ((probe[8 + i].toInt() and 255) shl (8 * i)) } else null
}

object LanProtocol {
    const val MAX_IMAGE = 8 * 1024 * 1024
    const val MAX_PROBE = 4 * 1024 * 1024
    const val HELLO = 1; const val WELCOME = 2; const val PROBE = 3; const val IMAGE = 4
    const val TEXT = 5; const val RECEIPT = 6; const val PING = 7; const val PONG = 8
    const val PHONE_TEXT = 9; const val PHONE_IMAGE = 10; const val PHONE_RECEIPT = 11
    const val PHONE_GROUP = 12; const val PHONE_FILE = 13; const val PHONE_FILE_PART = 14; const val PHONE_FILE_END = 15
    const val FILE = 16; const val FILE_PART = 17; const val FILE_END = 18; const val PHONE_FEATURES = 19
    const val MAX_FILE_PART = 1024 * 1024
    data class Header(val kind: Int, val id: Long, val length: Int) {
        init {
            require(id in 0..0xffffffffL)
            require(when (kind) {
                HELLO -> id == 0L && length == 32
                WELCOME, PING, PONG -> id == 0L && length == 0
                PROBE -> id > 0 && length in 1..MAX_PROBE
                IMAGE, PHONE_IMAGE -> id > 0 && length in 33..MAX_IMAGE
                TEXT, PHONE_TEXT -> id > 0 && length in 1..SecureProtocol.MAX_TEXT
                RECEIPT, PHONE_RECEIPT -> id > 0 && length == 33
                PHONE_GROUP -> id > 0 && length == ShareGroup.SIZE
                PHONE_FEATURES -> id == 0L && length == 4
                FILE, PHONE_FILE -> id > 0 && length in 21..20 + ShareFile.MAX_NAME
                FILE_PART, PHONE_FILE_PART -> id > 0 && length in 1..MAX_FILE_PART
                FILE_END, PHONE_FILE_END -> id > 0 && length == ShareFile.END_SIZE
                else -> false
            })
        }
        fun bytes() = byteArrayOf(67, 66, 76, 49, kind.toByte()) + SecureProtocol.u32(id.toInt()) + SecureProtocol.u32(length)
    }
    fun read(input: java.io.DataInputStream, allowed: Set<Int>): Pair<Header, ByteArray> {
        val header = header(ByteArray(13).also(input::readFully))
        require(header.kind in allowed)
        return header to ByteArray(header.length).also(input::readFully)
    }
    fun header(bytes: ByteArray): Header {
        require(bytes.size == 13 && bytes.copyOfRange(0, 4).contentEquals(byteArrayOf(67, 66, 76, 49)))
        val id = (0..3).fold(0L) { value, i -> value or ((bytes[5 + i].toLong() and 255) shl (8 * i)) }
        return Header(bytes[4].toInt() and 255, id, SecureProtocol.read32(bytes, 9))
    }
}
