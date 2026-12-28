package com.lala.clipboardbridge.history

import org.junit.Assert.*
import org.junit.Test
import java.time.ZoneId

class SavedImagesTest {
    @Test fun fileNameUsesLocalShareTimeAndPngExtension() {
        val shared = 2_000_000_000_000L // 2033-05-18 03:33:20 UTC
        assertEquals("ClipboardBridge_20330518_033320.png", SavedImages.fileName(shared, ZoneId.of("UTC")))
        assertEquals("ClipboardBridge_20330518_123320.png", SavedImages.fileName(shared, ZoneId.of("Asia/Seoul")))
        assertEquals("ClipboardBridge_20330518_033320.jpg", SavedImages.fileName(shared, ZoneId.of("UTC"), "jpg"))
    }
    @Test fun savedAlbumIsRecognizedAsStoredByTheMediaLibrary() {
        assertTrue(SavedImages.inAlbum("Pictures/ClipboardBridge/"))
        assertTrue(SavedImages.inAlbum("Pictures/ClipboardBridge"))
        assertTrue(SavedImages.inAlbum("pictures/clipboardbridge/"))
        assertTrue(SavedImages.inAlbum("Download/ClipboardBridge/")) // Pictures the Mac sent as files.
    }
    @Test fun cameraDownloadsScreenshotsAndUnknownFoldersStayEligibleForAutoSend() {
        assertFalse(SavedImages.inAlbum(null))
        assertFalse(SavedImages.inAlbum(""))
        assertFalse(SavedImages.inAlbum("DCIM/Camera/"))
        assertFalse(SavedImages.inAlbum("DCIM/Screenshots/"))
        assertFalse(SavedImages.inAlbum("Download/"))
        assertFalse(SavedImages.inAlbum("Download/Other/"))
        assertFalse(SavedImages.inAlbum("Pictures/"))
        assertFalse(SavedImages.inAlbum("Pictures/ClipboardBridge/Other/"))
        assertFalse(SavedImages.inAlbum("Pictures/ClipboardBridge2/"))
    }
}
