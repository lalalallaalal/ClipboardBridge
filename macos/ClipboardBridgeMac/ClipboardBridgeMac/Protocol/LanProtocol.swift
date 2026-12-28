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

/// Position of one item among those the user shared together. For a photo it arrives right before it.
nonisolated struct ShareGroup: Equatable {
    static let size = 12
    static let maxItems = 100
    let id: Data
    let total: Int
    let index: Int
    var body: Data { id + SecureProtocol.u16(total) + SecureProtocol.u16(index) }
    init(id: Data, total: Int, index: Int) throws { try self.init(body: id + SecureProtocol.u16(total) + SecureProtocol.u16(index)) }
    init(body: Data) throws {
        guard body.count == Self.size else { throw SecureProtocol.Failure.invalid }
        let bytes = Data(body)
        id = bytes.subdata(in: 0..<8); total = SecureProtocol.read16(bytes, 8); index = SecureProtocol.read16(bytes, 10)
        guard (1...Self.maxItems).contains(total), index < total else { throw SecureProtocol.Failure.invalid }
    }
}

/// Announces one file. The contents follow in parts and are never in memory as a whole.
nonisolated struct ShareFile: Equatable {
    static let maxSize = 1024 * 1024 * 1024
    static let maxName = 255
    /// Receipt status: the receiving device could not store the file.
    static let notSaved: UInt8 = 4
    let group: ShareGroup
    let name: String
    /// Nil when the phone does not know it yet.
    let size: Int?
    var body: Data { group.body + Self.u64(size.map(UInt64.init) ?? .max) + Data(name.utf8) }
    init(group: ShareGroup, name: String, size: Int?) throws {
        try self.init(body: group.body + Self.u64(size.map(UInt64.init) ?? .max) + Data(name.utf8))
    }
    init(body: Data) throws {
        guard (21...20 + Self.maxName).contains(body.count) else { throw SecureProtocol.Failure.invalid }
        let bytes = Data(body), value = Self.read64(bytes, 12)
        group = try ShareGroup(body: bytes.prefix(12)); name = try SecureProtocol.strictText(bytes.subdata(in: 20..<bytes.count))
        size = value == .max ? nil : Int(exactly: value)
        guard value == .max || value <= UInt64(Self.maxSize) else { throw SecureProtocol.Failure.invalid }
    }
    /// `size` is what was really sent, because some apps do not know it before.
    struct End: Equatable {
        static let length = 9
        let complete: Bool
        let size: Int
        var body: Data { Data([complete ? 1 : 0]) + ShareFile.u64(UInt64(size)) }
        init(complete: Bool, size: Int) { self.complete = complete; self.size = size }
        init(body: Data) throws {
            let bytes = Data(body)
            guard bytes.count == Self.length, bytes[0] <= 1, ShareFile.read64(bytes, 1) <= UInt64(maxSize) else { throw SecureProtocol.Failure.invalid }
            complete = bytes[0] == 1; size = Int(ShareFile.read64(bytes, 1))
        }
    }
    fileprivate static func u64(_ value: UInt64) -> Data { Data((0..<8).map { UInt8(truncatingIfNeeded: value >> (8 * $0)) }) }
    fileprivate static func read64(_ bytes: Data, _ at: Int) -> UInt64 { (0..<8).reduce(0) { $0 | UInt64(bytes[at + $1]) << (8 * $1) } }
}

/// What this Mac understands beyond the offer version. It is sent as a small probe, which every phone version answers,
/// so older phones stay connected and simply ignore it.
nonisolated enum LanFeatures {
    static let photoGroups = 1
    static let files = 2
    /// This Mac reads the phone's answer. A phone sends it only then.
    static let asksPhone = 4
    static let body = Data("CBLFEAT1".utf8) + SecureProtocol.u32(photoGroups | files | asksPhone)
    /// In the phone's answer: it can store files. Unknown bits are ignored.
    static let phoneFiles = 1
}

nonisolated enum LanProtocol {
    static let maxImage = 8 * 1024 * 1024
    static let maxProbe = 4 * 1024 * 1024
    static let maxFilePart = 1024 * 1024
    enum Kind: UInt8 { case hello = 1, welcome, probe, image, text, receipt, ping, pong, phoneText, phoneImage, phoneReceipt, phoneGroup, phoneFile, phoneFilePart, phoneFileEnd,
        file, filePart, fileEnd, phoneFeatures
        var isOutgoingFile: Bool { self == .file || self == .filePart || self == .fileEnd }
    }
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
            case .phoneGroup: valid = id > 0 && length == ShareGroup.size
            case .phoneFeatures: valid = id == 0 && length == 4
            case .file, .phoneFile: valid = id > 0 && (21...20 + ShareFile.maxName).contains(length)
            case .filePart, .phoneFilePart: valid = id > 0 && (1...maxFilePart).contains(length)
            case .fileEnd, .phoneFileEnd: valid = id > 0 && length == ShareFile.End.length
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
    static func receipt(_ body: Data, digest: Data, file: Bool = false) throws -> UInt8 {
        guard body.count == 33, body[0] <= (file ? ShareFile.notSaved : 3), Data(body.dropFirst()) == digest else { throw SecureProtocol.Failure.authentication }
        return body[0]
    }
}
