package com.lala.clipboardbridge.capture

import android.app.KeyguardManager
import android.content.Context
import android.content.ContentResolver
import android.content.ContentUris
import android.database.ContentObserver
import android.database.Cursor
import android.net.Uri
import android.os.CancellationSignal
import android.os.Bundle
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.UserManager
import android.provider.DocumentsContract
import android.provider.MediaStore
import com.lala.clipboardbridge.ble.BlePeripheralManager
import com.lala.clipboardbridge.ble.PeripheralState
import com.lala.clipboardbridge.history.SavedImages
import com.lala.clipboardbridge.protocol.ClipboardImage
import com.lala.clipboardbridge.protocol.ReceiverRecovery
import com.lala.clipboardbridge.sharing.ShareReader
import androidx.core.net.toUri
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** Service-owned directory or opt-in MediaStore observer. Never reads a clipboard. */
class ScreenshotForwarder(private val context: Context, private val ble: BlePeripheralManager,
    private val preferences: ScreenshotPreferences) {
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "ClipboardBridge-Capture").apply { isDaemon = true } }
    private val epoch = AtomicInteger()
    private var session: Session? = null
    private var prepared: Prepared? = null
    private var blocked: String? = null
    private var blockedReason = ""
    private var closed = false
    private var screenOff = false
    private class Session(val epoch: Int, val key: String, val tree: Uri?, val allImages: Boolean) {
        var attempt: Attempt? = null // Main-thread ownership; cancellation is thread safe.
        val recovery = ReceiverRecovery().apply { start() }
        val wallTime = System.currentTimeMillis()
        val started = SystemClock.elapsedRealtime()
        val selection = ScreenshotSelection(wallTime, allImages)
        var mediaEpoch: MediaImageEpoch? = null // Worker only.
        var cursor: Cursor? = null // Worker thread only, including close.
        var checking = false // Main thread only.
        var changed = false // Coalesced while a query/image preparation is in progress.
    }
    private class Attempt {
        val cancel = CancellationSignal()
        val deadline = ImageScanDeadline(SystemClock.uptimeMillis())
        fun preparing() {
            if (!deadline.preparing(SystemClock.uptimeMillis())) cancel.cancel()
            cancel.throwIfCanceled()
        }
    }
    private data class Prepared(val epoch: Int, val image: ClipboardImage, val at: Long)
    private data class Scan(val image: ClipboardImage?, val settling: Boolean, val skipped: Boolean)
    private val check = Runnable { checkFolder() }
    private val observer = object : ContentObserver(main) {
        override fun onChange(selfChange: Boolean) {
            session?.changed = true
            if (session?.checking == false) schedule(80)
        }
    }

    fun screenOff() { screenOff = true; sync(ble.state) }
    fun screenOn() { screenOff = false; sync(ble.state) }
    fun sync(state: PeripheralState) {
        if (closed) return
        val folder = preferences.folder
        val allImages = preferences.allImages
        val key = (if (allImages) "media" else folder?.toString()) + ":" + preferences.revision
        val unlocked = storageAvailable(allImages)
        val eligible = preferences.enabled && (allImages || folder != null) && state.receiverRunning && state.lanConnected && unlocked
        if (!eligible) {
            val wasRunning = session != null
            stopSession()
            if (preferences.enabled || wasRunning) preferences.message(when {
                !preferences.enabled -> "자동 보내기 꺼짐"
                !allImages && folder == null -> "스크린샷 폴더를 선택해 주세요."
                !unlocked -> "잠금을 풀면 새 이미지 감지를 재개합니다."
                else -> "고속 연결 후 새로 저장되는 이미지부터 보냅니다."
            })
            return
        }
        if (blocked == key) { preferences.message(blockedReason); return }
        if (session?.key != key) {
            stopSession()
            if ((!allImages && !ScreenshotPreferences.validFolder(folder!!)) || !preferences.hasReadGrant()) {
                blocked = key
                blockedReason = if (allImages) "사진 전체 읽기 권한이 필요합니다. 권한을 다시 허용해 주세요."
                    else "폴더 접근이 필요합니다. 스크린샷 폴더를 다시 선택해 주세요."
                preferences.message(blockedReason)
                return
            }
            session = Session(epoch.incrementAndGet(), key, folder, allImages)
            preferences.message("이전 이미지를 제외하고 새 이미지 감지를 준비합니다.")
            schedule(0)
        }
        flush()
    }

    private fun stopSession() {
        main.removeCallbacks(check)
        prepared = null
        val previous = session ?: return
        session = null; epoch.incrementAndGet(); previous.attempt?.cancel?.cancel()
        worker.execute { previous.cursor?.close(); previous.cursor = null }
    }
    private fun schedule(delay: Long) {
        if (closed || session == null) return
        val retryDelay = session?.recovery?.dueAt?.let { (it - SystemClock.elapsedRealtime()).coerceAtLeast(0) } ?: 0
        main.removeCallbacks(check); main.postDelayed(check, maxOf(delay, retryDelay))
    }
    private fun checkFolder() {
        val current = session ?: return
        if (closed) return
        if (!storageAvailable(current.allImages)) { sync(ble.state); return }
        if (current.checking) return // The worker's completion always schedules the next check.
        val elapsed = SystemClock.elapsedRealtime()
        if (kotlin.math.abs(System.currentTimeMillis() - (current.wallTime + elapsed - current.started)) > 10000) {
            stopSession(); sync(ble.state); return // Re-baseline on wall-clock jumps.
        }
        flush()
        if (session !== current) return
        current.checking = true
        current.changed = false
        current.recovery.consumed()
        val attempt = Attempt()
        current.attempt = attempt
        val canPrepare = prepared == null && !ble.state.waiting
        val timeout = object : Runnable {
            override fun run() {
                if (session !== current || current.attempt !== attempt) return
                val remaining = attempt.deadline.remaining(SystemClock.uptimeMillis()) ?: return
                if (remaining > 0) { main.postDelayed(this, remaining); return }
                // Wait for this worker to exit before retrying: never queue overlapping scans.
                attempt.cancel.cancel()
                preferences.message("이미지 확인이 지연되고 있어요. 응답이 돌아오면 자동으로 다시 시도합니다.")
            }
        }
        main.postDelayed(timeout, ImageScanDeadline.QUERY_MS)
        worker.execute {
            val result = runCatching { scan(current, attempt, canPrepare) }
            // Set on the worker, before posting: late main callbacks after sleep are not failures.
            attempt.deadline.finish()
            main.post {
                main.removeCallbacks(timeout)
                if (session !== current || closed) return@post
                current.attempt = null
                current.checking = false
                val completed = if (attempt.deadline.timedOut) Result.failure(android.os.OperationCanceledException()) else result
                completed.fold(onSuccess = { scan ->
                    current.recovery.authenticated()
                    if (scan.image != null) {
                        prepared = Prepared(current.epoch, scan.image, SystemClock.elapsedRealtime())
                        flush()
                    } else if (scan.skipped) preferences.message("이번 이미지를 읽지 못했습니다. 지원하는 일반 이미지인지 확인하고 공유 메뉴로 보내 주세요.")
                    else if (prepared == null && !ble.state.phoneSending)
                        preferences.message(if (current.allImages) "새로 저장되는 사진·이미지를 기다리고 있어요." else "새 캡처를 기다리고 있어요.")
                    schedule(if (current.changed) 80 else if (scan.settling) ScreenshotSelection.STABLE_MS else 1000)
                }, onFailure = { error ->
                    if (error is SecurityException || error is IllegalArgumentException || error is Error) {
                        fail(current, if (current.allImages) "사진 목록을 읽을 수 없거나 목록이 변경됐습니다. 접근 권한을 확인하고 자동 보내기를 다시 켜 주세요."
                            else "폴더를 읽을 수 없습니다. 접근 권한과 파일 수를 확인하고 폴더를 다시 선택해 주세요.")
                    } else {
                        // Keep the same generation/dedup baseline, including photos saved during a retry.
                        current.recovery.failed(SystemClock.elapsedRealtime())
                        preferences.message("이미지 확인이 지연됐어요. 잠시 후 자동으로 다시 시도합니다.")
                        schedule(0)
                    }
                })
            }
        }
    }
    private fun scan(current: Session, attempt: Attempt, canPrepare: Boolean): Scan {
        if (current.allImages) {
            if (Build.VERSION.SDK_INT >= 33) return scanMedia(current, attempt, canPrepare)
            error("Unsupported image mode")
        }
        val cancel = attempt.cancel
        cancel.throwIfCanceled()
        val tree = requireNotNull(current.tree)
        val parent = DocumentsContract.getTreeDocumentId(tree)
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parent)
        val projection = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE, DocumentsContract.Document.COLUMN_LAST_MODIFIED)
        val cursor = context.contentResolver.query(children, projection, null, null, null, cancel)
            ?: error("Unavailable")
        var retained = false
        try {
            require(cursor.count <= ScreenshotSelection.MAX_FILES)
            val files = ArrayList<CaptureFile>()
            while (cursor.moveToNext()) {
                cancel.throwIfCanceled()
                val id = cursor.getString(0) ?: continue
                val suffix = id.removePrefix("$parent/")
                if (!id.startsWith("$parent/") || suffix.isEmpty() || suffix in setOf(".", "..") || '/' in suffix || id.length > 2048) continue
                val name = cursor.getString(1) ?: continue
                if (name.length > 512) continue
                files.add(CaptureFile(id, name, cursor.getString(2) ?: "",
                    if (cursor.isNull(3)) -1 else cursor.getLong(3), if (cursor.isNull(4)) 0 else cursor.getLong(4)))
            }
            cancel.throwIfCanceled()
            if (epoch.get() != current.epoch) { error("Stale") }
            // Keep a directory cursor alive: local providers attach their file observer to its lifetime.
            cursor.registerContentObserver(observer)
            current.cursor?.close(); current.cursor = cursor; retained = true
            val selected = current.selection.update(files, SystemClock.elapsedRealtime(), System.currentTimeMillis())
            if (selected == null || !canPrepare) return Scan(null, current.selection.waiting, false)
            attempt.preparing()
            val image = try {
                ShareReader.image(context.contentResolver,
                    DocumentsContract.buildDocumentUriUsingTree(tree, selected.id), cancel)
            } catch (_: Exception) {
                cancel.throwIfCanceled()
                current.selection.consume(selected.id)
                return Scan(null, current.selection.waiting, true)
            }
            cancel.throwIfCanceled()
            current.selection.consume(selected.id)
            return Scan(image, current.selection.waiting, false)
        } finally { if (!retained) cursor.close() }
    }
    @androidx.annotation.RequiresApi(33)
    private fun scanMedia(current: Session, attempt: Attempt, canPrepare: Boolean): Scan {
        val cancel = attempt.cancel
        cancel.throwIfCanceled()
        val volume = MediaStore.VOLUME_EXTERNAL_PRIMARY
        val collection = MediaStore.Images.Media.getContentUri(volume)
        val version = MediaStore.getVersion(context, volume)
        if (current.mediaEpoch == null) {
            current.mediaEpoch = MediaImageEpoch(version, MediaStore.getGeneration(context, volume))
            // Baseline is the provider generation, not existing photo contents or a newest timestamp.
            current.selection.update(emptyList(), SystemClock.elapsedRealtime())
        }
        val baseline = requireNotNull(current.mediaEpoch)
        require(version == baseline.version)
        val projection = arrayOf(MediaStore.Images.Media._ID, MediaStore.Images.Media.DISPLAY_NAME,
            MediaStore.Images.Media.MIME_TYPE, MediaStore.Images.Media.SIZE, MediaStore.Images.Media.DATE_ADDED,
            MediaStore.Images.Media.GENERATION_MODIFIED, MediaStore.Images.Media.GENERATION_ADDED,
            MediaStore.Images.Media.IS_PENDING, MediaStore.Images.Media.IS_TRASHED, MediaStore.Images.Media.RELATIVE_PATH)
        val args = Bundle().apply {
            putString(ContentResolver.QUERY_ARG_SQL_SELECTION, MediaStore.Images.Media.GENERATION_ADDED + " > ? AND " +
                MediaStore.Images.Media.IS_PENDING + " = 0 AND " + MediaStore.Images.Media.IS_TRASHED + " = 0")
            putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, arrayOf(baseline.generation.toString()))
            putStringArray(ContentResolver.QUERY_ARG_SORT_COLUMNS, arrayOf(MediaStore.Images.Media.GENERATION_ADDED, MediaStore.Images.Media._ID))
            putInt(ContentResolver.QUERY_ARG_SORT_DIRECTION, ContentResolver.QUERY_SORT_DIRECTION_DESCENDING)
            putInt(ContentResolver.QUERY_ARG_LIMIT, 512)
        }
        val cursor = context.contentResolver.query(collection, projection, args, cancel) ?: error("Unavailable")
        var retained = false
        try {
            val files = ArrayList<CaptureFile>()
            var examined = 0
            while (examined++ < 512 && cursor.moveToNext()) {
                cancel.throwIfCanceled()
                if (!baseline.accepts(version, cursor.getLong(6), cursor.getInt(7) != 0, cursor.getInt(8) != 0)) continue
                // Images the user saved from history were already shared; sending them again would echo.
                if (SavedImages.inAlbum(cursor.getString(9))) continue
                val uri = ContentUris.withAppendedId(collection, cursor.getLong(0))
                files.add(CaptureFile(uri.toString(), cursor.getString(1) ?: "", cursor.getString(2) ?: "",
                    cursor.getLong(3), cursor.getLong(4) * 1000, cursor.getLong(5), cursor.getLong(6)))
            }
            require(MediaStore.getVersion(context, volume) == baseline.version)
            cancel.throwIfCanceled()
            if (epoch.get() != current.epoch) { error("Stale") }
            cursor.registerContentObserver(observer)
            current.cursor?.close(); current.cursor = cursor; retained = true
            val selected = current.selection.update(files, SystemClock.elapsedRealtime(), System.currentTimeMillis())
            if (selected == null || !canPrepare) return Scan(null, current.selection.waiting, false)
            attempt.preparing()
            val image = try { ShareReader.image(context.contentResolver, selected.id.toUri(), cancel) }
            catch (_: Exception) {
                cancel.throwIfCanceled(); current.selection.consume(selected.id)
                return Scan(null, current.selection.waiting, true)
            }
            cancel.throwIfCanceled()
            current.selection.consume(selected.id)
            return Scan(image, current.selection.waiting, false)
        } finally { if (!retained) cursor.close() }
    }
    private fun flush() {
        val pending = prepared ?: return
        if (session?.epoch != pending.epoch || SystemClock.elapsedRealtime() - pending.at >= ScreenshotSelection.MAX_WAIT_MS) {
            prepared = null; return
        }
        if (ble.state.waiting) return
        if (!preferences.hasReadGrant()) {
            session?.let { fail(it, if (it.allImages) "사진 접근이 해제됐습니다. 사진 전체 읽기를 다시 허용해 주세요."
                else "폴더 접근이 해제됐습니다. 스크린샷 폴더를 다시 선택해 주세요.") }
            return
        }
        if (!ble.state.receiverRunning || !ble.state.lanConnected || !preferences.enabled ||
            !storageAvailable(preferences.allImages)) { sync(ble.state); return }
        prepared = null // Clear before the sender's synchronous state callbacks.
        val sent = ble.state.sent
        ble.sendPhoneImage(pending.image)
        preferences.message(if (ble.state.sent > sent) "새 이미지 전송을 요청했어요. 결과는 공유 화면에서 확인하세요."
            else "전송 연결이 바뀌어 이번 이미지를 건너뛰었습니다.")
    }
    private fun fail(current: Session, message: String) {
        if (session !== current) return
        blocked = current.key; blockedReason = message; stopSession(); preferences.message(message)
    }
    private fun storageAvailable(allImages: Boolean) = ImageStorageAccess.allowed(allImages,
        context.getSystemService(UserManager::class.java).isUserUnlocked, screenOff,
        context.getSystemService(KeyguardManager::class.java).isDeviceLocked)
    fun close() {
        if (closed) return
        stopSession(); closed = true; worker.shutdown()
    }
}
