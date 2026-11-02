package com.lala.clipboardbridge.protocol

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID

/** Private clipboard cache, not history. Keeps old URIs briefly usable across reconnects. */
class ImageFiles(private val directory: File, private val clock: () -> Long = System::currentTimeMillis) {
    init { cleanup() }
    fun store(bytes: ByteArray): File {
        require(bytes.size in 1..ClipboardImage.LAN_MAX_BYTES)
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("Image cache unavailable")
        val name = UUID.randomUUID().toString()
        val temporary = File(directory, "$name.tmp")
        val destination = File(directory, "$name.png")
        try {
            FileOutputStream(temporary).use { it.write(bytes); it.fd.sync() }
            if (!temporary.renameTo(destination)) throw IOException("Image cache write failed")
            destination.setLastModified(clock())
            cleanup(keep = destination)
            return destination
        } finally { temporary.delete() }
    }
    private fun cleanup(keep: File? = null) {
        val files = directory.listFiles()?.filter { it.isFile } ?: return
        val now = clock()
        for (file in files) if (file != keep && (file.extension == "tmp" || now - file.lastModified() >= 86_400_000L)) file.delete()
        var count = 0; var bytes = 0L
        for (file in files.filter { it.exists() && it.extension == "png" }
            .sortedWith(compareByDescending<File> { it == keep }.thenByDescending { it.lastModified() })) {
            count++; bytes += file.length()
            if (count > 8 || bytes > 64 * 1024 * 1024) file.delete()
        }
    }
}
