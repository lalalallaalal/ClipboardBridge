import Foundation

/// Latest-only, connection-local buffer. It never accesses an OS clipboard.
nonisolated struct ClipboardForwarder {
    enum Item: Equatable { case text(String), image(ClipboardImage) }
    enum Observation: Equatable { case text, image, emptyOrNonText, tooLarge }
    private(set) var changeCount: Int?
    private var pending: Item?
    private var changedAt: TimeInterval = 0

    /// Password managers mark secrets and one-time values with these types (nspasteboard.org). Never forwarded automatically.
    static func isPrivate(types: [String]) -> Bool {
        types.contains("org.nspasteboard.ConcealedType") || types.contains("org.nspasteboard.TransientType")
    }

    mutating func arm(changeCount: Int) {
        self.changeCount = changeCount
        pending = nil
    }
    mutating func reset() { changeCount = nil; pending = nil }
    mutating func observe(changeCount: Int, text: String?, now: TimeInterval) -> Observation {
        self.changeCount = changeCount
        pending = nil
        guard let text, !text.isEmpty else { return .emptyOrNonText }
        guard text.utf8.count <= SecureProtocol.maxText else { return .tooLarge }
        pending = .text(text); changedAt = now
        return .text
    }
    mutating func observe(changeCount: Int, image: ClipboardImage, now: TimeInterval) {
        self.changeCount = changeCount; pending = .image(image); changedAt = now
    }
    mutating func take(now: TimeInterval, canSend: Bool) -> String? {
        guard case let .text(text) = takeItem(now: now, canSend: canSend) else { return nil }
        return text
    }
    mutating func takeItem(now: TimeInterval, canSend: Bool, imagesAllowed: Bool = true, debounce: TimeInterval = 0.3) -> Item? {
        guard canSend, now - changedAt >= debounce else { return nil }
        if case .image = pending, !imagesAllowed { return nil }
        defer { pending = nil }
        return pending
    }
}
