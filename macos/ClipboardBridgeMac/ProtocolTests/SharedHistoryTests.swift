import XCTest
import CryptoKit
@testable import ClipboardBridgeProtocol

final class SharedHistoryTests: XCTestCase {
    private let key = Data(repeating: 0x42, count: 32)
    private let now = Date(timeIntervalSince1970: 2_000_000_000)
    private func folder() throws -> URL {
        let url = FileManager.default.temporaryDirectory.appendingPathComponent("ClipboardBridge-history-test-" + UUID().uuidString)
        try FileManager.default.createDirectory(at: url, withIntermediateDirectories: true)
        addTeardownBlock { try? FileManager.default.removeItem(at: url) }
        return url
    }
    private func record(_ second: Double = 0, id: UUID = UUID()) -> HistoryRecord {
        HistoryRecord(id: id, date: now.addingTimeInterval(second), direction: .toPhone, kind: .text,
            payload: Data("public history fixture 123 🙂".utf8))
    }
    func testEncryptedRecordSurvivesRestartWithStableIdAndNoPlaintext() throws {
        let dir = try folder(), entry = record()
        try HistoryArchive(directory: dir, key: key, now: now).append(entry, now: now)
        let file = dir.appendingPathComponent(entry.id.uuidString + ".cbh")
        XCTAssertNil(try Data(contentsOf: file).range(of: entry.payload))
        let restored = try HistoryArchive(directory: dir, key: key, now: now)
        XCTAssertEqual(try restored.list(now: now).map(\.id), [entry.id])
        XCTAssertEqual(try restored.read(entry.id).payload, entry.payload)
        XCTAssertEqual(try restored.read(entry.id).direction, .toPhone)
    }
    func testNewestFirstAndCountPrunesOldestWithoutChangingExistingId() throws {
        let store = try HistoryArchive(directory: folder(), key: key, now: now, maxCount: 2)
        let a = record(-3), b = record(-1), c = record(-2)
        for row in [a,b,c,b] { try store.append(row, now: now) }
        XCTAssertEqual(try store.list(now: now).map(\.id), [b.id,c.id])
        XCTAssertThrowsError(try store.read(a.id))
    }
    func testExpirationAndEncryptedByteBudget() throws {
        let dir = try folder(), item = record()
        let store = try HistoryArchive(directory: dir, key: key, now: now, retention: 10)
        try store.append(item, now: now)
        XCTAssertTrue(try store.list(now: now.addingTimeInterval(10)).isEmpty)
        XCTAssertThrowsError(try store.read(item.id))
        let bounded = try HistoryArchive(directory: dir, key: key, now: now, maxBytes: 1)
        XCTAssertThrowsError(try bounded.append(item, now: now))
        XCTAssertTrue(try bounded.list(now: now).isEmpty)
    }
    func testByteBudgetEvictsOldRecordsAndRejectsOversizedSingleEntry() throws {
        let dir = try folder(), first = record(-2)
        let seed = try HistoryArchive(directory: dir, key: key, now: now)
        try seed.append(first, now: now)
        let size = try Data(contentsOf: dir.appendingPathComponent(first.id.uuidString + ".cbh")).count
        let store = try HistoryArchive(directory: dir, key: key, now: now, maxBytes: size + 32)
        let second = record(-1); try store.append(second, now: now)
        XCTAssertEqual(try store.list(now: now).map(\.id), [second.id])
    }
    func testTamperWrongKeyAndFilenameSubstitutionFailClosed() throws {
        let dir = try folder(), item = record()
        let store = try HistoryArchive(directory: dir, key: key, now: now)
        try store.append(item, now: now)
        let path = dir.appendingPathComponent(item.id.uuidString + ".cbh")
        let other = UUID()
        try Data(contentsOf: path).write(to: dir.appendingPathComponent(other.uuidString + ".cbh"))
        XCTAssertThrowsError(try store.read(other))
        let wrong = try HistoryArchive(directory: dir, key: Data(repeating: 1, count: 32), now: now)
        XCTAssertTrue(wrong.damagedFiles); XCTAssertThrowsError(try wrong.read(item.id))
        var bytes = try Data(contentsOf: path); bytes[15] ^= 1; try bytes.write(to: path)
        XCTAssertThrowsError(try store.read(item.id))
    }
    func testDeleteAndClearSurviveRestartWithoutTouchingOtherFiles() throws {
        let dir = try folder(), a = record(), b = record(-1)
        let store = try HistoryArchive(directory: dir, key: key, now: now)
        try store.append(a, now: now); try store.append(b, now: now); try store.delete(a.id)
        XCTAssertEqual(try HistoryArchive(directory: dir, key: key, now: now).list(now: now).map(\.id), [b.id])
        let unrelated = dir.appendingPathComponent("unrelated.txt"); try Data("public".utf8).write(to: unrelated)
        try store.clear()
        XCTAssertTrue(try HistoryArchive(directory: dir, key: key, now: now).list(now: now).isEmpty)
        XCTAssertTrue(FileManager.default.fileExists(atPath: unrelated.path))
    }
    func testImagePayloadAndThumbnailPersistButInvalidPayloadsAreRejected() throws {
        let png = Data(base64Encoded: "iVBORw0KGgoAAAANSUhEUgAAAAIAAAACCAYAAABytg0kAAAAFElEQVR4nGP4z8DwHwgbGMA0EAAAP9cIeY8TiooAAAAASUVORK5CYII=")!
        let item = HistoryRecord(date: now, direction: .toPhone, kind: .image, payload: png, thumbnail: png)
        let store = try HistoryArchive(directory: folder(), key: key, now: now)
        try store.append(item, now: now)
        XCTAssertEqual(try store.read(item.id).thumbnail, png)
        XCTAssertEqual(try store.read(item.id).payload, png)
        XCTAssertThrowsError(try store.append(HistoryRecord(direction: .toMac, kind: .text, payload: Data()), now: now))
        XCTAssertThrowsError(try store.append(HistoryRecord(direction: .toMac, kind: .image, payload: Data([1])), now: now))
    }
    func testExportFileNameUsesLocalShareTimeAndPngExtension() throws {
        // 2033-05-18 03:33:20 UTC
        XCTAssertEqual(HistorySummary.exportFileName(for: now, timeZone: try XCTUnwrap(TimeZone(identifier: "UTC"))),
                       "ClipboardBridge_20330518_033320.png")
        XCTAssertEqual(HistorySummary.exportFileName(for: now, timeZone: try XCTUnwrap(TimeZone(identifier: "Asia/Seoul"))),
                       "ClipboardBridge_20330518_123320.png")
        XCTAssertEqual(HistorySummary.exportFileName(for: now, format: .jpeg, timeZone: try XCTUnwrap(TimeZone(identifier: "UTC"))),
                       "ClipboardBridge_20330518_033320.jpg")
    }
    func testJPEGPhotoPersistsWithItsFormatAndMetadataBearingJPEGIsRejected() throws {
        let jpeg = JPEGFixture.data, dir = try folder()
        let photo = HistoryRecord(date: now, direction: .toMac, kind: .image, payload: jpeg)
        try HistoryArchive(directory: dir, key: key, now: now).append(photo, now: now)
        let restored = try HistoryArchive(directory: dir, key: key, now: now)
        XCTAssertFalse(restored.damagedFiles)
        XCTAssertEqual(try restored.read(photo.id).payload, jpeg)
        XCTAssertEqual(try restored.list(now: now).first?.imageFormat, .jpeg)
        XCTAssertNil(record().summary.imageFormat)
        let exif = Data(jpeg.prefix(2)) + Data([0xFF, 0xE1, 0, 8, 69, 120, 105, 102, 0, 0]) + Data(jpeg.dropFirst(2))
        XCTAssertThrowsError(try restored.append(HistoryRecord(direction: .toMac, kind: .image, payload: exif), now: now))
    }
}
