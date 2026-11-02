package com.lala.clipboardbridge.ble

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.bluetooth.BluetoothAdapter
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.lala.clipboardbridge.ClipboardBridgeApplication
import com.lala.clipboardbridge.MainActivity
import com.lala.clipboardbridge.R
import com.lala.clipboardbridge.protocol.ReceiverFailure
import com.lala.clipboardbridge.protocol.ReceiverRecovery

/** Started only by the visible Activity. Never reads an Android clipboard. */
class BleReceiverService : Service() {
    private val ble get() = (application as ClipboardBridgeApplication).ble
    private val main = Handler(Looper.getMainLooper())
    private var notificationText: String? = null
    private val recovery = ReceiverRecovery()
    private val finishIfInactive = Runnable {
        if (recovery.enabled && !ble.state.active && ble.state.failure == ReceiverFailure.NONE) stopSelf()
    }
    private val retry = Runnable { attemptRecovery() }
    private val adapterReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (!recovery.enabled) return
            if (intent?.action == Intent.ACTION_USER_PRESENT) { ble.onUserUnlocked(); return }
            if (intent?.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
            val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
            if (state == BluetoothAdapter.STATE_ON && !ble.state.active && ble.state.failure == ReceiverFailure.WAIT_FOR_BLUETOOTH) {
                recovery.bluetoothReady(SystemClock.elapsedRealtime()); scheduleRetry()
            } else if (state == BluetoothAdapter.STATE_TURNING_OFF || state == BluetoothAdapter.STATE_OFF) {
                ble.stop("Bluetooth가 꺼졌습니다. 켜지면 수신을 재개합니다.", ReceiverFailure.WAIT_FOR_BLUETOOTH)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "클립보드 백그라운드 수신", NotificationManager.IMPORTANCE_LOW)
        )
        ContextCompat.registerReceiver(this, adapterReceiver, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED).apply { addAction(Intent.ACTION_USER_PRESENT) }, ContextCompat.RECEIVER_EXPORTED)
        ble.onStateChanged = changed@ { state ->
            if (!recovery.enabled) return@changed
            if (state.authenticated) recovery.authenticated()
            if (state.active) {
                main.removeCallbacks(finishIfInactive)
                main.removeCallbacks(retry)
                recovery.consumed()
            } else {
                main.removeCallbacks(finishIfInactive)
                when (state.failure) {
                    ReceiverFailure.RETRY -> { recovery.failed(SystemClock.elapsedRealtime()); scheduleRetry() }
                    ReceiverFailure.WAIT_FOR_BLUETOOTH -> { main.removeCallbacks(retry); recovery.waitForBluetooth() }
                    ReceiverFailure.NONE -> main.post(finishIfInactive)
                }
            }
            updateNotification(state)
        }
    }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) { stopSelf(); return START_NOT_STICKY }
        if (intent?.action != START) { stopSelf(); return START_NOT_STICKY }
        try {
            val notification = notification(if (ble.state.active) notificationText(ble.state) else "BLE 수신 준비 중")
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            recovery.start()
            ble.setReceiverRunning(true)
            ble.start()
            if (!ble.state.active && ble.state.failure == ReceiverFailure.NONE) stopSelf()
        } catch (_: RuntimeException) {
            ble.stop("백그라운드 수신을 시작하지 못했습니다. 권한과 Bluetooth를 확인한 뒤 앱에서 다시 시작해 주세요.")
            stopSelf()
        }
        return START_NOT_STICKY
    }
    override fun onDestroy() {
        recovery.stop()
        ble.onStateChanged = null
        main.removeCallbacksAndMessages(null)
        unregisterReceiver(adapterReceiver)
        if (ble.state.active) ble.stop("백그라운드 수신 중지됨 — 앱에서 다시 시작할 수 있습니다.")
        ble.setReceiverRunning(false)
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }
    override fun onBind(intent: Intent?): IBinder? = null

    private fun scheduleRetry() {
        main.removeCallbacks(retry)
        val due = recovery.dueAt ?: return
        main.postDelayed(retry, (due - SystemClock.elapsedRealtime()).coerceAtLeast(0))
    }
    private fun attemptRecovery() {
        if (!recovery.enabled || ble.state.active) return
        recovery.consumed()
        if (!ble.hasPermissions()) { ble.stop("근처 기기 권한을 허용한 뒤 수신을 다시 시작해 주세요."); return }
        if (!ble.isBluetoothEnabled()) {
            ble.stop("Bluetooth가 꺼졌습니다. 켜지면 수신을 재개합니다.", ReceiverFailure.WAIT_FOR_BLUETOOTH)
            return
        }
        ble.start()
    }
    private fun updateNotification(state: PeripheralState) {
        val text = notificationText(state)
        if (notificationText != text) {
            notificationText = text
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification(text))
        }
    }

    private fun notificationText(state: PeripheralState) = when {
        state.lanConnected && state.automaticCopy -> "LAN 보안 연결됨 · 받은 내용 자동 복사 켜짐"
        state.lanConnected -> "LAN 보안 연결됨 · 자동 복사 꺼짐"
        state.authenticated && state.automaticCopy -> "보안 연결됨 · 받은 내용 자동 복사 켜짐"
        state.authenticated -> "보안 연결됨 · 자동 복사 꺼짐"
        state.ready -> "기기 인증 중"
        !state.active && state.failure == ReceiverFailure.WAIT_FOR_BLUETOOTH -> "Bluetooth 켜짐 대기 · 수신 중지 가능"
        !state.active -> "연결 복구 중 · 잠시 후 자동 재시도"
        else -> "Mac 연결 대기 · 앱을 닫아도 수신 서비스를 유지합니다."
    }
    private fun notification(text: String): Notification {
        val open = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1,
            Intent(this, BleReceiverService::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_bridge_notification)
            .setContentTitle("ClipboardBridge")
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true).setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .addAction(0, "수신 중지", stop)
            .build()
    }
    companion object {
        private const val CHANNEL = "clipboard_receiver"
        private const val NOTIFICATION_ID = 1001
        private const val START = "com.lala.clipboardbridge.START_RECEIVER"
        private const val STOP = "com.lala.clipboardbridge.STOP_RECEIVER"
        fun start(context: Context) = ContextCompat.startForegroundService(context,
            Intent(context, BleReceiverService::class.java).setAction(START))
        fun stop(context: Context) { context.stopService(Intent(context, BleReceiverService::class.java)) }
    }
}
