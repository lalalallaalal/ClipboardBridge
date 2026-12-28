package com.lala.clipboardbridge.protocol

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.EOFException

class LanProtocolTest {
    @Test fun ticketRejectsWrongExpiredAndReusedToken() {
        val offer = LanOffer(byteArrayOf(10,0,0,2), 4242, ByteArray(32), ByteArray(32) { 7 })
        val ticket = LanTicket(offer, 1000)
        assertFalse(ticket.accept(ByteArray(32) { 8 }, 1))
        assertTrue(ticket.accept(ByteArray(32) { 7 }, 999))
        assertFalse(ticket.accept(ByteArray(32) { 7 }, 999))
        assertFalse(LanTicket(offer, 1000).accept(ByteArray(32) { 7 }, 1000))
    }
    @Test fun sharedHeaderVectorAndUnsignedId() {
        val header = LanProtocol.Header(LanProtocol.IMAGE, 0x89abcdefL, 1048576)
        assertArrayEquals(byteArrayOf(67,66,76,49,4,-17,-51,-85,-119,0,0,16,0), header.bytes())
        assertEquals(header, LanProtocol.header(header.bytes()))
    }
    @Test fun rejectsMalformedFramesBeforeAllocation() {
        val header = LanProtocol.Header(LanProtocol.IMAGE, 1, 33).bytes()
        assertThrows(IllegalArgumentException::class.java) { LanProtocol.header(header.copyOf(12)) }
        assertThrows(IllegalArgumentException::class.java) { LanProtocol.header(header.copyOf().also { it[0] = 0 }) }
        assertThrows(IllegalArgumentException::class.java) { LanProtocol.header(header.copyOf().also { it[4] = 99 }) }
        assertThrows(IllegalArgumentException::class.java) { LanProtocol.Header(LanProtocol.IMAGE, 0, 33) }
        assertThrows(IllegalArgumentException::class.java) { LanProtocol.Header(LanProtocol.IMAGE, 1, LanProtocol.MAX_IMAGE + 1) }
        assertThrows(IllegalArgumentException::class.java) { LanProtocol.Header(LanProtocol.PROBE, 1, LanProtocol.MAX_PROBE + 1) }
        val unauthenticated = DataInputStream(ByteArrayInputStream(LanProtocol.Header(LanProtocol.IMAGE, 1, LanProtocol.MAX_IMAGE).bytes()))
        assertThrows(IllegalArgumentException::class.java) { LanProtocol.read(unauthenticated, setOf(LanProtocol.HELLO)) }
    }
    @Test fun fragmentedAndTruncatedStream() {
        val bytes = ByteArray(4096) { it.toByte() }
        val header = LanProtocol.Header(LanProtocol.PROBE, 1, bytes.size)
        val fragmenting = object : ByteArrayInputStream(header.bytes() + bytes) {
            override fun read(buffer: ByteArray, offset: Int, length: Int) = super.read(buffer, offset, minOf(length, 3))
        }
        val result = LanProtocol.read(DataInputStream(fragmenting), setOf(LanProtocol.PROBE))
        assertEquals(header, result.first); assertArrayEquals(bytes, result.second)
        assertThrows(EOFException::class.java) {
            LanProtocol.read(DataInputStream(ByteArrayInputStream(header.bytes() + bytes.copyOf(10))), setOf(LanProtocol.PROBE))
        }
    }
    @Test fun offerRoundTripAndBounds() {
        val bytes = byteArrayOf(1,-64,-88,1,12) + SecureProtocol.u16(4242) + ByteArray(32) { it.toByte() } + ByteArray(32) { (it + 32).toByte() }
        val offer = LanOffer.decode(bytes)
        assertArrayEquals(bytes, offer.body()); assertEquals(4242, offer.port)
        for (invalid in listOf(0,127,224,255)) assertThrows(IllegalArgumentException::class.java) {
            LanOffer.decode(bytes.copyOf().also { it[1] = invalid.toByte() })
        }
        assertThrows(IllegalArgumentException::class.java) { LanOffer.decode(bytes.copyOf(70)) }
    }
    @Test fun photoGroupVectorAndBounds() {
        val body = ByteArray(8) { (it + 1).toByte() } + byteArrayOf(10, 0, 3, 0)
        val group = ShareGroup.decode(body)
        assertEquals(10, group.total); assertEquals(3, group.index); assertArrayEquals(body, group.body())
        assertEquals(LanProtocol.PHONE_GROUP, LanProtocol.header(LanProtocol.Header(LanProtocol.PHONE_GROUP, 7, 12).bytes()).kind)
        assertThrows(IllegalArgumentException::class.java) { LanProtocol.Header(LanProtocol.PHONE_GROUP, 7, 13) }
        for ((total, index) in listOf(0 to 0, 101 to 0, 10 to 10)) assertThrows(IllegalArgumentException::class.java) {
            ShareGroup.decode(body.copyOf(8) + SecureProtocol.u16(total) + SecureProtocol.u16(index))
        }
        assertThrows(IllegalArgumentException::class.java) { ShareGroup.decode(body.copyOf(11)) }
    }
    @Test fun fileVectorAndBounds() {
        val position = ByteArray(8) { (it + 1).toByte() } + byteArrayOf(2, 0, 1, 0)
        val body = position + byteArrayOf(0, 0, 0, 64, 0, 0, 0, 0) + "보고서.pdf".toByteArray()
        val file = ShareFile.decode(body)
        assertEquals("보고서.pdf", file.name); assertEquals(ShareFile.MAX_SIZE, file.size); assertEquals(1, file.group.index)
        assertArrayEquals(body, file.body())
        val unknown = position + ByteArray(8) { -1 } + byteArrayOf(97)
        assertNull(ShareFile.decode(unknown).size); assertArrayEquals(unknown, ShareFile.decode(unknown).body())
        for (bad in listOf(position + byteArrayOf(1, 0, 0, 64, 0, 0, 0, 0, 97), position + ByteArray(8), position + ByteArray(8) + byteArrayOf(-1),
            position + ByteArray(8) + ByteArray(256) { 97 })) assertThrows(IllegalArgumentException::class.java) { ShareFile.decode(bad) }
        val end = byteArrayOf(1, 5, 0, 0, 0, 0, 0, 0, 0)
        assertArrayEquals(end, ShareFile.end(true, 5)); assertEquals(ShareFile.End(true, 5), ShareFile.decodeEnd(end))
        for (bad in listOf(byteArrayOf(2) + end.drop(1), end.copyOf(8), byteArrayOf(1, 1, 0, 0, 64, 0, 0, 0, 0), byteArrayOf(1) + ByteArray(8) { -1 }))
            assertThrows(IllegalArgumentException::class.java) { ShareFile.decodeEnd(bad) }
        assertEquals(listOf(16, 18), listOf(LanProtocol.Header(LanProtocol.FILE, 1, 21), LanProtocol.Header(LanProtocol.FILE_END, 1, 9)).map { it.bytes()[4].toInt() })
        assertEquals(19, LanProtocol.Header(LanProtocol.PHONE_FEATURES, 0, LanFeatures.PHONE_BODY.size).bytes()[4].toInt())
        LanProtocol.Header(LanProtocol.PHONE_FILE_PART, 1, LanProtocol.MAX_FILE_PART)
        for ((kind, length) in listOf(LanProtocol.PHONE_FILE to 20, LanProtocol.PHONE_FILE_PART to 0,
            LanProtocol.PHONE_FILE_PART to LanProtocol.MAX_FILE_PART + 1, LanProtocol.PHONE_FILE_END to 8, LanProtocol.FILE to 20,
            LanProtocol.FILE_PART to 0, LanProtocol.FILE_PART to LanProtocol.MAX_FILE_PART + 1, LanProtocol.FILE_END to 8, LanProtocol.PHONE_FEATURES to 4)) {
            assertThrows(IllegalArgumentException::class.java) { LanProtocol.Header(kind, 1, length) }
        }
    }
    @Test fun featuresAreRecognisedOnlyInTheirOwnProbe() {
        val body = "CBLFEAT1".toByteArray() + byteArrayOf(1, 0, 0, 0)
        assertArrayEquals(body, LanFeatures.body(LanFeatures.PHOTO_GROUPS)); assertEquals(1, LanFeatures.decode(body))
        assertEquals(5, LanFeatures.decode(body.copyOf().also { it[8] = 5 })) // Unknown bits do no harm.
        assertNull(LanFeatures.decode(ByteArray(12) { 0xA5.toByte() })); assertNull(LanFeatures.decode(body + 0))
        LanProtocol.Header(LanProtocol.PROBE, 1, body.size) // Phones that do not know features still answer it.
    }
}
