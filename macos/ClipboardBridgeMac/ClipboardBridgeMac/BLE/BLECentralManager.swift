import Foundation
import Combine
import CoreBluetooth
import OSLog

struct DiscoveredPhone: Identifiable {
    let id: UUID
    let name: String
    let rssi: Int
}

@MainActor
final class BLECentralManager: NSObject, ObservableObject {
    @Published private(set) var status = "S23 서버를 시작한 뒤 검색해 주세요."
    @Published private(set) var devices: [DiscoveredPhone] = []
    @Published private(set) var active = false
    @Published private(set) var ready = false
    @Published private(set) var waiting = false
    @Published private(set) var sent = 0
    @Published private(set) var delivered = 0
    @Published private(set) var received = 0
    @Published private(set) var lastReceived = "—"
    @Published private(set) var delivery = "—"
    @Published private(set) var transportStatus = "쓰기 요청 0 · 완료 0 · 알림 0"
    private let logger = Logger(subsystem: "com.lala.ClipboardBridgeMac", category: "BLE")
    private var writeRequests = 0
    private var writeCompletions = 0
    private var notificationCount = 0

    private enum Phase { case idle, bluetooth, scanning, choosing, connecting, discovering, ready }
    private var phase = Phase.idle
    private var central: CBCentralManager?
    private var peripherals: [UUID: CBPeripheral] = [:]
    private var selected: CBPeripheral?
    private var rx: CBCharacteristic?
    private var tx: CBCharacteristic?
    private var session = HelloSession(localHello: BleProtocol.macHello, peerHello: BleProtocol.androidHello)
    private var queue: [BleProtocol.Frame] = []
    private var inFlight: BleProtocol.Frame?
    private var inFlightSince: TimeInterval = 0
    private var phaseDeadline: TimeInterval?
    private var ticker: Task<Void, Never>?
    private var generation = 0
    var canSelectDevice: Bool { phase == .scanning || phase == .choosing }

    func startScan() {
        guard !active else { return }
        stop()
        active = true
        phase = .bluetooth
        status = "Bluetooth 상태와 권한 확인 중"
        sent = 0; delivered = 0; received = 0
        writeRequests = 0; writeCompletions = 0; notificationCount = 0
        updateTransportStatus()
        lastReceived = "—"; delivery = "—"
        phaseDeadline = now + 15
        central = CBCentralManager(delegate: self, queue: .main)
        let epoch = generation
        ticker = Task { @MainActor [weak self] in
            while !Task.isCancelled {
                do { try await Task.sleep(for: .milliseconds(100)) } catch { return }
                guard let self, self.generation == epoch, self.active else { return }
                self.tick()
            }
        }
    }

    func connect(to id: UUID) {
        guard canSelectDevice, let peripheral = peripherals[id], let central,
              central.state == .poweredOn else { return }
        central.stopScan()
        selected = peripheral
        peripheral.delegate = self
        phase = .connecting
        phaseDeadline = now + 15
        status = "기기에 연결 중"
        central.connect(peripheral)
    }

    func stop(reason: String = "중지됨 — 다시 검색할 수 있습니다.") {
        generation += 1
        ticker?.cancel(); ticker = nil
        let oldCentral = central
        let oldPeripheral = selected
        selected = nil
        oldPeripheral?.delegate = nil
        oldCentral?.delegate = nil
        if oldCentral?.state == .poweredOn {
            oldCentral?.stopScan()
            if let oldPeripheral { oldCentral?.cancelPeripheralConnection(oldPeripheral) }
        }
        central = nil
        peripherals.removeAll(); devices.removeAll()
        rx = nil; tx = nil
        queue.removeAll(); inFlight = nil
        phaseDeadline = nil
        session = HelloSession(localHello: BleProtocol.macHello, peerHello: BleProtocol.androidHello)
        if waiting { delivery = "전송 취소됨" }
        waiting = false; ready = false; active = false
        phase = .idle
        status = reason
    }

    func sendHello() {
        guard ready, !session.isWaiting else { return }
        do {
            let frame = try session.beginHello()
            sent += 1
            waiting = true
            delivery = "ACK 대기 #\(frame.id)"
            enqueue(frame)
        } catch { stop(reason: "메시지 ID가 소진되었습니다. 다시 연결해 주세요.") }
    }

    private func enqueue(_ frame: BleProtocol.Frame) {
        guard queue.count < 32 else { stop(reason: "송신 대기열이 가득 찼습니다. 다시 연결해 주세요."); return }
        queue.append(frame)
        pump()
    }

