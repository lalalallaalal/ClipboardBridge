import XCTest
import AppKit
@testable import ClipboardBridgeProtocol

final class ReceivedFilesTests: XCTestCase {
    private func folder() throws -> URL {
        let url = FileManager.default.temporaryDirectory.appendingPathComponent("ClipboardBridge-files-" + UUID().uuidString, isDirectory: true)
        try FileManager.default.createDirectory(at: url, withIntermediateDirectories: true)
        addTeardownBlock { try? FileManager.default.removeItem(at: url) }
        return url
    }
    private func announce(_ name: String, size: Int? = nil, group: UInt8 = 1, index: Int = 0, total: Int = 3) -> Data {
        let length = size.map { SecureProtocol.u32($0) + SecureProtocol.u32(0) } ?? Data(repeating: 255, count: 8)
        return Data(repeating: group, count: 8) + SecureProtocol.u16(total) + SecureProtocol.u16(index) + length + Data(name.utf8)
    }
    private func end(_ size: Int, complete: Bool = true) -> Data { Data([complete ? 1 : 0]) + SecureProtocol.u32(size) + SecureProtocol.u32(0) }
    private func names(_ folder: URL) throws -> [String] { try FileManager.default.contentsOfDirectory(atPath: folder.path).sorted() }

    func testNamesFollowTheSameRulesAsTheGalaxyApp() {
        for name in ["보고서 최종.pdf", "a.tar.gz", "IMG_0001.MP4", "no extension", "🙂.txt"] { XCTAssertEqual(FileNames.clean(name), name) }
        for (raw, expected) in [("../../etc/passwd", "__.._etc_passwd"), (".ssh", "_ssh"), ("a:b.txt", "a_b.txt"), ("report\u{202E}fdp.exe", "reportfdp.exe"),
                                ("a\u{0}\nb.txt", "ab.txt"), (" name. ", "name"), ("", "파일"), ("  ", "파일"), (".", "파일"), ("..", "파일"), ("\u{200F}", "파일"),
                                ("\u{1112}\u{1161}\u{11AB}\u{1100}\u{1173}\u{11AF}.txt", "한글.txt")] {
            XCTAssertEqual(Array(FileNames.clean(raw).unicodeScalars), Array(expected.unicodeScalars), raw)
        }
        let long = FileNames.clean(String(repeating: "가", count: 300) + ".hwp")
        XCTAssertLessThanOrEqual(long.utf8.count, FileNames.maxBytes); XCTAssertTrue(long.hasSuffix("가.hwp"))
        XCTAssertEqual(FileNames.clean(String(repeating: "🙂", count: 100)).utf8.count, FileNames.maxBytes)
    }
    func testAFileAppearsOnlyWhenCompleteAndNeverReplacesAnother() async throws {
        let root = try folder(), target = root.appendingPathComponent("ClipboardBridge"), files = ReceivedFiles()
        for expected in ["a.txt", "a_2.txt"] {
            let started = await files.begin(try ShareFile(body: announce("a.txt", size: 6)), token: UUID(), in: target); XCTAssertTrue(started)
            var stored = try await files.append(Data("abc".utf8)); XCTAssertTrue(stored)
            XCTAssertFalse(try names(target).contains(expected))
            stored = try await files.append(Data("def".utf8)); XCTAssertTrue(stored)
            let result = try await files.end(ShareFile.End(body: end(6)))
            XCTAssertEqual(result, .saved(target.appendingPathComponent(expected)))
            XCTAssertEqual(try Data(contentsOf: target.appendingPathComponent(expected)), Data("abcdef".utf8))
        }
        _ = await files.begin(try ShareFile(body: announce("no extension", size: 0)), token: UUID(), in: target)
        let empty = try await files.end(ShareFile.End(body: end(0))); XCTAssertEqual(empty, .saved(target.appendingPathComponent("no extension")))
        _ = await files.begin(try ShareFile(body: announce("no extension", size: 0)), token: UUID(), in: target)
        let second = try await files.end(ShareFile.End(body: end(0))); XCTAssertEqual(second, .saved(target.appendingPathComponent("no extension_2")))
        XCTAssertEqual(try names(target), ["a.txt", "a_2.txt", "no extension", "no extension_2"])
    }
    func testNothingIsLeftOfAFileThatDidNotArrive() async throws {
        let target = try folder(), files = ReceivedFiles(), token = UUID()
        func begin(_ token: UUID = UUID()) async throws { _ = await files.begin(try ShareFile(body: announce("a.bin")), token: token, in: target); _ = try await files.append(Data([1, 2])) }
        try await begin()
        let cancelled = try await files.end(ShareFile.End(body: end(2, complete: false))); XCTAssertEqual(cancelled, .discarded)
        XCTAssertEqual(try names(target), [])
        try await begin()
        do { _ = try await files.end(ShareFile.End(body: end(3))); XCTFail("The sizes differ") } catch { }
        XCTAssertEqual(try names(target), [])
        try await begin(token)
        await files.abandon(UUID()); XCTAssertEqual(try names(target).count, 1) // An older link's file.
        await files.abandon(token); XCTAssertEqual(try names(target), [])
        do { _ = try await files.append(Data([1])); XCTFail("Not announced") } catch { }
        try Data([1]).write(to: target.appendingPathComponent(".x.clipboardbridge-part")); try Data([1]).write(to: target.appendingPathComponent("mine.txt"))
        await files.removeLeftovers(in: [target.appendingPathComponent("gone"), target], force: true)
        XCTAssertEqual(try names(target), ["mine.txt"])
    }
    func testAFolderThatCannotBeWrittenIsReported() async throws {
        let root = try folder(), blocked = root.appendingPathComponent("ClipboardBridge")
        try Data().write(to: blocked) // A file where the folder should be.
        let started = await ReceivedFiles().begin(try ShareFile(body: announce("a.bin")), token: UUID(), in: blocked)
        XCTAssertFalse(started)
    }
    private func defaults() throws -> UserDefaults {
        let name = "ClipboardBridge-test-" + UUID().uuidString
        addTeardownBlock { UserDefaults.standard.removePersistentDomain(forName: name) }
        return try XCTUnwrap(UserDefaults(suiteName: name))
    }
    @MainActor
    func testAPickedFolderIsRememberedAndFollowed() throws {
        let root = try folder(), standard = root.appendingPathComponent("standard"), first = root.appendingPathComponent("first"), defaults = try defaults()
        for url in [standard, first] { try FileManager.default.createDirectory(at: url, withIntermediateDirectories: true) }
        func path(_ url: URL?) -> String? { url?.resolvingSymlinksInPath().path }
        let folder = ReceivedFolder(standard: standard, defaults: defaults)
        XCTAssertEqual(folder.url, standard); XCTAssertNil(folder.picked); XCTAssertFalse(folder.missing)
        XCTAssertFalse(folder.pick(root.appendingPathComponent("nothing here"))); XCTAssertEqual(folder.url, standard)
        XCTAssertTrue(folder.pick(first)); XCTAssertEqual(path(folder.url), path(first))

        // The next launch, also after the user has renamed the folder.
        let moved = root.appendingPathComponent("renamed"); try FileManager.default.moveItem(at: first, to: moved)
        let next = ReceivedFolder(standard: standard, defaults: defaults)
        XCTAssertEqual(path(next.url), path(moved)); XCTAssertFalse(next.missing)
        folder.refresh(); XCTAssertEqual(path(folder.url), path(moved))

        // Gone, so the standard folder is used instead and the choice is kept.
        try FileManager.default.removeItem(at: moved)
        next.refresh(); XCTAssertEqual(next.url, standard); XCTAssertTrue(next.missing)
        XCTAssertNotNil(defaults.data(forKey: ReceivedFolder.bookmarkKey))
        next.reset(); XCTAssertFalse(next.missing); XCTAssertNil(defaults.data(forKey: ReceivedFolder.bookmarkKey))
        XCTAssertTrue(next.pick(standard)); XCTAssertNil(next.picked)
    }
    @MainActor
    func testReceivedFilesAreFoundInBothFolders() throws {
        let root = try folder(), standard = root.appendingPathComponent("standard"), other = root.appendingPathComponent("other")
        for url in [standard, other] { try FileManager.default.createDirectory(at: url, withIntermediateDirectories: true) }
        let folder = ReceivedFolder(standard: standard, defaults: try defaults())
        try Data([1]).write(to: standard.appendingPathComponent("a.txt")); try Data([1, 2]).write(to: other.appendingPathComponent("a.txt"))
        try Data([1]).write(to: standard.appendingPathComponent("old.txt"))
        func parent(_ name: String, _ size: Int) -> String? { folder.existing(name, size: size)?.deletingLastPathComponent().lastPathComponent }
        XCTAssertEqual(parent("a.txt", 2), "standard") // Edited since it arrived.
        XCTAssertTrue(folder.pick(other))
        XCTAssertEqual(parent("a.txt", 1), "standard"); XCTAssertEqual(parent("a.txt", 2), "other"); XCTAssertEqual(parent("a.txt", 9), "other")
        XCTAssertEqual(parent("old.txt", 1), "standard"); XCTAssertNil(parent("b.txt", 1)); XCTAssertNil(parent("../other/a.txt", 2))
    }
    @MainActor
    func testPhotosAndFilesSharedTogetherArePastedTogether() async throws {
        let target = try folder(), archive = try HistoryArchive(directory: folder(), key: Data(repeating: 7, count: 32)), photos = try folder().appendingPathComponent("shared")
        let store = HistoryStore(archive: archive, sharedFiles: SharedImageFiles(folder: photos))
        let board = NSPasteboard(name: .init("ClipboardBridge-test-" + UUID().uuidString))
        defer { board.releaseGlobally() }
        let manager = BLECentralManager(history: store, board: board, folder: ReceivedFolder(standard: target, defaults: try defaults())), automatic = manager.automaticReceive
        manager.setAutomaticReceive(true); defer { manager.setAutomaticReceive(automatic) }
        func copied() -> [String] { ((board.readObjects(forClasses: [NSURL.self]) as? [URL]) ?? []).map(\.lastPathComponent) }
        func send(_ name: String, _ data: Data, group: UInt8, index: Int) async throws -> [UInt8] {
            [try await manager.receiveFile(.phoneFile, announce(name, size: data.count, group: group, index: index)),
             try await manager.receiveFile(.phoneFilePart, data), try await manager.receiveFile(.phoneFileEnd, end(data.count))]
        }
        var status = try await send("영상.mp4", Data([1, 2, 3]), group: 1, index: 0)
        XCTAssertEqual(status, [0, 0, 1]); XCTAssertEqual(copied(), ["영상.mp4"])
        let photo = await manager.receivePhoto(try ClipboardImage(encoded: JPEGFixture.data), try ShareGroup(body: Data(repeating: 1, count: 8) + Data([3, 0, 1, 0])))
        XCTAssertEqual(photo, 1); XCTAssertEqual(copied().count, 2)
        status = try await send("a.pdf", Data([4]), group: 1, index: 2)
        XCTAssertEqual(status.last, 1); XCTAssertEqual(copied().first, "영상.mp4"); XCTAssertEqual(copied().last, "a.pdf"); XCTAssertEqual(copied().count, 3)

        // The user copies something while a file is arriving.
        _ = try await manager.receiveFile(.phoneFile, announce("b.pdf", group: 2)); _ = try await manager.receiveFile(.phoneFilePart, Data([5]))
        board.clearContents(); board.setString("the user's own copy", forType: .string)
        let late = try await manager.receiveFile(.phoneFileEnd, end(1))
        XCTAssertEqual(late, 0); XCTAssertEqual(board.string(forType: .string), "the user's own copy"); XCTAssertTrue(manager.hasReceivedItem)

        do { _ = try await manager.receiveFile(.phoneFilePart, Data([1])); XCTFail("Not announced") } catch { }
        _ = try await manager.receiveFile(.phoneFile, announce("c.pdf", group: 3))
        let stopped = try await manager.receiveFile(.phoneFileEnd, end(0, complete: false)); XCTAssertEqual(stopped, 0)
        XCTAssertFalse(manager.hasReceivedItem)
        XCTAssertEqual(try names(target), ["a.pdf", "b.pdf", "영상.mp4"].sorted())
        _ = await store.exportImages([], into: photos)
        XCTAssertEqual(store.entries.filter { $0.kind == .file }.map(\.preview).sorted(), ["a.pdf", "b.pdf", "영상.mp4"].sorted())
        XCTAssertEqual(store.entries.first { $0.preview == "영상.mp4" }?.bytes, 3)
        XCTAssertFalse(archive.damagedFiles)
    }
}
