package com.lala.clipboardbridge.capture

/** A completed worker must not time out while its main-thread callback is waiting to run. */
class ImageScanDeadline(now: Long) {
    companion object {
        const val QUERY_MS = 10_000L
        const val PREPARATION_MS = 60_000L
    }
    private var due = now + QUERY_MS
    private var finished = false
    @Volatile var timedOut = false; private set

    @Synchronized fun preparing(now: Long): Boolean {
        if (finished || timedOut) return false
        due = now + PREPARATION_MS
        return true
    }

    /** null = no watchdog needed; zero = cancel this attempt; positive = check again later. */
    @Synchronized fun remaining(now: Long): Long? {
        if (finished || timedOut) return null
        val remaining = (due - now).coerceAtLeast(0)
        if (remaining == 0L) timedOut = true
        return remaining
    }

    @Synchronized fun finish() { finished = true }
}