    private func pump() {
        guard ready, inFlight == nil, let selected, let rx else { return }
        while let first = queue.first, !session.shouldSend(first) { queue.removeFirst() }
        guard !queue.isEmpty else { return }
        let frame = queue.removeFirst()
        guard selected.maximumWriteValueLength(for: .withResponse) >= frame.encode().count else {
            stop(reason: "기기의 쓰기 크기가 프로토콜보다 작습니다."); return
        }
        inFlight = frame
        inFlightSince = now
        writeRequests += 1
        updateTransportStatus()
        logger.info("RX write requested type=\(frame.kind.rawValue) id=\(frame.id) bytes=\(frame.encode().count)")
        selected.writeValue(frame.encode(), for: rx, type: .withResponse)
    }

    private func receive(_ data: Data) {
        do {
            switch try session.receive(BleProtocol.decode(data)) {
            case let .hello(ack, isNew):
                if isNew { received += 1; lastReceived = BleProtocol.androidHello }
                enqueue(ack)
            case let .delivered(id):
                waiting = false
                delivered += 1
                delivery = "전달 완료 ACK #\(id)"
            case .ignored: break
            }
        } catch { stop(reason: "잘못된 BLE 프레임을 수신했습니다. 다시 연결해 주세요.") }
    }

    private var now: TimeInterval { ProcessInfo.processInfo.systemUptime }

    private func updateTransportStatus() {
        transportStatus = "쓰기 요청 \(writeRequests) · 완료 \(writeCompletions) · 알림 \(notificationCount)"
    }

    private func matches(_ characteristic: CBCharacteristic, expected: CBCharacteristic?) -> Bool {
        // CoreBluetooth identifies attributes by UUID/service; Swift wrapper identity is not a protocol identifier.
        guard let expected else { return false }
        return characteristic.uuid == expected.uuid &&
            characteristic.service?.uuid == CBUUID(string: BleProtocol.service)
    }

    private func tick() {
        if let deadline = phaseDeadline, now >= deadline {
            if phase == .scanning, !devices.isEmpty {
                central?.stopScan()
                phase = .choosing
                phaseDeadline = nil
                status = "검색 종료 — 기기를 선택해 연결해 주세요."
            } else { stop(reason: "BLE 검색/연결 시간이 초과되었습니다. S23 서버를 확인하고 다시 검색해 주세요.") }
            return
        }
        if inFlight != nil, now - inFlightSince >= 10 {
            stop(reason: "GATT 쓰기 시간이 초과되었습니다. 다시 연결해 주세요.")
            return
        }
        switch session.poll(now: now) {
        case let .retry(frame):
            delivery = "ACK 재시도 #\(frame.id)"
            enqueue(frame)
        case let .failed(id):
            waiting = false
            delivery = "전달 실패: ACK 시간 초과 #\(id)"
        case nil: break
        }
    }
}

// CoreBluetooth dispatches these delegates on the explicitly selected main queue.
extension BLECentralManager: @preconcurrency CBCentralManagerDelegate {
    func centralManagerDidUpdateState(_ central: CBCentralManager) {
        guard central === self.central else { return }
        switch central.state {
        case .poweredOn:
            if phase == .bluetooth {
                phase = .scanning
                phaseDeadline = now + 15
                status = "검색 중 — S23에서 서버를 시작해 주세요."
                central.scanForPeripherals(withServices: [CBUUID(string: BleProtocol.service)],
                    options: [CBCentralManagerScanOptionAllowDuplicatesKey: false])
            }
        case .unauthorized: stop(reason: "Bluetooth 권한이 필요합니다. 시스템 설정 → 개인정보 보호 및 보안 → Bluetooth에서 허용해 주세요.")
        case .poweredOff: stop(reason: "Bluetooth를 켠 뒤 다시 검색해 주세요.")
        case .unsupported: stop(reason: "이 Mac은 BLE를 지원하지 않습니다.")
        case .resetting: stop(reason: "Bluetooth가 재설정 중입니다. 잠시 후 다시 검색해 주세요.")
        case .unknown: break
        @unknown default: stop(reason: "Bluetooth 상태를 확인할 수 없습니다.")
        }
    }

    func centralManager(_ central: CBCentralManager, didDiscover peripheral: CBPeripheral,
                        advertisementData: [String: Any], rssi RSSI: NSNumber) {
        guard central === self.central, phase == .scanning,
              advertisementData[CBAdvertisementDataIsConnectable] as? Bool != false else { return }
        peripherals[peripheral.identifier] = peripheral
        let name = advertisementData[CBAdvertisementDataLocalNameKey] as? String ?? peripheral.identifier.uuidString
        let device = DiscoveredPhone(id: peripheral.identifier, name: name, rssi: RSSI.intValue)
        if let index = devices.firstIndex(where: { $0.id == device.id }) { devices[index] = device }
        else if devices.count < 32 { devices.append(device) }
    }

