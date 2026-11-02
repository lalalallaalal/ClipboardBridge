package com.lala.clipboardbridge

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.provider.Settings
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.core.content.edit
import com.lala.clipboardbridge.history.HistoryPanel
import com.lala.clipboardbridge.ble.BleReceiverService
import com.lala.clipboardbridge.ui.theme.ClipboardBridgeTheme

class MainActivity : ComponentActivity() {
    private val ble by lazy { (application as ClipboardBridgeApplication).ble }
    private var visible = false
    private var showCode by mutableStateOf(false)
    private var startAfterLanPermission = false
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
        enableEdgeToEdge()
        setContent {
            ClipboardBridgeTheme {
                val state = ble.state
                var historyTab by rememberSaveable { mutableStateOf(false) }
                var confirmNew by remember { mutableStateOf(false) }
                var confirmForget by remember { mutableStateOf(false) }
                var alias by rememberSaveable { mutableStateOf("내 Mac") }
                LaunchedEffect(Unit) { ble.loadPairing() }
                DisposableEffect(showCode) {
                    if (showCode) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                    else window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
                    onDispose { window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
                }
                Scaffold(modifier = Modifier.fillMaxSize()) { padding ->
                    Column(Modifier.padding(padding).padding(24.dp).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(14.dp)) {
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            TextButton(onClick = { historyTab = false }) { Text(if (historyTab) "공유" else "● 공유") }
                            TextButton(onClick = { historyTab = true; ble.history.refresh() }) { Text(if (historyTab) "● 공유 기록" else "공유 기록") }
                        }
                        if (historyTab) {
                            HistoryPanel(ble.history, (state.authenticated || state.lanConnected) && !state.waiting, state.lanConnected && !state.waiting,
                                "${state.copyStatus} · ${state.delivery}", ble::copyHistory, ble::resendHistory)
                        } else {
                            Text("ClipboardBridge", style = MaterialTheme.typography.headlineMedium)
                            Text("S23 ↔ Mac · 암호화된 클립보드 공유")
                            Text(if (state.lanConnected) "고속 연결됨 — 클립보드 수신 가능" else state.status, style = MaterialTheme.typography.titleMedium)
                            Text(state.lanStatus)
                            if (Build.VERSION.SDK_INT >= 37 && !ble.hasLanPermission()) {
                                OutlinedButton(onClick = { lanPermission.launch(Manifest.permission.ACCESS_LOCAL_NETWORK) }) { Text("LAN 권한 허용") }
                            }
                            if (!state.receiverRunning) {
                                Button(onClick = {
                                    if (state.hasPairing) confirmNew = true else { showCode = false; ble.generatePairing() }
                                }) { Text("새 연결 코드 만들기") }
                                if (state.hasPairing) {
                                    OutlinedButton(onClick = { showCode = !showCode }) { Text(if (showCode) "코드 숨기기" else "코드 보기") }
                                    if (showCode) {
                                        Text(ble.pairingCode(), fontFamily = FontFamily.Monospace)
                                        Text("이 코드를 Mac에 한 번 입력하세요. 코드는 다른 사람에게 공유하지 마세요.")
                                    }
                                    TextButton(onClick = { confirmForget = true }) { Text("연결 코드 삭제") }
                                }
                            }
                            OutlinedTextField(value = alias, onValueChange = { alias = it.take(40) }, label = { Text("상대 기기 별명") }, singleLine = true)
                            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                Button(onClick = { showCode = false; requestStart() }, enabled = !state.receiverRunning && state.hasPairing,
                                    modifier = Modifier.weight(2f)) { Text("백그라운드 수신 시작") }
                                OutlinedButton(onClick = { BleReceiverService.stop(this@MainActivity) }, enabled = state.receiverRunning,
                                    modifier = Modifier.weight(1f)) { Text("수신 중지") }
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                Switch(checked = state.automaticCopy, onCheckedChange = ble::setAutomaticCopy)
                                Text("받은 내용 자동 복사")
                            }
                            Text("켜면 앞으로 받는 Mac 텍스트·이미지를 자동으로 클립보드에 넣습니다. 잠겨 있으면 잠금을 푼 뒤 반영합니다.")
                            HorizontalDivider()
                            Text("클립보드 공유 · $alias", style = MaterialTheme.typography.titleMedium)
                            Text("Mac에서 자동 보내기를 켜면 폰의 다른 앱에서도 바로 붙여넣을 수 있습니다. 폰 → Mac 텍스트는 이 화면에서 보내기를 누르세요. 사진·캡처는 갤러리의 공유 → ClipboardBridge로 보낼 수 있습니다.")
                            Button(onClick = ble::sendClipboard, enabled = (state.authenticated || state.lanConnected) && !state.waiting) { Text("클립보드 보내기") }
                            Button(onClick = ble::copyReceived, enabled = (state.authenticated || state.lanConnected) && state.receivedBytes > 0) { Text("받은 내용 복사") }
                            if (state.waiting) { LinearProgressIndicator(progress = { state.progress }, modifier = Modifier.fillMaxWidth()) }
                            state.incomingImageProgress?.let { value ->
                                Text("이미지 받는 중 · ${(value * 100).toInt()}%")
                                LinearProgressIndicator(progress = { value }, modifier = Modifier.fillMaxWidth())
                            }
                            Text("보냄 ${state.sent} · 전달 확인 ${state.delivered} · 수신 ${state.received}")
                            Text("받은 ${state.receivedKind}: ${state.receivedBytes}바이트")
                            Text(state.delivery)
                            Text(state.copyStatus)
                            Text("텍스트 최대 64 KiB · Mac에서 받는 LAN 이미지 한 장 최대 8 MiB / 16MP. 이미지 붙여넣기는 지원하는 앱에서 사용하세요. 다른 앱으로 전환해도 수신을 유지합니다. 앱이나 알림에서 수신을 중지할 수 있습니다.")
                            Text(state.diagnostic, style = MaterialTheme.typography.bodySmall)
                            if (state.lanDiagnostic.isNotEmpty()) Text(state.lanDiagnostic, style = MaterialTheme.typography.bodySmall)
                            TextButton(onClick = {
                                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:$packageName".toUri()))
                            }) { Text("앱 권한 설정") }
                        }
                    }
                }
                if (confirmNew) AlertDialog(onDismissRequest = { confirmNew = false },
                    title = { Text("새 연결 코드를 만들까요?") }, text = { Text("Mac에도 새 코드를 다시 등록해야 합니다.") },
                    confirmButton = { TextButton(onClick = { confirmNew = false; showCode = false; ble.generatePairing() }) { Text("새로 만들기") } },
                    dismissButton = { TextButton(onClick = { confirmNew = false }) { Text("취소") } })
                if (confirmForget) AlertDialog(onDismissRequest = { confirmForget = false },
                    title = { Text("연결 코드를 삭제할까요?") }, text = { Text("다시 사용하려면 새 코드를 만들고 Mac에도 등록해야 합니다.") },
                    confirmButton = { TextButton(onClick = { confirmForget = false; showCode = false; ble.forgetPairing() }) { Text("삭제") } },
                    dismissButton = { TextButton(onClick = { confirmForget = false }) { Text("취소") } })
            }
        }
    }
    override fun onStart() { visible = true; super.onStart() }
    override fun onStop() {
        visible = false; showCode = false
        ble.setUiFocused(false)
        super.onStop()
    }
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        ble.setUiFocused(visible && hasFocus)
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
