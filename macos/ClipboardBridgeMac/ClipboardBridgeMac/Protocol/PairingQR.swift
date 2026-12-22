import Foundation

/// The text inside a pairing QR. It carries the existing 128-bit secret and changes nothing on the wire.
/// Deliberately not a URL: only the scanner inside the Galaxy app may accept a code, never a tapped link.
nonisolated enum PairingQR {
    static let prefix = "CLIPBOARDBRIDGE1:"
    static let lifetime: TimeInterval = 180

    static func payload(for secret: Data) -> String {
        prefix + secret.map { String(format: "%02X", $0) }.joined()
    }
}
