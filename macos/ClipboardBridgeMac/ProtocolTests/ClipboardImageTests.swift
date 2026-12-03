import XCTest
import ImageIO
import UniformTypeIdentifiers
@testable import ClipboardBridgeProtocol

final class ClipboardImageTests: XCTestCase {
    private let fixture = Data(base64Encoded: "iVBORw0KGgoAAAANSUhEUgAAAAIAAAACCAYAAABytg0kAAAAFElEQVR4nGP4z8DwHwgbGMA0EAAAP9cIeY8TiooAAAAASUVORK5CYII=")!
    func testLANPNGFastPathKeepsPixelsWithoutReencoding() throws {
        XCTAssertEqual(try ClipboardImage.prepare(fixture, highSpeed: true).data, fixture)
        XCTAssertThrowsError(try ClipboardImage.sanitizedPNG(Data(fixture.dropLast(8))))
    }
    func testPNGMetadataIsRemovedAndLANPixelBombIsRejected() throws {
        // Removed ancillary chunk's CRC is irrelevant: its bytes never reach the output.
        let metadata = Data([0,0,0,4,116,69,88,116,116,101,115,116,0,0,0,0])
        let annotated = Data(fixture.prefix(33)) + metadata + Data(fixture.dropFirst(33))
        XCTAssertEqual(try ClipboardImage.sanitizedPNG(annotated), fixture)
        var oversized = fixture
        oversized.replaceSubrange(16..<24, with: [0,0,32,0,0,0,32,0])
        XCTAssertThrowsError(try ClipboardImage(png: oversized, forLAN: true))
    }
    func testLANAllowsLargerImagesButBLEBodyRemainsBounded() throws {
        let large = fixture + Data(repeating: 0, count: ClipboardImage.maxBytes)
        XCTAssertThrowsError(try ClipboardImage(png: large))
        let image = try ClipboardImage(png: large, forLAN: true)
        XCTAssertEqual(image.data.count, large.count)
        XCTAssertThrowsError(try ClipboardImage(body: image.body))
    }
    func testCancelledConversionStopsBeforeDecoding() async {
        let data = fixture
        let conversion = Task.detached {
            withUnsafeCurrentTask { $0?.cancel() }
            do { _ = try ClipboardImage.prepare(data); return false }
            catch is CancellationError { return true }
            catch { return false }
        }
        let cancelled = await conversion.value
        XCTAssertTrue(cancelled)
    }
    func testSmallTransparentImageIsNotUpscaledAndRemainsDecodable() throws {
        let result = try ClipboardImage.prepare(fixture)
        XCTAssertEqual(result.width, 2); XCTAssertEqual(result.height, 2)
        let decoded = CGImageSourceCreateImageAtIndex(CGImageSourceCreateWithData(result.data as CFData, nil)!, 0, nil)!
        XCTAssertNotEqual(decoded.alphaInfo, .none)
        XCTAssertEqual(try ClipboardImage(body: result.body), result)
    }
    func testLargeImageDownsamplesAndStripsMetadata() throws {
        let context = CGContext(data: nil, width: 3200, height: 1800, bitsPerComponent: 8, bytesPerRow: 0,
            space: CGColorSpaceCreateDeviceRGB(), bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue)!
        let bytes = NSMutableData()
        let output = CGImageDestinationCreateWithData(bytes, UTType.png.identifier as CFString, 1, nil)!
        CGImageDestinationAddImage(output, context.makeImage()!, nil)
        XCTAssertTrue(CGImageDestinationFinalize(output))
        let result = try ClipboardImage.prepare(bytes as Data)
        XCTAssertEqual(result.width, 1600); XCTAssertEqual(result.height, 900)
        XCTAssertLessThanOrEqual(result.data.count, ClipboardImage.maxBytes)
    }
    func testRejectsInvalidImageMetadataAndBounds() throws {
        let image = try ClipboardImage(png: fixture)
        var body = image.body; body[2] = 3
        XCTAssertThrowsError(try ClipboardImage(body: body))
        body = image.body; body[1] = 2
        XCTAssertThrowsError(try ClipboardImage(body: body))
        var png = fixture; png[16] = 127
        XCTAssertThrowsError(try ClipboardImage(png: png))
        XCTAssertThrowsError(try ClipboardImage(png: fixture + Data(repeating: 0, count: ClipboardImage.maxBytes)))
        XCTAssertThrowsError(try ClipboardImage.prepare(Data([1, 2, 3])))
    }
    func testLatestImageAndTextShareOnePendingSlotAndReset() throws {
        let image = try ClipboardImage(png: fixture)
        var buffer = ClipboardForwarder(); buffer.arm(changeCount: 0)
        _ = buffer.observe(changeCount: 1, text: "first", now: 0)
        buffer.observe(changeCount: 2, image: image, now: 1)
        XCTAssertNil(buffer.takeItem(now: 1.1, canSend: true))
        XCTAssertNil(buffer.takeItem(now: 2, canSend: false))
        XCTAssertEqual(buffer.takeItem(now: 2, canSend: true), .image(image))
        buffer.observe(changeCount: 3, image: image, now: 3)
        _ = buffer.observe(changeCount: 4, text: "latest", now: 4)
        XCTAssertEqual(buffer.takeItem(now: 5, canSend: true), .text("latest"))
        buffer.observe(changeCount: 5, image: image, now: 6); buffer.reset()
        XCTAssertNil(buffer.takeItem(now: 7, canSend: true))
    }
}
