import Foundation
import Combine
import CoreBluetooth
import AppKit
import ImageIO
import UniformTypeIdentifiers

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
    @Published private(set) var lanReady = false
    @Published private(set) var lanDiagnostic = ""
    @Published private(set) var lanStatus = "LAN 연결 대기"
    @Published private(set) var benchmarking = false
    @Published private(set) var benchmarkResult = ""
    let history = HistoryStore()
    private var pendingHistoryText: String?
    private let lan = LanClient()
    private var lanWired = false
    private var benchmarkTask: Task<Void, Never>?
    private var clipboardDetectedAt: TimeInterval?
    var canShare: Bool { authenticated || lanReady }
    @Published private(set) var waiting = false
    @Published private(set) var sent = 0
    @Published private(set) var delivered = 0
    @Published private(set) var received = 0
    @Published private(set) var receivedImage: ClipboardImage?
    @Published private(set) var automaticReceive = UserDefaults.standard.object(forKey: "ClipboardBridge.automaticReceive") as? Bool ?? true
    var hasReceivedItem: Bool { receivedText != nil || receivedImage != nil }
    @Published private(set) var receivedText: String?
    @Published private(set) var delivery = "—"
    @Published private(set) var progress: Double = 0
    @Published private(set) var transportStatus = "쓰기 요청 0 · 완료 0 · 알림 0"
    @Published private(set) var lastConnectionFailure = ""
    @Published private(set) var autoForwardEnabled = UserDefaults.standard.bool(forKey: "ClipboardBridge.autoForward")
    @Published private(set) var autoForwardStatus = "연결 후 새로 복사한 텍스트·이미지를 자동 전송할 수 있습니다."
    @Published private(set) var autoConnectionEnabled = UserDefaults.standard.bool(forKey: "ClipboardBridge.autoConnection")
    private var reconnect = ReconnectPolicy()
    private var candidates = PeerCandidates()
    private var chooseAfter: TimeInterval = 0
    private var preferredPeer: UUID? = UserDefaults.standard.string(forKey: "ClipboardBridge.authenticatedPeer").flatMap(UUID.init(uuidString:))
    private var clipboardForwarder = ClipboardForwarder()
    private var clipboardPreparation: Task<Void, Never>?
    private var nextClipboardPoll: TimeInterval = 0
    private let pairingStore = PairingStore()
    private var secret: Data?
    private var credentialsLoaded = false
    private var transferStarted: TimeInterval?
    private var nextTransportUpdate: TimeInterval = 0
    private var nextProgressUpdate: TimeInterval = 0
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
    private var writeWindow = ImageWriteWindow()
    private var deferredWrite: SecureOutbox.Item?
    private var backpressureSince: TimeInterval?
    private var inFlight: SecureOutbox.Item?
    private var inFlightSince: TimeInterval = 0
    private var phaseDeadline: TimeInterval?
    private var ticker: Task<Void, Never>?
    private var generation = 0
    var canSelectDevice: Bool { phase == .scanning || phase == .choosing }
    var receivedBytes: Int { receivedImage?.data.count ?? receivedText?.utf8.count ?? 0 }

    private func setupLAN() {
        guard !lanWired else { return }; lanWired = true
        lan.onPhonePayload = { [weak self] kind, bytes in
            guard let self else { throw SecureProtocol.Failure.notReady }
            return try await self.receivePhone(kind: kind, bytes: bytes)
        }
        lan.onChange = { [weak self] in
            guard let self else { return }
            let sharedBefore = self.canShare, wasReady = self.lanReady
            self.lanReady = self.lan.ready; self.lanStatus = self.lan.status; self.lanDiagnostic = self.lan.diagnostic
            self.waiting = self.session?.waitingForContent == true || self.lan.sending || self.benchmarking
            if self.lan.sending { self.progress = self.lan.progress }
            if self.lanReady {
                self.active = true; self.ensureTicker()
                if !sharedBefore && self.autoForwardEnabled { self.armClipboardForwarder() }
            } else if wasReady {
                self.clipboardPreparation?.cancel(); self.clipboardPreparation = nil
                self.clipboardForwarder.reset()
                if self.authenticated && self.autoForwardEnabled { self.armClipboardForwarder() }
            }
        }
    }
    func retryLAN() { if hasPairing && active { lan.retry() } }
    func runLANBenchmark() {
        guard lanReady, !waiting else { return }
        benchmarking = true; waiting = true; benchmarkResult = "LAN 속도 측정 중 (클립보드 접근 없음)"
        benchmarkTask = Task { @MainActor [weak self] in
            guard let self else { return }
            defer { self.benchmarking = false; self.waiting = self.session?.waitingForContent == true || self.lan.sending }
            var summaries: [String] = []
            for size in [1_048_576, 4_194_304] {
                var samples: [Double] = []
                for _ in 0..<20 {
                    if Task.isCancelled { self.benchmarkResult = "측정 취소됨"; return }
                    let result: Result<LanClient.Delivery, Error> = await withCheckedContinuation { continuation in
                        if !self.lan.send(kind: .probe, bytes: Data(repeating: 0xA5, count: size), completion: { continuation.resume(returning: $0) }) {
                            continuation.resume(returning: .failure(SecureProtocol.Failure.notReady))
                        }
                    }
                    guard case let .success(delivery) = result else { self.benchmarkResult = "LAN 측정 실패 — 연결 상태를 확인해 주세요."; return }
                    samples.append(delivery.seconds)
                }
                let sorted = samples.sorted(), p95 = sorted[18]
                summaries.append(String(format: "%d MiB · P95 %.0fms · 평균 %.1f MiB/s", size / 1_048_576, p95 * 1000, Double(size) / 1_048_576 / (samples.reduce(0,+) / Double(samples.count))))
            }
            self.benchmarkResult = summaries.joined(separator: "\n")
        }
    }
    func setAutoForward(_ enabled: Bool) {
        autoForwardEnabled = enabled
        UserDefaults.standard.set(enabled, forKey: "ClipboardBridge.autoForward")
        if enabled && canShare { armClipboardForwarder() }
        else {
            clipboardPreparation?.cancel(); clipboardPreparation = nil
            clipboardForwarder.reset()
            autoForwardStatus = enabled ? "보안 연결 후 새로 복사한 텍스트·이미지부터 보냅니다." : "자동 보내기 꺼짐"
        }
    }
    private func armClipboardForwarder() {
        // Do not read/send whatever happened to be copied before opting in or connecting.
        clipboardForwarder.arm(changeCount: NSPasteboard.general.changeCount)
        nextClipboardPoll = now + (lanReady ? 0.1 : 0.25)
        autoForwardStatus = "자동 보내기 켜짐 — 이제 Mac에서 텍스트나 이미지를 복사하세요."
    }
    private func pollClipboard() {
        guard canShare, autoForwardEnabled, now >= nextClipboardPoll else { return }
        nextClipboardPoll = now + (lanReady ? 0.1 : 0.25)
        let pasteboard = NSPasteboard.general
        let count = pasteboard.changeCount
        if clipboardForwarder.changeCount != count {
            clipboardDetectedAt = now
            clipboardPreparation?.cancel(); clipboardPreparation = nil
            if let data = Self.imageData(on: pasteboard) {
                guard pasteboard.changeCount == count else { return }
                clipboardForwarder.arm(changeCount: count)
                prepareImage(data, count: count, automatic: true)
            } else {
                let text = pasteboard.string(forType: .string)
                guard pasteboard.changeCount == count else { return }
                switch clipboardForwarder.observe(changeCount: count, text: text, now: now) {
                case .text, .image: autoForwardStatus = waiting ? "전송 완료 후 가장 최근 복사를 보냅니다." : "새 복사 감지됨"
                case .emptyOrNonText: autoForwardStatus = "자동 전송 건너뜀 — 텍스트나 이미지가 없습니다."
                case .tooLarge: autoForwardStatus = "자동 전송 건너뜀 — 텍스트는 최대 64 KiB입니다."
                }
            }
        }
        if let item = clipboardForwarder.takeItem(now: now, canSend: !waiting, imagesAllowed: lanReady, debounce: lanReady ? 0.05 : 0.3) {
            autoForwardStatus = "새로 복사한 내용 자동 전송 중"
            switch item { case let .text(text): sendText(text); case let .image(image): sendImage(image) }
        }
    }
    private func prepareImage(_ data: Data, count: Int, automatic: Bool) {
        clipboardPreparation?.cancel()
        let connection = generation
        if automatic { autoForwardStatus = "이미지 크기 최적화 중" } else { delivery = "이미지 크기 최적화 중" }
        let allowJPEG = lan.acceptsJPEG
        clipboardPreparation = Task { [weak self] in
            let conversion = Task.detached(priority: .userInitiated) { try? ClipboardImage.prepare(data, highSpeed: true, allowJPEG: allowJPEG) }
            let image = await withTaskCancellationHandler(operation: { await conversion.value }, onCancel: { conversion.cancel() })
            guard let self, !Task.isCancelled, self.generation == connection, self.canShare,
                  NSPasteboard.general.changeCount == count, !automatic || self.autoForwardEnabled else { return }
            self.clipboardPreparation = nil
            guard let image else {
                if automatic { self.autoForwardStatus = "이미지를 읽거나 8 MiB 이하로 줄이지 못했습니다." }
                else { self.delivery = "이미지를 읽거나 8 MiB 이하로 줄이지 못했습니다." }
                return
            }
            if automatic {
                self.clipboardForwarder.observe(changeCount: count, image: image, now: self.now)
                self.autoForwardStatus = self.waiting ? "전송 완료 후 최신 이미지를 보냅니다." : "이미지 준비 완료"
            } else { self.sendImage(image) }
        }
    }

    func loadPairing() {
        setupLAN()
        history.start()
        guard !credentialsLoaded else { return }
        do {
            secret = try pairingStore.load(); hasPairing = secret != nil; credentialsLoaded = true
            status = hasPairing ? "저장된 연결 코드가 있습니다. S23 서버를 검색해 주세요." : "S23에서 연결 코드를 만들고 여기에 등록해 주세요."
        } catch { status = "키체인에서 연결 코드를 불러오지 못했습니다. 코드를 다시 등록해 주세요." }
    }
    func savePairing(_ code: String) -> Bool {
        let value: Data
        do { value = try SecureProtocol.parseSecret(code) }
        catch { status = "코드 형식을 확인해 주세요. 공백·하이픈을 제외한 32자리 숫자 0–9와 영문 A–F가 필요합니다."; return false }
        do {
            stop()
            try pairingStore.save(value)
            secret = value; hasPairing = true; credentialsLoaded = true
            status = "연결 코드를 키체인에 저장했습니다. S23 서버를 검색해 주세요."
            return true
        } catch { status = "연결 코드를 키체인에 저장하지 못했습니다. 키체인 접근 권한을 확인하고 다시 저장해 주세요."; return false }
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
        lan.stop(reason: "잠자기 후 LAN 재연결 대기", forgetOffer: true)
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
        if !lanReady { sent = 0; delivered = 0; received = 0; progress = 0; delivery = "—" }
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
                let busy = (self?.autoForwardEnabled == true && (self?.authenticated == true || self?.lanReady == true)) || self?.waiting == true || self?.phaseDeadline != nil || self?.inFlight != nil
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
        benchmarkTask?.cancel(); benchmarkTask = nil
        lan.stop(reason: reason, forgetOffer: true)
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
        outbox = SecureOutbox(); writeWindow.reset(); deferredWrite = nil; backpressureSince = nil
        inFlight = nil; phaseDeadline = nil; session = nil
        if !lanReady { receivedText = nil; receivedImage = nil }
        transferStarted = nil; pendingHistoryText = nil
        if !lanReady {
            progress = 0
            clipboardPreparation?.cancel(); clipboardPreparation = nil
            clipboardForwarder.reset()
            autoForwardStatus = autoForwardEnabled ? "연결 후 새로 복사한 텍스트·이미지를 기다립니다." : "자동 보내기 꺼짐"
            if waiting { delivery = "전송 취소됨" }
        }
        waiting = lan.sending || benchmarking; ready = false; authenticated = false
    }
    private func failed(_ reason: String, authenticationFailure: Bool = false) {
        lastConnectionFailure = reason
        if let selected { candidates.reject(selected.identifier, until: now + (authenticationFailure ? 60 : 5)) }
        clearConnection()
        if autoConnectionEnabled {
            reconnect.failed(now: now)
            active = true; phase = .waiting
            status = reason + " · 자동 재연결 대기"
            ensureTicker()
        } else if lanReady {
            active = true; phase = .waiting; status = reason + " · LAN 공유 유지"
            ensureTicker()
        } else {
            cancelTicker(); active = false; phase = .idle; status = reason
        }
    }
    private func waitForRadio(_ reason: String) {
        clearConnection(keepCentral: autoConnectionEnabled)
        reconnect.waitForEvent()
        active = autoConnectionEnabled || lanReady; phase = .waiting; status = reason
        if !active { cancelTicker() }
    }
    func sendClipboard() {
        guard canShare, !waiting else { return }
        clipboardDetectedAt = now
        let pasteboard = NSPasteboard.general, count = NSPasteboard.general.changeCount
        if let data = Self.imageData(on: pasteboard) {
            guard pasteboard.changeCount == count else { return }
            clipboardForwarder.arm(changeCount: count)
            prepareImage(data, count: count, automatic: false)
        } else if let text = pasteboard.string(forType: .string), pasteboard.changeCount == count {
            clipboardPreparation?.cancel(); clipboardPreparation = nil
            clipboardForwarder.arm(changeCount: count)
            sendText(text)
        } else { delivery = "클립보드에 텍스트나 이미지가 없습니다." }
    }
    func sendImage(_ image: ClipboardImage) {
        guard lanReady else { delivery = "이미지는 LAN 고속 연결 후 보낼 수 있습니다. 같은 네트워크와 권한을 확인해 주세요."; return }
        guard image.format == .png || lan.acceptsJPEG else { delivery = "이 사진은 JPEG라 Galaxy 앱을 최신 버전으로 업데이트해야 보낼 수 있습니다."; return }
        sendLAN(kind: .image, bytes: image.data)
    }
    private func sendLAN(kind: LanProtocol.Kind, bytes: Data) {
        guard !waiting else { return }
        let observed = clipboardDetectedAt ?? now
        let accepted = lan.send(kind: kind, bytes: bytes) { [weak self] result in
            guard let self else { return }
            self.waiting = self.session?.waitingForContent == true || self.lan.sending || self.benchmarking
            switch result {
            case let .success(value):
                self.history.record(direction: .toPhone, kind: kind == .image ? .image : .text, payload: bytes)
                self.delivered += 1; self.progress = 1
                let copy: String
                switch value.copyStatus {
                case 1: copy = "S23 자동 복사 완료"
                case 2: copy = "수신 완료 · 잠금 해제 후 복사"
                case 3: copy = "수신 완료 · S23 복사 실패"
                default: copy = "수신 완료 · S23 복사 버튼 사용"
                }
                self.delivery = String(format: "%@ · %d바이트 · 전송 %.0fms · 감지 후 %.0fms", copy, bytes.count, value.seconds * 1000, (self.now - observed) * 1000)
                self.autoForwardStatus = "LAN 전달 확인됨 — 다음 복사를 기다립니다."
            case .failure: self.delivery = "LAN 전송 취소/실패 — 연결 후 새로 복사해 주세요."
            }
        }
        if accepted { sent += 1; waiting = true; progress = 0; delivery = "LAN 암호화 전송 중 · \(bytes.count)바이트" }
    }
    /// Also used by fixed-fixture integration probes; never reads an OS clipboard.
    func sendText(_ text: String) {
        if lanReady {
            guard let bytes = try? SecureProtocol.textBytes(text) else { delivery = "텍스트는 UTF-8 기준 64 KiB 이하여야 합니다."; return }
            sendLAN(kind: .text, bytes: bytes); return
        }
        guard authenticated, !waiting, let session else { return }
        guard !text.isEmpty, text.utf8.count <= SecureProtocol.maxText else { delivery = "1바이트 이상, UTF-8 기준 64 KiB 이하의 텍스트만 보낼 수 있습니다."; return }
        do {
            let events = try session.sendText(text, now: now)
            transferStarted = now
            pendingHistoryText = text
            sent += 1; waiting = true; progress = 0; delivery = "암호화된 텍스트 전송 중"
            try process(events)
        } catch { protocolFailure() }
    }
    func setAutomaticReceive(_ enabled: Bool) {
        automaticReceive = enabled
        UserDefaults.standard.set(enabled, forKey: "ClipboardBridge.automaticReceive")
    }
    private func writeRemoteClipboard(text: String?, image: ClipboardImage?) -> Bool {
        guard text != nil || image != nil else { return false }
        let board = NSPasteboard.general
        board.clearContents()
        let copied: Bool
        if let image { copied = Self.writeImage(image.data, to: board) }
        else { copied = board.setString(text!, forType: .string) }
        clipboardPreparation?.cancel(); clipboardPreparation = nil
        clipboardForwarder.arm(changeCount: board.changeCount)
        return copied
    }
    private static let jpegType = NSPasteboard.PasteboardType(UTType.jpeg.identifier)
    private static func imageData(on pasteboard: NSPasteboard) -> Data? {
        pasteboard.data(forType: .png) ?? pasteboard.data(forType: jpegType) ?? pasteboard.data(forType: .tiff)
    }
    /// The pasteboard must already be cleared. A JPEG photo is offered as JPEG plus TIFF, which every Mac app can paste.
    private static func writeImage(_ data: Data, to board: NSPasteboard) -> Bool {
        guard ClipboardImage.format(of: data) == .jpeg else { return board.setData(data, forType: .png) }
        guard let tiff = NSBitmapImageRep(data: data)?.tiffRepresentation else { return false }
        board.declareTypes([jpegType, .tiff], owner: nil)
        return board.setData(data, forType: jpegType) && board.setData(tiff, forType: .tiff)
    }
    func copyReceived() {
        guard canShare, hasReceivedItem else { return }
        delivery = writeRemoteClipboard(text: receivedText, image: receivedImage)
            ? "받은 내용을 Mac 클립보드에 복사했습니다. ⌘V로 붙여넣으세요." : "클립보드에 복사하지 못했습니다. 다시 눌러 주세요."
    }
    private func receivePhone(kind: LanProtocol.Kind, bytes: Data) async throws -> UInt8 {
        let image: ClipboardImage?, text: String?
        if kind == .phoneImage {
            let decode = Task.detached(priority: .userInitiated) {
                let image = try ClipboardImage(encoded: bytes)
                guard let source = CGImageSourceCreateWithData(bytes as CFData, nil),
                      let decoded = CGImageSourceCreateImageAtIndex(source, 0, [kCGImageSourceShouldCacheImmediately: true] as CFDictionary),
                      decoded.width == image.width, decoded.height == image.height else { throw SecureProtocol.Failure.invalid }
                try Task.checkCancellation()
                return image
            }
            image = try await withTaskCancellationHandler(operation: { try await decode.value }, onCancel: { decode.cancel() })
            text = nil
        } else {
            guard kind == .phoneText else { throw SecureProtocol.Failure.invalid }
            text = try SecureProtocol.strictText(bytes); image = nil
        }
        try Task.checkCancellation()
        guard lanReady else { throw SecureProtocol.Failure.notReady }
        receivedText = text; receivedImage = image; received += 1
        let status: UInt8 = automaticReceive ? (writeRemoteClipboard(text: text, image: image) ? 1 : 3) : 0
        history.record(direction: .toMac, kind: image == nil ? .text : .image, payload: bytes)
        delivery = status == 1 ? "Galaxy에서 받은 내용을 Mac에 자동 복사했습니다. ⌘V로 붙여넣으세요."
            : status == 3 ? "수신했지만 자동 복사하지 못했습니다. ‘받은 내용 복사’를 눌러 주세요." : "Galaxy에서 수신했습니다. ‘받은 내용 복사’를 눌러 주세요."
        return status
    }
    func copyHistory(_ id: UUID) {
        history.read(id) { [weak self] record in
            guard let self else { return }
            let board = NSPasteboard.general
            board.clearContents()
            let copied = record.kind == .text
                ? board.setString(String(data: record.payload, encoding: .utf8) ?? "", forType: .string)
                : Self.writeImage(record.payload, to: board)
            // Cancel stale conversion/pending work so copying history never echoes automatically.
            self.clipboardPreparation?.cancel(); self.clipboardPreparation = nil
            self.clipboardForwarder.arm(changeCount: board.changeCount)
            self.delivery = copied ? "기록을 복사했습니다. 원하는 앱에 붙여넣으세요." : "기록을 복사하지 못했습니다."
        }
    }
    func resendHistory(_ id: UUID) {
        history.read(id) { [weak self] record in
            guard let self, self.canShare, !self.waiting else { return }
            self.clipboardDetectedAt = self.now
            if record.kind == .text, let text = String(data: record.payload, encoding: .utf8) { self.sendText(text) }
            else if let image = try? ClipboardImage(encoded: record.payload) { self.sendImage(image) }
        }
    }
    private func process(_ events: [SecureSession.Event]) throws {
        for event in events {
            switch event {
            case let .send(message):
                let limit = min(244, selected?.maximumWriteValueLength(for: .withResponse) ?? 20,
                                selected?.maximumWriteValueLength(for: .withoutResponse) ?? 20)
                guard message.kind != .image || limit >= 20 else { throw SecureProtocol.Failure.invalid }
                try outbox.add(message, now: now, imageFrameLimit: limit)
            case .authenticated:
                authenticated = true; phase = .ready; phaseDeadline = nil
                status = "보안 연결됨 — 텍스트·이미지를 보낼 수 있습니다."
                reconnect.authenticated()
                if let id = selected?.identifier {
                    preferredPeer = id
                    UserDefaults.standard.set(id.uuidString, forKey: "ClipboardBridge.authenticatedPeer")
                }
                if autoForwardEnabled && !lanReady { armClipboardForwarder() }
            case let .text(text):
                receivedText = text; receivedImage = nil; received += 1
                history.record(direction: .toMac, kind: .text, payload: Data(text.utf8))
            case let .lanOffer(offer): lan.connect(offer)
            case .image: throw SecureProtocol.Failure.invalid // Images are Mac → Android only.
            case let .delivered(bytes):
                if let text = pendingHistoryText { history.record(direction: .toPhone, kind: .text, payload: Data(text.utf8)); pendingHistoryText = nil }
                delivered += 1; progress = 1
                let elapsed = max(0.001, now - (transferStarted ?? now))
                delivery = String(format: "수신 앱에 전달 완료 · %d바이트 · %.1f초 · %.1f KiB/s", bytes, elapsed, Double(bytes) / 1024 / elapsed)
                transferStarted = nil
                if autoForwardEnabled { autoForwardStatus = "전달 확인됨 — 다음 복사를 기다립니다." }
            }
        }
        // Runs on every tick. Publishing an unchanged value would still redraw every observing view.
        let busy = session?.waitingForContent == true || lan.sending || benchmarking
        if waiting != busy { waiting = busy }
        try pump()
    }
    private func pump() throws {
        guard ready, inFlight == nil, let selected, let rx, let session else { return }
        while let item = deferredWrite ?? outbox.next(session: session) {
            guard now - item.created < 600,
                  let type = SecureProtocol.PacketType(rawValue: item.bytes[1]),
                  selected.maximumWriteValueLength(for: .withResponse) >= item.bytes.count else { throw SecureProtocol.Failure.timeout }
            let response = writeWindow.requiresResponse(type: type, lastImagePart: item.index == item.total - 1,
                supported: rx.properties.contains(.writeWithoutResponse))
            if !response && !selected.canSendWriteWithoutResponse {
                deferredWrite = item
                if backpressureSince == nil { backpressureSince = now }
                return
            }
            deferredWrite = nil; backpressureSince = nil
            writeRequests += 1
            if SecureProtocol.isContent(item.kind), now >= nextProgressUpdate || item.final {
                nextProgressUpdate = now + 0.1
                progress = Double(item.index) / Double(item.total)
            }
            updateTransportStatus()
            if response {
                inFlight = item; inFlightSince = now
                selected.writeValue(item.bytes, for: rx, type: .withResponse)
                return
            }
            guard selected.maximumWriteValueLength(for: .withoutResponse) >= item.bytes.count else { throw SecureProtocol.Failure.invalid }
            writeWindow.queuedWithoutResponse()
            selected.writeValue(item.bytes, for: rx, type: .withoutResponse)
        }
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
    private func updateTransportStatus() {
        guard now >= nextTransportUpdate else { return }
        nextTransportUpdate = now + 0.25
        transportStatus = "쓰기 제출 \(writeRequests) · 응답 완료 \(writeCompletions) · 알림 \(notificationCount)" }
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
        if let since = backpressureSince, now - since >= 10 {
            failed("BLE 전송 버퍼 대기 시간이 초과되었습니다."); return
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
        writeWindow.responseCompleted()
        if item.final { session?.transportCompleted(id: item.id, now: now) }
        do { try pump() } catch { protocolFailure() }
    }
    func peripheral(_ peripheral: CBPeripheral, didModifyServices invalidatedServices: [CBService]) {
        guard peripheral === selected, invalidatedServices.contains(where: { $0.uuid == CBUUID(string: BleProtocol.service) }) else { return }
        failed("기기의 GATT 서비스가 변경되었습니다. 다시 연결해 주세요.")
    }
    func peripheralIsReady(toSendWriteWithoutResponse peripheral: CBPeripheral) {
        guard peripheral === selected else { return }
        do { try pump() } catch { protocolFailure() }
    }
}
