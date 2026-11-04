package com.lala.clipboardbridge

import android.app.StatusBarManager
import android.content.ComponentName
import android.graphics.drawable.Icon
import com.lala.clipboardbridge.sharing.ClipboardSendTileService
import com.lala.clipboardbridge.sharing.QuickSendActivity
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
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.foundation.background
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.semantics.clearAndSetSemantics
import com.lala.clipboardbridge.ui.BridgeCard
import com.lala.clipboardbridge.ui.SettingSwitch
import com.lala.clipboardbridge.ui.theme.*
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.core.content.edit
import com.lala.clipboardbridge.history.HistoryPanel
import com.lala.clipboardbridge.ble.BleReceiverService
import com.lala.clipboardbridge.ui.theme.ClipboardBridgeTheme

class MainActivity : ComponentActivity() {
    private val ble by lazy { (application as ClipboardBridgeApplication).ble }
    private val sharing by lazy { (application as ClipboardBridgeApplication).sharing }
    private val receiverPreferences by lazy { (application as ClipboardBridgeApplication).receiverPreferences }
    private val screenshots by lazy { (application as ClipboardBridgeApplication).screenshots }
    private var tileStatus by mutableStateOf("")
    private var visible = false
    private var showCode by mutableStateOf(false)
    private var startAfterLanPermission = false
    private val allImagePermission = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (visible && screenshots.hasFullImageAccess()) {
            if (screenshots.selectAllImages() && !ble.state.receiverRunning) requestStart()
        } else screenshots.message("새 사진을 자동으로 받으려면 사진 ‘모두 허용’이 필요합니다. 일부 사진 선택만으로는 새 사진을 감지할 수 없어요.")
    }
    private val captureFolder = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val uri = result.data?.data
        if (result.resultCode == RESULT_OK && uri != null && visible) {
            if (!ScreenshotPreferences.validFolder(uri)) {
                screenshots.message("Pictures/Screenshots 또는 DCIM/Screenshots 폴더를 선택해 주세요.")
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
                    screenshots.message("폴더 읽기 권한을 저장하지 못했습니다. 폴더를 다시 선택해 주세요.")
                }
            }
        } else screenshots.message("폴더 선택을 취소했습니다. 자동 보내기는 꺼져 있습니다.")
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
            else ble.showMessage("근처 기기 권한이 거부되었습니다. 앱 설정에서 허용한 뒤 다시 시작해 주세요.")
        }
    }
    private val enableBluetooth = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (visible && ble.isBluetoothEnabled()) requestReceiver() else ble.showMessage("Bluetooth를 켠 뒤 수신 시작을 눌러 주세요.")
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(statusBarStyle = androidx.activity.SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT),
            navigationBarStyle = androidx.activity.SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT))
        setContent {
            ClipboardBridgeTheme {
                val state = ble.state
                var screen by rememberSaveable { mutableStateOf(0) }
                var confirmNew by remember { mutableStateOf(false) }
                var confirmForget by remember { mutableStateOf(false) }
                var diagnostics by rememberSaveable { mutableStateOf(false) }
                var alias by rememberSaveable { mutableStateOf(getPreferences(MODE_PRIVATE).getString("peerAlias", "내 Mac") ?: "내 Mac") }
                LaunchedEffect(Unit) { ble.loadPairing() }
                LaunchedEffect(screen) { showCode = false; if (screen == 1) ble.history.refresh() }
                DisposableEffect(showCode) {
                    if (showCode) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                    else window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
                    onDispose { window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
                }
                Scaffold(containerColor = BridgeCanvas, bottomBar = {
                    NavigationBar(containerColor = androidx.compose.ui.graphics.Color.White, tonalElevation = 0.dp) {
                        listOf("공유", "기록", "설정").forEachIndexed { index, label ->
                            NavigationBarItem(selected = screen == index, onClick = { screen = index },
                                icon = { Text(listOf("↔", "▤", "⚙")[index], style = MaterialTheme.typography.titleLarge,
                                    modifier = Modifier.clearAndSetSemantics { }) },
                                label = { Text(label) })
                        }
                    }
                }) { padding ->
                    Column(Modifier.padding(padding).fillMaxSize()) {
                        Row(Modifier.padding(horizontal = 24.dp, vertical = 20.dp).fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Surface(color = BridgeMintWash, shape = androidx.compose.foundation.shape.RoundedCornerShape(15.dp)) {
                                Text("CB", Modifier.padding(12.dp), color = BridgeMint, style = MaterialTheme.typography.titleMedium)
                            }
                            Column {
                                Text(when (screen) { 1 -> "공유 기록"; 2 -> "설정"; else -> "ClipboardBridge" },
                                    style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                                Text("Mac과 Galaxy를 잇는 클립보드", style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp)
                            .padding(bottom = 24.dp).widthIn(max = 680.dp).align(Alignment.CenterHorizontally),
                            verticalArrangement = Arrangement.spacedBy(18.dp)) {
                            when (screen) {
                                0 -> {
                                    val connected = state.lanConnected || state.authenticated
                                    Column(Modifier.fillMaxWidth()
                                        .background(Brush.linearGradient(listOf(BridgeMintWash, BridgeLavender)),
                                            androidx.compose.foundation.shape.RoundedCornerShape(24.dp)).padding(24.dp),
                                        verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                        Text(if (state.lanConnected) "● 고속 연결됨" else if (state.authenticated) "● 텍스트 연결됨" else "○ 연결 대기",
                                            style = MaterialTheme.typography.labelLarge, color = BridgeMint)
                                        Text(if (connected) "복사하고,\n바로 붙여넣으세요." else "기기를 가까이\n두세요.",
                                            style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
                                        Text(if (connected) alias + "과 안전하게 연결됐어요." else state.status,
                                            style = MaterialTheme.typography.bodyMedium)
                                        if (!state.receiverRunning) {
                                            Button(onClick = { showCode = false; if (state.hasPairing) requestStart() else screen = 2 }) {
                                                Text(if (state.hasPairing) "수신 시작" else "처음 연결하기")
                                            }
                                        } else Text("화면을 닫아도 수신을 유지합니다.", style = MaterialTheme.typography.bodySmall)
                                        if (screenshots.enabled) Text(if (screenshots.allImages) "새 이미지 자동 보내기 켜짐" else "새 캡처 자동 보내기 켜짐", style = MaterialTheme.typography.bodySmall)
                                    }
                                    BridgeCard {
                                        Text("클립보드 공유", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                                        Text("복사한 텍스트나 이미지 한 항목을 Mac으로 보냅니다.",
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
                                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                            Text("보냄 " + state.delivered, style = MaterialTheme.typography.labelLarge)
                                            Text("받음 " + state.received, style = MaterialTheme.typography.labelLarge)
                                        }
                                        if (state.delivery != "—") Text(state.delivery, style = MaterialTheme.typography.bodySmall)
                                        Text(if (state.receivedBytes > 0) state.copyStatus else if (state.automaticCopy)
                                            "Mac에서 받으면 클립보드에 자동으로 넣습니다." else "받은 내용은 복사 버튼을 눌러 사용할 수 있어요.",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                    Text("사진·캡처는 갤러리의 공유 → ClipboardBridge로도 보낼 수 있어요.",
                                        Modifier.padding(horizontal = 6.dp), style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                1 -> HistoryPanel(ble.history, (state.authenticated || state.lanConnected) && !state.waiting,
                                    state.lanConnected && !state.waiting, state.delivery, ble::copyHistory, ble::resendHistory)
                                2 -> {
                                    BridgeCard {
                                        SettingSwitch(if (screenshots.allImages) "새 이미지 자동 보내기" else "새 캡처 자동 보내기",
                                            if (screenshots.allImages) "새 카메라 사진·다운로드·캡처를 Mac으로 보냅니다."
                                            else "연결 중 새로 저장되는 캡처를 Mac으로 보냅니다.",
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
                                            }) { Text("캡처만 보내기로 변경") }
                                        } else {
                                            OutlinedButton(onClick = ::requestCaptureFolder, enabled = state.hasPairing) {
                                                Text(if (screenshots.folder == null) "스크린샷 폴더 선택" else "스크린샷 폴더 다시 선택")
                                            }
                                            TextButton(onClick = ::requestAllImageAccess, enabled = state.hasPairing) { Text("새 이미지 전체로 확장") }
                                        }
                                        Text(screenshots.status, style = MaterialTheme.typography.bodySmall)
                                        Text(if (screenshots.allImages) "연결 중 새로 저장된 이미지는 잠금 중에도 보냅니다. 이전 사진과 연결이 끊긴 동안의 사진은 보내지 않아요. 연속 저장하면 최신 항목을 우선합니다."
                                            else "폴더 선택으로 캡처만 보내거나, 사진 전체 읽기를 허용해 새 카메라 사진·다운로드까지 자동으로 보낼 수 있어요.",
                                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                    BridgeCard {
                                        Text("자동으로, 편하게", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                                        SettingSwitch("상시 수신", "재부팅 후 첫 잠금 해제부터 자동으로 대기합니다.",
                                            receiverPreferences.alwaysOn, state.hasPairing) { enabled ->
                                            if (receiverPreferences.setAlwaysOn(enabled)) {
                                                if (enabled) { showCode = false; requestStart() }
                                                else BleReceiverService.stop(this@MainActivity)
                                            } else ble.showMessage("설정을 저장하지 못했습니다. 다시 시도해 주세요.")
                                        }
                                        SettingSwitch("받은 내용 자동 복사", "Mac에서 받으면 바로 붙여넣을 수 있어요.",
                                            state.automaticCopy, onChange = ble::setAutomaticCopy)
                                        SettingSwitch("공유하면 바로 보내기", "공유 메뉴에서 선택한 새 항목을 확인 버튼 없이 보냅니다.",
                                            sharing.immediate, onChange = sharing::updateImmediate)
                                    }
                                    BridgeCard {
                                        Text("연결된 기기", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                                        OutlinedTextField(value = alias, onValueChange = {
                                            alias = it.take(40)
                                            getPreferences(MODE_PRIVATE).edit { putString("peerAlias", alias) }
                                        }, label = { Text("기기 별명") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                                        Text(state.lanStatus, style = MaterialTheme.typography.bodySmall)
                                        if (state.receiverRunning) OutlinedButton(onClick = { BleReceiverService.stop(this@MainActivity) }) { Text("수신 중지") }
                                        else Button(onClick = { showCode = false; requestStart() }, enabled = state.hasPairing) { Text("수신 시작") }
                                        Text("수신을 중지하면 다시 시작할 때까지 자동 복구도 멈춥니다.",
                                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                    BridgeCard {
                                        Text("연결 코드", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                                        if (state.receiverRunning) {
                                            Text("코드는 안전하게 저장돼 있어요. 확인하거나 바꾸려면 수신을 잠시 중지하세요.",
                                                style = MaterialTheme.typography.bodyMedium)
                                        } else {
                                            if (state.hasPairing) {
                                                OutlinedButton(onClick = { showCode = !showCode }) { Text(if (showCode) "코드 숨기기" else "코드 보기") }
                                                if (showCode) {
                                                    Text(ble.pairingCode(), fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.titleMedium)
                                                    Text("이 코드를 Mac 설정에 입력하세요. 다른 사람에게 공유하지 마세요.",
                                                        style = MaterialTheme.typography.bodySmall)
                                                }
                                            }
                                            OutlinedButton(onClick = {
                                                if (state.hasPairing) confirmNew = true else { showCode = false; ble.generatePairing() }
                                            }) { Text("새 연결 코드 만들기") }
                                            if (state.hasPairing) TextButton(onClick = { confirmForget = true }) { Text("연결 코드 삭제") }
                                        }
                                    }
                                    BridgeCard {
                                        Text("휴대폰 설정", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                                        TextButton(onClick = ::requestTile) { Text("빠른 설정 버튼 추가") }
                                        if (tileStatus.isNotEmpty()) Text(tileStatus, style = MaterialTheme.typography.bodySmall)
                                        TextButton(onClick = {
                                            BleReceiverService.createNotificationChannel(this@MainActivity)
                                            openSettings(Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                                                .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
                                                .putExtra(Settings.EXTRA_CHANNEL_ID, BleReceiverService.CHANNEL))
                                        }) { Text("알림 표시 설정") }
                                        TextButton(onClick = { openSettings(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:$packageName".toUri())) }) { Text("배터리·앱 권한 설정") }
                                        Text("알림은 무음으로 표시합니다. 자주 종료되면 배터리를 ‘제한 없음’으로 설정하세요.",
                                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        if (Build.VERSION.SDK_INT >= 37 && !ble.hasLanPermission())
                                            OutlinedButton(onClick = { lanPermission.launch(Manifest.permission.ACCESS_LOCAL_NETWORK) }) { Text("LAN 권한 허용") }
                                    }
                                    BridgeCard {
                                        TextButton(onClick = { diagnostics = !diagnostics }) { Text(if (diagnostics) "연결 진단 접기" else "연결 진단 보기") }
                                        if (diagnostics) {
                                            Text(state.status, style = MaterialTheme.typography.bodySmall)
                                            Text(state.diagnostic, style = MaterialTheme.typography.bodySmall)
                                            Text(state.lanDiagnostic, style = MaterialTheme.typography.bodySmall)
                                            Text("보냄 " + state.sent + " · 전달 확인 " + state.delivered + " · 수신 " + state.received,
                                                style = MaterialTheme.typography.bodySmall)
                                            Text("텍스트 64 KiB · LAN 이미지 한 장 8 MiB / 16MP", style = MaterialTheme.typography.bodySmall)
                                            OutlinedButton(onClick = ble::sendClipboard, enabled = (state.authenticated || state.lanConnected) && !state.waiting) { Text("텍스트만 보내기") }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                if (confirmNew) AlertDialog(onDismissRequest = { confirmNew = false },
                    title = { Text("새 연결 코드를 만들까요?") }, text = { Text("Mac에도 새 코드를 다시 등록해야 합니다.") },
                    confirmButton = { TextButton(onClick = { confirmNew = false; showCode = false; ble.generatePairing() }) { Text("새로 만들기") } },
                    dismissButton = { TextButton(onClick = { confirmNew = false }) { Text("취소") } })
                if (confirmForget) AlertDialog(onDismissRequest = { confirmForget = false },
                    title = { Text("연결 코드를 삭제할까요?") }, text = { Text("다시 연결하려면 새 코드를 등록해야 합니다.") },
                    confirmButton = { TextButton(onClick = { confirmForget = false; showCode = false; ble.forgetPairing() }) { Text("삭제") } },
                    dismissButton = { TextButton(onClick = { confirmForget = false }) { Text("취소") } })
            }
        }
    }
    override fun onStart() {
        visible = true; super.onStart()
        if (!ble.state.receiverRunning) BleReceiverService.resumeIfEnabled(this)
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
            tileStatus = "상단 빠른 설정을 두 번 내리고 편집에서 ‘Mac으로 보내기’를 추가해 주세요."
            return
        }
        try {
            getSystemService(StatusBarManager::class.java).requestAddTileService(
                ComponentName(this, ClipboardSendTileService::class.java), "Mac으로 보내기",
                Icon.createWithResource(this, R.drawable.ic_bridge_notification), mainExecutor) { result ->
                    tileStatus = when (result) {
                        StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED -> "빠른 설정에 ‘Mac으로 보내기’를 추가했습니다."
                        StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED -> "‘Mac으로 보내기’가 이미 추가돼 있습니다."
                        else -> "추가되지 않았습니다. 빠른 설정 편집에서 직접 추가할 수 있습니다."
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
            screenshots.message("파일 선택기를 열지 못했습니다. 휴대폰의 파일 앱을 확인해 주세요.")
        }
    }
    private fun requestAllImageAccess() {
        showCode = false
        if (Build.VERSION.SDK_INT < 33) {
            screenshots.message("사진 전체 자동 보내기는 Android 13 이상에서 지원합니다. 이 기기에서는 캡처 폴더를 사용해 주세요.")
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
        } catch (_: SecurityException) { ble.showMessage("근처 기기 권한을 확인한 뒤 다시 시작해 주세요.") }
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
        catch (_: RuntimeException) { ble.showMessage("백그라운드 수신을 시작하지 못했습니다. 앱 화면에서 다시 시도해 주세요.") }
    }
}
