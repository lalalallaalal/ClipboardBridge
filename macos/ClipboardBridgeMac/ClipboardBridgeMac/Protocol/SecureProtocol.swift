import Foundation
import CryptoKit

nonisolated enum SecureProtocol {
    static let maxText = 65_536
    static let maxEnvelope = ClipboardImage.maxBytes + 6 + 28
    static func isContent(_ kind: Kind) -> Bool { kind == .text || kind == .image }
    enum Failure: Error { case invalid, notReady, exhausted, timeout, authentication }
    enum Role: UInt8 { case mac = 1, android = 2; var peer: Role { self == .mac ? .android : .mac } }
    enum Kind: UInt8 { case session = 0, auth = 1, text = 2, receipt = 3, image = 4, lanOffer = 5 }
    enum PacketType: UInt8 { case start = 0x10, part = 0x11, finish = 0x12, imagePart = 0x13 }
    static func randomBytes(_ count: Int) -> Data { Data((0..<count).map { _ in UInt8.random(in: 0...255) }) }
    static func hash(_ data: Data) -> Data { Data(SHA256.hash(data: data)) }
    static func u16(_ value: Int) -> Data { Data([UInt8(value & 255), UInt8((value >> 8) & 255)]) }
    static func u32(_ value: Int) -> Data { Data((0..<4).map { UInt8((value >> ($0 * 8)) & 255) }) }
    static func read16(_ data: Data, _ offset: Int = 0) -> Int { Int(data[offset]) | (Int(data[offset + 1]) << 8) }
    static func read32(_ data: Data, _ offset: Int = 0) -> Int {
        (0..<4).reduce(0) { $0 | (Int(data[offset + $1]) << ($1 * 8)) }
    }
    static func parseSecret(_ code: String) throws -> Data {
        let text = code.filter { !$0.isWhitespace && $0 != "-" }
        guard text.utf8.count == 32, text.allSatisfy({ $0.isASCII && $0.isHexDigit }) else { throw Failure.invalid }
        let chars = Array(text)
        return Data(stride(from: 0, to: 32, by: 2).map { UInt8(String(chars[$0...($0 + 1)]), radix: 16)! })
    }
    static func formatSecret(_ data: Data) -> String {
        let chars = Array(data.map { String(format: "%02X", $0) }.joined())
        return stride(from: 0, to: chars.count, by: 4).map { String(chars[$0..<min($0 + 4, chars.count)]) }.joined(separator: "-")
    }
    static func textBytes(_ text: String) throws -> Data {
        let bytes = Data(text.utf8)
        guard (1...maxText).contains(bytes.count) else { throw Failure.invalid }
        return bytes
    }
    static func strictText(_ bytes: Data) throws -> String {
        guard (1...maxText).contains(bytes.count), let text = String(data: bytes, encoding: .utf8) else { throw Failure.invalid }
        return text
    }
    static func deriveKey(secret: Data, macChallenge: Data, androidChallenge: Data) throws -> SymmetricKey {
        guard secret.count == 16, macChallenge.count == 16, androidChallenge.count == 16 else { throw Failure.invalid }
        return HKDF<SHA256>.deriveKey(inputKeyMaterial: SymmetricKey(data: secret),
            salt: macChallenge + androidChallenge, info: Data("ClipboardBridge/v2/session".utf8), outputByteCount: 32)
    }
    static func aad(kind: Kind, role: Role, id: Int, length: Int) -> Data {
        Data([2, kind.rawValue, role.rawValue]) + u16(id) + u32(length)
    }
    static func seal(key: SymmetricKey, aad: Data, plain: Data, nonce: Data? = nil) throws -> Data {
        let nonce = try nonce.map { try AES.GCM.Nonce(data: $0) } ?? AES.GCM.Nonce()
        guard let bytes = try AES.GCM.seal(plain, using: key, nonce: nonce, authenticating: aad).combined else { throw Failure.invalid }
        return bytes
    }
    static func open(key: SymmetricKey, aad: Data, envelope: Data) throws -> Data {
        guard (28...maxEnvelope).contains(envelope.count) else { throw Failure.invalid }
        do { return try AES.GCM.open(AES.GCM.SealedBox(combined: envelope), using: key, authenticating: aad) }
        catch { throw Failure.authentication }
    }
    struct Packet {
        let type: PacketType
        let id: Int
        let payload: Data
        init(type: PacketType, id: Int, payload: Data = Data()) throws {
            guard (1...65535).contains(id), payload.count <= (type == .imagePart ? 238 : 14) else { throw Failure.invalid }
            switch type {
            case .start: guard payload.count == 5 else { throw Failure.invalid }
            case .part: guard (3...14).contains(payload.count) else { throw Failure.invalid }
            case .imagePart: guard (3...238).contains(payload.count) else { throw Failure.invalid }
            case .finish: guard payload.isEmpty else { throw Failure.invalid }
            }
            self.type = type; self.id = id; self.payload = payload
        }
        func encode() -> Data { Data([2, type.rawValue]) + u16(id) + u16(payload.count) + payload }
    }
    static func decode(_ data: Data) throws -> Packet {
        guard (6...244).contains(data.count), data[0] == 2,
              let type = PacketType(rawValue: data[1]), read16(data, 4) == data.count - 6 else { throw Failure.invalid }
        return try Packet(type: type, id: read16(data, 2), payload: Data(data.dropFirst(6)))
    }
    struct Outbound {
        let kind: Kind
        let id: Int
        let envelope: Data
        var digest: Data { hash(envelope) }
        func packets(imageFrameLimit: Int = 20) throws -> [Packet] {
            let chunk = kind == .image ? min(244, max(20, imageFrameLimit)) - 8 : 12
            guard (envelope.count + chunk - 1) / chunk <= 65536 else { throw Failure.invalid }
            var packets = [try Packet(type: .start, id: id, payload: Data([kind.rawValue]) + u32(envelope.count))]
            for offset in stride(from: 0, to: envelope.count, by: chunk) {
                packets.append(try Packet(type: kind == .image ? .imagePart : .part, id: id,
                    payload: u16(offset / chunk) + envelope.subdata(in: offset..<min(offset + chunk, envelope.count))))
            }
            packets.append(try Packet(type: .finish, id: id))
            return packets
        }
    }
}

