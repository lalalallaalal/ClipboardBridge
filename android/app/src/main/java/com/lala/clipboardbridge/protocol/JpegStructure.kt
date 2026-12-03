package com.lala.clipboardbridge.protocol

import java.io.ByteArrayOutputStream

/**
 * Structural rule for JPEG photos on the LAN link, shared with the Mac app.
 * Only coding segments, a plain JFIF header and ICC color data may travel; EXIF/XMP (location, device),
 * comments, thumbnails and extra images never do. Pixels are still fully decoded before acceptance.
 */
object JpegStructure {
    class Info(val bytes: ByteArray, val width: Int, val height: Int)

    /** Receiver rule: every byte must belong to an allowed segment of exactly one image. */
    fun strict(bytes: ByteArray): Info = walk(bytes, clean = false)

    /** Sender rule: drops metadata segments and anything after the first image. Null when it is not a plain photo JPEG. */
    fun clean(bytes: ByteArray): Info? = try { walk(bytes, clean = true) }
        catch (_: IllegalArgumentException) { null }

    fun looksLikeJpeg(bytes: ByteArray) =
        bytes.size >= 3 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() && bytes[2] == 0xFF.toByte()

    private val jfif = byteArrayOf(74, 70, 73, 70, 0)
    private val icc = "ICC_PROFILE".toByteArray(Charsets.US_ASCII) + 0

    private fun walk(bytes: ByteArray, clean: Boolean): Info {
        require(bytes.size in 4..ClipboardImage.LAN_MAX_BYTES && looksLikeJpeg(bytes))
        fun u8(offset: Int) = bytes[offset].toInt() and 255
        fun be16(offset: Int) = (u8(offset) shl 8) or u8(offset + 1)
        fun startsWith(offset: Int, end: Int, prefix: ByteArray) =
            end - offset >= prefix.size && prefix.indices.all { bytes[offset + it] == prefix[it] }
        val output = if (clean) ByteArrayOutputStream(bytes.size).apply { write(bytes, 0, 2) } else null
        var offset = 2; var segments = 0; var width = 0; var height = 0; var components = 0; var scans = 0
        while (true) {
            require(++segments <= 4096 && offset + 2 <= bytes.size && u8(offset) == 0xFF)
            val marker = u8(offset + 1)
            if (marker == 0xD9) { // EOI
                require(scans > 0 && (clean || offset + 2 == bytes.size))
                output?.write(bytes, offset, 2)
                return Info(output?.toByteArray() ?: bytes, width, height)
            }
            require(offset + 4 <= bytes.size)
            val length = be16(offset + 2)
            val end = offset + 2 + length
            require(length >= 2 && end <= bytes.size)
            val keep = when (marker) {
                0xDB, 0xC4 -> true // DQT, DHT
                0xDD -> { require(length == 4); true } // DRI
                0xC0, 0xC1, 0xC2 -> { // SOF: 8-bit baseline, extended or progressive; grayscale or YCbCr
                    require(components == 0 && length >= 11 && u8(offset + 4) == 8)
                    height = be16(offset + 5); width = be16(offset + 7); components = u8(offset + 9)
                    require((components == 1 || components == 3) && length == 8 + 3 * components)
                    require(width in 1..ClipboardImage.LAN_MAX_DIMENSION && height in 1..ClipboardImage.LAN_MAX_DIMENSION &&
                        width.toLong() * height <= ClipboardImage.MAX_PIXELS)
                    true
                }
                0xDA -> { // SOS
                    require(components > 0 && length >= 8 && u8(offset + 4) in 1..components && length == 6 + 2 * u8(offset + 4))
                    scans++
                    true
                }
                0xE0 -> startsWith(offset + 4, end, jfif) && length == 16 // JFIF without an embedded thumbnail
                0xE2 -> startsWith(offset + 4, end, icc) && length >= 16
                0xE1, in 0xE3..0xED, 0xEF, 0xFE -> false // EXIF/XMP, vendor data, comments
                else -> throw IllegalArgumentException() // Adobe color transform, arithmetic/lossless coding, unknown
            }
            require(keep || clean)
            if (keep) output?.write(bytes, offset, end - offset)
            offset = end
            if (marker == 0xDA) {
                // Entropy-coded data runs to the next real marker; FF00 is a stuffed byte, FFD0-FFD7 are restarts.
                var cursor = offset
                while (true) {
                    while (cursor < bytes.size && bytes[cursor] != 0xFF.toByte()) cursor++
                    require(cursor + 1 < bytes.size)
                    val next = u8(cursor + 1)
                    if (next == 0 || next in 0xD0..0xD7) cursor += 2 else break
                }
                output?.write(bytes, offset, cursor - offset)
                offset = cursor
            }
        }
    }
}
