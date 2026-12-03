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
