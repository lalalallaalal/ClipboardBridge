package com.lala.clipboardbridge.protocol

import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** V2 uses standard HKDF-SHA256 and AES-256-GCM, not BLE link security as peer identity. */
object SecureProtocol {
    const val MAX_TEXT = 65536
    const val MAX_ENVELOPE = ClipboardImage.MAX_BYTES + 6 + 28
    fun isContent(kind: Int) = kind == TEXT || kind == IMAGE
    const val START = 0x10
    const val PART = 0x11
    const val FINISH = 0x12
    const val IMAGE_PART = 0x13
    const val SESSION = 0
    const val AUTH = 1
    const val TEXT = 2
    const val RECEIPT = 3
    const val IMAGE = 4
    const val LAN_OFFER = 5
    // Authentication/control/text still require an ATT response; commands are image-only.
    fun permitsWrite(type: Int, responseNeeded: Boolean, authenticated: Boolean) =
        responseNeeded || (type == IMAGE_PART && authenticated)
    private val random = SecureRandom()
    fun randomBytes(size: Int) = ByteArray(size).also(random::nextBytes)
    fun hash(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)
    fun u16(value: Int) = byteArrayOf(value.toByte(), (value shr 8).toByte())
    fun u32(value: Int) = ByteArray(4) { (value ushr (it * 8)).toByte() }
    fun read16(bytes: ByteArray, offset: Int = 0): Int =
        (bytes[offset].toInt() and 255) or ((bytes[offset + 1].toInt() and 255) shl 8)
    fun read32(bytes: ByteArray, offset: Int = 0): Int {
        val value = (0..3).fold(0L) { v, i -> v or ((bytes[offset + i].toLong() and 255) shl (i * 8)) }
        require(value <= Int.MAX_VALUE) { "Invalid size" }
        return value.toInt()
    }
    fun parseSecret(code: String): ByteArray {
        val normalized = code.filterNot { it.isWhitespace() || it == '-' }
        require(normalized.length == 32 && normalized.all { it in "0123456789abcdefABCDEF" }) { "Invalid pairing code" }
        return normalized.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    }
    fun formatSecret(secret: ByteArray): String {
        require(secret.size == 16)
        return secret.joinToString("") { "%02X".format(it.toInt() and 255) }.chunked(4).joinToString("-")
    }
    fun textBytes(text: String): ByteArray {
        require(text.isNotEmpty() && text.length <= MAX_TEXT) { "Text size invalid" }
        val bytes = try {
            val buffer = Charsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).encode(CharBuffer.wrap(text))
            ByteArray(buffer.remaining()).also(buffer::get)
        } catch (_: java.nio.charset.CharacterCodingException) { throw IllegalArgumentException("Invalid text") }
        require(bytes.isNotEmpty() && bytes.size <= MAX_TEXT) { "Text must be 1–65536 UTF-8 bytes" }
        return bytes
    }
    fun strictText(bytes: ByteArray): String {
        require(bytes.isNotEmpty() && bytes.size <= MAX_TEXT)
        return try {
            Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: java.nio.charset.CharacterCodingException) { throw IllegalArgumentException("Invalid UTF-8") }
    }
    private fun hmac(key: ByteArray, data: ByteArray): ByteArray = Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(key, "HmacSHA256")); doFinal(data)
    }
    fun deriveKey(secret: ByteArray, macChallenge: ByteArray, androidChallenge: ByteArray): ByteArray {
        require(secret.size == 16 && macChallenge.size == 16 && androidChallenge.size == 16)
        val prk = hmac(macChallenge + androidChallenge, secret)
        return hmac(prk, "ClipboardBridge/v2/session".toByteArray(Charsets.US_ASCII) + byteArrayOf(1))
    }
    fun aad(kind: Int, role: Int, id: Int, length: Int): ByteArray =
        byteArrayOf(2, kind.toByte(), role.toByte()) + u16(id) + u32(length)
    fun seal(key: ByteArray, aad: ByteArray, plain: ByteArray, nonce: ByteArray = randomBytes(12)): ByteArray {
        require(key.size == 32 && nonce.size == 12)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD(aad)
        return nonce + cipher.doFinal(plain)
    }
    fun open(key: ByteArray, aad: ByteArray, envelope: ByteArray): ByteArray {
        require(envelope.size in 28..MAX_ENVELOPE)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, envelope.copyOfRange(0, 12)))
        cipher.updateAAD(aad)
        return try { cipher.doFinal(envelope.copyOfRange(12, envelope.size)) }
        catch (_: java.security.GeneralSecurityException) { throw IllegalArgumentException("Authentication failed") }
    }
    class Packet(val type: Int, val id: Int, val payload: ByteArray) {
        init {
            require(type in listOf(START, PART, FINISH, IMAGE_PART) && id in 1..65535 && payload.size <= if (type == IMAGE_PART) 238 else 14)
            require(when (type) { START -> payload.size == 5; PART -> payload.size in 3..14; IMAGE_PART -> payload.size in 3..238; else -> payload.isEmpty() })
        }
        fun encode() = byteArrayOf(2, type.toByte()) + u16(id) + u16(payload.size) + payload
    }
    fun decode(bytes: ByteArray): Packet {
        require(bytes.size in 6..244 && bytes[0] == 2.toByte()) { "Unsupported protocol; update both apps" }
        require(read16(bytes, 4) == bytes.size - 6)
        return Packet(bytes[1].toInt() and 255, read16(bytes, 2), bytes.copyOfRange(6, bytes.size))
    }
    class Outbound(val kind: Int, val id: Int, val envelope: ByteArray) {
        val digest = hash(envelope)
        fun packets(imageFrameLimit: Int = 20): List<Packet> = buildList {
            val chunk = if (kind == IMAGE) imageFrameLimit.coerceIn(20, 244) - 8 else 12
            require((envelope.size + chunk - 1) / chunk <= 65536)
            add(Packet(START, id, byteArrayOf(kind.toByte()) + u32(envelope.size)))
            envelope.asList().chunked(chunk).forEachIndexed { index, bytes ->
                add(Packet(if (kind == IMAGE) IMAGE_PART else PART, id, u16(index) + bytes.toByteArray()))
            }
            add(Packet(FINISH, id, byteArrayOf()))
        }
    }
}

