package com.lala.clipboardbridge.capture

import org.junit.Assert.*
import org.junit.Test

class ImageScanDeadlineTest {
    @Test fun queuedCompletionAfterSleepDoesNotDisableWatching() {
        val deadline = ImageScanDeadline(0)
        deadline.finish() // Worker finished; the UI callback is delayed until after wake.
        assertNull(deadline.remaining(120_000))
        assertFalse(deadline.timedOut)
    }

    @Test fun cameraNormalizationGetsItsOwnBudgetInsteadOfTheQueryBudget() {
        val deadline = ImageScanDeadline(0)
        assertTrue(deadline.preparing(9_000))
        assertEquals(59_000L, deadline.remaining(10_000))
        deadline.finish()
        assertNull(deadline.remaining(70_000))
        assertFalse(deadline.timedOut)
    }

    @Test fun stuckQueryCancelsOnlyOnceAndCannotEnterPreparation() {
        val deadline = ImageScanDeadline(0)
        assertEquals(1L, deadline.remaining(9_999))
        assertEquals(0L, deadline.remaining(10_000))
        assertTrue(deadline.timedOut)
        assertFalse(deadline.preparing(10_001))
        assertNull(deadline.remaining(20_000))
    }

    @Test fun stuckPreparationAlsoHasABoundAndFinishDoesNotEraseTimeout() {
        val deadline = ImageScanDeadline(0)
        deadline.preparing(100)
        assertEquals(0L, deadline.remaining(60_100))
        deadline.finish()
        assertTrue(deadline.timedOut)
    }
}
