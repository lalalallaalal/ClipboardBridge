import Foundation
import CryptoKit

nonisolated struct HistoryRecord: Codable, Sendable {
    enum Direction: String, Codable, Sendable { case toPhone, toMac }
    enum Kind: String, Codable, Sendable { case text, image, file }
    let id: UUID
    let date: Date
    let direction: Direction
    let kind: Kind
    let payload: Data
    let thumbnail: Data?
    init(id: UUID = UUID(), date: Date = Date(), direction: Direction, kind: Kind, payload: Data, thumbnail: Data? = nil) {
        self.id = id; self.date = date; self.direction = direction; self.kind = kind
        self.payload = payload; self.thumbnail = thumbnail
    }
    func validate() throws {
        switch kind {
        case .text: _ = try SecureProtocol.strictText(payload)
        case .image: _ = try ClipboardImage(encoded: payload)
        case .file: _ = try HistoryFile(body: payload)
        }
        guard (thumbnail?.count ?? 0) <= 65536 else { throw SecureProtocol.Failure.invalid }
    }
    var summary: HistorySummary {
        let file = kind == .file ? try? HistoryFile(body: payload) : nil
        return HistorySummary(id: id, date: date, direction: direction, kind: kind, bytes: file?.size ?? payload.count,
            preview: file?.name ?? (kind == .text ? String((String(data: payload, encoding: .utf8) ?? "").prefix(160)) : "이미지"), thumbnail: thumbnail,
            imageFormat: kind == .image ? ClipboardImage.format(of: payload) : nil)
    }
}
/// All that is kept of a file: its name in the folder for received files, and its size.
nonisolated struct HistoryFile: Equatable {
    let name: String
    let size: Int
    var body: Data { SecureProtocol.u32(size) + SecureProtocol.u32(0) + Data(name.utf8) }
    init(name: String, size: Int) { self.name = name; self.size = size }
    init(body: Data) throws {
        let bytes = Data(body)
        guard (9...8 + ShareFile.maxName).contains(bytes.count), SecureProtocol.read32(bytes, 4) == 0 else { throw SecureProtocol.Failure.invalid }
        size = SecureProtocol.read32(bytes, 0); name = try SecureProtocol.strictText(bytes.subdata(in: 8..<bytes.count))
        guard size <= ShareFile.maxSize else { throw SecureProtocol.Failure.invalid }
    }
}
/// `bytes` is the size of what was shared, for a file not of what is kept.
nonisolated struct HistorySummary: Identifiable, Sendable {
    let id: UUID
    let date: Date
    let direction: HistoryRecord.Direction
    let kind: HistoryRecord.Kind
    let bytes: Int
    let preview: String
    let thumbnail: Data?
    /// PNG or JPEG for images, exactly as shared; nil for text.
    let imageFormat: ClipboardImage.Format?
    /// Suggested name when the user saves an archived image as a file; uses this device's local share time.
    static func exportFileName(for date: Date, format: ClipboardImage.Format = .png, timeZone: TimeZone = .current) -> String {
        let formatter = DateFormatter()
        formatter.locale = Locale(identifier: "en_US_POSIX"); formatter.timeZone = timeZone
        formatter.dateFormat = "yyyyMMdd_HHmmss"
        return "ClipboardBridge_\(formatter.string(from: date)).\(format.fileExtension)"
    }
    /// One distinct file name per image, for saving several at once. Images shared in the same second get _2, _3, …
    static func exportFileNames(for entries: [HistorySummary], timeZone: TimeZone = .current) -> [UUID: String] {
        var used = Set<String>(), names: [UUID: String] = [:]
        for entry in entries where entry.kind == .image {
            let name = exportFileName(for: entry.date, format: entry.imageFormat ?? .png, timeZone: timeZone)
            names[entry.id] = numbered(name) { used.insert($0).inserted }
        }
        return names
    }
    /// Photos shared together get one time and their position, so they stay in order wherever they are pasted.
    static func groupFileName(for date: Date, index: Int, format: ClipboardImage.Format, timeZone: TimeZone = .current) -> String {
        let name = exportFileName(for: date, format: format, timeZone: timeZone) as NSString
        return "\(name.deletingPathExtension)_\(String(format: "%03d", index + 1)).\(name.pathExtension)"
    }
    /// The first of name, name_2, name_3, … that `accepts` takes.
    static func numbered(_ name: String, accepts: (String) throws -> Bool) rethrows -> String {
        let base = (name as NSString).deletingPathExtension, ext = (name as NSString).pathExtension
        var candidate = name, number = 1
        while try !accepts(candidate) { number += 1; candidate = ext.isEmpty ? "\(name)_\(number)" : "\(base)_\(number).\(ext)" }
        return candidate
    }
}

