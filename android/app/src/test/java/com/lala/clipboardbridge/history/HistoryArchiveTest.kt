package com.lala.clipboardbridge.history

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.UUID
import javax.crypto.spec.SecretKeySpec

class HistoryArchiveTest {
    @get:Rule val temporary = TemporaryFolder()
    private val key = SecretKeySpec(ByteArray(32) { 0x42 }, "AES")
    private val now = 2_000_000_000_000L
    private fun record(offset: Long = 0, id: UUID = UUID.randomUUID()) = HistoryRecord(id, now + offset,
        HistoryDirection.TO_PHONE, HistoryKind.TEXT, "public history fixture 123 🙂".toByteArray())
    @Test fun encryptedRecordSurvivesRestartWithoutPlaintext() {
        val dir = temporary.newFolder(); val entry = record()
        HistoryArchive(dir, key, { now }).append(entry)
        assertFalse(String(File(dir,"${entry.id}.cbh").readBytes(), Charsets.ISO_8859_1).contains("public history fixture"))
        val restored = HistoryArchive(dir, key, { now })
        assertEquals(listOf(entry.id), restored.list().map { it.id })
        assertArrayEquals(entry.payload, restored.read(entry.id).payload)
    }
    @Test fun newestFirstCountAndDuplicateId() {
        val store = HistoryArchive(temporary.newFolder(), key, { now }, maxCount = 2)
        val a = record(-3); val b = record(-1); val c = record(-2)
        listOf(a,b,c,b).forEach(store::append)
        assertEquals(listOf(b.id,c.id),store.list().map { it.id })
        assertThrows(Exception::class.java) { store.read(a.id) }
    }
    @Test fun expirationAndSingleEntrySizeLimit() {
        val dir = temporary.newFolder(); val entry = record(); var clock = now
        val store = HistoryArchive(dir,key,{clock},retention=10)
        store.append(entry); clock += 10
        assertTrue(store.list().isEmpty()); assertThrows(Exception::class.java) { store.read(entry.id) }
        assertThrows(IllegalArgumentException::class.java) { HistoryArchive(dir,key,{now},maxBytes=1).append(entry) }
    }
    @Test fun byteBudgetEvictsOldest() {
        val dir = temporary.newFolder(); val a = record(-2)
        HistoryArchive(dir,key,{now}).append(a)
        val budget = File(dir,"${a.id}.cbh").length() + 16
        val store = HistoryArchive(dir,key,{now},maxBytes=budget)
        val b = record(-1); store.append(b)
        assertEquals(listOf(b.id),store.list().map { it.id })
    }
    @Test fun tamperingWrongKeyAndFilenameSubstitutionFailClosed() {
        val dir = temporary.newFolder(); val entry = record(); val store = HistoryArchive(dir,key,{now});store.append(entry)
        val file = File(dir,"${entry.id}.cbh"); val other = UUID.randomUUID()
        file.copyTo(File(dir,"$other.cbh"))
        assertThrows(Exception::class.java) { store.read(other) }
        val wrong = HistoryArchive(dir,SecretKeySpec(ByteArray(32) { 1 },"AES"),{now})
        assertTrue(wrong.damagedFiles)
        assertThrows(Exception::class.java) { wrong.read(entry.id) }
        file.writeBytes(file.readBytes().also { it[15] = (it[15].toInt() xor 1).toByte() })
        assertThrows(Exception::class.java) { store.read(entry.id) }
        assertThrows(IllegalStateException::class.java) { wrong.append(record()) }
    }
    @Test fun deleteAndClearSurviveRestartLeaveUnrelatedFiles() {
        val dir=temporary.newFolder();val store=HistoryArchive(dir,key,{now});val a=record();val b=record(-1)
        store.append(a);store.append(b);store.delete(a.id)
        assertEquals(listOf(b.id),HistoryArchive(dir,key,{now}).list().map { it.id })
        val unrelated=File(dir,"unrelated.txt").apply { writeText("public") }
        store.clear()
        assertTrue(HistoryArchive(dir,key,{now}).list().isEmpty());assertTrue(unrelated.exists())
    }
    @Test fun imageAndThumbnailRestoreInvalidBodiesRejected() {
        val png=java.util.Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAIAAAACCAYAAABytg0kAAAAFElEQVR4nGP4z8DwHwgbGMA0EAAAP9cIeY8TiooAAAAASUVORK5CYII=")
        val store=HistoryArchive(temporary.newFolder(),key,{now})
        val image=HistoryRecord(timestamp=now,direction=HistoryDirection.TO_PHONE,kind=HistoryKind.IMAGE,payload=png,thumbnail=png)
        store.append(image);assertArrayEquals(png,store.read(image.id).payload);assertArrayEquals(png,store.read(image.id).thumbnail)
        assertThrows(IllegalArgumentException::class.java) { store.append(record().copy(payload=byteArrayOf())) }
        assertThrows(IllegalArgumentException::class.java) { store.append(image.copy(id=UUID.randomUUID(),payload=byteArrayOf(1))) }
    }
    @Test fun filesKeepOnlyTheirNameAndSize() {
        val dir = temporary.newFolder()
        val file = HistoryRecord(timestamp = now, direction = HistoryDirection.TO_MAC, kind = HistoryKind.FILE, payload = HistoryFile("영상.mp4", 700_000_000).body())
        HistoryArchive(dir, key, { now }).append(file)
        val restored = HistoryArchive(dir, key, { now })
        assertFalse(restored.damagedFiles)
        val row = restored.list().single()
        assertEquals(HistoryKind.FILE, row.kind); assertEquals("영상.mp4", row.preview); assertEquals(700_000_000, row.bytes)
        assertTrue(File(dir, "${file.id}.cbh").length() < 200)
        assertThrows(IllegalArgumentException::class.java) { restored.append(file.copy(id = UUID.randomUUID(), payload = ByteArray(8))) }
    }
    @Test fun jpegPhotoRestoresAndMetadataBearingJpegIsRejected() {
        val jpeg=com.lala.clipboardbridge.protocol.JpegFixture.bytes
        val dir=temporary.newFolder()
        val photo=HistoryRecord(timestamp=now,direction=HistoryDirection.TO_MAC,kind=HistoryKind.IMAGE,payload=jpeg)
        HistoryArchive(dir,key,{now}).append(photo)
        val restored=HistoryArchive(dir,key,{now})
        assertFalse(restored.damagedFiles);assertArrayEquals(jpeg,restored.read(photo.id).payload)
        val exif=jpeg.copyOfRange(0,2)+byteArrayOf(-1,-31,0,8,69,120,105,102,0,0)+jpeg.copyOfRange(2,jpeg.size)
        assertThrows(IllegalArgumentException::class.java) { restored.append(photo.copy(id=UUID.randomUUID(),payload=exif)) }
    }
}
