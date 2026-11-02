package com.lala.clipboardbridge.sharing

import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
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

/** Only the selected share is read. No background clipboard or gallery access. */
class ShareActivity : ComponentActivity() {
    private val ble by lazy { (application as ClipboardBridgeApplication).ble }
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r,"ClipboardBridge-Share").apply { isDaemon = true } }
    private var task: Future<*>? = null
    private var cancellation = CancellationSignal()
    private var epoch = 0
    private var visible = false
    private var text by mutableStateOf<String?>(null)
    private var image by mutableStateOf<ClipboardImage?>(null)
    private var preview by mutableStateOf<androidx.compose.ui.graphics.ImageBitmap?>(null)
    private var loading by mutableStateOf(true)
    private var message by mutableStateOf("공유한 항목을 준비하고 있습니다.")
    private var submitted by mutableStateOf(false)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ble.loadPairing()
        prepare(intent)
        setContent {
            ClipboardBridgeTheme {
                val state = ble.state
                Scaffold { padding ->
                    Column(Modifier.padding(padding).padding(24.dp).fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        Text("Mac으로 보내기", style = MaterialTheme.typography.headlineMedium)
                        Text("ClipboardBridge · 선택한 항목만 암호화해 전송합니다.")
                        Text(if (state.lanConnected) "고속 연결됨" else state.status)
                        Text(state.lanStatus, style = MaterialTheme.typography.bodySmall)
                        if (loading) CircularProgressIndicator()
                        Text(message)
                        text?.let { Text(it.take(300), maxLines = 6) }
                        preview?.let { Image(it, "선택한 공유 이미지", Modifier.sizeIn(maxWidth = 260.dp, maxHeight = 240.dp)) }
                        val canSend = image != null && state.lanConnected || text != null && (state.lanConnected || state.authenticated)
                        Button(onClick = {
                            if (!visible || submitted || loading) return@Button
                            submitted = true
                            image?.let(ble::sendPhoneImage) ?: text?.let(ble::sendText)
                        }, enabled = canSend && !state.waiting && !submitted && !loading) { Text("Mac으로 보내기") }
                        if (state.waiting && submitted) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        if (submitted) {
                            Text(state.delivery)
                            if (!state.waiting) OutlinedButton(onClick = { submitted = false }) { Text("한 번 더 보내기") }
                        }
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
    override fun onStop() { visible = false; super.onStop() }
    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); setIntent(intent); prepare(intent) }
    override fun onDestroy() { cancellation.cancel(); task?.cancel(true); worker.shutdownNow(); super.onDestroy() }
    private fun connect() {
        try {
            if (!visible || ble.state.receiverRunning || !ble.state.hasPairing || !ble.hasPermissions() || !ble.isBluetoothEnabled() || !ble.hasLanPermission()) return
            BleReceiverService.start(this)
        } catch (_: RuntimeException) { message = "연결 설정에서 권한을 확인하고 수신을 시작해 주세요." }
    }
    private fun prepare(intent: Intent) {
        cancellation.cancel(); task?.cancel(true); cancellation = CancellationSignal()
        val cancel = cancellation; val attempt = ++epoch
        text = null; image = null; preview = null; submitted = false; loading = true
        try {
            require(intent.action == Intent.ACTION_SEND && (intent.clipData?.itemCount ?: 0) <= 1)
            val mime = intent.type ?: ""
            if (mime == "text/plain") {
                val selected = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString() ?: error("No text")
                SecureProtocol.textBytes(selected)
                text = selected; message = "텍스트 · ${selected.toByteArray(Charsets.UTF_8).size}바이트"; loading = false
            } else {
                require(mime.startsWith("image/"))
                val uri = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                    else @Suppress("DEPRECATION") (intent.getParcelableExtra<android.os.Parcelable>(Intent.EXTRA_STREAM) as? Uri)
                val source = uri ?: intent.clipData?.getItemAt(0)?.uri ?: error("No image")
                require(SharePolicy.validUri(source.scheme, source.authority, source.toString().length))
                message = "이미지를 전송 가능한 크기로 준비하고 있습니다."
                task = worker.submit {
                    try {
                        val prepared = ShareReader.image(contentResolver, source, cancel)
                        val options = BitmapFactory.Options().apply { inSampleSize = maxOf(1, maxOf(prepared.width, prepared.height) / 260) }
                        val thumbnail = BitmapFactory.decodeByteArray(prepared.png, 0, prepared.png.size, options)?.asImageBitmap()
                        runOnUiThread {
                            if (attempt == epoch && !isDestroyed && !cancel.isCanceled) {
                                image = prepared; preview = thumbnail; loading = false
                                message = "이미지 ${prepared.width}×${prepared.height} · ${prepared.png.size}바이트"
                            }
                        }
                    } catch (_: Exception) {
                        runOnUiThread { if (attempt == epoch && !isDestroyed) { loading = false; message = "이미지를 읽지 못했습니다. 한 장, 32 MiB 이하의 지원 이미지를 공유해 주세요." } }
                    }
                }
            }
        } catch (_: Exception) { loading = false; message = "일반 텍스트나 이미지 한 장만 공유할 수 있습니다." }
    }
}
