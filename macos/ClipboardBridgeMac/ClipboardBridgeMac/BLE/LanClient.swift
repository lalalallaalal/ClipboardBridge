import Foundation
import Network
import Security
import CryptoKit

@MainActor
final class LanClient: FileLink {
    struct Delivery { let seconds: TimeInterval; let copyStatus: UInt8 }
    private struct Pending {
        let id: UInt32
        let kind: LanProtocol.Kind
        let digest: Data
        let started: TimeInterval
        let completion: (Result<Delivery, Error>) -> Void
    }
    private(set) var ready = false
    /// The phone advertised JPEG support in the offer this connection was made from.
    var acceptsJPEG: Bool { ready && offer?.supportsJPEG == true }
    private(set) var sending = false
    private(set) var status = "고속 연결을 기다리고 있어요."
    private(set) var progress: Double = 0
    private(set) var diagnostic = ""
    var onPhonePayload: ((LanProtocol.Kind, Data, ShareGroup?) async throws -> UInt8)?
    /// The link is gone, so a file that was arriving will not be completed.
    var onPhoneEnded: (() -> Void)?
    private static let phoneItems: [LanProtocol.Kind] = [.phoneText, .phoneImage, .phoneGroup, .phoneFile, .phoneFilePart, .phoneFileEnd]
    private var incomingID: UInt64 = 1
    private var incomingGroup: ShareGroup?
    private var announcement: UInt32?
    private var incomingTask: Task<Void, Never>?
    var onChange: (() -> Void)?
    private var connection: NWConnection?
    private var offer: LanOffer?
    /// In the order they were sent, which is also the order of the answers. Text or a picture may go between the parts of
    /// a file, so copying keeps working while a large file is on its way.
    private var pending: [Pending] = []
    private var phoneFeatures: Int?
    private var connectedAt: TimeInterval = 0
    var acceptsFiles: Bool { ready && (phoneFeatures ?? 0) & LanFeatures.phoneFiles != 0 }
    /// Older phones never answer, so silence counts as an answer after a moment.
    var featuresSettled: Bool { phoneFeatures != nil || now - connectedAt > 1.5 }
    private var helloSent = false
    private var nextID: UInt32 = 1
    private var epoch = 0
    private var timeout: Task<Void, Never>?
    private var heartbeat: Task<Void, Never>?
    private var lastResponse = ProcessInfo.processInfo.systemUptime
    private var now: TimeInterval { ProcessInfo.processInfo.systemUptime }

