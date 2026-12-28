package com.lala.clipboardbridge.sharing

import com.lala.clipboardbridge.protocol.LanProtocol
import com.lala.clipboardbridge.protocol.ShareFile
import com.lala.clipboardbridge.protocol.ShareGroup
import com.lala.clipboardbridge.sharing.FileInbox.Event
import com.lala.clipboardbridge.sharing.FileInbox.Reason
import java.io.ByteArrayOutputStream
import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class FileInboxTest {
    private inner class Memory(val name: String) : FileInbox.Target {
        val bytes = ByteArrayOutputStream(); var state = "open"
        override fun write(bytes: ByteArray) { if (full) throw IOException(); this.bytes.write(bytes) }
        override fun finish(): FileInbox.Saved { if (full) throw IOException(); state = "saved"; return FileInbox.Saved("content://$name", name) }
        override fun discard() { state = "gone" }
    }
    private var full = false
    private val files = ArrayList<Memory>()
    private val events = ArrayList<Event>()
    private val inbox = FileInbox(object : FileInbox.Store {
        override fun create(name: String, size: Long?): FileInbox.Target { if (full) throw IOException(); return Memory(name).also(files::add) }
    }, events::add)
    private fun begin(name: String = "a.pdf", size: Long? = 6) = inbox.receive(LanProtocol.FILE, ShareFile(ShareGroup(ByteArray(8), 1, 0), name, size).body())
    private fun part(size: Int = 3) = inbox.receive(LanProtocol.FILE_PART, ByteArray(size) { 7 })
    private fun end(size: Long, complete: Boolean = true) = inbox.receive(LanProtocol.FILE_END, ShareFile.end(complete, size))
    private fun rejected(action: () -> Unit) = assertTrue(runCatching(action).isFailure)

    @Test fun aCompleteFileIsSavedUnderACleanName() {
        assertEquals(0, begin("../.x/보고서.pdf")); assertEquals(0, part()); assertEquals(0, part()); assertEquals("open", files.single().state)
        assertEquals(0, end(6)); assertEquals("saved", files.single().state); assertEquals(6, files.single().bytes.size())
        assertFalse(files.single().name.contains('/')); assertFalse(files.single().name.startsWith("."))
        assertEquals(listOf(0L, 3L, 6L), events.filterIsInstance<Event.Progress>().map { it.bytes })
        assertEquals(6L, (events.last() as Event.Stored).bytes)
        inbox.linkEnded(); assertEquals("saved", files.single().state); assertTrue(events.last() is Event.Stored)
    }
    @Test fun anEmptyFileIsStillAFile() { begin(size = 0); assertEquals(0, end(0)); assertEquals("saved", files.single().state) }
    @Test fun nothingIsLeftOfAnUnfinishedFile() {
        begin(); part(); assertEquals(0, end(3, complete = false))
        assertEquals("gone", files.last().state); assertEquals(Event.Stopped(Reason.CANCELLED), events.last())
        begin(); part(); inbox.linkEnded()
        assertEquals("gone", files.last().state); assertEquals(Event.Stopped(Reason.LOST), events.last())
        begin(); part(); begin("b.pdf") // The Mac started over.
        assertEquals(listOf("gone", "gone", "gone", "open"), files.map { it.state })
    }
    @Test fun aFullPhoneIsReportedOnceAndPartsOnTheirWayAreAnswered() {
        full = true; assertEquals(ShareFile.NOT_SAVED, begin()); assertEquals(listOf<Event>(Event.Stopped(Reason.NOT_SAVED)), events)
        full = false; events.clear(); begin(); part(); full = true
        assertEquals(ShareFile.NOT_SAVED, part()); assertEquals("gone", files.last().state)
        assertEquals(ShareFile.NOT_SAVED, part()); assertEquals(ShareFile.NOT_SAVED, end(9, complete = false))
        assertEquals(1, events.count { it is Event.Stopped })
        full = false; assertEquals(0, begin()); part(); full = true; assertEquals(ShareFile.NOT_SAVED, end(3))
        assertEquals("gone", files.last().state)
    }
    @Test fun stepsOutOfOrderEndTheLink() {
        rejected { part() }; rejected { end(0) }
        begin(); part(); rejected { end(4) }
        inbox.linkEnded(); assertEquals("gone", files.single().state)
        rejected { inbox.receive(LanProtocol.PHONE_FILE, ByteArray(30)) }
    }
}
