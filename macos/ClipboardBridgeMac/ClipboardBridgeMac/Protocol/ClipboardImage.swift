import Foundation
import Accelerate
import ImageIO
import UniformTypeIdentifiers

/// BLE carries PNG only. The LAN link also carries metadata-free JPEG photos (see `JPEGStructure`).
nonisolated struct ClipboardImage: Equatable {
    enum Format: Equatable, Sendable {
        case png, jpeg
        var fileExtension: String { self == .png ? "png" : "jpg" }
    }
    static let maxBytes = 524_288
    static let maxDimension = 1600
    static let lanMaxBytes = 8 * 1024 * 1024
    static let lanMaxDimension = 8192
    static let maxPixels = 16_777_216
    static let photoJPEGQuality = 0.9
    /// Same everyday-viewing budget the Android app uses for camera photos.
    static let photoMaxEdge = 2560
    static let photoMaxPixels = 6_000_000
    /// Encoded bytes exactly as sent: PNG, or JPEG over the LAN link.
    let data: Data
    let format: Format
    let width: Int
    let height: Int

    private init(data: Data, format: Format, width: Int, height: Int) {
        self.data = data; self.format = format; self.width = width; self.height = height
    }
    /// Format of an already validated payload, e.g. a history record.
    static func format(of validated: Data) -> Format { JPEGStructure.looksLikeJPEG(validated) ? .jpeg : .png }
    /// LAN payload: PNG within the LAN limits, or a metadata-free JPEG photo.
    init(encoded: Data) throws {
        if JPEGStructure.looksLikeJPEG(encoded) {
            guard encoded.count >= 33 else { throw SecureProtocol.Failure.invalid }
            let info = try JPEGStructure.strict(encoded)
            self.init(data: encoded, format: .jpeg, width: info.width, height: info.height)
        } else { try self.init(png: encoded, forLAN: true) }
    }
    init(png: Data, forLAN: Bool = false) throws {
        guard (33...(forLAN ? Self.lanMaxBytes : Self.maxBytes)).contains(png.count),
              png.prefix(8) == Data([137, 80, 78, 71, 13, 10, 26, 10]),
              png.subdata(in: 8..<16) == Data([0, 0, 0, 13, 73, 72, 68, 82]) else { throw SecureProtocol.Failure.invalid }
        func be32(_ offset: Int) -> Int { (0..<4).reduce(0) { ($0 << 8) | Int(png[offset + $1]) } }
        let w = be32(16), h = be32(20)
        guard (1...(forLAN ? Self.lanMaxDimension : Self.maxDimension)).contains(w), (1...(forLAN ? Self.lanMaxDimension : Self.maxDimension)).contains(h), w * h <= Self.maxPixels else { throw SecureProtocol.Failure.invalid }
        self.init(data: png, format: .png, width: w, height: h)
    }
    /// BLE image body. Callers send PNG only; JPEG never travels over BLE.
    var body: Data { Data([1, 1]) + SecureProtocol.u16(width) + SecureProtocol.u16(height) + data }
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

    /// Photos carry sensor noise, so neighbouring pixels almost never match exactly; screenshots, text and
    /// drawings have flat runs. Anything with real transparency or an unusual pixel layout counts as not a photo.
    static func isPhotographic(_ image: CGImage) -> Bool {
        let step = image.bitsPerPixel / 8, rowBytes = image.bytesPerRow, width = image.width, height = image.height
        guard image.bitsPerComponent == 8, step == 3 || step == 4, width >= 64, height >= 64,
              let pixels = image.dataProvider?.data, let base = CFDataGetBytePtr(pixels),
              rowBytes >= width * step, CFDataGetLength(pixels) >= rowBytes * (height - 1) + width * step else { return false }
        switch image.alphaInfo {
        case .none, .noneSkipFirst, .noneSkipLast: break
        case .first, .last, .premultipliedFirst, .premultipliedLast:
            // JPEG has no transparency: every pixel must be opaque before a photo may lose its alpha channel.
            let natural: Bool
            switch image.byteOrderInfo {
            case .orderDefault, .order32Big: natural = true
            case .order32Little: natural = false
            default: return false
            }
            guard step == 4 else { return false }
            let alphaLast = image.alphaInfo == .last || image.alphaInfo == .premultipliedLast
            let channel = alphaLast == natural ? 3 : 0
            var buffer = vImage_Buffer(data: UnsafeMutableRawPointer(mutating: base), height: vImagePixelCount(height),
                                       width: vImagePixelCount(width), rowBytes: rowBytes)
            let counts = UnsafeMutablePointer<vImagePixelCount>.allocate(capacity: 1024)
            defer { counts.deallocate() }
            var channels: [UnsafeMutablePointer<vImagePixelCount>?] = (0..<4).map { counts + $0 * 256 }
            guard vImageHistogramCalculation_ARGB8888(&buffer, &channels, vImage_Flags(kvImageNoFlags)) == kvImageNoError,
                  counts[channel * 256 + 255] == vImagePixelCount(width * height) else { return false }
        default: return false
        }
        var equal = 0, pairs = 0
        let rows = min(height, 32)
        for index in 0..<rows {
            let row = base + (index * (height - 1) / (rows - 1)) * rowBytes
            for x in 0..<(width - 1) where memcmp(row + x * step, row + (x + 1) * step, step) == 0 { equal += 1 }
            pairs += width - 1
        }
        return equal * 5 < pairs * 2 // Fewer than 40% identical neighbours.
    }
    /// Nil when the picture is not a photo or anything unexpected happens; the caller then keeps the PNG path.
    private static func photoJPEG(_ image: CGImage, limit: Int) -> ClipboardImage? {
        guard isPhotographic(image) else { return nil }
        let bytes = NSMutableData()
        guard let output = CGImageDestinationCreateWithData(bytes, UTType.jpeg.identifier as CFString, 1, nil) else { return nil }
        CGImageDestinationAddImage(output, image, [kCGImageDestinationLossyCompressionQuality: photoJPEGQuality] as CFDictionary)
        // ImageIO adds its own EXIF block; only pixels and color leave.
        guard CGImageDestinationFinalize(output), let jpeg = JPEGStructure.clean(bytes as Data)?.data, jpeg.count <= limit,
              let result = try? ClipboardImage(encoded: jpeg), result.width == image.width, result.height == image.height else { return nil }
        return result
    }
    private static func thumbnail(_ source: CGImageSource, maxEdge: Int) -> CGImage? {
        let options: [CFString: Any] = [kCGImageSourceCreateThumbnailFromImageAlways: true,
            kCGImageSourceThumbnailMaxPixelSize: maxEdge, kCGImageSourceCreateThumbnailWithTransform: true,
            kCGImageSourceShouldCacheImmediately: true]
        return CGImageSourceCreateThumbnailAtIndex(source, 0, options as CFDictionary)
    }

    /// ImageIO downsamples before decoding pixels; never follows file URLs or preserves metadata.
    /// With `allowJPEG` (LAN peer that accepts it), photographic content is sent as JPEG instead of PNG.
    static func prepare(_ data: Data, highSpeed: Bool = false, allowJPEG: Bool = false) throws -> ClipboardImage {
        try Task.checkCancellation()
        guard data.count <= 64 * 1024 * 1024,
              let source = CGImageSourceCreateWithData(data as CFData, [kCGImageSourceShouldCache: false] as CFDictionary) else { throw SecureProtocol.Failure.invalid }
        let properties = CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [CFString: Any]
        let width = (properties?[kCGImagePropertyPixelWidth] as? NSNumber)?.intValue ?? 0
        let height = (properties?[kCGImagePropertyPixelHeight] as? NSNumber)?.intValue ?? 0
        guard width > 0, height > 0, width <= 32768, height <= 32768, width * height <= 100_000_000 else { throw SecureProtocol.Failure.invalid }
        var lossless: ClipboardImage?
        if highSpeed, let cleaned = try? sanitizedPNG(data), let image = try? ClipboardImage(png: cleaned, forLAN: true) {
            // Screenshots and graphics leave here untouched. Only a large, dense PNG is worth testing for photo content.
            guard allowJPEG, cleaned.count >= 1_048_576, cleaned.count * 4 >= width * height * 3 else { return image }
            lossless = image
        }
        let limit = highSpeed ? lanMaxBytes : maxBytes
        let edge = highSpeed ? lanMaxDimension : maxDimension
        let pixelScale = min(1, sqrt(Double(maxPixels) / Double(width * height)))
        let first = min(Int(Double(max(width, height)) * pixelScale), edge)
        var photo = highSpeed && allowJPEG
        if photo {
            let photoScale = min(1, Double(photoMaxEdge) / Double(max(width, height)), sqrt(Double(photoMaxPixels) / Double(width * height)))
            let photoEdge = max(1, Int(Double(max(width, height)) * photoScale))
            if photoEdge < first {
                // Larger than the photo budget: test a photo-sized decode first, so a photo is decoded only once.
                try Task.checkCancellation()
                if let image = thumbnail(source, maxEdge: photoEdge), let result = photoJPEG(image, limit: limit) { return result }
                photo = false
            }
        }
        if !photo, let lossless { return lossless } // A dense PNG that is not a photo leaves untouched.
        var dimensions = [first]
        while let last = dimensions.last, last > 320 { dimensions.append(max(320, Int(Double(last) * 0.75))) }
        for (index, dimension) in dimensions.enumerated() {
            try Task.checkCancellation()
            guard let image = thumbnail(source, maxEdge: dimension) else { throw SecureProtocol.Failure.invalid }
            if index == 0, photo, let result = photoJPEG(image, limit: limit) { return result }
            if let lossless { return lossless }
            let bytes = NSMutableData()
            guard let output = CGImageDestinationCreateWithData(bytes, UTType.png.identifier as CFString, 1, nil) else { throw SecureProtocol.Failure.invalid }
            CGImageDestinationAddImage(output, image, nil)
            guard CGImageDestinationFinalize(output) else { throw SecureProtocol.Failure.invalid }
            if bytes.length <= limit { return try ClipboardImage(png: bytes as Data, forLAN: highSpeed) }
        }
        throw SecureProtocol.Failure.invalid
    }
}
