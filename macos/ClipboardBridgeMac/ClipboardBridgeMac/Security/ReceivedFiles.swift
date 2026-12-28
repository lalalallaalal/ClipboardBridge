import Foundation

/// Writes files from the phone into the received files folder, part by part, without ever holding a whole file. A file
/// gets its name only when it is complete, never replaces another one, and is never opened by this app.
actor ReceivedFiles {
    enum End: Equatable { case saved(URL), discarded, failed }
    private struct Download {
        let token: UUID
        let folder: URL
        let name: String
        let partial: URL
        /// Nil once writing has failed. The phone may still have parts on their way.
        var handle: FileHandle?
        var size = 0
    }
    private static let suffix = ".clipboardbridge-part"
    private static let unfinishedKey = "ClipboardBridge.unfinishedFile"
    private var download: Download?

    /// False if there is no room or the folder cannot be written.
    func begin(_ file: ShareFile, token: UUID, in folder: URL) -> Bool {
        drop()
        let partial = folder.appendingPathComponent("." + token.uuidString + Self.suffix)
        do {
            try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
            if let size = file.size, let free = try? folder.resourceValues(forKeys: [.volumeAvailableCapacityForImportantUsageKey]).volumeAvailableCapacityForImportantUsage,
               free > 0, free < Int64(size) + 100 * 1_048_576 { return false }
            let descriptor = open(partial.path, O_CREAT | O_EXCL | O_WRONLY | O_NOFOLLOW | O_CLOEXEC, 0o644)
            guard descriptor >= 0 else { return false }
            UserDefaults.standard.set(true, forKey: Self.unfinishedKey)
            download = Download(token: token, folder: folder, name: FileNames.clean(file.name), partial: partial, handle: FileHandle(fileDescriptor: descriptor, closeOnDealloc: true))
            return true
        } catch { return false }
    }
    /// False if this file could not be stored.
    func append(_ data: Data) throws -> Bool {
        guard let current = download else { throw SecureProtocol.Failure.invalid }
        guard current.size + data.count <= ShareFile.maxSize else { drop(); throw SecureProtocol.Failure.invalid }
        download?.size += data.count
        guard let handle = current.handle else { return false }
        do { try handle.write(contentsOf: data); return true }
        catch {
            // Frees the space at once instead of when the phone notices.
            try? handle.close(); try? FileManager.default.removeItem(at: current.partial)
            download?.handle = nil
            return false
        }
    }
    func end(_ end: ShareFile.End) throws -> End {
        guard let current = download else { throw SecureProtocol.Failure.invalid }
        defer { drop() }
        guard end.complete else { return .discarded }
        guard let handle = current.handle else { return .failed }
        guard end.size == current.size else { throw SecureProtocol.Failure.invalid }
        do {
            try handle.close()
            var saved = current.partial
            _ = try HistorySummary.numbered(current.name) { candidate in
                saved = current.folder.appendingPathComponent(candidate)
                do { try FileManager.default.moveItem(at: current.partial, to: saved); return true }
                catch CocoaError.fileWriteFileExists { return false }
            }
            return .saved(saved)
        } catch { return .failed }
    }
    /// The link was lost. A newer file is left alone.
    func abandon(_ token: UUID) { if download?.token == token { drop() } }
    private func drop() {
        guard let current = download else { return }
        download = nil
        try? current.handle?.close()
        try? FileManager.default.removeItem(at: current.partial) // Already renamed when the file is complete.
        UserDefaults.standard.set(false, forKey: Self.unfinishedKey)
    }
    /// After a crash or quitting in the middle of a file. Does not touch the folders otherwise.
    func removeLeftovers(in folders: [URL], force: Bool = false) {
        guard download == nil, force || UserDefaults.standard.bool(forKey: Self.unfinishedKey) else { return }
        for folder in folders {
            for file in (try? FileManager.default.contentsOfDirectory(at: folder, includingPropertiesForKeys: nil)) ?? []
            where file.lastPathComponent.hasPrefix(".") && file.lastPathComponent.hasSuffix(Self.suffix) { try? FileManager.default.removeItem(at: file) }
        }
        UserDefaults.standard.set(false, forKey: Self.unfinishedKey)
    }
}
