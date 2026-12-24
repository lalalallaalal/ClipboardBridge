import XCTest
import AppKit
@testable import ClipboardBridgeProtocol

/// Saving and copying several shared images at once.
final class SharedImagesTests: XCTestCase {
    private let now = Date(timeIntervalSinceNow: -60)
    private let png = Data(base64Encoded: "iVBORw0KGgoAAAANSUhEUgAAAAIAAAACCAYAAABytg0kAAAAFElEQVR4nGP4z8DwHwgbGMA0EAAAP9cIeY8TiooAAAAASUVORK5CYII=")!
    private func folder() throws -> URL {
        let url = FileManager.default.temporaryDirectory.appendingPathComponent("ClipboardBridge-images-test-" + UUID().uuidString)
        try FileManager.default.createDirectory(at: url, withIntermediateDirectories: true)
        addTeardownBlock { try? FileManager.default.removeItem(at: url) }
        return url
    }
    private func image(_ payload: Data, second: Double = 0) -> HistoryRecord {
        HistoryRecord(date: now.addingTimeInterval(second), direction: .toMac, kind: .image, payload: payload)
    }

    func testImagesSharedInTheSameSecondGetDistinctNames() throws {
        let utc = try XCTUnwrap(TimeZone(identifier: "UTC")), date = Date(timeIntervalSince1970: 2_000_000_000)
        func at(_ offset: Double, _ payload: Data) -> HistorySummary {
            HistoryRecord(date: date.addingTimeInterval(offset), direction: .toMac, kind: .image, payload: payload).summary
        }
        let rows = [at(0.1, png), at(0.4, png), at(0.6, JPEGFixture.data), at(1, png)]
        let text = HistoryRecord(date: date, direction: .toMac, kind: .text, payload: Data("public".utf8)).summary
        let names = HistorySummary.exportFileNames(for: rows + [text], timeZone: utc)
        XCTAssertEqual(rows.map { names[$0.id] }, ["ClipboardBridge_20330518_033320.png", "ClipboardBridge_20330518_033320_2.png",
                                                  "ClipboardBridge_20330518_033320.jpg", "ClipboardBridge_20330518_033321.png"])
        XCTAssertNil(names[text.id])
    }

    @MainActor
    func testSavingToAFolderKeepsOriginalsAndNeverReplacesExistingFiles() async throws {
        let archive = try HistoryArchive(directory: folder(), key: Data(repeating: 7, count: 32))
        let records = [image(png), image(JPEGFixture.data), image(png, second: 0.001)]
        for record in records { try archive.append(record) }
        let store = HistoryStore(archive: archive), target = try folder()
        store.refresh()
        let first = await store.exportImages(records.map(\.id), into: target)
        XCTAssertEqual(first, 3)
        let saved = try FileManager.default.contentsOfDirectory(at: target, includingPropertiesForKeys: nil)
        XCTAssertEqual(saved.count, 3)
        XCTAssertEqual(try saved.map { try Data(contentsOf: $0) }.sorted { $0.count < $1.count },
                       records.map(\.payload).sorted { $0.count < $1.count })

        let own = Data("the user's own file".utf8)
        for file in saved { try own.write(to: file) }
        let second = await store.exportImages(records.map(\.id), into: target)
        XCTAssertEqual(second, 3)
        XCTAssertTrue(try saved.allSatisfy { try Data(contentsOf: $0) == own })
        XCTAssertEqual(try FileManager.default.contentsOfDirectory(at: target, includingPropertiesForKeys: nil).count, 6)

        let missing = await store.exportImages([records[0].id, UUID()], into: target)
        XCTAssertEqual(missing, 1)
        XCTAssertEqual(store.entries.count, 3)
    }

