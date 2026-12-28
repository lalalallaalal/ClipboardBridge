package com.lala.clipboardbridge.sharing

import com.lala.clipboardbridge.protocol.LanPhoneOutbox
import com.lala.clipboardbridge.protocol.LanProtocol
import com.lala.clipboardbridge.protocol.ShareFile
import com.lala.clipboardbridge.protocol.ShareGroup
import org.junit.Assert.*
import org.junit.Test

class FileUploadTest {
    private val sent = ArrayDeque<Pair<Int, (Int?) -> Unit>>()
    private val log = ArrayList<Pair<Int, ByteArray>>()
    private var read: ((Result<FileUpload.Part?>) -> Unit)? = null
    private var linked = true
    private val arrived = ArrayList<Long>()
    private val ends = ArrayList<FileUpload.End>()
    private fun upload(size: Long? = 6) = FileUpload(ShareFile(ShareGroup(ByteArray(8), 1, 0), "a.bin", size),
        { assertNull(read); read = it }, { kind, part, done -> if (linked) { sent.addLast(kind to done); log.add(kind to part.bytes) }; linked },
        arrived::add, ends::add)
    private fun part(size: Int = 3) = read!!.also { read = null }(Result.success(FileUpload.Part(ByteArray(size))))
    private fun finishReading() = read!!.also { read = null }(Result.success(null))
    private fun answer(kind: Int, status: Int? = 0) = sent.removeFirst().let { (sentKind, done) -> assertEquals(kind, sentKind); done(status) }

    @Test fun announcesSendsPartsAndConfirmsTheRealSize() {
        upload().start(); assertNull(read) // Nothing is read before the Mac is ready.
        answer(LanProtocol.PHONE_FILE); part(); part(); finishReading()
        answer(LanProtocol.PHONE_FILE_PART); answer(LanProtocol.PHONE_FILE_PART)
        assertTrue(ends.isEmpty()); answer(LanProtocol.PHONE_FILE_END, 1)
        assertEquals(listOf(FileUpload.End(FileUpload.Reason.SENT, 6, copied = true)), ends)
        assertArrayEquals(ShareFile.end(true, 6), log.last().second); assertEquals(listOf(3L, 6L), arrived)
    }
    @Test fun holdsOnlyAFewPartsInMemory() {
        upload(null).start(); answer(LanProtocol.PHONE_FILE)
        repeat(LanPhoneOutbox.WINDOW) { part() }
        assertNull(read); answer(LanProtocol.PHONE_FILE_PART); assertNotNull(read)
    }
    @Test fun anEmptyFileIsStillAFile() {
        upload(0).start(); answer(LanProtocol.PHONE_FILE); finishReading(); answer(LanProtocol.PHONE_FILE_END, 0)
        assertEquals(listOf(FileUpload.End(FileUpload.Reason.SENT)), ends)
    }
    @Test fun cancellingDoesNotWaitForAStalledRead() {
        val upload = upload(); upload.start(); answer(LanProtocol.PHONE_FILE); part()
        upload.cancel(); upload.cancel()
        assertArrayEquals(ShareFile.end(false, 3), log.last().second)
        part() // Comes too late and is ignored.
        answer(LanProtocol.PHONE_FILE_PART); answer(LanProtocol.PHONE_FILE_END)
        assertEquals(FileUpload.Reason.CANCELLED, ends.single().reason); assertEquals(3, log.size)
        val early = upload(); early.start(); early.cancel(); answer(LanProtocol.PHONE_FILE); answer(LanProtocol.PHONE_FILE_END)
        assertEquals(FileUpload.Reason.CANCELLED, ends.last().reason)
    }
    @Test fun problemsOnEitherSideEndTheFileOnce() {
        upload().start(); answer(LanProtocol.PHONE_FILE, ShareFile.NOT_SAVED)
        assertEquals(FileUpload.Reason.NOT_SAVED, ends.removeLast().reason)
        upload().start(); answer(LanProtocol.PHONE_FILE); part(); part()
        answer(LanProtocol.PHONE_FILE_PART, ShareFile.NOT_SAVED); answer(LanProtocol.PHONE_FILE_PART, ShareFile.NOT_SAVED)
        answer(LanProtocol.PHONE_FILE_END, ShareFile.NOT_SAVED)
        assertEquals(FileUpload.Reason.NOT_SAVED, ends.removeLast().reason); read = null
        upload().start(); answer(LanProtocol.PHONE_FILE)
        read!!.also { read = null }(Result.failure(java.io.IOException()))
        assertArrayEquals(ShareFile.end(false, 0), log.last().second); answer(LanProtocol.PHONE_FILE_END)
        assertEquals(FileUpload.Reason.UNREADABLE, ends.removeLast().reason)
        upload().start(); answer(LanProtocol.PHONE_FILE); part(); part()
        answer(LanProtocol.PHONE_FILE_PART, null); answer(LanProtocol.PHONE_FILE_PART, null)
        assertEquals(FileUpload.Reason.LOST, ends.single().reason); ends.clear(); read = null
        linked = false; upload().start()
        assertEquals(FileUpload.Reason.LOST, ends.single().reason)
    }
}