nonisolated final class SecureSession {
    enum Event { case send(SecureProtocol.Outbound), authenticated, text(String), image(ClipboardImage), lanOffer(LanOffer), delivered(Int) }
    private final class Pending {
        let message: SecureProtocol.Outbound
        let bytes: Int
        let created: TimeInterval
        var deadline: TimeInterval?
        var retries = 0
        init(_ message: SecureProtocol.Outbound, bytes: Int, now: TimeInterval) {
            self.message = message; self.bytes = bytes; created = now
        }
    }
    private final class Assembly {
        let kind: SecureProtocol.Kind
        let length: Int
        let created: TimeInterval
        var updated: TimeInterval
        var data = Data()
        var nextIndex = 0
        init(kind: SecureProtocol.Kind, length: Int, now: TimeInterval) {
            self.kind = kind; self.length = length; created = now; updated = now
            data.reserveCapacity(length)
        }
    }
    private struct Completed { let kind: SecureProtocol.Kind; let digest: Data; let receipt: SecureProtocol.Outbound? }
    private let secret: Data
    let role: SecureProtocol.Role
    let challenge: Data
    private var key: SymmetricKey?
    private var peerChallenge: Data?
    private var nextID = 1
    private var started = false
    private var peerAuthenticated = false
    private var ownAuthenticated = false
    private(set) var authenticated = false
    private var pending: [Int: Pending] = [:]
    private var assemblies: [Int: Assembly] = [:]
    private var completed: [Int: Completed] = [:]
    private var completedOrder: [Int] = []
    private var completedIDs = Set<Int>()
    private var sessionMessage: SecureProtocol.Outbound?
    private var sessionDeadline: TimeInterval?
    private var sessionRetried = false
    var waitingForContent: Bool { pending.values.contains { SecureProtocol.isContent($0.message.kind) } }

    init(secret: Data, role: SecureProtocol.Role, challenge: Data = SecureProtocol.randomBytes(16)) throws {
        guard secret.count == 16, challenge.count == 16 else { throw SecureProtocol.Failure.invalid }
        self.secret = secret; self.role = role; self.challenge = challenge
    }
    func start() throws -> [Event] {
        guard !started else { throw SecureProtocol.Failure.invalid }
        started = true
        let message = SecureProtocol.Outbound(kind: .session, id: try allocateID(), envelope: challenge)
        sessionMessage = message
        return [.send(message)]
    }
    private func allocateID() throws -> Int {
        guard nextID <= 65535 else { throw SecureProtocol.Failure.exhausted }
        defer { nextID += 1 }; return nextID
    }
    private func encrypted(_ kind: SecureProtocol.Kind, bytes: Data) throws -> SecureProtocol.Outbound {
        guard let key else { throw SecureProtocol.Failure.notReady }
        let id = try allocateID()
        let envelope = try SecureProtocol.seal(key: key,
            aad: SecureProtocol.aad(kind: kind, role: role, id: id, length: bytes.count + 28), plain: bytes)
        return .init(kind: kind, id: id, envelope: envelope)
    }
    func sendText(_ text: String, now: TimeInterval) throws -> [Event] {
        guard authenticated, !waitingForContent else { throw SecureProtocol.Failure.notReady }
        let bytes = try SecureProtocol.textBytes(text)
        let message = try encrypted(.text, bytes: bytes)
        pending[message.id] = Pending(message, bytes: bytes.count, now: now)
        return [.send(message)]
    }
    func sendImage(_ image: ClipboardImage, now: TimeInterval) throws -> [Event] {
        guard role == .mac, authenticated, !waitingForContent else { throw SecureProtocol.Failure.notReady }
        guard image.format == .png, image.data.count <= ClipboardImage.maxBytes, image.width <= ClipboardImage.maxDimension,
              image.height <= ClipboardImage.maxDimension else { throw SecureProtocol.Failure.invalid }
        let message = try encrypted(.image, bytes: image.body)
        pending[message.id] = Pending(message, bytes: image.data.count, now: now)
        return [.send(message)]
    }
    var waitingForOffer: Bool { pending.values.contains { $0.message.kind == .lanOffer } }
    func sendLanOffer(_ offer: LanOffer, now: TimeInterval) throws -> [Event] {
        guard role == .android, authenticated, !waitingForOffer else { throw SecureProtocol.Failure.notReady }
        let message = try encrypted(.lanOffer, bytes: offer.body)
        pending[message.id] = Pending(message, bytes: 0, now: now)
        return [.send(message)]
    }
    func shouldSend(id: Int, kind: SecureProtocol.Kind) -> Bool {
        switch kind {
        case .session: return !authenticated
        case .auth, .text, .image, .lanOffer: return pending[id] != nil
        case .receipt: return true
        }
    }
    func transportCompleted(id: Int, now: TimeInterval) {
        if let item = pending[id], item.deadline == nil { item.deadline = now + 5 }
        if id == sessionMessage?.id, peerChallenge == nil, sessionDeadline == nil { sessionDeadline = now + 5 }
    }
    func poll(now: TimeInterval) throws -> [Event] {
        guard !assemblies.values.contains(where: { now - $0.updated >= 10 || now - $0.created >= 600 }) else { throw SecureProtocol.Failure.timeout }
        var events: [Event] = []
        if peerChallenge == nil, let deadline = sessionDeadline, now >= deadline {
            guard !sessionRetried, let sessionMessage else { throw SecureProtocol.Failure.timeout }
            sessionRetried = true; sessionDeadline = nil; events.append(.send(sessionMessage))
        }
        for item in pending.values {
            guard now - item.created < 600 else { throw SecureProtocol.Failure.timeout }
            if let deadline = item.deadline, now >= deadline {
                guard item.retries == 0 else { throw SecureProtocol.Failure.timeout }
                item.retries += 1; item.deadline = nil; events.append(.send(item.message))
            }
        }
        return events
    }
    func receive(_ packet: SecureProtocol.Packet, now: TimeInterval) throws -> [Event] {
        guard started else { throw SecureProtocol.Failure.notReady }
        switch packet.type {
        case .start:
            guard let kind = SecureProtocol.Kind(rawValue: packet.payload[0]), assemblies[packet.id] == nil,
                  assemblies.count < 5, !completedIDs.contains(packet.id) || completed[packet.id] != nil else { throw SecureProtocol.Failure.invalid }
            let length = SecureProtocol.read32(packet.payload, 1)
            if kind == .session {
                guard length == 16, packet.id == 1 else { throw SecureProtocol.Failure.invalid }
            } else {
                guard (28...(kind == .image ? SecureProtocol.maxEnvelope : kind == .text ? SecureProtocol.maxText + 28 : kind == .lanOffer ? 128 : 96)).contains(length) else { throw SecureProtocol.Failure.invalid }
            }
            if kind == .lanOffer { guard authenticated, role == .mac else { throw SecureProtocol.Failure.notReady } }
            if SecureProtocol.isContent(kind) {
                guard kind != .image || role == .android else { throw SecureProtocol.Failure.invalid }
                guard authenticated, !assemblies.values.contains(where: { SecureProtocol.isContent($0.kind) }) else { throw SecureProtocol.Failure.notReady }
            }
            assemblies[packet.id] = Assembly(kind: kind, length: length, now: now)
            return []
        case .part, .imagePart:
            guard let item = assemblies[packet.id], (packet.type == .imagePart) == (item.kind == .image),
                  SecureProtocol.read16(packet.payload) == item.nextIndex,
                  item.data.count + packet.payload.count - 2 <= item.length else { throw SecureProtocol.Failure.invalid }
            item.data.append(packet.payload.dropFirst(2)); item.nextIndex += 1; item.updated = now
            return []
        case .finish:
            guard let item = assemblies.removeValue(forKey: packet.id), item.data.count == item.length else { throw SecureProtocol.Failure.invalid }
            return try process(kind: item.kind, id: packet.id, envelope: item.data, now: now)
        }
    }
    private func process(kind: SecureProtocol.Kind, id: Int, envelope: Data, now: TimeInterval) throws -> [Event] {
        let digest = SecureProtocol.hash(envelope)
        if let prior = completed[id] {
            guard prior.kind == kind, prior.digest == digest else { throw SecureProtocol.Failure.invalid }
            return prior.receipt.map { [.send($0)] } ?? []
        }
        guard !completedIDs.contains(id) else { throw SecureProtocol.Failure.invalid }
        var events: [Event] = []
        var receipt: SecureProtocol.Outbound?
        if kind == .session {
            guard peerChallenge == nil, id == 1 else { throw SecureProtocol.Failure.invalid }
            peerChallenge = envelope; sessionDeadline = nil
            key = try SecureProtocol.deriveKey(secret: secret,
                macChallenge: role == .mac ? challenge : envelope,
                androidChallenge: role == .android ? challenge : envelope)
            let hello = try encrypted(.auth, bytes: Data([role.rawValue]))
            pending[hello.id] = Pending(hello, bytes: 0, now: now)
            events.append(.send(hello))
        } else {
            guard let key else { throw SecureProtocol.Failure.notReady }
            let plain = try SecureProtocol.open(key: key,
                aad: SecureProtocol.aad(kind: kind, role: role.peer, id: id, length: envelope.count), envelope: envelope)
            switch kind {
            case .auth:
                guard !peerAuthenticated, plain == Data([role.peer.rawValue]) else { throw SecureProtocol.Failure.authentication }
                peerAuthenticated = true
            case .text:
                guard authenticated else { throw SecureProtocol.Failure.notReady }
                events.append(.text(try SecureProtocol.strictText(plain)))
            case .image:
                guard authenticated, role == .android else { throw SecureProtocol.Failure.notReady }
                events.append(.image(try ClipboardImage(body: plain)))
            case .lanOffer:
                guard authenticated, role == .mac else { throw SecureProtocol.Failure.notReady }
                events.append(.lanOffer(try LanOffer(body: plain)))
            case .receipt:
                guard plain.count == 34 else { throw SecureProtocol.Failure.invalid }
                let target = SecureProtocol.read16(plain)
                if let item = pending[target] {
                    guard item.message.digest == Data(plain.dropFirst(2)) else { throw SecureProtocol.Failure.authentication }
                    pending.removeValue(forKey: target)
                    if item.message.kind == .auth { ownAuthenticated = true }
                    else if item.message.kind != .lanOffer { events.append(.delivered(item.bytes)) }
                }
            case .session: throw SecureProtocol.Failure.invalid
            }
            if kind == .auth || kind == .lanOffer || SecureProtocol.isContent(kind) {
                let ack = try encrypted(.receipt, bytes: SecureProtocol.u16(id) + digest)
                receipt = ack; events.append(.send(ack))
            }
        }
        completedIDs.insert(id)
        completed[id] = Completed(kind: kind, digest: digest, receipt: receipt)
        completedOrder.append(id)
        if completedOrder.count > 64 { completed.removeValue(forKey: completedOrder.removeFirst()) }
        if !authenticated && ownAuthenticated && peerAuthenticated {
            authenticated = true; events.append(.authenticated)
        }
        return events
    }
}

