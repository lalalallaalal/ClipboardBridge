import Foundation

/// Structural rule for JPEG photos on the LAN link, shared with the Android app.
/// Only coding segments, a plain JFIF header and ICC color data may travel; EXIF/XMP (location, device),
/// comments, thumbnails and extra images never do. Pixels are still fully decoded before acceptance.
nonisolated enum JPEGStructure {
    struct Info: Equatable {
        let data: Data
        let width: Int
        let height: Int
    }

    static func looksLikeJPEG(_ data: Data) -> Bool { data.count >= 3 && data.prefix(3) == Data([0xFF, 0xD8, 0xFF]) }

    /// Receiver rule: every byte must belong to an allowed segment of exactly one image.
    static func strict(_ data: Data) throws -> Info { try walk(data, clean: false) }

    /// Sender rule: drops metadata segments and anything after the first image. Nil when it is not a plain photo JPEG.
    static func clean(_ data: Data) -> Info? { try? walk(data, clean: true) }

    private static let jfif: [UInt8] = [74, 70, 73, 70, 0]
    private static let icc: [UInt8] = Array("ICC_PROFILE".utf8) + [0]

    private static func walk(_ data: Data, clean: Bool) throws -> Info {
        let invalid = SecureProtocol.Failure.invalid
        guard (4...ClipboardImage.lanMaxBytes).contains(data.count), looksLikeJPEG(data) else { throw invalid }
        return try data.withUnsafeBytes { (bytes: UnsafeRawBufferPointer) -> Info in
            guard let base = bytes.baseAddress else { throw invalid }
            let count = bytes.count
            func u8(_ offset: Int) -> Int { Int(bytes[offset]) }
            func be16(_ offset: Int) -> Int { (u8(offset) << 8) | u8(offset + 1) }
            func starts(_ offset: Int, _ end: Int, with prefix: [UInt8]) -> Bool {
                end - offset >= prefix.count && prefix.indices.allSatisfy { bytes[offset + $0] == prefix[$0] }
            }
            var output = Data()
            if clean { output.reserveCapacity(count); output.append(Data([0xFF, 0xD8])) }
            func copy(_ from: Int, _ to: Int) {
                if clean { output.append(UnsafeRawBufferPointer(rebasing: bytes[from..<to]).bindMemory(to: UInt8.self)) }
            }
            var offset = 2, segments = 0, width = 0, height = 0, components = 0, scans = 0
            while true {
                segments += 1
                guard segments <= 4096, offset + 2 <= count, u8(offset) == 0xFF else { throw invalid }
                let marker = u8(offset + 1)
                if marker == 0xD9 { // EOI
                    guard scans > 0, clean || offset + 2 == count else { throw invalid }
                    copy(offset, offset + 2)
                    return Info(data: clean ? output : data, width: width, height: height)
                }
                guard offset + 4 <= count else { throw invalid }
                let length = be16(offset + 2), end = offset + 2 + length
                guard length >= 2, end <= count else { throw invalid }
                let keep: Bool
                switch marker {
                case 0xDB, 0xC4: keep = true // DQT, DHT
                case 0xDD: // DRI
                    guard length == 4 else { throw invalid }
                    keep = true
                case 0xC0, 0xC1, 0xC2: // SOF: 8-bit baseline, extended or progressive; grayscale or YCbCr
                    guard components == 0, length >= 11, u8(offset + 4) == 8 else { throw invalid }
                    height = be16(offset + 5); width = be16(offset + 7); components = u8(offset + 9)
                    guard components == 1 || components == 3, length == 8 + 3 * components,
                          (1...ClipboardImage.lanMaxDimension).contains(width), (1...ClipboardImage.lanMaxDimension).contains(height),
                          width * height <= ClipboardImage.maxPixels else { throw invalid }
                    keep = true
                case 0xDA: // SOS
                    guard components > 0, length >= 8, (1...components).contains(u8(offset + 4)),
                          length == 6 + 2 * u8(offset + 4) else { throw invalid }
                    scans += 1
                    keep = true
                case 0xE0: keep = starts(offset + 4, end, with: jfif) && length == 16 // JFIF without an embedded thumbnail
                case 0xE2: keep = starts(offset + 4, end, with: icc) && length >= 16
                case 0xE1, 0xE3...0xED, 0xEF, 0xFE: keep = false // EXIF/XMP, vendor data, comments
                default: throw invalid // Adobe color transform, arithmetic/lossless coding, unknown
                }
                guard keep || clean else { throw invalid }
                if keep { copy(offset, end) }
                offset = end
                if marker == 0xDA {
                    // Entropy-coded data runs to the next real marker; FF00 is a stuffed byte, FFD0-FFD7 are restarts.
                    var cursor = offset
                    while true {
                        guard cursor < count, let hit = memchr(base + cursor, 0xFF, count - cursor) else { throw invalid }
                        cursor = base.distance(to: UnsafeRawPointer(hit))
                        guard cursor + 1 < count else { throw invalid }
                        let next = u8(cursor + 1)
                        if next == 0 || (0xD0...0xD7).contains(next) { cursor += 2 } else { break }
                    }
                    copy(offset, cursor)
                    offset = cursor
                }
            }
        }
    }
}
