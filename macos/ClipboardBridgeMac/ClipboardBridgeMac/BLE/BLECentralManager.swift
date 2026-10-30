import Foundation
import Combine
import CoreBluetooth
import AppKit

struct DiscoveredPhone: Identifiable {
    let id: UUID
    let name: String
    let rssi: Int
}

@MainActor
final class BLECentralManager: NSObject, ObservableObject {
    @Published private(set) var status = "연결 코드를 등록한 뒤 S23 서버를 검색해 주세요."
    @Published private(set) var devices: [DiscoveredPhone] = []
    @Published private(set) var active = false
    @Published private(set) var ready = false
    @Published private(set) var authenticated = false
    @Published private(set) var hasPairing = false
    @Published private(set) var waiting = false
    @Published private(set) var sent = 0
    @Published private(set) var delivered = 0
    @Published private(set) var received = 0
    @Published private(set) var receivedText: String?
    @Published private(set) var delivery = "—"
    @Published private(set) var progress: Double = 0
    @Published private(set) var transportStatus = "쓰기 요청 0 · 완료 0 · 알림 0"
    @Published private(set) var autoForwardEnabled = UserDefaults.standard.bool(forKey: "ClipboardBridge.autoForward")
    @Published private(set) var autoForwardStatus = "연결 후 새로 복사한 텍스트를 자동 전송할 수 있습니다."
    @Published private(set) var autoConnectionEnabled = UserDefaults.standard.bool(forKey: "ClipboardBridge.autoConnection")
    private var reconnect = ReconnectPolicy()
    private var candidates = PeerCandidates()
    private var chooseAfter: TimeInterval = 0
    private var preferredPeer: UUID? = UserDefaults.standard.string(forKey: "ClipboardBridge.authenticatedPeer").flatMap(UUID.init(uuidString:))
    private var clipboardForwarder = ClipboardForwarder()
    private var nextClipboardPoll: TimeInterval = 0
    private let pairingStore = PairingStore()
    private var secret: Data?
    private var credentialsLoaded = false
    private var writeRequests = 0
    private var writeCompletions = 0
    private var notificationCount = 0
    private enum Phase { case idle, waiting, bluetooth, scanning, choosing, connecting, discovering, authenticating, ready }
    private var phase = Phase.idle
    private var central: CBCentralManager?
    private var peripherals: [UUID: CBPeripheral] = [:]
    private var selected: CBPeripheral?
    private var rx: CBCharacteristic?
    private var tx: CBCharacteristic?
    private var session: SecureSession?
    private var outbox = SecureOutbox()
    private var inFlight: SecureOutbox.Item?
    private var inFlightSince: TimeInterval = 0
    private var phaseDeadline: TimeInterval?
    private var ticker: Task<Void, Never>?
    private var generation = 0
    var canSelectDevice: Bool { phase == .scanning || phase == .choosing }
    var receivedBytes: Int { receivedText?.utf8.count ?? 0 }

    func setAutoForward(_ enabled: Bool) {
        autoForwardEnabled = enabled
        UserDefaults.standard.set(enabled, forKey: "ClipboardBridge.autoForward")
        if enabled && authenticated { armClipboardForwarder() }
        else {
            clipboardForwarder.reset()
            autoForwardStatus = enabled ? "보안 연결 후 새로 복사한 텍스트부터 보냅니다." : "자동 보내기 꺼짐"
        }
    }
    private func armClipboardForwarder() {
        // Do not read/send whatever happened to be copied before opting in or connecting.
        clipboardForwarder.arm(changeCount: NSPasteboard.general.changeCount)
        nextClipboardPoll = now + 0.25
        autoForwardStatus = "자동 보내기 켜짐 — 이제 Mac에서 텍스트를 복사하세요."
    }
    private func pollClipboard() {
        guard authenticated, autoForwardEnabled, now >= nextClipboardPoll else { return }
        nextClipboardPoll = now + 0.25
        let pasteboard = NSPasteboard.general
        let count = pasteboard.changeCount
        if clipboardForwarder.changeCount != count {
            let text = pasteboard.string(forType: .string)
            guard pasteboard.changeCount == count else { return } // Retry a stable snapshot next tick.
            switch clipboardForwarder.observe(changeCount: count, text: text, now: now) {
            case .text: autoForwardStatus = waiting ? "전송 완료 후 가장 최근에 복사한 텍스트를 보냅니다." : "새 복사 감지됨"
            case .emptyOrNonText: autoForwardStatus = "자동 전송 건너뜀 — 일반 텍스트가 없습니다."
            case .tooLarge: autoForwardStatus = "자동 전송 건너뜀 — UTF-8 기준 64 KiB를 초과했습니다."
            }
        }
        if let text = clipboardForwarder.take(now: now, canSend: !waiting) {
            autoForwardStatus = "새로 복사한 텍스트 자동 전송 중"
            sendText(text)
        }
    }

