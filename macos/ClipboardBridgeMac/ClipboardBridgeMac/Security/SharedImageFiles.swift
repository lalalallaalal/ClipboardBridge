import Foundation

/// Ordinary image files for dragging or pasting into other apps. Chat apps such as Claude and KakaoTalk accept only real
/// files, so a readable copy has to exist for a while. Copies stay in this app's private temporary folder, are made only
/// for images the user drags or copies or shared together on the phone, and are removed after an hour, with their record, and when the app starts or quits.
@MainActor
final class SharedImageFiles {
    static let lifetime: TimeInterval = 3600
    private let folder: URL
    private var lastUsed: [UUID: Date] = [:]
    private var files: [UUID: URL] = [:]
    /// Dropped into another app, which may still be reading.
    private var taken: Set<UUID> = []
    /// Photos shared together on the phone. They can outnumber what the history keeps, so they do not depend on a record.
    private var received: Set<UUID> = []

    init(folder: URL = FileManager.default.temporaryDirectory.appendingPathComponent("SharedImages", isDirectory: true)) {
        self.folder = folder
    }

    /// Makes missing copies at once and in parallel, because a drag cannot wait. Images that cannot be read are left out.
    func make(_ images: [(id: UUID, name: String)], from reader: HistoryReader, now: Date = Date()) -> [UUID: URL] {
        let missing = images.filter { files[$0.id].map { !FileManager.default.fileExists(atPath: $0.path) } ?? true }
        for (id, url) in Self.write(missing, from: reader, into: folder) { files[id] = url }
        var result: [UUID: URL] = [:]
        for image in images { if let url = files[image.id] { result[image.id] = url; lastUsed[image.id] = now } }
        return result
    }
    /// Writes a photo that just arrived. False if there is no room for it.
    func receive(_ data: Data, id: UUID, name: String, now: Date = Date()) async -> Bool {
        let folder = folder
        let url = await Task.detached(priority: .userInitiated) { try? Self.write(data, name: name, into: folder.appendingPathComponent(id.uuidString, isDirectory: true)) }.value
        guard let url else { return false }
        files[id] = url; lastUsed[id] = now; received.insert(id)
        return true
    }
    func existing(_ id: UUID, now: Date = Date()) -> URL? {
        guard let url = files[id], FileManager.default.fileExists(atPath: url.path) else { return nil }
        lastUsed[id] = now
        return url
    }
    /// The user deleted this record, so the photo goes with it.
    func forget(_ id: UUID) { remove([id]) }
    /// A drag that was not dropped anywhere leaves no copies behind, except ones another app already has.
    func dragEnded(_ ids: [UUID], dropped: Bool, inUse: Set<UUID>) {
        if dropped { taken.formUnion(ids) } else { remove(Set(ids).subtracting(inUse).subtracting(taken).subtracting(received)) }
    }
    private func remove(_ ids: some Sequence<UUID>) {
        for id in ids where files[id] != nil {
            try? FileManager.default.removeItem(at: folder.appendingPathComponent(id.uuidString))
            files[id] = nil; lastUsed[id] = nil; taken.remove(id); received.remove(id)
        }
    }
    /// Drops copies whose record is gone or that have not been used for an hour. `inUse` stays: it is on the clipboard.
    func prune(records: Set<UUID>, inUse: Set<UUID>, now: Date = Date()) {
        remove(lastUsed.filter { id, used in
            (!records.contains(id) && !received.contains(id)) || (!inUse.contains(id) && now.timeIntervalSince(used) >= Self.lifetime)
        }.map(\.key))
    }
    /// Also clears what a crash may have left behind.
    func removeAll() {
        try? FileManager.default.removeItem(at: folder)
        files = [:]; lastUsed = [:]; taken = []; received = []
    }

    /// Each copy has its own folder, so its file name can stay the plain export name.
    private nonisolated static func write(_ images: [(id: UUID, name: String)], from reader: HistoryReader, into folder: URL) -> [(UUID, URL)] {
        guard !images.isEmpty else { return [] }
        let lock = NSLock()
        nonisolated(unsafe) var written: [(UUID, URL)] = []
        DispatchQueue.concurrentPerform(iterations: images.count) { index in
            let (id, name) = images[index], own = folder.appendingPathComponent(id.uuidString, isDirectory: true)
            do {
                let record = try reader.read(id)
                guard record.kind == .image else { return }
                let url = try write(record.payload, name: name, into: own)
                lock.withLock { written.append((id, url)) }
            } catch { }
        }
        return written
    }
    private nonisolated static func write(_ data: Data, name: String, into own: URL) throws -> URL {
        do {
            try FileManager.default.createDirectory(at: own, withIntermediateDirectories: true, attributes: [.posixPermissions: 0o700])
            let url = own.appendingPathComponent(name)
            try data.write(to: url)
            try FileManager.default.setAttributes([.posixPermissions: 0o600], ofItemAtPath: url.path)
            return url
        } catch { try? FileManager.default.removeItem(at: own); throw error }
    }
}
