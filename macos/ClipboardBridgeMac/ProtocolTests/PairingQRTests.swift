import XCTest
@testable import ClipboardBridgeProtocol

final class PairingQRTests: XCTestCase {
    private let secret = Data((0..<15).map { UInt8($0) } + [0xFF])

    func testPayloadMatchesTheVectorDecodedByTheGalaxyApp() {
        XCTAssertEqual(PairingQR.payload(for: secret), "CLIPBOARDBRIDGE1:000102030405060708090A0B0C0D0EFF")
    }
    func testPayloadCarriesTheSameSecretAsATypedCode() throws {
        let code = String(PairingQR.payload(for: secret).dropFirst(PairingQR.prefix.count))
        XCTAssertEqual(try SecureProtocol.parseSecret(code), secret)
        XCTAssertTrue(PairingCodeInput(code).isValid)
    }
    func testEveryNearbyPhoneGetsATurnWhileTheQRIsShown() {
        let phones = [UUID(), UUID(), UUID()]
        for visible in 1...3 {
            var candidates = PeerCandidates(), tried: Set<UUID> = []
            let nearby = phones.prefix(visible).enumerated().map { (id: $1, rssi: -40 - $0) }
            // Attempts start about five seconds apart: two to reconnect, two to look around, one to fail.
            for attempt in 0..<(visible * 2) {
                let now = Double(attempt) * 5
                guard let id = candidates.choose(nearby, preferred: nil, now: now) else { continue }
                tried.insert(id)
                candidates.reject(id, until: now + PeerCandidates.pairingCooldown(visible: visible))
            }
            XCTAssertEqual(tried.count, visible)
        }
    }
}
