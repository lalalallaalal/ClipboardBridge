package com.lala.clipboardbridge.capture

import org.junit.Assert.*
import org.junit.Test

class ScreenshotSelectionTest {
    private val wall = 10000L
    private fun file(id: String = "new", size: Long = 100, modified: Long = wall, name: String = "Screenshot_20261103.png",
        mime: String = "image/png") = CaptureFile(id, name, mime, size, modified)
    private fun armed() = ScreenshotSelection(wall).also { it.update(listOf(file("old")), 0) }
    @Test fun onlyTwoNarrowLocalScreenshotFoldersAreAllowed() {
        assertTrue(ScreenshotSelection.validTree("com.android.externalstorage.documents", "primary:DCIM/Screenshots"))
        assertTrue(ScreenshotSelection.validTree("com.android.externalstorage.documents", "primary:Pictures/Screenshots"))
        for (path in listOf("primary:", "primary:Pictures", "primary:DCIM", "primary:DCIM/Screenshots/sub",
            "primary:Pictures/Screenshots/..", "primary:Download", "sd:DCIM/Screenshots"))
            assertFalse(ScreenshotSelection.validTree("com.android.externalstorage.documents", path))
        assertFalse(ScreenshotSelection.validTree("other.provider", "primary:DCIM/Screenshots"))
    }
    @Test fun initialSnapshotAndEditsOfExistingFilesNeverSend() {
        val gate = armed()
        assertNull(gate.update(listOf(file("old", size = 200, modified = wall + 100)), 500))
        assertNull(gate.update(listOf(file("old", name = "Screenshot_renamed.png")), 800))
    }
    @Test fun newCaptureMustSettleAndCanOnlyBeConsumedOnce() {
        val gate = armed(); val item = file()
        assertNull(gate.update(listOf(item), 1))
        assertNull(gate.update(listOf(item), 180))
        assertEquals(item, gate.update(listOf(item), 181))
        gate.consume(item.id)
        repeat(5) { assertNull(gate.update(listOf(item), 1000L + it)) }
    }
    @Test fun incompleteWritesResetStabilityAndCannotSendZeroBytes() {
        val gate = armed()
        assertNull(gate.update(listOf(file(size = 0, modified = 0)), 0))
        assertNull(gate.update(listOf(file(size = 0, modified = 0)), 1000))
        assertNull(gate.update(listOf(file(size = 10)), 1100))
        assertNull(gate.update(listOf(file(size = 100)), 1250))
        assertNull(gate.update(listOf(file(size = 100)), 1400))
        assertEquals(100L, gate.update(listOf(file(size = 100)), 1430)?.size)
    }
    @Test fun burstKeepsLatestAndDoesNotSendSupersededItem() {
        val gate = armed(); val first = file("a"); val latest = file("b", modified = wall + 1)
        gate.update(listOf(first), 0)
        assertNull(gate.update(listOf(first, latest), 100))
        assertEquals("b", gate.update(listOf(first, latest), 280)?.id)
        gate.consume("b")
        assertNull(gate.update(listOf(first, latest), 1000))
    }
    @Test fun staleFutureUnsupportedAndOversizeFilesAreExcluded() {
        val values = listOf(file("stale", modified = wall - 1000), file("future", modified = wall + 100000),
            file("photo", name = "IMG_20261103.jpg"), file("video", mime = "video/mp4"),
            file("big", size = 32L * 1024 * 1024 + 1), file("unknown", size = -1))
        val gate = armed()
        assertNull(gate.update(values, 0))
        assertNull(gate.update(values, 1000))
    }
    @Test fun reconnectRebaselinesOfflineCapturesAndDoesNotReplay() {
        val offline = file("offline", modified = wall + 1000)
        val newSession = ScreenshotSelection(wall + 1000)
        assertNull(newSession.update(listOf(offline), 0, wall + 1000))
        assertNull(newSession.update(listOf(offline), 500, wall + 1000))
    }
    @Test fun pendingDeletedOrTimedOutItemNeverReappears() {
        val gate = armed(); val item = file()
        gate.update(listOf(item), 0); assertNull(gate.update(emptyList(), 500))
        assertNull(gate.update(listOf(item), 1000))
        val stalled = armed(); stalled.update(listOf(file(size = 0)), 0)
        assertNull(stalled.update(listOf(file(size = 0)), 10000))
        assertNull(stalled.update(listOf(file()), 11000))
    }
    @Test fun longConnectionDoesNotExpireAfterOneDay() {
        val gate = armed(); val nowWall = wall + 48L * 60 * 60 * 1000; val item = file(modified = nowWall)
        assertNull(gate.update(listOf(item), 1000, nowWall))
        assertEquals(item, gate.update(listOf(item), 1180, nowWall))
    }
    @Test fun directoryAndDedupMemoryAreBounded() {
        val gate = armed()
        assertThrows(IllegalArgumentException::class.java) {
            gate.update((0..ScreenshotSelection.MAX_FILES).map { file(it.toString()) }, 1)
        }
        val bounded = ScreenshotSelection(wall)
        repeat(2) { batch ->
            bounded.update((0 until 10000).map { file((it + batch * 10000).toString()) }, batch.toLong())
        }
        assertThrows(IllegalArgumentException::class.java) { bounded.update(listOf(file("overflow")), 3) }
    }
    @Test fun allImageModeAcceptsCameraDownloadsAndSupportedPhotoFormats() {
        for ((name, mime) in listOf("IMG_123.jpg" to "image/jpeg", "download.png" to "image/png", "camera.heic" to "image/heic")) {
            val gate = ScreenshotSelection(wall, allImages = true); gate.update(emptyList(), 0)
            val item = file(name = name, mime = mime, modified = wall - 100000).copy(addedGeneration = 101)
            assertNull(gate.update(listOf(item), 1))
            assertEquals(item, gate.update(listOf(item), 181))
        }
    }
    @Test fun allImageOrderingUsesGenerationAndNumericIdRatherThanBackdatedDates() {
        val gate = ScreenshotSelection(wall, allImages = true); gate.update(emptyList(), 0)
        val a = file("content://media/9", name = "a.jpg").copy(addedGeneration = 100)
        val b = file("content://media/10", name = "b.jpg").copy(addedGeneration = 100)
        gate.update(listOf(a, b), 1)
        assertEquals(b, gate.update(listOf(a, b), 181))
    }
    @Test fun changedMetadataRestartsStabilityEvenWhenSizeStaysTheSame() {
        val gate = armed(); val item = file()
        gate.update(listOf(item), 0)
        assertNull(gate.update(listOf(item.copy(changed = 2)), 170))
        assertNull(gate.update(listOf(item.copy(changed = 2)), 340))
        assertNotNull(gate.update(listOf(item.copy(changed = 2)), 350))
    }
}