    func connect(_ offer: LanOffer) {
        // BLE database changes do not interrupt an already authenticated TLS channel.
        if ready || (connection != nil && self.offer == offer) { return }
        stop(reason: "고속 연결을 준비하고 있어요.")
        self.offer = offer
        let attempt = epoch
        let tls = NWProtocolTLS.Options()
        sec_protocol_options_set_min_tls_protocol_version(tls.securityProtocolOptions, .TLSv13)
        let expected = offer.certificateHash
        sec_protocol_options_set_verify_block(tls.securityProtocolOptions, { @Sendable _, trust, complete in
            let reference = sec_trust_copy_ref(trust).takeRetainedValue()
            guard let chain = SecTrustCopyCertificateChain(reference) as? [SecCertificate], let leaf = chain.first else { complete(false); return }
            complete(Data(SHA256.hash(data: SecCertificateCopyData(leaf) as Data)) == expected)
        }, DispatchQueue.global(qos: .userInitiated))
        let tcp = NWProtocolTCP.Options(); tcp.noDelay = true
        let parameters = NWParameters(tls: tls, tcp: tcp)
        // No requiredInterfaceType: the OS may route via Ethernet or Wi-Fi.
        let channel = NWConnection(host: NWEndpoint.Host(offer.host), port: NWEndpoint.Port(rawValue: UInt16(offer.port))!, using: parameters)
        connection = channel
        channel.stateUpdateHandler = { [weak self] state in
            MainActor.assumeIsolated {
                guard let self, self.epoch == attempt else { return }
                switch state {
                case .ready:
                    guard !self.helloSent else { return }
                    self.helloSent = true
                    self.write(kind: .hello, id: 0, bytes: offer.token, attempt: attempt)
                    self.receiveHeader(attempt)
                case .waiting(let error):
                    self.diagnostic = self.code(error)
                    // A previously usable path must not stay sendable while the OS waits for a network.
                    if self.ready {
                        self.stop(reason: "네트워크가 바뀌었어요. 다시 연결되기를 기다리고 있어요.")
                        return
                    }
                    if case .tls = error { self.status = "고속 연결에서 내 Galaxy인지 확인하지 못했어요(TLS)." }
                    else { self.status = "고속 연결을 할 수 없어요. Galaxy와 같은 네트워크인지, 시스템 설정에서 로컬 네트워크를 허용했는지 확인해 주세요." }
                    self.onChange?()
                case .failed(let error): self.diagnostic = self.code(error); self.stop(reason: "고속 연결에 실패했어요. 네트워크와 로컬 네트워크 권한을 확인해 주세요.")
                default: break
                }
            }
        }
        status = "고속 연결하고 있어요."; onChange?()
        channel.start(queue: .main)
        setDeadline(seconds: 30, attempt: attempt)
    }
    func retry() {
        guard let offer else { return }
        stop(reason: "고속 연결을 다시 시도하고 있어요.")
        connect(offer)
    }
    func stop(reason: String = "고속 연결이 꺼져 있어요.", forgetOffer: Bool = false) {
        if forgetOffer { offer = nil }
        epoch += 1
        timeout?.cancel(); timeout = nil; heartbeat?.cancel(); heartbeat = nil
        connection?.stateUpdateHandler = nil; connection?.cancel(); connection = nil
        let old = pending; pending = []; phoneFeatures = nil
        incomingTask?.cancel(); incomingTask = nil; incomingID = 1; incomingGroup = nil; announcement = nil
        ready = false; sending = false; progress = 0; status = reason
        nextID = 1; helloSent = false
        for item in old { item.completion(.failure(SecureProtocol.Failure.notReady)) }
        onPhoneEnded?()
        onChange?()
    }
    @discardableResult
    func send(kind: LanProtocol.Kind, bytes: Data, completion: @escaping (Result<Delivery, Error>) -> Void) -> Bool {
        guard ready, !sending, nextID < UInt32.max,
              [.probe, .image, .text].contains(kind),
              (try? LanProtocol.Header(kind: kind, id: nextID, length: bytes.count)) != nil else { return false }
        enqueue(kind, digest: SecureProtocol.hash(bytes), completion)
        sending = true; progress = 0; status = "고속 연결로 보내고 있어요."; onChange?()
        write(kind: kind, id: nextID - 1, bytes: bytes, attempt: epoch)
        setDeadline(seconds: 30, attempt: epoch)
        return true
    }
    private func enqueue(_ kind: LanProtocol.Kind, digest: Data, _ completion: @escaping (Result<Delivery, Error>) -> Void) {
        pending.append(Pending(id: nextID, kind: kind, digest: digest, started: now, completion: completion))
        nextID += 1
    }
    /// One step of a file. Several parts may be on their way, so waiting for each answer does not slow a large file down.
    func sendFile(_ kind: LanProtocol.Kind, _ part: FileUpload.Part, completion: @escaping (UInt8?) -> Void) -> Bool {
        let files = pending.filter { $0.kind.isOutgoingFile }
        guard ready, kind.isOutgoingFile, nextID < UInt32.max,
              files.allSatisfy({ $0.kind == .filePart }), kind == .filePart ? files.count < FileUpload.window : kind == .fileEnd || files.isEmpty,
              (try? LanProtocol.Header(kind: kind, id: nextID, length: part.bytes.count)) != nil else { return false }
        if pending.isEmpty { setDeadline(seconds: 30, attempt: epoch) }
        enqueue(kind, digest: part.digest) { completion((try? $0.get())?.copyStatus) }
        write(kind: kind, id: nextID - 1, bytes: part.bytes, attempt: epoch)
        return true
    }
    /// Quiet: the phone answers in order, so the user's own sending does not have to wait for this.
    private func announceFeatures(_ attempt: Int) {
        guard offer?.supportsJPEG == true else { return }
        announcement = nextID
        write(kind: .probe, id: nextID, bytes: LanFeatures.body, attempt: attempt)
        nextID += 1
    }
    private func write(kind: LanProtocol.Kind, id: UInt32, bytes: Data, attempt: Int) {
        do {
            let frame = try LanProtocol.Header(kind: kind, id: id, length: bytes.count).bytes + bytes
            connection?.send(content: frame, completion: .contentProcessed { [weak self] error in
                MainActor.assumeIsolated {
                    guard let self, self.epoch == attempt else { return }
                    if error != nil { self.stop(reason: "보내지 못했어요. 다시 복사해 주세요.") }
                    else if self.sending { self.progress = 0.8; self.onChange?() }
                }
            })
        } catch { stop(reason: "고속 연결에 문제가 생겼어요(메시지 형식).") }
    }
    private func receiveHeader(_ attempt: Int) {
        connection?.receive(minimumIncompleteLength: 13, maximumLength: 13) { [weak self] bytes, _, _, error in
            MainActor.assumeIsolated {
                guard let self, self.epoch == attempt else { return }
                do {
                    guard error == nil, let bytes, bytes.count == 13 else { throw SecureProtocol.Failure.invalid }
                    let header = try LanProtocol.Header(bytes: bytes)
                    guard self.ready ? ([.receipt, .pong, .phoneFeatures] + Self.phoneItems).contains(header.kind) : header.kind == .welcome else { throw SecureProtocol.Failure.invalid }
                    if Self.phoneItems.contains(header.kind) {
                        guard self.offer?.supportsPhoneSending == true, UInt64(header.id) == self.incomingID,
                              self.incomingGroup == nil || header.kind == .phoneImage else { throw SecureProtocol.Failure.invalid }
                    }
                    if header.length == 0 { try self.received(header, body: Data(), attempt: attempt) }
                    else {
                        self.connection?.receive(minimumIncompleteLength: header.length, maximumLength: header.length) { [weak self] body, _, _, error in
                            MainActor.assumeIsolated {
                                guard let self, self.epoch == attempt else { return }
                                do {
                                    guard error == nil, let body, body.count == header.length else { throw SecureProtocol.Failure.invalid }
                                    try self.received(header, body: body, attempt: attempt)
                                } catch { self.stop(reason: "고속 연결에 문제가 생겼어요(전달 확인).") }
                            }
                        }
                    }
                } catch { self.stop(reason: "고속 연결이 끊겼어요. 자동으로 다시 연결할게요.") }
            }
        }
    }
    private func received(_ header: LanProtocol.Header, body: Data, attempt: Int) throws {
        lastResponse = now
        switch header.kind {
        case .welcome:
            timeout?.cancel(); ready = true; connectedAt = now; diagnostic = ""; status = "고속 연결됐어요."; announceFeatures(attempt); onChange?()
            heartbeat = Task { @MainActor [weak self] in
                while !Task.isCancelled {
                    do { try await Task.sleep(for: .seconds(25)) } catch { return }
                    guard let self, self.epoch == attempt, self.ready else { return }
                    if self.now - self.lastResponse > 90 { self.stop(reason: "Galaxy의 응답이 없어 고속 연결을 끊었어요."); return }
                    self.write(kind: .ping, id: 0, bytes: Data(), attempt: attempt)
                }
            }
        case .phoneGroup: incomingGroup = try ShareGroup(body: body)
        case .phoneText, .phoneImage, .phoneFile, .phoneFilePart, .phoneFileEnd:
            guard let receive = onPhonePayload else { throw SecureProtocol.Failure.notReady }
            let group = incomingGroup; incomingGroup = nil
            incomingTask = Task { @MainActor [weak self] in
                do {
                    let status = try await receive(header.kind, body, group)
                    guard let self, !Task.isCancelled, self.epoch == attempt, status <= ShareFile.notSaved else { return }
                    self.incomingID += 1
                    self.write(kind: .phoneReceipt, id: header.id, bytes: Data([status]) + SecureProtocol.hash(body), attempt: attempt)
                    self.incomingTask = nil
                    self.receiveHeader(attempt)
                } catch {
                    guard let self, self.epoch == attempt else { return }
                    self.stop(reason: "받은 내용이 올바르지 않아 버렸어요. Galaxy에서 다시 보내 주세요.")
                }
            }
            return
        case .pong: break
        case .phoneFeatures: phoneFeatures = SecureProtocol.read32(body, 0); onChange?()
        case .receipt where header.id == announcement:
            _ = try LanProtocol.receipt(body, digest: SecureProtocol.hash(LanFeatures.body))
            announcement = nil
        case .receipt:
            guard let item = pending.first, item.id == header.id else { throw SecureProtocol.Failure.invalid }
            let copyStatus = try LanProtocol.receipt(body, digest: item.digest, file: item.kind.isOutgoingFile)
            pending.removeFirst(); timeout?.cancel()
            if !pending.isEmpty { setDeadline(seconds: 30, attempt: attempt) }
            // The screen does not have to follow every part of a file.
            if !item.kind.isOutgoingFile { sending = false; progress = 1; status = "고속 연결됐어요." }
            item.completion(.success(Delivery(seconds: now - item.started, copyStatus: copyStatus)))
            guard epoch == attempt else { return }
            if !item.kind.isOutgoingFile { onChange?() }
        default: throw SecureProtocol.Failure.invalid
        }
        receiveHeader(attempt)
    }
    private func code(_ error: NWError) -> String {
        switch error {
        case let .posix(code): return "LAN POSIX \(code.rawValue)"
        case let .tls(code): return "LAN TLS \(code)"
        case let .dns(code): return "LAN DNS \(code)"
        default: return "LAN 네트워크 오류"
        }
    }
    private func setDeadline(seconds: Int, attempt: Int) {
        timeout?.cancel()
        timeout = Task { @MainActor [weak self] in
            do { try await Task.sleep(for: .seconds(seconds)) } catch { return }
            guard let self, self.epoch == attempt else { return }
            self.stop(reason: "고속 연결이 너무 오래 걸려 멈췄어요. 네트워크를 확인해 주세요.")
        }
    }
}
