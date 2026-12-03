package com.lala.clipboardbridge.protocol

/**
 * Bounded wire representation, independent of Android. Full pixel decoding happens before acceptance.
 * BLE carries PNG only. The LAN link also carries metadata-free JPEG photos (see [JpegStructure]).
 */
class ClipboardImage(bytes: ByteArray, forLan: Boolean = false) {
    enum class Format(val extension: String, val mime: String) { PNG("png", "image/png"), JPEG("jpg", "image/jpeg") }
    val bytes = bytes.copyOf()
    val format: Format
    val width: Int
    val height: Int
    init {
        require(bytes.size in 33..(if (forLan) LAN_MAX_BYTES else MAX_BYTES))
        if (forLan && JpegStructure.looksLikeJpeg(bytes)) {
            val info = JpegStructure.strict(bytes)
            format = Format.JPEG; width = info.width; height = info.height
        } else {
            require(bytes.copyOfRange(0, 16).contentEquals(byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10, 0, 0, 0, 13, 73, 72, 68, 82)))
            fun be32(offset: Int): Long = (0..3).fold(0L) { value, i -> (value shl 8) or (bytes[offset + i].toLong() and 255) }
            val w = be32(16); val h = be32(20)
            require(w in 1..(if (forLan) LAN_MAX_DIMENSION else MAX_DIMENSION).toLong() && h in 1..(if (forLan) LAN_MAX_DIMENSION else MAX_DIMENSION).toLong() && w * h <= MAX_PIXELS)
            format = Format.PNG; width = w.toInt(); height = h.toInt()
        }
    }
    /** BLE image body. JPEG never travels over BLE. */
    fun body(): ByteArray {
        require(format == Format.PNG)
        return byteArrayOf(1, 1) + SecureProtocol.u16(width) + SecureProtocol.u16(height) + bytes
    }
    companion object {
        const val MAX_BYTES = 524288
        const val MAX_DIMENSION = 1600
        const val LAN_MAX_BYTES = 8 * 1024 * 1024
        const val LAN_MAX_DIMENSION = 8192
        const val MAX_PIXELS = 16_777_216L
        /** Format of an already validated payload, e.g. a history record. */
        fun formatOf(validated: ByteArray) = if (JpegStructure.looksLikeJpeg(validated)) Format.JPEG else Format.PNG
        fun fromBody(body: ByteArray): ClipboardImage {
            require(body.size >= 6 && body[0] == 1.toByte() && body[1] == 1.toByte())
            return ClipboardImage(body.copyOfRange(6, body.size)).also {
                require(it.width == SecureProtocol.read16(body, 2) && it.height == SecureProtocol.read16(body, 4))
            }
        }
    }
}
