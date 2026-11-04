package com.lala.clipboardbridge.sharing

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.CancellationSignal
import androidx.core.graphics.scale
import com.lala.clipboardbridge.protocol.ClipboardImage
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer

object ShareReader {
    fun image(resolver: ContentResolver, uri: Uri, cancel: CancellationSignal): ClipboardImage {
        require(SharePolicy.validUri(uri.scheme, uri.authority, uri.toString().length))
        val source = resolver.openAssetFileDescriptor(uri, "r", cancel) ?: throw IOException("Image unavailable")
        val bytes = source.use { descriptor ->
            require(descriptor.declaredLength <= SharePolicy.MAX_SOURCE)
            descriptor.createInputStream().use { input ->
                cancel.setOnCancelListener { runCatching { input.close() } }
                try { SharePolicy.boundedRead(input) } finally { cancel.setOnCancelListener(null) }
            }
        }
        cancel.throwIfCanceled()
        val passthrough = PngPassthrough.clean(bytes, cancel::throwIfCanceled)
        var bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(passthrough ?: bytes))) { decoder, info, _ ->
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
            while (true) {
                cancel.throwIfCanceled()
                val output = object : ByteArrayOutputStream() {
                    override fun write(buffer: ByteArray, offset: Int, count: Int) {
                        if (size().toLong() + count > ClipboardImage.LAN_MAX_BYTES) throw IOException("PNG too large")
                        super.write(buffer, offset, count)
                    }
                    override fun write(value: Int) {
                        if (size() >= ClipboardImage.LAN_MAX_BYTES) throw IOException("PNG too large")
                        super.write(value)
                    }
                }
                val valid = try { bitmap.compress(Bitmap.CompressFormat.PNG, 100, output) } catch (_: IOException) { false }
                if (valid && output.size() <= ClipboardImage.LAN_MAX_BYTES) return ClipboardImage(output.toByteArray(), forLan = true)
                require(maxOf(bitmap.width, bitmap.height) > 320)
                val next = bitmap.scale(maxOf(1, (bitmap.width * 0.75).toInt()), maxOf(1, (bitmap.height * 0.75).toInt()), true)
                bitmap.recycle(); bitmap = next
            }
        } finally { bitmap.recycle() }
    }
}
