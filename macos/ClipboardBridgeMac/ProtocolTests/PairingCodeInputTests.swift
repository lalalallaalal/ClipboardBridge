import XCTest
@testable import ClipboardBridgeProtocol

final class PairingCodeInputTests: XCTestCase {
    private let fixture = "0123456789abcdef0123456789ABCDEF"
    func testAcceptedFormattingMatchesWireParser() throws {
        for value in [fixture, "0123-4567-89ab-cdef-0123-4567-89AB-CDEF", " 0123456789abcdef\n0123456789ABCDEF\t"] {
            let result = PairingCodeInput(value)
            XCTAssertTrue(result.isValid); XCTAssertEqual(result.count, 32)
            XCTAssertEqual(try SecureProtocol.parseSecret(value), try SecureProtocol.parseSecret(fixture))
        }
    }
    func testLengthBoundariesNeverEnableSave() {
        for length in [0, 1, 31, 33, 64] {
            let value = String(repeating: "A", count: length)
            XCTAssertFalse(PairingCodeInput(value).isValid)
            XCTAssertThrowsError(try SecureProtocol.parseSecret(value))
        }
    }
    func testErrorPositionExcludesOnlyAllowedSeparatorsAndDoesNotEchoInput() {
        let result = PairingCodeInput("01-23 Z56789abcdef0123456789ABCDEF")
        XCTAssertEqual(result.invalidPosition, 5)
        XCTAssertFalse(result.isValid)
        XCTAssertFalse(result.message.contains("Z56789"))
    }
    func testUnicodeAndConfusablesAreRejectedLikeProtocol() {
        for char in ["Ｏ", "０", "🙂", "\u{200B}", "G"] {
            let value = String(fixture.prefix(10)) + char + String(fixture.dropFirst(11))
            XCTAssertEqual(PairingCodeInput(value).invalidPosition, 11)
            XCTAssertFalse(PairingCodeInput(value).isValid)
            XCTAssertThrowsError(try SecureProtocol.parseSecret(value))
        }
    }
}
