import XCTest
@testable import ClipboardBridgeProtocol

final class ClipboardForwarderTests: XCTestCase {
    func testArmingNeverSendsExistingClipboard() {
        var buffer = ClipboardForwarder()
        buffer.arm(changeCount: 12)
        XCTAssertEqual(buffer.changeCount, 12)
        XCTAssertNil(buffer.take(now: 100, canSend: true))
    }
    func testDebouncesAndSendsOnlyLatestChangeOnce() {
        var buffer = ClipboardForwarder(); buffer.arm(changeCount: 1)
        _ = buffer.observe(changeCount: 2, text: "first", now: 0)
        XCTAssertNil(buffer.take(now: 0.25, canSend: true))
        _ = buffer.observe(changeCount: 3, text: "한글🙂", now: 0.25)
        XCTAssertNil(buffer.take(now: 0.5, canSend: true))
        XCTAssertEqual(buffer.take(now: 0.75, canSend: true), "한글🙂")
        XCTAssertNil(buffer.take(now: 1, canSend: true))
    }
    func testBusyTransferRetainsOnlyNewestText() {
        var buffer = ClipboardForwarder(); buffer.arm(changeCount: 0)
        _ = buffer.observe(changeCount: 1, text: "old", now: 0)
        XCTAssertNil(buffer.take(now: 1, canSend: false))
        _ = buffer.observe(changeCount: 2, text: "new", now: 1)
        XCTAssertNil(buffer.take(now: 2, canSend: false))
        XCTAssertEqual(buffer.take(now: 3, canSend: true), "new")
    }
    func testNonTextAndOversizeChangesDiscardOlderPendingText() {
        var buffer = ClipboardForwarder(); buffer.arm(changeCount: 0)
        _ = buffer.observe(changeCount: 1, text: "old", now: 0)
        XCTAssertEqual(buffer.observe(changeCount: 2, text: nil, now: 1), .emptyOrNonText)
        XCTAssertNil(buffer.take(now: 2, canSend: true))
        XCTAssertEqual(buffer.observe(changeCount: 3, text: String(repeating: "x", count: 65537), now: 3), .tooLarge)
        XCTAssertNil(buffer.take(now: 4, canSend: true))
        _ = buffer.observe(changeCount: 4, text: String(repeating: "x", count: 65536), now: 5)
        XCTAssertEqual(buffer.take(now: 6, canSend: true)?.utf8.count, 65536)
    }
    func testDisconnectAndDisableClearPendingTextBeforeRearming() {
        var buffer = ClipboardForwarder(); buffer.arm(changeCount: 0)
        _ = buffer.observe(changeCount: 1, text: "not offline history", now: 0)
        buffer.reset()
        XCTAssertNil(buffer.changeCount)
        buffer.arm(changeCount: 20)
        XCTAssertNil(buffer.take(now: 30, canSend: true))
    }
    func testExplicitSendOrRemoteCopySuppressesEchoAndHandlesCounterWrap() {
        var buffer = ClipboardForwarder(); buffer.arm(changeCount: Int.max)
        _ = buffer.observe(changeCount: Int.min, text: "pending", now: 0)
        buffer.arm(changeCount: Int.min + 1) // Own clipboard write/manual send.
        XCTAssertNil(buffer.take(now: 1, canSend: true))
        _ = buffer.observe(changeCount: Int.min + 2, text: "new local copy", now: 1)
        XCTAssertEqual(buffer.take(now: 2, canSend: true), "new local copy")
    }

    func testSecretsMarkedByPasswordManagersAreRecognised() {
        XCTAssertTrue(ClipboardForwarder.isPrivate(types: ["public.utf8-plain-text", "org.nspasteboard.ConcealedType"]))
        XCTAssertTrue(ClipboardForwarder.isPrivate(types: ["org.nspasteboard.TransientType", "public.utf8-plain-text"]))
        XCTAssertFalse(ClipboardForwarder.isPrivate(types: ["public.utf8-plain-text", "public.html"]))
        XCTAssertFalse(ClipboardForwarder.isPrivate(types: []))
    }
}
