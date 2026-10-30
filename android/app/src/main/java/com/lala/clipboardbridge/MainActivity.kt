package com.lala.clipboardbridge

import android.bluetooth.BluetoothAdapter
import android.content.Intent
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
import com.lala.clipboardbridge.ble.BlePeripheralManager
import com.lala.clipboardbridge.ui.theme.ClipboardBridgeTheme

class MainActivity : ComponentActivity() {
    private val ble by lazy { BlePeripheralManager(applicationContext) }
    private var visible = false
    private var showCode by mutableStateOf(false)
    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (visible) {
            if (ble.hasPermissions()) startWithBluetooth()
            else ble.showMessage("근처 기기 권한이 거부되었습니다. 앱 설정에서 허용한 뒤 다시 시작해 주세요.")
        }
    }
    private val enableBluetooth = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (visible && ble.isBluetoothEnabled()) ble.start() else ble.showMessage("Bluetooth를 켠 뒤 서버 시작을 눌러 주세요.")
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            ClipboardBridgeTheme {
                val state = ble.state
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
                        Text("ClipboardBridge", style = MaterialTheme.typography.headlineMedium)
                        Text("S23 ↔ Mac · 암호화된 텍스트 공유")
                        Text(state.status, style = MaterialTheme.typography.titleMedium)
                        if (!state.active) {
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
                        Button(onClick = { showCode = false; requestStart() }, enabled = !state.active && state.hasPairing) { Text("서버 시작") }
                        OutlinedButton(onClick = { ble.stop() }, enabled = state.active) { Text(if (state.waiting) "전송 취소·연결 중지" else "연결 중지") }
                        HorizontalDivider()
                        Text("클립보드 공유 · $alias", style = MaterialTheme.typography.titleMedium)
                        Text("텍스트를 복사한 뒤 보내세요. 수신한 내용은 복사 버튼을 눌러야 클립보드에 들어갑니다.")
                        Button(onClick = ble::sendClipboard, enabled = state.authenticated && !state.waiting) { Text("클립보드 보내기") }
                        Button(onClick = ble::copyReceived, enabled = state.authenticated && state.receivedBytes > 0) { Text("받은 내용 복사") }
                        if (state.waiting) { LinearProgressIndicator(progress = { state.progress }, modifier = Modifier.fillMaxWidth()) }
                        Text("보냄 ${state.sent} · 전달 확인 ${state.delivered} · 수신 ${state.received}")
                        Text("받은 텍스트: ${state.receivedBytes}바이트")
                        Text(state.delivery)
                        Text("일반 텍스트 최대 64 KiB. S23 앱이 백그라운드로 이동하면 연결과 전송이 중지됩니다.")
                        Text(state.diagnostic, style = MaterialTheme.typography.bodySmall)
                        TextButton(onClick = {
                            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:$packageName".toUri()))
                        }) { Text("앱 권한 설정") }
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
        if (ble.state.active) ble.stop("앱이 백그라운드로 이동해 중지되었습니다. 서버를 다시 시작해 주세요.")
        super.onStop()
    }
    private fun requestStart() { if (ble.hasPermissions()) startWithBluetooth() else permissions.launch(ble.requiredPermissions()) }
    private fun startWithBluetooth() {
        try {
            if (ble.isBluetoothEnabled()) ble.start() else enableBluetooth.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
        } catch (_: SecurityException) { ble.showMessage("근처 기기 권한을 확인한 뒤 다시 시작해 주세요.") }
    }
}
