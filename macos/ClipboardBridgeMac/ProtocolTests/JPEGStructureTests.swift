import XCTest
import ImageIO
import UniformTypeIdentifiers
@testable import ClipboardBridgeProtocol

/// Shared vector with the Android tests: a 12×8 baseline JPEG holding only JFIF and coding segments.
enum JPEGFixture {
    static let data = Data(base64Encoded: "/9j/4AAQSkZJRgABAQAASABIAAD/wAARCAAIAAwDASIAAhEBAxEB/8QAHwAAAQUBAQEBAQEAAAAAAAAAAAECAwQFBgcICQoL/8QAtRAAAgEDAwIEAwUFBAQAAAF9AQIDAAQRBRIhMUEGE1FhByJxFDKBkaEII0KxwRVS0fAkM2JyggkKFhcYGRolJicoKSo0NTY3ODk6Q0RFRkdISUpTVFVWV1hZWmNkZWZnaGlqc3R1dnd4eXqDhIWGh4iJipKTlJWWl5iZmqKjpKWmp6ipqrKztLW2t7i5usLDxMXGx8jJytLT1NXW19jZ2uHi4+Tl5ufo6erx8vP09fb3+Pn6/8QAHwEAAwEBAQEBAQEBAQAAAAAAAAECAwQFBgcICQoL/8QAtREAAgECBAQDBAcFBAQAAQJ3AAECAxEEBSExBhJBUQdhcRMiMoEIFEKRobHBCSMzUvAVYnLRChYkNOEl8RcYGRomJygpKjU2Nzg5OkNERUZHSElKU1RVVldYWVpjZGVmZ2hpanN0dXZ3eHl6goOEhYaHiImKkpOUlZaXmJmaoqOkpaanqKmqsrO0tba3uLm6wsPExcbHyMnK0tPU1dbX2Nna4uPk5ebn6Onq8vP09fb3+Pn6/9sAQwABAQEBAQECAQECAwICAgMEAwMDAwQFBAQEBAQFBgUFBQUFBQYGBgYGBgYGBwcHBwcHCAgICAgJCQkJCQkJCQkJ/9sAQwEBAQECAgIEAgIECQYFBgkJCQkJCQkJCQkJCQkJCQkJCQkJCQkJCQkJCQkJCQkJCQkJCQkJCQkJCQkJCQkJCQkJ/90ABAAB/9oADAMBAAIRAxEAPwD9rv2bf+CBo+AfxLsfH/8Awmv237GXPl/Ztud8bJ18w+ua/XOL9kjy4lj/ALUztAH3PT8a+16K/Kv+IK8N/wDQP/5NL/M936SPEuM8W85p5/x7L6ziIQVNSsoWim2laHKt5Pp1P//Z")!
}

final class JPEGStructureTests: XCTestCase {
    private let fixture = JPEGFixture.data
    private func segment(_ marker: UInt8, _ payload: Data) -> Data {
        Data([0xFF, marker, UInt8((payload.count + 2) >> 8), UInt8((payload.count + 2) & 255)]) + payload
    }
    private func withSegment(_ extra: Data) -> Data { Data(fixture.prefix(2)) + extra + Data(fixture.dropFirst(2)) }
    private func changed(_ edits: [Int: UInt8]) -> Data {
        var copy = fixture
        for (index, value) in edits { copy[index] = value }
        return copy
    }

