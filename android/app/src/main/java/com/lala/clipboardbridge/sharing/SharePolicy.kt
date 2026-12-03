package com.lala.clipboardbridge.sharing

import com.lala.clipboardbridge.protocol.ClipboardImage
import java.io.ByteArrayOutputStream
import java.io.InputStream
import kotlin.math.sqrt

object SharePolicy {
    const val MAX_SOURCE = 32 * 1024 * 1024
    const val PHOTO_MAX_EDGE = 2560
    const val PHOTO_MAX_PIXELS = 6_000_000L
    const val PHOTO_JPEG_QUALITY = 90
    /** Camera-style sources: sent as JPEG at the photo size. Screenshots and other PNG stay lossless. */
    fun photo(mime: String?) = mime in setOf("image/jpeg", "image/heic", "image/heif")
    fun validUri(scheme: String?, authority: String?, length: Int) = scheme == "content" && !authority.isNullOrBlank() && length <= 4096
    fun targetSize(width: Int, height: Int, mime: String? = null): Pair<Int, Int> {
        require(width in 1..32768 && height in 1..32768 && width.toLong() * height <= 100_000_000)
        // PNG/screenshots keep the existing pixel budget. JPEG/HEIF photos favor quick everyday viewing.
        val photo = photo(mime)
        val edge = if (photo) PHOTO_MAX_EDGE else ClipboardImage.LAN_MAX_DIMENSION
        val pixels = if (photo) PHOTO_MAX_PIXELS else ClipboardImage.MAX_PIXELS
        val scale = minOf(1.0, edge.toDouble() / maxOf(width, height), sqrt(pixels.toDouble() / (width.toDouble() * height)))
        return maxOf(1, (width * scale).toInt()) to maxOf(1, (height * scale).toInt())
    }
    fun boundedRead(input: InputStream, limit: Int = MAX_SOURCE): ByteArray {
        val result = ByteArrayOutputStream(); val buffer = ByteArray(16384)
        while (true) {
            check(!Thread.currentThread().isInterrupted)
            val count = input.read(buffer)
            if (count < 0) break
            require(count > 0 && result.size().toLong() + count <= limit)
            result.write(buffer, 0, count)
        }
        require(result.size() > 0)
        return result.toByteArray()
    }
}
