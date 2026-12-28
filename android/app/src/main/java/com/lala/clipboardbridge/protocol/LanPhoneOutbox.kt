package com.lala.clipboardbridge.protocol

/**
 * Main-looper owned: what is on its way from the phone to the Mac, independent of Mac→phone IDs. Texts and images go one
 * at a time. Parts of a file may overlap, so waiting for each answer does not slow a large file down.
 */
class LanPhoneOutbox {
    data class Request(val id: Long, val kind: Int, val bytes: ByteArray)
    data class Delivery(val status: Int, val milliseconds: Long)
    private class Pending(val id: Long, val kind: Int, val digest: ByteArray, val started: Long)
    private val pending = ArrayDeque<Pending>()
    private var lastAnswer = 0L
    private var nextId = 1L
    val waiting get() = pending.isNotEmpty()
    fun accepts(kind: Int) = pending.isEmpty() || pending.all { it.kind == LanProtocol.PHONE_FILE_PART } &&
        (kind == LanProtocol.PHONE_FILE_PART && pending.size < WINDOW || kind == LanProtocol.PHONE_FILE_END)
    /** `digest` saves hashing large parts on the main thread. */
    fun begin(kind: Int, bytes: ByteArray, now: Long, digest: ByteArray? = null): Request {
        check(accepts(kind) && nextId <= 0xffffffffL)
        when (kind) {
            LanProtocol.PHONE_TEXT -> SecureProtocol.strictText(bytes)
            LanProtocol.PHONE_IMAGE -> ClipboardImage(bytes, forLan = true)
            LanProtocol.PHONE_FILE -> ShareFile.decode(bytes)
            LanProtocol.PHONE_FILE_PART -> require(bytes.size in 1..LanProtocol.MAX_FILE_PART)
            LanProtocol.PHONE_FILE_END -> require(bytes.size == ShareFile.END_SIZE)
            else -> throw IllegalArgumentException("Not a phone item")
        }
        val id = nextId++
        if (pending.isEmpty()) lastAnswer = now
        pending.addLast(Pending(id, kind, digest ?: SecureProtocol.hash(bytes), now))
        return Request(id, kind, bytes)
    }
    fun complete(id: Long, body: ByteArray, now: Long): Delivery {
        val item = checkNotNull(pending.firstOrNull())
        val file = item.kind in LanProtocol.PHONE_FILE..LanProtocol.PHONE_FILE_END
        require(id == item.id && body.size == 33 && body[0].toInt() in 0..(if (file) ShareFile.NOT_SAVED else 3))
        require(java.security.MessageDigest.isEqual(item.digest, body.copyOfRange(1, 33)))
        check(!expired(now))
        pending.removeFirst(); lastAnswer = now
        return Delivery(body[0].toInt(), now - item.started)
    }
    /** Half a minute without any answer, however much is on its way. */
    fun expired(now: Long) = pending.isNotEmpty() && now - lastAnswer >= 30000
    companion object { const val WINDOW = 4 }
}
