import XCTest
@testable import ClipboardBridgeProtocol

final class ReconnectPolicyTests: XCTestCase {
    func testBackoffCapsAndResetsOnlyOnAuthentication() {
        var policy = ReconnectPolicy(); policy.enable(now: 0)
        XCTAssertTrue(policy.isDue(now: 0))
        policy.consumeAttempt()
        for delay in [2.0, 4, 8, 16, 30, 60, 60] {
            policy.failed(now: 100)
            XCTAssertEqual(policy.dueAt, 100 + delay)
            XCTAssertFalse(policy.isDue(now: 99 + delay))
            XCTAssertTrue(policy.isDue(now: 100 + delay))
            policy.consumeAttempt()
        }
        policy.authenticated(); policy.failed(now: 200)
        XCTAssertEqual(policy.dueAt, 202)
    }
    func testSleepSuspendsAndWakeWaitsForRadioSettling() {
        var policy = ReconnectPolicy(); policy.enable(now: 0); policy.suspend()
        policy.failed(now: 10); policy.requestNow(now: 10)
        XCTAssertFalse(policy.isDue(now: 10000))
        policy.wake(now: 10000)
        XCTAssertFalse(policy.isDue(now: 10001))
        XCTAssertTrue(policy.isDue(now: 10002))
        policy.wake(now: 20000) // Duplicate wake must not move the deadline.
        XCTAssertEqual(policy.dueAt, 10002)
    }
    func testExplicitPauseSurvivesSleepAndLaterErrors() {
        var policy = ReconnectPolicy(); policy.enable(now: 0); policy.disable()
        policy.failed(now: 1); policy.suspend(); policy.wake(now: 2)
        XCTAssertNil(policy.dueAt); XCTAssertFalse(policy.isDue(now: 100))
        policy.enable(now: 101); XCTAssertTrue(policy.isDue(now: 101))
    }
    func testRadioBlockWaitsForEventInsteadOfBusyRetry() {
        var policy = ReconnectPolicy(); policy.enable(now: 0); policy.waitForEvent()
        XCTAssertFalse(policy.isDue(now: 1000))
        policy.requestNow(now: 1001)
        XCTAssertTrue(policy.isDue(now: 1001))
    }
    func testPreferredIdentityIsAHintAndOtherCandidatesRemainAvailable() {
        var peers = PeerCandidates()
        let saved = UUID(), other = UUID()
        XCTAssertEqual(peers.choose([(saved, -90), (other, -30)], preferred: saved, now: 0), saved)
        peers.reject(saved, until: 60)
        XCTAssertEqual(peers.choose([(saved, -90), (other, -30)], preferred: saved, now: 1), other)
        XCTAssertEqual(peers.choose([(saved, -90), (other, -30)], preferred: saved, now: 60), saved)
    }
    func testChangedAndroidIdentityCanBeSelectedWithoutNameTrust() {
        var peers = PeerCandidates()
        let old = UUID(), fresh = UUID(), weak = UUID()
        XCTAssertEqual(peers.choose([(fresh, -40), (weak, -90)], preferred: old, now: 0), fresh)
        peers.reject(fresh, until: 60); peers.reject(weak, until: 60)
        XCTAssertNil(peers.choose([(fresh, -40), (weak, -90)], preferred: old, now: 1))
    }
    func testUnknownSignalDoesNotOutrankRealSignalAndCooldownMemoryIsBounded() {
        var peers = PeerCandidates()
        let unknown = UUID(), known = UUID()
        XCTAssertEqual(peers.choose([(unknown, 127), (known, -70)], preferred: nil, now: 0), known)
        for deadline in 1...100 { peers.reject(UUID(), until: Double(deadline)) }
        XCTAssertLessThanOrEqual(peers.cooldownCount, 64)
        _ = peers.choose([], preferred: nil, now: 101)
        XCTAssertEqual(peers.cooldownCount, 0)
    }
}