    func testPlainPhotoPassesBothRulesUnchanged() throws {
        let info = try JPEGStructure.strict(fixture)
        XCTAssertEqual(info.width, 12); XCTAssertEqual(info.height, 8)
        XCTAssertEqual(JPEGStructure.clean(fixture)?.data, fixture)
        let image = try ClipboardImage(encoded: fixture)
        XCTAssertEqual(image.format, .jpeg); XCTAssertEqual(image.width, 12); XCTAssertEqual(image.height, 8)
        XCTAssertEqual(ClipboardImage.format(of: fixture), .jpeg)
        // A slice with a non-zero start index must behave like a fresh buffer.
        let slice = (Data([1, 2, 3]) + fixture).dropFirst(3)
        XCTAssertEqual(try JPEGStructure.strict(slice).width, 12)
    }
    func testSenderStripsMetadataAndExtraImagesThatTheReceiverRejects() {
        let exif = segment(0xE1, Data("Exif\0\0public fixture".utf8))
        let comment = segment(0xFE, Data("public fixture".utf8))
        let multiPicture = segment(0xE2, Data("MPF\0public fixture".utf8))
        let thumbnailHeader = segment(0xE0, Data("JFXX\0public".utf8))
        for extra in [exif, comment, multiPicture, thumbnailHeader, exif + comment + multiPicture] {
            let annotated = withSegment(extra)
            XCTAssertThrowsError(try JPEGStructure.strict(annotated))
            XCTAssertEqual(JPEGStructure.clean(annotated)?.data, fixture)
        }
        let trailing = fixture + fixture // e.g. an appended gain map image
        XCTAssertThrowsError(try JPEGStructure.strict(trailing))
        XCTAssertEqual(JPEGStructure.clean(trailing)?.data, fixture)
    }
    func testColorProfileSegmentsAreKept() throws {
        let profile = withSegment(segment(0xE2, Data("ICC_PROFILE\0".utf8) + Data([1, 1, 9, 9, 9, 9])))
        XCTAssertEqual(try JPEGStructure.strict(profile).width, 12)
        XCTAssertEqual(JPEGStructure.clean(profile)?.data, profile)
    }
    func testRejectsTruncatedOversizedAndUnsupportedCoding() {
        XCTAssertThrowsError(try JPEGStructure.strict(Data(fixture.dropLast(2)))) // No end marker.
        XCTAssertThrowsError(try JPEGStructure.strict(Data(fixture.prefix(300))))
        XCTAssertThrowsError(try JPEGStructure.strict(changed([24: 12]))) // 12-bit samples.
        XCTAssertThrowsError(try JPEGStructure.strict(changed([29: 4]))) // CMYK.
        XCTAssertThrowsError(try JPEGStructure.strict(changed([27: 0, 28: 0]))) // Zero width.
        XCTAssertThrowsError(try JPEGStructure.strict(changed([25: 0x23]))) // Taller than the LAN dimension limit.
        XCTAssertThrowsError(try JPEGStructure.strict(changed([25: 0x20, 26: 0, 27: 0x20, 28: 0]))) // Pixel bomb.
        XCTAssertThrowsError(try JPEGStructure.strict(changed([21: 0xC9]))) // Arithmetic coding.
        let adobe = withSegment(segment(0xEE, Data("Adobe".utf8) + Data(count: 7)))
        XCTAssertThrowsError(try JPEGStructure.strict(adobe))
        XCTAssertNil(JPEGStructure.clean(adobe)) // Dropping it would change colors, so fall back to PNG.
        XCTAssertThrowsError(try JPEGStructure.strict(withSegment(Data([0xFF])))) // Fill byte before a marker.
        XCTAssertNil(JPEGStructure.clean(Data([0xFF, 0xD8, 0xFF, 0xD9])))
        XCTAssertFalse(JPEGStructure.looksLikeJPEG(Data([137, 80, 78])))
    }
    func testJPEGIsLANOnlyAndNeverSentOverBLE() throws {
        XCTAssertThrowsError(try ClipboardImage(png: fixture, forLAN: true))
        let image = try ClipboardImage(encoded: fixture)
        let secret = Data(repeating: 7, count: 32)
        XCTAssertThrowsError(try SecureSession(secret: secret, role: .mac).sendImage(image, now: 0))
        XCTAssertThrowsError(try ClipboardImage(encoded: withSegment(segment(0xE1, Data(count: 40)))))
    }

    // MARK: Photo detection and preparation

    private func picture(width: Int, height: Int, alpha: CGImageAlphaInfo = .noneSkipLast, fill: (Int, Int) -> (UInt8, UInt8, UInt8, UInt8)) -> CGImage {
        var pixels = [UInt8](repeating: 0, count: width * height * 4)
        for y in 0..<height { for x in 0..<width {
            let (r, g, b, a) = fill(x, y), offset = (y * width + x) * 4
            pixels[offset] = r; pixels[offset + 1] = g; pixels[offset + 2] = b; pixels[offset + 3] = a
        } }
        let provider = CGDataProvider(data: Data(pixels) as CFData)!
        return CGImage(width: width, height: height, bitsPerComponent: 8, bitsPerPixel: 32, bytesPerRow: width * 4,
            space: CGColorSpace(name: CGColorSpace.sRGB)!, bitmapInfo: CGBitmapInfo(rawValue: alpha.rawValue),
            provider: provider, decode: nil, shouldInterpolate: false, intent: .defaultIntent)!
    }
    /// Repeatable grain over a gradient: stands in for camera noise without using a real photo.
    private func grain(_ x: Int, _ y: Int, alpha: UInt8 = 255) -> (UInt8, UInt8, UInt8, UInt8) {
        var seed = UInt32(truncatingIfNeeded: x &* 73856093 ^ y &* 19349663)
        seed = seed &* 1664525 &+ 1013904223
        let noise = Int(seed >> 27)
        return (UInt8(min(255, 40 + x / 8 + noise)), UInt8(min(255, 60 + y / 8 + noise)), UInt8(100 + noise), alpha)
    }
    private func encoded(_ image: CGImage, as type: UTType) -> Data {
        let bytes = NSMutableData()
        let output = CGImageDestinationCreateWithData(bytes, type.identifier as CFString, 1, nil)!
        CGImageDestinationAddImage(output, image, nil)
        XCTAssertTrue(CGImageDestinationFinalize(output))
        return bytes as Data
    }

