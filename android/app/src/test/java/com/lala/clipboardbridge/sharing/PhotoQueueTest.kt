package com.lala.clipboardbridge.sharing

import org.junit.Assert.*
import org.junit.Test

class PhotoQueueTest {
    private val preparing = ArrayDeque<Pair<Int, (String?) -> Unit>>()
    private val sending = ArrayDeque<Pair<Int, (Boolean) -> Unit>>()
    private val order = ArrayList<Int>()
    private var linked = true
    private fun queue(total: Int) = PhotoQueue<String>(total, { index, done -> preparing.addLast(index to done) },
        { index, photo, done ->
            assertEquals("photo$index", photo)
            if (linked) { assertTrue(sending.isEmpty()); sending.addLast(index to done); order.add(index) }
            linked
        }, { })
    private fun read(ok: Boolean = true) = preparing.removeFirst().let { (index, done) -> done(if (ok) "photo$index" else null) }
    private fun deliver(ok: Boolean = true) = sending.removeFirst().second(ok)

    @Test fun sendsInOrderAndHoldsAtMostTwoPhotos() {
        val queue = queue(4)
        assertTrue(preparing.isEmpty())
        queue.start(); queue.start()
        read(); read()
        assertEquals(1, sending.size); assertTrue(preparing.isEmpty()) // One on its way, one ready, nothing more read.
        deliver(); read(); deliver(); read(); deliver()
        assertEquals(PhotoQueue.Phase.SENDING, queue.phase)
        deliver()
        assertEquals(PhotoQueue.Phase.FINISHED, queue.phase); assertEquals(listOf(0, 1, 2, 3), order)
        assertEquals(4, queue.sent); assertEquals(0, queue.remaining); assertFalse(queue.busy)
    }
    @Test fun unreadablePhotosAreSkipped() {
        val queue = queue(3)
        queue.start(); read(false); read(); read(false); deliver()
        assertEquals(PhotoQueue.Phase.FINISHED, queue.phase)
        assertEquals(1, queue.sent); assertEquals(2, queue.skipped); assertEquals(listOf(1), order)
        val none = queue(2)
        none.start(); read(false); read(false)
        assertEquals(PhotoQueue.Phase.FINISHED, none.phase); assertEquals(0, none.sent)
    }
    @Test fun aLostPhotoStopsTheQueueAndIsSentFirstWhenContinuing() {
        val queue = queue(3)
        queue.start(); read(); deliver(); read(); read()
        linked = false; deliver(false)
        assertEquals(PhotoQueue.Phase.PAUSED, queue.phase); assertEquals(1, queue.sent); assertEquals(2, queue.remaining)
        assertTrue(sending.isEmpty()) // Never resent on its own.
        queue.start()
        assertEquals(PhotoQueue.Phase.PAUSED, queue.phase) // Still no link.
        linked = true; queue.start(); deliver(); deliver()
        assertEquals(PhotoQueue.Phase.FINISHED, queue.phase); assertEquals(listOf(0, 1, 1, 2), order)
    }
    @Test fun pausingCountsThePhotoThatIsAlreadyOnItsWay() {
        val queue = queue(3)
        queue.start(); read(); queue.pause()
        assertTrue(queue.busy); read(); deliver()
        assertEquals(PhotoQueue.Phase.PAUSED, queue.phase); assertFalse(queue.busy); assertEquals(1, queue.sent)
        assertTrue(sending.isEmpty())
        queue.start(); read(); deliver(); queue.pause(); deliver()
        assertEquals(PhotoQueue.Phase.FINISHED, queue.phase); assertEquals(3, queue.sent)
    }
}
