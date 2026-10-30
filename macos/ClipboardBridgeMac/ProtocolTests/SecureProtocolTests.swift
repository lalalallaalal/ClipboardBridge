import Foundation
import XCTest
import CryptoKit
@testable import ClipboardBridgeProtocol

final class SecureProtocolTests: XCTestCase {
    private let secret = Data(0..<16) // Public test fixture.
    private func hex(_ text: String) -> Data {
        let chars = Array(text)
        return Data(stride(from: 0, to: chars.count, by: 2).map { UInt8(String(chars[$0...($0 + 1)]), radix: 16)! })
    }
    private final class Link {
        let mac: SecureSession
        let android: SecureSession
        let out = [SecureOutbox(), SecureOutbox()]
        var sessions: [SecureSession] { [mac, android] }
        var texts = [[String](), [String]()]
        var delivered = [0, 0]
        var clock: TimeInterval = 0
        var dropAndroidReceipts = false
        init(key: Data, peerKey: Data? = nil, seed: Int = 16) throws {
            mac = try SecureSession(secret: key, role: .mac, challenge: Data((0..<16).map { UInt8(seed + $0) }))
            android = try SecureSession(secret: peerKey ?? key, role: .android, challenge: Data((0..<16).map { UInt8(seed + 16 + $0) }))
        }
        func events(_ side: Int, _ events: [SecureSession.Event]) throws {
            for event in events {
                switch event {
                case let .send(message):
                    if !(side == 1 && dropAndroidReceipts && message.kind == .receipt) { try out[side].add(message, now: clock) }
                case let .text(text): texts[side].append(text)
                case .delivered: delivered[side] += 1
                case .authenticated: break
                }
            }
        }
        @discardableResult func step() throws -> Bool {
            var progressed = false
            for side in 0...1 {
                guard let item = out[side].next(session: sessions[side]) else { continue }
                XCTAssertLessThanOrEqual(item.bytes.count, 20)
                try events(1 - side, sessions[1 - side].receive(SecureProtocol.decode(item.bytes), now: clock))
                if item.final { sessions[side].transportCompleted(id: item.id, now: clock) }
                clock += 0.001; progressed = true
            }
            return progressed
        }
        func drain() throws { var count = 0; while try step() { count += 1; if count > 50000 { XCTFail("Non-terminating protocol"); break } } }
        func connect() throws { try events(0, mac.start()); try events(1, android.start()); try drain() }
    }
    private func connected() throws -> Link {
        let link = try Link(key: secret); try link.connect()
        XCTAssertTrue(link.mac.authenticated && link.android.authenticated)
        return link
    }
    private func message(_ events: [SecureSession.Event]) throws -> SecureProtocol.Outbound {
        guard case let .send(message) = events.first else { throw SecureProtocol.Failure.invalid }; return message
    }
    private func transfer(_ target: SecureSession, _ message: SecureProtocol.Outbound, now: TimeInterval = 0) throws -> [SecureSession.Event] {
        try message.packets().flatMap { try target.receive(SecureProtocol.decode($0.encode()), now: now) }
    }

