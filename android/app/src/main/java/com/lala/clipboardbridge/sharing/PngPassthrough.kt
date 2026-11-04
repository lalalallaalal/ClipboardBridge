package com.lala.clipboardbridge.sharing

import com.lala.clipboardbridge.protocol.ClipboardImage
import java.io.ByteArrayOutputStream
import java.util.zip.CRC32

/** Conservative fast path. The caller must still decode pixels before sending. */
object PngPassthrough {
    private val signature = byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10)
    private val retained = setOf("IHDR", "PLTE", "IDAT", "IEND", "tRNS", "sRGB", "gAMA", "cHRM", "iCCP", "sBIT")
    private val discarded = setOf("tEXt", "zTXt", "iTXt", "tIME", "pHYs")

    fun clean(bytes: ByteArray, checkCancellation: () -> Unit = {}): ByteArray? {
        if (bytes.size !in 33..ClipboardImage.LAN_MAX_BYTES || !bytes.copyOfRange(0, 8).contentEquals(signature)) return null
        fun be32(offset: Int) = (0..3).fold(0L) { value, i -> (value shl 8) or (bytes[offset + i].toLong() and 255) }
        val output = ByteArrayOutputStream(bytes.size)
        output.write(signature)
        var offset = 8; var chunks = 0; var pixels = false; var pixelsEnded = false; var palette = false
        while (offset <= bytes.size - 12) {
            checkCancellation()
            if (++chunks > 10_000) return null
            val length = be32(offset)
            if (length > bytes.size - offset - 12) return null
            val size = length.toInt()
            val name = String(bytes, offset + 4, 4, Charsets.US_ASCII)
            if (chunks == 1 && (name != "IHDR" || size != 13) || chunks != 1 && name == "IHDR") return null
            if (name !in retained && name !in discarded) return null // EXIF orientation, animation, unknown color data: normalize instead.
            val crc = CRC32().apply { update(bytes, offset + 4, size + 4) }.value
            if (crc != be32(offset + 8 + size)) return null
            if (name == "PLTE") {
                if (pixels || palette) return null
                palette = true
            }
            if (name == "IDAT") {
                if (pixelsEnded) return null
                pixels = true
            } else if (pixels) pixelsEnded = true
            if (name in retained) output.write(bytes, offset, size + 12)
            offset += size + 12
            if (name == "IEND") {
                if (size != 0 || !pixels || offset != bytes.size) return null
                val cleaned = output.toByteArray()
                return try { ClipboardImage(cleaned, forLan = true); cleaned }
                catch (_: IllegalArgumentException) { null }
            }
        }
        return null
    }
}
