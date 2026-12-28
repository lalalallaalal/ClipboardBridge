package com.lala.clipboardbridge

import android.app.StatusBarManager
import android.content.ComponentName
import android.graphics.drawable.Icon
import com.lala.clipboardbridge.sharing.ClipboardSendTileService
import com.lala.clipboardbridge.sharing.QuickSendActivity
import com.lala.clipboardbridge.sharing.ReceivedDownloads
import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.provider.DocumentsContract
import com.lala.clipboardbridge.capture.ScreenshotPreferences
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.foundation.background
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import com.lala.clipboardbridge.ui.BridgeCard
import com.lala.clipboardbridge.ui.SettingSwitch
import com.lala.clipboardbridge.ui.theme.*
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.core.content.edit
import com.lala.clipboardbridge.history.HistoryPanel
import com.lala.clipboardbridge.ble.BleReceiverService
import com.lala.clipboardbridge.protocol.PairingQr
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import kotlinx.coroutines.launch

private const val SHARE = 0
private const val HISTORY = 1
private const val SETTINGS = 2
private val TABS = listOf("공유" to R.drawable.ic_tab_share, "기록" to R.drawable.ic_tab_history, "설정" to R.drawable.ic_tab_settings)

class MainActivity : ComponentActivity() {
    private val ble by lazy { (application as ClipboardBridgeApplication).ble }
    private val sharing by lazy { (application as ClipboardBridgeApplication).sharing }
    private val receiverPreferences by lazy { (application as ClipboardBridgeApplication).receiverPreferences }
    private val screenshots by lazy { (application as ClipboardBridgeApplication).screenshots }
    private var tileStatus by mutableStateOf("")
    private var visible = false
    private var showCode by mutableStateOf(false)
    private var notice by mutableStateOf<String?>(null)
    private var paired by mutableIntStateOf(0)
    private var startAfterScan = false
    private var peerAlias by mutableStateOf("내 Mac")
    private var startAfterLanPermission = false
    private val allImagePermission = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (visible && screenshots.hasFullImageAccess()) {
            if (screenshots.selectAllImages() && !ble.state.receiverRunning) requestStart()
        } else screenshots.message("새 사진을 자동으로 보내려면 사진 권한을 ‘모두 허용’으로 바꿔 주세요. 일부만 허용하면 새 사진을 알아챌 수 없어요.")
    }
    private val captureFolder = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val uri = result.data?.data
        if (result.resultCode == RESULT_OK && uri != null && visible) {
            if (!ScreenshotPreferences.validFolder(uri)) {
                screenshots.message("캡처가 저장되는 Screenshots 폴더를 선택해 주세요. 보통 DCIM 또는 Pictures 안에 있어요.")
            } else {
                val previous = screenshots.folder
                try {
                    contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    if (screenshots.select(uri)) {
                        if (previous != null && previous != uri) runCatching {
                            contentResolver.releasePersistableUriPermission(previous, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        if (!ble.state.receiverRunning) requestStart()
                    } else if (previous != uri) {
                        contentResolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                } catch (_: RuntimeException) {
                    screenshots.message("폴더 권한을 저장하지 못했어요. 폴더를 다시 선택해 주세요.")
                }
            }
        } else screenshots.message("폴더 선택을 취소했어요. 자동 보내기는 꺼져 있어요.")
    }
    private val lanPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (visible) {
            if (ble.state.receiverRunning) ble.retryLan()
            else if (startAfterLanPermission) requestBluetoothStart()
        }
        startAfterLanPermission = false
    }
    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        // Refusing notification visibility does not refuse the already-granted BLE permission.
        if (visible) startReceiver()
    }
    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (visible) {
            if (ble.hasPermissions()) startWithBluetooth()
            else ble.showMessage("‘근처 기기’ 권한이 있어야 Mac과 연결할 수 있어요. 휴대폰의 앱 설정에서 허용해 주세요.")
        }
    }
    private val enableBluetooth = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (visible && ble.isBluetoothEnabled()) requestReceiver() else ble.showMessage("블루투스를 켠 뒤 ‘연결 시작’을 눌러 주세요.")
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        peerAlias = getPreferences(MODE_PRIVATE).getString("peerAlias", null) ?: peerAlias
        enableEdgeToEdge(statusBarStyle = androidx.activity.SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT),
            navigationBarStyle = androidx.activity.SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT))
        setContent { ClipboardBridgeTheme { BridgeApp() } }
    }

    /** Each page reads the connection state itself, so transfer progress never redraws the frame or the other pages. */
    @Composable
    private fun BridgeApp() {
        val pager = rememberPagerState { TABS.size }
        val scope = rememberCoroutineScope()
        val snackbar = remember { SnackbarHostState() }
        fun open(page: Int) { scope.launch { pager.animateScrollToPage(page, animationSpec = tween(320, easing = FastOutSlowInEasing)) } }
        // Highlights the destination as soon as a tab is tapped or a swipe passes half way.
        val tab = pager.targetPage
        LaunchedEffect(Unit) { ble.loadPairing() }
        LaunchedEffect(tab) { showCode = false; if (tab == HISTORY) ble.history.refresh() }
        LaunchedEffect(paired) { if (paired > 0) pager.animateScrollToPage(SHARE) }
        LaunchedEffect(notice) { notice?.let { snackbar.showSnackbar(it, duration = SnackbarDuration.Long); notice = null } }
        DisposableEffect(showCode) {
            if (showCode) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            else window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            onDispose { window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
        }
        BackHandler(enabled = tab != SHARE) { open(SHARE) }
        Scaffold(containerColor = BridgeCanvas, snackbarHost = { SnackbarHost(snackbar) }, bottomBar = {
            NavigationBar(containerColor = Color.White, tonalElevation = 0.dp) {
                TABS.forEachIndexed { index, (label, icon) ->
                    NavigationBarItem(selected = tab == index, onClick = { open(index) },
                        icon = { Icon(painterResource(icon), contentDescription = null) }, label = { Text(label) })
                }
            }
        }) { padding ->
            Column(Modifier.padding(padding).fillMaxSize()) {
                // Minimum height: Korean and Latin titles differ by a few pixels, which would nudge the pages on every switch.
                Row(Modifier.padding(horizontal = 24.dp, vertical = 18.dp).fillMaxWidth().heightIn(min = 60.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Surface(color = BridgeMintWash, shape = RoundedCornerShape(15.dp)) {
                        Text("CB", Modifier.padding(12.dp), color = BridgeMint, style = MaterialTheme.typography.titleMedium)
                    }
                    Column {
                        AnimatedContent(tab, label = "제목",
                            transitionSpec = { fadeIn(tween(220, delayMillis = 60)) togetherWith fadeOut(tween(90)) }) { page ->
                            Text(when (page) { HISTORY -> "공유 기록"; SETTINGS -> "설정"; else -> "ClipboardBridge" },
                                style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                        }
                        Text("Mac과 Galaxy를 잇는 클립보드", style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                // Every page stays composed: switching needs no rebuild and keeps each page's own scroll position.
                HorizontalPager(pager, Modifier.weight(1f), beyondViewportPageCount = TABS.lastIndex) { page ->
                    when (page) {
                        SHARE -> Page { SharePage() }
                        HISTORY -> {
                            val state = ble.state
                            HistoryPanel(ble.history, (state.authenticated || state.lanConnected) && !state.waiting,
                                state.lanConnected && !state.waiting, state.delivery, ble::copyHistory, ble::resendHistory)
                        }
                        else -> Page { SettingsPage() }
                    }
                }
            }
        }
    }

    @Composable
    private fun Page(content: @Composable ColumnScope.() -> Unit) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally) {
            Column(Modifier.widthIn(max = 680.dp), verticalArrangement = Arrangement.spacedBy(18.dp), content = content)
        }
    }

    @Composable
    private fun SharePage() {
        val state = ble.state
        val alias = peerAlias
        val connected = state.lanConnected || state.authenticated
        Column(Modifier.fillMaxWidth()
            .background(Brush.linearGradient(listOf(BridgeMintWash, BridgeLavender)), RoundedCornerShape(24.dp))
            .animateContentSize().padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(if (state.lanConnected) "● 고속 연결됨" else if (state.authenticated) "● 블루투스로 연결됨" else "○ 연결 대기",
                style = MaterialTheme.typography.labelLarge, color = BridgeMint)
            Crossfade(if (connected) "복사하고,\n바로 붙여넣으세요." else if (state.hasPairing) "기기를 가까이\n두세요." else "QR 한 번이면\n연결돼요.",
                label = "안내") { Text(it, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold) }
            Text(if (state.lanConnected) alias + "에 안전하게 연결됐어요." else if (connected) "지금은 텍스트만 보낼 수 있어요. Mac과 같은 Wi-Fi에 연결하면 사진도 빠르게 보낼 수 있어요." else state.status, style = MaterialTheme.typography.bodyMedium)
            if (!state.hasPairing) {
                Button(onClick = ::scanPairing) { Text("QR로 연결하기") }
                Text("Mac에서 ClipboardBridge를 열고 ‘QR 코드 보기’를 눌러 주세요.", style = MaterialTheme.typography.bodySmall)
            } else if (!state.receiverRunning) {
                Button(onClick = { showCode = false; requestStart() }) { Text("연결 시작") }
            } else Text("앱을 닫아도 연결은 유지돼요.", style = MaterialTheme.typography.bodySmall)
            if (screenshots.enabled) Text(if (screenshots.allImages) "새 이미지 자동 보내기 켜짐" else "새 캡처 자동 보내기 켜짐", style = MaterialTheme.typography.bodySmall)
        }
        BridgeCard {
            Text("클립보드 공유", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Text("지금 복사해 둔 텍스트나 이미지를 Mac으로 보내요.",
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Button(onClick = { startActivity(Intent(this@MainActivity, QuickSendActivity::class.java)) },
                enabled = state.hasPairing && !state.waiting, modifier = Modifier.fillMaxWidth()) {
                Text("Mac으로 보내기")
            }
            OutlinedButton(onClick = ble::copyReceived,
                enabled = connected && state.receivedBytes > 0, modifier = Modifier.fillMaxWidth()) {
                Text("받은 내용 복사")
            }
            if (state.waiting) LinearProgressIndicator(progress = { state.progress }, modifier = Modifier.fillMaxWidth())
            state.incomingImageProgress?.let { value ->
                Text("이미지 받는 중", style = MaterialTheme.typography.bodySmall)
                LinearProgressIndicator(progress = { value }, modifier = Modifier.fillMaxWidth())
            }
            state.incomingFile?.let { message ->
                Text(message, style = MaterialTheme.typography.bodySmall)
                LinearProgressIndicator(progress = { state.incomingFileProgress }, modifier = Modifier.fillMaxWidth())
            }
            if (state.incomingFile == null && state.fileStatus.isNotEmpty()) {
                Text(state.fileStatus, style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = { ReceivedDownloads.open(this@MainActivity, null) }) { Text("다운로드 열기") }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("보냄 " + state.delivered, style = MaterialTheme.typography.labelLarge)
                Text("받음 " + state.received, style = MaterialTheme.typography.labelLarge)
            }
            if (state.delivery != "—") Text(state.delivery, style = MaterialTheme.typography.bodySmall)
            Text(if (state.receivedBytes > 0) state.copyStatus else if (state.automaticCopy)
                "Mac에서 받은 내용은 자동으로 복사돼요. 바로 붙여넣으세요." else "Mac에서 받은 뒤 ‘받은 내용 복사’를 누르면 붙여넣을 수 있어요.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Text("갤러리에서 공유 → ‘Mac으로 보내기’를 눌러도 돼요.",
            Modifier.padding(horizontal = 6.dp), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }

    @Composable
    private fun SettingsPage() {
        val state = ble.state
        var diagnostics by rememberSaveable { mutableStateOf(false) }
        if (!state.hasPairing) PairingCard()
        BridgeCard {
            SettingSwitch(if (screenshots.allImages) "새 이미지 자동 보내기" else "새 캡처 자동 보내기",
                if (screenshots.allImages) "새로 찍은 사진, 캡처, 내려받은 이미지를 Mac으로 보내요."
                else "화면을 캡처하면 Mac으로 보내요.",
                screenshots.enabled, state.hasPairing) { enabled ->
                if (!enabled) screenshots.updateEnabled(false)
                else if (!screenshots.hasReadGrant()) {
                    if (screenshots.allImages) requestAllImageAccess() else requestCaptureFolder()
                }
                else {
                    screenshots.updateEnabled(true)
                    if (!state.receiverRunning) requestStart()
                }
            }
            if (screenshots.allImages) {
                OutlinedButton(onClick = ::requestAllImageAccess, enabled = state.hasPairing) { Text("사진 접근 권한 확인") }
                TextButton(onClick = {
                    val folder = screenshots.folder
                    if (folder != null && screenshots.hasFolderGrant()) {
                        screenshots.select(folder)
                        if (!state.receiverRunning) requestStart()
                    } else requestCaptureFolder()
                }) { Text("캡처만 보내기") }
            } else {
                OutlinedButton(onClick = ::requestCaptureFolder, enabled = state.hasPairing) {
                    Text(if (screenshots.folder == null) "캡처 폴더 선택" else "캡처 폴더 다시 선택")
                }
                TextButton(onClick = ::requestAllImageAccess, enabled = state.hasPairing) { Text("사진과 다운로드도 보내기") }
            }
            Text(screenshots.status, style = MaterialTheme.typography.bodySmall)
            Text(if (screenshots.allImages) "고속 연결 중에 새로 생긴 이미지만 보내요. 화면이 잠겨 있어도 보내고, 예전 사진이나 연결이 끊긴 동안 생긴 사진은 보내지 않아요. 한꺼번에 여러 장이 생기면 최신 사진을 먼저 보내요."
                else "캡처만 보내려면 캡처 폴더를 선택하세요. 새로 찍은 사진과 내려받은 이미지까지 보내려면 사진 권한을 모두 허용해 주세요.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        BridgeCard {
            Text("자동으로, 편하게", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            SettingSwitch("항상 연결 유지", "휴대폰을 껐다 켜도 잠금을 한 번 풀면 다시 연결돼요.",
                receiverPreferences.alwaysOn, state.hasPairing) { enabled ->
                if (receiverPreferences.setAlwaysOn(enabled)) {
                    if (enabled) { showCode = false; requestStart() }
                    else BleReceiverService.stop(this@MainActivity)
                } else ble.showMessage("설정을 저장하지 못했어요. 다시 시도해 주세요.")
            }
            SettingSwitch("받은 내용 자동 복사", "Mac에서 보낸 내용을 바로 붙여넣을 수 있어요.",
                state.automaticCopy, onChange = ble::setAutomaticCopy)
            SettingSwitch("공유하면 바로 보내기", "공유 메뉴에서 ‘Mac으로 보내기’를 고르면 확인 없이 바로 보내요.",
                sharing.immediate, onChange = sharing::updateImmediate)
        }
        BridgeCard {
            Text("연결된 기기", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            OutlinedTextField(value = peerAlias, onValueChange = {
                peerAlias = it.take(40)
                getPreferences(MODE_PRIVATE).edit { putString("peerAlias", peerAlias) }
            }, label = { Text("Mac 이름") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            Text(state.lanStatus, style = MaterialTheme.typography.bodySmall)
            if (state.receiverRunning) OutlinedButton(onClick = { BleReceiverService.stop(this@MainActivity) }) { Text("연결 끄기") }
            else Button(onClick = { showCode = false; requestStart() }, enabled = state.hasPairing) { Text("연결 시작") }
            Text("연결을 끄면 다시 켤 때까지 자동으로 연결되지 않아요.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (state.hasPairing) PairingCard()
        BridgeCard {
            Text("휴대폰 설정", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            TextButton(onClick = ::requestTile) { Text("빠른 설정에 ‘Mac으로 보내기’ 추가") }
            if (tileStatus.isNotEmpty()) Text(tileStatus, style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = {
                BleReceiverService.createNotificationChannel(this@MainActivity)
                openSettings(Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
                    .putExtra(Settings.EXTRA_CHANNEL_ID, BleReceiverService.CHANNEL))
            }) { Text("알림 설정") }
            TextButton(onClick = { openSettings(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:$packageName".toUri())) }) { Text("배터리와 권한 설정") }
            Text("알림은 소리 없이 표시돼요. 연결이 자주 끊기면 배터리를 ‘제한 없음’으로 바꿔 주세요.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (Build.VERSION.SDK_INT >= 37 && !ble.hasLanPermission())
                OutlinedButton(onClick = { lanPermission.launch(Manifest.permission.ACCESS_LOCAL_NETWORK) }) { Text("고속 연결 권한 허용") }
        }
        BridgeCard {
            TextButton(onClick = { diagnostics = !diagnostics }) { Text(if (diagnostics) "연결 진단 접기" else "연결 진단 보기") }
            if (diagnostics) {
                Text(state.status, style = MaterialTheme.typography.bodySmall)
                Text(state.diagnostic, style = MaterialTheme.typography.bodySmall)
                Text(state.lanDiagnostic, style = MaterialTheme.typography.bodySmall)
                Text("보냄 " + state.sent + " · 전달 확인 " + state.delivered + " · 받음 " + state.received,
                    style = MaterialTheme.typography.bodySmall)
                Text("한 번에 텍스트 64KB, 사진과 파일 100개까지. 사진은 한 장에 8MB(1,600만 화소), 파일은 하나에 1GB까지", style = MaterialTheme.typography.bodySmall)
                OutlinedButton(onClick = ble::sendClipboard, enabled = (state.authenticated || state.lanConnected) && !state.waiting) { Text("텍스트만 보내기") }
            }
        }
    }

    @Composable
    private fun PairingCard() {
        val state = ble.state
        var manual by rememberSaveable { mutableStateOf(false) }
        var confirmScan by remember { mutableStateOf(false) }
        var confirmNew by remember { mutableStateOf(false) }
        var confirmForget by remember { mutableStateOf(false) }
        BridgeCard {
            Text("Mac 연결", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Text(if (state.hasPairing) "연결 정보가 이 휴대폰에 안전하게 저장돼 있어요."
                else "Mac에서 ClipboardBridge를 열고 ‘QR 코드 보기’를 누른 뒤 스캔해 주세요.", style = MaterialTheme.typography.bodyMedium)
            if (state.hasPairing) OutlinedButton(onClick = { showCode = false; confirmScan = true }) { Text("다른 Mac과 QR로 연결") }
            else Button(onClick = ::scanPairing) { Text("QR로 연결하기") }
            TextButton(onClick = { showCode = false; manual = !manual }) { Text(if (manual) "코드 직접 입력 접기" else "QR을 쓸 수 없나요?") }
            if (manual) {
                if (state.receiverRunning) {
                    Text("32자리 연결 코드를 보거나 바꾸려면 먼저 위에서 ‘연결 끄기’를 눌러 주세요.", style = MaterialTheme.typography.bodyMedium)
                } else {
                    if (state.hasPairing) {
                        OutlinedButton(onClick = { showCode = !showCode }) { Text(if (showCode) "코드 숨기기" else "코드 보기") }
                        if (showCode) {
                            Text(ble.pairingCode(), fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.titleMedium)
                            Text("Mac의 ‘QR을 쓸 수 없나요?’에 이 코드를 입력해 주세요. 다른 사람에게는 알려 주지 마세요.",
                                style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    OutlinedButton(onClick = {
                        if (state.hasPairing) confirmNew = true else { showCode = false; ble.generatePairing() }
                    }) { Text("새 연결 코드 만들기") }
                    if (state.hasPairing) TextButton(onClick = { confirmForget = true }) { Text("연결 코드 삭제") }
                }
            }
        }
        if (confirmScan) AlertDialog(onDismissRequest = { confirmScan = false },
            title = { Text("다른 Mac과 연결할까요?") }, text = { Text("QR을 스캔하면 지금 Mac 대신 새 Mac과 연결돼요. 공유 기록은 그대로 남아요.") },
            confirmButton = { TextButton(onClick = { confirmScan = false; scanPairing() }) { Text("QR 스캔") } },
            dismissButton = { TextButton(onClick = { confirmScan = false }) { Text("취소") } })
        if (confirmNew) AlertDialog(onDismissRequest = { confirmNew = false },
            title = { Text("새 연결 코드를 만들까요?") }, text = { Text("지금 쓰는 코드는 더 이상 쓸 수 없어요. Mac에도 새 코드를 입력해야 해요.") },
            confirmButton = { TextButton(onClick = { confirmNew = false; showCode = false; ble.generatePairing() }) { Text("새로 만들기") } },
            dismissButton = { TextButton(onClick = { confirmNew = false }) { Text("취소") } })
        if (confirmForget) AlertDialog(onDismissRequest = { confirmForget = false },
            title = { Text("연결 코드를 삭제할까요?") }, text = { Text("Mac과 연결이 끊겨요. 다시 연결하려면 QR을 새로 스캔해야 해요.") },
            confirmButton = { TextButton(onClick = { confirmForget = false; showCode = false; ble.forgetPairing() }) { Text("삭제") } },
            dismissButton = { TextButton(onClick = { confirmForget = false }) { Text("취소") } })
    }

    /** Google's scanner runs in its own screen: this app needs no camera permission and only receives the decoded text. */
    private fun scanPairing() {
        showCode = false
        val options = GmsBarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE).enableAutoZoom().build()
        GmsBarcodeScanning.getClient(this, options).startScan()
            .addOnSuccessListener { code ->
                val value = PairingQr.decode(code.rawValue)
                if (value == null) notice = "ClipboardBridge QR이 아니에요. Mac 앱에 표시된 QR을 스캔해 주세요."
                else if (ble.adoptPairing(value)) {
                    startAfterScan = true
                    if (visible) continueAfterScan()
                } else notice = ble.state.status
            }
            .addOnFailureListener {
                notice = "QR 스캐너를 열지 못했어요. 인터넷에 연결한 뒤 다시 시도하거나, 설정의 ‘QR을 쓸 수 없나요?’를 이용해 주세요."
            }
    }
    /** The scanner covers this screen, so its result can arrive before the permission prompts may be shown. */
    private fun continueAfterScan() {
        startAfterScan = false
        paired++
        if (!ble.state.receiverRunning) requestStart()
    }
    override fun onStart() {
        visible = true; super.onStart()
        if (startAfterScan) continueAfterScan()
        else if (!ble.state.receiverRunning) BleReceiverService.resumeIfEnabled(this)
    }
    override fun onStop() {
        visible = false; showCode = false
        ble.setUiFocused(false)
        super.onStop()
    }
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        ble.setUiFocused(visible && hasFocus)
    }
    private fun requestTile() {
        if (Build.VERSION.SDK_INT < 33) {
            tileStatus = "화면 위에서 두 번 쓸어내려 빠른 설정을 열고, 편집에서 ‘Mac으로 보내기’를 추가해 주세요."
            return
        }
        try {
            getSystemService(StatusBarManager::class.java).requestAddTileService(
                ComponentName(this, ClipboardSendTileService::class.java), "Mac으로 보내기",
                Icon.createWithResource(this, R.drawable.ic_bridge_notification), mainExecutor) { result ->
                    tileStatus = when (result) {
                        StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED -> "빠른 설정에 ‘Mac으로 보내기’를 추가했어요."
                        StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED -> "‘Mac으로 보내기’가 이미 추가돼 있어요."
                        else -> "추가하지 않았어요. 빠른 설정 편집에서 직접 추가할 수도 있어요."
                    }
                }
        } catch (_: RuntimeException) { tileStatus = "빠른 설정 편집에서 ‘Mac으로 보내기’를 직접 추가해 주세요." }
    }
    private fun openSettings(intent: Intent) {
        try { startActivity(intent) }
        catch (_: RuntimeException) { ble.showMessage("휴대폰 설정에서 ClipboardBridge의 알림·배터리 항목을 확인해 주세요.") }
    }
    private fun requestCaptureFolder() {
        showCode = false
        screenshots.updateEnabled(false)
        try {
            captureFolder.launch(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
                .putExtra(DocumentsContract.EXTRA_INITIAL_URI,
                    DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:DCIM/Screenshots")))
        } catch (_: RuntimeException) {
            screenshots.message("폴더 선택 화면을 열지 못했어요. ‘내 파일’ 앱이 꺼져 있지 않은지 확인해 주세요.")
        }
    }
    private fun requestAllImageAccess() {
        showCode = false
        if (Build.VERSION.SDK_INT < 33) {
            screenshots.message("사진과 다운로드 자동 보내기는 Android 13부터 쓸 수 있어요. 이 휴대폰에서는 캡처 폴더를 선택해 주세요.")
            return
        }
        screenshots.updateEnabled(false)
        if (screenshots.hasFullImageAccess()) {
            if (screenshots.selectAllImages() && !ble.state.receiverRunning) requestStart()
        } else allImagePermission.launch(if (Build.VERSION.SDK_INT >= 34)
            arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
            else arrayOf(Manifest.permission.READ_MEDIA_IMAGES))
    }
    private fun requestStart() {
        if (Build.VERSION.SDK_INT >= 37 && !ble.hasLanPermission() && !getPreferences(MODE_PRIVATE).getBoolean("lanAsked", false)) {
            getPreferences(MODE_PRIVATE).edit { putBoolean("lanAsked", true) }
            startAfterLanPermission = true
            lanPermission.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
        } else requestBluetoothStart()
    }
    private fun requestBluetoothStart() { if (ble.hasPermissions()) startWithBluetooth() else permissions.launch(ble.requiredPermissions()) }
    private fun startWithBluetooth() {
        try {
            if (ble.isBluetoothEnabled()) requestReceiver() else enableBluetooth.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
        } catch (_: SecurityException) { ble.showMessage("‘근처 기기’ 권한을 허용한 뒤 다시 시도해 주세요.") }
    }
    private fun requestReceiver() {
        if (!visible) return
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED &&
            !getPreferences(MODE_PRIVATE).getBoolean("notificationAsked", false)) {
            getPreferences(MODE_PRIVATE).edit { putBoolean("notificationAsked", true) }
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else startReceiver()
    }
    private fun startReceiver() {
        if (!visible) return
        try { BleReceiverService.start(this) }
        catch (_: RuntimeException) { ble.showMessage("연결을 시작하지 못했어요. ‘연결 시작’을 다시 눌러 주세요.") }
    }
}