    func loadPairing() {
        guard !credentialsLoaded else { return }
        do {
            secret = try pairingStore.load(); hasPairing = secret != nil; credentialsLoaded = true
            status = hasPairing ? "저장된 연결 코드가 있습니다. S23 서버를 검색해 주세요." : "S23에서 연결 코드를 만들고 여기에 등록해 주세요."
        } catch { status = "키체인에서 연결 코드를 불러오지 못했습니다. 코드를 다시 등록해 주세요." }
    }
    func savePairing(_ code: String) -> Bool {
        do {
            let value = try SecureProtocol.parseSecret(code)
            stop()
            try pairingStore.save(value)
            secret = value; hasPairing = true; credentialsLoaded = true
            status = "연결 코드를 키체인에 저장했습니다. S23 서버를 검색해 주세요."
            return true
        } catch { status = "32자리 연결 코드를 확인해 주세요. 키체인 저장 권한도 필요합니다."; return false }
    }
    func forgetPairing() {
        stop()
        do { try pairingStore.clear(); secret = nil; hasPairing = false; preferredPeer = nil; UserDefaults.standard.removeObject(forKey: "ClipboardBridge.authenticatedPeer"); status = "연결 코드를 삭제했습니다." }
        catch { status = "키체인 연결 코드를 삭제하지 못했습니다." }
    }
    func startBackground() {
        loadPairing()
        if autoConnectionEnabled { setAutoConnection(true) }
    }
    func setAutoConnection(_ enabled: Bool) {
        autoConnectionEnabled = enabled
        UserDefaults.standard.set(enabled, forKey: "ClipboardBridge.autoConnection")
        if enabled {
            reconnect.enable(now: now)
            active = true
            ensureTicker()
            if authenticated { reconnect.authenticated() }
            else { retryNow() }
        } else {
            reconnect.disable()
            shutdown(reason: "일시 중지됨 — 자동 연결을 켜면 다시 연결합니다.")
        }
    }
    func retryNow() {
        if !autoConnectionEnabled { startScan(); return }
        guard !reconnect.sleeping else { return }
        clearConnection()
        phase = .waiting; active = true
        reconnect.requestNow(now: now)
        ensureTicker()
        tick()
    }
    func systemWillSleep() {
        reconnect.suspend()
        clearConnection()
        phase = .waiting; active = autoConnectionEnabled
        status = "잠자기 중 — 깨어나면 자동 연결을 재개합니다."
        if !active { cancelTicker() }
    }
    func systemDidWake() {
        guard reconnect.sleeping else { return }
        reconnect.wake(now: now)
        guard autoConnectionEnabled else { status = "일시 중지됨 — 자동 연결은 꺼져 있습니다."; return }
        active = true; phase = .waiting
        status = "깨어남 — Bluetooth 준비 후 다시 연결합니다."
        ensureTicker()
    }
    func startScan() {
        if autoConnectionEnabled { retryNow(); return }
        guard !active else { return }
        beginAttempt()
    }
    private func beginAttempt() {
        reconnect.consumeAttempt()
        clearConnection()
        loadPairing()
        guard secret != nil else {
            active = autoConnectionEnabled; phase = .waiting
            reconnect.waitForEvent()
            if !active { cancelTicker() }
            return
        }
        active = true; phase = .bluetooth
        status = "Bluetooth 상태와 권한 확인 중"
        sent = 0; delivered = 0; received = 0; progress = 0; delivery = "—"
        writeRequests = 0; writeCompletions = 0; notificationCount = 0; updateTransportStatus()
        phaseDeadline = now + 15
        let manager = CBCentralManager(delegate: self, queue: .main)
        central = manager
        ensureTicker()
        // Also consume an already-known initial state; future changes use the delegate.
        if manager.state != .unknown { centralManagerDidUpdateState(manager) }
    }
    private func ensureTicker() {
        guard ticker == nil else { return }
        let epoch = generation
        ticker = Task { @MainActor [weak self] in
            while !Task.isCancelled {
                let busy = (self?.autoForwardEnabled == true && self?.authenticated == true) || self?.waiting == true || self?.phaseDeadline != nil || self?.inFlight != nil
                do { try await Task.sleep(for: .milliseconds(busy ? 100 : 1000)) } catch { return }
                guard let self, self.generation == epoch, self.active else { return }
                self.tick()
            }
        }
    }
    private func cancelTicker() { generation += 1; ticker?.cancel(); ticker = nil }
    func connect(to id: UUID) {
        guard canSelectDevice, let peripheral = peripherals[id], let central, central.state == .poweredOn else { return }
        central.stopScan(); selected = peripheral; peripheral.delegate = self
        phase = .connecting; phaseDeadline = now + 15; status = "기기에 연결 중"
        central.connect(peripheral)
    }
    /// User pause: persistent, so waking/relaunching cannot silently undo it.
    func stop(reason: String = "일시 중지됨 — 다시 연결하려면 자동 연결을 켜 주세요.") {
        setAutoConnection(false)
        status = reason
    }
    /// App termination releases resources, preserving the next-login preference.
    func shutdown(reason: String = "종료됨") {
        cancelTicker(); clearConnection()
        reconnect.waitForEvent()
        active = false; phase = .idle; status = reason
    }
    private func clearConnection(keepCentral: Bool = false) {
        let oldCentral = central; let oldPeripheral = selected
        selected = nil; oldPeripheral?.delegate = nil
        if !keepCentral { oldCentral?.delegate = nil }
        if oldCentral?.state == .poweredOn {
            oldCentral?.stopScan()
            if let oldPeripheral { oldCentral?.cancelPeripheralConnection(oldPeripheral) }
        }
        if !keepCentral { central = nil }
        peripherals.removeAll(); devices.removeAll(); rx = nil; tx = nil
        outbox = SecureOutbox(); inFlight = nil; phaseDeadline = nil; session = nil
        receivedText = nil; progress = 0
        clipboardForwarder.reset()
        autoForwardStatus = autoForwardEnabled ? "연결 후 새로 복사한 텍스트를 기다립니다." : "자동 보내기 꺼짐"
        if waiting { delivery = "전송 취소됨" }
        waiting = false; ready = false; authenticated = false
    }
    private func failed(_ reason: String, authenticationFailure: Bool = false) {
        if let selected { candidates.reject(selected.identifier, until: now + (authenticationFailure ? 60 : 5)) }
        clearConnection()
        if autoConnectionEnabled {
            reconnect.failed(now: now)
            active = true; phase = .waiting
            status = reason + " · 자동 재연결 대기"
            ensureTicker()
        } else {
            cancelTicker(); active = false; phase = .idle; status = reason
        }
    }
    private func waitForRadio(_ reason: String) {
        clearConnection(keepCentral: autoConnectionEnabled)
        reconnect.waitForEvent()
        active = autoConnectionEnabled; phase = .waiting; status = reason
        if !active { cancelTicker() }
    }
    func sendClipboard() {
        guard authenticated, !waiting else { return }
        guard let text = NSPasteboard.general.string(forType: .string) else { delivery = "클립보드에 일반 텍스트가 없습니다."; return }
        clipboardForwarder.arm(changeCount: NSPasteboard.general.changeCount)
        sendText(text)
    }
    /// Also used by fixed-fixture integration probes; never reads an OS clipboard.
    func sendText(_ text: String) {
        guard authenticated, !waiting, let session else { return }
        guard !text.isEmpty, text.utf8.count <= SecureProtocol.maxText else { delivery = "1바이트 이상, UTF-8 기준 64 KiB 이하의 텍스트만 보낼 수 있습니다."; return }
        do {
            let events = try session.sendText(text, now: now)
            sent += 1; waiting = true; progress = 0; delivery = "암호화된 텍스트 전송 중"
            try process(events)
        } catch { protocolFailure() }
    }
    func copyReceived() {
        guard authenticated, let receivedText else { return }
        NSPasteboard.general.clearContents()
        if NSPasteboard.general.setString(receivedText, forType: .string) {
            // This is an explicit remote copy, not a new local copy to echo back.
            clipboardForwarder.arm(changeCount: NSPasteboard.general.changeCount)
            delivery = "받은 내용을 Mac 클립보드에 복사했습니다. ⌘V로 붙여넣으세요."
        }
        else { delivery = "클립보드에 복사하지 못했습니다. 다시 눌러 주세요." }
    }
    private func process(_ events: [SecureSession.Event]) throws {
        for event in events {
            switch event {
            case let .send(message): try outbox.add(message, now: now)
            case .authenticated:
                authenticated = true; phase = .ready; phaseDeadline = nil
                status = "보안 연결됨 — 클립보드 텍스트를 보낼 수 있습니다."
                reconnect.authenticated()
                if let id = selected?.identifier {
                    preferredPeer = id
                    UserDefaults.standard.set(id.uuidString, forKey: "ClipboardBridge.authenticatedPeer")
                }
                if autoForwardEnabled { armClipboardForwarder() }
            case let .text(text): receivedText = text; received += 1
            case let .delivered(bytes):
                delivered += 1; progress = 1; delivery = "수신 앱에 전달 완료 · \(bytes)바이트"
                if autoForwardEnabled { autoForwardStatus = "전달 확인됨 — 다음 복사를 기다립니다." }
            }
        }
        waiting = session?.waitingForText ?? false
        try pump()
    }
    private func pump() throws {
        guard ready, inFlight == nil, let selected, let rx, let session else { return }
        guard let item = outbox.next(session: session) else { return }
        guard now - item.created < 600, selected.maximumWriteValueLength(for: .withResponse) >= item.bytes.count else { throw SecureProtocol.Failure.timeout }
        inFlight = item; inFlightSince = now; writeRequests += 1
        if item.kind == .text { progress = Double(item.index) / Double(item.total) }
        updateTransportStatus()
        selected.writeValue(item.bytes, for: rx, type: .withResponse)
    }
    private func receive(_ data: Data) {
        guard data.first == 2 else { failed("프로토콜 버전이 다릅니다. Mac과 S23 앱을 모두 업데이트해 주세요."); return }
        do {
            guard let session else { throw SecureProtocol.Failure.notReady }
            try process(session.receive(SecureProtocol.decode(data), now: now))
        } catch { protocolFailure() }
    }
    private func protocolFailure() {
        failed(authenticated ? "보안 전송에 실패했습니다." : "기기 인증에 실패했습니다. 양쪽 연결 코드를 확인해 주세요.", authenticationFailure: !authenticated)
    }
    private var now: TimeInterval { ProcessInfo.processInfo.systemUptime }
    private func updateTransportStatus() { transportStatus = "쓰기 요청 \(writeRequests) · 완료 \(writeCompletions) · 알림 \(notificationCount)" }
    private func matches(_ characteristic: CBCharacteristic, expected: CBCharacteristic?) -> Bool {
        guard let expected else { return false }
        return characteristic.uuid == expected.uuid && characteristic.service?.uuid == CBUUID(string: BleProtocol.service)
    }
    private func tick() {
        if reconnect.sleeping { return }
        if phase == .waiting, reconnect.isDue(now: now) { beginAttempt(); return }
        if let deadline = phaseDeadline, now >= deadline {
            if phase == .scanning, !autoConnectionEnabled, !devices.isEmpty {
                central?.stopScan(); phase = .choosing; phaseDeadline = nil; status = "검색 종료 — 기기를 선택해 연결해 주세요."
            } else { failed(phase == .authenticating ? "기기 인증 시간이 초과되었습니다." : "BLE 준비 시간이 초과되었습니다.") }
            return
        }
        if autoConnectionEnabled, phase == .scanning, now >= chooseAfter,
           let id = candidates.choose(devices.map { ($0.id, $0.rssi) }, preferred: preferredPeer, now: now) {
            connect(to: id)
        }
        if let item = inFlight, now - inFlightSince >= 10 || now - item.created >= 600 {
            failed("GATT 쓰기 시간이 초과되었습니다."); return
        }
        if phase == .ready, selected?.state != .connected { failed("연결이 해제되었습니다."); return }
        do { if let session { try process(session.poll(now: now)) } } catch { protocolFailure() }
        pollClipboard()
    }

}

