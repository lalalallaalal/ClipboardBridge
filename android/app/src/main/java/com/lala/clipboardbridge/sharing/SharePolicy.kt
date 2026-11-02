package com.lala.clipboardbridge.sharing

import com.lala.clipboardbridge.protocol.ClipboardImage
import java.io.ByteArrayOutputStream
import java.io.InputStream
import kotlin.math.sqrt

object SharePolicy {
    const val MAX_SOURCE = 32 * 1024 * 1024
    fun validUri(scheme: String?, authority: String?, length: Int) = scheme == "content" && !authority.isNullOrBlank() && length <= 4096
    fun targetSize(width: Int, height: Int): Pair<Int, Int> {
        require(width in 1..32768 && height in 1..32768 && width.toLong() * height <= 100_000_000)
        val scale = minOf(1.0, 8192.0 / maxOf(width, height), sqrt(ClipboardImage.MAX_PIXELS.toDouble() / (width.toDouble() * height)))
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
