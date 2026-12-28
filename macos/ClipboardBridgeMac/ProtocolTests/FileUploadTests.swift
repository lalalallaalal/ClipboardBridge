import XCTest
@testable import ClipboardBridgeProtocol

/// Answers like a phone, one step at a time or on its own.
@MainActor
private final class FakeLink: FileLink {
    var ready = true, acceptsFiles = true, featuresSettled = true
    var automatic: ((LanProtocol.Kind, Data) -> UInt8?)?
    private(set) var log: [(kind: LanProtocol.Kind, bytes: Data)] = []
    private var open: [(UInt8?) -> Void] = []
    func sendFile(_ kind: LanProtocol.Kind, _ part: FileUpload.Part, completion: @escaping (UInt8?) -> Void) -> Bool {
        guard ready else { return false }
        XCTAssertEqual(part.digest, SecureProtocol.hash(part.bytes))
        log.append((kind, part.bytes)); open.append(completion)
        if let automatic { let status = automatic(kind, part.bytes); Task { @MainActor in self.answer(status) } }
        return true
    }
    func answer(_ status: UInt8? = 0) { open.removeFirst()(status) }
    var waiting: Int { open.count }
}

@MainActor
final class FileUploadTests: XCTestCase {
    private var link = FakeLink()
    private var reads: [@MainActor @Sendable (Result<FileUpload.Part?, Error>) -> Void] = []
    private var ends: [FileUpload.End] = []
    private var arrived: [Int] = []
    private func upload(size: Int? = 6) throws -> FileUpload {
        link = FakeLink(); reads = []; ends = []; arrived = []
        return FileUpload(try ShareFile(group: ShareGroup(id: Data(count: 8), total: 1, index: 0), name: "a.bin", size: size), link: link,
                          read: { self.reads.append($0) }, progress: { self.arrived.append($0) }, finished: { self.ends.append($0) })
    }
    private func part(_ count: Int = 3) { reads.removeFirst()(.success(FileUpload.Part(Data(count: count)))) }
    private func endOfFile() { reads.removeFirst()(.success(nil)) }

    func testAnnouncesSendsPartsAndConfirmsTheRealSize() throws {
        try upload().start(); XCTAssertTrue(reads.isEmpty) // Nothing is read before the phone is ready.
        link.answer(); part(); part(); endOfFile()
        link.answer(); link.answer(); XCTAssertTrue(ends.isEmpty); link.answer()
        XCTAssertEqual(ends, [FileUpload.End(reason: .sent, bytes: 6)]); XCTAssertEqual(arrived, [3, 6])
        XCTAssertEqual(link.log.map(\.kind), [.file, .filePart, .filePart, .fileEnd])
        XCTAssertEqual(try ShareFile.End(body: link.log[3].bytes), ShareFile.End(complete: true, size: 6))
    }
    func testHoldsOnlyAFewPartsInMemory() throws {
        try upload(size: nil).start(); link.answer()
        for _ in 0..<FileUpload.window { part() }
        XCTAssertTrue(reads.isEmpty); link.answer(); XCTAssertEqual(reads.count, 1)
    }
    func testCancellingDoesNotWaitForAStalledRead() throws {
        let upload = try upload(); upload.start(); link.answer(); part()
        upload.cancel(); upload.cancel()
        XCTAssertEqual(try ShareFile.End(body: link.log.last!.bytes), ShareFile.End(complete: false, size: 3))
        part() // Comes too late and is ignored.
        link.answer(); link.answer()
        XCTAssertEqual(ends.map(\.reason), [.cancelled]); XCTAssertEqual(link.log.count, 3)
    }
    func testProblemsOnEitherSideEndTheFileOnce() throws {
        try upload().start(); link.answer(ShareFile.notSaved); XCTAssertEqual(ends.map(\.reason), [.notSaved])
        try upload().start(); link.answer(); part(); part()
        link.answer(ShareFile.notSaved); link.answer(ShareFile.notSaved); link.answer(ShareFile.notSaved)
        XCTAssertEqual(ends.map(\.reason), [.notSaved])
        try upload().start(); link.answer(); reads.removeFirst()(.failure(CocoaError(.fileReadUnknown))); link.answer()
        XCTAssertEqual(ends.map(\.reason), [.unreadable])
        try upload().start(); link.answer(); part(); link.answer(nil); XCTAssertEqual(ends.map(\.reason), [.lost])
        let unsent = try upload(); link.ready = false; unsent.start(); XCTAssertEqual(ends.map(\.reason), [.lost])
    }
}

/// Counts the access to one picked file, as the sandbox does.
private final class PickedURL: NSURL, @unchecked Sendable {
    nonisolated(unsafe) static var open = 0
    nonisolated(unsafe) static var started = 0
    override func startAccessingSecurityScopedResource() -> Bool { Self.open += 1; Self.started += 1; return true }
    override func stopAccessingSecurityScopedResource() { Self.open -= 1 }
    override func copy(with zone: NSZone? = nil) -> Any { self }
}