// CoreBluetooth invokes these delegates on the explicitly selected main queue.
extension BLECentralManager: @preconcurrency CBCentralManagerDelegate {
    func centralManagerDidUpdateState(_ central: CBCentralManager) {
        guard central === self.central else { return }
        switch central.state {
        case .poweredOn:
            if phase == .bluetooth {
                phase = .scanning; phaseDeadline = now + 15; chooseAfter = now + 2; status = "검색 중 — S23에서 서버를 시작해 주세요."
                central.scanForPeripherals(withServices: [CBUUID(string: BleProtocol.service)], options: [CBCentralManagerScanOptionAllowDuplicatesKey: false])
            } else if phase == .waiting, autoConnectionEnabled, !reconnect.sleeping {
                reconnect.requestNow(now: now)
            }
        case .unauthorized: waitForRadio("시스템 설정 → 개인정보 보호 및 보안 → Bluetooth에서 권한을 허용해 주세요.")
        case .poweredOff: waitForRadio("Bluetooth가 꺼져 있습니다. 켜지면 자동 연결합니다.")
        case .unsupported: waitForRadio("이 Mac은 BLE를 지원하지 않습니다.")
        case .resetting: waitForRadio("Bluetooth 재설정 중 — 준비되면 자동 연결합니다.")
        case .unknown: break
        @unknown default: failed("Bluetooth 상태를 확인할 수 없습니다.")
        }
    }
    func centralManager(_ central: CBCentralManager, didDiscover peripheral: CBPeripheral, advertisementData: [String: Any], rssi RSSI: NSNumber) {
        guard central === self.central, phase == .scanning, advertisementData[CBAdvertisementDataIsConnectable] as? Bool != false else { return }
        guard peripherals.count < 32 || peripherals[peripheral.identifier] != nil else { return }
        peripherals[peripheral.identifier] = peripheral
        let name = advertisementData[CBAdvertisementDataLocalNameKey] as? String ?? "S23 후보 · \(peripheral.identifier.uuidString.prefix(8))"
        let device = DiscoveredPhone(id: peripheral.identifier, name: name, rssi: RSSI.intValue)
        if let index = devices.firstIndex(where: { $0.id == device.id }) { devices[index] = device } else { devices.append(device) }
    }
    func centralManager(_ central: CBCentralManager, didConnect peripheral: CBPeripheral) {
        guard central === self.central, peripheral === selected, phase == .connecting else { return }
        phase = .discovering; phaseDeadline = now + 15; status = "서비스와 특성 확인 중"
        peripheral.discoverServices([CBUUID(string: BleProtocol.service)])
    }
    func centralManager(_ central: CBCentralManager, didFailToConnect peripheral: CBPeripheral, error: Error?) {
        guard central === self.central, peripheral === selected else { return }; failed("연결 실패 — S23 서버를 확인해 주세요.")
    }
    func centralManager(_ central: CBCentralManager, didDisconnectPeripheral peripheral: CBPeripheral, error: Error?) {
        guard central === self.central, peripheral === selected else { return }; failed("연결이 해제되었습니다.")
    }
}

