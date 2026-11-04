package com.lala.clipboardbridge.capture

import java.util.Locale

data class CaptureFile(val id: String, val name: String, val mime: String, val size: Long, val modified: Long,
    val changed: Long = 0, val addedGeneration: Long = 0)

/** One connected/unlocked epoch; old IDs and consumed captures never become new again. */
class ScreenshotSelection(private val armedWallTime: Long, private val allImages: Boolean = false) {
    companion object {
        const val MAX_FILES = 10000
        const val MAX_KNOWN = 20000
        const val STABLE_MS = 180L
        const val MAX_WAIT_MS = 10000L
        fun validTree(authority: String?, documentId: String) =
            authority == "com.android.externalstorage.documents" &&
                documentId in setOf("primary:Pictures/Screenshots", "primary:DCIM/Screenshots")
    }
    private val known = HashSet<String>()
    private var initialized = false
    private var pending: CaptureFile? = null
    private var firstSeen = 0L
    private var stableSince = 0L
    val waiting get() = pending != null

    fun update(files: List<CaptureFile>, now: Long, wallNow: Long = armedWallTime): CaptureFile? {
        require(files.size <= MAX_FILES)
        if (!initialized) {
            known.addAll(files.map { it.id }); initialized = true
            return null
        }
        val fresh = files.filter { !known.contains(it.id) }
        known.addAll(fresh.map { it.id })
        require(known.size <= MAX_KNOWN)
        val latest = fresh.filter { eligible(it, wallNow) }
            .maxWithOrNull(compareBy<CaptureFile> { if (allImages) it.addedGeneration else it.modified }
                .thenBy { it.id.substringAfterLast('/').toLongOrNull() ?: -1 }.thenBy { it.id })
        val previous = pending
        if (latest != null) {
            pending = latest; firstSeen = now; stableSince = now
        } else if (previous != null) {
            val updated = files.firstOrNull { it.id == previous.id }
            if (updated == null || !eligible(updated, wallNow) || now - firstSeen >= MAX_WAIT_MS) pending = null
            else if (updated != previous) { pending = updated; stableSince = now }
        }
        val current = pending ?: return null
        return current.takeIf { it.size > 0 && (allImages || it.modified > 0) && now - stableSince >= STABLE_MS }
    }
    fun consume(id: String) { if (pending?.id == id) pending = null }
    private fun eligible(file: CaptureFile, wallNow: Long): Boolean {
        val name = file.name.lowercase(Locale.ROOT)
        return (allImages || name.startsWith("screenshot_") || name.startsWith("screenshot-") ||
            name.startsWith("screenshot ") || name.startsWith("스크린샷_")) &&
            file.mime in setOf("image/png", "image/jpeg", "image/webp", "image/heic", "image/heif",
                "image/avif", "image/gif", "image/bmp", "image/x-ms-bmp") &&
            file.size in 0..(32L * 1024 * 1024) &&
            (allImages || (file.modified == 0L || file.modified >= armedWallTime / 1000 * 1000) &&
                file.modified <= wallNow + 2000)
    }
}
