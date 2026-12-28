import Foundation
import AppKit
import Combine
import Security
import CryptoKit
import ImageIO
import UniformTypeIdentifiers

nonisolated enum HistoryKey {
    static func load(allowCreate: Bool) throws -> Data {
        var query: [String: Any] = [kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: "com.lala.ClipboardBridgeMac.history-v1", kSecAttrAccount as String: "local-history"]
        var request = query
        request[kSecReturnData as String] = true; request[kSecMatchLimit as String] = kSecMatchLimitOne
        var result: CFTypeRef?
        let status = SecItemCopyMatching(request as CFDictionary, &result)
        if status == errSecSuccess, let data = result as? Data, data.count == 32 { return data }
        guard status == errSecItemNotFound, allowCreate else { throw SecureProtocol.Failure.invalid }
        let key = SymmetricKey(size: .bits256).withUnsafeBytes { Data($0) }
        query[kSecValueData as String] = key
        query[kSecAttrAccessible as String] = kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
        guard SecItemAdd(query as CFDictionary, nil) == errSecSuccess else { throw SecureProtocol.Failure.invalid }
        return key
    }
}

private actor HistoryWorker {
    private var archive: HistoryArchive?
    /// Tests pass their own archive; the app opens its folder and Keychain key on first use.
    init(archive: sending HistoryArchive?) { self.archive = archive }
    private func folder() throws -> URL {
        let root = try FileManager.default.url(for: .applicationSupportDirectory, in: .userDomainMask, appropriateFor: nil, create: true)
        var url = root.appendingPathComponent("ClipboardBridge/History-v1", isDirectory: true)
        try FileManager.default.createDirectory(at: url, withIntermediateDirectories: true, attributes: [.posixPermissions: 0o700])
        var values = URLResourceValues(); values.isExcludedFromBackup = true
        try url.setResourceValues(values)
        return url
    }
    private func storage() throws -> HistoryArchive {
        if let archive { return archive }
        let directory = try folder()
        let existing = try FileManager.default.contentsOfDirectory(at: directory, includingPropertiesForKeys: nil).contains { $0.pathExtension == "cbh" }
        let value = try HistoryArchive(directory: directory, key: HistoryKey.load(allowCreate: !existing))
        archive = value
        return value
    }
    func snapshot() throws -> ([HistorySummary], Bool, HistoryReader) {
        let store = try storage()
        return (try store.list(), store.damagedFiles, store.reader)
    }
    func add(_ record: HistoryRecord) throws {
        var thumbnail: Data?
        if record.kind == .image,
           let source = CGImageSourceCreateWithData(record.payload as CFData, nil),
           let image = CGImageSourceCreateThumbnailAtIndex(source, 0, [kCGImageSourceCreateThumbnailFromImageAlways: true,
                kCGImageSourceThumbnailMaxPixelSize: 192, kCGImageSourceCreateThumbnailWithTransform: true] as CFDictionary) {
            let data = NSMutableData()
            if let target = CGImageDestinationCreateWithData(data, UTType.jpeg.identifier as CFString, 1, nil) {
                CGImageDestinationAddImage(target, image, [kCGImageDestinationLossyCompressionQuality: 0.65] as CFDictionary)
                if CGImageDestinationFinalize(target), data.length <= 65536 { thumbnail = data as Data }
            }
        }
        let store = try storage()
        guard !store.damagedFiles else { throw SecureProtocol.Failure.invalid }
        try store.append(HistoryRecord(id: record.id, date: record.date, direction: record.direction, kind: record.kind, payload: record.payload, thumbnail: thumbnail))
    }
    func read(_ id: UUID) throws -> HistoryRecord {
        let store = try storage()
        guard try store.list().contains(where: { $0.id == id }) else { throw SecureProtocol.Failure.invalid }
        return try store.read(id)
    }
    func previewImage(_ id: UUID) throws -> CGImage {
        try Task.checkCancellation()
        let record = try read(id)
        guard record.kind == .image,
              let source = CGImageSourceCreateWithData(record.payload as CFData, nil),
              let image = CGImageSourceCreateImageAtIndex(source, 0, [kCGImageSourceShouldCacheImmediately: true] as CFDictionary)
        else { throw SecureProtocol.Failure.invalid }
        return image
    }
    /// Sharper than the stored thumbnail, much smaller than the photo. Kept in memory only.
    func albumImage(_ id: UUID, maxEdge: Int) throws -> CGImage {
        try Task.checkCancellation()
        let record = try read(id)
        guard record.kind == .image,
              let source = CGImageSourceCreateWithData(record.payload as CFData, [kCGImageSourceShouldCache: false] as CFDictionary),
              let image = CGImageSourceCreateThumbnailAtIndex(source, 0, [kCGImageSourceCreateThumbnailFromImageAlways: true,
                kCGImageSourceThumbnailMaxPixelSize: maxEdge, kCGImageSourceCreateThumbnailWithTransform: true,
                kCGImageSourceShouldCacheImmediately: true] as CFDictionary)
        else { throw SecureProtocol.Failure.invalid }
        return image
    }
    /// Saves into a folder the user chose, never replacing a file that is already there.
    func exportImage(_ id: UUID, named name: String, into folder: URL) throws {
        let record = try read(id)
        guard record.kind == .image else { throw SecureProtocol.Failure.invalid }
        _ = try HistorySummary.numbered(name) { candidate in
            let url = folder.appendingPathComponent(candidate)
            do { try record.payload.write(to: url, options: .withoutOverwriting); return true }
            catch CocoaError.fileWriteFileExists { return false }
            catch { try? FileManager.default.removeItem(at: url); throw error }
        }
    }
    func exportImage(_ id: UUID, to url: URL) throws {
        let record = try read(id)
        guard record.kind == .image else { throw SecureProtocol.Failure.invalid }
        // Plain write: the sandbox grants the file chosen in the save panel, not a sibling temporary file.
        do { try record.payload.write(to: url) }
        catch { try? FileManager.default.removeItem(at: url); throw error }
    }
    func delete(_ id: UUID) throws { try storage().delete(id) }
    func clear() throws {
        // Also works when the key is unavailable. Only this dedicated local history folder is affected.
        for file in try FileManager.default.contentsOfDirectory(at: folder(), includingPropertiesForKeys: nil) where file.pathExtension == "cbh" { try FileManager.default.removeItem(at: file) }
        archive = nil
    }
}

