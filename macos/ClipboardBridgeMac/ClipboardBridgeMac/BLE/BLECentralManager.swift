import Foundation
import Combine
import CoreBluetooth
import AppKit
import ImageIO
import UniformTypeIdentifiers

/// Photos and files the user shared together on the phone, received so far.
struct ReceivedShare {
    let group: Data
    let started = Date()
    var items: [Int: SharedItem] = [:] // By position, so an item that is sent again replaces itself.
    /// The clipboard when the share began, or after its items were last put there. Any other value means the user has
    /// copied something since.
    var changeCount: Int
    var ordered: [SharedItem] { items.sorted { $0.key < $1.key }.map(\.value) }
    /// "사진 3장", "파일 2개" or both, with the particle that follows.
    var label: String {
        let photos = items.values.count { $0.photo != nil }, files = items.count - photos
        return files == 0 ? "사진 \(photos)장을" : photos == 0 ? "파일 \(files)개를" : "사진 \(photos)장과 파일 \(files)개를"
    }
}
/// The file that is arriving.
private struct IncomingFile {
    let file: ShareFile
    let token = UUID()
    let activity = ProcessInfo.processInfo.beginActivity(options: .userInitiated, reason: "Receiving a file") // No sleep, no App Nap.
    var bytes = 0
    var shown = -1
    func finish() { ProcessInfo.processInfo.endActivity(activity) }
}

struct DiscoveredPhone: Identifiable {
    let id: UUID
    let name: String
    let rssi: Int
}

