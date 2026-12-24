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
import com.lala.clipboardbridge.protocol.PhotoGroup
import com.lala.clipboardbridge.protocol.SecureProtocol
import java.util.concurrent.Executors

/**
 * Several photos the user shared together. All files are opened at once: the permission to read them ends with the share
 * screen, an open file does not, so sending goes on after the screen is closed. Main thread only, except reading.
 */
class PhotoBatch(private val resolver: ContentResolver, private val ble: BlePeripheralManager, private val sources: List<Uri>) {
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "ClipboardBridge-Photos").apply { isDaemon = true } }
    private val cancel = CancellationSignal()
    private val files = arrayOfNulls<AssetFileDescriptor>(sources.size) // Worker only.
    private val id = SecureProtocol.randomBytes(PhotoGroup.ID_SIZE)
    private val queue = PhotoQueue<ClipboardImage>(sources.size, ::prepare, ::send, ::changed)
    private var holding = false
    private var owned = true
    private var released = false
    private var grouped = true
    private var copied = false
    val total get() = sources.size
    var phase by mutableStateOf(PhotoQueue.Phase.WAITING)
        private set
    var sent by mutableStateOf(0)
        private set
    var skipped by mutableStateOf(0)
        private set
    val remaining get() = total - sent - skipped
    var previews by mutableStateOf<List<ImageBitmap>>(emptyList())
        private set

    init {
        worker.execute {
            for ((index, uri) in sources.withIndex()) {
                if (cancel.isCanceled) break
                files[index] = try { resolver.openAssetFileDescriptor(uri, "r", cancel) } catch (_: Exception) { null }
            }
        }
        Thread({
            for (uri in sources.take(PREVIEWS)) {
                val picture = try { resolver.loadThumbnail(uri, Size(160, 160), cancel).asImageBitmap() } catch (_: Exception) { continue }
                main.post { if (!released) previews = previews + picture }
            }
        }, "ClipboardBridge-Previews").apply { isDaemon = true }.start()
    }

    fun start() {
        if (released || holding || phase == PhotoQueue.Phase.FINISHED || !ble.beginPhotos()) return
        holding = true
        begin()
    }
    private fun begin() {
        if (released) return
        // Just after connecting, the Mac may not have said yet whether it keeps photos together.
        if (ble.state.lanConnected && !ble.photoGroupsSettled) { main.postDelayed(::begin, 100); return }
        queue.start()
    }
    fun pause() { if (holding) queue.pause() }

    private fun prepare(index: Int, done: (ClipboardImage?) -> Unit) {
        worker.execute {
            val file = files[index]; files[index] = null
            val image = try { file?.let { ShareReader.image(it, cancel) } } catch (_: Exception) { null } catch (_: OutOfMemoryError) { null }
            main.post { if (!released) done(image) }
        }
    }
    private fun send(index: Int, image: ClipboardImage, done: (Boolean) -> Unit): Boolean {
        grouped = ble.supportsPhotoGroups
        return ble.sendPhoto(image, PhotoGroup(id, sources.size, index)) { status ->
            if (status != null) copied = status == 1
            done(status != null)
        }
    }
    private fun changed() {
        phase = queue.phase; sent = queue.sent; skipped = queue.skipped
        if (!holding) return
        if (phase == PhotoQueue.Phase.SENDING || queue.busy) { ble.photoProgress(sent, total); return }
        holding = false
        ble.endPhotos(if (phase == PhotoQueue.Phase.FINISHED) SharePolicy.photoResult(sent, skipped, copied, grouped)
            else SharePolicy.photoPause(sent, remaining))
        if (!owned) release()
    }
    /** The share screen is gone. Photos on their way continue; otherwise nobody can start them any more. */
    fun detach() { owned = false; if (!holding) release() }
    private fun release() {
        if (released) return
        released = true; previews = emptyList(); cancel.cancel()
        worker.execute { for (file in files) runCatching { file?.close() } }
        worker.shutdown()
    }
    companion object { const val PREVIEWS = 4 }
}

/** Keeps the selection while the share screen is rotated. */
class PhotoBatchHolder : ViewModel() {
    var batch: PhotoBatch? = null
        private set
    fun replace(value: PhotoBatch?) { batch?.detach(); batch = value }
    override fun onCleared() { replace(null) }
}