/** One content transfer per direction; small controls may interleave to avoid receipt deadlocks. */
class SecureSession(secret: ByteArray, val role: Int, val challenge: ByteArray = SecureProtocol.randomBytes(16)) {
    sealed interface Event {
        data class Send(val message: SecureProtocol.Outbound) : Event
        data object Authenticated : Event
        data class Text(val text: String) : Event
        data class Image(val image: ClipboardImage) : Event
        data class Offer(val offer: LanOffer) : Event
        data class Delivered(val bytes: Int) : Event
    }
    private data class Pending(val message: SecureProtocol.Outbound, val bytes: Int, val created: Long,
        var deadline: Long? = null, var retries: Int = 0)
    private class Assembly(val kind: Int, val length: Int, val created: Long, var updated: Long) {
        val data = java.io.ByteArrayOutputStream(length)
        var nextIndex = 0
    }
    private data class Completed(val kind: Int, val digest: ByteArray, val receipt: SecureProtocol.Outbound?)
    private val secret = secret.copyOf()
    private val peerRole = if (role == 1) 2 else 1
    private var key: ByteArray? = null
    private var peerChallenge: ByteArray? = null
    private var nextId = 1
    private var started = false
    private var peerAuthenticated = false
    private var ownAuthenticated = false
    var authenticated = false
        private set
    private val pending = mutableMapOf<Int, Pending>()
    private val assemblies = mutableMapOf<Int, Assembly>()
    private val completed = linkedMapOf<Int, Completed>()
    private val completedIds = mutableSetOf<Int>()
    private var sessionMessage: SecureProtocol.Outbound? = null
    private var sessionDeadline: Long? = null
    private var sessionRetried = false
    val incomingImageProgress: Float? get() = assemblies.values.firstOrNull { it.kind == SecureProtocol.IMAGE }
        ?.let { it.data.size().toFloat() / it.length }
    val waitingForContent: Boolean get() = pending.values.any { SecureProtocol.isContent(it.message.kind) }
    init { require(secret.size == 16 && role in 1..2 && challenge.size == 16) }

