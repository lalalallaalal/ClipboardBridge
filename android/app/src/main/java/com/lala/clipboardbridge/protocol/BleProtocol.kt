package com.lala.clipboardbridge.protocol

import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.UUID

object BleProtocol {
    val SERVICE: UUID = UUID.fromString("9B6D0001-8F2A-4C3D-A75E-6D46E218C900")
    val RX: UUID = UUID.fromString("9B6D0002-8F2A-4C3D-A75E-6D46E218C900")
    val TX: UUID = UUID.fromString("9B6D0003-8F2A-4C3D-A75E-6D46E218C900")
    val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805F9B34FB")
    const val MAC_HELLO = "Hello macOS"
    const val ANDROID_HELLO = "Hello Android"

    enum class Type(val code: Int) { HELLO(1), ACK(2) }
    data class Frame(val type: Type, val id: Int, val payload: String = "") {
        init {
            require(id in 1..65535) { "Invalid message ID" }
            require(if (type == Type.ACK) payload.isEmpty()
                else payload == MAC_HELLO || payload == ANDROID_HELLO) { "Invalid fixed payload" }
        }

        fun encode(): ByteArray {
            val body = payload.toByteArray(Charsets.UTF_8)
            return byteArrayOf(1, type.code.toByte(), id.toByte(), (id shr 8).toByte(),
                body.size.toByte(), 0) + body
        }
    }

    fun decode(bytes: ByteArray): Frame {
        require(bytes.size in 6..20) { "Invalid frame size" }
        fun uint(index: Int) = bytes[index].toInt() and 0xff
        require(uint(0) == 1) { "Unsupported version" }
        val type = Type.entries.firstOrNull { it.code == uint(1) }
            ?: throw IllegalArgumentException("Unsupported type")
        val length = uint(4) or (uint(5) shl 8)
        require(length == bytes.size - 6) { "Length mismatch" }
        val payload = try {
            Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes, 6, length)).toString()
        } catch (_: java.nio.charset.CharacterCodingException) {
            throw IllegalArgumentException("Invalid UTF-8")
        }
        return Frame(type, uint(2) or (uint(3) shl 8), payload)
    }
}

/** Pure per-connection state. Time is monotonic milliseconds, supplied by the transport. */
class HelloSession(private val localHello: String, private val peerHello: String) {
    sealed interface Received {
        data class Hello(val ack: BleProtocol.Frame, val isNew: Boolean) : Received
        data class Delivered(val id: Int) : Received
        data object Ignored : Received
    }
    sealed interface Timeout {
        data class Retry(val frame: BleProtocol.Frame) : Timeout
        data class Failed(val id: Int) : Timeout
    }
    private var nextId = 1
    private var pending: BleProtocol.Frame? = null
    private var deadline: Long? = null
    private var retried = false
    private val receivedIds = mutableSetOf<Int>()
    val isWaiting: Boolean get() = pending != null

    fun beginHello(): BleProtocol.Frame {
        check(pending == null) { "ACK pending" }
        check(nextId <= 65535) { "Reconnect to reset message IDs" }
        val frame = BleProtocol.Frame(BleProtocol.Type.HELLO, nextId++, localHello)
        pending = frame
        deadline = null
        retried = false
        return frame
    }

    fun shouldSend(frame: BleProtocol.Frame): Boolean =
        frame.type == BleProtocol.Type.ACK || frame == pending

    fun transportCompleted(frame: BleProtocol.Frame, now: Long) {
        if (frame.type == BleProtocol.Type.HELLO && pending == frame && deadline == null) {
            deadline = now + 3000
        }
    }

    fun receive(frame: BleProtocol.Frame): Received {
        if (frame.type == BleProtocol.Type.ACK) {
            if (pending?.id != frame.id) return Received.Ignored
            pending = null
            deadline = null
            return Received.Delivered(frame.id)
        }
        require(frame.payload == peerHello) { "Unexpected peer payload" }
        return Received.Hello(BleProtocol.Frame(BleProtocol.Type.ACK, frame.id), receivedIds.add(frame.id))
    }

    fun poll(now: Long): Timeout? {
        val due = deadline ?: return null
        val frame = pending ?: return null
        if (now < due) return null
        deadline = null
        if (!retried) {
            retried = true
            return Timeout.Retry(frame)
        }
        pending = null
        return Timeout.Failed(frame.id)
    }
}
