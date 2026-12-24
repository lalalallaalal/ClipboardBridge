package com.lala.clipboardbridge.sharing

import android.content.ContentResolver
import android.content.res.AssetFileDescriptor
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.os.CancellationSignal
import androidx.core.graphics.scale
import com.lala.clipboardbridge.protocol.ClipboardImage
import com.lala.clipboardbridge.protocol.JpegStructure
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer

object ShareReader {
    fun image(resolver: ContentResolver, uri: Uri, cancel: CancellationSignal): ClipboardImage {
        require(SharePolicy.validUri(uri.scheme, uri.authority, uri.toString().length))
        return image(resolver.openAssetFileDescriptor(uri, "r", cancel) ?: throw IOException("Image unavailable"), cancel)
    }
    /** Reads and closes the file. */
    fun image(source: AssetFileDescriptor, cancel: CancellationSignal): ClipboardImage {
        val bytes = source.use { descriptor ->
            require(descriptor.declaredLength <= SharePolicy.MAX_SOURCE)
            descriptor.createInputStream().use { input ->
                cancel.setOnCancelListener { runCatching { input.close() } }
                try { SharePolicy.boundedRead(input) } finally { cancel.setOnCancelListener(null) }
            }
        }
        cancel.throwIfCanceled()
        val passthrough = PngPassthrough.clean(bytes, cancel::throwIfCanceled)
        var photo = false
        var bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(passthrough ?: bytes))) { decoder, info, _ ->
            photo = SharePolicy.photo(info.mimeType)
            val (width, height) = SharePolicy.targetSize(info.size.width, info.size.height, info.mimeType)
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.setTargetSize(width, height)
            decoder.setOnPartialImageListener { false }
        }
        try {
            cancel.throwIfCanceled()
            if (passthrough != null) {
                val image = ClipboardImage(passthrough, forLan = true)
                require(bitmap.width == image.width && bitmap.height == image.height)
                return image // Keep pixel/color/alpha data; no PNG compression pass.
            }
            // Photos: JPEG is several times smaller and faster to write than PNG. Anything unexpected falls back to PNG.
            if (photo && !bitmap.hasAlpha()) jpeg(bitmap)?.let { return it }
            while (true) {
                cancel.throwIfCanceled()
                val output = encode(bitmap, Bitmap.CompressFormat.PNG, 100)
                if (output != null) return ClipboardImage(output, forLan = true)
                require(maxOf(bitmap.width, bitmap.height) > 320)
                val next = bitmap.scale(maxOf(1, (bitmap.width * 0.75).toInt()), maxOf(1, (bitmap.height * 0.75).toInt()), true)
                bitmap.recycle(); bitmap = next
            }
        } finally { bitmap.recycle() }
    }
    private fun jpeg(bitmap: Bitmap): ClipboardImage? {
        // An Ultra HDR gain map would be written as a second image. The shared copy is the standard-range picture.
        if (Build.VERSION.SDK_INT >= 34 && bitmap.hasGainmap()) bitmap.gainmap = null
        val encoded = encode(bitmap, Bitmap.CompressFormat.JPEG, SharePolicy.PHOTO_JPEG_QUALITY) ?: return null
        val cleaned = JpegStructure.clean(encoded) ?: return null // Removes any encoder metadata; never forwards source EXIF.
        return try {
            ClipboardImage(cleaned.bytes, forLan = true).takeIf { it.width == bitmap.width && it.height == bitmap.height }
        } catch (_: IllegalArgumentException) { null }
    }
    /** Null when the encoder fails or the result would exceed the LAN image limit. */
    private fun encode(bitmap: Bitmap, format: Bitmap.CompressFormat, quality: Int): ByteArray? {
        val output = object : ByteArrayOutputStream() {
            override fun write(buffer: ByteArray, offset: Int, count: Int) {
                if (size().toLong() + count > ClipboardImage.LAN_MAX_BYTES) throw IOException("Image too large")
                super.write(buffer, offset, count)
            }
            override fun write(value: Int) {
                if (size() >= ClipboardImage.LAN_MAX_BYTES) throw IOException("Image too large")
                super.write(value)
            }
        }
        val valid = try { bitmap.compress(format, quality, output) } catch (_: IOException) { false }
        return if (valid && output.size() <= ClipboardImage.LAN_MAX_BYTES) output.toByteArray() else null
    }
}