    func testOnlyOpaqueNoisyPicturesCountAsPhotos() {
        XCTAssertTrue(ClipboardImage.isPhotographic(picture(width: 256, height: 128) { self.grain($0, $1) }))
        XCTAssertTrue(ClipboardImage.isPhotographic(picture(width: 256, height: 128, alpha: .premultipliedLast) { self.grain($0, $1) }))
        // Flat interface colors with a few sharp edges, like a screenshot.
        XCTAssertFalse(ClipboardImage.isPhotographic(picture(width: 256, height: 128) { x, y in
            (x / 64 + y / 64) % 2 == 0 ? (247, 251, 248, 255) : (25, 48, 40, 255) }))
        // One transparent pixel is enough to keep the lossless path.
        XCTAssertFalse(ClipboardImage.isPhotographic(picture(width: 256, height: 128, alpha: .premultipliedLast) { x, y in
            self.grain(x, y, alpha: x == 200 && y == 100 ? 0 : 255) }))
        XCTAssertFalse(ClipboardImage.isPhotographic(picture(width: 32, height: 32) { self.grain($0, $1) }))
    }
    func testPhotoIsPreparedAsMetadataFreeJPEGOnlyWhenThePeerAcceptsIt() throws {
        let source = encoded(picture(width: 1600, height: 1200) { self.grain($0, $1) }, as: .tiff)
        let photo = try ClipboardImage.prepare(source, highSpeed: true, allowJPEG: true)
        XCTAssertEqual(photo.format, .jpeg); XCTAssertEqual(photo.width, 1600); XCTAssertEqual(photo.height, 1200)
        XCTAssertEqual(try JPEGStructure.strict(photo.data).data, photo.data)
        XCTAssertNil(photo.data.range(of: Data("Exif".utf8)))
        XCTAssertEqual(try ClipboardImage(encoded: photo.data), photo)
        let legacy = try ClipboardImage.prepare(source, highSpeed: true)
        XCTAssertEqual(legacy.format, .png); XCTAssertEqual(legacy.width, 1600)
        XCTAssertLessThan(photo.data.count * 2, legacy.data.count)
        // Larger than the photo budget: same 2560-pixel long edge as the Android app.
        let large = encoded(picture(width: 3200, height: 1600) { self.grain($0, $1) }, as: .tiff)
        let scaled = try ClipboardImage.prepare(large, highSpeed: true, allowJPEG: true)
        XCTAssertEqual(scaled.format, .jpeg); XCTAssertEqual(scaled.width, 2560); XCTAssertEqual(scaled.height, 1280)
        XCTAssertEqual(try ClipboardImage.prepare(large, highSpeed: true).width, 3200)
    }
    func testDensePNGPhotoBecomesJPEGWhileScreenshotsAndTransparencyStayLossless() throws {
        let png = encoded(picture(width: 1600, height: 1200) { self.grain($0, $1) }, as: .png)
        XCTAssertGreaterThan(png.count, 1_048_576)
        XCTAssertEqual(try ClipboardImage.prepare(png, highSpeed: true, allowJPEG: true).format, .jpeg)
        XCTAssertEqual(try ClipboardImage.prepare(png, highSpeed: true).format, .png)
        let screenshot = encoded(picture(width: 1600, height: 1200) { x, y in
            (x / 64 + y / 64) % 2 == 0 ? (247, 251, 248, 255) : (25, 48, 40, 255) }, as: .png)
        let kept = try ClipboardImage.prepare(screenshot, highSpeed: true, allowJPEG: true)
        XCTAssertEqual(kept.format, .png); XCTAssertEqual(kept.data, try ClipboardImage.sanitizedPNG(screenshot))
        let transparent = encoded(picture(width: 1600, height: 1200, alpha: .premultipliedLast) { x, y in
            self.grain(x, y, alpha: y < 600 ? 255 : 0) }, as: .png)
        let lossless = try ClipboardImage.prepare(transparent, highSpeed: true, allowJPEG: true)
        XCTAssertEqual(lossless.format, .png); XCTAssertEqual(lossless.data, try ClipboardImage.sanitizedPNG(transparent))
    }
}
