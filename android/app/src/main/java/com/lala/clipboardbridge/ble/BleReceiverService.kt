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
import android.os.UserManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.lala.clipboardbridge.ClipboardBridgeApplication
import com.lala.clipboardbridge.MainActivity
import com.lala.clipboardbridge.R
import com.lala.clipboardbridge.protocol.ReceiverFailure
import com.lala.clipboardbridge.protocol.ReceiverRecovery
import com.lala.clipboardbridge.protocol.ReceiverCommand
import com.lala.clipboardbridge.protocol.ReceiverStartPolicy
import com.lala.clipboardbridge.capture.ScreenshotForwarder

/** User-started receiver, optionally restored by Android after death/boot. Never reads a clipboard. */
class BleReceiverService : Service() {
    private val ble get() = (application as ClipboardBridgeApplication).ble
    private val preferences get() = (application as ClipboardBridgeApplication).receiverPreferences
    private val main = Handler(Looper.getMainLooper())
    private val recovery = ReceiverRecovery()
    private val captures by lazy { ScreenshotForwarder(this, ble, (application as ClipboardBridgeApplication).screenshots) }
    private val finishIfInactive = Runnable {
        if (recovery.enabled && !ble.state.active && ble.state.failure == ReceiverFailure.NONE) {
            preferences.pause(); stopSelf()
        }
    }
    private val retry = Runnable { attemptRecovery() }
    private val adapterReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (!recovery.enabled) return
            if (intent?.action == Intent.ACTION_USER_PRESENT) { ble.onUserUnlocked(); captures.screenOn(); return }
            if (intent?.action == Intent.ACTION_SCREEN_OFF) { captures.screenOff(); return }
            if (intent?.action == Intent.ACTION_SCREEN_ON) { captures.screenOn(); return }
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
        createNotificationChannel(this)
        ContextCompat.registerReceiver(this, adapterReceiver, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED).apply {
            addAction(Intent.ACTION_USER_PRESENT); addAction(Intent.ACTION_SCREEN_OFF); addAction(Intent.ACTION_SCREEN_ON)
        }, ContextCompat.RECEIVER_EXPORTED)
        (application as ClipboardBridgeApplication).screenshots.onChange = { captures.sync(ble.state) }
        ble.onStateChanged = changed@ { state ->
            if (!recovery.enabled) return@changed
            captures.sync(state)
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
        }
    }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val command = when (intent?.action) {
            START -> ReceiverCommand.USER_START
            RESUME, null -> ReceiverCommand.SYSTEM_RESUME
            STOP -> ReceiverCommand.STOP
            else -> ReceiverCommand.UNKNOWN
        }
        if (command == ReceiverCommand.STOP) { preferences.pause(); stopSelf(); return START_NOT_STICKY }
        // Unknown/stale starts never tear down an already running, explicitly started receiver.
        if (command == ReceiverCommand.UNKNOWN) {
            if (!recovery.enabled) stopSelf()
            return if (recovery.enabled && preferences.alwaysOn && preferences.requested) START_STICKY else START_NOT_STICKY
        }
        ble.loadPairing()
        if (!ReceiverStartPolicy.allows(command, preferences.alwaysOn, preferences.requested,
                getSystemService(UserManager::class.java).isUserUnlocked, ble.state.hasPairing,
                ble.hasPermissions(), command == ReceiverCommand.SYSTEM_RESUME && preferences.userStoppedSinceStart())) {
            if (!recovery.enabled) stopSelf()
            return START_NOT_STICKY
        }
        try {
            startForeground(NOTIFICATION_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            recovery.start()
            ble.setReceiverRunning(true)
            startRadio()
            if (!ble.state.active && ble.state.failure == ReceiverFailure.NONE) { preferences.pause(); stopSelf() }
        } catch (_: RuntimeException) {
            preferences.pause()
            ble.stop("백그라운드 수신을 시작하지 못했습니다. 권한과 Bluetooth를 확인한 뒤 앱에서 다시 시작해 주세요.")
            stopSelf()
            return START_NOT_STICKY
        }
        return if (preferences.alwaysOn && preferences.requested) START_STICKY else START_NOT_STICKY
    }
    override fun onDestroy() {
        recovery.stop()
        (application as ClipboardBridgeApplication).screenshots.onChange = null
        captures.close()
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
        startRadio()
    }
    private fun startRadio() {
        if (!ble.isBluetoothEnabled()) {
            ble.stop("Bluetooth가 꺼졌습니다. 켜지면 수신을 재개합니다.", ReceiverFailure.WAIT_FOR_BLUETOOTH)
            return
        }
        ble.start()
    }
    private fun notification(): Notification {
        val open = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1,
            Intent(this, BleReceiverService::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_bridge_notification)
            .setContentTitle("ClipboardBridge")
            .setContentText("백그라운드 수신 켜짐 · 앱에서 연결 상태 확인")
            .setContentIntent(open)
            .setOngoing(true).setOnlyAlertOnce(true)
            .setSilent(true).setPriority(NotificationCompat.PRIORITY_LOW)
            .setShowWhen(false).setLocalOnly(true).setBadgeIconType(NotificationCompat.BADGE_ICON_NONE)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .addAction(0, "수신 중지", stop)
            .build()
    }
    companion object {
        const val CHANNEL = "clipboard_receiver"
        private const val NOTIFICATION_ID = 1001
        private const val START = "com.lala.clipboardbridge.START_RECEIVER"
        private const val RESUME = "com.lala.clipboardbridge.RESUME_RECEIVER"
        private const val STOP = "com.lala.clipboardbridge.STOP_RECEIVER"
        fun createNotificationChannel(context: Context) {
            context.getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL, "클립보드 백그라운드 수신", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "소리·진동 없이 수신 실행과 중지 버튼만 표시합니다."
                    setSound(null, null); enableVibration(false); enableLights(false); setShowBadge(false)
                })
        }
        fun start(context: Context) {
            val preferences = (context.applicationContext as ClipboardBridgeApplication).receiverPreferences
            check(preferences.requestStart()) { "Receiver preference unavailable" }
            try { ContextCompat.startForegroundService(context, Intent(context, BleReceiverService::class.java).setAction(START)) }
            catch (error: RuntimeException) { preferences.pause(); throw error }
        }
        fun stop(context: Context) {
            val preferences = (context.applicationContext as ClipboardBridgeApplication).receiverPreferences
            preferences.pause()
            context.stopService(Intent(context, BleReceiverService::class.java))
        }
        fun resumeIfEnabled(context: Context) {
            val app = context.applicationContext as ClipboardBridgeApplication
            val preferences = app.receiverPreferences
            if (!preferences.alwaysOn || !preferences.requested ||
                !context.getSystemService(UserManager::class.java).isUserUnlocked || preferences.userStoppedSinceStart()) return
            app.ble.loadPairing()
            if (!app.ble.state.hasPairing || !app.ble.hasPermissions()) return
            try { ContextCompat.startForegroundService(context, Intent(context, BleReceiverService::class.java).setAction(RESUME)) }
            catch (_: RuntimeException) { app.ble.showMessage("자동 수신 재개가 제한됐습니다. 앱에서 수신을 시작해 주세요.") }
        }
    }
}