@MainActor
final class FileSenderTests: XCTestCase {
    private var folder = URL(fileURLWithPath: "/")
    private let link = FakeLink()
    private var delivered: [String] = []
    override func setUp() async throws {
        folder = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        link.automatic = { _, _ in 0 }
    }
    override func tearDown() async throws { try? FileManager.default.removeItem(at: folder) }
    private func file(_ name: String, _ data: Data) throws -> URL {
        let url = folder.appendingPathComponent(name); try data.write(to: url); return url
    }
    private func sender() -> FileSender {
        let sender = FileSender(link: link); sender.delivered = { [unowned self] name, size in delivered.append("\(name):\(size)") }; return sender
    }
    private func settle(_ sender: FileSender) async throws {
        for _ in 0..<500 where sender.phase == .sending { try await Task.sleep(for: .milliseconds(10)) }
    }
    func testSendsFilesInOrderWithTheirContents() async throws {
        let large = Data((0..<2_500_000).map { UInt8(truncatingIfNeeded: $0 &* 31) }), sender = sender()
        let sub = folder.appendingPathComponent("폴더"); try FileManager.default.createDirectory(at: sub, withIntermediateDirectories: true)
        sender.send([try file("보고서.pdf", large), sub, try file("빈 파일.txt", Data()), folder.appendingPathComponent("없음")])
        try await settle(sender)
        XCTAssertEqual(sender.phase, .idle); XCTAssertEqual(delivered, ["보고서.pdf:2500000", "빈 파일.txt:0"])
        XCTAssertEqual(link.log.filter { $0.kind == .filePart }.reduce(Data()) { $0 + $1.bytes }, large)
        let files = try link.log.filter { $0.kind == .file }.map { try ShareFile(body: $0.bytes) }
        XCTAssertEqual(files.map(\.group.index), [0, 1]); XCTAssertEqual(files.map(\.group.total), [2, 2]); XCTAssertEqual(files[0].group.id, files[1].group.id)
        for text in ["파일 2개", "폴더 1개", "1개는 읽지 못했어요"] { XCTAssertTrue(sender.message.contains(text), sender.message) }
    }
    func testALostLinkKeepsTheRestForTheUser() async throws {
        let sender = sender(); var steps = 0
        link.automatic = { _, _ in steps += 1; return steps < 5 ? 0 : nil } // One small file takes three steps.
        sender.send([try file("a", Data([1])), try file("b", Data([2]))]); try await settle(sender)
        XCTAssertEqual(sender.phase, .paused); XCTAssertEqual(sender.remaining, 1); XCTAssertEqual(delivered, ["a:1"])
        link.automatic = { _, _ in 0 }; sender.resume(); try await settle(sender)
        XCTAssertEqual(delivered, ["a:1", "b:1"]); XCTAssertEqual(sender.phase, .idle)
    }
    func testStoppingAndGivingUp() async throws {
        let sender = sender(); link.automatic = nil
        sender.send([try file("a", Data([1]))]); while link.waiting == 0 { await Task.yield() }
        sender.stop(); link.automatic = { _, _ in 0 }; link.answer(); try await settle(sender)
        XCTAssertEqual(sender.phase, .paused); XCTAssertTrue(delivered.isEmpty)
        sender.dismiss(); XCTAssertEqual(sender.phase, .idle); XCTAssertEqual(sender.remaining, 0); XCTAssertEqual(sender.message, "")
    }
    func testAccessToEveryFileIsGivenBack() async throws {
        PickedURL.open = 0; PickedURL.started = 0
        func picked(_ name: String) throws -> URL { PickedURL(fileURLWithPath: try file(name, Data([1])).path) as URL }
        let sender = sender(), sub = folder.appendingPathComponent("폴더"); try FileManager.default.createDirectory(at: sub, withIntermediateDirectories: true)
        sender.send([try picked("a"), PickedURL(fileURLWithPath: sub.path) as URL, try picked("b")]); try await settle(sender)
        XCTAssertEqual(delivered.count, 2); XCTAssertEqual(PickedURL.started, 3); XCTAssertEqual(PickedURL.open, 0)
        // Kept while the user can still continue, given back when they do not.
        link.ready = false; sender.send([try picked("c"), try picked("d")]); try await settle(sender)
        XCTAssertEqual(sender.phase, .paused); XCTAssertEqual(PickedURL.open, 2)
        sender.dismiss(); XCTAssertEqual(PickedURL.open, 0)
    }
    func testAnOlderPhoneGetsNothing() async throws {
        let sender = sender(); link.acceptsFiles = false
        sender.send([try file("a", Data([1]))]); try await settle(sender)
        XCTAssertTrue(link.log.isEmpty); XCTAssertEqual(sender.phase, .idle); XCTAssertTrue(sender.message.contains("업데이트"))
        link.ready = false; sender.send([try file("b", Data([1]))]); try await settle(sender)
        XCTAssertEqual(sender.phase, .paused); XCTAssertEqual(sender.remaining, 1)
    }
}
