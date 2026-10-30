import Foundation

nonisolated enum BleProtocol {
    static let service = "9B6D0001-8F2A-4C3D-A75E-6D46E218C900"
    static let rx = "9B6D0002-8F2A-4C3D-A75E-6D46E218C900"
    static let tx = "9B6D0003-8F2A-4C3D-A75E-6D46E218C900"
    static let macHello = "Hello macOS"
    static let androidHello = "Hello Android"

    enum Kind: UInt8, Sendable { case hello = 1, ack = 2 }
    enum ProtocolError: Error { case invalidFrame, busy, exhausted }

    struct Frame: Equatable, Sendable {
        let kind: Kind
        let id: UInt16
        let payload: String

        init(kind: Kind, id: UInt16, payload: String = "") throws {
            guard id != 0, kind == .ack ? payload.isEmpty :
                    (payload == macHello || payload == androidHello) else { throw ProtocolError.invalidFrame }
            self.kind = kind
            self.id = id
            self.payload = payload
        }

        func encode() -> Data {
            let body = Array(payload.utf8)
            return Data([1, kind.rawValue, UInt8(id & 0xff), UInt8(id >> 8), UInt8(body.count), 0] + body)
        }
    }

    static func decode(_ data: Data) throws -> Frame {
        let bytes = Array(data)
        guard (6...20).contains(bytes.count), bytes[0] == 1,
              let kind = Kind(rawValue: bytes[1]) else { throw ProtocolError.invalidFrame }
        let length = Int(bytes[4]) | (Int(bytes[5]) << 8)
        guard length == bytes.count - 6,
              let payload = String(bytes: bytes.dropFirst(6), encoding: .utf8) else { throw ProtocolError.invalidFrame }
        return try Frame(kind: kind, id: UInt16(bytes[2]) | (UInt16(bytes[3]) << 8), payload: payload)
    }
}

/// Pure connection state. Caller supplies monotonic time in seconds.
nonisolated final class HelloSession {
    enum Received: Equatable {
        case hello(ack: BleProtocol.Frame, isNew: Bool)
        case delivered(UInt16)
        case ignored
    }
    enum Timeout: Equatable { case retry(BleProtocol.Frame), failed(UInt16) }
    private let localHello: String
    private let peerHello: String
    private var nextID = 1
    private var pending: BleProtocol.Frame?
    private var deadline: TimeInterval?
    private var retried = false
    private var receivedIDs = Set<UInt16>()
    var isWaiting: Bool { pending != nil }

    init(localHello: String, peerHello: String) {
        self.localHello = localHello
        self.peerHello = peerHello
    }

    func beginHello() throws -> BleProtocol.Frame {
        guard pending == nil else { throw BleProtocol.ProtocolError.busy }
        guard nextID <= 65535 else { throw BleProtocol.ProtocolError.exhausted }
        let frame = try BleProtocol.Frame(kind: .hello, id: UInt16(nextID), payload: localHello)
        nextID += 1
        pending = frame
        deadline = nil
        retried = false
        return frame
    }

    func shouldSend(_ frame: BleProtocol.Frame) -> Bool { frame.kind == .ack || pending == frame }

    func transportCompleted(_ frame: BleProtocol.Frame, now: TimeInterval) {
        if frame.kind == .hello, pending == frame, deadline == nil { deadline = now + 3 }
    }

    func receive(_ frame: BleProtocol.Frame) throws -> Received {
        if frame.kind == .ack {
            guard pending?.id == frame.id else { return .ignored }
            pending = nil
            deadline = nil
            return .delivered(frame.id)
        }
        guard frame.payload == peerHello else { throw BleProtocol.ProtocolError.invalidFrame }
        return .hello(ack: try BleProtocol.Frame(kind: .ack, id: frame.id),
                      isNew: receivedIDs.insert(frame.id).inserted)
    }

    func poll(now: TimeInterval) -> Timeout? {
        guard let deadline, let frame = pending, now >= deadline else { return nil }
        self.deadline = nil
        if !retried {
            retried = true
            return .retry(frame)
        }
        pending = nil
        return .failed(frame.id)
    }
}
