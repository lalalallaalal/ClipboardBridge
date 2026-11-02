import XCTest
@testable import ClipboardBridgeProtocol

final class ImageWriteWindowTests: XCTestCase {
    func testCheckpointEverySixteenAndFinalRemainder() {
        var window = ImageWriteWindow()
        var commands = 0, responses = 0
        for index in 0..<37 {
            if window.requiresResponse(type: .imagePart, lastImagePart: index == 36, supported: true) {
                responses += 1; window.responseCompleted()
            } else { commands += 1; window.queuedWithoutResponse() }
            XCTAssertLessThanOrEqual(window.unconfirmed, 15)
        }
        XCTAssertEqual(commands, 34); XCTAssertEqual(responses, 3)
        XCTAssertEqual(window.unconfirmed, 0)
    }
    func testControlsTextAndFinishAlwaysWaitForResponse() {
        var window = ImageWriteWindow()
        window.queuedWithoutResponse()
        for type in [SecureProtocol.PacketType.start, .part, .finish] {
            XCTAssertTrue(window.requiresResponse(type: type, lastImagePart: false, supported: true))
        }
        window.responseCompleted()
        XCTAssertEqual(window.unconfirmed, 0)
        XCTAssertFalse(window.requiresResponse(type: .imagePart, lastImagePart: false, supported: true))
    }
    func testFallbackAndSinglePartNeverStream() {
        let window = ImageWriteWindow()
        XCTAssertTrue(window.requiresResponse(type: .imagePart, lastImagePart: false, supported: false))
        XCTAssertTrue(window.requiresResponse(type: .imagePart, lastImagePart: true, supported: true))
    }
    func testBackpressureDoesNotAdvanceWindowAndStopClearsIt() {
        var window = ImageWriteWindow()
        for _ in 0..<7 { window.queuedWithoutResponse() }
        // Merely checking readiness must not enqueue/advance anything.
        for _ in 0..<100 { XCTAssertFalse(window.requiresResponse(type: .imagePart, lastImagePart: false, supported: true)) }
        XCTAssertEqual(window.unconfirmed, 7)
        window.reset()
        XCTAssertEqual(window.unconfirmed, 0)
    }
}
