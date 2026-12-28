package com.lala.clipboardbridge.ble

import com.lala.clipboardbridge.history.*
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.le.*
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.core.content.FileProvider
import java.io.File
import com.lala.clipboardbridge.lan.LanServer
import com.lala.clipboardbridge.protocol.LanOffer
import com.lala.clipboardbridge.protocol.LanProtocol
import com.lala.clipboardbridge.protocol.ShareGroup
import com.lala.clipboardbridge.protocol.durationText
import com.lala.clipboardbridge.protocol.sizeText
import com.lala.clipboardbridge.protocol.ClipboardImage
import com.lala.clipboardbridge.protocol.ImageFiles
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.os.PersistableBundle
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import com.lala.clipboardbridge.protocol.BleProtocol
import com.lala.clipboardbridge.protocol.SecureProtocol
import com.lala.clipboardbridge.protocol.SecureSession
import com.lala.clipboardbridge.protocol.SecureOutbox
import com.lala.clipboardbridge.security.PairingStore
import com.lala.clipboardbridge.sharing.FileInbox
import com.lala.clipboardbridge.sharing.FileUpload
import com.lala.clipboardbridge.sharing.ReceivedDownloads
import com.lala.clipboardbridge.sharing.ReceivedNotifier
import com.lala.clipboardbridge.protocol.GattPeerGate
import com.lala.clipboardbridge.protocol.IncomingClipboard
import com.lala.clipboardbridge.protocol.ReceiverFailure

data class PeripheralState(
    val status: String = "‘연결 시작’을 눌러 주세요.",
    val active: Boolean = false,
    val lanDiagnostic: String = "",
    val lanConnected: Boolean = false,
    val lanStatus: String = "고속 연결을 기다리고 있어요.",
    val receiverRunning: Boolean = false,
    val failure: ReceiverFailure = ReceiverFailure.NONE,
    val ready: Boolean = false,
    val authenticated: Boolean = false,
    val hasPairing: Boolean = false,
    val receivedBytes: Int = 0,
    val receivedKind: String = "텍스트",
    val incomingImageProgress: Float? = null,
    val incomingFile: String? = null,
    val incomingFileProgress: Float = 0f,
    val fileStatus: String = "",
    val progress: Float = 0f,
    val waiting: Boolean = false,
    val phoneSending: Boolean = false,
    val sent: Int = 0,
    val delivered: Int = 0,
    val received: Int = 0,
    val automaticCopy: Boolean = false,
    val copyStatus: String = "‘받은 내용 복사’를 누르면 붙여넣을 수 있어요.",
    val delivery: String = "—",
    val diagnostic: String = "쓰기 요청 0 · 응답 0 · 알림 완료 0"
)

