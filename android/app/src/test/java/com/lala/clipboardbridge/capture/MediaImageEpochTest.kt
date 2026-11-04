package com.lala.clipboardbridge.capture

import org.junit.Assert.*
import org.junit.Test

class MediaImageEpochTest {
    @Test fun onlyInsertionsAfterConnectedBaselineCanSend() {
        val epoch = MediaImageEpoch("v1", 100)
        assertFalse(epoch.accepts("v1", 99, false, false))
        assertFalse(epoch.accepts("v1", 100, false, false))
        assertTrue(epoch.accepts("v1", 101, false, false))
    }
    @Test fun pendingAndTrashedNewImagesWaitForReadyAndOldPendingRowsNeverReplay() {
        val epoch = MediaImageEpoch("v1", 100)
        assertFalse(epoch.accepts("v1", 101, true, false))
        assertFalse(epoch.accepts("v1", 101, false, true))
        assertTrue(epoch.accepts("v1", 101, false, false))
        assertFalse(epoch.accepts("v1", 99, false, false))
    }
    @Test fun providerResetFailsClosedInsteadOfTreatingOldImagesAsNew() {
        assertThrows(IllegalArgumentException::class.java) {
            MediaImageEpoch("v1", 100).accepts("v2", 1000, false, false)
        }
    }
    @Test fun reconnectionExcludesEverythingInsertedWhileOffline() {
        assertFalse(MediaImageEpoch("v1", 200).accepts("v1", 199, false, false))
        assertTrue(MediaImageEpoch("v1", 200).accepts("v1", 201, false, false))
    }
    @Test fun firstUnlockIsAlwaysRequiredEvenForFullImageMode() {
        assertFalse(ImageStorageAccess.allowed(true, false, false, false))
        assertFalse(ImageStorageAccess.allowed(false, false, false, false))
    }
    @Test fun fullModeCanReadNewBackgroundDownloadsAfterLockButFolderModePauses() {
        assertTrue(ImageStorageAccess.allowed(true, true, true, true))
        assertFalse(ImageStorageAccess.allowed(false, true, true, true))
        assertTrue(ImageStorageAccess.allowed(false, true, false, false))
    }
}
