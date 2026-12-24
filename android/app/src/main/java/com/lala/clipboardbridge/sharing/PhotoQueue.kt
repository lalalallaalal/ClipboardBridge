package com.lala.clipboardbridge.sharing

/**
 * Order and progress of several photos shared together, independent of Android. One photo is on its way while the next
 * one is being prepared, so at most two are in memory. A photo that could not be delivered stays first in line: nothing
 * is resent on its own, the user continues with the rest. Single-threaded: callbacks must arrive on the caller's thread.
 */
class PhotoQueue<T>(val total: Int,
    private val prepare: (index: Int, done: (T?) -> Unit) -> Unit,
    private val send: (index: Int, photo: T, done: (Boolean) -> Unit) -> Boolean,
    private val changed: () -> Unit) {
    enum class Phase { WAITING, SENDING, PAUSED, FINISHED }
    var phase = Phase.WAITING
        private set
    var sent = 0
        private set
    /** Photos that could not be read. */
    var skipped = 0
        private set
    val remaining get() = total - sent - skipped
    /** A photo is on its way, also just after pausing. */
    val busy get() = sending
    private var next = 0
    private var preparing = false
    private var sending = false
    private val ready = ArrayDeque<Pair<Int, T>>()
    init { require(total > 0) }

    /** Starts, or continues with the photos that are left. */
    fun start() {
        if (phase == Phase.SENDING || phase == Phase.FINISHED) return
        phase = Phase.SENDING; changed(); advance()
    }
    /** The photo that is already on its way still counts when it arrives. */
    fun pause() {
        if (phase != Phase.SENDING) return
        phase = Phase.PAUSED; changed()
    }
    private fun advance() {
        if (remaining == 0 && !sending && phase != Phase.FINISHED) { phase = Phase.FINISHED; changed(); return }
        if (phase != Phase.SENDING) return
        if (!preparing && ready.isEmpty() && next < total) {
            val index = next++
            preparing = true
            prepare(index) { photo ->
                preparing = false
                if (photo == null) skipped++ else ready.addLast(index to photo)
                changed(); advance()
            }
        }
        if (sending || phase != Phase.SENDING) return
        val item = ready.removeFirstOrNull() ?: return
        sending = true
        val accepted = send(item.first, item.second) { delivered ->
            sending = false
            if (delivered) sent++ else { ready.addFirst(item); if (phase == Phase.SENDING) phase = Phase.PAUSED }
            changed(); advance()
        }
        if (!accepted) { sending = false; ready.addFirst(item); phase = Phase.PAUSED; changed(); return }
        advance() // Prepares the following photo meanwhile.
    }
}
