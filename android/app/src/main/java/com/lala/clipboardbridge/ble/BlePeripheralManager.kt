package com.lala.clipboardbridge.ble

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.le.*
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import com.lala.clipboardbridge.protocol.BleProtocol
import com.lala.clipboardbridge.protocol.HelloSession
import com.lala.clipboardbridge.protocol.GattPeerGate

data class PeripheralState(
    val status: String = "서버를 시작해 주세요.",
    val active: Boolean = false,
    val ready: Boolean = false,
    val waiting: Boolean = false,
    val sent: Int = 0,
    val delivered: Int = 0,
    val received: Int = 0,
    val lastReceived: String = "—",
    val delivery: String = "—",
    val diagnostic: String = "쓰기 요청 0 · 응답 0 · 알림 완료 0"
)

/** All state and BLE operations are confined to the main looper. */
@SuppressLint("MissingPermission") // Entry points and callbacks check runtime grants.
class BlePeripheralManager(private val context: Context) {
    var state by mutableStateOf(PeripheralState())
        private set
    private val main = Handler(Looper.getMainLooper())
    private val bluetooth = context.getSystemService(BluetoothManager::class.java)
    private var server: BluetoothGattServer? = null
    private var advertiser: BluetoothLeAdvertiser? = null
    private var advertiseCallback: AdvertiseCallback? = null
    private var peerGate = GattPeerGate<BluetoothDevice>()
    private val peer: BluetoothDevice? get() = peerGate.peer
    private var tx: BluetoothGattCharacteristic? = null
    private var subscribed = false
    private var initialHelloSent = false
    private var generation = 0
    private var session = newSession()
    private val queue = ArrayDeque<BleProtocol.Frame>()
    private var inFlight: BleProtocol.Frame? = null
    private var inFlightSince = 0L
    private var phaseDeadline: Long? = null
    private var receiverRegistered = false
    private var tick: Runnable? = null
    private var writeRequests = 0
    private var writeResponses = 0
    private var notificationCompletions = 0

    private fun newSession() = HelloSession(BleProtocol.ANDROID_HELLO, BleProtocol.MAC_HELLO)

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

