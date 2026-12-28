package com.lala.clipboardbridge.protocol

import org.junit.Assert.*
import org.junit.Test

class LanPhoneOutboxTest {
    private val bytes = "public phone fixture 🙂".toByteArray()
    @Test fun waitsForMatchingReceiptAndAllocatesIndependentIds() {
        val outbox = LanPhoneOutbox()
        val request = outbox.begin(LanProtocol.PHONE_TEXT, bytes, 10)
        assertEquals(1L, request.id); assertTrue(outbox.waiting)
        val result = outbox.complete(1, byteArrayOf(1) + SecureProtocol.hash(bytes), 20)
        assertEquals(1, result.status); assertEquals(10L,result.milliseconds); assertFalse(outbox.waiting)
        assertEquals(2L,outbox.begin(LanProtocol.PHONE_TEXT,bytes,30).id)
    }
    @Test fun rejectsWrongDirectionBusyAndInvalidContent() {
        val outbox=LanPhoneOutbox()
        assertThrows(IllegalArgumentException::class.java) { outbox.begin(LanProtocol.TEXT,bytes,0) }
        assertThrows(IllegalArgumentException::class.java) { outbox.begin(LanProtocol.PHONE_TEXT,byteArrayOf(),0) }
        assertThrows(IllegalArgumentException::class.java) { outbox.begin(LanProtocol.PHONE_IMAGE,bytes,0) }
        outbox.begin(LanProtocol.PHONE_TEXT,bytes,0)
        assertThrows(IllegalStateException::class.java) { outbox.begin(LanProtocol.PHONE_TEXT,bytes,1) }
    }
    @Test fun forgedStaleAndDuplicateReceiptsCannotDeliver() {
        val outbox=LanPhoneOutbox();outbox.begin(LanProtocol.PHONE_TEXT,bytes,0)
        val correct=byteArrayOf(1)+SecureProtocol.hash(bytes)
        assertThrows(IllegalArgumentException::class.java) { outbox.complete(2,correct,1) }
        assertThrows(IllegalArgumentException::class.java) { outbox.complete(1,correct.copyOf(32),1) }
        assertThrows(IllegalArgumentException::class.java) { outbox.complete(1,byteArrayOf(4)+SecureProtocol.hash(bytes),1) }
        assertThrows(IllegalArgumentException::class.java) { outbox.complete(1,byteArrayOf(1)+ByteArray(32),1) }
        assertTrue(outbox.waiting)
        outbox.complete(1,correct,1)
        assertThrows(IllegalStateException::class.java) { outbox.complete(1,correct,2) }
    }
    @Test fun timeoutAndNewConnectionDoNotCarryOldPendingData() {
        val outbox=LanPhoneOutbox();outbox.begin(LanProtocol.PHONE_TEXT,bytes,5)
        assertFalse(outbox.expired(30004));assertTrue(outbox.expired(30005))
        assertThrows(IllegalStateException::class.java) { outbox.complete(1,byteArrayOf(1)+SecureProtocol.hash(bytes),30005) }
        val fresh=LanPhoneOutbox()
        assertFalse(fresh.waiting)
        assertThrows(IllegalStateException::class.java) { fresh.complete(1,byteArrayOf(1)+SecureProtocol.hash(bytes),1) }
    }
    @Test fun partsOverlapAndEveryAnswerExtendsTheDeadline() {
        val outbox = LanPhoneOutbox(); val part = byteArrayOf(1, 2, 3)
        fun answer(id: Long, now: Long, bytes: ByteArray = part, status: Byte = 0) = outbox.complete(id, byteArrayOf(status) + SecureProtocol.hash(bytes), now)
        repeat(LanPhoneOutbox.WINDOW) { outbox.begin(LanProtocol.PHONE_FILE_PART, part, 0) }
        assertFalse(outbox.accepts(LanProtocol.PHONE_FILE_PART)); assertFalse(outbox.accepts(LanProtocol.PHONE_TEXT))
        val end = ShareFile.end(true, 12)
        outbox.begin(LanProtocol.PHONE_FILE_END, end, 0)
        assertFalse(outbox.accepts(LanProtocol.PHONE_FILE_END))
        assertThrows(IllegalArgumentException::class.java) { answer(2, 1) } // Only in order.
        answer(1, 20_000); answer(2, 45_000)
        assertFalse(outbox.expired(74_999)); assertTrue(outbox.expired(75_000))
        assertEquals(4, answer(3, 50_000, status = 4).status)
        assertThrows(IllegalArgumentException::class.java) { answer(4, 50_000, status = 5) }
        answer(4, 50_000); assertEquals(1, answer(5, 50_001, end, 1).status)
        assertFalse(outbox.waiting); assertFalse(outbox.expired(500_000))
        assertTrue(outbox.accepts(LanProtocol.PHONE_TEXT))
    }
    @Test fun sharedReverseVectorsAndOfferVersions() {
        val expected=byteArrayOf(67,66,76,49,10,-17,-51,-85,-119,0,0,16,0)
        assertArrayEquals(expected,LanProtocol.Header(LanProtocol.PHONE_IMAGE,0x89abcdefL,1048576).bytes())
        assertEquals(LanProtocol.PHONE_IMAGE,LanProtocol.header(expected).kind)
        val offer=LanOffer(byteArrayOf(10,0,0,2),4242,ByteArray(32),ByteArray(32),version=2)
        assertEquals(2,LanOffer.decode(offer.body()).version)
        assertEquals(3,LanOffer.decode(offer.body().also { it[0]=3 }).version) // JPEG-capable peers.
        assertThrows(IllegalArgumentException::class.java) { LanOffer.decode(offer.body().also { it[0]=4 }) }
        assertThrows(IllegalArgumentException::class.java) { LanOffer.decode(offer.body().also { it[0]=0 }) }
        assertThrows(IllegalArgumentException::class.java) { LanProtocol.Header(LanProtocol.PHONE_TEXT,0,1) }
        assertThrows(IllegalArgumentException::class.java) { LanProtocol.Header(LanProtocol.PHONE_IMAGE,1,LanProtocol.MAX_IMAGE+1) }
        assertThrows(IllegalArgumentException::class.java) { LanProtocol.Header(LanProtocol.PHONE_RECEIPT,1,32) }
    }
}
