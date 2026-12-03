package com.lala.clipboardbridge.protocol

import org.junit.Assert.*
import org.junit.Test

class SecureProtocolTest {
    private val secret = ByteArray(16) { it.toByte() } // Public fixture, never a production key.
    private fun hex(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private class Link(key: ByteArray, peerKey: ByteArray = key, seed: Int = 16) {
        val mac = SecureSession(key, 1, ByteArray(16) { (seed + it).toByte() })
        val android = SecureSession(peerKey, 2, ByteArray(16) { (seed + 16 + it).toByte() })
        val out = arrayOf(SecureOutbox(), SecureOutbox())
        val sessions = arrayOf(mac, android)
        val texts = arrayOf(mutableListOf<String>(), mutableListOf<String>())
        val delivered = intArrayOf(0, 0)
        val images = arrayOf(mutableListOf<ClipboardImage>(), mutableListOf<ClipboardImage>())
        var frameLimit = 20
        var clock = 0L
        var dropAndroidReceipts = false
        fun events(side: Int, events: List<SecureSession.Event>) {
            events.forEach { e -> when (e) {
                is SecureSession.Event.Send -> if (!(side == 1 && dropAndroidReceipts && e.message.kind == SecureProtocol.RECEIPT)) out[side].add(e.message, clock, frameLimit)
                is SecureSession.Event.Text -> texts[side].add(e.text)
                is SecureSession.Event.Image -> images[side].add(e.image)
                is SecureSession.Event.Delivered -> delivered[side]++
                SecureSession.Event.Authenticated -> Unit
                is SecureSession.Event.Offer -> Unit
            } }
        }
        fun step(): Boolean {
            var progressed = false
            for (side in 0..1) {
                val item = out[side].next(sessions[side]) ?: continue
                assertTrue(item.bytes.size <= if (item.kind == SecureProtocol.IMAGE) frameLimit else 20)
                events(1 - side, sessions[1 - side].receive(SecureProtocol.decode(item.bytes), clock))
                if (item.final) sessions[side].transportCompleted(item.id, clock)
                clock++; progressed = true
            }
            return progressed
        }
        fun drain() { var n = 0; while (step()) check(n++ < 50000) }
        fun connect() { events(0, mac.start()); events(1, android.start()); drain() }
    }
    private fun connected(): Link = Link(secret).also { it.connect(); assertTrue(it.mac.authenticated && it.android.authenticated) }
    private fun transfer(session: SecureSession, message: SecureProtocol.Outbound, clock: Long = 0): List<SecureSession.Event> =
        message.packets().flatMap { session.receive(SecureProtocol.decode(it.encode()), clock) }

    private fun image() = ClipboardImage(java.util.Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAIAAAACCAYAAABytg0kAAAAFElEQVR4nGP4z8DwHwgbGMA0EAAAP9cIeY8TiooAAAAASUVORK5CYII="))
    @Test fun onlyAuthenticatedImagePartsAllowWriteCommands() {
        for (type in listOf(SecureProtocol.START, SecureProtocol.PART, SecureProtocol.FINISH, SecureProtocol.IMAGE_PART)) {
            assertTrue(SecureProtocol.permitsWrite(type, true, false))
            assertFalse(SecureProtocol.permitsWrite(type, false, false))
            assertEquals(type == SecureProtocol.IMAGE_PART, SecureProtocol.permitsWrite(type, false, true))
        }
    }
    @Test fun sharedImageBodyAndAuthenticatedDelivery() {
        val image = image()
        assertArrayEquals(hex("c23bdf14c04cf15cb20f371c858d1128503f39e73870ef8ae04476d31061842b"), SecureProtocol.hash(image.body()))
        assertArrayEquals(hex("02040107006f000000"), SecureProtocol.aad(SecureProtocol.IMAGE, 1, 7, image.body().size + 28))
        val link = connected(); link.frameLimit = 244
        link.events(0, link.mac.sendImage(image, 0)); link.drain()
        assertArrayEquals(image.bytes, link.images[1].single().bytes)
        assertEquals(1, link.delivered[0]); assertFalse(link.mac.waitingForContent)
    }
    @Test fun maximumImageAllowsOppositeTextAndPrioritizesItsReceipt() {
        val link = connected(); link.frameLimit = 244
        val maximum = ClipboardImage(image().bytes.copyOf(ClipboardImage.MAX_BYTES))
        link.events(0, link.mac.sendImage(maximum, link.clock))
        link.events(1, link.android.sendText("opposite text", link.clock))
        repeat(100) { if (link.delivered[1] == 0) link.step() }
        assertEquals(1, link.delivered[1]); assertTrue(link.mac.waitingForContent)
        link.drain()
        assertArrayEquals(maximum.bytes, link.images[1].single().bytes); assertEquals(1, link.delivered[0])
    }
    @Test fun imagePacketSizesAndMaximumIndexAtSmallMtu() {
        val message = SecureProtocol.Outbound(SecureProtocol.IMAGE, 7, ByteArray(SecureProtocol.MAX_ENVELOPE) { 7 })
        val small = message.packets(20); val large = message.packets(244)
        assertTrue(small.all { it.encode().size <= 20 }); assertEquals(244, large[1].encode().size)
        assertTrue(large.size * 15 < small.size)
        assertTrue(SecureProtocol.read16(small[small.size - 2].payload) < 65536)
        assertEquals(SecureProtocol.IMAGE_PART, SecureProtocol.decode(large[1].encode()).type)
        assertThrows(IllegalArgumentException::class.java) { SecureProtocol.Packet(SecureProtocol.PART, 7, ByteArray(15)) }
    }
    @Test fun imageRequiresAuthenticationMacDirectionAndSharesTextSlot() {
        val image = image(); val link = connected()
        assertThrows(IllegalStateException::class.java) { SecureSession(secret, 1).sendImage(image, 0) }
        assertThrows(IllegalStateException::class.java) { link.android.sendImage(image, 0) }
        link.events(0, link.mac.sendImage(image, 0))
        assertThrows(IllegalStateException::class.java) { link.mac.sendText("busy", 0) }
        assertThrows(IllegalStateException::class.java) { link.mac.sendImage(image, 0) }
        link.drain(); link.events(0, link.mac.sendText("after image", link.clock)); link.drain()
        assertEquals(listOf("after image"), link.texts[1])
    }
    @Test fun imageDuplicateRetryDoesNotCopyTwice() {
        val link = connected(); link.frameLimit = 244; link.dropAndroidReceipts = true
        link.events(0, link.mac.sendImage(image(), link.clock)); link.drain()
        link.clock += 5000; link.dropAndroidReceipts = false
        link.events(0, link.mac.poll(link.clock)); link.drain()
        assertEquals(1, link.images[1].size); assertEquals(1, link.delivered[0])
    }
    @Test fun imageRejectsReorderedWrongKindAndTamperedChunks() {
        val link = connected(); val message = (link.mac.sendImage(image(), 0).single() as SecureSession.Event.Send).message
        link.android.receive(message.packets(244).first(), 0)
        assertThrows(IllegalArgumentException::class.java) { link.android.receive(SecureProtocol.Packet(SecureProtocol.PART, message.id, byteArrayOf(0, 0, 1)), 0) }
        assertThrows(IllegalArgumentException::class.java) { link.android.receive(SecureProtocol.Packet(SecureProtocol.IMAGE_PART, message.id, byteArrayOf(1, 0, 1)), 0) }
        val tampered = message.envelope.copyOf().also { it[20] = (it[20].toInt() xor 1).toByte() }
        val fresh = connected()
        assertThrows(IllegalArgumentException::class.java) { transfer(fresh.android, SecureProtocol.Outbound(SecureProtocol.IMAGE, message.id + 1, tampered)) }
        assertThrows(IllegalArgumentException::class.java) { transfer(link.mac, SecureProtocol.Outbound(SecureProtocol.IMAGE, 70, message.envelope)) }
    }

    @Test fun authenticatedLanOfferUsesControlReceiptWithoutClipboardDelivery() {
        val link = connected()
        val offer = LanOffer(byteArrayOf(-64,-88,1,12), 4242, ByteArray(32) { it.toByte() }, ByteArray(32) { (it + 32).toByte() })
        assertThrows(IllegalStateException::class.java) { link.mac.sendLanOffer(offer, 0) }
        assertThrows(IllegalStateException::class.java) { SecureSession(secret, 2).sendLanOffer(offer, 0) }
        val message = (link.android.sendLanOffer(offer, link.clock).single() as SecureSession.Event.Send).message
        assertTrue(link.android.waitingForOffer)
        val events = transfer(link.mac, message)
        assertArrayEquals(offer.body(), events.filterIsInstance<SecureSession.Event.Offer>().single().offer.body())
        for (event in events.filterIsInstance<SecureSession.Event.Send>()) {
            assertFalse(transfer(link.android, event.message).any { it is SecureSession.Event.Delivered })
        }
        assertFalse(link.android.waitingForOffer)
        assertThrows(IllegalStateException::class.java) { transfer(link.android, message) }
    }
    @Test fun sharedCryptoAndFrameVectors() {
        val key = SecureProtocol.deriveKey(secret, ByteArray(16) { (16 + it).toByte() }, ByteArray(16) { (32 + it).toByte() })
        assertArrayEquals(hex("df3fa177f5dd2a5dcd583ef0095e21c7550b9f1b141c5dd7f6a1551f6ca47035"), key)
        val aad = SecureProtocol.aad(SecureProtocol.AUTH, 1, 2, 29)
        assertArrayEquals(hex("02010102001d000000"), aad)
        val envelope = SecureProtocol.seal(key, aad, byteArrayOf(1), hex("303132333435363738393a3b"))
        assertArrayEquals(hex("303132333435363738393a3bafd921a5f2bb0d1c99569138289e6381f8"), envelope)
        assertArrayEquals(byteArrayOf(1), SecureProtocol.open(key, aad, envelope))
        assertArrayEquals(hex("021002000500011d000000"), SecureProtocol.Outbound(1, 2, envelope).packets().first().encode())
        assertArrayEquals(hex("021202000000"), SecureProtocol.Outbound(1, 2, envelope).packets().last().encode())
    }
    @Test fun pairingCodeAndBounds() {
        assertArrayEquals(secret, SecureProtocol.parseSecret("0001-0203 0405-0607-0809-0A0B-0C0D-0E0F"))
        assertEquals("0001-0203-0405-0607-0809-0A0B-0C0D-0E0F", SecureProtocol.formatSecret(secret))
        for (bad in listOf("", "123456", "g".repeat(32), "0".repeat(34)))
            assertThrows(IllegalArgumentException::class.java) { SecureProtocol.parseSecret(bad) }
        assertThrows(IllegalArgumentException::class.java) { SecureProtocol.textBytes("") }
        assertThrows(IllegalArgumentException::class.java) { SecureProtocol.textBytes("\uD800") }
        assertThrows(IllegalArgumentException::class.java) { SecureProtocol.textBytes("a".repeat(65537)) }
        assertThrows(IllegalArgumentException::class.java) { SecureProtocol.strictText(byteArrayOf(0xff.toByte())) }
    }
    @Test fun malformedPackets() {
        for (bytes in listOf(byteArrayOf(), ByteArray(21), hex("0110010005000010000000"),
            hex("0210000005000010000000"), hex("02120100010000"), hex("0211010002000000"), hex("021001000000")))
            assertThrows(IllegalArgumentException::class.java) { SecureProtocol.decode(bytes) }
    }
    @Test fun mutualAuthenticationAndUnicodeText() {
        val link = connected()
        val text = "한글🙂\nclipboard text — ".repeat(40)
        link.events(0, link.mac.sendText(text, link.clock)); link.drain()
        assertEquals(listOf(text), link.texts[1]); assertEquals(1, link.delivered[0])
        assertFalse(link.mac.waitingForContent)
    }
    @Test fun wrongSecretCannotAuthenticate() {
        val link = Link(secret, ByteArray(16) { 7 })
        assertThrows(IllegalArgumentException::class.java) { link.connect() }
        assertFalse(link.mac.authenticated); assertFalse(link.android.authenticated)
        assertTrue(link.texts.all { it.isEmpty() })
    }
    @Test fun cannotSendBeforeAuthenticationOrWhilePending() {
        val session = SecureSession(secret, 1)
        assertThrows(IllegalStateException::class.java) { session.sendText("test", 0) }
        val link = connected()
        link.events(0, link.mac.sendText("test", link.clock))
        assertThrows(IllegalStateException::class.java) { link.mac.sendText("another", link.clock) }
    }
    @Test fun simultaneousMaximumTextAndReceiptPriority() {
        val link = connected()
        val large = "가".repeat(21845) + "a"
        assertEquals(65536, SecureProtocol.textBytes(large).size)
        link.events(0, link.mac.sendText(large, link.clock))
        link.events(1, link.android.sendText("short", link.clock))
        repeat(100) { if (link.delivered[1] == 0) link.step() }
        assertEquals(1, link.delivered[1]) // Receipt bypasses the still-running large text.
        assertTrue(link.mac.waitingForContent)
        link.drain()
        assertEquals(listOf(large), link.texts[1]); assertEquals(listOf("short"), link.texts[0])
        assertEquals(1, link.delivered[0])
    }
    @Test fun bothDirectionsMaximumText() {
        val link = connected(); val text = "x".repeat(65536)
        link.events(0, link.mac.sendText(text, link.clock)); link.events(1, link.android.sendText(text, link.clock))
        link.drain()
        assertEquals(1, link.delivered[0]); assertEquals(1, link.delivered[1])
        assertEquals(text, link.texts[0].single()); assertEquals(text, link.texts[1].single())
    }
    @Test fun lostReceiptRetriesIdenticalCiphertextWithoutDuplicateText() {
        val link = connected(); link.dropAndroidReceipts = true
        val original = (link.mac.sendText("one delivery", link.clock).single() as SecureSession.Event.Send).message
        link.events(0, listOf(SecureSession.Event.Send(original))); link.drain()
        assertTrue(link.mac.waitingForContent)
        link.clock += 5000
        val retry = (link.mac.poll(link.clock).single() as SecureSession.Event.Send).message
        assertArrayEquals(original.envelope, retry.envelope)
        link.dropAndroidReceipts = false
        link.events(0, listOf(SecureSession.Event.Send(retry))); link.drain()
        assertEquals(listOf("one delivery"), link.texts[1]); assertEquals(1, link.delivered[0])
    }
    @Test fun receiptTimeoutStopsAfterOneRetry() {
        val link = connected(); link.dropAndroidReceipts = true
        link.events(0, link.mac.sendText("test", link.clock)); link.drain()
        link.clock += 5000; link.events(0, link.mac.poll(link.clock)); link.drain()
        link.clock += 5000
        assertThrows(IllegalStateException::class.java) { link.mac.poll(link.clock) }
    }
    @Test fun ciphertextTamperingAndCrossSessionReplay() {
        val old = connected()
        val message = (old.mac.sendText("private test", old.clock).single() as SecureSession.Event.Send).message
        val changed = message.envelope.copyOf().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() }
        assertThrows(IllegalArgumentException::class.java) {
            transfer(old.android, SecureProtocol.Outbound(message.kind, message.id, changed), old.clock)
        }
        val fresh = Link(secret, seed = 64); fresh.connect()
        assertThrows(IllegalArgumentException::class.java) { transfer(fresh.android, message, fresh.clock) }
        assertTrue(fresh.texts[1].isEmpty())
    }
    @Test fun metadataAndRoleAreAuthenticated() {
        val key = SecureProtocol.deriveKey(secret, ByteArray(16) { 1 }, ByteArray(16) { 2 })
        val envelope = SecureProtocol.seal(key, SecureProtocol.aad(2, 1, 9, 29), byteArrayOf(65))
        for (aad in listOf(SecureProtocol.aad(1, 1, 9, 29), SecureProtocol.aad(2, 2, 9, 29), SecureProtocol.aad(2, 1, 10, 29), SecureProtocol.aad(2, 1, 9, 30)))
            assertThrows(IllegalArgumentException::class.java) { SecureProtocol.open(key, aad, envelope) }
    }
    @Test fun rejectsPartialOutOfOrderOversizeAndParallelText() {
        val receiver = SecureSession(secret, 2); receiver.start()
        assertThrows(IllegalArgumentException::class.java) {
            receiver.receive(SecureProtocol.Packet(SecureProtocol.START, 1, byteArrayOf(0) + SecureProtocol.u32(Int.MAX_VALUE)), 0)
        }
        receiver.receive(SecureProtocol.Packet(SecureProtocol.START, 1, byteArrayOf(0) + SecureProtocol.u32(16)), 0)
        assertThrows(IllegalArgumentException::class.java) {
            receiver.receive(SecureProtocol.Packet(SecureProtocol.PART, 1, SecureProtocol.u16(1) + byteArrayOf(1)), 0)
        }
        assertThrows(IllegalArgumentException::class.java) { receiver.poll(10000) }
        val other = SecureSession(secret, 2); other.start()
        other.receive(SecureProtocol.Packet(SecureProtocol.START, 1, byteArrayOf(0) + SecureProtocol.u32(16)), 0)
        assertThrows(IllegalArgumentException::class.java) { other.receive(SecureProtocol.Packet(SecureProtocol.FINISH, 1, byteArrayOf()), 0) }
        val link = connected()
        val start = SecureProtocol.Packet(SecureProtocol.START, 100, byteArrayOf(2) + SecureProtocol.u32(28))
        link.android.receive(start, link.clock)
        assertThrows(IllegalArgumentException::class.java) {
            link.android.receive(SecureProtocol.Packet(SecureProtocol.START, 101, byteArrayOf(2) + SecureProtocol.u32(28)), link.clock)
        }
    }
    @Test fun oldProtocolRejectedExplicitly() {
        assertThrows(IllegalArgumentException::class.java) {
            SecureProtocol.decode(BleProtocol.Frame(BleProtocol.Type.HELLO, 1, BleProtocol.MAC_HELLO).encode())
        }
    }

    @Test fun rejectsAuthenticatedReceiptForWrongEnvelope() {
        val link = connected()
        val sent = (link.mac.sendText("test", link.clock).single() as SecureSession.Event.Send).message
        val key = SecureProtocol.deriveKey(secret, link.mac.challenge, link.android.challenge)
        val plain = SecureProtocol.u16(sent.id) + ByteArray(32)
        val encrypted = SecureProtocol.seal(key, SecureProtocol.aad(3, 2, 99, 62), plain)
        assertThrows(IllegalArgumentException::class.java) {
            transfer(link.mac, SecureProtocol.Outbound(3, 99, encrypted), link.clock)
        }
        assertTrue(link.mac.waitingForContent)
    }
    @Test fun boundsQueuesAssembliesAndRejectsEvictedReplays() {
        val link = connected()
        val old = (link.mac.sendText("first", link.clock).single() as SecureSession.Event.Send).message
        link.events(0, listOf(SecureSession.Event.Send(old))); link.drain()
        repeat(65) { link.events(0, link.mac.sendText("later", link.clock)); link.drain() }
        assertThrows(IllegalArgumentException::class.java) { transfer(link.android, old, link.clock) }
        val outbox = SecureOutbox()
        repeat(32) { outbox.add(SecureProtocol.Outbound(3, it + 1, ByteArray(62)), 0) }
        assertThrows(IllegalStateException::class.java) { outbox.add(old, 0) }
        repeat(5) { link.android.receive(SecureProtocol.Packet(SecureProtocol.START, 1000 + it, byteArrayOf(3) + SecureProtocol.u32(62)), link.clock) }
        assertThrows(IllegalArgumentException::class.java) {
            link.android.receive(SecureProtocol.Packet(SecureProtocol.START, 1005, byteArrayOf(3) + SecureProtocol.u32(62)), link.clock)
        }
    }
    @Test fun challengeRetriesAndTotalTransferTimeout() {
        val session = SecureSession(secret, 1)
        val first = (session.start().single() as SecureSession.Event.Send).message
        session.transportCompleted(first.id, 0)
        val retry = (session.poll(5000).single() as SecureSession.Event.Send).message
        assertArrayEquals(first.envelope, retry.envelope)
        session.transportCompleted(first.id, 5001)
        assertThrows(IllegalStateException::class.java) { session.poll(10001) }
        val link = connected()
        link.mac.sendText("test", 0)
        assertThrows(IllegalStateException::class.java) { link.mac.poll(600000) }
    }
    @Test fun identifiersNeverWrapDuringLongSession() {
        val link = connected()
        // SESSION=1, AUTH=2, AUTH receipt=3, leaving 65532 text/receipt IDs.
        repeat(65532) { link.events(0, link.mac.sendText("x", link.clock)); link.drain() }
        assertEquals(65532, link.delivered[0])
        assertThrows(IllegalStateException::class.java) { link.mac.sendText("no wrap", link.clock) }
    }

    @Test fun earlyAndDuplicateReceiptsDoNotDeliverTwice() {
        val link = connected()
        val sent = (link.mac.sendText("test", link.clock).single() as SecureSession.Event.Send).message
        val accepted = transfer(link.android, sent, link.clock)
        val receipt = (accepted.filterIsInstance<SecureSession.Event.Send>().single()).message
        assertEquals(1, transfer(link.mac, receipt, link.clock).filterIsInstance<SecureSession.Event.Delivered>().size)
        assertTrue(transfer(link.mac, receipt, link.clock).isEmpty())
        link.mac.transportCompleted(sent.id, link.clock)
        assertTrue(link.mac.poll(link.clock + 10000).isEmpty())
        assertFalse(link.mac.waitingForContent)
    }
}
