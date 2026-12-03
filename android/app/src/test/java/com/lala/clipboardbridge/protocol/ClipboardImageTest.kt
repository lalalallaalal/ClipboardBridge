package com.lala.clipboardbridge.protocol

import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Base64

class ClipboardImageTest {
    @get:Rule val temporary = TemporaryFolder()
    private val fixture get() = Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAIAAAACCAYAAABytg0kAAAAFElEQVR4nGP4z8DwHwgbGMA0EAAAP9cIeY8TiooAAAAASUVORK5CYII=")
    @Test fun lanAcceptsLargerPngButBleBoundsStayUnchanged() {
        val large = fixture + ByteArray(ClipboardImage.MAX_BYTES)
        assertThrows(IllegalArgumentException::class.java) { ClipboardImage(large) }
        val image = ClipboardImage(large, forLan = true)
        assertEquals(large.size, image.bytes.size)
        assertThrows(IllegalArgumentException::class.java) { ClipboardImage.fromBody(image.body()) }
    }
    @Test fun lanCacheAndPixelBoundsRejectOversizedInputs() {
        val pixels = fixture.also { bytes ->
            byteArrayOf(0,0,32,0,0,0,32,0).copyInto(bytes, 16)
        }
        assertThrows(IllegalArgumentException::class.java) { ClipboardImage(pixels, forLan = true) }
        val cache = ImageFiles(temporary.newFolder())
        assertThrows(IllegalArgumentException::class.java) { cache.store(ByteArray(ClipboardImage.LAN_MAX_BYTES + 1)) }
    }
    @Test fun rejectsInvalidMetadataAndSize() {
        val image = ClipboardImage(fixture)
        assertEquals(2, image.width); assertEquals(2, image.height)
        assertArrayEquals(fixture, ClipboardImage.fromBody(image.body()).bytes)
        assertThrows(IllegalArgumentException::class.java) { ClipboardImage.fromBody(image.body().also { it[2] = 3 }) }
        assertThrows(IllegalArgumentException::class.java) { ClipboardImage.fromBody(image.body().also { it[1] = 2 }) }
        assertThrows(IllegalArgumentException::class.java) { ClipboardImage(fixture.also { it[16] = 127 }) }
        assertThrows(IllegalArgumentException::class.java) { ClipboardImage(fixture + ByteArray(ClipboardImage.MAX_BYTES)) }
    }
    @Test fun lockedImageCopyUsesLatestItemAndHonorsOptOutAndDisconnect() {
        val buffer = IncomingClipboard()
        val image = IncomingClipboard.Item.Image("content://fixture/first.png", 2, 2, 77)
        buffer.receive("old", true); buffer.receive(image, true)
        assertNull(buffer.text); assertNull(buffer.pendingItem(true, true, false))
        assertEquals(image, buffer.pendingItem(true, true, true))
        buffer.receive("new text", true)
        assertEquals(IncomingClipboard.Item.Text("new text"), buffer.pendingItem(true, true, true))
        buffer.receive(image, true); buffer.disableAutomatic()
        assertNull(buffer.pendingItem(true, true, true))
        assertEquals(image, buffer.item)
        buffer.receive(image, true); buffer.clear()
        assertNull(buffer.item); assertNull(buffer.pendingItem(true, true, true))
    }
    @Test fun cacheKeepsCurrentAndPreviousUrisWithinFileAndByteLimits() {
        val directory = temporary.newFolder(); var time = 100000L
        val cache = ImageFiles(directory) { time }
        val first = cache.store(fixture); val second = cache.store(fixture)
        assertTrue(first.exists()); assertTrue(second.exists())
        var current: File = second
        repeat(10) { time++; current = cache.store(ByteArray(ClipboardImage.MAX_BYTES) { 7 }) }
        assertTrue(current.exists()); assertEquals(8, directory.listFiles()!!.size)
        assertTrue(directory.listFiles()!!.sumOf { it.length() } <= 4 * 1024 * 1024)
        assertTrue(directory.listFiles()!!.all { it.canonicalFile.parentFile == directory.canonicalFile && it.extension == "png" })
    }
    @Test fun cacheExpiresAndRemovesInterruptedWritesOnStartup() {
        val directory = temporary.newFolder(); var time = 100000L
        val first = ImageFiles(directory) { time }.store(fixture)
        File(directory, "interrupted.tmp").writeBytes(byteArrayOf(1))
        time += 86400000
        ImageFiles(directory) { time }
        assertFalse(first.exists()); assertTrue(directory.listFiles()!!.isEmpty())
    }
}
