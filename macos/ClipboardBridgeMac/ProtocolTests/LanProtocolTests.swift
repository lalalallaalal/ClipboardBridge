import XCTest
@testable import ClipboardBridgeProtocol

final class LanProtocolTests: XCTestCase {
    func testReverseOfferCapabilityAndSharedHeaderVector() throws {
        let legacy = Data([1,10,0,0,2]) + SecureProtocol.u16(4242) + Data(repeating: 0, count: 64)
        XCTAssertFalse(try LanOffer(body: legacy).supportsPhoneSending)
        var duplex = legacy; duplex[0] = 2
        let offer = try LanOffer(body: duplex)
        XCTAssertTrue(offer.supportsPhoneSending); XCTAssertEqual(offer.body, duplex)
        XCTAssertFalse(offer.supportsJPEG)
        duplex[0] = 3
        let photos = try LanOffer(body: duplex)
        XCTAssertTrue(photos.supportsJPEG); XCTAssertTrue(photos.supportsPhoneSending); XCTAssertEqual(photos.body, duplex)
        duplex[0] = 4; XCTAssertThrowsError(try LanOffer(body: duplex))
        duplex[0] = 0; XCTAssertThrowsError(try LanOffer(body: duplex))
        let expected = Data([67,66,76,49,10,239,205,171,137,0,0,16,0])
        XCTAssertEqual(try LanProtocol.Header(kind: .phoneImage, id: 0x89ABCDEF, length: 1_048_576).bytes, expected)
        XCTAssertEqual(try LanProtocol.Header(bytes: expected).kind, .phoneImage)
        XCTAssertThrowsError(try LanProtocol.Header(kind: .phoneText, id: 0, length: 1))
        XCTAssertThrowsError(try LanProtocol.Header(kind: .phoneImage, id: 1, length: LanProtocol.maxImage + 1))
        XCTAssertThrowsError(try LanProtocol.Header(kind: .phoneReceipt, id: 1, length: 32))
    }
    func testRemoteClipboardApplyCancelsPendingEcho() throws {
        var buffer = ClipboardForwarder(); buffer.arm(changeCount: 0)
        _ = buffer.observe(changeCount: 1, text: "public pending", now: 0)
        // Remote reception changes the pasteboard and re-arms at the new count.
        buffer.arm(changeCount: 2)
        XCTAssertNil(buffer.takeItem(now: 10, canSend: true))
        XCTAssertEqual(buffer.changeCount, 2)
        _ = buffer.observe(changeCount: 3, text: "public new local copy", now: 11)
        XCTAssertEqual(buffer.takeItem(now: 12, canSend: true), .text("public new local copy"))
    }
    func testSharedHeaderVectorAndUnsignedID() throws {
        let header = try LanProtocol.Header(kind: .image, id: 0x89ABCDEF, length: 1_048_576)
        XCTAssertEqual(header.bytes, Data([67,66,76,49,4,239,205,171,137,0,0,16,0]))
        let decoded = try LanProtocol.Header(bytes: header.bytes)
        XCTAssertEqual(decoded.id, 0x89ABCDEF); XCTAssertEqual(decoded.length, 1_048_576)
    }
    func testRejectsUnknownTruncatedOverflowAndWrongIDs() throws {
        let header = try LanProtocol.Header(kind: .image, id: 1, length: 33).bytes
        XCTAssertThrowsError(try LanProtocol.Header(bytes: Data(header.dropLast())))
        var bad = header; bad[0] = 0
        XCTAssertThrowsError(try LanProtocol.Header(bytes: bad))
        bad = header; bad[4] = 99
        XCTAssertThrowsError(try LanProtocol.Header(bytes: bad))
        bad = header; bad.replaceSubrange(9..<13, with: [255,255,255,255])
        XCTAssertThrowsError(try LanProtocol.Header(bytes: bad))
        XCTAssertThrowsError(try LanProtocol.Header(kind: .image, id: 0, length: 33))
        XCTAssertThrowsError(try LanProtocol.Header(kind: .hello, id: 1, length: 32))
        XCTAssertThrowsError(try LanProtocol.Header(kind: .receipt, id: 1, length: 32))
        XCTAssertThrowsError(try LanProtocol.Header(kind: .probe, id: 1, length: LanProtocol.maxProbe + 1))
        XCTAssertThrowsError(try LanProtocol.Header(kind: .image, id: 1, length: LanProtocol.maxImage + 1))
    }
    func testOfferRoundTripAndBounds() throws {
        let bytes = Data([1,192,168,1,12]) + SecureProtocol.u16(4242) + Data(0..<32) + Data(32..<64)
        let offer = try LanOffer(body: bytes)
        XCTAssertEqual(offer.body, bytes); XCTAssertEqual(offer.host, "192.168.1.12"); XCTAssertEqual(offer.port, 4242)
        XCTAssertEqual(offer.certificateHash, Data(0..<32)); XCTAssertEqual(offer.token, Data(32..<64))
        for first in [0,127,224,255] {
            var invalid = bytes; invalid[1] = UInt8(first)
            XCTAssertThrowsError(try LanOffer(body: invalid))
        }
        XCTAssertThrowsError(try LanOffer(body: Data(bytes.dropLast())))
        var invalid = bytes; invalid[5] = 0; invalid[6] = 0
        XCTAssertThrowsError(try LanOffer(body: invalid))
    }
    func testReceiptRequiresExactBodyDigestAndKnownCopyStatus() throws {
        let digest = SecureProtocol.hash(Data("public fixture".utf8))
        for status in UInt8(0)...3 { XCTAssertEqual(try LanProtocol.receipt(Data([status]) + digest, digest: digest), status) }
        XCTAssertThrowsError(try LanProtocol.receipt(Data([4]) + digest, digest: digest))
        XCTAssertThrowsError(try LanProtocol.receipt(Data([1]) + Data(repeating: 0, count: 32), digest: digest))
    }
    func testImagesWaitForLANWithoutDroppingNewestAndFastDebounce() throws {
        let png = Data(base64Encoded: "iVBORw0KGgoAAAANSUhEUgAAAAIAAAACCAYAAABytg0kAAAAFElEQVR4nGP4z8DwHwgbGMA0EAAAP9cIeY8TiooAAAAASUVORK5CYII=")!
        let image = try ClipboardImage(png: png)
        var buffer = ClipboardForwarder(); buffer.arm(changeCount: 0)
        buffer.observe(changeCount: 1, image: image, now: 0)
        XCTAssertNil(buffer.takeItem(now: 1, canSend: true, imagesAllowed: false))
        XCTAssertEqual(buffer.takeItem(now: 1, canSend: true, imagesAllowed: true), .image(image))
        _ = buffer.observe(changeCount: 2, text: "new", now: 2)
        XCTAssertEqual(buffer.takeItem(now: 2.1, canSend: true, debounce: 0.05), .text("new"))
    }
    func testFileSharedVectorAndBounds() throws {
        let position = Data([1,2,3,4,5,6,7,8,2,0,1,0]), body = position + Data([0,0,0,64,0,0,0,0]) + Data("보고서.pdf".utf8)
        let file = try ShareFile(body: body)
        XCTAssertEqual(file.name, "보고서.pdf"); XCTAssertEqual(file.size, ShareFile.maxSize); XCTAssertEqual(file.group.index, 1)
        XCTAssertNil(try ShareFile(body: position + Data(repeating: 255, count: 8) + Data("a".utf8)).size)
        let tooLarge: [UInt8] = [1,0,0,64,0,0,0,0,97], noName = [UInt8](repeating: 0, count: 8), notText = noName + [255]
        let hugeSize = [UInt8](repeating: 254, count: 8) + [97], longName = noName + [UInt8](repeating: 97, count: 256)
        for bad in [tooLarge, noName, notText, hugeSize, longName] { XCTAssertThrowsError(try ShareFile(body: position + Data(bad))) }
        let end = try ShareFile.End(body: Data([1,5,0,0,0,0,0,0,0]))
        XCTAssertTrue(end.complete); XCTAssertEqual(end.size, 5)
        let badEnds: [[UInt8]] = [[2,5,0,0,0,0,0,0,0], [1,5,0,0,0,0,0,0], [1,1,0,0,64,0,0,0,0]]
        for bad in badEnds { XCTAssertThrowsError(try ShareFile.End(body: Data(bad))) }
        XCTAssertNoThrow(try LanProtocol.Header(kind: .phoneFilePart, id: 1, length: LanProtocol.maxFilePart))
        XCTAssertEqual(try LanProtocol.Header(kind: .phoneFileEnd, id: 1, length: 9).bytes[4], 15)
        XCTAssertEqual(try LanProtocol.Header(kind: .file, id: 1, length: 21).bytes[4], 16)
        XCTAssertEqual(try LanProtocol.Header(kind: .fileEnd, id: 1, length: 9).bytes[4], 18)
        XCTAssertEqual(try LanProtocol.Header(kind: .phoneFeatures, id: 0, length: 4).bytes[4], 19)
        XCTAssertThrowsError(try LanProtocol.Header(kind: .phoneFeatures, id: 1, length: 4))
        let badLengths: [(LanProtocol.Kind, Int)] = [(.phoneFile, 20), (.phoneFilePart, 0), (.phoneFilePart, LanProtocol.maxFilePart + 1), (.phoneFileEnd, 8),
            (.file, 20), (.filePart, 0), (.filePart, LanProtocol.maxFilePart + 1), (.fileEnd, 8)]
        for (kind, length) in badLengths {
            XCTAssertThrowsError(try LanProtocol.Header(kind: kind, id: 1, length: length))
        }
    }
    /// The same bytes as in the Galaxy tests.
    func testFileSharedVectorBothWays() throws {
        let group = try ShareGroup(id: Data([1,2,3,4,5,6,7,8]), total: 2, index: 1)
        let known = Data([1,2,3,4,5,6,7,8,2,0,1,0, 0,0,0,64,0,0,0,0]) + Data("보고서.pdf".utf8)
        XCTAssertEqual(try ShareFile(group: group, name: "보고서.pdf", size: ShareFile.maxSize).body, known)
        XCTAssertEqual(try ShareFile(body: known).size, ShareFile.maxSize)
        let unknown = try ShareFile(group: group, name: "a", size: nil)
        XCTAssertEqual(unknown.body, known.prefix(12) + Data(repeating: 255, count: 8) + Data("a".utf8)); XCTAssertNil(try ShareFile(body: unknown.body).size)
        XCTAssertThrowsError(try ShareFile(group: group, name: "", size: 1)); XCTAssertThrowsError(try ShareFile(group: group, name: "a", size: ShareFile.maxSize + 1))
        XCTAssertEqual(ShareFile.End(complete: true, size: 5).body, Data([1,5,0,0,0,0,0,0,0]))
        let digest = Data(repeating: 9, count: 32)
        XCTAssertEqual(try LanProtocol.receipt(Data([4]) + digest, digest: digest, file: true), ShareFile.notSaved)
        XCTAssertThrowsError(try LanProtocol.receipt(Data([5]) + digest, digest: digest, file: true))
    }
    func testPhotoGroupSharedVectorAndBounds() throws {
        let body = Data([1,2,3,4,5,6,7,8,10,0,3,0]), group = try ShareGroup(body: body)
        XCTAssertEqual(group.total, 10); XCTAssertEqual(group.index, 3); XCTAssertEqual(group.body, body)
        XCTAssertEqual(try LanProtocol.Header(bytes: LanProtocol.Header(kind: .phoneGroup, id: 7, length: 12).bytes).kind.rawValue, 12)
        XCTAssertThrowsError(try LanProtocol.Header(kind: .phoneGroup, id: 7, length: 13))
        for tail in [[0,0,0,0], [101,0,0,0], [10,0,10,0]] as [[UInt8]] { XCTAssertThrowsError(try ShareGroup(body: body.prefix(8) + Data(tail))) }
        XCTAssertThrowsError(try ShareGroup(body: body.prefix(11)))
        XCTAssertEqual(LanFeatures.body, Data("CBLFEAT1".utf8) + Data([7,0,0,0]))
        XCTAssertNoThrow(try LanProtocol.Header(kind: .probe, id: 1, length: LanFeatures.body.count))
    }
}
