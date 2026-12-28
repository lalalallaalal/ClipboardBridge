package com.lala.clipboardbridge.sharing

import android.content.ContentResolver
import android.content.res.AssetFileDescriptor
import android.net.Uri
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.util.Size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.lifecycle.ViewModel
import com.lala.clipboardbridge.ble.BlePeripheralManager
import com.lala.clipboardbridge.protocol.ClipboardImage
import com.lala.clipboardbridge.protocol.LanProtocol
import com.lala.clipboardbridge.protocol.SecureProtocol
import com.lala.clipboardbridge.protocol.ShareFile
import com.lala.clipboardbridge.protocol.ShareGroup
import com.lala.clipboardbridge.protocol.sizeText
import java.util.concurrent.Executors

/**
 * Photos and files the user shared together. All are opened at once: the permission to read them ends with the share
 * screen, an open file does not, so sending goes on after the screen is closed. Main thread only, except reading.
 */
class ShareBatch(private val resolver: ContentResolver, private val ble: BlePeripheralManager, private val sources: List<Uri>, private val type: String) {
    private sealed interface Item {
        class Photo(val image: ClipboardImage) : Item
        class File(val source: FileSource) : Item
    }
    private class Source(val file: AssetFileDescriptor, val mime: String?, val name: String?)
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "ClipboardBridge-Share-items").apply { isDaemon = true } }
    private val cancel = CancellationSignal()
    private val opened = arrayOfNulls<Source>(sources.size) // Worker only.
    private val files = mutableSetOf<FileSource>() // Not finished yet.
    private val id = SecureProtocol.randomBytes(ShareGroup.ID_SIZE)
    private val queue = ShareQueue<Item>(sources.size, ::prepare, ::send, ::changed)
    private var upload: FileUpload? = null
    private var tally = ShareTally()
    private var holding = false
    private var owned = true
    private var released = false
    val total get() = sources.size
    var phase by mutableStateOf(ShareQueue.Phase.WAITING)
        private set
    var sent by mutableStateOf(0)
        private set
    var skipped by mutableStateOf(0)
        private set
    val remaining get() = total - sent - skipped
    /** Includes the part of the current file that has arrived. */
    var progress by mutableStateOf(0f)
        private set
    private var photosOnly = type.startsWith("image/")
    var label by mutableStateOf(if (photosOnly) "사진 ${sources.size}장" else "파일 ${sources.size}개")
        private set
    /** Names and sizes of the first files, so the user sees what will be sent. */
    var names by mutableStateOf<List<String>>(emptyList())
        private set
    var previews by mutableStateOf<List<ImageBitmap>>(emptyList())
        private set

    init {
        worker.execute {
            for ((index, uri) in sources.withIndex()) {
                if (cancel.isCanceled) break
                opened[index] = try { open(uri) } catch (_: Exception) { null }
            }
            val found = opened.filterNotNull()
            val photos = found.count { it.name == null }; val rest = found.filter { it.name != null }
            val shown = rest.take(PREVIEWS).map { it.name + (it.file.length.takeIf { size -> size in 0..ShareFile.MAX_SIZE }?.let { size -> " · ${sizeText(size.toInt())}" } ?: "") }
            main.post {
                if (released) return@post
                if (photos > 0) {
                    photosOnly = rest.isEmpty()
                    label = if (photosOnly) "사진 ${total}장" else "사진과 파일 ${total}개"
                }
                names = if (rest.size > PREVIEWS) shown + "외 ${rest.size - PREVIEWS}개" else shown
            }
        }
        Thread({
            for (uri in sources.take(PREVIEWS)) {
                val picture = try { resolver.loadThumbnail(uri, Size(160, 160), cancel).asImageBitmap() } catch (_: Exception) { continue }
                main.post { if (!released) previews = previews + picture }
            }
        }, "ClipboardBridge-Previews").apply { isDaemon = true }.start()
    }
    /** Pictures have no name here: they are sent as photos and named by the Mac. */
    private fun open(uri: Uri): Source? {
        val mime = if (type.startsWith("image/")) type else resolver.getType(uri) ?: type
        val name = if (mime.startsWith("image/")) null else FileSource.name(resolver, uri, mime)
        return resolver.openAssetFileDescriptor(uri, "r", cancel)?.let { Source(it, mime, name) }
    }

    fun start() {
        if (released || holding || phase == ShareQueue.Phase.FINISHED || !ble.beginShare()) return
        holding = true
        begin()
    }
    private fun begin() {
        if (released) return
        // Just after connecting, the Mac may not have said yet what it understands.
        if (ble.state.lanConnected && !ble.featuresSettled) { main.postDelayed(::begin, 100); return }
        queue.start()
    }
    /** A photo that is on its way still arrives. A file may take minutes, so it is stopped and starts over later. */
    fun pause() { if (holding) { queue.pause(); upload?.cancel() } }

    private fun prepare(index: Int, done: (Item?) -> Unit) {
        worker.execute {
            val source = opened[index]; opened[index] = null
            val item = try {
                when {
                    source == null -> null
                    source.name == null -> Item.Photo(ShareReader.image(source.file, cancel))
                    else -> Item.File(FileSource(resolver, sources[index], source.file, source.name))
                }
            } catch (_: Exception) { null } catch (_: OutOfMemoryError) { null }
            main.post {
                val file = (item as? Item.File)?.source
                if (released) { file?.close(); return@post }
                if (file != null) files.add(file)
                if (item == null) tally = tally.copy(unreadable = tally.unreadable + 1)
                done(item)
            }
        }
    }
    private fun send(index: Int, item: Item, done: (ShareQueue.Outcome) -> Unit): Boolean {
        val group = ShareGroup(id, total, index)
        return when (item) {
            is Item.Photo -> {
                val grouped = total == 1 || ble.supportsPhotoGroups
                ble.sendPhoto(item.image, group.takeIf { total > 1 }) { status ->
                    if (status != null) tally = tally.copy(photos = tally.photos + 1, copied = status == 1, grouped = grouped)
                    done(if (status != null) ShareQueue.Outcome.DELIVERED else ShareQueue.Outcome.LOST)
                }
            }
            is Item.File -> sendFile(item.source, group, done)
        }
    }
    private fun sendFile(source: FileSource, group: ShareGroup, done: (ShareQueue.Outcome) -> Unit): Boolean {
        if (!ble.state.lanConnected) return false
        fun skip(reason: ShareTally) { tally = reason; close(source); main.post { if (!released) done(ShareQueue.Outcome.SKIPPED) } }
        if (!ble.supportsFiles) { skip(tally.copy(outdatedMac = tally.outdatedMac + 1)); return true }
        val size = source.size
        if (size != null && size > ShareFile.MAX_SIZE) { skip(tally.copy(tooLarge = tally.tooLarge + 1)); return true }
        val reader = source.reader()
        val started = FileUpload(ShareFile(group, source.name, size),
            read = { next -> reader.next { part -> main.post { next(part) } } },
            send = ble::sendFilePart,
            progress = { bytes -> fileProgress(bytes, size) },
            finished = { end ->
                upload = null; reader.close()
                when (end.reason) {
                    FileUpload.Reason.SENT -> {
                        tally = tally.copy(files = tally.files + 1, copied = end.copied)
                        ble.recordFile(source.name, end.bytes); close(source)
                    }
                    FileUpload.Reason.UNREADABLE -> { tally = tally.copy(unreadable = tally.unreadable + 1); close(source) }
                    FileUpload.Reason.TOO_LARGE -> { tally = tally.copy(tooLarge = tally.tooLarge + 1); close(source) }
                    FileUpload.Reason.NOT_SAVED -> { tally = tally.copy(notSaved = tally.notSaved + 1); close(source) }
                    FileUpload.Reason.LOST, FileUpload.Reason.CANCELLED -> Unit
                }
                val outcome = when (end.reason) {
                    FileUpload.Reason.SENT -> ShareQueue.Outcome.DELIVERED
                    FileUpload.Reason.LOST, FileUpload.Reason.CANCELLED -> ShareQueue.Outcome.LOST
                    else -> ShareQueue.Outcome.SKIPPED
                }
                main.post { if (!released) done(outcome) } // Never while the queue is still handing the item over.
            })
        upload = started; started.start()
        return true
    }
    private fun close(source: FileSource) { source.close(); files.remove(source) }
    private fun fileProgress(bytes: Long, size: Long?) {
        val part = if (size != null && size > 0) (bytes.toFloat() / size).coerceIn(0f, 1f) else 0f
        val value = (sent + skipped + part) / total
        // A large file reports every part. The screen does not need more than a hundred steps.
        val percent = (value * 100).toInt() != (progress * 100).toInt()
        if (!percent && size != null) { ble.keepAwake(); return }
        progress = value
        val amount = if (size != null) "${sizeText(size.toInt())} 중 ${sizeText(bytes.toInt())}" else sizeText(bytes.toInt())
        ble.shareProgress(value, if (total == 1) "파일을 보내고 있어요 · $amount" else "${total}개 중 ${sent}개를 보냈어요 · 지금 파일 $amount")
    }
    private fun changed() {
        phase = queue.phase; sent = queue.sent; skipped = queue.skipped
        if (!holding) return
        if (phase == ShareQueue.Phase.SENDING || queue.busy) {
            progress = (sent + skipped).toFloat() / total
            ble.shareProgress(progress, if (total == 1) "${if (photosOnly) "사진을" else "파일을"} 보내고 있어요."
                else "$label 중 ${sent}${if (photosOnly) "장을" else "개를"} 보냈어요.")
            return
        }
        holding = false
        ble.endShare(if (phase == ShareQueue.Phase.FINISHED) tally.copy(photosOnly = photosOnly).result()
            else SharePolicy.sharePause(sent, remaining, photosOnly))
        if (!owned) release()
    }
    /** The share screen is gone. Items on their way continue; otherwise nobody can start them any more. */
    fun detach() { owned = false; if (!holding) release() }
    private fun release() {
        if (released) return
        released = true; previews = emptyList(); cancel.cancel()
        for (file in files) file.close()
        files.clear()
        worker.execute { for (source in opened) runCatching { source?.file?.close() } }
        worker.shutdown()
    }
    companion object { const val PREVIEWS = 4 }
}

/** Keeps the selection while the share screen is rotated. */
class ShareBatchHolder : ViewModel() {
    var batch: ShareBatch? = null
        private set
    fun replace(value: ShareBatch?) { batch?.detach(); batch = value }
    override fun onCleared() { replace(null) }
}
