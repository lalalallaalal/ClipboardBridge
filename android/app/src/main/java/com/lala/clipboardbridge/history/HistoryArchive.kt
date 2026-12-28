package com.lala.clipboardbridge.history

import com.lala.clipboardbridge.protocol.ClipboardImage
import com.lala.clipboardbridge.protocol.SecureProtocol
import com.lala.clipboardbridge.protocol.ShareFile
import java.io.*
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

enum class HistoryDirection { TO_PHONE, TO_MAC }
enum class HistoryKind { TEXT, IMAGE, FILE }
/** All that is kept of a file: its name and size. */
class HistoryFile(val name: String, val size: Long) {
    init { require(name.toByteArray().size in 1..ShareFile.MAX_NAME && size in 0..ShareFile.MAX_SIZE) }
    fun body() = ByteArray(8) { (size ushr (it * 8)).toByte() } + name.toByteArray()
    companion object {
        fun decode(bytes: ByteArray): HistoryFile {
            require(bytes.size in 9..8 + ShareFile.MAX_NAME)
            return HistoryFile(SecureProtocol.strictText(bytes.copyOfRange(8, bytes.size)),
                (0..7).fold(0L) { value, i -> value or ((bytes[i].toLong() and 255) shl (8 * i)) })
        }
    }
}
data class HistoryRecord(val id: UUID = UUID.randomUUID(), val timestamp: Long = System.currentTimeMillis(),
    val direction: HistoryDirection, val kind: HistoryKind, val payload: ByteArray, val thumbnail: ByteArray? = null) {
    fun validate() {
        when (kind) {
            HistoryKind.TEXT -> SecureProtocol.strictText(payload)
            HistoryKind.IMAGE -> ClipboardImage(payload, forLan = true)
            HistoryKind.FILE -> HistoryFile.decode(payload)
        }
        require((thumbnail?.size ?: 0) <= 65536)
    }
    fun summary(): HistorySummary {
        val file = if (kind == HistoryKind.FILE) HistoryFile.decode(payload) else null
        return HistorySummary(id, timestamp, direction, kind, file?.size?.toInt() ?: payload.size,
            file?.name ?: if (kind == HistoryKind.TEXT) String(payload, Charsets.UTF_8).take(160) else "이미지", thumbnail)
    }
}
/** `bytes` is the size of what was shared, for a file not of what is kept. */
data class HistorySummary(val id: UUID, val timestamp: Long, val direction: HistoryDirection,
    val kind: HistoryKind, val bytes: Int, val preview: String, val thumbnail: ByteArray?)

/** Confined to one worker. All metadata, thumbnails and payloads are inside authenticated encryption. */
class HistoryArchive(private val directory: File, private val key: SecretKey,
    private val clock: () -> Long = System::currentTimeMillis, private val maxCount: Int = 100,
    private val maxBytes: Long = 128L * 1024 * 1024, private val retention: Long = 7L * 86400000) {
    private val index = mutableMapOf<UUID, Pair<HistorySummary, Long>>()
    var damagedFiles = false
        private set
    init {
        check(directory.isDirectory || directory.mkdirs())
        for (file in directory.listFiles().orEmpty().filter { it.extension == "cbh" }) {
            val id = runCatching { UUID.fromString(file.nameWithoutExtension) }.getOrNull() ?: continue
            try { index[id] = read(id).summary() to file.length() } catch (_: Exception) { damagedFiles = true }
        }
        // Only encrypted temporary files are used; remove leftovers from interrupted atomic writes.
        directory.listFiles().orEmpty().filter { it.extension == "tmp" }.forEach { it.delete() }
        prune()
    }
    private fun path(id: UUID) = File(directory, "$id.cbh")
    private fun aad(id: UUID) = "ClipboardBridge/history/v1/$id".toByteArray(Charsets.UTF_8)
    fun read(id: UUID): HistoryRecord {
        val file = path(id)
        require(file.length() in 28..9_000_000)
        val sealed = file.readBytes()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, sealed.copyOfRange(0,12)))
        cipher.updateAAD(aad(id))
        val input = DataInputStream(ByteArrayInputStream(cipher.doFinal(sealed.copyOfRange(12,sealed.size))))
        require(input.readInt() == 1)
        val storedId = UUID(input.readLong(), input.readLong()); require(storedId == id)
        val timestamp = input.readLong()
        val direction = HistoryDirection.entries[input.readUnsignedByte()]
        val kind = HistoryKind.entries[input.readUnsignedByte()]
        val size = input.readInt(); require(size in 1..ClipboardImage.LAN_MAX_BYTES && size <= input.available())
        val payload = ByteArray(size).also { input.readFully(it) }
        val thumbSize = input.readInt(); require(thumbSize in 0..65536 && thumbSize == input.available())
        val thumbnail = if (thumbSize > 0) ByteArray(thumbSize).also { input.readFully(it) } else null
        return HistoryRecord(id, timestamp, direction, kind, payload, thumbnail).also { it.validate() }
    }
    fun append(record: HistoryRecord) {
        check(!damagedFiles)
        record.validate()
        if (index.containsKey(record.id)) return
        val plain = ByteArrayOutputStream()
        DataOutputStream(plain).use {
            it.writeInt(1); it.writeLong(record.id.mostSignificantBits); it.writeLong(record.id.leastSignificantBits)
            it.writeLong(record.timestamp); it.writeByte(record.direction.ordinal); it.writeByte(record.kind.ordinal)
            it.writeInt(record.payload.size); it.write(record.payload)
            it.writeInt(record.thumbnail?.size ?: 0); record.thumbnail?.let(it::write)
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key); cipher.updateAAD(aad(record.id))
        val encrypted = cipher.iv + cipher.doFinal(plain.toByteArray())
        require(encrypted.size <= maxBytes)
        val temporary = File(directory, "${record.id}.tmp")
        try {
            FileOutputStream(temporary).use { it.write(encrypted); it.fd.sync() }
            check(temporary.renameTo(path(record.id)))
        } finally { temporary.delete() }
        index[record.id] = record.summary() to encrypted.size.toLong()
        prune()
    }
    fun list(): List<HistorySummary> { prune(); return index.values.map { it.first }.sortedWith(compareByDescending<HistorySummary> { it.timestamp }.thenByDescending { it.id.toString() }) }
    fun delete(id: UUID) {
        val file = path(id)
        check(!file.exists() || file.delete())
        index.remove(id)
    }
    fun clear() {
        directory.listFiles().orEmpty().filter { it.extension in listOf("cbh", "tmp") }.forEach { check(it.delete()) }
        index.clear(); damagedFiles = false
    }
    private fun prune() {
        index.values.map { it.first }.filter { clock() - it.timestamp >= retention }.forEach { delete(it.id) }
        val rows = index.values.sortedWith(compareByDescending<Pair<HistorySummary, Long>> { it.first.timestamp }.thenByDescending { it.first.id.toString() }).toMutableList()
        var bytes = rows.sumOf { it.second }
        while (rows.size > maxCount || bytes > maxBytes) {
            val last = rows.removeAt(rows.lastIndex); delete(last.first.id); bytes -= last.second
        }
    }
}
