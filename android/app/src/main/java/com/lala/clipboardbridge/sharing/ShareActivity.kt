package com.lala.clipboardbridge.sharing

import android.app.KeyguardManager
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.*
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.dp
import com.lala.clipboardbridge.ClipboardBridgeApplication
import com.lala.clipboardbridge.MainActivity
import com.lala.clipboardbridge.ble.BleReceiverService
import com.lala.clipboardbridge.protocol.ClipboardImage
import com.lala.clipboardbridge.protocol.SecureProtocol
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
    private var loading by mutableStateOf(true)
    private var message by mutableStateOf("공유한 항목을 준비하고 있습니다.")
    private var submitted by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ble.loadPairing()
        if (clipboardMode) {
            newSelection(automaticRequested = savedInstanceState == null)
            message = "전송 화면이 열리면 현재 클립보드를 한 번 읽습니다."
            if (savedInstanceState != null) {
                clipboardRead = true; loading = false
                submitted = savedInstanceState.getBoolean("submitted", false)
                message = "화면이 다시 열렸습니다. 새로 읽으려면 ‘클립보드 다시 읽기’를 눌러 주세요."
            }
        } else prepare(intent, allowAutomatic = savedInstanceState == null)
        if (savedInstanceState != null) submitted = savedInstanceState.getBoolean("submitted", false)
        setContent {
            ClipboardBridgeTheme {
                val state = ble.state
                LaunchedEffect(state.lanConnected, state.authenticated, state.waiting, loading, epoch) { maybeSendAutomatically() }
                Scaffold { padding ->
                    Column(Modifier.padding(padding).padding(24.dp).fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        Text("Mac으로 보내기", style = MaterialTheme.typography.headlineMedium)
                        Text(if (clipboardMode) "빠른 보내기 · 현재 클립보드 한 항목" else "ClipboardBridge · 선택한 항목만 암호화해 전송합니다.")
                        Text(if (state.lanConnected) "고속 연결됨" else state.status)
                        Text(state.lanStatus, style = MaterialTheme.typography.bodySmall)
                        if (!clipboardMode) {
                            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                Switch(checked = sharing.immediate, onCheckedChange = sharing::updateImmediate)
                                Text("공유하면 바로 보내기")
                            }
                            Text("설정 변경은 다음에 공유하는 항목부터 적용합니다.", style = MaterialTheme.typography.bodySmall)
                        }
                        if (loading) CircularProgressIndicator()
                        Text(message)
                        if (automaticStatus.isNotEmpty()) Text(automaticStatus, style = MaterialTheme.typography.bodySmall)
                        if (automaticPending) OutlinedButton(onClick = { cancelAutomatic("자동 보내기를 취소했습니다. 직접 보내기는 사용할 수 있습니다.") }) { Text("자동 보내기 취소") }
                        text?.let { Text(it.take(300), maxLines = 6) }
                        preview?.let { Image(it, "선택한 공유 이미지", Modifier.sizeIn(maxWidth = 260.dp, maxHeight = 240.dp)) }
                        val canSend = image != null && state.lanConnected || text != null && (state.lanConnected || state.authenticated)
                        Button(onClick = { send() }, enabled = canSend && !state.waiting && !submitted && !loading) { Text("Mac으로 보내기") }
                        if (state.waiting && submitted) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        if (submitted) {
                            Text(state.delivery)
                            if (!state.waiting) OutlinedButton(onClick = { submitted = false }) { Text("한 번 더 보내기") }
                        }
                        if (clipboardMode) OutlinedButton(onClick = {
                            if (!visible || !focused || !unlocked() || state.waiting) return@OutlinedButton
                            newSelection(true); readClipboard()
                        }, enabled = !state.waiting) { Text("클립보드 다시 읽기") }
                        if (!canSend && !loading) {
                            Text("같은 공유기에 연결하고 Mac 앱을 실행해 주세요. 기존 연결 코드는 그대로 사용합니다.")
                            OutlinedButton(onClick = { connect() }) { Text("연결 다시 준비") }
                        }
                        TextButton(onClick = { startActivity(Intent(this@ShareActivity, MainActivity::class.java)) }) { Text("연결 설정 열기") }
                        TextButton(onClick = { finish() }) { Text("닫기") }
                    }
                }
            }
        }
    }
    override fun onStart() { super.onStart(); visible = true; connect() }
    override fun onStop() {
        visible = false
        if (automaticPending) cancelAutomatic("화면을 벗어나 자동 보내기를 취소했습니다. 직접 보내기는 사용할 수 있습니다.")
        super.onStop()
    }
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus); focused = hasFocus
        if (hasFocus) {
            hadFocus = true
            if (clipboardMode && !clipboardRead && visible && unlocked()) readClipboard()
            maybeSendAutomatically()
        } else if (hadFocus && automaticPending) cancelAutomatic("화면 전환으로 자동 보내기를 취소했습니다.")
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
    private fun newSelection(automaticRequested: Boolean) {
        cancellation.cancel(); task?.cancel(true); cancellation = CancellationSignal(); epoch++; hadFocus = focused
        deadline?.let(main::removeCallbacks)
        text = null; image = null; preview = null; submitted = false; loading = true; clipboardRead = false
        automatic = SendOncePolicy(automaticRequested, SystemClock.elapsedRealtime())
        automaticPending = automatic.pending
        automaticStatus = if (automaticPending) "준비와 연결이 끝나면 한 번 자동으로 보냅니다. 최대 15초 기다립니다." else ""
        val attempt = epoch
        val timeout = Runnable { if (attempt == epoch) maybeSendAutomatically() }
        deadline = timeout; main.postDelayed(timeout, 15000)
    }
    private fun maybeSendAutomatically() {
        if (automatic.take(visible, focused, unlocked(), !loading && (image != null || text != null),
                image != null && ble.state.lanConnected || text != null && (ble.state.lanConnected || ble.state.authenticated),
                ble.state.waiting, SystemClock.elapsedRealtime())) {
            automaticPending = false; automaticStatus = "선택한 항목을 자동으로 보냈습니다. 아래에서 결과를 확인하세요."
            send()
        } else {
            automaticPending = automatic.pending
            if (automatic.expired) automaticStatus = "자동 보내기 대기 시간이 지났습니다. 연결 후 직접 보내 주세요."
        }
    }
    private fun send() {
        if (!visible || !focused || !unlocked() || submitted || loading || ble.state.waiting) return
        if (image != null && !ble.state.lanConnected || text != null && !ble.state.lanConnected && !ble.state.authenticated) return
        if (image == null && text == null) return
        automatic.cancel(); automaticPending = false; submitted = true
        image?.let(ble::sendPhoneImage) ?: text?.let(ble::sendText)
    }
    private fun connect() {
        try {
            if (!visible || ble.state.receiverRunning || !ble.state.hasPairing || !ble.hasPermissions() || !ble.isBluetoothEnabled() || !ble.hasLanPermission()) return
            BleReceiverService.start(this)
        } catch (_: RuntimeException) { message = "연결 설정에서 권한을 확인하고 수신을 시작해 주세요." }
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
                text = selected; loading = false; message = "텍스트 · ${selected.toByteArray(Charsets.UTF_8).size}바이트"
                maybeSendAutomatically()
            }
        } catch (_: Exception) { loading = false; message = "현재 클립보드에 지원하는 텍스트·이미지가 없거나 읽을 수 없습니다."; cancelAutomatic("") }
    }
    private fun prepare(intent: Intent, allowAutomatic: Boolean) {
        newSelection(allowAutomatic && sharing.immediate)
        try {
            require(intent.action == Intent.ACTION_SEND && (intent.clipData?.itemCount ?: 0) <= 1)
            val mime = intent.type ?: ""
            if (mime == "text/plain") {
                val selected = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString() ?: error("No text")
                SecureProtocol.textBytes(selected)
                text = selected; message = "텍스트 · ${selected.toByteArray(Charsets.UTF_8).size}바이트"; loading = false
                main.post { maybeSendAutomatically() }
            } else {
                require(mime.startsWith("image/"))
                val uri = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                    else @Suppress("DEPRECATION") (intent.getParcelableExtra<android.os.Parcelable>(Intent.EXTRA_STREAM) as? Uri)
                prepareImage(uri ?: intent.clipData?.getItemAt(0)?.uri ?: error("No image"))
            }
        } catch (_: Exception) { loading = false; message = "일반 텍스트나 이미지 한 장만 공유할 수 있습니다."; cancelAutomatic("") }
    }
    private fun prepareImage(source: Uri) {
        require(SharePolicy.validUri(source.scheme, source.authority, source.toString().length))
        val attempt = epoch; val cancel = cancellation
        message = "이미지를 전송 가능한 크기로 준비하고 있습니다."
        task = worker.submit {
            try {
                val prepared = ShareReader.image(contentResolver, source, cancel)
                val options = BitmapFactory.Options().apply { inSampleSize = maxOf(1, maxOf(prepared.width, prepared.height) / 260) }
                val thumbnail = BitmapFactory.decodeByteArray(prepared.bytes, 0, prepared.bytes.size, options)?.asImageBitmap()
                runOnUiThread {
                    if (attempt == epoch && !isDestroyed && !cancel.isCanceled) {
                        image = prepared; preview = thumbnail; loading = false
                        message = "이미지 ${prepared.width}×${prepared.height} · ${prepared.bytes.size}바이트"
                        maybeSendAutomatically()
                    }
                }
            } catch (_: Exception) {
                runOnUiThread { if (attempt == epoch && !isDestroyed) {
                    loading = false; message = "이미지를 읽지 못했습니다. 한 장, 32 MiB 이하의 지원 이미지를 공유해 주세요."; cancelAutomatic("")
                } }
            }
        }
    }
}
