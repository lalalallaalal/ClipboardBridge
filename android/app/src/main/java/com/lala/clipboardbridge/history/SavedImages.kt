package com.lala.clipboardbridge.history

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Gallery album for images the user explicitly saves from shared history. */
object SavedImages {
    const val ALBUM = "Pictures/ClipboardBridge"
    private val stamp = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss", Locale.ROOT)

    /** Named after this device's local share time, not the moment of saving. */
    fun fileName(timestamp: Long, zone: ZoneId = ZoneId.systemDefault(), extension: String = "png"): String =
        "ClipboardBridge_" + Instant.ofEpochMilli(timestamp).atZone(zone).format(stamp) + "." + extension

    /** Saved copies were already shared once; the new-image watcher must not send them back to the Mac. */
    fun inAlbum(relativePath: String?): Boolean = relativePath?.trim('/').equals(ALBUM, ignoreCase = true)
}