    @MainActor
    func testCopyingSeveralImagesOffersRealFilesThatDisappearWithTheirRecords() async throws {
        let archive = try HistoryArchive(directory: folder(), key: Data(repeating: 7, count: 32)), temporary = try folder().appendingPathComponent("shared")
        let records = [image(png), image(JPEGFixture.data)]
        for record in records { try archive.append(record) }
        let store = HistoryStore(archive: archive, sharedFiles: SharedImageFiles(folder: temporary))
        XCTAssertTrue(store.files(for: records.map(\.id)).isEmpty) // Nothing is readable before the history is open.
        store.refresh(); _ = await store.exportImages([], into: temporary)
        let board = NSPasteboard(name: .init("ClipboardBridge-test-" + UUID().uuidString))
        defer { board.releaseGlobally() }
        XCTAssertFalse(FileManager.default.fileExists(atPath: temporary.path))
        XCTAssertEqual(store.copyFiles(records.map(\.id), to: board), 2)
        let urls = try XCTUnwrap(board.readObjects(forClasses: [NSURL.self]) as? [URL])
        XCTAssertEqual(try urls.map { try Data(contentsOf: $0) }, records.map(\.payload))
        XCTAssertEqual(urls.map(\.pathExtension), ["png", "jpg"])
        XCTAssertEqual(try FileManager.default.attributesOfItem(atPath: urls[0].path)[.posixPermissions] as? Int, 0o600)
        store.delete(records[0].id); _ = await store.exportImages([], into: temporary)
        XCTAssertEqual(urls.map { FileManager.default.fileExists(atPath: $0.path) }, [false, true])
        store.clear(); _ = await store.exportImages([], into: temporary)
        XCTAssertFalse(FileManager.default.fileExists(atPath: urls[1].path))
    }

    @MainActor
    func testTemporaryFilesLastAnHourAndACancelledDragLeavesNone() throws {
        let archive = try HistoryArchive(directory: folder(), key: Data(repeating: 7, count: 32)), temporary = try folder().appendingPathComponent("shared")
        let rows = [image(png), image(png), image(png)], ids = rows.map(\.id), start = Date()
        for row in rows { try archive.append(row) }
        let files = SharedImageFiles(folder: temporary)
        func make(_ index: Int, _ now: Date) -> URL? { files.make([(ids[index], "a.png")], from: archive.reader, now: now)[ids[index]] }
        func exists(_ url: URL?) -> Bool { url.map { FileManager.default.fileExists(atPath: $0.path) } ?? false }
        XCTAssertTrue(files.make([(UUID(), "missing.png")], from: archive.reader).isEmpty)

        let cancelled = make(0, start)
        files.dragEnded([ids[0]], dropped: false, inUse: []); XCTAssertFalse(exists(cancelled))
        let dropped = make(0, start)
        files.dragEnded([ids[0]], dropped: true, inUse: [])
        XCTAssertEqual(make(0, start), dropped)
        files.dragEnded([ids[0]], dropped: false, inUse: []); XCTAssertTrue(exists(dropped)) // The first app may still read it.

        let clipboard = make(1, start), recent = make(2, start.addingTimeInterval(1800))
        files.prune(records: Set(ids), inUse: [ids[1]], now: start.addingTimeInterval(3599)); XCTAssertTrue(exists(dropped))
        files.prune(records: Set(ids), inUse: [ids[1]], now: start.addingTimeInterval(3600))
        XCTAssertEqual([dropped, clipboard, recent].map(exists), [false, true, true])
        files.removeAll()
        XCTAssertFalse(FileManager.default.fileExists(atPath: temporary.path))
    }

    @MainActor
    func testDeletingChosenImagesKeepsTheOthers() async throws {
        let archive = try HistoryArchive(directory: folder(), key: Data(repeating: 7, count: 32)), target = try folder()
        let records = (0..<4).map { image(png, second: Double($0)) }
        for record in records { try archive.append(record) }
        let store = HistoryStore(archive: archive, sharedFiles: SharedImageFiles(folder: target.appendingPathComponent("shared")))
        store.refresh(); store.delete([]); store.delete(records[1].id)
        _ = await store.exportImages([], into: target)
        XCTAssertEqual(Set(store.entries.map(\.id)), Set([0, 2, 3].map { records[$0].id }))
        store.delete([records[0].id, records[3].id])
        store.refresh()
        let left = await store.exportImages(records.map(\.id), into: target)
        XCTAssertEqual(left, 1); XCTAssertEqual(store.entries.map(\.id), [records[2].id])
    }

