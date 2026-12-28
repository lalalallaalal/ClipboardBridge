package com.lala.clipboardbridge.sharing

import com.lala.clipboardbridge.protocol.LanPhoneOutbox
import com.lala.clipboardbridge.protocol.LanProtocol
import com.lala.clipboardbridge.protocol.ShareFile

/**
 * One file on its way to the Mac, independent of Android: announce it, send it in parts, then say it is complete. The
 * file is never in memory as a whole. Single-threaded: callbacks must arrive on the caller's thread.
 */
class FileUpload(private val file: ShareFile,
    /** The next part, or null at the end of the file. */
    private val read: (done: (Result<Part?>) -> Unit) -> Unit,
    /** Gets the Mac's status, or null when the link was lost. */
    private val send: (kind: Int, part: Part, done: (Int?) -> Unit) -> Boolean,
    private val progress: (Long) -> Unit,
    private val finished: (End) -> Unit) {
    /** `digest` is worked out where the part is read, so that the main thread does not have to. */
    class Part(val bytes: ByteArray, val digest: ByteArray? = null)
    enum class Reason { SENT, LOST, CANCELLED, UNREADABLE, TOO_LARGE, NOT_SAVED }
    data class End(val reason: Reason, val bytes: Long = 0, val copied: Boolean = false)
    private var stop: Reason? = null
    private var announced = false
    private var reading = false
    private var ending = false
    private var over = false
    private var inFlight = 0
    private var total = 0L
    private var arrived = 0L

    fun start() = transmit(LanProtocol.PHONE_FILE, Part(file.body())) { status ->
        if (status == ShareFile.NOT_SAVED) finish(Reason.NOT_SAVED) else { announced = true; advance() }
    }
    /** Tells the Mac to throw away what it has. A file that is already complete still counts. */
    fun cancel() {
        if (over || ending) return
        if (stop == null) stop = Reason.CANCELLED
        if (announced) end(complete = false) // Without waiting for a read that may never return.
    }
    private fun advance() {
        if (over || ending) return
        if (stop != null) { end(complete = false); return }
        if (reading || inFlight >= LanPhoneOutbox.WINDOW) return
        reading = true
        read { result ->
            reading = false
            if (over || ending) return@read
            val part = result.getOrElse { if (stop == null) stop = Reason.UNREADABLE; null }
            if (part != null && total + part.bytes.size > ShareFile.MAX_SIZE && stop == null) stop = Reason.TOO_LARGE
            when {
                stop != null -> end(complete = false)
                part == null -> end(complete = true)
                else -> {
                    total += part.bytes.size; inFlight++
                    transmit(LanProtocol.PHONE_FILE_PART, part) { status ->
                        inFlight--
                        if (status == ShareFile.NOT_SAVED) { if (!ending && stop == null) stop = Reason.NOT_SAVED }
                        else { arrived += part.bytes.size; if (stop == null) progress(arrived) }
                        advance()
                    }
                    advance()
                }
            }
        }
    }
    private fun end(complete: Boolean) {
        ending = true
        transmit(LanProtocol.PHONE_FILE_END, Part(ShareFile.end(complete, total))) { status ->
            finish(stop ?: if (status == ShareFile.NOT_SAVED) Reason.NOT_SAVED else Reason.SENT, status == 1)
        }
    }
    private fun transmit(kind: Int, part: Part, answered: (Int) -> Unit) {
        if (over) return
        val accepted = send(kind, part) { status -> if (!over) { if (status == null) finish(Reason.LOST) else answered(status) } }
        if (!accepted) finish(Reason.LOST)
    }
    private fun finish(reason: Reason, copied: Boolean = false) {
        if (over) return
        over = true; finished(End(reason, total, copied))
    }
}
