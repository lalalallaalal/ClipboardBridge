import Foundation

/// What sending a file needs from the link. Tests stand in for it.
@MainActor
protocol FileLink: AnyObject {
    var ready: Bool { get }
    var acceptsFiles: Bool { get }
    /// The phone has said what it understands, or has had enough time to.
    var featuresSettled: Bool { get }
    /// The completion gets the phone's status, or nil when the link was lost.
    func sendFile(_ kind: LanProtocol.Kind, _ part: FileUpload.Part, completion: @escaping (UInt8?) -> Void) -> Bool
}

/// One file on its way to the phone: announce it, send it in parts, then say it is complete. The file is never in memory
/// as a whole. The Galaxy app sends its files the same way.
@MainActor
final class FileUpload {
    nonisolated struct Part: Sendable {
        let bytes: Data
        let digest: Data
        init(_ bytes: Data) { self.bytes = bytes; digest = SecureProtocol.hash(bytes) }
    }
    enum Reason { case sent, lost, cancelled, unreadable, tooLarge, notSaved }
    struct End: Equatable { let reason: Reason; var bytes = 0 }
    typealias Read = (@escaping @MainActor @Sendable (Result<Part?, Error>) -> Void) -> Void
    /// Parts on their way at the same time, so waiting for each answer does not slow a large file down.
    nonisolated static let window = 4

    private let file: ShareFile
    private let link: FileLink
    private let read: Read
    private let progress: (Int) -> Void
    private let finished: (End) -> Void
    private var stop: Reason?
    private var announced = false, reading = false, ending = false, over = false
    private var inFlight = 0, total = 0, arrived = 0

    /// `read` gives the next part, or nil at the end of the file.
    init(_ file: ShareFile, link: FileLink, read: @escaping Read, progress: @escaping (Int) -> Void, finished: @escaping (End) -> Void) {
        self.file = file; self.link = link; self.read = read; self.progress = progress; self.finished = finished
    }
    func start() {
        transmit(.file, Part(file.body)) { status in
            if status == ShareFile.notSaved { self.finish(.notSaved) } else { self.announced = true; self.advance() }
        }
    }
    /// Tells the phone to throw away what it has. A file that is already complete still counts.
    func cancel() {
        guard !over, !ending else { return }
        stop = stop ?? .cancelled
        if announced { end(complete: false) } // Without waiting for a read that may never return.
    }
    private func advance() {
        guard !over, !ending else { return }
        if stop != nil { end(complete: false); return }
        guard !reading, inFlight < Self.window else { return }
        reading = true
        read { result in
            self.reading = false
            guard !self.over, !self.ending else { return }
            var part: Part?
            do { part = try result.get() } catch { self.stop = self.stop ?? .unreadable }
            if let part, self.total + part.bytes.count > ShareFile.maxSize { self.stop = self.stop ?? .tooLarge }
            guard self.stop == nil else { self.end(complete: false); return }
            guard let part else { self.end(complete: true); return }
            let count = part.bytes.count
            self.total += count; self.inFlight += 1
            self.transmit(.filePart, part) { status in
                self.inFlight -= 1
                if status == ShareFile.notSaved { if !self.ending { self.stop = self.stop ?? .notSaved } }
                else { self.arrived += count; if self.stop == nil { self.progress(self.arrived) } }
                self.advance()
            }
            self.advance()
        }
    }
    private func end(complete: Bool) {
        ending = true
        transmit(.fileEnd, Part(ShareFile.End(complete: complete, size: total).body)) { status in
            self.finish(self.stop ?? (status == ShareFile.notSaved ? .notSaved : .sent))
        }
    }
    private func transmit(_ kind: LanProtocol.Kind, _ part: Part, answered: @escaping (UInt8) -> Void) {
        guard !over else { return }
        let accepted = link.sendFile(kind, part) { status in
            guard !self.over else { return }
            if let status { answered(status) } else { self.finish(.lost) }
        }
        if !accepted { finish(.lost) }
    }
    private func finish(_ reason: Reason) {
        guard !over else { return }
        over = true; finished(End(reason: reason, bytes: total))
    }
}

/// Reads one file from the beginning, on its own queue: a slow disk, or a file that still has to come from iCloud, must not
/// hold up anything else.
nonisolated final class FileReader: @unchecked Sendable {
    private let url: URL
    private let queue = DispatchQueue(label: "ClipboardBridge.file", qos: .userInitiated)
    private var handle: FileHandle? // Queue only.
    init(_ url: URL) { self.url = url }
    func next(_ done: @escaping @MainActor @Sendable (Result<FileUpload.Part?, Error>) -> Void) {
        queue.async { [self] in
            let result = Result<FileUpload.Part?, Error> {
                let source = try handle ?? FileHandle(forReadingFrom: url)
                handle = source
                guard let bytes = try source.read(upToCount: LanProtocol.maxFilePart), !bytes.isEmpty else { return nil }
                return FileUpload.Part(bytes)
            }
            Task { @MainActor in done(result) }
        }
    }
    func close() { queue.async { [self] in try? handle?.close(); handle = nil } }
}

/// What became of the files the user sent together, and how the user reads it.
nonisolated struct FileTally: Equatable {
    var sent = 0
    var folders = 0
    var unreadable = 0
    var tooLarge = 0
    var tooMany = 0
    var notSaved = 0
    var skipped: Int { folders + unreadable + tooLarge + tooMany + notSaved }
    var result: String {
        let reasons = [
            (folders, "폴더 \(folders)개는 압축해서 보내 주세요."),
            (unreadable, "\(unreadable)개는 읽지 못했어요."),
            (tooLarge, "\(tooLarge)개는 1GB가 넘어요."),
            (tooMany, "\(tooMany)개는 한 번에 보낼 수 있는 100개를 넘었어요."),
            (notSaved, "\(notSaved)개는 Galaxy에 저장하지 못했어요. Galaxy의 저장 공간을 확인해 주세요."),
        ].filter { $0.0 > 0 }.map(\.1)
        let head = sent > 0 ? "파일 \(sent)개를 보냈어요. Galaxy의 다운로드 › ClipboardBridge에 있어요." : "보내지 못했어요."
        return ([head] + reasons).joined(separator: " ")
    }
}