/// Something other apps can take as a file: a photo from the history, or a file in the folder for received files.
enum SharedItem: Equatable {
    case photo(UUID), file(URL)
    var photo: UUID? { if case let .photo(id) = self { id } else { nil } }
}

@MainActor
final class HistoryStore: ObservableObject {
    @Published private(set) var entries: [HistorySummary] = []
    @Published private(set) var enabled: Bool
    @Published private(set) var status = "주고받은 내용을 이 Mac에 암호화해서 보관해요."
    private let worker: HistoryWorker
    private var reader: HistoryReader?
    private let sharedFiles: SharedImageFiles
    private var onClipboard: (ids: Set<UUID>, changeCount: Int)?
    private var tail: Task<Void, Never>?
    private var timer: Task<Void, Never>?
    private var started = false
    private var captureGeneration = 0
    private var pending = 0
    init(archive: sending HistoryArchive? = nil, sharedFiles: SharedImageFiles? = nil) {
        worker = HistoryWorker(archive: archive)
        self.sharedFiles = sharedFiles ?? SharedImageFiles()
        enabled = UserDefaults.standard.object(forKey: "ClipboardBridge.historyEnabled") as? Bool ?? true
        if !enabled { status = "기록을 더 남기지 않아요. 지금까지의 기록은 그대로 있어요." }
    }
    func start() {
        guard !started else { return }; started = true
        sharedFiles.removeAll()
        refresh()
        timer = Task { [weak self] in
            while !Task.isCancelled {
                do { try await Task.sleep(for: .seconds(60)) } catch { return }
                guard let self else { return }; self.refresh()
            }
        }
    }
    func setEnabled(_ value: Bool) {
        enabled = value; captureGeneration += 1
        UserDefaults.standard.set(value, forKey: "ClipboardBridge.historyEnabled")
        status = value ? "지금부터 주고받는 내용을 보관해요." : "기록을 더 남기지 않아요. 지금까지의 기록은 그대로 있어요."
    }
    private func enqueue(_ operation: @escaping @MainActor () async -> Void) {
        let previous = tail
        tail = Task { await previous?.value; await operation() }
    }
    private func reload() async throws {
        let (rows, damaged, reader) = try await worker.snapshot()
        entries = rows; self.reader = reader
        pruneSharedFiles()
        if damaged { status = "일부 기록을 읽지 못해 새 기록을 남기지 않고 있어요. ‘전체 삭제’를 누르면 처음부터 다시 시작할 수 있어요." }
    }
    func refresh() {
        enqueue { [weak self] in
            guard let self else { return }
            do { try await self.reload() } catch { self.status = "기록을 열지 못했어요. 보내고 받는 데는 문제없어요." }
        }
    }
    func record(direction: HistoryRecord.Direction, kind: HistoryRecord.Kind, payload: Data, id: UUID = UUID()) {
        guard enabled else { return }
        guard pending < 8 else { status = "한꺼번에 많이 주고받아 방금 내용은 기록하지 못했어요."; return }
        let record = HistoryRecord(id: id, direction: direction, kind: kind, payload: payload), generation = captureGeneration
        pending += 1
        enqueue { [weak self] in
            guard let self else { return }; defer { self.pending -= 1 }
            guard self.enabled, self.captureGeneration == generation else { return }
            do { try await self.worker.add(record); try await self.reload() }
            catch { self.status = "일부 기록을 저장하지 못했어요. 보내고 받는 데는 문제없어요." }
        }
    }
    /// Lets a long series of items wait for the encryption to catch up instead of losing records.
    func afterBacklog() async { if pending >= 4 { await tail?.value } }
    func read(_ id: UUID, completion: @escaping @MainActor (HistoryRecord) -> Void) {
        enqueue { [weak self] in
            guard let self else { return }
            do { completion(try await self.worker.read(id)) }
            catch { self.status = "이 기록을 열 수 없어요. 보관 기간이 지났거나 삭제됐을 수 있어요."; try? await self.reload() }
        }
    }
    /// One of several photos shared together: a real file for pasting them all, and a normal record. False if the file
    /// could not be written. Waits for the encryption to catch up, so a long series does not lose records.
    func receivePhoto(_ image: ClipboardImage, id: UUID, name: String) async -> Bool {
        await afterBacklog()
        record(direction: .toMac, kind: .image, payload: image.data, id: id)
        return await sharedFiles.receive(image.data, id: id, name: name)
    }
    /// Real files of these images, in the given order, for other apps to take. See `SharedImageFiles`.
    func files(for ids: [UUID]) -> [URL] {
        let found = fileURLs(for: ids)
        return ids.compactMap { found[$0] }
    }
    private func fileURLs(for ids: [UUID]) -> [UUID: URL] {
        let names = HistorySummary.exportFileNames(for: entries)
        var found = reader.map { sharedFiles.make(ids.compactMap { id in names[id].map { (id, $0) } }, from: $0) } ?? [:]
        for id in ids where found[id] == nil { found[id] = sharedFiles.existing(id) }
        return found
    }
    /// Copies several images the way Finder copies files. Returns how many.
    func copyFiles(_ ids: [UUID], to board: NSPasteboard) -> Int { copyFiles(ids.map(SharedItem.photo), to: board) }
    /// Files that are gone are left out.
    func copyFiles(_ items: [SharedItem], to board: NSPasteboard) -> Int {
        let ids = items.compactMap(\.photo), photos = fileURLs(for: ids)
        let urls = items.compactMap { item -> URL? in
            switch item {
            case let .photo(id): photos[id]
            case let .file(url): FileManager.default.fileExists(atPath: url.path) ? url : nil
            }
        }
        guard !urls.isEmpty else { return 0 }
        board.clearContents()
        guard board.writeObjects(urls.map { $0 as NSURL }) else { return 0 }
        onClipboard = (Set(ids), board.changeCount)
        return urls.count
    }
    func dragEnded(_ ids: [UUID], dropped: Bool) { sharedFiles.dragEnded(ids, dropped: dropped, inUse: idsOnClipboard) }
    func removeSharedFiles() { sharedFiles.removeAll() }
    private var idsOnClipboard: Set<UUID> {
        onClipboard.flatMap { NSPasteboard.general.changeCount == $0.changeCount ? $0.ids : nil } ?? []
    }
    private func pruneSharedFiles() { sharedFiles.prune(records: Set(entries.map(\.id)), inUse: idsOnClipboard) }
    func previewImage(_ id: UUID) async throws -> CGImage {
        await tail?.value
        return try await worker.previewImage(id)
    }
    /// Explicit user export to a location chosen in the system save panel. The archived record is unchanged.
    func exportImage(_ id: UUID, to url: URL) async -> Bool {
        await tail?.value
        do {
            try await worker.exportImage(id, to: url)
            status = "이미지를 저장했어요."
            return true
        } catch {
            status = "이미지를 저장하지 못했어요. 보관 기간이 지났거나 저장할 수 없는 위치예요."
            return false
        }
    }
    func albumImage(_ id: UUID, maxEdge: Int) async throws -> CGImage { try await worker.albumImage(id, maxEdge: maxEdge) }
    /// Same export for several images and one chosen folder. Returns how many were saved.
    @discardableResult
    func exportImages(_ ids: [UUID], into folder: URL) async -> Int {
        await tail?.value
        let names = HistorySummary.exportFileNames(for: entries)
        var saved = 0
        for id in ids {
            guard let name = names[id] else { continue }
            if (try? await worker.exportImage(id, named: name, into: folder)) != nil { saved += 1 }
        }
        status = saved == ids.count ? "이미지 \(saved)장을 저장했어요."
            : saved == 0 ? "이미지를 저장하지 못했어요. 보관 기간이 지났거나 저장할 수 없는 위치예요."
            : "\(ids.count)장 중 \(saved)장만 저장했어요. 나머지는 보관 기간이 지났거나 저장하지 못했어요."
        return saved
    }
    func delete(_ id: UUID) { delete([id]) }
    func delete(_ ids: [UUID]) {
        guard !ids.isEmpty else { return }
        enqueue { [weak self] in
            guard let self else { return }
            var deleted = 0
            for id in ids {
                self.sharedFiles.forget(id)
                if (try? await self.worker.delete(id)) != nil { deleted += 1 }
            }
            try? await self.reload()
            self.status = deleted < ids.count ? "기록을 삭제하지 못했어요."
                : deleted == 1 ? "기록을 삭제했어요." : "기록 \(deleted)개를 삭제했어요."
        }
    }
    func clear() {
        captureGeneration += 1
        enqueue { [weak self] in
            guard let self else { return }
            do { try await self.worker.clear(); self.entries = []; self.sharedFiles.removeAll(); self.status = "이 Mac의 기록을 모두 삭제했어요." }
            catch { self.status = "기록을 삭제하지 못했어요." }
        }
    }
}
