/// Limits image-only streaming to 15 commands followed by a response checkpoint.
/// CoreBluetooth buffer availability is checked separately before each command.
nonisolated struct ImageWriteWindow {
    private(set) var unconfirmed = 0
    func requiresResponse(type: SecureProtocol.PacketType, lastImagePart: Bool, supported: Bool) -> Bool {
        !supported || type != .imagePart || lastImagePart || unconfirmed >= 15
    }
    mutating func queuedWithoutResponse() {
        precondition(unconfirmed < 15)
        unconfirmed += 1
    }
    mutating func responseCompleted() { unconfirmed = 0 }
    mutating func reset() { unconfirmed = 0 }
}