/** All state and BLE operations are confined to the main looper. */
@SuppressLint("MissingPermission") // Entry points and callbacks check runtime grants.
class BlePeripheralManager(private val context: Context) {
    val history = HistoryStore(context)
    private var pendingHistoryText: String? = null
    private val preferences = context.getSharedPreferences("clipboardbridge.settings", Context.MODE_PRIVATE)
    private var uiState by mutableStateOf(PeripheralState(automaticCopy = preferences.getBoolean("automaticCopy", false)))
    var onStateChanged: ((PeripheralState) -> Unit)? = null
    var state: PeripheralState
        get() = uiState
        private set(value) { uiState = value; onStateChanged?.invoke(value) }
    private var uiFocused = false
    private val main = Handler(Looper.getMainLooper())
    private val bluetooth = context.getSystemService(BluetoothManager::class.java)
    private var server: BluetoothGattServer? = null
    private var advertiser: BluetoothLeAdvertiser? = null
    private var advertiseCallback: AdvertiseCallback? = null
    private var peerGate = GattPeerGate<BluetoothDevice>()
    private val peer: BluetoothDevice? get() = peerGate.peer
    private var tx: BluetoothGattCharacteristic? = null
    private var subscribed = false
    private var generation = 0
    private val pairingStore = PairingStore(context)
    private var credentialsLoaded = false
    private var secret: ByteArray? = null
    private val incomingClipboard = IncomingClipboard()
    private val imageFiles = ImageFiles(File(context.cacheDir, "clipboard-images"))
    private var lastDiagnostic = 0L
    private var nextImageProgress = 0L
    private var incomingViaLan = false
    private var currentLanOffer: LanOffer? = null
    private var sentLanToken: ByteArray? = null
    private val lan: LanServer by lazy {
        LanServer(context, stateChanged = { connected, message ->
            if (!connected && state.lanConnected && incomingViaLan) {
                incomingClipboard.clear(); incomingViaLan = false
                state = state.copy(receivedBytes = 0)
            }
            state = state.copy(lanConnected = connected, lanStatus = message)
        }, offerChanged = { offer -> currentLanOffer = offer; publishLanOffer() }, payload = ::receiveLan, diagnostic = { message -> state = state.copy(lanDiagnostic = message) },
            files = inbox)
    }
    private val notifier = ReceivedNotifier(context)
    private val inbox by lazy {
        val downloads = ReceivedDownloads(context)
        Thread({ downloads.removeLeftover() }, "ClipboardBridge-Leftover").apply { isDaemon = true }.start()
        // Called on the LAN worker. Many small files must not outrun the encryption of the history.
        FileInbox(downloads) { event ->
            main.post { fileEvent(event) }
            if (event is FileInbox.Event.Stored) {
                val recorded = CountDownLatch(1)
                main.post { history.afterBacklog(recorded::countDown) }
                recorded.await(5, TimeUnit.SECONDS)
            }
        }
    }
    private var receiving = false
    private fun fileEvent(event: FileInbox.Event) {
        when (event) {
            is FileInbox.Event.Progress -> {
                receiving = true; keepAwake()
                val size = event.file.size
                val progress = if (size != null && size > 0) (event.bytes.toFloat() / size).coerceIn(0f, 1f) else 0f
                // A large file arrives in hundreds of parts. The screen does not need more than a hundred steps.
                if (event.bytes > 0 && size != null && (progress * 100).toInt() == (state.incomingFileProgress * 100).toInt()) return
                val position = if (event.file.group.total > 1) " (${event.file.group.index + 1}/${event.file.group.total})" else ""
                val amount = (if (size != null) "${sizeText(size.toInt())} 중 " else "") + sizeText(event.bytes.toInt())
                state = state.copy(incomingFile = "Mac에서 파일을 받고 있어요$position · $amount", incomingFileProgress = progress)
            }
            is FileInbox.Event.Stored -> {
                history.record(HistoryDirection.TO_PHONE, HistoryKind.FILE, HistoryFile(event.saved.name, event.bytes).body())
                notifier.stored(event.file, event.saved, event.bytes)
                state = state.copy(received = state.received + 1)
                fileEnded("받은 파일은 다운로드 › ClipboardBridge에 있어요.")
            }
            is FileInbox.Event.Stopped -> fileEnded(when (event.reason) {
                FileInbox.Reason.CANCELLED -> "Mac에서 파일 보내기를 멈췄어요."
                FileInbox.Reason.LOST -> "연결이 끊겨 파일을 다 받지 못했어요."
                FileInbox.Reason.NOT_SAVED -> "파일을 저장하지 못했어요. 휴대폰의 저장 공간을 확인해 주세요."
            })
        }
    }
    private fun fileEnded(message: String) {
        receiving = false; releaseAwake()
        state = state.copy(incomingFile = null, incomingFileProgress = 0f, fileStatus = message)
    }
    fun hasLanPermission() = lan.hasPermission()
    fun retryLan() { if (state.receiverRunning) lan.start() }
    private fun publishLanOffer() {
        val offer = currentLanOffer ?: return
        val current = session ?: return
        if (!current.authenticated || current.waitingForOffer || sentLanToken?.contentEquals(offer.token) == true) return
        try { process(current.sendLanOffer(offer, now())); sentLanToken = offer.token.copyOf() }
        catch (_: Exception) { protocolFailure() }
    }
    private var session: SecureSession? = null
    private var outbox = SecureOutbox()
    private var inFlight: SecureOutbox.Item? = null
    private var inFlightSince = 0L
    private var phaseDeadline: Long? = null
    private var receiverRegistered = false
    private var tick: Runnable? = null
    private var writeRequests = 0
    private var writeResponses = 0
    private var notificationCompletions = 0


    fun hasPermissions(): Boolean = requiredPermissions().all {
        ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
    }
    fun requiredPermissions(): Array<String> = if (Build.VERSION.SDK_INT >= 31) arrayOf(
        Manifest.permission.BLUETOOTH_ADVERTISE, Manifest.permission.BLUETOOTH_CONNECT
    ) else emptyArray()
    fun isBluetoothEnabled(): Boolean = try {
        hasPermissions() && bluetooth?.adapter?.isEnabled == true
    } catch (_: SecurityException) { false }
    fun showMessage(message: String) { state = state.copy(status = message) }
    fun setReceiverRunning(running: Boolean) {
        if (state.receiverRunning != running) state = state.copy(receiverRunning = running)
        if (running) lan.start() else {
            lan.stop(); incomingClipboard.clear(); incomingViaLan = false
            state = state.copy(receivedBytes = 0)
        }
    }
    fun setUiFocused(focused: Boolean) { uiFocused = focused }
    fun setAutomaticCopy(enabled: Boolean) {
        preferences.edit { putBoolean("automaticCopy", enabled) }
        incomingClipboard.disableAutomatic() // Never retroactively apply an old receipt.
        state = state.copy(automaticCopy = enabled, copyStatus = if (enabled)
            "자동 복사를 켰어요. 다음에 받는 내용부터 적용돼요." else "자동 복사를 껐어요.")
    }

