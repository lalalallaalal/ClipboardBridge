import Foundation

nonisolated struct LanOffer: Equatable {
    let version: UInt8
    var supportsPhoneSending: Bool { version >= 2 }
    /// Version 3: both sides accept JPEG photos in image frames.
    var supportsJPEG: Bool { version >= 3 }
    let address: Data
    let port: Int
    let certificateHash: Data
    let token: Data
    var host: String { address.map { String($0) }.joined(separator: ".") }
    var body: Data { Data([version]) + address + SecureProtocol.u16(port) + certificateHash + token }
    init(body: Data) throws {
        guard body.count == 71, (1...3).contains(body[0]) else { throw SecureProtocol.Failure.invalid }
        version = body[0]
        address = body.subdata(in: 1..<5); port = SecureProtocol.read16(body, 5)
        certificateHash = body.subdata(in: 7..<39); token = body.subdata(in: 39..<71)
        guard address[0] > 0, address[0] != 127, address[0] < 224, port > 0 else { throw SecureProtocol.Failure.invalid }
    }
}

nonisolated enum LanProtocol {
    static let maxImage = 8 * 1024 * 1024
    static let maxProbe = 4 * 1024 * 1024
    enum Kind: UInt8 { case hello = 1, welcome, probe, image, text, receipt, ping, pong, phoneText, phoneImage, phoneReceipt }
    struct Header {
        let kind: Kind
        let id: UInt32
        let length: Int
        init(kind: Kind, id: UInt32, length: Int) throws {
            let valid: Bool
            switch kind {
            case .hello: valid = id == 0 && length == 32
            case .welcome, .ping, .pong: valid = id == 0 && length == 0
            case .probe: valid = id > 0 && (1...maxProbe).contains(length)
            case .image, .phoneImage: valid = id > 0 && (33...maxImage).contains(length)
            case .text, .phoneText: valid = id > 0 && (1...SecureProtocol.maxText).contains(length)
            case .receipt, .phoneReceipt: valid = id > 0 && length == 33
            }
            guard valid else { throw SecureProtocol.Failure.invalid }
            self.kind = kind; self.id = id; self.length = length
        }
        var bytes: Data { Data("CBL1".utf8) + Data([kind.rawValue]) + SecureProtocol.u32(Int(id)) + SecureProtocol.u32(length) }
        init(bytes: Data) throws {
            guard bytes.count == 13, bytes.prefix(4) == Data("CBL1".utf8), let kind = Kind(rawValue: bytes[4]) else { throw SecureProtocol.Failure.invalid }
            try self.init(kind: kind, id: UInt32(SecureProtocol.read32(bytes, 5)), length: SecureProtocol.read32(bytes, 9))
        }
    }
    static func receipt(_ body: Data, digest: Data) throws -> UInt8 {
        guard body.count == 33, body[0] <= 3, Data(body.dropFirst()) == digest else { throw SecureProtocol.Failure.authentication }
        return body[0]
    }
}
