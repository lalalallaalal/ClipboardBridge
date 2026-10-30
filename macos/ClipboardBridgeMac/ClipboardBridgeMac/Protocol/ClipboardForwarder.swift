import Foundation

/// Latest-only, connection-local buffer. It never accesses an OS clipboard.
nonisolated struct ClipboardForwarder {
    enum Observation: Equatable { case text, emptyOrNonText, tooLarge }
    private(set) var changeCount: Int?
    private var pending: String?
    private var changedAt: TimeInterval = 0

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
        pending = text; changedAt = now
        return .text
    }
    mutating func take(now: TimeInterval, canSend: Bool) -> String? {
        guard canSend, now - changedAt >= 0.3 else { return nil }
        defer { pending = nil }
        return pending
    }
}