@MainActor
final class BLECentralManager: NSObject, ObservableObject {
    @Published private(set) var status = "Galaxy와 연결하면 바로 주고받을 수 있어요."
    @Published private(set) var devices: [DiscoveredPhone] = []
    @Published private(set) var active = false
    @Published private(set) var ready = false
    @Published private(set) var authenticated = false
    @Published private(set) var hasPairing = false
    @Published private(set) var lanReady = false
    @Published private(set) var lanDiagnostic = ""
    @Published private(set) var lanStatus = "고속 연결을 기다리고 있어요."
    @Published private(set) var benchmarking = false
    @Published private(set) var benchmarkResult = ""
    let history: HistoryStore
    private let board: NSPasteboard
    let receivedFolder: ReceivedFolder
    private let files = ReceivedFiles()
    private var incomingFile: IncomingFile?
    private var pendingHistoryText: String?
    private let lan = LanClient()
    let fileSender: FileSender
    private var lanWired = false
    private var benchmarkTask: Task<Void, Never>?
    private var clipboardDetectedAt: TimeInterval?
    /// Tests pass their own history and pasteboard, so they never touch the user's.
    init(history: HistoryStore? = nil, board: NSPasteboard = .general, folder: ReceivedFolder? = nil) {
        self.history = history ?? HistoryStore(); self.board = board; receivedFolder = folder ?? ReceivedFolder()
        fileSender = FileSender(link: lan)
        super.init()
        fileSender.delivered = { [weak self] name, size in
            guard let self else { return }
            self.sent += 1; self.delivered += 1
            await self.history.afterBacklog()
            self.history.record(direction: .toPhone, kind: .file, payload: HistoryFile(name: name, size: size).body)
        }
    }
    var canShare: Bool { authenticated || lanReady }
    @Published private(set) var waiting = false
    @Published private(set) var sent = 0
    @Published private(set) var delivered = 0
    @Published private(set) var received = 0
    @Published private(set) var receivedImage: ClipboardImage?
    @Published private(set) var automaticReceive = UserDefaults.standard.object(forKey: "ClipboardBridge.automaticReceive") as? Bool ?? true
    @Published private var receivedShare: ReceivedShare?
    var hasReceivedItem: Bool { receivedText != nil || receivedImage != nil || receivedShare?.items.isEmpty == false }
    @Published private(set) var receivedText: String?
    @Published private(set) var delivery = "—"
    @Published private(set) var progress: Double = 0
    @Published private(set) var transportStatus = "쓰기 요청 0 · 완료 0 · 알림 0"
    @Published private(set) var lastConnectionFailure = ""
    @Published private(set) var autoForwardEnabled = UserDefaults.standard.bool(forKey: "ClipboardBridge.autoForward")
    @Published private(set) var autoForwardStatus = "연결되면 새로 복사한 내용을 자동으로 보낼 수 있어요."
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
    /// QR pairing. The code exists only in memory until a phone proves it knows it, so cancelling keeps the old pairing.
    @Published private(set) var pairingQR: String?
    @Published private(set) var pairedByQR = 0
    /// Bluetooth is off or not permitted, so waiting for a scan cannot succeed yet.
    @Published private(set) var radioNotice = ""
    private var offeredSecret: Data? { didSet { pairingQR = offeredSecret.map(PairingQR.payload) } }
    private var offerDeadline: TimeInterval = 0
    private var autoConnectionBeforeOffer = false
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
        lan.onPhonePayload = { [weak self] kind, bytes, group in
            guard let self else { throw SecureProtocol.Failure.notReady }
            return try await self.receivePhone(kind: kind, bytes: bytes, group: group)
        }
        lan.onPhoneEnded = { [weak self] in self?.dropIncomingFile() }
        Task { [files, folders = [receivedFolder.standard, receivedFolder.picked].compactMap { $0 }] in await files.removeLeftovers(in: folders) }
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
        benchmarking = true; waiting = true; benchmarkResult = "전송 속도를 재고 있어요. 클립보드 내용은 쓰지 않아요."
        benchmarkTask = Task { @MainActor [weak self] in
            guard let self else { return }
            defer { self.benchmarking = false; self.waiting = self.session?.waitingForContent == true || self.lan.sending }
            var summaries: [String] = []
            for size in [1_048_576, 4_194_304] {
                var samples: [Double] = []
                for _ in 0..<20 {
                    if Task.isCancelled { self.benchmarkResult = "속도 재기를 취소했어요."; return }
                    let result: Result<LanClient.Delivery, Error> = await withCheckedContinuation { continuation in
                        if !self.lan.send(kind: .probe, bytes: Data(repeating: 0xA5, count: size), completion: { continuation.resume(returning: $0) }) {
                            continuation.resume(returning: .failure(SecureProtocol.Failure.notReady))
                        }
                    }
                    guard case let .success(delivery) = result else { self.benchmarkResult = "속도를 재지 못했어요. 연결 상태를 확인해 주세요."; return }
                    samples.append(delivery.seconds)
                }
                let sorted = samples.sorted(), p95 = sorted[18]
                summaries.append(String(format: "%dMB · 느린 쪽 5%% 경계 %.0fms · 평균 초당 %.1fMB", size / 1_048_576, p95 * 1000, Double(size) / 1_048_576 / (samples.reduce(0,+) / Double(samples.count))))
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
            autoForwardStatus = enabled ? "연결되면 그때부터 새로 복사한 내용을 보내요." : "자동 보내기가 꺼져 있어요."
        }
    }
    private func armClipboardForwarder() {
        // Do not read/send whatever happened to be copied before opting in or connecting.
        clipboardForwarder.arm(changeCount: board.changeCount)
        nextClipboardPoll = now + (lanReady ? 0.1 : 0.25)
        autoForwardStatus = "자동 보내기가 켜져 있어요. 새로 복사한 내용부터 보내요."
    }
    private func pollClipboard() {
        guard canShare, autoForwardEnabled, now >= nextClipboardPoll else { return }
        nextClipboardPoll = now + (lanReady ? 0.1 : 0.25)
        let pasteboard = board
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
                case .text, .image: autoForwardStatus = waiting ? "지금 보내는 것이 끝나면 방금 복사한 내용을 보내요." : "새로 복사한 내용이 있어요."
                case .emptyOrNonText: autoForwardStatus = "방금 복사한 것은 텍스트나 이미지가 아니라서 보내지 않았어요."
                case .tooLarge: autoForwardStatus = "텍스트가 너무 길어 보내지 않았어요. 한 번에 64KB(한글 약 2만 자)까지 보낼 수 있어요."
                }
            }
        }
        if let item = clipboardForwarder.takeItem(now: now, canSend: !waiting, imagesAllowed: lanReady, debounce: lanReady ? 0.05 : 0.3) {
            // Checked here, after the debounce: some apps add the mark a moment after the text.
            guard !ClipboardForwarder.isPrivate(types: pasteboard.types?.map(\.rawValue) ?? []) else {
                autoForwardStatus = "비밀번호처럼 숨겨야 하는 내용이라 보내지 않았어요. 필요하면 ‘클립보드 보내기’를 눌러 주세요."
                return
            }
            autoForwardStatus = "새로 복사한 내용을 보내고 있어요."
            switch item { case let .text(text): sendText(text); case let .image(image): sendImage(image) }
        }
    }
    private func prepareImage(_ data: Data, count: Int, automatic: Bool) {
        clipboardPreparation?.cancel()
        let connection = generation
        if automatic { autoForwardStatus = "이미지를 보내기 좋은 크기로 줄이고 있어요." } else { delivery = "이미지를 보내기 좋은 크기로 줄이고 있어요." }
        let allowJPEG = lan.acceptsJPEG
        clipboardPreparation = Task { [weak self] in
            let conversion = Task.detached(priority: .userInitiated) { try? ClipboardImage.prepare(data, highSpeed: true, allowJPEG: allowJPEG) }
            let image = await withTaskCancellationHandler(operation: { await conversion.value }, onCancel: { conversion.cancel() })
            guard let self, !Task.isCancelled, self.generation == connection, self.canShare,
                  board.changeCount == count, !automatic || self.autoForwardEnabled else { return }
            self.clipboardPreparation = nil
            guard let image else {
                if automatic { self.autoForwardStatus = "이미지를 읽지 못했거나 너무 커서 보내지 못했어요." }
                else { self.delivery = "이미지를 읽지 못했거나 너무 커서 보내지 못했어요." }
                return
            }
            if automatic {
                self.clipboardForwarder.observe(changeCount: count, image: image, now: self.now)
                self.autoForwardStatus = self.waiting ? "지금 보내는 것이 끝나면 방금 복사한 이미지를 보내요." : "이미지를 보낼 준비가 됐어요."
            } else { self.sendImage(image) }
        }
    }

    func loadPairing() {
        setupLAN()
        history.start()
        guard !credentialsLoaded else { return }
        do {
            secret = try pairingStore.load(); hasPairing = secret != nil; credentialsLoaded = true
            status = hasPairing ? "‘연결 시작’을 누르면 Galaxy와 연결돼요." : "QR로 Galaxy와 연결해 주세요."
        } catch { status = "키체인에서 연결 정보를 불러오지 못했어요. 앱을 다시 열어 키체인 접근을 허용하거나, QR로 다시 연결해 주세요." }
    }
    func savePairing(_ code: String) -> Bool {
        let value: Data
        do { value = try SecureProtocol.parseSecret(code) }
        catch { status = "코드를 확인해 주세요. 숫자와 영문 A–F로 된 32자리여야 해요."; return false }
        do {
            stop()
            try pairingStore.save(value)
            secret = value; hasPairing = true; credentialsLoaded = true
            status = "연결 코드를 저장했어요. Galaxy를 찾고 있어요."
            return true
        } catch { status = "연결 코드를 저장하지 못했어요. 키체인 접근을 허용한 뒤 다시 저장해 주세요."; return false }
    }
    /// Shows a fresh code and looks for the phone that scans it.
    func beginQRPairing() {
        loadPairing()
        let previous = offeredSecret == nil ? autoConnectionEnabled : autoConnectionBeforeOffer
        lan.stop(reason: "QR 스캔을 기다리고 있어요.", forgetOffer: true)
        autoConnectionBeforeOffer = previous
        offeredSecret = SecureProtocol.randomBytes(16)
        offerDeadline = now + PairingQR.lifetime
        autoConnectionEnabled = true // Not persisted: only a completed pairing changes the stored preference.
        reconnect.enable(now: now)
        lastConnectionFailure = ""
        retryNow()
    }
    func cancelQRPairing(reason: String = "QR 연결을 취소했어요.") {
        guard offeredSecret != nil else { return }
        let resume = autoConnectionBeforeOffer && secret != nil
        offeredSecret = nil
        autoConnectionEnabled = autoConnectionBeforeOffer
        reconnect.disable()
        shutdown(reason: reason)
        if resume { reconnect.enable(now: now); retryNow() }
    }
    private func completeQRPairing() {
        guard let value = offeredSecret else { return }
        offeredSecret = nil
        secret = value; hasPairing = true; credentialsLoaded = true
        UserDefaults.standard.set(true, forKey: "ClipboardBridge.autoConnection")
        do { try pairingStore.save(value) }
        catch { status = "연결됐지만 키체인에 저장하지 못했어요. 앱을 다시 켜면 QR로 한 번 더 연결해야 해요." }
        pairedByQR += 1
    }
    func forgetPairing() {
        stop()
        do { try pairingStore.clear(); secret = nil; hasPairing = false; preferredPeer = nil; UserDefaults.standard.removeObject(forKey: "ClipboardBridge.authenticatedPeer"); status = "연결 코드를 삭제했어요." }
        catch { status = "연결 코드를 삭제하지 못했어요. 다시 시도해 주세요." }
    }
    func startBackground() {
        loadPairing()
        if autoConnectionEnabled { setAutoConnection(true) }
    }
    func setAutoConnection(_ enabled: Bool) {
        // An explicit choice ends a pending QR; its code is worthless from here on.
        offeredSecret = nil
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
            shutdown(reason: "연결을 껐어요. 자동 연결을 켜면 다시 연결돼요.")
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
        cancelQRPairing(reason: "Mac이 잠들어 QR 연결을 취소했어요.")
        lan.stop(reason: "Mac이 깨어나면 고속 연결을 다시 할게요.", forgetOffer: true)
        reconnect.suspend()
        clearConnection()
        phase = .waiting; active = autoConnectionEnabled
        status = "Mac이 깨어나면 자동으로 다시 연결할게요."
        if !active { cancelTicker() }
    }
    func systemDidWake() {
        guard reconnect.sleeping else { return }
        reconnect.wake(now: now)
        guard autoConnectionEnabled else { status = "자동 연결이 꺼져 있어요."; return }
        active = true; phase = .waiting
        status = "블루투스가 준비되면 다시 연결할게요."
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
        guard (offeredSecret ?? secret) != nil else {
            active = autoConnectionEnabled; phase = .waiting
            reconnect.waitForEvent()
            if !active { cancelTicker() }
            return
        }
        active = true; phase = .bluetooth
        status = "블루투스를 확인하고 있어요."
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
        phase = .connecting; phaseDeadline = now + 15; status = "Galaxy에 연결하고 있어요."
        central.connect(peripheral)
    }
    /// User pause: persistent, so waking/relaunching cannot silently undo it.
    func stop(reason: String = "연결을 껐어요. ‘다시 연결’을 누르면 다시 연결돼요.") {
        setAutoConnection(false)
        status = reason
    }
    /// App termination releases resources, preserving the next-login preference.
    func shutdown(reason: String = "앱을 종료했어요.") {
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
            autoForwardStatus = autoForwardEnabled ? "연결되면 그때부터 새로 복사한 내용을 보내요." : "자동 보내기가 꺼져 있어요."
            if waiting { delivery = "연결이 끊겨 보내지 못했어요." }
        }
        waiting = lan.sending || benchmarking; ready = false; authenticated = false
    }
    private func failed(_ reason: String, authenticationFailure: Bool = false) {
        lastConnectionFailure = reason
        // Until the phone scans the QR it still answers with its old code, so look again soon instead of backing off.
        let pairing = offeredSecret != nil
        let cooldown = pairing ? PeerCandidates.pairingCooldown(visible: devices.count) : authenticationFailure ? 60 : 5
        if let selected { candidates.reject(selected.identifier, until: now + cooldown) }
        clearConnection()
        if autoConnectionEnabled {
            if pairing { reconnect.enable(now: now) }
            reconnect.failed(now: now)
            active = true; phase = .waiting
            status = pairing ? "Galaxy가 QR을 스캔하기를 기다리고 있어요." : reason + " 자동으로 다시 시도할게요."
            ensureTicker()
        } else if lanReady {
            active = true; phase = .waiting; status = reason + " 고속 연결은 그대로예요."
            ensureTicker()
        } else {
            cancelTicker(); active = false; phase = .idle; status = reason
        }
    }
    private func waitForRadio(_ reason: String) {
        clearConnection(keepCentral: autoConnectionEnabled)
        reconnect.waitForEvent()
        active = autoConnectionEnabled || lanReady; phase = .waiting; status = reason; radioNotice = reason
        if !active { cancelTicker() }
    }
    func sendClipboard() {
        guard canShare, !waiting else { return }
        clipboardDetectedAt = now
        let pasteboard = board, count = board.changeCount
        if let data = Self.imageData(on: pasteboard) {
            guard pasteboard.changeCount == count else { return }
            clipboardForwarder.arm(changeCount: count)
            prepareImage(data, count: count, automatic: false)
        } else if let text = pasteboard.string(forType: .string), pasteboard.changeCount == count {
            clipboardPreparation?.cancel(); clipboardPreparation = nil
            clipboardForwarder.arm(changeCount: count)
            sendText(text)
        } else { delivery = "복사해 둔 텍스트나 이미지가 없어요." }
    }
    func sendImage(_ image: ClipboardImage) {
        guard lanReady else { delivery = "이미지는 고속 연결됐을 때 보낼 수 있어요. Galaxy와 같은 네트워크에 연결해 주세요."; return }
        guard image.format == .png || lan.acceptsJPEG else { delivery = "이 사진을 보내려면 Galaxy 앱을 최신 버전으로 업데이트해 주세요."; return }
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
                case 1: copy = "Galaxy에 복사됐어요"
                case 2: copy = "Galaxy에 도착했어요. 잠금을 풀면 복사돼요"
                case 3: copy = "Galaxy에 도착했지만 복사하지 못했어요"
                default: copy = "Galaxy에 도착했어요. Galaxy에서 ‘받은 내용 복사’를 눌러 주세요"
                }
                self.delivery = "\(copy) · \(sizeText(bytes.count)) · \(durationText(self.now - observed))"
                self.autoForwardStatus = "잘 도착했어요. 다음에 복사하는 내용을 기다리고 있어요."
            case .failure: self.delivery = "보내지 못했어요. 연결을 확인하고 다시 복사해 주세요."
            }
        }
        if accepted { sent += 1; waiting = true; progress = 0; delivery = "Galaxy로 보내고 있어요 · \(sizeText(bytes.count))" }
    }
    /// Also used by fixed-fixture integration probes; never reads an OS clipboard.
    func sendText(_ text: String) {
        if lanReady {
            guard let bytes = try? SecureProtocol.textBytes(text) else { delivery = "텍스트는 한 번에 64KB(한글 약 2만 자)까지 보낼 수 있어요."; return }
            sendLAN(kind: .text, bytes: bytes); return
        }
        guard authenticated, !waiting, let session else { return }
        guard !text.isEmpty, text.utf8.count <= SecureProtocol.maxText else { delivery = "텍스트는 한 번에 64KB(한글 약 2만 자)까지 보낼 수 있어요."; return }
        do {
            let events = try session.sendText(text, now: now)
            transferStarted = now
            pendingHistoryText = text
            sent += 1; waiting = true; progress = 0; delivery = "텍스트를 보내고 있어요."
            try process(events)
        } catch { protocolFailure() }
    }
    func setAutomaticReceive(_ enabled: Bool) {
        automaticReceive = enabled
        UserDefaults.standard.set(enabled, forKey: "ClipboardBridge.automaticReceive")
    }
    private func writeRemoteClipboard(text: String?, image: ClipboardImage?) -> Bool {
        guard text != nil || image != nil else { return false }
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
        if let share = receivedShare {
            let copied = copyShared(share.ordered)
            if copied > 0 { receivedShare?.changeCount = board.changeCount }
            delivery = copied == share.items.count ? "\(share.label) 복사했어요. ⌘V로 붙여넣으세요."
                : copied > 0 ? "\(share.items.count)개 중 \(copied)개를 복사했어요. 나머지는 옮겼거나 지워서 찾을 수 없어요."
                : "받은 지 오래되었거나 옮겨서 복사하지 못했어요. 공유 기록이나 받은 파일 폴더에서 찾아 주세요."
            return
        }
        delivery = writeRemoteClipboard(text: receivedText, image: receivedImage)
            ? "복사했어요. ⌘V로 붙여넣으세요." : "복사하지 못했어요. 다시 눌러 주세요."
    }
    /// Items shared together belong to one share. Its first item decides which clipboard it may replace.
    private func join(_ group: Data) {
        guard receivedShare?.group != group else { return }
        receivedShare = ReceivedShare(group: group, changeCount: board.changeCount)
        receivedText = nil; receivedImage = nil
    }
    func receivePhoto(_ image: ClipboardImage, _ position: ShareGroup) async -> UInt8 {
        join(position.id)
        var stored = true
        if receivedShare?.items[position.index] == nil {
            let id = UUID(), name = HistorySummary.groupFileName(for: receivedShare!.started, index: position.index, format: image.format)
            received += 1
            stored = await history.receivePhoto(image, id: id, name: name)
            guard receivedShare?.group == position.id else { return 0 }
            if stored { receivedShare?.items[position.index] = .photo(id) }
        }
        return copyShare(complete: stored)
    }
    /// Puts everything of the share received so far on the clipboard, unless the user has copied something else meanwhile.
    private func copyShare(complete: Bool) -> UInt8 {
        guard let share = receivedShare else { return 0 }
        guard automaticReceive, share.changeCount == board.changeCount else {
            delivery = "Galaxy에서 \(share.label) 받았어요. ‘받은 내용 복사’를 눌러 주세요."
            return 0
        }
        let copied = copyShared(share.ordered)
        receivedShare?.changeCount = board.changeCount
        guard complete, copied == share.items.count else {
            delivery = "받았지만 모두 복사하지는 못했어요. 공유 기록에서 골라 복사해 주세요."
            return 3
        }
        delivery = "Galaxy에서 받은 \(share.label) 복사했어요. ⌘V로 \(copied > 1 ? "한 번에 " : "")붙여넣으세요."
        return 1
    }
    private func copyShared(_ items: [SharedItem]) -> Int {
        let copied = history.copyFiles(items, to: board)
        clipboardPreparation?.cancel(); clipboardPreparation = nil
        clipboardForwarder.arm(changeCount: board.changeCount)
        return copied
    }
    /// A file arrives as an announcement, its parts and an end. The status answers each of them.
    func receiveFile(_ kind: LanProtocol.Kind, _ bytes: Data) async throws -> UInt8 {
        if kind == .phoneFile {
            let file = try ShareFile(body: bytes)
            dropIncomingFile(); join(file.group.id)
            let incoming = IncomingFile(file: file); incomingFile = incoming
            receivedFolder.refresh()
            guard await files.begin(file, token: incoming.token, in: receivedFolder.url) else {
                if incomingFile?.token == incoming.token { dropIncomingFile() }
                delivery = "파일을 저장하지 못했어요. Mac의 저장 공간과 받은 파일 폴더를 확인해 주세요."
                return ShareFile.notSaved
            }
            showIncoming()
            return 0
        }
        guard let incoming = incomingFile else { throw SecureProtocol.Failure.invalid }
        if kind == .phoneFilePart {
            guard try await files.append(bytes) else {
                delivery = "파일을 저장하지 못했어요. Mac의 저장 공간을 확인해 주세요."
                return ShareFile.notSaved
            }
            incomingFile?.bytes += bytes.count; showIncoming()
            return 0
        }
        let result = try await files.end(ShareFile.End(body: bytes))
        incomingFile?.finish(); incomingFile = nil
        switch result {
        case let .saved(url):
            received += 1
            history.record(direction: .toMac, kind: .file, payload: HistoryFile(name: url.lastPathComponent, size: incoming.bytes).body)
            guard receivedShare?.group == incoming.file.group.id else { return 0 }
            receivedShare?.items[incoming.file.group.index] = .file(url)
            return copyShare(complete: true)
        case .discarded: delivery = "Galaxy에서 파일 보내기를 멈췄어요."; return 0
        case .failed: delivery = "파일을 저장하지 못했어요. Mac의 저장 공간과 받은 파일 폴더를 확인해 주세요."; return ShareFile.notSaved
        }
    }
    private func showIncoming() {
        guard let incoming = incomingFile else { return }
        // A large file arrives in hundreds of parts. The screen does not need more than a hundred steps.
        let step = incoming.file.size.map { $0 > 0 ? incoming.bytes * 100 / $0 : 100 } ?? incoming.bytes / (10 * 1_048_576)
        guard step != incoming.shown else { return }
        incomingFile?.shown = step
        delivery = "Galaxy에서 파일을 받고 있어요 · " + (incoming.file.size.map { "\(sizeText($0)) 중 " } ?? "") + sizeText(incoming.bytes)
    }
    private func dropIncomingFile() {
        guard let incoming = incomingFile else { return }
        incoming.finish(); incomingFile = nil
        delivery = "연결이 끊겨 파일을 다 받지 못했어요."
        Task { [files] in await files.abandon(incoming.token) }
    }
    private func receivePhone(kind: LanProtocol.Kind, bytes: Data, group: ShareGroup?) async throws -> UInt8 {
        if [.phoneFile, .phoneFilePart, .phoneFileEnd].contains(kind) { return try await receiveFile(kind, bytes) }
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
        if let group, let image { return await receivePhoto(image, group) }
        receivedText = text; receivedImage = image; receivedShare = nil; received += 1
        let status: UInt8 = automaticReceive ? (writeRemoteClipboard(text: text, image: image) ? 1 : 3) : 0
        history.record(direction: .toMac, kind: image == nil ? .text : .image, payload: bytes)
        delivery = status == 1 ? "Galaxy에서 받은 내용을 복사했어요. ⌘V로 붙여넣으세요."
            : status == 3 ? "받았지만 자동으로 복사하지 못했어요. ‘받은 내용 복사’를 눌러 주세요." : "Galaxy에서 새 내용을 받았어요. ‘받은 내용 복사’를 눌러 주세요."
        return status
    }
    func copyHistory(_ id: UUID) {
        history.read(id) { [weak self] record in
            guard let self else { return }
            if record.kind == .file { self.copyHistoryFile(record); return }
            board.clearContents()
            let copied = record.kind == .text
                ? board.setString(String(data: record.payload, encoding: .utf8) ?? "", forType: .string)
                : Self.writeImage(record.payload, to: board)
            // Cancel stale conversion/pending work so copying history never echoes automatically.
            self.clipboardPreparation?.cancel(); self.clipboardPreparation = nil
            self.clipboardForwarder.arm(changeCount: board.changeCount)
            self.delivery = copied ? "복사했어요. 원하는 앱에 붙여넣으세요." : "기록을 복사하지 못했어요."
        }
    }
    private func copyHistoryFile(_ record: HistoryRecord) {
        guard let url = receivedFile(record.summary) else { return }
        delivery = copyShared([.file(url)]) == 1 ? "복사했어요. 원하는 앱에 붙여넣으세요." : "기록을 복사하지 못했어요."
    }
    func revealHistoryFile(_ row: HistorySummary) {
        if let url = receivedFile(row) { NSWorkspace.shared.activateFileViewerSelecting([url]) }
    }
    private func receivedFile(_ row: HistorySummary) -> URL? {
        let url = receivedFolder.existing(row.preview, size: row.bytes)
        if url == nil { delivery = "파일을 옮겼거나 지워서 찾을 수 없어요." }
        return url
    }
    func copyHistoryImages(_ ids: [UUID]) {
        guard ids.count > 1 else { ids.first.map(copyHistory); return }
        let copied = copyShared(ids.map(SharedItem.photo))
        delivery = copied > 0 ? "이미지 \(copied)장을 복사했어요. 원하는 앱에 붙여넣으세요." : "기록을 복사하지 못했어요."
    }
    func resendHistory(_ id: UUID) {
        history.read(id) { [weak self] record in
            guard let self, self.canShare, !self.waiting else { return }
            self.clipboardDetectedAt = self.now
            if record.kind == .text, let text = String(data: record.payload, encoding: .utf8) { self.sendText(text) }
            else if record.kind == .image, let image = try? ClipboardImage(encoded: record.payload) { self.sendImage(image) }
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
                status = "Galaxy와 안전하게 연결됐어요."
                completeQRPairing()
                reconnect.authenticated()
                if let id = selected?.identifier {
                    preferredPeer = id
                    UserDefaults.standard.set(id.uuidString, forKey: "ClipboardBridge.authenticatedPeer")
                }
                if autoForwardEnabled && !lanReady { armClipboardForwarder() }
            case let .text(text):
                receivedText = text; receivedImage = nil; receivedShare = nil; received += 1
                history.record(direction: .toMac, kind: .text, payload: Data(text.utf8))
            case let .lanOffer(offer): lan.connect(offer)
            case .image: throw SecureProtocol.Failure.invalid // Images are Mac → Android only.
            case let .delivered(bytes):
                if let text = pendingHistoryText { history.record(direction: .toPhone, kind: .text, payload: Data(text.utf8)); pendingHistoryText = nil }
                delivered += 1; progress = 1
                let elapsed = max(0.001, now - (transferStarted ?? now))
                delivery = "Galaxy에 도착했어요 · \(sizeText(bytes)) · \(durationText(elapsed))"
                transferStarted = nil
                if autoForwardEnabled { autoForwardStatus = "잘 도착했어요. 다음에 복사하는 내용을 기다리고 있어요." }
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
        guard data.first == 2 else { failed("두 앱의 버전이 맞지 않아요. Mac과 Galaxy 앱을 모두 업데이트해 주세요."); return }
        do {
            guard let session else { throw SecureProtocol.Failure.notReady }
            try process(session.receive(SecureProtocol.decode(data), now: now))
        } catch { protocolFailure() }
    }
    private func protocolFailure() {
        failed(authenticated ? "안전하게 주고받지 못해 연결을 끊었어요." : "내 Galaxy인지 확인하지 못했어요. 계속되면 QR로 다시 연결해 주세요.", authenticationFailure: !authenticated)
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
        if offeredSecret != nil, now >= offerDeadline {
            cancelQRPairing(reason: "QR을 쓸 수 있는 시간이 지났어요. ‘QR 코드 보기’를 다시 눌러 주세요."); return
        }
        if phase == .waiting, reconnect.isDue(now: now) { beginAttempt(); return }
        if let deadline = phaseDeadline, now >= deadline {
            if phase == .scanning, !autoConnectionEnabled, !devices.isEmpty {
                central?.stopScan(); phase = .choosing; phaseDeadline = nil; status = "찾은 휴대폰 중에서 내 Galaxy를 골라 주세요."
            } else { failed(phase == .authenticating ? "내 Galaxy인지 확인하는 데 너무 오래 걸렸어요." : phase == .scanning ? "근처에서 Galaxy를 찾지 못했어요. Galaxy 앱이 켜져 있는지 확인해 주세요." : "블루투스 연결 준비가 너무 오래 걸렸어요.") }
            return
        }
        if autoConnectionEnabled, phase == .scanning, now >= chooseAfter,
           let id = candidates.choose(devices.map { ($0.id, $0.rssi) }, preferred: offeredSecret == nil ? preferredPeer : nil, now: now) {
            connect(to: id)
        }
        if let item = inFlight, now - inFlightSince >= 10 || now - item.created >= 600 {
            failed("Galaxy의 응답이 너무 늦어 연결을 끊었어요(GATT 쓰기)."); return
        }
        if let since = backpressureSince, now - since >= 10 {
            failed("블루투스로 보내는 데 너무 오래 걸려 연결을 끊었어요(전송 버퍼)."); return
        }
        if phase == .ready, selected?.state != .connected { failed("연결이 끊겼어요."); return }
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
            if !radioNotice.isEmpty { radioNotice = "" }
            if phase == .bluetooth {
                phase = .scanning; phaseDeadline = now + 15; chooseAfter = now + 2; status = "근처에서 Galaxy를 찾고 있어요. Galaxy 앱이 켜져 있어야 해요."
                central.scanForPeripherals(withServices: [CBUUID(string: BleProtocol.service)], options: [CBCentralManagerScanOptionAllowDuplicatesKey: false])
            } else if phase == .waiting, autoConnectionEnabled, !reconnect.sleeping {
                reconnect.requestNow(now: now)
            }
        case .unauthorized: waitForRadio("시스템 설정 → 개인정보 보호 및 보안 → 블루투스에서 ClipboardBridge를 허용해 주세요.")
        case .poweredOff: waitForRadio("Mac의 블루투스가 꺼져 있어요. 켜면 자동으로 연결할게요.")
        case .unsupported: waitForRadio("이 Mac은 저전력 블루투스를 지원하지 않아 연결할 수 없어요.")
        case .resetting: waitForRadio("블루투스가 다시 켜지고 있어요. 준비되면 자동으로 연결할게요.")
        case .unknown: break
        @unknown default: failed("블루투스 상태를 확인하지 못했어요.")
        }
    }
    func centralManager(_ central: CBCentralManager, didDiscover peripheral: CBPeripheral, advertisementData: [String: Any], rssi RSSI: NSNumber) {
        guard central === self.central, phase == .scanning, advertisementData[CBAdvertisementDataIsConnectable] as? Bool != false else { return }
        guard peripherals.count < 32 || peripherals[peripheral.identifier] != nil else { return }
        peripherals[peripheral.identifier] = peripheral
        let name = advertisementData[CBAdvertisementDataLocalNameKey] as? String ?? "Galaxy (\(peripheral.identifier.uuidString.prefix(4)))"
        let device = DiscoveredPhone(id: peripheral.identifier, name: name, rssi: RSSI.intValue)
        if let index = devices.firstIndex(where: { $0.id == device.id }) { devices[index] = device } else { devices.append(device) }
    }
    func centralManager(_ central: CBCentralManager, didConnect peripheral: CBPeripheral) {
        guard central === self.central, peripheral === selected, phase == .connecting else { return }
        phase = .discovering; phaseDeadline = now + 15; status = "Galaxy의 ClipboardBridge를 확인하고 있어요."
        peripheral.discoverServices([CBUUID(string: BleProtocol.service)])
    }
    func centralManager(_ central: CBCentralManager, didFailToConnect peripheral: CBPeripheral, error: Error?) {
        guard central === self.central, peripheral === selected else { return }; failed("Galaxy에 연결하지 못했어요. Galaxy 앱이 켜져 있는지 확인해 주세요.")
    }
    func centralManager(_ central: CBCentralManager, didDisconnectPeripheral peripheral: CBPeripheral, error: Error?) {
        guard central === self.central, peripheral === selected else { return }; failed("연결이 끊겼어요.")
    }
}

