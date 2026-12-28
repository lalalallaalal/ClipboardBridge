import Foundation
import Combine

/// Sends the files the user picked, one after the other. Copying text and pictures goes on meanwhile. After a lost link
/// nothing is sent again on its own: the user continues with the rest.
@MainActor
final class FileSender: ObservableObject {
    enum Phase { case idle, sending, paused }
    private struct Item {
        let url: URL
        let name: String
        let size: Int
        /// The URL as the user gave it. Access is tied to this very one, not to the file that a link leads to.
        let scope: URL?
    }
    @Published private(set) var phase = Phase.idle
    @Published private(set) var message = ""
    @Published private(set) var progress = 0.0
    var remaining: Int { items.count - next }
    /// Called for every file that has arrived.
    var delivered: (String, Int) async -> Void = { _, _ in }
    private let link: FileLink
    private var items: [Item] = []
    private var next = 0
    private var group = Data()
    private var tally = FileTally()
    private var upload: FileUpload?
    private var stopping = false

    init(link: FileLink) { self.link = link }

    /// Files added while others are being sent join them.
    func send(_ urls: [URL]) {
        if phase == .idle { items = []; next = 0; tally = FileTally(); group = SecureProtocol.randomBytes(8) }
        for url in urls where url.isFileURL { add(url) }
        guard remaining > 0 else { message = tally.skipped > 0 ? tally.result : "보낼 파일이 없어요."; return }
        resume()
    }
    private func add(_ url: URL) {
        let scoped = url.startAccessingSecurityScopedResource(), file = url.resolvingSymlinksInPath()
        let values = try? file.resourceValues(forKeys: [.isRegularFileKey, .isDirectoryKey, .fileSizeKey])
        if values?.isDirectory == true { tally.folders += 1 }
        else if values?.isRegularFile != true { tally.unreadable += 1 }
        else if (values?.fileSize ?? 0) > ShareFile.maxSize { tally.tooLarge += 1 }
        else if items.count >= ShareGroup.maxItems { tally.tooMany += 1 }
        else {
            items.append(Item(url: file, name: FileNames.clean(url.lastPathComponent), size: values?.fileSize ?? 0, scope: scoped ? url : nil))
            return
        }
        if scoped { url.stopAccessingSecurityScopedResource() }
    }
    func resume() {
        guard phase != .sending, remaining > 0 else { return }
        phase = .sending; stopping = false; message = "보낼 준비를 하고 있어요."; progress = Double(next) / Double(items.count)
        Task {
            // No sleep and no App Nap while files are on their way.
            let activity = ProcessInfo.processInfo.beginActivity(options: .userInitiated, reason: "Sending files")
            await work()
            ProcessInfo.processInfo.endActivity(activity)
        }
    }
    /// The file that is on its way starts over when the user continues.
    func stop() { guard phase == .sending else { return }; stopping = true; upload?.cancel() }
    /// Gives up on the files that are left.
    func dismiss() { guard phase != .sending else { return }; clear(); message = "" }

    private func work() async {
        // Just after connecting, the phone may not have said yet what it understands.
        while link.ready, !link.featuresSettled, !stopping { try? await Task.sleep(for: .milliseconds(100)) }
        guard link.ready else { pause("Galaxy와 고속 연결되면 보낼 수 있어요. 연결된 뒤 ‘이어서 보내기’를 눌러 주세요."); return }
        if !stopping, !link.acceptsFiles {
            clear(); message = "Galaxy 앱이 아직 파일을 받지 못해요. Galaxy의 ClipboardBridge를 업데이트해 주세요."; return
        }
        while next < items.count {
            guard !stopping else { pause("보내기를 멈췄어요. \(remaining)개가 남았어요."); return }
            let item = items[next], end = await send(item)
            switch end.reason {
            case .sent: tally.sent += 1; await delivered(item.name, end.bytes)
            case .unreadable: tally.unreadable += 1
            case .tooLarge: tally.tooLarge += 1
            case .notSaved: tally.notSaved += 1
            case .cancelled: stopping = true; continue
            case .lost: pause("연결이 끊겨 멈췄어요. \(remaining)개가 남았어요."); return
            }
            release(item); next += 1
        }
        let result = tally.result
        clear(); message = result
    }
    private func send(_ item: Item) async -> FileUpload.End {
        guard let file = try? ShareFile(group: ShareGroup(id: group, total: items.count, index: next), name: item.name, size: item.size) else { return FileUpload.End(reason: .unreadable) }
        let reader = FileReader(item.url)
        show(item, bytes: 0)
        let end = await withCheckedContinuation { continuation in
            let upload = FileUpload(file, link: link, read: reader.next, progress: { [weak self] in self?.show(item, bytes: $0) },
                                    finished: { continuation.resume(returning: $0) })
            self.upload = upload
            upload.start()
        }
        upload = nil; reader.close()
        return end
    }
    private func show(_ item: Item, bytes: Int) {
        let part = item.size > 0 ? min(1, Double(bytes) / Double(item.size)) : 0, value = (Double(next) + part) / Double(items.count)
        // A large file is sent in hundreds of parts. The screen does not need more than a hundred steps per file.
        guard bytes == 0 || Int(value * 100) != Int(progress * 100) || Int(part * 100) != shown else { return }
        progress = value; shown = Int(part * 100)
        let amount = "\(sizeText(item.size)) 중 \(sizeText(bytes))"
        message = items.count == 1 ? "\(item.name) · \(amount)" : "\(items.count)개 중 \(next + 1)번째 · \(item.name) · \(amount)"
    }
    private var shown = 0
    private func pause(_ text: String) { phase = .paused; message = text }
    private func release(_ item: Item) { item.scope?.stopAccessingSecurityScopedResource() }
    private func clear() {
        for item in items.dropFirst(next) { release(item) }
        items = []; next = 0; progress = 0; phase = .idle
    }
}
