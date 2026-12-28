package com.lala.clipboardbridge.sharing

import com.lala.clipboardbridge.lan.FileSink
import com.lala.clipboardbridge.protocol.FileNames
import com.lala.clipboardbridge.protocol.LanProtocol
import com.lala.clipboardbridge.protocol.ShareFile

/**
 * Files on their way from the Mac, independent of Android. Each part is stored as it arrives, so a file is never in memory
 * as a whole, and only a complete file becomes visible. Runs on the LAN worker; `report` is called there, too.
 */
class FileInbox(private val store: Store, private val report: (Event) -> Unit) : FileSink {
    interface Store {
        /** Throws if there is no room. */
        fun create(name: String, size: Long?): Target
    }
    interface Target {
        fun write(bytes: ByteArray)
        /** Makes the file visible, under another name if this one is taken. */
        fun finish(): Saved
        fun discard()
    }
    data class Saved(val uri: String, val name: String)
    enum class Reason { CANCELLED, LOST, NOT_SAVED }
    sealed interface Event {
        data class Progress(val file: ShareFile, val bytes: Long) : Event
        data class Stored(val file: ShareFile, val saved: Saved, val bytes: Long) : Event
        data class Stopped(val reason: Reason) : Event
    }
    /** `target` is null once writing has failed. The Mac may still have parts on their way. */
    private class Download(val file: ShareFile, var target: Target?, var size: Long = 0)
    private var current: Download? = null

    override fun receive(kind: Int, bytes: ByteArray): Int = when (kind) {
        LanProtocol.FILE -> begin(ShareFile.decode(bytes))
        LanProtocol.FILE_PART -> append(bytes)
        LanProtocol.FILE_END -> end(ShareFile.decodeEnd(bytes))
        else -> throw IllegalArgumentException("Unsupported file step")
    }
    override fun linkEnded() { if (drop()) report(Event.Stopped(Reason.LOST)) }

    private fun begin(file: ShareFile): Int {
        drop()
        val target = try { store.create(FileNames.clean(file.name), file.size) } catch (_: Exception) { return notSaved() }
        current = Download(file, target)
        report(Event.Progress(file, 0))
        return 0
    }
    private fun append(bytes: ByteArray): Int {
        val download = checkNotNull(current)
        require(download.size + bytes.size <= ShareFile.MAX_SIZE)
        download.size += bytes.size
        val target = download.target ?: return ShareFile.NOT_SAVED
        try { target.write(bytes) } catch (_: Exception) {
            download.target = null; discard(target) // Frees the space at once instead of when the Mac notices.
            return notSaved()
        }
        report(Event.Progress(download.file, download.size))
        return 0
    }
    private fun end(end: ShareFile.End): Int {
        val download = checkNotNull(current)
        if (end.complete) require(end.size == download.size)
        current = null
        val target = download.target ?: return ShareFile.NOT_SAVED
        if (!end.complete) { discard(target); report(Event.Stopped(Reason.CANCELLED)); return 0 }
        val saved = try { target.finish() } catch (_: Exception) { discard(target); return notSaved() }
        report(Event.Stored(download.file, saved, download.size))
        return 0
    }
    private fun notSaved(): Int { report(Event.Stopped(Reason.NOT_SAVED)); return ShareFile.NOT_SAVED }
    private fun drop(): Boolean {
        val target = current?.target
        current = null
        target?.let(::discard)
        return target != null
    }
    private fun discard(target: Target) { runCatching { target.discard() } }
}
