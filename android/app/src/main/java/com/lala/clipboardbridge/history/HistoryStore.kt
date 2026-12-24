package com.lala.clipboardbridge.history

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import androidx.core.graphics.scale
import com.lala.clipboardbridge.protocol.ClipboardImage
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.KeyStore
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import kotlin.coroutines.resume

class HistoryStore(context: Context) {
    private val preferences = context.getSharedPreferences("clipboardbridge.history", Context.MODE_PRIVATE)
    var enabled by mutableStateOf(preferences.getBoolean("enabled", true))
        private set
    var entries by mutableStateOf<List<HistorySummary>>(emptyList())
        private set
    var status by mutableStateOf("주고받은 내용을 이 휴대폰에 암호화해서 보관해요.")
        private set
    private val directory = File(context.noBackupFilesDir, "shared-history-v1")
    private val resolver = context.applicationContext.contentResolver
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "ClipboardBridge-History").apply { isDaemon = true } }
    private var archive: HistoryArchive? = null // Worker only.
    private val generation = AtomicInteger()
    private val pending = AtomicInteger()
    private val refreshTimer = object : Runnable {
        override fun run() { refresh(); main.postDelayed(this, 60000) }
    }
    init {
        if (!enabled) status = "기록을 더 남기지 않아요. 지금까지의 기록은 그대로 있어요."
        refresh(); main.postDelayed(refreshTimer, 60000)
    }
    private fun storage(): HistoryArchive {
        archive?.let { return it }
        val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val alias = "ClipboardBridge.History.v1"
        val existing = directory.listFiles().orEmpty().any { it.extension == "cbh" }
        val key = (keys.getKey(alias, null) as? SecretKey) ?: run {
            check(!existing)
            KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
                init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256).setRandomizedEncryptionRequired(true).build())
                generateKey()
            }
        }
        return HistoryArchive(directory, key).also { archive = it }
    }
    private fun publish() {
        val store = storage(); val rows = store.list(); val damaged = store.damagedFiles
        main.post {
            entries = rows
            if (damaged) status = "일부 기록을 읽지 못해 새 기록을 남기지 않고 있어요. ‘전체 삭제’를 누르면 처음부터 다시 시작할 수 있어요."
        }
    }
    private fun failed(message: String) { main.post { status = message } }
    fun updateEnabled(value: Boolean) {
        enabled = value; generation.incrementAndGet()
        preferences.edit { putBoolean("enabled", value) }
        status = if (value) "지금부터 주고받는 내용을 보관해요." else "기록을 더 남기지 않아요. 지금까지의 기록은 그대로 있어요."
    }
    fun refresh() {
        worker.execute { try { publish() } catch (_: Exception) { failed("기록을 열지 못했어요. 보내고 받는 데는 문제없어요.") } }
    }
    fun record(direction: HistoryDirection, kind: HistoryKind, payload: ByteArray) {
        if (!enabled) return
        if (pending.incrementAndGet() > 8) { pending.decrementAndGet(); status = "한꺼번에 많이 주고받아 방금 내용은 기록하지 못했어요."; return }
        val epoch = generation.get()
        val record = HistoryRecord(direction = direction, kind = kind, payload = payload.copyOf())
        worker.execute {
            try {
                if (epoch != generation.get()) return@execute
                val thumbnail = if (kind == HistoryKind.IMAGE) thumbnail(record.payload) else null
                storage().append(record.copy(thumbnail = thumbnail)); publish()
            } catch (_: Exception) { failed("일부 기록을 저장하지 못했어요. 보내고 받는 데는 문제없어요.") }
            finally { pending.decrementAndGet() }
        }
    }
    /** Lets a long series of photos wait for the encryption to catch up instead of losing records. */
    fun afterBacklog(action: () -> Unit) {
        if (pending.get() < 4) action() else worker.execute { main.post(action) }
    }
    private fun thumbnail(bytes: ByteArray): ByteArray? {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        var sample = 1
        while (maxOf(options.outWidth, options.outHeight) / sample > 384) sample *= 2
        options.inJustDecodeBounds = false; options.inSampleSize = sample
        val source = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: return null
        val scale = minOf(1.0, 192.0 / maxOf(source.width, source.height))
        val image = source.scale(maxOf(1, (source.width * scale).toInt()), maxOf(1, (source.height * scale).toInt()), true)
        return try {
            ByteArrayOutputStream().use { out ->
                image.compress(Bitmap.CompressFormat.JPEG, 65, out)
                out.toByteArray().takeIf { it.size <= 65536 }
            }
        } finally { if (source !== image) source.recycle(); image.recycle() }
    }
    private fun readRecord(id: UUID): HistoryRecord {
        val store = storage()
        check(store.list().any { it.id == id })
        return store.read(id)
    }
    fun read(id: UUID, completion: (HistoryRecord) -> Unit) {
        worker.execute {
            try {
                val record = readRecord(id)
                main.post { completion(record) }
            } catch (_: Exception) { failed("이 기록을 열 수 없어요. 보관 기간이 지났거나 삭제됐을 수 있어요."); runCatching { publish() } }
        }
    }
    suspend fun previewImage(id: UUID): Bitmap? = suspendCancellableCoroutine { continuation ->
        worker.execute {
            if (!continuation.isActive) return@execute
            val bitmap = try {
                val record = readRecord(id)
                if (record.kind == HistoryKind.IMAGE && continuation.isActive) {
                    BitmapFactory.decodeByteArray(record.payload, 0, record.payload.size)
                } else null
            } catch (_: Exception) {
                null
            }
            continuation.resume(bitmap)
        }
    }
    /** Explicit user export into the gallery. The encrypted record is unchanged; needs no storage permission. */
    fun saveImage(id: UUID, completion: (String) -> Unit) {
        worker.execute {
            val saved = try { export(readRecord(id)); true } catch (_: Exception) { runCatching { publish() }; false }
            main.post {
                status = if (saved) "갤러리의 ClipboardBridge 앨범에 저장했어요."
                    else "이미지를 저장하지 못했어요. 보관 기간이 지났거나 저장 공간이 부족할 수 있어요."
                completion(status)
            }
        }
    }
    private fun export(record: HistoryRecord) {
        check(record.kind == HistoryKind.IMAGE)
        val format = ClipboardImage.formatOf(record.payload) // Saved exactly as shared: PNG or JPEG.
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, SavedImages.fileName(record.timestamp, extension = format.extension))
            put(MediaStore.Images.Media.MIME_TYPE, format.mime)
            put(MediaStore.Images.Media.RELATIVE_PATH, SavedImages.ALBUM)
            put(MediaStore.Images.Media.IS_PENDING, 1) // Hidden from the gallery and the watcher until complete.
        }
        val uri = checkNotNull(resolver.insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values))
        try {
            checkNotNull(resolver.openOutputStream(uri)).use { it.write(record.payload) }
            check(resolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null) == 1)
        } catch (error: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw error
        }
    }
    fun delete(id: UUID) {
        worker.execute {
            try { storage().delete(id); publish(); main.post { status = "기록을 삭제했어요." } }
            catch (_: Exception) { failed("기록을 삭제하지 못했어요.") }
        }
    }
    fun clear() {
        generation.incrementAndGet()
        worker.execute {
            try {
                directory.listFiles().orEmpty().filter { it.extension in listOf("cbh", "tmp") }.forEach { check(it.delete()) }
                archive = null
                main.post { entries = emptyList(); status = "이 휴대폰의 기록을 모두 삭제했어요." }
            } catch (_: Exception) { failed("기록을 삭제하지 못했어요.") }
        }
    }
}
