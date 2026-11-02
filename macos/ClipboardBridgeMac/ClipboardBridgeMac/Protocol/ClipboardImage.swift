import Foundation
import ImageIO
import UniformTypeIdentifiers

nonisolated struct ClipboardImage: Equatable {
    static let maxBytes = 524_288
    static let maxDimension = 1600
    static let lanMaxBytes = 8 * 1024 * 1024
    static let lanMaxDimension = 8192
    static let maxPixels = 16_777_216
    let png: Data
    let width: Int
    let height: Int

    init(png: Data, forLAN: Bool = false) throws {
        guard (33...(forLAN ? Self.lanMaxBytes : Self.maxBytes)).contains(png.count),
              png.prefix(8) == Data([137, 80, 78, 71, 13, 10, 26, 10]),
              png.subdata(in: 8..<16) == Data([0, 0, 0, 13, 73, 72, 68, 82]) else { throw SecureProtocol.Failure.invalid }
        func be32(_ offset: Int) -> Int { (0..<4).reduce(0) { ($0 << 8) | Int(png[offset + $1]) } }
        let w = be32(16), h = be32(20)
        guard (1...(forLAN ? Self.lanMaxDimension : Self.maxDimension)).contains(w), (1...(forLAN ? Self.lanMaxDimension : Self.maxDimension)).contains(h), w * h <= Self.maxPixels else { throw SecureProtocol.Failure.invalid }
        self.png = png; width = w; height = h
    }
    var body: Data { Data([1, 1]) + SecureProtocol.u16(width) + SecureProtocol.u16(height) + png }
    init(body: Data) throws {
        guard body.count >= 6, body[0] == 1, body[1] == 1 else { throw SecureProtocol.Failure.invalid }
        try self.init(png: Data(body.dropFirst(6)))
        guard width == SecureProtocol.read16(body, 2), height == SecureProtocol.read16(body, 4) else { throw SecureProtocol.Failure.invalid }
    }

    /// Keep pixels/color/alpha chunks; strip EXIF, text and unrelated source metadata.
    static func sanitizedPNG(_ data: Data) throws -> Data {
        guard data.count >= 33, data.prefix(8) == Data([137, 80, 78, 71, 13, 10, 26, 10]) else { throw SecureProtocol.Failure.invalid }
        let allowed = Set(["IHDR", "PLTE", "IDAT", "IEND", "tRNS", "sRGB", "gAMA", "cHRM", "iCCP"])
        var output = Data(data.prefix(8)), offset = 8, chunks = 0, hasPixels = false
        while offset + 12 <= data.count {
            try Task.checkCancellation()
            chunks += 1
            guard chunks <= 10000 else { throw SecureProtocol.Failure.invalid }
            let size = (0..<4).reduce(0) { ($0 << 8) | Int(data[offset + $1]) }
            guard size <= data.count - offset - 12,
                  let name = String(data: data.subdata(in: (offset + 4)..<(offset + 8)), encoding: .ascii),
                  chunks != 1 || (name == "IHDR" && size == 13), chunks == 1 || name != "IHDR" else { throw SecureProtocol.Failure.invalid }
            if allowed.contains(name) { output.append(data.subdata(in: offset..<(offset + 12 + size))) }
            else if data[offset + 4] & 32 == 0 { throw SecureProtocol.Failure.invalid }
            if name == "IDAT" { hasPixels = true }
            if name == "IEND" {
                guard size == 0, hasPixels else { throw SecureProtocol.Failure.invalid }
                return output
            }
            offset += 12 + size
        }
        throw SecureProtocol.Failure.invalid
    }

    /// ImageIO downsamples before decoding pixels; never follows file URLs or preserves metadata.
    static func prepare(_ data: Data, highSpeed: Bool = false) throws -> ClipboardImage {
        try Task.checkCancellation()
        guard data.count <= 64 * 1024 * 1024,
              let source = CGImageSourceCreateWithData(data as CFData, [kCGImageSourceShouldCache: false] as CFDictionary) else { throw SecureProtocol.Failure.invalid }
        let properties = CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [CFString: Any]
        let width = (properties?[kCGImagePropertyPixelWidth] as? NSNumber)?.intValue ?? 0
        let height = (properties?[kCGImagePropertyPixelHeight] as? NSNumber)?.intValue ?? 0
        guard width > 0, height > 0, width <= 32768, height <= 32768, width * height <= 100_000_000 else { throw SecureProtocol.Failure.invalid }
        if highSpeed, let cleaned = try? sanitizedPNG(data), let image = try? ClipboardImage(png: cleaned, forLAN: true) { return image }
        let limit = highSpeed ? lanMaxBytes : maxBytes
        let edge = highSpeed ? lanMaxDimension : maxDimension
        let pixelScale = min(1, sqrt(Double(maxPixels) / Double(width * height)))
        let first = min(Int(Double(max(width, height)) * pixelScale), edge)
        var dimensions = [first]
        while let last = dimensions.last, last > 320 { dimensions.append(max(320, Int(Double(last) * 0.75))) }
        for dimension in dimensions {
            try Task.checkCancellation()
            let options: [CFString: Any] = [kCGImageSourceCreateThumbnailFromImageAlways: true,
                kCGImageSourceThumbnailMaxPixelSize: dimension, kCGImageSourceCreateThumbnailWithTransform: true,
                kCGImageSourceShouldCacheImmediately: true]
            guard let image = CGImageSourceCreateThumbnailAtIndex(source, 0, options as CFDictionary) else { throw SecureProtocol.Failure.invalid }
            let bytes = NSMutableData()
            guard let output = CGImageDestinationCreateWithData(bytes, UTType.png.identifier as CFString, 1, nil) else { throw SecureProtocol.Failure.invalid }
            CGImageDestinationAddImage(output, image, nil)
            guard CGImageDestinationFinalize(output) else { throw SecureProtocol.Failure.invalid }
            if bytes.length <= limit { return try ClipboardImage(png: bytes as Data, forLAN: highSpeed) }
        }
        throw SecureProtocol.Failure.invalid
    }
}