    fun start(): List<Event> {
        check(!started)
        started = true
        val message = SecureProtocol.Outbound(SecureProtocol.SESSION, allocateId(), challenge.copyOf())
        sessionMessage = message
        return listOf(Event.Send(message))
    }
    private fun allocateId(): Int { check(nextId <= 65535) { "Reconnect to reset IDs" }; return nextId++ }
    private fun encrypted(kind: Int, bytes: ByteArray): SecureProtocol.Outbound {
        val id = allocateId()
        val data = SecureProtocol.seal(checkNotNull(key), SecureProtocol.aad(kind, role, id, bytes.size + 28), bytes)
        return SecureProtocol.Outbound(kind, id, data)
    }
    fun sendText(text: String, now: Long): List<Event> {
        check(authenticated && !waitingForContent) { "Not ready" }
        val bytes = SecureProtocol.textBytes(text)
        val message = encrypted(SecureProtocol.TEXT, bytes)
        pending[message.id] = Pending(message, bytes.size, now)
        return listOf(Event.Send(message))
    }
    fun sendImage(image: ClipboardImage, now: Long): List<Event> {
        check(role == 1 && authenticated && !waitingForContent)
        require(image.bytes.size <= ClipboardImage.MAX_BYTES && image.width <= ClipboardImage.MAX_DIMENSION && image.height <= ClipboardImage.MAX_DIMENSION)
        val message = encrypted(SecureProtocol.IMAGE, image.body())
        pending[message.id] = Pending(message, image.bytes.size, now)
        return listOf(Event.Send(message))
    }
    val waitingForOffer get() = pending.values.any { it.message.kind == SecureProtocol.LAN_OFFER }
    fun sendLanOffer(offer: LanOffer, now: Long): List<Event> {
        check(role == 2 && authenticated && !waitingForOffer)
        val message = encrypted(SecureProtocol.LAN_OFFER, offer.body())
        pending[message.id] = Pending(message, 0, now)
        return listOf(Event.Send(message))
    }
    fun shouldSend(id: Int, kind: Int) = when (kind) {
        SecureProtocol.SESSION -> !authenticated
        SecureProtocol.AUTH, SecureProtocol.TEXT, SecureProtocol.IMAGE, SecureProtocol.LAN_OFFER -> pending.containsKey(id)
        else -> true
    }
    fun transportCompleted(id: Int, now: Long) {
        pending[id]?.let { if (it.deadline == null) it.deadline = now + 5000 }
        if (id == sessionMessage?.id && peerChallenge == null && sessionDeadline == null) sessionDeadline = now + 5000
    }
    fun poll(now: Long): List<Event> {
        require(assemblies.values.none { now - it.updated >= 10000 || now - it.created >= 600000 }) { "Receive timeout" }
        val events = mutableListOf<Event>()
        if (peerChallenge == null && sessionDeadline?.let { now >= it } == true) {
            check(!sessionRetried) { "Authentication timeout" }
            sessionRetried = true; sessionDeadline = null
            events += Event.Send(checkNotNull(sessionMessage))
        }
        for (p in pending.values) {
            check(now - p.created < 600000) { "Transfer timeout" }
            if (p.deadline?.let { now >= it } == true) {
                check(p.retries == 0) { "Receipt timeout" }
                p.retries++; p.deadline = null
                events += Event.Send(p.message)
            }
        }
        return events
    }
    fun receive(packet: SecureProtocol.Packet, now: Long): List<Event> {
        check(started)
        when (packet.type) {
            SecureProtocol.START -> {
                val kind = packet.payload[0].toInt() and 255
                val length = SecureProtocol.read32(packet.payload, 1)
                require(kind in 0..5 && packet.id !in assemblies && assemblies.size < 5)
                require(!completedIds.contains(packet.id) || completed.containsKey(packet.id)) { "Old replay" }
                require(if (kind == SecureProtocol.SESSION) length == 16 && packet.id == 1
                    else length in 28..(when (kind) { SecureProtocol.IMAGE -> SecureProtocol.MAX_ENVELOPE; SecureProtocol.TEXT -> SecureProtocol.MAX_TEXT + 28; SecureProtocol.LAN_OFFER -> 128; else -> 96 }))
                if (kind == SecureProtocol.LAN_OFFER) check(authenticated && role == 1)
                if (SecureProtocol.isContent(kind)) {
                    require(kind != SecureProtocol.IMAGE || role == 2)
                    check(authenticated)
                    require(assemblies.values.none { SecureProtocol.isContent(it.kind) })
                }
                assemblies[packet.id] = Assembly(kind, length, now, now)
                return emptyList()
            }
            SecureProtocol.PART, SecureProtocol.IMAGE_PART -> {
                val assembly = checkNotNull(assemblies[packet.id])
                require((packet.type == SecureProtocol.IMAGE_PART) == (assembly.kind == SecureProtocol.IMAGE))
                require(SecureProtocol.read16(packet.payload) == assembly.nextIndex)
                require(assembly.data.size() + packet.payload.size - 2 <= assembly.length)
                assembly.data.write(packet.payload, 2, packet.payload.size - 2)
                assembly.nextIndex++; assembly.updated = now
                return emptyList()
            }
            else -> {
                val assembly = checkNotNull(assemblies.remove(packet.id))
                require(assembly.data.size() == assembly.length)
                return process(assembly.kind, packet.id, assembly.data.toByteArray(), now)
            }
        }
    }
    private fun process(kind: Int, id: Int, envelope: ByteArray, now: Long): List<Event> {
        val digest = SecureProtocol.hash(envelope)
        completed[id]?.let {
            require(it.kind == kind && MessageDigest.isEqual(it.digest, digest)) { "Conflicting replay" }
            return it.receipt?.let { receipt -> listOf(Event.Send(receipt)) } ?: emptyList()
        }
        require(!completedIds.contains(id))
        val events = mutableListOf<Event>()
        var receipt: SecureProtocol.Outbound? = null
        if (kind == SecureProtocol.SESSION) {
            require(peerChallenge == null && id == 1)
            peerChallenge = envelope.copyOf(); sessionDeadline = null
            key = if (role == 1) SecureProtocol.deriveKey(secret, challenge, envelope)
                else SecureProtocol.deriveKey(secret, envelope, challenge)
            val hello = encrypted(SecureProtocol.AUTH, byteArrayOf(role.toByte()))
            pending[hello.id] = Pending(hello, 0, now)
            events += Event.Send(hello)
        } else {
            val plain = SecureProtocol.open(checkNotNull(key), SecureProtocol.aad(kind, peerRole, id, envelope.size), envelope)
            when (kind) {
                SecureProtocol.AUTH -> {
                    require(!peerAuthenticated && plain.contentEquals(byteArrayOf(peerRole.toByte())))
                    peerAuthenticated = true
                }
                SecureProtocol.TEXT -> {
                    check(authenticated)
                    events += Event.Text(SecureProtocol.strictText(plain))
                }
                SecureProtocol.IMAGE -> {
                    check(authenticated && role == 2)
                    events += Event.Image(ClipboardImage.fromBody(plain))
                }
                SecureProtocol.LAN_OFFER -> {
                    check(authenticated && role == 1)
                    events += Event.Offer(LanOffer.decode(plain))
                }
                SecureProtocol.RECEIPT -> {
                    require(plain.size == 34)
                    val target = SecureProtocol.read16(plain)
                    pending[target]?.let { p ->
                        require(MessageDigest.isEqual(p.message.digest, plain.copyOfRange(2, 34))) { "Invalid receipt" }
                        pending.remove(target)
                        if (p.message.kind == SecureProtocol.AUTH) ownAuthenticated = true
                        else if (p.message.kind != SecureProtocol.LAN_OFFER) events += Event.Delivered(p.bytes)
                    }
                }
            }
            if (kind == SecureProtocol.AUTH || kind == SecureProtocol.LAN_OFFER || SecureProtocol.isContent(kind)) {
                receipt = encrypted(SecureProtocol.RECEIPT, SecureProtocol.u16(id) + digest)
                events += Event.Send(receipt)
            }
        }
        completedIds += id
        completed[id] = Completed(kind, digest, receipt)
        while (completed.size > 64) completed.remove(completed.keys.first())
        if (!authenticated && ownAuthenticated && peerAuthenticated) {
            authenticated = true; events += Event.Authenticated
        }
        return events
    }
}