    @MainActor
    func testPhotosSharedTogetherStayPasteableWhenTheHistoryKeepsFewer() async throws {
        let archive = try HistoryArchive(directory: folder(), key: Data(repeating: 7, count: 32), maxCount: 3), temporary = try folder().appendingPathComponent("shared")
        let files = SharedImageFiles(folder: temporary), store = HistoryStore(archive: archive, sharedFiles: files)
        let photos = try [ClipboardImage(encoded: png), ClipboardImage(encoded: JPEGFixture.data)], start = Date()
        var ids: [UUID] = []
        for index in 0..<12 { // More than the history queue takes at once.
            let photo = photos[index % 2], id = UUID(); ids.append(id)
            let name = HistorySummary.groupFileName(for: start, index: index, format: photo.format)
            let stored = await store.receivePhoto(photo, id: id, name: name)
            XCTAssertTrue(stored)
        }
        _ = await store.exportImages([], into: temporary)
        XCTAssertEqual(store.entries.count, 3); XCTAssertTrue(Set(ids).isSuperset(of: store.entries.map(\.id)))
        let board = NSPasteboard(name: .init("ClipboardBridge-test-" + UUID().uuidString))
        defer { board.releaseGlobally() }
        XCTAssertEqual(store.copyFiles(ids, to: board), 12)
        let urls = try XCTUnwrap(board.readObjects(forClasses: [NSURL.self]) as? [URL])
        XCTAssertEqual(try urls.map { try Data(contentsOf: $0) }, (0..<12).map { photos[$0 % 2].data })
        XCTAssertEqual(urls.map(\.lastPathComponent), urls.map(\.lastPathComponent).sorted()); XCTAssertEqual(Set(urls.map(\.lastPathComponent)).count, 12)

        store.dragEnded(ids, dropped: false); XCTAssertEqual(store.files(for: ids).count, 12)
        store.delete(ids[0]); _ = await store.exportImages([], into: temporary)
        XCTAssertEqual(store.files(for: ids).count, 11)
        files.prune(records: [], inUse: [ids[1]], now: Date().addingTimeInterval(3601))
        XCTAssertEqual(urls.filter { FileManager.default.fileExists(atPath: $0.path) }, [urls[1]])
        store.clear(); _ = await store.exportImages([], into: temporary)
        XCTAssertFalse(FileManager.default.fileExists(atPath: urls[1].path))
    }
    @MainActor
    func testPhotosSharedTogetherNeverReplaceWhatTheUserCopiedMeanwhile() async throws {
        let archive = try HistoryArchive(directory: folder(), key: Data(repeating: 7, count: 32)), temporary = try folder().appendingPathComponent("shared")
        let store = HistoryStore(archive: archive, sharedFiles: SharedImageFiles(folder: temporary))
        let board = NSPasteboard(name: .init("ClipboardBridge-test-" + UUID().uuidString))
        defer { board.releaseGlobally() }
        let manager = BLECentralManager(history: store, board: board), automatic = manager.automaticReceive
        manager.setAutomaticReceive(true); defer { manager.setAutomaticReceive(automatic) }
        let photo = try ClipboardImage(encoded: JPEGFixture.data)
        func send(_ index: Int, group: UInt8 = 1) async throws -> UInt8 {
            await manager.receivePhoto(photo, try PhotoGroup(body: Data(repeating: group, count: 8) + SecureProtocol.u16(5) + SecureProtocol.u16(index)))
        }
        func files() -> Int { (board.readObjects(forClasses: [NSURL.self]) as? [URL])?.count ?? 0 }
        var status = try await send(0); XCTAssertEqual(status, 1); XCTAssertEqual(files(), 1)
        status = try await send(1); XCTAssertEqual(status, 1)
        status = try await send(1); XCTAssertEqual(status, 1); XCTAssertEqual(files(), 2) // Sent again after a lost receipt.
        XCTAssertEqual(manager.received, 2)

        board.clearContents(); board.setString("the user's own copy", forType: .string)
        status = try await send(3); XCTAssertEqual(status, 0)
        XCTAssertEqual(board.string(forType: .string), "the user's own copy"); XCTAssertTrue(manager.hasReceivedItem)

        status = try await send(0, group: 2); XCTAssertEqual(status, 1); XCTAssertEqual(files(), 1) // A new share is copied again.
        manager.setAutomaticReceive(false); board.clearContents()
        status = try await send(1, group: 2); XCTAssertEqual(status, 0); XCTAssertEqual(files(), 0)
        _ = await store.exportImages([], into: temporary)
        XCTAssertEqual(store.entries.count, 5)
    }
    func testPhotosSharedTogetherAreNamedInOrder() throws {
        let utc = try XCTUnwrap(TimeZone(identifier: "UTC")), date = Date(timeIntervalSince1970: 2_000_000_000)
        XCTAssertEqual(HistorySummary.groupFileName(for: date, index: 0, format: .jpeg, timeZone: utc), "ClipboardBridge_20330518_033320_001.jpg")
        XCTAssertEqual(HistorySummary.groupFileName(for: date, index: 99, format: .png, timeZone: utc), "ClipboardBridge_20330518_033320_100.png")
    }
}
