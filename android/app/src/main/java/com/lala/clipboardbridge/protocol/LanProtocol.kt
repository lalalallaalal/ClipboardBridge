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

/** Position of one photo among several the user shared together. Sent right before that photo. */
class PhotoGroup(val id: ByteArray, val total: Int, val index: Int) {
    init { require(id.size == ID_SIZE && total in 2..MAX_PHOTOS && index in 0 until total) }
    fun body() = id + SecureProtocol.u16(total) + SecureProtocol.u16(index)
    companion object {
        const val ID_SIZE = 8
        const val SIZE = 12
        const val MAX_PHOTOS = 100
        fun decode(bytes: ByteArray): PhotoGroup {
            require(bytes.size == SIZE)
            return PhotoGroup(bytes.copyOfRange(0, 8), SecureProtocol.read16(bytes, 8), SecureProtocol.read16(bytes, 10))
        }
    }
}

/**
 * What a newer Mac understands beyond the offer version. It arrives as a small PROBE, which every phone version
 * answers, so older phones stay connected. Unknown bits are ignored.
 */
object LanFeatures {
    const val PHOTO_GROUPS = 1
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
    const val PHONE_GROUP = 12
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
                PHONE_GROUP -> id > 0 && length == PhotoGroup.SIZE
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
