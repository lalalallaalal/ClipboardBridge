package com.lala.clipboardbridge.protocol

import org.junit.Assert.*
import org.junit.Test

class BleProtocolTest {
    private fun hex(value: String) = value.split(" ").map { it.toInt(16).toByte() }.toByteArray()
    private fun session() = HelloSession(BleProtocol.MAC_HELLO, BleProtocol.ANDROID_HELLO)
    private fun ack(id: Int) = BleProtocol.Frame(BleProtocol.Type.ACK, id)
    private fun hello(id: Int = 1) = BleProtocol.Frame(BleProtocol.Type.HELLO, id, BleProtocol.ANDROID_HELLO)
    private fun rejects(block: () -> Unit) { assertThrows(IllegalArgumentException::class.java, block) }

    @Test fun sharedVectors() {
        val vectors = listOf(
            BleProtocol.Frame(BleProtocol.Type.HELLO, 1, BleProtocol.MAC_HELLO) to
                "01 01 01 00 0B 00 48 65 6C 6C 6F 20 6D 61 63 4F 53",
            hello() to "01 01 01 00 0D 00 48 65 6C 6C 6F 20 41 6E 64 72 6F 69 64",
            ack(1) to "01 02 01 00 00 00",
            ack(0x1234) to "01 02 34 12 00 00"
        )
        for ((frame, bytes) in vectors) {
            assertArrayEquals(hex(bytes), frame.encode())
            assertEquals(frame, BleProtocol.decode(hex(bytes)))
            assertTrue(frame.encode().size <= 20)
        }
    }

    @Test fun rejectsMalformedFrames() {
        for (bytes in listOf(byteArrayOf(), ByteArray(21), hex("01 02 01 00 01 00"),
            hex("02 02 01 00 00 00"), hex("01 03 01 00 00 00"),
            hex("01 02 00 00 00 00"), hex("01 01 01 00 01 00 FF"),
            hex("01 02 01 00 01 00 41"), hex("01 01 01 00 00 00"),
            hex("01 02 01 00 00 01"))) rejects { BleProtocol.decode(bytes) }
        rejects { BleProtocol.Frame(BleProtocol.Type.HELLO, 1, "clipboard") }
    }

    @Test fun rejectsWrongPlatform() {
        rejects { session().receive(BleProtocol.Frame(BleProtocol.Type.HELLO, 1, BleProtocol.MAC_HELLO)) }
    }

    @Test fun matchingAckOnlyAndNoAckLoop() {
        val s = session()
        val outgoing = s.beginHello()
        assertEquals(HelloSession.Received.Ignored, s.receive(ack(2)))
        assertTrue(s.isWaiting)
        assertEquals(HelloSession.Received.Delivered(1), s.receive(ack(1)))
        assertFalse(s.isWaiting)
        assertFalse(s.shouldSend(outgoing))
        assertEquals(HelloSession.Received.Ignored, s.receive(ack(1)))
    }

    @Test fun earlyAckBeforeTransportCompletion() {
        val s = session()
        val frame = s.beginHello()
        s.receive(ack(1))
        s.transportCompleted(frame, 100)
        assertNull(s.poll(10000))
    }

    @Test fun oneOutstandingHello() {
        val s = session()
        s.beginHello()
        assertThrows(IllegalStateException::class.java) { s.beginHello() }
    }

    @Test fun deduplicatesAndStillAcknowledges() {
        val s = session()
        assertEquals(HelloSession.Received.Hello(ack(1), true), s.receive(hello()))
        assertEquals(HelloSession.Received.Hello(ack(1), false), s.receive(hello()))
    }

    @Test fun retriesOnceFromTransportCompletionThenFails() {
        val s = session()
        val frame = s.beginHello()
        assertNull(s.poll(9999)) // queued/in flight: transport owns timeout
        s.transportCompleted(frame, 100)
        assertNull(s.poll(3099))
        assertEquals(HelloSession.Timeout.Retry(frame), s.poll(3100))
        assertNull(s.poll(10000)) // retry is not yet sent
        s.transportCompleted(frame, 10000)
        assertEquals(HelloSession.Timeout.Failed(1), s.poll(13000))
        assertFalse(s.isWaiting)
        assertEquals(HelloSession.Received.Ignored, s.receive(ack(1)))
        assertEquals(2, s.beginHello().id)
    }

    @Test fun ackCancelsQueuedRetry() {
        val s = session()
        val frame = s.beginHello()
        s.transportCompleted(frame, 0)
        s.poll(3000)
        s.receive(ack(1))
        assertFalse(s.shouldSend(frame))
        assertTrue(s.shouldSend(ack(1)))
    }

    @Test fun freshConnectionResetsIdsAndDeduplication() {
        val old = session()
        old.beginHello()
        old.receive(hello())
        val fresh = session()
        assertEquals(1, fresh.beginHello().id)
        assertEquals(HelloSession.Received.Hello(ack(1), true), fresh.receive(hello()))
    }

    @Test fun idsNeverWrap() {
        val s = session()
        for (id in 1..65535) {
            assertEquals(id, s.beginHello().id)
            s.receive(ack(id))
        }
        assertThrows(IllegalStateException::class.java) { s.beginHello() }
    }

    @Test fun simultaneousBidirectionalExchangeWithLostAck() {
        val mac = session()
        val android = HelloSession(BleProtocol.ANDROID_HELLO, BleProtocol.MAC_HELLO)
        val macFrame = mac.beginHello()
        val androidFrame = android.beginHello()
        val onAndroid = android.receive(BleProtocol.decode(macFrame.encode())) as HelloSession.Received.Hello
        val onMac = mac.receive(BleProtocol.decode(androidFrame.encode())) as HelloSession.Received.Hello
        assertTrue(onAndroid.isNew)
        assertTrue(onMac.isNew)
        assertEquals(HelloSession.Received.Delivered(1), android.receive(BleProtocol.decode(onMac.ack.encode())))
        mac.transportCompleted(macFrame, 0)
        val retry = mac.poll(3000) as HelloSession.Timeout.Retry // First Android ACK is lost.
        val duplicate = android.receive(BleProtocol.decode(retry.frame.encode())) as HelloSession.Received.Hello
        assertFalse(duplicate.isNew)
        assertEquals(onAndroid.ack, duplicate.ack)
        assertEquals(HelloSession.Received.Delivered(1), mac.receive(BleProtocol.decode(duplicate.ack.encode())))
        assertFalse(mac.isWaiting)
        assertFalse(android.isWaiting)
    }

    @Test fun staleTransportCompletionDoesNotArmNextHelloTimeout() {
        val s = session()
        val old = s.beginHello()
        s.receive(ack(1))
        val next = s.beginHello()
        s.transportCompleted(old, 0)
        assertNull(s.poll(3000))
        s.transportCompleted(next, 5000)
        assertNull(s.poll(7999))
        assertEquals(HelloSession.Timeout.Retry(next), s.poll(8000))
    }
}