class SecureOutbox {
    data class Item(val bytes: ByteArray, val id: Int, val final: Boolean, val created: Long, val index: Int, val total: Int, val kind: Int)
    private class Cursor(val message: SecureProtocol.Outbound, val created: Long, imageFrameLimit: Int) {
        val packets = message.packets(imageFrameLimit)
        var index = 0
    }
    private val control = ArrayDeque<Cursor>()
    private val text = ArrayDeque<Cursor>()
    val isEmpty get() = control.isEmpty() && text.isEmpty()
    fun add(message: SecureProtocol.Outbound, now: Long, imageFrameLimit: Int = 20) {
        check(control.size + text.size < 32) { "Queue full" }
        (if (SecureProtocol.isContent(message.kind)) text else control).addLast(Cursor(message, now, imageFrameLimit))
    }
    fun next(session: SecureSession): Item? {
        while (!isEmpty) {
            val queue = if (control.isNotEmpty()) control else text
            val cursor = queue.first()
            if (cursor.index == 0 && !session.shouldSend(cursor.message.id, cursor.message.kind)) { queue.removeFirst(); continue }
            val index = cursor.index++
            val packet = cursor.packets[index]
            val last = cursor.index == cursor.packets.size
            if (last) queue.removeFirst()
            return Item(packet.encode(), packet.id, last, cursor.created, index + 1, cursor.packets.size, cursor.message.kind)
        }
        return null
    }
}