extension BLECentralManager: @preconcurrency CBPeripheralDelegate {
    func peripheral(_ peripheral: CBPeripheral, didDiscoverServices error: Error?) {
        guard peripheral === selected, phase == .discovering else { return }
        guard error == nil, let service = peripheral.services?.first(where: { $0.uuid == CBUUID(string: BleProtocol.service) }) else { failed("ClipboardBridge 서비스를 찾지 못했습니다."); return }
        peripheral.discoverCharacteristics([CBUUID(string: BleProtocol.rx), CBUUID(string: BleProtocol.tx)], for: service)
    }
    func peripheral(_ peripheral: CBPeripheral, didDiscoverCharacteristicsFor service: CBService, error: Error?) {
        guard peripheral === selected, phase == .discovering, service.uuid == CBUUID(string: BleProtocol.service) else { return }
        guard error == nil, let secret,
              let rx = service.characteristics?.first(where: { $0.uuid == CBUUID(string: BleProtocol.rx) }), rx.properties.contains(.write),
              let tx = service.characteristics?.first(where: { $0.uuid == CBUUID(string: BleProtocol.tx) }), tx.properties.contains(.notify) else { failed("호환되는 특성 또는 연결 코드를 찾지 못했습니다."); return }
        self.rx = rx; self.tx = tx
        do { let session = try SecureSession(secret: secret, role: .mac); self.session = session; try process(session.start()) }
        catch { protocolFailure(); return }
        status = "보안 연결 준비 중"; peripheral.setNotifyValue(true, for: tx)
    }
    func peripheral(_ peripheral: CBPeripheral, didUpdateNotificationStateFor characteristic: CBCharacteristic, error: Error?) {
        guard peripheral === selected, matches(characteristic, expected: tx) else { return }
        guard error == nil, characteristic.isNotifying else { failed("알림 구독 실패 또는 해제됨"); return }
        guard !ready else { return }
        ready = true; phase = .authenticating; phaseDeadline = now + 30; status = "연결 코드로 기기 인증 중"
        do { try pump() } catch { protocolFailure() }
    }
    func peripheral(_ peripheral: CBPeripheral, didUpdateValueFor characteristic: CBCharacteristic, error: Error?) {
        guard peripheral === selected, matches(characteristic, expected: tx) else { return }
        notificationCount += 1; updateTransportStatus()
        guard error == nil, let data = characteristic.value else { failed("알림 수신 실패"); return }; receive(data)
    }
    func peripheral(_ peripheral: CBPeripheral, didWriteValueFor characteristic: CBCharacteristic, error: Error?) {
        guard peripheral === selected, matches(characteristic, expected: rx), let item = inFlight else { return }
        inFlight = nil; writeCompletions += 1; updateTransportStatus()
        guard error == nil else { failed("GATT 쓰기 실패 — 양쪽 앱 버전과 연결 상태를 확인해 주세요."); return }
        if item.final { session?.transportCompleted(id: item.id, now: now) }
        do { try pump() } catch { protocolFailure() }
    }
    func peripheral(_ peripheral: CBPeripheral, didModifyServices invalidatedServices: [CBService]) {
        guard peripheral === selected, invalidatedServices.contains(where: { $0.uuid == CBUUID(string: BleProtocol.service) }) else { return }
        failed("기기의 GATT 서비스가 변경되었습니다. 다시 연결해 주세요.")
    }
}
