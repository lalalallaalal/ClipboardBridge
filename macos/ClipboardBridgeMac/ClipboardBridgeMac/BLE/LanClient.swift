import Foundation
import Network
import Security
import CryptoKit

@MainActor
final class LanClient {
    struct Delivery { let seconds: TimeInterval; let copyStatus: UInt8 }
    private struct Pending {
        let id: UInt32
        let digest: Data
        let started: TimeInterval
        let completion: (Result<Delivery, Error>) -> Void
    }
    private(set) var ready = false
    /// The phone advertised JPEG support in the offer this connection was made from.
    var acceptsJPEG: Bool { ready && offer?.supportsJPEG == true }
    private(set) var sending = false
    private(set) var status = "LAN 연결 대기"
    private(set) var progress: Double = 0
    private(set) var diagnostic = ""
    var onPhonePayload: ((LanProtocol.Kind, Data) async throws -> UInt8)?
    private var incomingID: UInt64 = 1
    private var incomingTask: Task<Void, Never>?
    var onChange: (() -> Void)?
    private var connection: NWConnection?
    private var offer: LanOffer?
    private var pending: Pending?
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
        stop(reason: "LAN 보안 연결 준비 중")
        self.offer = offer
        let attempt = epoch
        let tls = NWProtocolTLS.Options()
        sec_protocol_options_set_min_tls_protocol_version(tls.securityProtocolOptions, .TLSv13)
        let expected = offer.certificateHash
        sec_protocol_options_set_verify_block(tls.securityProtocolOptions, { _, trust, complete in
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
                        self.stop(reason: "네트워크 변경 — 새 보안 연결을 기다립니다.")
                        return
                    }
                    if case .tls = error { self.status = "LAN TLS 인증 대기 — 연결 진단을 확인해 주세요." }
                    else { self.status = "LAN 접근 대기 — 로컬 네트워크 권한과 같은 공유기 연결을 확인해 주세요." }
                    self.onChange?()
                case .failed(let error): self.diagnostic = self.code(error); self.stop(reason: "LAN 연결 실패 — 네트워크·권한을 확인하고 다시 연결해 주세요.")
                default: break
                }
            }
        }
        status = "LAN 보안 연결 중"; onChange?()
        channel.start(queue: .main)
        setDeadline(seconds: 30, attempt: attempt)
    }
    func retry() {
        guard let offer else { return }
        stop(reason: "LAN 재연결 중")
        connect(offer)
    }
    func stop(reason: String = "LAN 연결 중지됨", forgetOffer: Bool = false) {
        if forgetOffer { offer = nil }
        epoch += 1
        timeout?.cancel(); timeout = nil; heartbeat?.cancel(); heartbeat = nil
        connection?.stateUpdateHandler = nil; connection?.cancel(); connection = nil
        let old = pending; pending = nil
        incomingTask?.cancel(); incomingTask = nil; incomingID = 1
        ready = false; sending = false; progress = 0; status = reason
        nextID = 1; helloSent = false
        old?.completion(.failure(SecureProtocol.Failure.notReady))
        onChange?()
    }
    @discardableResult
    func send(kind: LanProtocol.Kind, bytes: Data, completion: @escaping (Result<Delivery, Error>) -> Void) -> Bool {
        guard ready, !sending, pending == nil, nextID < UInt32.max,
              [.probe, .image, .text].contains(kind),
              (try? LanProtocol.Header(kind: kind, id: nextID, length: bytes.count)) != nil else { return false }
        let id = nextID; nextID += 1
        pending = Pending(id: id, digest: SecureProtocol.hash(bytes), started: now, completion: completion)
        sending = true; progress = 0; status = "LAN 데이터 전송 중"; onChange?()
        write(kind: kind, id: id, bytes: bytes, attempt: epoch)
        setDeadline(seconds: 30, attempt: epoch)
        return true
    }
    private func write(kind: LanProtocol.Kind, id: UInt32, bytes: Data, attempt: Int) {
        do {
            let frame = try LanProtocol.Header(kind: kind, id: id, length: bytes.count).bytes + bytes
            connection?.send(content: frame, completion: .contentProcessed { [weak self] error in
                MainActor.assumeIsolated {
                    guard let self, self.epoch == attempt else { return }
                    if error != nil { self.stop(reason: "LAN 전송 실패 — 다시 복사해 주세요.") }
                    else if self.sending { self.progress = 0.8; self.onChange?() }
                }
            })
        } catch { stop(reason: "LAN 메시지 형식이 올바르지 않습니다.") }
    }
    private func receiveHeader(_ attempt: Int) {
        connection?.receive(minimumIncompleteLength: 13, maximumLength: 13) { [weak self] bytes, _, _, error in
            MainActor.assumeIsolated {
                guard let self, self.epoch == attempt else { return }
                do {
                    guard error == nil, let bytes, bytes.count == 13 else { throw SecureProtocol.Failure.invalid }
                    let header = try LanProtocol.Header(bytes: bytes)
                    guard self.ready ? [.receipt, .pong, .phoneText, .phoneImage].contains(header.kind) : header.kind == .welcome else { throw SecureProtocol.Failure.invalid }
                    if header.kind == .phoneText || header.kind == .phoneImage {
                        guard self.offer?.supportsPhoneSending == true, UInt64(header.id) == self.incomingID else { throw SecureProtocol.Failure.invalid }
                    }
                    if header.length == 0 { try self.received(header, body: Data(), attempt: attempt) }
                    else {
                        self.connection?.receive(minimumIncompleteLength: header.length, maximumLength: header.length) { [weak self] body, _, _, error in
                            MainActor.assumeIsolated {
                                guard let self, self.epoch == attempt else { return }
                                do {
                                    guard error == nil, let body, body.count == header.length else { throw SecureProtocol.Failure.invalid }
                                    try self.received(header, body: body, attempt: attempt)
                                } catch { self.stop(reason: "LAN 전달 확인 검증에 실패했습니다.") }
                            }
                        }
                    }
                } catch { self.stop(reason: "LAN 연결 종료 — 자동 재연결을 기다립니다.") }
            }
        }
    }
    private func received(_ header: LanProtocol.Header, body: Data, attempt: Int) throws {
        lastResponse = now
        switch header.kind {
        case .welcome:
            timeout?.cancel(); ready = true; diagnostic = ""; status = "LAN 보안 연결됨"; onChange?()
            heartbeat = Task { @MainActor [weak self] in
                while !Task.isCancelled {
                    do { try await Task.sleep(for: .seconds(25)) } catch { return }
                    guard let self, self.epoch == attempt, self.ready else { return }
                    if self.now - self.lastResponse > 90 { self.stop(reason: "LAN 응답 시간이 초과되었습니다."); return }
                    self.write(kind: .ping, id: 0, bytes: Data(), attempt: attempt)
                }
            }
        case .phoneText, .phoneImage:
            guard let receive = onPhonePayload else { throw SecureProtocol.Failure.notReady }
            incomingTask = Task { @MainActor [weak self] in
                do {
                    let status = try await receive(header.kind, body)
                    guard let self, !Task.isCancelled, self.epoch == attempt, status <= 3 else { return }
                    self.incomingID += 1
                    self.write(kind: .phoneReceipt, id: header.id, bytes: Data([status]) + SecureProtocol.hash(body), attempt: attempt)
                    self.incomingTask = nil
                    self.receiveHeader(attempt)
                } catch {
                    guard let self, self.epoch == attempt else { return }
                    self.stop(reason: "받은 내용을 검증하지 못했습니다. 다시 공유해 주세요.")
                }
            }
            return
        case .pong: break
        case .receipt:
            guard let item = pending, item.id == header.id else { throw SecureProtocol.Failure.invalid }
            let copyStatus = try LanProtocol.receipt(body, digest: item.digest)
            pending = nil; timeout?.cancel(); sending = false; progress = 1; status = "LAN 보안 연결됨"
            item.completion(.success(Delivery(seconds: now - item.started, copyStatus: copyStatus)))
            onChange?()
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
            self.stop(reason: "LAN 시간이 초과되었습니다. 네트워크·권한을 확인해 주세요.")
        }
    }
}
