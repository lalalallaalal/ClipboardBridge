import Foundation

/// Monotonic, deterministic recovery scheduling; no radio or OS settings access.
nonisolated struct ReconnectPolicy {
    private(set) var enabled = false
    private(set) var sleeping = false
    private(set) var failures = 0
    private(set) var dueAt: TimeInterval?

    mutating func enable(now: TimeInterval) { enabled = true; failures = 0; requestNow(now: now) }
    mutating func disable() { enabled = false; failures = 0; dueAt = nil }
    mutating func requestNow(now: TimeInterval) { if enabled && !sleeping { dueAt = now } }
    mutating func waitForEvent() { dueAt = nil }
    mutating func consumeAttempt() { dueAt = nil }
    mutating func authenticated() { failures = 0; dueAt = nil }
    mutating func failed(now: TimeInterval) {
        guard enabled, !sleeping else { return }
        let delays: [TimeInterval] = [2, 4, 8, 16, 30, 60]
        dueAt = now + delays[min(failures, delays.count - 1)]
        failures = min(failures + 1, delays.count)
    }
    mutating func suspend() { sleeping = true; dueAt = nil }
    mutating func wake(now: TimeInterval) {
        guard sleeping else { return }
        sleeping = false
        if enabled { dueAt = now + 2 }
    }
    func isDue(now: TimeInterval) -> Bool { enabled && !sleeping && dueAt.map { now >= $0 } == true }
}

/// Selection is never proof of trust; only the encrypted handshake authenticates.
nonisolated struct PeerCandidates {
    private var rejectedUntil: [UUID: TimeInterval] = [:]
    var cooldownCount: Int { rejectedUntil.count }
    mutating func reject(_ id: UUID, until: TimeInterval) {
        rejectedUntil[id] = until
        if rejectedUntil.count > 64, let oldest = rejectedUntil.min(by: { $0.value < $1.value })?.key {
            rejectedUntil.removeValue(forKey: oldest)
        }
    }
    /// While a QR is shown, phones that have not scanned it keep failing. Rest them longer when several are nearby,
    /// so every phone gets a turn; a single phone is retried right away because it may have scanned by now.
    static func pairingCooldown(visible: Int) -> TimeInterval { 5 * TimeInterval(min(max(visible, 1), 3)) }
    mutating func choose(_ candidates: [(id: UUID, rssi: Int)], preferred: UUID?, now: TimeInterval) -> UUID? {
        rejectedUntil = rejectedUntil.filter { $0.value > now }
        let eligible = candidates.filter { rejectedUntil[$0.id] == nil }
        if let preferred, eligible.contains(where: { $0.id == preferred }) { return preferred }
        return eligible.sorted {
            let left = $0.rssi == 127 ? Int.min : $0.rssi
            let right = $1.rssi == 127 ? Int.min : $1.rssi
            return left == right ? $0.id.uuidString < $1.id.uuidString : left > right
        }.first?.id
    }
}
