package com.lala.clipboardbridge.capture

/** Provider generations exclude offline/pending old items even when timestamps are backdated. */
class MediaImageEpoch(val version: String, val generation: Long) {
    fun accepts(currentVersion: String, added: Long, pending: Boolean, trashed: Boolean): Boolean {
        require(currentVersion == version) { "Media index changed" }
        return added > generation && !pending && !trashed
    }
}

object ImageStorageAccess {
    fun allowed(allImages: Boolean, userUnlocked: Boolean, screenOff: Boolean, deviceLocked: Boolean) =
        userUnlocked && (allImages || !screenOff && !deviceLocked)
}
