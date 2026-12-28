package com.lala.clipboardbridge.sharing

import android.app.KeyguardManager
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.*
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.lala.clipboardbridge.ClipboardBridgeApplication
import com.lala.clipboardbridge.MainActivity
import com.lala.clipboardbridge.ble.BleReceiverService
import com.lala.clipboardbridge.protocol.ClipboardImage
import com.lala.clipboardbridge.protocol.ShareGroup
import com.lala.clipboardbridge.protocol.SecureProtocol
import com.lala.clipboardbridge.protocol.sizeText
import com.lala.clipboardbridge.ui.theme.ClipboardBridgeTheme
import java.util.concurrent.Executors
import java.util.concurrent.Future

/** Public entry accepts selected shares only; the private subclass reads once after actual focus. */
open class ShareActivity : ComponentActivity() {
    protected open val clipboardMode = false
    private val ble by lazy { (application as ClipboardBridgeApplication).ble }
    private val sharing by lazy { (application as ClipboardBridgeApplication).sharing }
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r,"ClipboardBridge-Share").apply { isDaemon = true } }
    private val main = Handler(Looper.getMainLooper())
    private var deadline: Runnable? = null
    private var task: Future<*>? = null
    private var cancellation = CancellationSignal()
    private var epoch = 0
    private var visible = false
    private var focused = false
    private var hadFocus = false
    private var clipboardRead = false
    private var automatic = SendOncePolicy(false, 0)
    private var automaticPending by mutableStateOf(false)
    private var automaticStatus by mutableStateOf("")
    private var text by mutableStateOf<String?>(null)
    private var image by mutableStateOf<ClipboardImage?>(null)
    private var preview by mutableStateOf<androidx.compose.ui.graphics.ImageBitmap?>(null)
    private val holder by viewModels<ShareBatchHolder>()
    private var batch by mutableStateOf<ShareBatch?>(null)
    private var loading by mutableStateOf(true)
    private var message by mutableStateOf("보낼 내용을 준비하고 있어요.")
    private var submitted by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ble.loadPairing()
        if (clipboardMode) {
            newSelection(automaticRequested = savedInstanceState == null)
            message = "지금 복사해 둔 내용을 불러오고 있어요."
            if (savedInstanceState != null) {
                clipboardRead = true; loading = false
                submitted = savedInstanceState.getBoolean("submitted", false)
                message = "복사한 내용을 새로 불러오려면 ‘클립보드 다시 읽기’를 눌러 주세요."
            }
        } else {
            val kept = holder.batch.takeIf { savedInstanceState != null } // Rotated: keep the files and the progress.
            if (kept == null) prepare(intent, allowAutomatic = savedInstanceState == null)
            else { newSelection(false, keepBatch = true); batch = kept; loading = false; message = "" }
        }
        if (savedInstanceState != null) submitted = savedInstanceState.getBoolean("submitted", false) &&
            (batch == null || batch?.phase != ShareQueue.Phase.WAITING) // A batch that was lost with the process can be sent again.
        setContent {
            ClipboardBridgeTheme {
                val state = ble.state
                LaunchedEffect(state.lanConnected, state.authenticated, state.waiting, loading, epoch) { maybeSendAutomatically() }
                Scaffold { padding ->
                    Column(Modifier.padding(padding).padding(24.dp).fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        Text("Mac으로 보내기", style = MaterialTheme.typography.headlineMedium)
                        Text(if (clipboardMode) "지금 복사해 둔 내용을 Mac으로 보내요." else "선택한 내용만 암호화해서 보내요.")
                        Text(if (state.lanConnected) "고속 연결됨" else state.status)
                        Text(state.lanStatus, style = MaterialTheme.typography.bodySmall)
                        if (!clipboardMode) {
                            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                Switch(checked = sharing.immediate, onCheckedChange = sharing::updateImmediate)
                                Text("공유하면 바로 보내기")
                            }
                            Text("다음에 공유할 때부터 적용돼요.", style = MaterialTheme.typography.bodySmall)
                        }
                        if (loading) CircularProgressIndicator()
                        Text(batch?.label ?: message)
                        if (automaticStatus.isNotEmpty()) Text(automaticStatus, style = MaterialTheme.typography.bodySmall)
                        if (automaticPending) OutlinedButton(onClick = { cancelAutomatic("자동 보내기를 취소했어요. 직접 보낼 수는 있어요.") }) { Text("자동 보내기 취소") }
                        text?.let { Text(it.take(300), maxLines = 6) }
                        preview?.let { Image(it, "보낼 이미지", Modifier.sizeIn(maxWidth = 260.dp, maxHeight = 240.dp)) }
                        batch?.let { batch ->
                            batch.names.forEach { Text(it, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.MiddleEllipsis) }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                batch.previews.forEach { Image(it, null, Modifier.size(64.dp), contentScale = ContentScale.Crop) }
                            }
                            when (batch.phase) {
                                ShareQueue.Phase.SENDING -> {
                                    LinearProgressIndicator(progress = { batch.progress }, modifier = Modifier.fillMaxWidth())
                                    Text("이 화면을 닫아도 계속 보내요.", style = MaterialTheme.typography.bodySmall)
                                    OutlinedButton(onClick = batch::pause) { Text("그만 보내기") }
                                }
                                ShareQueue.Phase.PAUSED -> Button(onClick = batch::start, enabled = state.lanConnected && !state.waiting) { Text(if (batch.label.startsWith("사진 ")) "남은 ${batch.remaining}장 보내기" else "남은 ${batch.remaining}개 보내기") }
                                else -> Unit
                            }
                        }
                        val canSend = (image != null || batch != null) && state.lanConnected || text != null && (state.lanConnected || state.authenticated)
                        if (batch == null || !submitted) Button(onClick = { send() }, enabled = canSend && !state.waiting && !submitted && !loading) { Text("Mac으로 보내기") }
                        if (state.waiting && submitted && batch == null) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        if (submitted) {
                            Text(state.delivery)
                            if (!state.waiting && batch == null) OutlinedButton(onClick = { submitted = false }) { Text("한 번 더 보내기") }
                        }
                        if (clipboardMode) OutlinedButton(onClick = {
                            if (!visible || !focused || !unlocked() || state.waiting) return@OutlinedButton
                            newSelection(true); readClipboard()
                        }, enabled = !state.waiting) { Text("클립보드 다시 읽기") }
                        if (!canSend && !loading) {
                            Text("Mac과 같은 Wi-Fi에 연결하고 Mac에서 ClipboardBridge를 켜 주세요.")
                            OutlinedButton(onClick = { connect() }) { Text("다시 연결") }
                        }
                        TextButton(onClick = { startActivity(Intent(this@ShareActivity, MainActivity::class.java)) }) { Text("ClipboardBridge 열기") }
                        TextButton(onClick = { finish() }) { Text("닫기") }
                    }
                }
            }
        }
    }
    override fun onStart() { super.onStart(); visible = true; connect() }
    override fun onStop() {
        visible = false
        if (automaticPending) cancelAutomatic("화면을 벗어나서 자동 보내기를 취소했어요. 직접 보낼 수는 있어요.")
        super.onStop()
    }
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus); focused = hasFocus
        if (hasFocus) {
            hadFocus = true
            if (clipboardMode && !clipboardRead && visible && unlocked()) readClipboard()
            maybeSendAutomatically()
        } else if (hadFocus && automaticPending) cancelAutomatic("화면이 바뀌어 자동 보내기를 취소했어요.")
    }
    override fun onSaveInstanceState(outState: Bundle) { outState.putBoolean("submitted", submitted); super.onSaveInstanceState(outState) }
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent); setIntent(intent)
        if (clipboardMode) {
            newSelection(true)
            if (visible && focused && unlocked()) readClipboard()
        } else prepare(intent, allowAutomatic = true)
    }
    override fun onDestroy() {
        deadline?.let(main::removeCallbacks); cancellation.cancel(); task?.cancel(true); worker.shutdownNow(); super.onDestroy()
    }
    private fun unlocked() = getSystemService(KeyguardManager::class.java)?.isDeviceLocked == false
    private fun cancelAutomatic(reason: String) { automatic.cancel(); automaticPending = false; automaticStatus = reason }
    private fun newSelection(automaticRequested: Boolean, keepBatch: Boolean = false) {
        if (!keepBatch) { holder.replace(null); batch = null }
        cancellation.cancel(); task?.cancel(true); cancellation = CancellationSignal(); epoch++; hadFocus = focused
        deadline?.let(main::removeCallbacks)
        text = null; image = null; preview = null; submitted = false; loading = true; clipboardRead = false
        automatic = SendOncePolicy(automaticRequested, SystemClock.elapsedRealtime())
        automaticPending = automatic.pending
        automaticStatus = if (automaticPending) "연결되면 바로 보낼게요. 15초까지 기다려요." else ""
        val attempt = epoch
        val timeout = Runnable { if (attempt == epoch) maybeSendAutomatically() }
        deadline = timeout; main.postDelayed(timeout, 15000)
    }
    private fun maybeSendAutomatically() {
        if (automatic.take(visible, focused, unlocked(), !loading && (image != null || batch != null || text != null),
                (image != null || batch != null) && ble.state.lanConnected || text != null && (ble.state.lanConnected || ble.state.authenticated),
                ble.state.waiting, SystemClock.elapsedRealtime())) {
            automaticPending = false; automaticStatus = "자동으로 보냈어요. 결과는 아래에서 볼 수 있어요."
            send()
        } else {
            automaticPending = automatic.pending
            if (automatic.expired) automaticStatus = "15초 안에 연결되지 않았어요. 연결되면 직접 보내 주세요."
        }
    }
    private fun send() {
        if (!visible || !focused || !unlocked() || submitted || loading || ble.state.waiting) return
        if ((image != null || batch != null) && !ble.state.lanConnected || text != null && !ble.state.lanConnected && !ble.state.authenticated) return
        if (image == null && batch == null && text == null) return
        automatic.cancel(); automaticPending = false; submitted = true
        batch?.start() ?: image?.let(ble::sendPhoneImage) ?: text?.let(ble::sendText)
    }
    private fun connect() {
        try {
            if (!visible || ble.state.receiverRunning || !ble.state.hasPairing || !ble.hasPermissions() || !ble.isBluetoothEnabled() || !ble.hasLanPermission()) return
            BleReceiverService.start(this)
        } catch (_: RuntimeException) { message = "연결하지 못했어요. ClipboardBridge를 열어 권한을 확인해 주세요." }
    }
    private fun readClipboard() {
        if (clipboardRead || !visible || !focused || !unlocked()) return
        clipboardRead = true
        try {
            val clip = getSystemService(ClipboardManager::class.java).primaryClip ?: error("Empty")
            require(clip.itemCount == 1)
            val item = clip.getItemAt(0)
            if (clip.description.hasMimeType("image/*") && item.uri != null) prepareImage(item.uri)
            else {
                val selected = item.text?.toString() ?: error("Unsupported")
                SecureProtocol.textBytes(selected)
                text = selected; loading = false; message = "텍스트 · ${sizeText(selected.toByteArray(Charsets.UTF_8).size)}"
                maybeSendAutomatically()
            }
        } catch (_: Exception) { loading = false; message = "보낼 수 있는 텍스트나 이미지가 없어요. 먼저 내용을 복사해 주세요."; cancelAutomatic("") }
    }
    private fun prepare(intent: Intent, allowAutomatic: Boolean) {
        newSelection(allowAutomatic && sharing.immediate)
        try {
            val mime = intent.type ?: ""
            // A text file or a contact comes as a stream, sometimes with a caption that is not what the user shared.
            val caption = mime != "text/plain" && intent.hasExtra(Intent.EXTRA_STREAM)
            val selected = if (intent.action == Intent.ACTION_SEND && !caption) intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString() else null
            if (selected != null) {
                SecureProtocol.textBytes(selected)
                text = selected; message = "텍스트 · ${sizeText(selected.toByteArray(Charsets.UTF_8).size)}"; loading = false
                main.post { maybeSendAutomatically() }
                return
            }
            val sources = sources(intent)
            require(sources.isNotEmpty() && sources.all { SharePolicy.validUri(it.scheme, it.authority, it.toString().length) })
            if (sources.size == 1 && mime.startsWith("image/")) { prepareImage(sources[0]); return }
            if (sources.size > ShareGroup.MAX_ITEMS) {
                loading = false; cancelAutomatic("")
                message = "한 번에 ${ShareGroup.MAX_ITEMS}개까지 보낼 수 있어요. 지금은 ${sources.size}개를 골랐어요."
                return
            }
            batch = ShareBatch(contentResolver, ble, sources, mime).also(holder::replace)
            loading = false
            main.post { maybeSendAutomatically() }
        } catch (_: Exception) { loading = false; message = "보낼 수 있는 내용이 없어요. 파일이나 텍스트를 골라 다시 공유해 주세요."; cancelAutomatic("") }
    }
    private fun sources(intent: Intent): List<Uri> {
        val extra = if (intent.action == Intent.ACTION_SEND_MULTIPLE) {
            if (Build.VERSION.SDK_INT >= 33) intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
            else @Suppress("DEPRECATION") intent.getParcelableArrayListExtra<android.os.Parcelable>(Intent.EXTRA_STREAM)?.map { it as Uri }
        } else {
            require(intent.action == Intent.ACTION_SEND && (intent.clipData?.itemCount ?: 0) <= 1)
            val single = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                else @Suppress("DEPRECATION") (intent.getParcelableExtra<android.os.Parcelable>(Intent.EXTRA_STREAM) as? Uri)
            single?.let(::listOf)
        }
        val clip = intent.clipData
        return (extra ?: clip?.let { (0 until it.itemCount).mapNotNull { i -> it.getItemAt(i).uri } }).orEmpty().distinct()
    }
    private fun prepareImage(source: Uri) {
        require(SharePolicy.validUri(source.scheme, source.authority, source.toString().length))
        val attempt = epoch; val cancel = cancellation
        message = "이미지를 보내기 좋은 크기로 줄이고 있어요."
        task = worker.submit {
            try {
                val prepared = ShareReader.image(contentResolver, source, cancel)
                val options = BitmapFactory.Options().apply { inSampleSize = maxOf(1, maxOf(prepared.width, prepared.height) / 260) }
                val thumbnail = BitmapFactory.decodeByteArray(prepared.bytes, 0, prepared.bytes.size, options)?.asImageBitmap()
                runOnUiThread {
                    if (attempt == epoch && !isDestroyed && !cancel.isCanceled) {
                        image = prepared; preview = thumbnail; loading = false
                        message = "이미지 ${prepared.width}×${prepared.height} · ${sizeText(prepared.bytes.size)}"
                        maybeSendAutomatically()
                    }
                }
            } catch (_: Exception) {
                runOnUiThread { if (attempt == epoch && !isDestroyed) {
                    loading = false; message = "이미지를 읽지 못했어요. 32MB 이하의 이미지 한 장을 골라 주세요."; cancelAutomatic("")
                } }
            }
        }
    }
}
