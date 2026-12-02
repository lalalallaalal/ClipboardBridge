import Foundation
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
    func snapshot() throws -> ([HistorySummary], Bool) {
        let store = try storage()
        return (try store.list(), store.damagedFiles)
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

@MainActor
final class HistoryStore: ObservableObject {
    @Published private(set) var entries: [HistorySummary] = []
    @Published private(set) var enabled: Bool
    @Published private(set) var status = "앞으로 공유한 항목을 이 기기에 암호화해 보관합니다."
    private let worker = HistoryWorker()
    private var tail: Task<Void, Never>?
    private var timer: Task<Void, Never>?
    private var started = false
    private var captureGeneration = 0
    private var pending = 0
    init() {
        enabled = UserDefaults.standard.object(forKey: "ClipboardBridge.historyEnabled") as? Bool ?? true
        if !enabled { status = "보관 꺼짐 — 기존 기록은 유지됩니다." }
    }
    func start() {
        guard !started else { return }; started = true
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
        status = value ? "앞으로 공유한 항목부터 보관합니다." : "보관 꺼짐 — 기존 기록은 유지됩니다."
    }
    private func enqueue(_ operation: @escaping @MainActor () async -> Void) {
        let previous = tail
        tail = Task { await previous?.value; await operation() }
    }
    private func reload() async throws {
        let (rows, damaged) = try await worker.snapshot()
        entries = rows
        if damaged { status = "일부 기록을 읽지 못했습니다. 안전을 위해 새 보관을 중지했습니다. 전체 삭제로 초기화할 수 있습니다." }
    }
    func refresh() {
        enqueue { [weak self] in
            guard let self else { return }
            do { try await self.reload() } catch { self.status = "기록을 열지 못했습니다. 전송은 계속 사용할 수 있습니다." }
        }
    }
    func record(direction: HistoryRecord.Direction, kind: HistoryRecord.Kind, payload: Data) {
        guard enabled else { return }
        guard pending < 8 else { status = "기록 저장이 밀려 이번 항목은 보관하지 못했습니다."; return }
        let record = HistoryRecord(direction: direction, kind: kind, payload: payload), generation = captureGeneration
        pending += 1
        enqueue { [weak self] in
            guard let self else { return }; defer { self.pending -= 1 }
            guard self.enabled, self.captureGeneration == generation else { return }
            do { try await self.worker.add(record); try await self.reload() }
            catch { self.status = "일부 기록을 저장하지 못했습니다. 전송 결과에는 영향이 없습니다." }
        }
    }
    func read(_ id: UUID, completion: @escaping @MainActor (HistoryRecord) -> Void) {
        enqueue { [weak self] in
            guard let self else { return }
            do { completion(try await self.worker.read(id)) }
            catch { self.status = "기록이 만료·삭제되었거나 읽을 수 없습니다."; try? await self.reload() }
        }
    }
    func previewImage(_ id: UUID) async throws -> CGImage {
        await tail?.value
        return try await worker.previewImage(id)
    }
    /// Explicit user export to a location chosen in the system save panel. The archived record is unchanged.
    func exportImage(_ id: UUID, to url: URL) async -> Bool {
        await tail?.value
        do {
            try await worker.exportImage(id, to: url)
            status = "이미지를 파일로 저장했습니다."
            return true
        } catch {
            status = "이미지를 저장하지 못했습니다. 기록이 만료됐거나 선택한 위치에 쓸 수 없습니다."
            return false
        }
    }
    func delete(_ id: UUID) {
        enqueue { [weak self] in
            guard let self else { return }
            do { try await self.worker.delete(id); try await self.reload(); self.status = "이 기기에서 기록을 삭제했습니다." }
            catch { self.status = "기록을 삭제하지 못했습니다." }
        }
    }
    func clear() {
        captureGeneration += 1
        enqueue { [weak self] in
            guard let self else { return }
            do { try await self.worker.clear(); self.entries = []; self.status = "이 기기의 기록을 모두 삭제했습니다." }
            catch { self.status = "기록을 삭제하지 못했습니다." }
        }
    }
}
