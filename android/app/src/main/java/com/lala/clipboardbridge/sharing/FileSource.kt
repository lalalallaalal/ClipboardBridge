package com.lala.clipboardbridge.sharing

import android.content.ContentResolver
import android.content.res.AssetFileDescriptor
import android.net.Uri
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import com.lala.clipboardbridge.protocol.FileNames
import com.lala.clipboardbridge.protocol.LanProtocol
import com.lala.clipboardbridge.protocol.SecureProtocol
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.Executors

/** A shared file that is read from its app while it is being sent. Nothing is copied to this app's storage. */
class FileSource(private val resolver: ContentResolver, private val uri: Uri, first: AssetFileDescriptor, val name: String) : Closeable {
    /** Null when the other app does not know it. */
    val size: Long? = first.length.takeIf { it >= 0 }
    private var unused: AssetFileDescriptor? = first
    private var reader: Reader? = null

    /** Reads from the beginning. Sending again after a lost link has to open the file again. */
    fun reader(): Reader {
        reader?.close()
        val descriptor = unused; unused = null
        return Reader { descriptor ?: resolver.openAssetFileDescriptor(uri, "r") ?: throw IOException("File unavailable") }.also { reader = it }
    }
    override fun close() {
        reader?.close(); reader = null
        unused?.let { runCatching { it.close() } }; unused = null
    }

    /** Has its own thread: an app that stops delivering must not hold up anything else. */
    class Reader(private val open: () -> AssetFileDescriptor) : Closeable {
        private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "ClipboardBridge-File").apply { isDaemon = true } }
        private var input: InputStream? = null // Worker only.
        private var closed = false
        /** `done` runs on the reading thread. */
        fun next(done: (Result<FileUpload.Part?>) -> Unit) {
            if (closed) return
            worker.execute { done(runCatching { part() }) }
        }
        private fun part(): FileUpload.Part? {
            val source = input ?: open().createInputStream().also { input = it }
            val buffer = ByteArray(LanProtocol.MAX_FILE_PART); var used = 0
            while (used < buffer.size) {
                val count = source.read(buffer, used, buffer.size - used)
                if (count < 0) break
                used += count
            }
            if (used == 0) return null
            val bytes = if (used == buffer.size) buffer else buffer.copyOf(used)
            return FileUpload.Part(bytes, SecureProtocol.hash(bytes))
        }
        override fun close() {
            if (closed) return
            closed = true
            worker.execute { runCatching { input?.close() } }; worker.shutdown()
        }
    }
    companion object {
        /** What the other app calls the file, with an extension the Mac can open it by. */
        fun name(resolver: ContentResolver, uri: Uri, mime: String?): String {
            val given = try {
                resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
            } catch (_: Exception) { null }
            val name = FileNames.clean(given)
            if (name.lastIndexOf('.') > 0) return name
            val extension = mime?.let(MimeTypeMap.getSingleton()::getExtensionFromMimeType) ?: return name
            return FileNames.clean("$name.$extension")
        }
    }
}