    fun start() {
        if (state.active) return
        state = state.copy(failure = ReceiverFailure.NONE)
        loadPairing()
        if (secret == null) { showMessage("먼저 QR로 Mac과 연결해 주세요."); return }
        if (!hasPermissions()) {
            showMessage("‘근처 기기’ 권한을 허용한 뒤 ‘연결 시작’을 눌러 주세요.")
            return
        }
        safe {
            val adapter = bluetooth?.adapter
            if (!context.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE) || adapter == null) {
                showMessage("이 휴대폰은 저전력 블루투스를 지원하지 않아 연결할 수 없어요.")
                return@safe
            }
            if (!adapter.isEnabled) {
                showMessage("블루투스를 켠 뒤 ‘연결 시작’을 눌러 주세요.")
                return@safe
            }
            val available = adapter.bluetoothLeAdvertiser
            if (!adapter.isMultipleAdvertisementSupported || available == null) {
                showMessage("Mac이 이 휴대폰을 찾을 수 없는 상태예요. 블루투스를 껐다 켠 뒤 다시 시도해 주세요.")
                return@safe
            }
            generation++
            val epoch = generation
            session = null
            outbox = SecureOutbox()
            writeRequests = 0; writeResponses = 0; notificationCompletions = 0
            state = state.copy(status = "연결을 준비하고 있어요.", active = true, hasPairing = true,
                failure = ReceiverFailure.NONE, ready = false, authenticated = false, waiting = state.phoneSending)
            advertiser = available
            phaseDeadline = now() + 10000
            ContextCompat.registerReceiver(context, adapterReceiver,
                IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED),
                ContextCompat.RECEIVER_EXPORTED)
            receiverRegistered = true
            server = bluetooth.openGattServer(context, callbacks(epoch))
            val host = server ?: return@safe stop("블루투스 연결을 준비하지 못했어요(GATT 서버).", ReceiverFailure.RETRY)
            val service = BluetoothGattService(BleProtocol.SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY)
            val rx = BluetoothGattCharacteristic(BleProtocol.RX,
                BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
                BluetoothGattCharacteristic.PERMISSION_WRITE)
            tx = BluetoothGattCharacteristic(BleProtocol.TX, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0).also {
                it.addDescriptor(BluetoothGattDescriptor(BleProtocol.CCCD,
                    BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE))
            }
            service.addCharacteristic(rx)
            service.addCharacteristic(tx)
            if (!host.addService(service)) return@safe stop("블루투스 연결을 준비하지 못했어요(GATT 서비스 요청).", ReceiverFailure.RETRY)
            startTicker(epoch)
        }
    }

    fun stop(reason: String = "연결을 껐어요. ‘연결 시작’을 누르면 다시 연결돼요.", failure: ReceiverFailure = ReceiverFailure.NONE) {
        // Fixed application status only, never clipboard or cryptographic material.
        Log.i("ClipboardBridgeBLE", "Receiver stopped: $reason")
        generation++
        tick?.let(main::removeCallbacks)
        tick = null
        if (receiverRegistered) {
            context.unregisterReceiver(adapterReceiver)
            receiverRegistered = false
        }
        val oldServer = server
        server = null
        try { advertiseCallback?.let { advertiser?.stopAdvertising(it) } }
        catch (_: SecurityException) { /* Permissions may have been revoked. */ }
        try { peer?.let { oldServer?.cancelConnection(it) } } catch (_: SecurityException) { }
        try { oldServer?.close() } catch (_: SecurityException) { }
        advertiser = null
        advertiseCallback = null
        peerGate = GattPeerGate()
        tx = null
        subscribed = false
        phaseDeadline = null
        outbox = SecureOutbox()
        inFlight = null
        session = null
        pendingHistoryText = null
        sentLanToken = null
        if (!lan.connected || !incomingViaLan) incomingClipboard.clear()
        state = state.copy(status = reason + if (failure == ReceiverFailure.RETRY) " 자동으로 다시 시도할게요." else "", failure = failure, active = false, ready = false, authenticated = false, waiting = state.phoneSending, receivedBytes = if (lan.connected && incomingViaLan) state.receivedBytes else 0, incomingImageProgress = null, progress = 0f,
            copyStatus = if (lan.connected && incomingViaLan) state.copyStatus else "연결이 끊겨 받은 내용을 비웠어요. 공유 기록에서 다시 찾을 수 있어요.",
            delivery = if (state.waiting) "연결이 끊겨 보내지 못했어요." else state.delivery)
    }

    fun loadPairing() {
        if (credentialsLoaded) return
        credentialsLoaded = true
        try {
            secret = pairingStore.load()
            state = state.copy(hasPairing = secret != null, status = if (secret == null)
                "Mac 앱에 표시된 QR을 스캔하면 바로 연결돼요." else "‘연결 시작’을 누르면 Mac과 연결돼요.")
        } catch (_: Exception) { showMessage("저장된 연결 정보를 불러오지 못했어요. QR로 다시 연결해 주세요.") }
    }
    fun generatePairing() {
        lan.stop()
        stop()
        try {
            val value = SecureProtocol.randomBytes(16)
            pairingStore.save(value)
            secret = value; credentialsLoaded = true
            state = state.copy(hasPairing = true, status = "새 연결 코드를 만들었어요. 이 코드를 Mac에 입력해 주세요.")
        } catch (_: Exception) { showMessage("연결 정보를 안전하게 저장하지 못했어요. 다시 시도해 주세요.") }
    }
    /**
     * Stores the code scanned from the Mac's QR. A running receiver switches over in place: stopping its service here
     * and starting it again would race the pending foreground start. A failed save keeps the previous code.
     */
    fun adoptPairing(value: ByteArray): Boolean {
        val running = state.receiverRunning
        lan.stop()
        stop()
        val saved = try {
            pairingStore.save(value)
            secret = value; credentialsLoaded = true
            state = state.copy(hasPairing = true, status = "QR을 확인했어요. Mac과 연결하고 있어요.")
            true
        } catch (_: Exception) { showMessage("연결 정보를 안전하게 저장하지 못했어요. 다시 시도해 주세요."); false }
        if (running) {
            lan.start()
            if (isBluetoothEnabled()) start()
            else stop("블루투스가 꺼졌어요. 켜면 다시 연결할게요.", ReceiverFailure.WAIT_FOR_BLUETOOTH)
        }
        return saved
    }
    fun pairingCode(): String = secret?.let(SecureProtocol::formatSecret) ?: ""
    fun forgetPairing() {
        lan.stop()
        stop()
        try {
            pairingStore.clear(); secret = null
            state = state.copy(hasPairing = false, status = "연결 코드를 삭제했어요.")
        } catch (_: Exception) { showMessage("연결 코드를 삭제하지 못했어요. 다시 시도해 주세요.") }
    }
    fun sendClipboard() {
        if ((!state.authenticated && !state.lanConnected) || state.waiting) return
        if (!uiFocused) { state = state.copy(delivery = "앱 화면에서 보내기 버튼을 눌러 주세요."); return }
        try {
            val clipboard = context.getSystemService(ClipboardManager::class.java)
            val text = clipboard.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString()
            if (text == null) { state = state.copy(delivery = "복사해 둔 텍스트가 없어요."); return }
            sendText(text)
        } catch (_: SecurityException) { state = state.copy(delivery = "복사한 내용을 읽지 못했어요. 앱을 연 채로 다시 눌러 주세요.") }
    }
    /** Fixed-fixture integration tests call this without accessing an OS clipboard. */
    fun sendText(text: String) {
        if (state.lanConnected) {
            val bytes = try { SecureProtocol.textBytes(text) } catch (_: Exception) {
                state = state.copy(delivery = "텍스트는 한 번에 64KB(한글 약 2만 자)까지 보낼 수 있어요."); return
            }
            sendPhoneItem(LanProtocol.PHONE_TEXT, bytes); return
        }
        val current = session ?: return
        if (!state.authenticated || state.waiting) return
        try { SecureProtocol.textBytes(text) }
        catch (_: IllegalArgumentException) {
            state = state.copy(delivery = "텍스트는 한 번에 64KB(한글 약 2만 자)까지 보낼 수 있어요."); return
        }
        safe {
            try {
                val events = current.sendText(text, now())
                pendingHistoryText = text
                state = state.copy(sent = state.sent + 1, waiting = true, progress = 0f, delivery = "텍스트를 보내고 있어요.")
                process(events)
            } catch (_: Exception) { protocolFailure() }
        }
    }
    fun sendPhoneImage(image: ClipboardImage) {
        if (!state.lanConnected) { state = state.copy(delivery = "이미지는 고속 연결됐을 때 보낼 수 있어요. Mac과 같은 Wi-Fi에 연결해 주세요."); return }
        sendPhoneItem(LanProtocol.PHONE_IMAGE, image.bytes)
    }
    val supportsPhotoGroups: Boolean get() = lan.supportsPhotoGroups
    val supportsFiles: Boolean get() = lan.supportsFiles
    val featuresSettled: Boolean get() = lan.featuresSettled
    private var sharing = false
    /** Keeps the processor on while the screen is off. Ends by itself when nothing arrives for a minute. */
    private val awake by lazy {
        context.getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ClipboardBridge:share")
            .apply { setReferenceCounted(false) }
    }
    fun keepAwake() { if (sharing || receiving) awake.acquire(60_000) }
    private fun releaseAwake() { if (!sharing && !receiving && awake.isHeld) awake.release() }
    /** Reserves the link until [endShare], so nothing else is sent between items that belong together. */
    fun beginShare(): Boolean {
        if (!state.lanConnected || state.waiting) return false
        sharing = true; keepAwake()
        state = state.copy(phoneSending = true, waiting = true, progress = 0f, delivery = "보낼 준비를 하고 있어요.")
        return true
    }
    /** The callback gets the Mac's copy status, or null when the photo did not arrive. */
    fun sendPhoto(image: ClipboardImage, group: ShareGroup?, completion: (Int?) -> Unit): Boolean {
        if (!sharing || !state.lanConnected) return false
        val accepted = lan.sendPhone(LanProtocol.PHONE_IMAGE, image.bytes, group) { result ->
            result.fold(onSuccess = { delivery ->
                history.record(HistoryDirection.TO_MAC, HistoryKind.IMAGE, image.bytes)
                state = state.copy(delivered = state.delivered + 1)
                history.afterBacklog { completion(delivery.status) }
            }, onFailure = { completion(null) })
        }
        if (accepted) state = state.copy(sent = state.sent + 1)
        return accepted
    }
    /** One step of a [FileUpload]. The callback gets the Mac's status, or null when the link was lost. */
    fun sendFilePart(kind: Int, part: FileUpload.Part, completion: (Int?) -> Unit): Boolean {
        if (!sharing || !state.lanConnected) return false
        return lan.sendPhone(kind, part.bytes, digest = part.digest) { result -> completion(result.getOrNull()?.status) }
    }
    /** The history keeps only the name and the size, never the contents. */
    fun recordFile(name: String, size: Long) {
        history.record(HistoryDirection.TO_MAC, HistoryKind.FILE, HistoryFile(name, size).body())
        state = state.copy(sent = state.sent + 1, delivered = state.delivered + 1)
    }
    fun shareProgress(progress: Float, message: String) {
        if (!sharing) return
        keepAwake(); state = state.copy(progress = progress, delivery = message)
    }
    fun endShare(message: String) {
        if (!sharing) return
        sharing = false; releaseAwake()
        state = state.copy(phoneSending = false, waiting = session?.waitingForContent == true, delivery = message)
    }
    private fun sendPhoneItem(kind: Int, bytes: ByteArray) {
        if (state.waiting) return
        val accepted = lan.sendPhone(kind, bytes) { result ->
            state = state.copy(phoneSending = false, waiting = session?.waitingForContent == true)
            result.fold(onSuccess = { delivery ->
                history.record(HistoryDirection.TO_MAC, if (kind == LanProtocol.PHONE_IMAGE) HistoryKind.IMAGE else HistoryKind.TEXT, bytes)
                val copy = when (delivery.status) { 1 -> "Mac에 복사됐어요"; 2 -> "Mac에 도착했어요. 곧 복사돼요"; 3 -> "Mac에 도착했지만 복사하지 못했어요"; else -> "Mac에 도착했어요. Mac에서 ‘받은 내용 복사’를 눌러 주세요" }
                state = state.copy(delivered = state.delivered + 1, progress = 1f,
                    delivery = "$copy · ${sizeText(bytes.size)} · ${durationText(delivery.milliseconds)}")
            }, onFailure = { state = state.copy(delivery = "보내지 못했어요. 연결을 확인하고 다시 보내 주세요.") })
        }
        if (accepted) state = state.copy(sent = state.sent + 1, phoneSending = true, waiting = true, progress = 0f, delivery = "Mac으로 보내고 있어요 · ${sizeText(bytes.size)}")
        else state = state.copy(delivery = "아직 고속 연결되지 않았어요. 잠시 뒤 다시 보내 주세요.")
    }
    fun copyReceived() {
        if (!state.authenticated && !state.lanConnected) return
        val item = incomingClipboard.item ?: return
        writeClipboard(item, automatic = false)
    }
    fun copyHistory(id: UUID) {
        if (!uiFocused) return
        history.read(id) { record ->
            if (!uiFocused) return@read
            try {
                val item = if (record.kind == HistoryKind.TEXT) IncomingClipboard.Item.Text(SecureProtocol.strictText(record.payload))
                else {
                    val image = ClipboardImage(record.payload, forLan = true)
                    val file = imageFiles.store(image.bytes, image.format.extension)
                    val uri = FileProvider.getUriForFile(context, "${context.packageName}.clipboard-images", file)
                    IncomingClipboard.Item.Image(uri.toString(), image.width, image.height, image.bytes.size)
                }
                writeClipboard(item, automatic = false)
            } catch (_: Exception) { state = state.copy(copyStatus = "기록을 복사하지 못했어요.") }
        }
    }
    fun resendHistory(id: UUID) {
        if (!uiFocused || (!state.authenticated && !state.lanConnected) || state.waiting) return
        history.read(id) { record ->
            if (!uiFocused) return@read
            when (record.kind) {
                HistoryKind.TEXT -> sendText(SecureProtocol.strictText(record.payload))
                HistoryKind.IMAGE -> sendPhoneImage(ClipboardImage(record.payload, forLan = true))
                HistoryKind.FILE -> Unit // Only the name was kept.
            }
        }
    }
    fun onUserUnlocked() { applyAutomaticCopy() }
    private fun applyAutomaticCopy(): Int {
        val item = incomingClipboard.pendingItem(state.automaticCopy, state.authenticated || state.lanConnected, unlocked = true) ?: return 0
        if (context.getSystemService(KeyguardManager::class.java)?.isDeviceLocked != false) {
            state = state.copy(copyStatus = "새 내용을 받았어요. 잠금을 풀면 자동으로 복사돼요.")
            return 2
        }
        return if (writeClipboard(item, automatic = true)) 1 else 3
    }
    private fun writeClipboard(item: IncomingClipboard.Item, automatic: Boolean): Boolean {
        return try {
            val clip = when (item) {
                is IncomingClipboard.Item.Text -> ClipData.newPlainText("ClipboardBridge", item.value)
                is IncomingClipboard.Item.Image -> ClipData.newUri(context.contentResolver, "ClipboardBridge", Uri.parse(item.uri))
            }
            if (Build.VERSION.SDK_INT >= 33) clip.description.extras = PersistableBundle().apply {
                putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
            }
            context.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
            incomingClipboard.copied()
            state = state.copy(copyStatus = if (automatic) "받은 내용을 복사했어요. 바로 붙여넣으세요."
                else "복사했어요. 원하는 앱에 붙여넣으세요.")
            true
        } catch (_: RuntimeException) {
            state = state.copy(copyStatus = "받았지만 자동으로 복사하지 못했어요. ‘받은 내용 복사’를 눌러 주세요.")
            false
        }
    }
    private fun receiveLan(kind: Int, bytes: ByteArray): Int {
        check(state.receiverRunning && state.lanConnected && lan.hasPermission())
        return when (kind) {
            LanProtocol.IMAGE -> acceptImage(ClipboardImage(bytes, forLan = true), viaLan = true)
            LanProtocol.TEXT -> {
                val text = SecureProtocol.strictText(bytes)
                incomingViaLan = true
                incomingClipboard.receive(text, state.automaticCopy)
                state = state.copy(received = state.received + 1, receivedBytes = bytes.size, receivedKind = "텍스트")
                val result = applyAutomaticCopy()
                history.record(HistoryDirection.TO_PHONE, HistoryKind.TEXT, bytes)
                result
            }
            else -> throw IllegalArgumentException("Unsupported LAN content")
        }
    }
    private fun acceptImage(image: ClipboardImage, viaLan: Boolean): Int {
        val bitmap = BitmapFactory.decodeByteArray(image.bytes, 0, image.bytes.size,
            BitmapFactory.Options().apply { inPreferredConfig = android.graphics.Bitmap.Config.ARGB_8888 })
            ?: throw IllegalArgumentException("Invalid image")
        try { require(bitmap.width == image.width && bitmap.height == image.height) }
        finally { bitmap.recycle() }
        val file = imageFiles.store(image.bytes, image.format.extension)
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.clipboard-images", file)
        incomingViaLan = viaLan
        incomingClipboard.receive(IncomingClipboard.Item.Image(uri.toString(), image.width, image.height, image.bytes.size), state.automaticCopy)
        state = state.copy(received = state.received + 1, receivedBytes = image.bytes.size,
            receivedKind = "이미지 ${image.width}×${image.height}")
        val result = applyAutomaticCopy()
        history.record(HistoryDirection.TO_PHONE, HistoryKind.IMAGE, image.bytes)
        return result
    }

    private val adapterReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == BluetoothAdapter.ACTION_STATE_CHANGED &&
                intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR) != BluetoothAdapter.STATE_ON) {
                stop("블루투스가 꺼졌어요. 켜면 다시 연결할게요.", ReceiverFailure.WAIT_FOR_BLUETOOTH)
            }
        }
    }

    private fun callbacks(epoch: Int) = object : BluetoothGattServerCallback() {
        override fun onServiceAdded(status: Int, service: BluetoothGattService) = post(epoch) {
            service.characteristics.forEach { characteristic ->
                diagnostic("GATT characteristic uuid=${characteristic.uuid} handle=${characteristic.instanceId} properties=${characteristic.properties}")
            }
            if (status != BluetoothGatt.GATT_SUCCESS) stop("블루투스 연결을 준비하지 못했어요(GATT 서비스 $status).", ReceiverFailure.RETRY)
            else if (service.uuid == BleProtocol.SERVICE) startAdvertising(epoch)
        }
        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) = post(epoch) {
            // Android reports pre-existing links from unrelated GATT users here.
            // Do not claim a peer, stop advertising or cancel other links on this event.
            if (newState == BluetoothProfile.STATE_DISCONNECTED && peerGate.linkStateChanged(device, false)) {
                reopenAfterPeerDisconnect()
            } else if (device == peer && status != BluetoothGatt.GATT_SUCCESS) {
                stop("블루투스 연결에 문제가 생겼어요(오류 $status).", ReceiverFailure.RETRY)
            }
        }
        override fun onCharacteristicWriteRequest(device: BluetoothDevice, requestId: Int,
            characteristic: BluetoothGattCharacteristic, preparedWrite: Boolean,
            responseNeeded: Boolean, offset: Int, value: ByteArray) {
            val bytes = value.copyOf()
            post(epoch) {
                writeRequests++
                diagnostic("RX request id=$requestId response=$responseNeeded prepared=$preparedWrite offset=$offset bytes=${bytes.size}")
                var result = BluetoothGatt.GATT_SUCCESS
                var frame: SecureProtocol.Packet? = null
                if (device != peer || !subscribed || characteristic.uuid != BleProtocol.RX) {
                    result = BluetoothGatt.GATT_WRITE_NOT_PERMITTED
                } else if (preparedWrite) result = BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED
                else if (offset != 0) result = BluetoothGatt.GATT_INVALID_OFFSET
                else {
                    frame = try { SecureProtocol.decode(bytes) } catch (_: IllegalArgumentException) { null }
                    if (frame == null) result = BluetoothGatt.GATT_INVALID_ATTRIBUTE_LENGTH
                    else if (!SecureProtocol.permitsWrite(frame.type, responseNeeded, session?.authenticated == true)) {
                        result = BluetoothGatt.GATT_WRITE_NOT_PERMITTED
                    }
                }
                if (responseNeeded && !respond(device, requestId, result, offset)) return@post
                if (result == BluetoothGatt.GATT_SUCCESS) receive(checkNotNull(frame))
                else if (!responseNeeded && device == peer && subscribed) protocolFailure()
                else if (bytes.firstOrNull() != 2.toByte()) showMessage("두 앱의 버전이 맞지 않아요. Mac과 휴대폰 앱을 모두 업데이트해 주세요.")
            }
        }
        override fun onDescriptorReadRequest(device: BluetoothDevice, requestId: Int,
            offset: Int, descriptor: BluetoothGattDescriptor) = post(epoch) {
            val valid = peerGate.canAccess(device) && isTxCccd(descriptor)
            val status = if (!valid) BluetoothGatt.GATT_READ_NOT_PERMITTED
                else if (offset !in 0..2) BluetoothGatt.GATT_INVALID_OFFSET else BluetoothGatt.GATT_SUCCESS
            val bytes = if (status == BluetoothGatt.GATT_SUCCESS)
                byteArrayOf(if (subscribed) 1 else 0, 0).copyOfRange(offset, 2) else null
            respond(device, requestId, status, offset, bytes)
        }
        override fun onDescriptorWriteRequest(device: BluetoothDevice, requestId: Int,
            descriptor: BluetoothGattDescriptor, preparedWrite: Boolean,
            responseNeeded: Boolean, offset: Int, value: ByteArray) {
            val bytes = value.copyOf()
            post(epoch) {
                diagnostic("CCCD request id=$requestId selected=${device == peer} claimed=${peer != null} response=$responseNeeded")
                val status = when {
                    !peerGate.canAccess(device) || !isTxCccd(descriptor) -> BluetoothGatt.GATT_WRITE_NOT_PERMITTED
                    preparedWrite -> BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED
                    offset != 0 -> BluetoothGatt.GATT_INVALID_OFFSET
                    !bytes.contentEquals(byteArrayOf(1, 0)) && !bytes.contentEquals(byteArrayOf(0, 0)) ->
                        BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED
                    else -> BluetoothGatt.GATT_SUCCESS
                }
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    val enable = bytes[0] == 1.toByte()
                    val firstSubscription = enable && !subscribed
                    if (enable) {
                        check(peerGate.subscribe(device))
                        if (firstSubscription) {
                            // Advertising may last indefinitely. Start the fresh session and
                            // its transfer clocks only when an app peer actually subscribes.
                            session = SecureSession(checkNotNull(secret), 2)
                            phaseDeadline = now() + 30000
                        }
                        subscribed = true
                        advertiseCallback?.let { advertiser?.stopAdvertising(it) }
                    }
                    if (responseNeeded && !respond(device, requestId, status, offset)) return@post
                    if (!enable && subscribed) reopenAfterPeerDisconnect()
                    else {
                        state = state.copy(ready = enable, status = if (state.authenticated) "Mac과 안전하게 연결됐어요."
                            else if (enable) "내 Mac이 맞는지 확인하고 있어요." else "Mac의 응답을 기다리고 있어요.")
                        if (firstSubscription) process(checkNotNull(session).start()) else pump()
                    }
                } else if (responseNeeded) respond(device, requestId, status, offset)
            }
        }
        override fun onCharacteristicReadRequest(device: BluetoothDevice, requestId: Int,
            offset: Int, characteristic: BluetoothGattCharacteristic) = post(epoch) {
            diagnostic("Read request=$requestId characteristic=${characteristic.uuid}")
            respond(device, requestId, BluetoothGatt.GATT_READ_NOT_PERMITTED, offset)
        }
        override fun onExecuteWrite(device: BluetoothDevice, requestId: Int, execute: Boolean) = post(epoch) {
            respond(device, requestId, BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED, 0)
        }
        override fun onNotificationSent(device: BluetoothDevice, status: Int) = post(epoch) {
            if (device != peer) return@post
            val frame = inFlight ?: return@post
            notificationCompletions++
            diagnostic("TX complete id=${frame.id} final=${frame.final} status=$status")
            inFlight = null
            if (status != BluetoothGatt.GATT_SUCCESS) stop("Mac으로 보내지 못했어요(알림 오류 $status).", ReceiverFailure.RETRY)
            else { if (frame.final) session?.transportCompleted(frame.id, now()); pump() }
        }
    }

    private fun startAdvertising(epoch: Int) {
        val callback = object : AdvertiseCallback() {
            override fun onStartSuccess(settingsInEffect: AdvertiseSettings) = post(epoch) {
                if (peer == null) {
                    phaseDeadline = null
                    state = state.copy(status = "Mac을 찾고 있어요. 가까이 두면 자동으로 연결돼요.")
                }
            }
            override fun onStartFailure(errorCode: Int) = post(epoch) { stop("Mac이 찾을 수 있게 준비하지 못했어요(블루투스 광고 오류 $errorCode).", ReceiverFailure.RETRY) }
        }
        advertiseCallback = callback
        advertiser?.startAdvertising(AdvertiseSettings.Builder().setConnectable(true)
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM).build(),
            AdvertiseData.Builder().addServiceUuid(ParcelUuid(BleProtocol.SERVICE))
                .setIncludeDeviceName(false).setIncludeTxPowerLevel(false).build(), callback)
            ?: stop("Mac이 찾을 수 있게 준비하지 못했어요(블루투스 광고 없음).", ReceiverFailure.RETRY)
    }

    private fun receive(packet: SecureProtocol.Packet) {
        try {
            val current = checkNotNull(session)
            process(current.receive(packet, now()))
            if (packet.type != SecureProtocol.IMAGE_PART || now() >= nextImageProgress) {
                nextImageProgress = now() + 250
                state = state.copy(incomingImageProgress = current.incomingImageProgress)
            }
        }
        catch (_: Exception) { protocolFailure() }
    }
    private fun reopenAfterPeerDisconnect() {
        // Preserve the registered attribute database on ordinary disconnect/CCCD disable.
        // Rebuilding it can itself trigger another Service Changed event on reconnect.
        // An outstanding notification needs a new server epoch to isolate its late callback.
        if (server == null || tx == null || inFlight != null) {
            stop("연결이 끊겼어요.", ReceiverFailure.RETRY)
            return
        }
        peerGate = GattPeerGate()
        subscribed = false; session = null; outbox = SecureOutbox(); phaseDeadline = null
        pendingHistoryText = null
        sentLanToken = null
        if (!lan.connected || !incomingViaLan) incomingClipboard.clear()
        state = state.copy(ready = false, authenticated = false, waiting = state.phoneSending,
            receivedBytes = if (lan.connected && incomingViaLan) state.receivedBytes else 0, incomingImageProgress = null, progress = 0f,
            copyStatus = if (lan.connected && incomingViaLan) state.copyStatus else "다시 연결되면 새로 받는 내용부터 복사할 수 있어요.",
            delivery = if (state.waiting) "연결이 끊겨 보내지 못했어요." else state.delivery,
            status = "연결이 끊겼어요. 다시 연결되기를 기다리고 있어요.")
        startAdvertising(generation)
    }
    private fun protocolFailure() {
        stop(if (state.authenticated) "안전하게 주고받지 못해 연결을 끊었어요."
            else "내 Mac인지 확인하지 못했어요. 계속되면 QR로 다시 연결해 주세요.", ReceiverFailure.RETRY)
    }
    private fun process(events: List<SecureSession.Event>) {
        for (event in events) when (event) {
            is SecureSession.Event.Send -> outbox.add(event.message, now())
            SecureSession.Event.Authenticated -> {
                phaseDeadline = null
                state = state.copy(authenticated = true, status = "Mac과 안전하게 연결됐어요.")
            }
            is SecureSession.Event.Text -> {
                incomingViaLan = false
                incomingClipboard.receive(event.text, state.automaticCopy)
                state = state.copy(received = state.received + 1, receivedBytes = event.text.toByteArray(Charsets.UTF_8).size, receivedKind = "텍스트")
                applyAutomaticCopy()
                history.record(HistoryDirection.TO_PHONE, HistoryKind.TEXT, event.text.toByteArray(Charsets.UTF_8))
            }
            is SecureSession.Event.Image -> { acceptImage(event.image, viaLan = false) }
            is SecureSession.Event.Offer -> throw IllegalArgumentException("Wrong offer direction")
            is SecureSession.Event.Delivered -> {
                pendingHistoryText?.let { history.record(HistoryDirection.TO_MAC, HistoryKind.TEXT, it.toByteArray(Charsets.UTF_8)) }
                pendingHistoryText = null
                state = state.copy(delivered = state.delivered + 1, progress = 1f, delivery = "Mac에 도착했어요 · ${sizeText(event.bytes)}")
            }
        }
        state = state.copy(waiting = session?.waitingForContent == true || state.phoneSending)
        pump()
    }
    @Suppress("DEPRECATION")
    private fun pump() {
        if (!subscribed || inFlight != null || !state.active) return
        val current = session ?: return
        val device = peer ?: return
        val characteristic = tx ?: return
        val host = server ?: return
        val item = outbox.next(current) ?: return
        if (now() - item.created >= 600000) return protocolFailure()
        inFlight = item; inFlightSince = now()
        if (item.kind == SecureProtocol.TEXT) state = state.copy(progress = item.index.toFloat() / item.total)
        val success = if (Build.VERSION.SDK_INT >= 33) {
            host.notifyCharacteristicChanged(device, characteristic, false, item.bytes) == BluetoothStatusCodes.SUCCESS
        } else {
            characteristic.value = item.bytes
            host.notifyCharacteristicChanged(device, characteristic, false)
        }
        if (!success) stop("Mac으로 보내지 못했어요(알림 요청).", ReceiverFailure.RETRY)
    }
    private fun respond(device: BluetoothDevice, id: Int, status: Int, offset: Int, bytes: ByteArray? = null): Boolean {
        val success = server?.sendResponse(device, id, status, offset, bytes) == true
        if (success) writeResponses++
        diagnostic("GATT response request=$id status=$status accepted=$success")
        if (!success) stop("Mac에 응답하지 못했어요(GATT 응답).", ReceiverFailure.RETRY)
        return success
    }
    private fun startTicker(epoch: Int) {
        val task = object : Runnable {
            override fun run() {
                if (epoch != generation || !state.active) return
                safe {
                    val time = now()
                    if (phaseDeadline?.let { time >= it } == true) stop("블루투스 연결 준비가 너무 오래 걸렸어요.", ReceiverFailure.RETRY)
                    else if (inFlight?.let { time - inFlightSince >= 10000 || time - it.created >= 600000 } == true) stop("Mac의 응답이 너무 늦어 연결을 끊었어요.", ReceiverFailure.RETRY)
                    else try { session?.let { process(it.poll(time)) }; publishLanOffer() }
                    catch (_: Exception) { protocolFailure() }
                }
                if (epoch == generation && state.active) main.postDelayed(this,
                    if (inFlight != null || state.waiting || phaseDeadline != null) 100 else 1000)
            }
        }
        tick = task
        main.postDelayed(task, 100)
    }
    private fun post(epoch: Int, work: () -> Unit) {
        main.post { if (epoch == generation && state.active) safe(work) }
    }
    private fun safe(work: () -> Unit) {
        if (!hasPermissions()) {
            stop("‘근처 기기’ 권한이 필요해요. 휴대폰의 앱 설정에서 허용한 뒤 ‘연결 시작’을 눌러 주세요.")
            return
        }
        try { work() }
        catch (_: SecurityException) { stop("‘근처 기기’ 권한이 바뀌었어요. 휴대폰의 앱 설정에서 확인해 주세요.") }
        catch (_: IllegalStateException) { stop("블루투스 상태가 바뀌었어요.",
            if (isBluetoothEnabled()) ReceiverFailure.RETRY else ReceiverFailure.WAIT_FOR_BLUETOOTH) }
    }
    private fun now() = SystemClock.elapsedRealtime()

    private fun isTxCccd(descriptor: BluetoothGattDescriptor): Boolean =
        descriptor.uuid == BleProtocol.CCCD && descriptor.characteristic.uuid == BleProtocol.TX &&
            descriptor.characteristic.service?.uuid == BleProtocol.SERVICE

    private fun diagnostic(event: String) {
        // Protocol metadata only: never emit message bytes, text, device addresses or secrets.
        // Rate-limit metadata too: image frames must not flood logs/Compose updates.
        val time = now()
        if (time - lastDiagnostic < 500) return
        lastDiagnostic = time
        Log.i("ClipboardBridgeBLE", event)
        state = state.copy(diagnostic = "쓰기 요청 $writeRequests · GATT 응답 $writeResponses · 알림 완료 $notificationCompletions")
    }
}
