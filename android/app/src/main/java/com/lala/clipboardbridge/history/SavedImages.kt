package com.lala.clipboardbridge.history

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Gallery album for images the user explicitly saves from shared history. */
object SavedImages {
    const val ALBUM = "Pictures/ClipboardBridge"
    /** Files from the Mac. Pictures among them show up in the gallery, too. */
    const val DOWNLOADS = "Download/ClipboardBridge"
    private val stamp = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss", Locale.ROOT)

    /** Named after this device's local share time, not the moment of saving. */
    fun fileName(timestamp: Long, zone: ZoneId = ZoneId.systemDefault(), extension: String = "png"): String =
        "ClipboardBridge_" + Instant.ofEpochMilli(timestamp).atZone(zone).format(stamp) + "." + extension

    /** Both folders hold what was already shared once; the new-image watcher must not send it back to the Mac. */
    fun inAlbum(relativePath: String?): Boolean = relativePath?.trim('/').let { it.equals(ALBUM, ignoreCase = true) || it.equals(DOWNLOADS, ignoreCase = true) }
}
