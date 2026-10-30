package com.lala.clipboardbridge.protocol

import org.junit.Assert.*
import org.junit.Test

class IncomingClipboardTest {
    @Test fun onlyOptedInAuthenticatedUnlockedReceptionCanCopy() {
        val buffer = IncomingClipboard()
        buffer.receive("test", true)
        assertNull(buffer.pendingCopy(false, true, true))
        assertNull(buffer.pendingCopy(true, false, true))
        assertNull(buffer.pendingCopy(true, true, false))
        assertEquals("test", buffer.pendingCopy(true, true, true))
        buffer.copied()
        assertNull(buffer.pendingCopy(true, true, true))
        assertEquals("test", buffer.text) // Explicit retry/copy is still available.
    }
    @Test fun lockedReceptionKeepsOnlyNewestText() {
        val buffer = IncomingClipboard()
        buffer.receive("first", true)
        assertNull(buffer.pendingCopy(true, true, false))
        buffer.receive("latest 🙂", true)
        assertEquals("latest 🙂", buffer.pendingCopy(true, true, true))
    }
    @Test fun enablingDoesNotApplyAnOldManualReceipt() {
        val buffer = IncomingClipboard()
        buffer.receive("manual receipt", false)
        assertNull(buffer.pendingCopy(true, true, true))
        assertEquals("manual receipt", buffer.text)
    }
    @Test fun disablingCancelsDeferredLockedCopy() {
        val buffer = IncomingClipboard()
        buffer.receive("old", true); buffer.disableAutomatic()
        assertNull(buffer.pendingCopy(true, true, true))
        buffer.receive("new", true)
        assertEquals("new", buffer.pendingCopy(true, true, true))
    }
    @Test fun disconnectClearsReceivedAndDeferredText() {
        val buffer = IncomingClipboard()
        buffer.receive("old session", true); buffer.clear()
        assertNull(buffer.text)
        assertNull(buffer.pendingCopy(true, true, true))
    }
}