    func centralManager(_ central: CBCentralManager, didConnect peripheral: CBPeripheral) {
        guard central === self.central, peripheral === selected, phase == .connecting else { return }
        phase = .discovering
        phaseDeadline = now + 15
        status = "서비스와 특성 확인 중"
        peripheral.discoverServices([CBUUID(string: BleProtocol.service)])
    }

    func centralManager(_ central: CBCentralManager, didFailToConnect peripheral: CBPeripheral, error: Error?) {
        guard central === self.central, peripheral === selected else { return }
        stop(reason: "BLE 연결 실패 — S23 서버를 다시 시작하고 검색해 주세요.")
    }

    func centralManager(_ central: CBCentralManager, didDisconnectPeripheral peripheral: CBPeripheral, error: Error?) {
        guard central === self.central, peripheral === selected else { return }
        stop(reason: "연결이 해제되었습니다. S23 서버를 다시 시작하고 검색해 주세요.")
    }
}

extension BLECentralManager: @preconcurrency CBPeripheralDelegate {
    func peripheral(_ peripheral: CBPeripheral, didDiscoverServices error: Error?) {
        guard peripheral === selected, phase == .discovering else { return }
        guard error == nil, let service = peripheral.services?.first(where: { $0.uuid == CBUUID(string: BleProtocol.service) }) else {
            stop(reason: "ClipboardBridge 서비스를 찾지 못했습니다."); return
        }
        peripheral.discoverCharacteristics([CBUUID(string: BleProtocol.rx), CBUUID(string: BleProtocol.tx)], for: service)
    }

    func peripheral(_ peripheral: CBPeripheral, didDiscoverCharacteristicsFor service: CBService, error: Error?) {
        guard peripheral === selected, phase == .discovering,
              service.uuid == CBUUID(string: BleProtocol.service) else { return }
        guard error == nil,
              let rx = service.characteristics?.first(where: { $0.uuid == CBUUID(string: BleProtocol.rx) }), rx.properties.contains(.write),
              let tx = service.characteristics?.first(where: { $0.uuid == CBUUID(string: BleProtocol.tx) }), tx.properties.contains(.notify) else {
            stop(reason: "호환되는 RX/TX 특성을 찾지 못했습니다."); return
        }
        self.rx = rx; self.tx = tx
        status = "TX 알림 구독 중"
        peripheral.setNotifyValue(true, for: tx)
    }

    func peripheral(_ peripheral: CBPeripheral, didUpdateNotificationStateFor characteristic: CBCharacteristic, error: Error?) {
        guard peripheral === selected, matches(characteristic, expected: tx) else { return }
        guard error == nil, characteristic.isNotifying else { stop(reason: "알림 구독 실패 또는 해제됨"); return }
        guard !ready else { return }
        phase = .ready
        phaseDeadline = nil
        ready = true
        status = "준비됨 — Hello 송수신 가능"
        pump()
        sendHello()
    }

    func peripheral(_ peripheral: CBPeripheral, didUpdateValueFor characteristic: CBCharacteristic, error: Error?) {
        guard peripheral === selected, matches(characteristic, expected: tx) else { return }
        notificationCount += 1
        updateTransportStatus()
        guard error == nil, let data = characteristic.value else { stop(reason: "알림 수신 실패"); return }
        receive(data)
    }

    func peripheral(_ peripheral: CBPeripheral, didWriteValueFor characteristic: CBCharacteristic, error: Error?) {
        guard peripheral === selected, matches(characteristic, expected: rx), let frame = inFlight else { return }
        writeCompletions += 1
        updateTransportStatus()
        logger.info("RX write completed type=\(frame.kind.rawValue) id=\(frame.id) error=\(error != nil)")
        inFlight = nil
        guard error == nil else { stop(reason: "GATT 쓰기 실패 — 다시 연결해 주세요."); return }
        session.transportCompleted(frame, now: now)
        pump()
    }

    func peripheral(_ peripheral: CBPeripheral, didModifyServices invalidatedServices: [CBService]) {
        guard peripheral === selected,
              invalidatedServices.contains(where: { $0.uuid == CBUUID(string: BleProtocol.service) }) else { return }
        stop(reason: "기기의 GATT 서비스가 변경되었습니다. 다시 연결해 주세요.")
    }
}