    func testSharedCryptoAndFrameVectors() throws {
        let key = try SecureProtocol.deriveKey(secret: secret, macChallenge: Data(16..<32), androidChallenge: Data(32..<48))
        XCTAssertEqual(key.withUnsafeBytes { Data($0) }, hex("df3fa177f5dd2a5dcd583ef0095e21c7550b9f1b141c5dd7f6a1551f6ca47035"))
        let aad = SecureProtocol.aad(kind: .auth, role: .mac, id: 2, length: 29)
        XCTAssertEqual(aad, hex("02010102001d000000"))
        let envelope = try SecureProtocol.seal(key: key, aad: aad, plain: Data([1]), nonce: hex("303132333435363738393a3b"))
        XCTAssertEqual(envelope, hex("303132333435363738393a3bafd921a5f2bb0d1c99569138289e6381f8"))
        XCTAssertEqual(try SecureProtocol.open(key: key, aad: aad, envelope: envelope), Data([1]))
        let frames = try SecureProtocol.Outbound(kind: .auth, id: 2, envelope: envelope).packets()
        XCTAssertEqual(frames.first?.encode(), hex("021002000500011d000000"))
        XCTAssertEqual(frames.last?.encode(), hex("021202000000"))
    }
    func testPairingCodeAndBounds() throws {
        XCTAssertEqual(try SecureProtocol.parseSecret("0001-0203 0405-0607-0809-0A0B-0C0D-0E0F"), secret)
        XCTAssertEqual(SecureProtocol.formatSecret(secret), "0001-0203-0405-0607-0809-0A0B-0C0D-0E0F")
        for value in ["", "123456", String(repeating: "g", count: 32), String(repeating: "0", count: 34)] {
            XCTAssertThrowsError(try SecureProtocol.parseSecret(value))
        }
        XCTAssertThrowsError(try SecureProtocol.textBytes(""))
        XCTAssertThrowsError(try SecureProtocol.textBytes(String(repeating: "a", count: 65537)))
        XCTAssertThrowsError(try SecureProtocol.strictText(Data([255])))
    }
    func testMalformedPackets() {
        for value in [Data(), Data(repeating: 0, count: 21)] + [
            "0110010005000010000000", "0210000005000010000000", "02120100010000", "0211010002000000", "021001000000"
        ].map(hex) { XCTAssertThrowsError(try SecureProtocol.decode(value)) }
    }
    func testMutualAuthenticationAndUnicodeText() throws {
        let link = try connected()
        let text = String(repeating: "한글🙂\nclipboard text — ", count: 40)
        try link.events(0, link.mac.sendText(text, now: link.clock)); try link.drain()
        XCTAssertEqual(link.texts[1], [text]); XCTAssertEqual(link.delivered[0], 1)
        XCTAssertFalse(link.mac.waitingForText)
    }
    func testWrongSecretCannotAuthenticate() throws {
        let link = try Link(key: secret, peerKey: Data(repeating: 7, count: 16))
        XCTAssertThrowsError(try link.connect())
        XCTAssertFalse(link.mac.authenticated); XCTAssertFalse(link.android.authenticated)
        XCTAssertTrue(link.texts.allSatisfy(\.isEmpty))
    }
    func testCannotSendBeforeAuthenticationOrWhilePending() throws {
        let session = try SecureSession(secret: secret, role: .mac)
        XCTAssertThrowsError(try session.sendText("test", now: 0))
        let link = try connected()
        try link.events(0, link.mac.sendText("test", now: link.clock))
        XCTAssertThrowsError(try link.mac.sendText("another", now: link.clock))
    }
    func testSimultaneousMaximumTextAndReceiptPriority() throws {
        let link = try connected()
        let large = String(repeating: "가", count: 21845) + "a"
        XCTAssertEqual(try SecureProtocol.textBytes(large).count, 65536)
        try link.events(0, link.mac.sendText(large, now: link.clock))
        try link.events(1, link.android.sendText("short", now: link.clock))
        for _ in 0..<100 where link.delivered[1] == 0 { try link.step() }
        XCTAssertEqual(link.delivered[1], 1)
        XCTAssertTrue(link.mac.waitingForText)
        try link.drain()
        XCTAssertEqual(link.texts[1], [large]); XCTAssertEqual(link.texts[0], ["short"])
        XCTAssertEqual(link.delivered[0], 1)
    }
    func testBothDirectionsMaximumText() throws {
        let link = try connected(); let text = String(repeating: "x", count: 65536)
        try link.events(0, link.mac.sendText(text, now: link.clock)); try link.events(1, link.android.sendText(text, now: link.clock))
        try link.drain()
        XCTAssertEqual(link.delivered, [1, 1]); XCTAssertEqual(link.texts, [[text], [text]])
    }
    func testLostReceiptRetriesIdenticalCiphertextWithoutDuplicateText() throws {
        let link = try connected(); link.dropAndroidReceipts = true
        let original = try message(link.mac.sendText("one delivery", now: link.clock))
        try link.events(0, [.send(original)]); try link.drain()
        XCTAssertTrue(link.mac.waitingForText)
        link.clock += 5
        let retry = try message(link.mac.poll(now: link.clock))
        XCTAssertEqual(original.envelope, retry.envelope)
        link.dropAndroidReceipts = false
        try link.events(0, [.send(retry)]); try link.drain()
        XCTAssertEqual(link.texts[1], ["one delivery"]); XCTAssertEqual(link.delivered[0], 1)
    }
    func testReceiptTimeoutStopsAfterOneRetry() throws {
        let link = try connected(); link.dropAndroidReceipts = true
        try link.events(0, link.mac.sendText("test", now: link.clock)); try link.drain()
        link.clock += 5; try link.events(0, link.mac.poll(now: link.clock)); try link.drain()
        link.clock += 5
        XCTAssertThrowsError(try link.mac.poll(now: link.clock))
    }
    func testCiphertextTamperingAndCrossSessionReplay() throws {
        let old = try connected()
        let item = try message(old.mac.sendText("private test", now: old.clock))
        var bytes = item.envelope; bytes[bytes.count - 1] ^= 1
        XCTAssertThrowsError(try transfer(old.android, .init(kind: item.kind, id: item.id, envelope: bytes), now: old.clock))
        let fresh = try Link(key: secret, seed: 64); try fresh.connect()
        XCTAssertThrowsError(try transfer(fresh.android, item, now: fresh.clock))
        XCTAssertTrue(fresh.texts[1].isEmpty)
    }
    func testMetadataAndRoleAreAuthenticated() throws {
        let key = try SecureProtocol.deriveKey(secret: secret, macChallenge: Data(repeating: 1, count: 16), androidChallenge: Data(repeating: 2, count: 16))
        let envelope = try SecureProtocol.seal(key: key, aad: SecureProtocol.aad(kind: .text, role: .mac, id: 9, length: 29), plain: Data([65]))
        for aad in [SecureProtocol.aad(kind: .auth, role: .mac, id: 9, length: 29),
                    SecureProtocol.aad(kind: .text, role: .android, id: 9, length: 29),
                    SecureProtocol.aad(kind: .text, role: .mac, id: 10, length: 29),
                    SecureProtocol.aad(kind: .text, role: .mac, id: 9, length: 30)] {
            XCTAssertThrowsError(try SecureProtocol.open(key: key, aad: aad, envelope: envelope))
        }
    }
    func testRejectsPartialOutOfOrderOversizeAndParallelText() throws {
        let receiver = try SecureSession(secret: secret, role: .android); _ = try receiver.start()
        XCTAssertThrowsError(try receiver.receive(.init(type: .start, id: 1, payload: Data([0]) + SecureProtocol.u32(Int(Int32.max))), now: 0))
        _ = try receiver.receive(.init(type: .start, id: 1, payload: Data([0]) + SecureProtocol.u32(16)), now: 0)
        XCTAssertThrowsError(try receiver.receive(.init(type: .part, id: 1, payload: SecureProtocol.u16(1) + Data([1])), now: 0))
        XCTAssertThrowsError(try receiver.poll(now: 10))
        let other = try SecureSession(secret: secret, role: .android); _ = try other.start()
        _ = try other.receive(.init(type: .start, id: 1, payload: Data([0]) + SecureProtocol.u32(16)), now: 0)
        XCTAssertThrowsError(try other.receive(.init(type: .finish, id: 1), now: 0))
        let link = try connected()
        _ = try link.android.receive(.init(type: .start, id: 100, payload: Data([2]) + SecureProtocol.u32(28)), now: link.clock)
        XCTAssertThrowsError(try link.android.receive(.init(type: .start, id: 101, payload: Data([2]) + SecureProtocol.u32(28)), now: link.clock))
    }
    func testOldProtocolRejectedExplicitly() throws {
        XCTAssertThrowsError(try SecureProtocol.decode(BleProtocol.Frame(kind: .hello, id: 1, payload: BleProtocol.macHello).encode()))
    }

