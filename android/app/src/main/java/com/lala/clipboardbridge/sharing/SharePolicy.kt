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
    /** What the user reads after sharing several photos. */
    fun photoResult(sent: Int, skipped: Int, copied: Boolean, grouped: Boolean): String = when {
        sent == 0 -> "사진을 읽지 못해 보내지 못했어요. 32MB 이하의 이미지를 골라 주세요."
        else -> "사진 ${sent}장을 보냈어요. " + (if (skipped > 0) "${skipped}장은 읽지 못해 뺐어요. " else "") + when {
            sent == 1 && copied -> "Mac에서 바로 붙여넣으세요."
            !grouped -> "Mac의 공유 기록에서 볼 수 있어요. Mac 앱을 업데이트하면 한 번에 붙여넣을 수 있어요."
            copied -> "Mac에서 한 번에 붙여넣으세요."
            else -> "Mac에서 ‘받은 내용 복사’를 눌러 주세요."
        }
    }
    fun sharePause(sent: Int, remaining: Int, photos: Boolean) = when {
        sent == 0 -> "보내기를 멈췄어요. "
        photos -> "사진 ${sent}장을 보내고 멈췄어요. "
        else -> "${sent}개를 보내고 멈췄어요. "
    } + if (photos) "${remaining}장이 남았어요." else "${remaining}개가 남았어요."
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
