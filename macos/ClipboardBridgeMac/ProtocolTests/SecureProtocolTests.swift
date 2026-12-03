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
        var images = [[ClipboardImage](), [ClipboardImage]()]
        var frameLimit = 20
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
                    if !(side == 1 && dropAndroidReceipts && message.kind == .receipt) { try out[side].add(message, now: clock, imageFrameLimit: frameLimit) }
                case let .text(text): texts[side].append(text)
                case let .image(image): images[side].append(image)
                case .delivered: delivered[side] += 1
                case .authenticated, .lanOffer: break
                }
            }
        }
        @discardableResult func step() throws -> Bool {
            var progressed = false
            for side in 0...1 {
                guard let item = out[side].next(session: sessions[side]) else { continue }
                XCTAssertLessThanOrEqual(item.bytes.count, item.kind == .image ? frameLimit : 20)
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

    private func image() throws -> ClipboardImage {
        try ClipboardImage(png: Data(base64Encoded: "iVBORw0KGgoAAAANSUhEUgAAAAIAAAACCAYAAABytg0kAAAAFElEQVR4nGP4z8DwHwgbGMA0EAAAP9cIeY8TiooAAAAASUVORK5CYII=")!)
    }
    func testSharedImageBodyAndAuthenticatedDelivery() throws {
        let image = try image()
        XCTAssertEqual(SecureProtocol.hash(image.body), hex("c23bdf14c04cf15cb20f371c858d1128503f39e73870ef8ae04476d31061842b"))
        XCTAssertEqual(SecureProtocol.aad(kind: .image, role: .mac, id: 7, length: image.body.count + 28), hex("02040107006f000000"))
        let link = try connected(); link.frameLimit = 244
        try link.events(0, link.mac.sendImage(image, now: 0)); try link.drain()
        XCTAssertEqual(link.images[1], [image]); XCTAssertEqual(link.delivered[0], 1)
        XCTAssertFalse(link.mac.waitingForContent)
    }
    func testMaximumImageAllowsOppositeTextAndPrioritizesItsReceipt() throws {
        let link = try connected(); link.frameLimit = 244
        var png = try image().data; png.append(Data(repeating: 0, count: ClipboardImage.maxBytes - png.count))
        let maximum = try ClipboardImage(png: png)
        try link.events(0, link.mac.sendImage(maximum, now: link.clock))
        try link.events(1, link.android.sendText("opposite text", now: link.clock))
        for _ in 0..<100 where link.delivered[1] == 0 { try link.step() }
        XCTAssertEqual(link.delivered[1], 1); XCTAssertTrue(link.mac.waitingForContent)
        try link.drain()
        XCTAssertEqual(link.images[1], [maximum]); XCTAssertEqual(link.delivered[0], 1)
    }
    func testImagePacketSizesAndMaximumIndexAtSmallMTU() throws {
        let message = SecureProtocol.Outbound(kind: .image, id: 7, envelope: Data(repeating: 7, count: SecureProtocol.maxEnvelope))
        let small = try message.packets(imageFrameLimit: 20), large = try message.packets(imageFrameLimit: 244)
        XCTAssertTrue(small.allSatisfy { $0.encode().count <= 20 })
        XCTAssertEqual(large[1].encode().count, 244)
        XCTAssertLessThan(large.count * 15, small.count)
        XCTAssertLessThan(SecureProtocol.read16(small[small.count - 2].payload), 65536)
        XCTAssertEqual(try SecureProtocol.decode(large[1].encode()).type, .imagePart)
        XCTAssertThrowsError(try SecureProtocol.Packet(type: .part, id: 7, payload: Data(repeating: 0, count: 15)))
    }
    func testImageCannotSendUnauthenticatedOrInWrongDirectionAndSharesTextSlot() throws {
        let image = try image(), link = try connected()
        XCTAssertThrowsError(try SecureSession(secret: secret, role: .mac).sendImage(image, now: 0))
        XCTAssertThrowsError(try link.android.sendImage(image, now: 0))
        try link.events(0, link.mac.sendImage(image, now: 0))
        XCTAssertThrowsError(try link.mac.sendText("busy", now: 0))
        XCTAssertThrowsError(try link.mac.sendImage(image, now: 0))
        try link.drain()
        try link.events(0, link.mac.sendText("after image", now: link.clock)); try link.drain()
        XCTAssertEqual(link.texts[1], ["after image"])
    }
    func testImageDuplicateRetriesDoNotCopyTwice() throws {
        let link = try connected(); link.frameLimit = 244; link.dropAndroidReceipts = true
        try link.events(0, link.mac.sendImage(image(), now: link.clock)); try link.drain()
        link.clock += 5
        link.dropAndroidReceipts = false
        try link.events(0, link.mac.poll(now: link.clock)); try link.drain()
        XCTAssertEqual(link.images[1].count, 1); XCTAssertEqual(link.delivered[0], 1)
    }
    func testImageRejectsReorderedWrongKindAndTamperedChunks() throws {
        let link = try connected(), message = try message(link.mac.sendImage(image(), now: 0))
        let frames = try message.packets(imageFrameLimit: 244)
        _ = try link.android.receive(frames[0], now: 0)
        XCTAssertThrowsError(try link.android.receive(SecureProtocol.Packet(type: .part, id: message.id, payload: Data([0, 0, 1])), now: 0))
        XCTAssertThrowsError(try link.android.receive(SecureProtocol.Packet(type: .imagePart, id: message.id, payload: Data([1, 0, 1])), now: 0))
        var envelope = message.envelope; envelope[20] ^= 1
        let fresh = try connected()
        XCTAssertThrowsError(try transfer(fresh.android, SecureProtocol.Outbound(kind: .image, id: message.id + 1, envelope: envelope)))
        XCTAssertThrowsError(try transfer(link.mac, SecureProtocol.Outbound(kind: .image, id: 70, envelope: message.envelope)))
    }

    func testAuthenticatedLANOfferUsesControlReceiptWithoutClipboardDelivery() throws {
        let link = try connected()
        let bytes = Data([1,192,168,1,12]) + SecureProtocol.u16(4242) + Data(0..<32) + Data(32..<64)
        let offer = try LanOffer(body: bytes)
        XCTAssertThrowsError(try link.mac.sendLanOffer(offer, now: 0))
        XCTAssertThrowsError(try SecureSession(secret: secret, role: .android).sendLanOffer(offer, now: 0))
        let message = try message(link.android.sendLanOffer(offer, now: link.clock))
        XCTAssertTrue(link.android.waitingForOffer)
        let events = try transfer(link.mac, message)
        XCTAssertTrue(events.contains { if case let .lanOffer(received) = $0 { return received == offer }; return false })
        for event in events { if case let .send(receipt) = event {
            let result = try transfer(link.android, receipt)
            XCTAssertFalse(result.contains { if case .delivered = $0 { return true }; return false })
        } }
        XCTAssertFalse(link.android.waitingForOffer)
        XCTAssertThrowsError(try transfer(link.android, message))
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
        XCTAssertFalse(link.mac.waitingForContent)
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
        XCTAssertTrue(link.mac.waitingForContent)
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
        XCTAssertTrue(link.mac.waitingForContent)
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
        XCTAssertTrue(link.mac.waitingForContent)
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
        XCTAssertFalse(link.mac.waitingForContent)
    }
}