nonisolated final class SecureOutbox {
    struct Item {
        let bytes: Data
        let id: Int
        let final: Bool
        let created: TimeInterval
        let index: Int
        let total: Int
        let kind: SecureProtocol.Kind
    }
    private final class Cursor {
        let message: SecureProtocol.Outbound
        let packets: [SecureProtocol.Packet]
        let created: TimeInterval
        var index = 0
        init(_ message: SecureProtocol.Outbound, now: TimeInterval, imageFrameLimit: Int) throws {
            self.message = message; packets = try message.packets(imageFrameLimit: imageFrameLimit); created = now
        }
    }
    private var control: [Cursor] = []
    private var text: [Cursor] = []
    var isEmpty: Bool { control.isEmpty && text.isEmpty }
    func add(_ message: SecureProtocol.Outbound, now: TimeInterval, imageFrameLimit: Int = 20) throws {
        guard control.count + text.count < 32 else { throw SecureProtocol.Failure.invalid }
        let cursor = try Cursor(message, now: now, imageFrameLimit: imageFrameLimit)
        if SecureProtocol.isContent(message.kind) { text.append(cursor) } else { control.append(cursor) }
    }
    func next(session: SecureSession) -> Item? {
        while !isEmpty {
            let high = !control.isEmpty
            let cursor = high ? control[0] : text[0]
            if cursor.index == 0, !session.shouldSend(id: cursor.message.id, kind: cursor.message.kind) {
                if high { control.removeFirst() } else { text.removeFirst() }; continue
            }
            let packet = cursor.packets[cursor.index]
            cursor.index += 1
            let last = cursor.index == cursor.packets.count
            if last { if high { control.removeFirst() } else { text.removeFirst() } }
            return Item(bytes: packet.encode(), id: packet.id, final: last, created: cursor.created,
                        index: cursor.index, total: cursor.packets.count, kind: cursor.message.kind)
        }
        return nil
    }
}