extension BLECentralManager: @preconcurrency CBPeripheralDelegate {
    func peripheral(_ peripheral: CBPeripheral, didDiscoverServices error: Error?) {
        guard peripheral === selected, phase == .discovering else { return }
        guard error == nil, let service = peripheral.services?.first(where: { $0.uuid == CBUUID(string: BleProtocol.service) }) else { failed("Galaxy에서 ClipboardBridge를 찾지 못했어요(GATT 서비스)."); return }
        peripheral.discoverCharacteristics([CBUUID(string: BleProtocol.rx), CBUUID(string: BleProtocol.tx)], for: service)
    }
    func peripheral(_ peripheral: CBPeripheral, didDiscoverCharacteristicsFor service: CBService, error: Error?) {
        guard peripheral === selected, phase == .discovering, service.uuid == CBUUID(string: BleProtocol.service) else { return }
        guard error == nil, let secret = offeredSecret ?? secret,
              let rx = service.characteristics?.first(where: { $0.uuid == CBUUID(string: BleProtocol.rx) }), rx.properties.contains(.write),
              let tx = service.characteristics?.first(where: { $0.uuid == CBUUID(string: BleProtocol.tx) }), tx.properties.contains(.notify) else { failed("Galaxy 앱과 맞지 않아요. 두 앱을 모두 업데이트해 주세요(GATT 특성)."); return }
        self.rx = rx; self.tx = tx
        do { let session = try SecureSession(secret: secret, role: .mac); self.session = session; try process(session.start()) }
        catch { protocolFailure(); return }
        status = "안전한 연결을 준비하고 있어요."; peripheral.setNotifyValue(true, for: tx)
    }
    func peripheral(_ peripheral: CBPeripheral, didUpdateNotificationStateFor characteristic: CBCharacteristic, error: Error?) {
        guard peripheral === selected, matches(characteristic, expected: tx) else { return }
        guard error == nil, characteristic.isNotifying else { failed("Galaxy의 소식을 받을 수 없어 연결을 끊었어요(알림 구독)."); return }
        guard !ready else { return }
        ready = true; phase = .authenticating; phaseDeadline = now + 30; status = "내 Galaxy가 맞는지 확인하고 있어요."
        do { try pump() } catch { protocolFailure() }
    }
    func peripheral(_ peripheral: CBPeripheral, didUpdateValueFor characteristic: CBCharacteristic, error: Error?) {
        guard peripheral === selected, matches(characteristic, expected: tx) else { return }
        notificationCount += 1; updateTransportStatus()
        guard error == nil, let data = characteristic.value else { failed("Galaxy에서 온 내용을 받지 못했어요(알림)."); return }; receive(data)
    }
    func peripheral(_ peripheral: CBPeripheral, didWriteValueFor characteristic: CBCharacteristic, error: Error?) {
        guard peripheral === selected, matches(characteristic, expected: rx), let item = inFlight else { return }
        inFlight = nil; writeCompletions += 1; updateTransportStatus()
        guard error == nil else { failed("Galaxy로 보내지 못했어요(GATT 쓰기)."); return }
        writeWindow.responseCompleted()
        if item.final { session?.transportCompleted(id: item.id, now: now) }
        do { try pump() } catch { protocolFailure() }
    }
    func peripheral(_ peripheral: CBPeripheral, didModifyServices invalidatedServices: [CBService]) {
        guard peripheral === selected, invalidatedServices.contains(where: { $0.uuid == CBUUID(string: BleProtocol.service) }) else { return }
        failed("Galaxy 앱이 다시 시작돼 연결이 끊겼어요.")
    }
    func peripheralIsReady(toSendWriteWithoutResponse peripheral: CBPeripheral) {
        guard peripheral === selected else { return }
        do { try pump() } catch { protocolFailure() }
    }
}
