package com.lala.clipboardbridge

import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import com.lala.clipboardbridge.ble.BlePeripheralManager
import com.lala.clipboardbridge.ui.theme.ClipboardBridgeTheme

class MainActivity : ComponentActivity() {
    private val ble by lazy { BlePeripheralManager(applicationContext) }
    private var visible = false
    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (visible) {
            if (ble.hasPermissions()) startWithBluetooth()
            else ble.showMessage("근처 기기 권한이 거부되었습니다. 앱 설정에서 허용한 뒤 다시 시작해 주세요.")
        }
    }
    private val enableBluetooth = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (visible && ble.isBluetoothEnabled()) ble.start()
        else ble.showMessage("Bluetooth를 켠 뒤 서버 시작을 눌러 주세요.")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            ClipboardBridgeTheme {
                val state = ble.state
                Scaffold(modifier = Modifier.fillMaxSize()) { padding ->
                    Column(Modifier.padding(padding).padding(24.dp).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        Text("ClipboardBridge", style = MaterialTheme.typography.headlineMedium)
                        Text("Galaxy S23 · BLE Peripheral / GATT Server")
                        Text("두 앱을 화면에 띄운 상태에서 고정 Hello만 주고받습니다.")
                        Text(state.status, style = MaterialTheme.typography.titleMedium)
                        Button(onClick = ::requestStart, enabled = !state.active) { Text("서버 시작") }
                        OutlinedButton(onClick = { ble.stop() }, enabled = state.active) { Text("중지") }
                        Button(onClick = ble::sendHello, enabled = state.ready && !state.waiting) { Text("Hello 보내기") }
                        Text("보냄 ${state.sent} · ACK 완료 ${state.delivered} · 수신 ${state.received}")
                        Text("최근 수신: ${state.lastReceived}")
                        Text("송신 결과: ${state.delivery}")
                        Text(state.diagnostic, style = MaterialTheme.typography.bodySmall)
                        TextButton(onClick = {
                            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                "package:$packageName".toUri()))
                        }) { Text("앱 권한 설정") }
                        Text("백그라운드로 이동하면 서버가 중지됩니다. 돌아온 뒤 다시 시작해 주세요.")
                    }
                }
            }
        }
    }

    // Activity results may be delivered during super.onStart().
    override fun onStart() { visible = true; super.onStart() }
    override fun onStop() {
        visible = false
        if (ble.state.active) ble.stop("앱이 백그라운드로 이동해 중지되었습니다. 서버를 다시 시작해 주세요.")
        super.onStop()
    }

    private fun requestStart() {
        if (ble.hasPermissions()) startWithBluetooth() else permissions.launch(ble.requiredPermissions())
    }
    private fun startWithBluetooth() {
        try {
            if (ble.isBluetoothEnabled()) ble.start()
            else enableBluetooth.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
        } catch (_: SecurityException) {
            ble.showMessage("근처 기기 권한을 확인한 뒤 다시 시작해 주세요.")
        }
    }
}
