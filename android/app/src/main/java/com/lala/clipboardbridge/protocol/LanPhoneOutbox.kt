package com.lala.clipboardbridge.protocol

/** Main-looper owned: one outstanding phone→Mac item, independent of Mac→phone IDs. */
class LanPhoneOutbox {
    data class Request(val id: Long, val kind: Int, val bytes: ByteArray)
    data class Delivery(val status: Int, val milliseconds: Long)
    private data class Pending(val id: Long, val digest: ByteArray, val started: Long)
    private var pending: Pending? = null
    private var nextId = 1L
    val waiting get() = pending != null
    fun begin(kind: Int, bytes: ByteArray, now: Long): Request {
        check(pending == null && nextId <= 0xffffffffL)
        require(kind == LanProtocol.PHONE_TEXT || kind == LanProtocol.PHONE_IMAGE)
        if (kind == LanProtocol.PHONE_TEXT) SecureProtocol.strictText(bytes) else ClipboardImage(bytes, forLan = true)
        val id = nextId++
        pending = Pending(id, SecureProtocol.hash(bytes), now)
        return Request(id, kind, bytes)
    }
    fun complete(id: Long, body: ByteArray, now: Long): Delivery {
        val item = checkNotNull(pending)
        require(id == item.id && body.size == 33 && body[0].toInt() in 0..3)
        require(java.security.MessageDigest.isEqual(item.digest, body.copyOfRange(1,33)))
        check(now - item.started < 30000)
        pending = null
        return Delivery(body[0].toInt(), now - item.started)
    }
    fun expired(now: Long) = pending?.let { now - it.started >= 30000 } == true
}
