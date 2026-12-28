import Foundation
import Combine

/// Where files from the phone go: Downloads/ClipboardBridge, or a folder the user has picked. The sandbox forgets a
/// picked folder when the app quits, so a bookmark is kept. It also finds the folder again after it was moved or renamed.
@MainActor
final class ReceivedFolder: ObservableObject {
    static let bookmarkKey = "ClipboardBridge.receivedFolder"
    let standard: URL
    /// Nil while the standard folder is used.
    @Published private(set) var picked: URL?
    /// The picked folder was deleted or is on a disk that is not connected. It is used again once it is back.
    @Published private(set) var missing = false
    private let defaults: UserDefaults
    var url: URL { picked ?? standard }

    init(standard: URL? = nil, defaults: UserDefaults = .standard) {
        // In the sandbox this is a link to the user's own folder. Other apps need the real path.
        self.standard = standard ?? FileManager.default.urls(for: .downloadsDirectory, in: .userDomainMask)[0]
            .resolvingSymlinksInPath().appendingPathComponent("ClipboardBridge", isDirectory: true)
        self.defaults = defaults
        refresh()
    }
    /// Checks the picked folder again. Nothing is mounted and no question is shown. Access to a folder that was picked
    /// before is kept until the app quits: a file may still be arriving there or be on the clipboard.
    func refresh() {
        if let picked, Self.usable(picked) { return }
        picked = nil
        guard let bookmark = defaults.data(forKey: Self.bookmarkKey) else { missing = false; return }
        var stale = false
        guard let url = try? URL(resolvingBookmarkData: bookmark, options: [.withSecurityScope, .withoutUI, .withoutMounting], relativeTo: nil, bookmarkDataIsStale: &stale),
              url.startAccessingSecurityScopedResource() else { missing = true; return }
        guard Self.usable(url) else { url.stopAccessingSecurityScopedResource(); missing = true; return }
        picked = url; missing = false
        if stale, let renewed = try? Self.bookmark(url) { defaults.set(renewed, forKey: Self.bookmarkKey) }
    }
    /// False if files cannot be stored there. The previous folder stays in use then.
    func pick(_ url: URL) -> Bool {
        if url.standardizedFileURL.path == standard.standardizedFileURL.path { reset(); return true }
        guard Self.usable(url), let bookmark = try? Self.bookmark(url) else { return false }
        picked = nil
        defaults.set(bookmark, forKey: Self.bookmarkKey)
        refresh()
        return picked != nil
    }
    func reset() { defaults.removeObject(forKey: Self.bookmarkKey); picked = nil; missing = false }
    /// The folder a received file is in. Nil if the user has moved, renamed or deleted it.
    func existing(_ name: String, size: Int) -> URL? {
        guard !name.contains("/") else { return nil }
        let found = (picked.map { [$0, standard] } ?? [standard]).map { $0.appendingPathComponent(name) }
            .filter { FileManager.default.fileExists(atPath: $0.path) }
        // Both folders can hold a file with this name. The size tells them apart, unless the user has edited the file.
        return found.first { (try? FileManager.default.attributesOfItem(atPath: $0.path)[.size] as? Int) == size } ?? found.first
    }
    /// Such as "lala › 다운로드 › ClipboardBridge", the way Finder names the folders.
    var label: String {
        let names = FileManager.default.componentsToDisplay(forPath: url.path) ?? url.pathComponents.filter { $0 != "/" }
        return names.suffix(3).joined(separator: " › ")
    }
    private static func bookmark(_ url: URL) throws -> Data {
        try url.bookmarkData(options: .withSecurityScope, includingResourceValuesForKeys: nil, relativeTo: nil)
    }
    /// A folder in the Trash can still be written, but its files would be lost.
    private static func usable(_ url: URL) -> Bool {
        var folder: ObjCBool = false
        return FileManager.default.fileExists(atPath: url.path, isDirectory: &folder) && folder.boolValue
            && FileManager.default.isWritableFile(atPath: url.path) && !url.pathComponents.contains { $0 == ".Trash" || $0 == ".Trashes" }
    }
}