    func testRejectsAuthenticatedReceiptForWrongEnvelope() throws {
        let link = try connected()
        let sent = try message(link.mac.sendText("test", now: link.clock))
        let key = try SecureProtocol.deriveKey(secret: secret, macChallenge: link.mac.challenge, androidChallenge: link.android.challenge)
        let plain = SecureProtocol.u16(sent.id) + Data(repeating: 0, count: 32)
        let encrypted = try SecureProtocol.seal(key: key, aad: SecureProtocol.aad(kind: .receipt, role: .android, id: 99, length: 62), plain: plain)
        XCTAssertThrowsError(try transfer(link.mac, .init(kind: .receipt, id: 99, envelope: encrypted), now: link.clock))
        XCTAssertTrue(link.mac.waitingForText)
    }
    func testBoundsQueuesAssembliesAndRejectsEvictedReplays() throws {
        let link = try connected()
        let old = try message(link.mac.sendText("first", now: link.clock))
        try link.events(0, [.send(old)]); try link.drain()
        for _ in 0..<65 { try link.events(0, link.mac.sendText("later", now: link.clock)); try link.drain() }
        XCTAssertThrowsError(try transfer(link.android, old, now: link.clock))
        let outbox = SecureOutbox()
        for id in 1...32 { try outbox.add(.init(kind: .receipt, id: id, envelope: Data(repeating: 0, count: 62)), now: 0) }
        XCTAssertThrowsError(try outbox.add(old, now: 0))
        for id in 1000..<1005 {
            _ = try link.android.receive(.init(type: .start, id: id, payload: Data([3]) + SecureProtocol.u32(62)), now: link.clock)
        }
        XCTAssertThrowsError(try link.android.receive(.init(type: .start, id: 1005, payload: Data([3]) + SecureProtocol.u32(62)), now: link.clock))
    }
    func testChallengeRetriesAndTotalTransferTimeout() throws {
        let session = try SecureSession(secret: secret, role: .mac)
        let first = try message(session.start())
        session.transportCompleted(id: first.id, now: 0)
        let retry = try message(session.poll(now: 5))
        XCTAssertEqual(first.envelope, retry.envelope)
        session.transportCompleted(id: first.id, now: 5.25)
        XCTAssertThrowsError(try session.poll(now: 10.25))
        let link = try connected()
        _ = try link.mac.sendText("test", now: 0)
        XCTAssertThrowsError(try link.mac.poll(now: 600))
    }
    func testIdentifiersNeverWrapDuringLongSession() throws {
        let link = try connected()
        for _ in 0..<65532 { try link.events(0, link.mac.sendText("x", now: link.clock)); try link.drain() }
        XCTAssertEqual(link.delivered[0], 65532)
        XCTAssertThrowsError(try link.mac.sendText("no wrap", now: link.clock))
    }

    func testEarlyAndDuplicateReceiptsDoNotDeliverTwice() throws {
        let link = try connected()
        let sent = try message(link.mac.sendText("test", now: link.clock))
        let accepted = try transfer(link.android, sent, now: link.clock)
        let receipt = try message(accepted.filter { if case .send = $0 { return true }; return false })
        let result = try transfer(link.mac, receipt, now: link.clock)
        XCTAssertEqual(result.filter { if case .delivered = $0 { return true }; return false }.count, 1)
        XCTAssertTrue(try transfer(link.mac, receipt, now: link.clock).isEmpty)
        link.mac.transportCompleted(id: sent.id, now: link.clock)
        XCTAssertTrue(try link.mac.poll(now: link.clock + 10).isEmpty)
        XCTAssertFalse(link.mac.waitingForText)
    }
}