    fun start() {
        if (state.active) return
        if (!hasPermissions()) {
            showMessage("근처 기기 권한을 허용한 뒤 다시 시작해 주세요.")
            return
        }
        safe {
            val adapter = bluetooth?.adapter
            if (!context.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE) || adapter == null) {
                showMessage("이 기기는 BLE를 지원하지 않습니다.")
                return@safe
            }
            if (!adapter.isEnabled) {
                showMessage("Bluetooth를 켠 뒤 다시 시작해 주세요.")
                return@safe
            }
            val available = adapter.bluetoothLeAdvertiser
            if (!adapter.isMultipleAdvertisementSupported || available == null) {
                showMessage("이 기기에서 BLE 광고를 사용할 수 없습니다.")
                return@safe
            }
            generation++
            val epoch = generation
            session = newSession()
            writeRequests = 0; writeResponses = 0; notificationCompletions = 0
            state = PeripheralState(status = "GATT 서비스 등록 중", active = true)
            advertiser = available
            phaseDeadline = now() + 10000
            ContextCompat.registerReceiver(context, adapterReceiver,
                IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED), ContextCompat.RECEIVER_EXPORTED)
            receiverRegistered = true
            server = bluetooth.openGattServer(context, callbacks(epoch))
            val host = server ?: return@safe stop("GATT 서버를 열지 못했습니다.")
            val service = BluetoothGattService(BleProtocol.SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY)
            val rx = BluetoothGattCharacteristic(BleProtocol.RX,
                BluetoothGattCharacteristic.PROPERTY_WRITE, BluetoothGattCharacteristic.PERMISSION_WRITE)
            tx = BluetoothGattCharacteristic(BleProtocol.TX, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0).also {
                it.addDescriptor(BluetoothGattDescriptor(BleProtocol.CCCD,
                    BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE))
            }
            service.addCharacteristic(rx)
            service.addCharacteristic(tx)
            if (!host.addService(service)) return@safe stop("GATT 서비스 등록 요청 실패")
            startTicker(epoch)
        }
    }

    fun stop(reason: String = "중지됨 — 서버를 다시 시작할 수 있습니다.") {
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
        initialHelloSent = false
        phaseDeadline = null
        queue.clear()
        inFlight = null
        session = newSession()
        state = state.copy(status = reason, active = false, ready = false, waiting = false,
            delivery = if (state.waiting) "전송 취소됨" else state.delivery)
    }

    fun sendHello() {
        if (!state.ready || session.isWaiting) return
        safe {
            val frame = try { session.beginHello() } catch (_: IllegalStateException) {
                stop("메시지 ID가 소진되었습니다. 다시 연결해 주세요.")
                return@safe
            }
            state = state.copy(sent = state.sent + 1, waiting = true, delivery = "ACK 대기 #${frame.id}")
            enqueue(frame)
        }
    }

    private val adapterReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == BluetoothAdapter.ACTION_STATE_CHANGED &&
                intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR) != BluetoothAdapter.STATE_ON) {
                stop("Bluetooth가 꺼졌습니다. 켠 뒤 서버를 다시 시작해 주세요.")
            }
        }
    }

    private fun callbacks(epoch: Int) = object : BluetoothGattServerCallback() {
        override fun onServiceAdded(status: Int, service: BluetoothGattService) = post(epoch) {
            service.characteristics.forEach { characteristic ->
                diagnostic("GATT characteristic uuid=${characteristic.uuid} handle=${characteristic.instanceId} properties=${characteristic.properties}")
            }
            if (status != BluetoothGatt.GATT_SUCCESS) stop("GATT 서비스 등록 실패 ($status)")
            else if (service.uuid == BleProtocol.SERVICE) startAdvertising(epoch)
        }
        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) = post(epoch) {
            // Android reports pre-existing links from unrelated GATT users here.
            // Do not claim a peer, stop advertising or cancel other links on this event.
            if (newState == BluetoothProfile.STATE_DISCONNECTED && peerGate.linkStateChanged(device, false)) {
                stop("연결이 해제되었습니다. 서버를 다시 시작해 주세요. ($status)")
            } else if (device == peer && status != BluetoothGatt.GATT_SUCCESS) {
                stop("연결 오류 ($status)")
            }
        }
        override fun onCharacteristicWriteRequest(device: BluetoothDevice, requestId: Int,
            characteristic: BluetoothGattCharacteristic, preparedWrite: Boolean,
            responseNeeded: Boolean, offset: Int, value: ByteArray) {
            Log.i("ClipboardBridgeBLE", "RX callback delivered request=$requestId")
            val bytes = value.copyOf()
            post(epoch) {
                writeRequests++
                diagnostic("RX request id=$requestId response=$responseNeeded prepared=$preparedWrite offset=$offset bytes=${bytes.size}")
                var result = BluetoothGatt.GATT_SUCCESS
                var frame: BleProtocol.Frame? = null
                if (device != peer || !subscribed || characteristic.uuid != BleProtocol.RX || !responseNeeded) {
                    result = BluetoothGatt.GATT_WRITE_NOT_PERMITTED
                } else if (preparedWrite) result = BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED
                else if (offset != 0) result = BluetoothGatt.GATT_INVALID_OFFSET
                else {
                    frame = try { BleProtocol.decode(bytes).also {
                        require(it.type != BleProtocol.Type.HELLO || it.payload == BleProtocol.MAC_HELLO)
                    } } catch (_: IllegalArgumentException) { null }
                    if (frame == null) result = BluetoothGatt.GATT_INVALID_ATTRIBUTE_LENGTH
                }
                if (responseNeeded && !respond(device, requestId, result, offset)) return@post
                if (result == BluetoothGatt.GATT_SUCCESS) receive(checkNotNull(frame))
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
                    if (enable) {
                        check(peerGate.subscribe(device))
                        subscribed = true
                        phaseDeadline = null
                        advertiseCallback?.let { advertiser?.stopAdvertising(it) }
                    }
                    if (responseNeeded && !respond(device, requestId, status, offset)) return@post
                    if (!enable && subscribed) stop("알림 구독이 해제되었습니다. 다시 연결해 주세요.")
                    else {
                        state = state.copy(ready = enable, status = if (enable) "준비됨 — Hello 송수신 가능" else "알림 구독 대기")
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
            diagnostic("TX complete type=${frame.type} id=${frame.id} status=$status")
            inFlight = null
            if (status != BluetoothGatt.GATT_SUCCESS) stop("알림 전송 실패 ($status)")
            else { session.transportCompleted(frame, now()); pump() }
        }
    }

    private fun startAdvertising(epoch: Int) {
        val callback = object : AdvertiseCallback() {
            override fun onStartSuccess(settingsInEffect: AdvertiseSettings) = post(epoch) {
                if (peer == null) {
                    phaseDeadline = null
                    state = state.copy(status = "광고 중 — Mac에서 검색하고 연결해 주세요.")
                }
            }
            override fun onStartFailure(errorCode: Int) = post(epoch) { stop("BLE 광고 시작 실패 ($errorCode)") }
        }
        advertiseCallback = callback
        advertiser?.startAdvertising(AdvertiseSettings.Builder().setConnectable(true)
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM).build(),
            AdvertiseData.Builder().addServiceUuid(ParcelUuid(BleProtocol.SERVICE))
                .setIncludeDeviceName(false).setIncludeTxPowerLevel(false).build(), callback)
            ?: stop("BLE advertiser를 사용할 수 없습니다.")
    }

    private fun receive(frame: BleProtocol.Frame) {
        when (val result = session.receive(frame)) {
            is HelloSession.Received.Hello -> {
                if (result.isNew) state = state.copy(received = state.received + 1, lastReceived = BleProtocol.MAC_HELLO)
                enqueue(result.ack)
                if (!initialHelloSent && state.active) {
                    initialHelloSent = true
                    if (state.sent == 0) sendHello()
                }
            }
            is HelloSession.Received.Delivered -> state = state.copy(waiting = false,
                delivered = state.delivered + 1, delivery = "전달 완료 ACK #${result.id}")
            HelloSession.Received.Ignored -> Unit
        }
    }

    private fun enqueue(frame: BleProtocol.Frame) {
        if (queue.size >= 32) return stop("송신 대기열이 가득 찼습니다. 다시 연결해 주세요.")
        queue.addLast(frame)
        pump()
    }
    @Suppress("DEPRECATION")
    private fun pump() {
        if (!subscribed || inFlight != null || !state.active) return
        while (queue.isNotEmpty() && !session.shouldSend(queue.first())) queue.removeFirst()
        if (queue.isEmpty()) return
        val device = peer ?: return
        val characteristic = tx ?: return
        val host = server ?: return
        val frame = queue.removeFirst()
        inFlight = frame
        inFlightSince = now()
        val bytes = frame.encode()
        diagnostic("TX request type=${frame.type} id=${frame.id} bytes=${bytes.size}")
        val success = if (Build.VERSION.SDK_INT >= 33) {
            host.notifyCharacteristicChanged(device, characteristic, false, bytes) == BluetoothStatusCodes.SUCCESS
        } else {
            characteristic.value = bytes
            host.notifyCharacteristicChanged(device, characteristic, false)
        }
        if (!success) stop("알림 전송 요청 실패")
    }
    private fun respond(device: BluetoothDevice, id: Int, status: Int, offset: Int, bytes: ByteArray? = null): Boolean {
        val success = server?.sendResponse(device, id, status, offset, bytes) == true
        if (success) writeResponses++
        diagnostic("GATT response request=$id status=$status accepted=$success")
        if (!success) stop("GATT 응답 전송 실패")
        return success
    }
    private fun startTicker(epoch: Int) {
        val task = object : Runnable {
            override fun run() {
                if (epoch != generation || !state.active) return
                safe {
                    val time = now()
                    if (phaseDeadline?.let { time >= it } == true) stop("BLE 준비 시간이 초과되었습니다. 다시 시작해 주세요.")
                    else if (inFlight != null && time - inFlightSince >= 10000) stop("알림 전송 시간이 초과되었습니다.")
                    else when (val event = session.poll(time)) {
                        is HelloSession.Timeout.Retry -> {
                            state = state.copy(delivery = "ACK 재시도 #${event.frame.id}")
                            enqueue(event.frame)
                        }
                        is HelloSession.Timeout.Failed -> state = state.copy(waiting = false, delivery = "전달 실패: ACK 시간 초과 #${event.id}")
                        null -> Unit
                    }
                }
                if (epoch == generation && state.active) main.postDelayed(this, 100)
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
            stop("근처 기기 권한이 필요합니다. 설정에서 허용한 뒤 다시 시작해 주세요.")
            return
        }
        try { work() }
        catch (_: SecurityException) { stop("Bluetooth 권한이 변경되었습니다. 권한을 확인해 주세요.") }
        catch (_: IllegalStateException) { stop("Bluetooth 상태가 변경되었습니다. 다시 시작해 주세요.") }
    }
    private fun now() = SystemClock.elapsedRealtime()

    private fun isTxCccd(descriptor: BluetoothGattDescriptor): Boolean =
        descriptor.uuid == BleProtocol.CCCD && descriptor.characteristic.uuid == BleProtocol.TX &&
            descriptor.characteristic.service?.uuid == BleProtocol.SERVICE

    private fun diagnostic(event: String) {
        // Protocol metadata only: never emit message bytes, text, device addresses or secrets.
        Log.i("ClipboardBridgeBLE", event)
        state = state.copy(diagnostic = "쓰기 요청 $writeRequests · GATT 응답 $writeResponses · 알림 완료 $notificationCompletions")
    }
}