/// Decrypts single records. It holds nothing that changes and records are written atomically, so any thread may use it.
nonisolated struct HistoryReader: Sendable {
    let directory: URL
    let key: SymmetricKey
    func path(_ id: UUID) -> URL { directory.appendingPathComponent(id.uuidString + ".cbh") }
    func aad(_ id: UUID) -> Data { Data(("ClipboardBridge/history/v1/" + id.uuidString).utf8) }
    func read(_ id: UUID) throws -> HistoryRecord {
        let file = path(id)
        let size = try file.resourceValues(forKeys: [.fileSizeKey]).fileSize ?? 0
        guard (28...12_000_000).contains(size) else { throw SecureProtocol.Failure.invalid }
        let box = try AES.GCM.SealedBox(combined: Data(contentsOf: file))
        let plain = try AES.GCM.open(box, using: key, authenticating: aad(id))
        let record = try JSONDecoder().decode(HistoryRecord.self, from: plain)
        guard record.id == id else { throw SecureProtocol.Failure.invalid }
        try record.validate()
        return record
    }
}

/// Owned by one worker actor (or synchronously by a test). Never accessed on the BLE queue.
nonisolated final class HistoryArchive {
    let reader: HistoryReader
    private let maxCount: Int
    private let maxBytes: Int
    private let retention: TimeInterval
    private var index: [UUID: (HistorySummary, Int)] = [:]
    private(set) var damagedFiles = false
    init(directory: URL, key: Data, now: Date = Date(), maxCount: Int = 100,
         maxBytes: Int = 128 * 1024 * 1024, retention: TimeInterval = 7 * 86400) throws {
        guard key.count == 32 else { throw SecureProtocol.Failure.invalid }
        reader = HistoryReader(directory: directory, key: SymmetricKey(data: key))
        self.maxCount = maxCount; self.maxBytes = maxBytes; self.retention = retention
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true, attributes: [.posixPermissions: 0o700])
        for file in try FileManager.default.contentsOfDirectory(at: directory, includingPropertiesForKeys: [.fileSizeKey]) where file.pathExtension == "cbh" {
            guard let id = UUID(uuidString: file.deletingPathExtension().lastPathComponent) else { continue }
            do {
                let record = try read(id)
                index[id] = (record.summary, try file.resourceValues(forKeys: [.fileSizeKey]).fileSize ?? 0)
            } catch { damagedFiles = true } // Leave unreadable files for explicit delete; never silently replace a lost key.
        }
        try prune(now: now)
    }
    private func path(_ id: UUID) -> URL { reader.path(id) }
    func read(_ id: UUID) throws -> HistoryRecord { try reader.read(id) }
    func append(_ record: HistoryRecord, now: Date = Date()) throws {
        guard !damagedFiles else { throw SecureProtocol.Failure.invalid }
        try record.validate()
        guard index[record.id] == nil else { return }
        let bytes = try AES.GCM.seal(JSONEncoder().encode(record), using: reader.key, authenticating: reader.aad(record.id)).combined!
        guard bytes.count <= maxBytes else { throw SecureProtocol.Failure.invalid }
        try bytes.write(to: path(record.id), options: .atomic)
        try FileManager.default.setAttributes([.posixPermissions: 0o600], ofItemAtPath: path(record.id).path)
        index[record.id] = (record.summary, bytes.count)
        try prune(now: now)
    }
    func list(now: Date = Date()) throws -> [HistorySummary] {
        try prune(now: now)
        return index.values.map { $0.0 }.sorted { $0.date == $1.date ? $0.id.uuidString > $1.id.uuidString : $0.date > $1.date }
    }
    func delete(_ id: UUID) throws {
        if FileManager.default.fileExists(atPath: path(id).path) { try FileManager.default.removeItem(at: path(id)) }
        index.removeValue(forKey: id)
    }
    func clear() throws {
        for file in try FileManager.default.contentsOfDirectory(at: reader.directory, includingPropertiesForKeys: nil) where file.pathExtension == "cbh" { try FileManager.default.removeItem(at: file) }
        index.removeAll(); damagedFiles = false
    }
    private func prune(now: Date) throws {
        for (id, row) in index where now.timeIntervalSince(row.0.date) >= retention { try delete(id) }
        var rows = index.values.sorted { $0.0.date == $1.0.date ? $0.0.id.uuidString > $1.0.id.uuidString : $0.0.date > $1.0.date }
        var bytes = rows.reduce(0) { $0 + $1.1 }
        while rows.count > maxCount || bytes > maxBytes {
            guard let last = rows.popLast() else { break }
            try delete(last.0.id); bytes -= last.1
        }
    }
}
