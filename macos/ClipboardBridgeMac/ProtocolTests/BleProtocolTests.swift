import Foundation
import XCTest
@testable import ClipboardBridgeProtocol

final class BleProtocolTests: XCTestCase {
    private func hex(_ value: String) -> Data {
        Data(value.split(separator: " ").map { UInt8($0, radix: 16)! })
    }
    private func session() -> HelloSession {
        HelloSession(localHello: BleProtocol.macHello, peerHello: BleProtocol.androidHello)
    }
    private func ack(_ id: UInt16 = 1) throws -> BleProtocol.Frame { try .init(kind: .ack, id: id) }
    private func hello(_ id: UInt16 = 1) throws -> BleProtocol.Frame {
        try .init(kind: .hello, id: id, payload: BleProtocol.androidHello)
    }

    func testSharedVectors() throws {
        let vectors: [(BleProtocol.Frame, String)] = [
            (try .init(kind: .hello, id: 1, payload: BleProtocol.macHello),
             "01 01 01 00 0B 00 48 65 6C 6C 6F 20 6D 61 63 4F 53"),
            (try hello(), "01 01 01 00 0D 00 48 65 6C 6C 6F 20 41 6E 64 72 6F 69 64"),
            (try ack(), "01 02 01 00 00 00"), (try ack(0x1234), "01 02 34 12 00 00")
        ]
        for (frame, bytes) in vectors {
            XCTAssertEqual(frame.encode(), hex(bytes))
            XCTAssertEqual(try BleProtocol.decode(hex(bytes)), frame)
            XCTAssertLessThanOrEqual(frame.encode().count, 20)
        }
    }

    func testRejectsMalformedFrames() {
        let inputs = [Data(), Data(repeating: 0, count: 21)] + [
            "01 02 01 00 01 00", "02 02 01 00 00 00", "01 03 01 00 00 00",
            "01 02 00 00 00 00", "01 01 01 00 01 00 FF", "01 02 01 00 01 00 41",
            "01 01 01 00 00 00", "01 02 01 00 00 01"
        ].map(hex)
        for data in inputs { XCTAssertThrowsError(try BleProtocol.decode(data)) }
        XCTAssertThrowsError(try BleProtocol.Frame(kind: .hello, id: 1, payload: "clipboard"))
    }

    func testRejectsWrongPlatform() throws {
        XCTAssertThrowsError(try session().receive(.init(kind: .hello, id: 1, payload: BleProtocol.macHello)))
    }

    func testMatchingACKOnlyAndNoACKLoop() throws {
        let s = session()
        let frame = try s.beginHello()
        XCTAssertEqual(try s.receive(ack(2)), .ignored)
        XCTAssertTrue(s.isWaiting)
        XCTAssertEqual(try s.receive(ack()), .delivered(1))
        XCTAssertFalse(s.isWaiting)
        XCTAssertFalse(s.shouldSend(frame))
        XCTAssertEqual(try s.receive(ack()), .ignored)
    }

    func testEarlyACKBeforeTransportCompletion() throws {
        let s = session()
        let frame = try s.beginHello()
        _ = try s.receive(ack())
        s.transportCompleted(frame, now: 0.1)
        XCTAssertNil(s.poll(now: 10))
    }

    func testOneOutstandingHello() throws {
        let s = session()
        _ = try s.beginHello()
        XCTAssertThrowsError(try s.beginHello())
    }

    func testDeduplicatesAndStillAcknowledges() throws {
        let s = session()
        XCTAssertEqual(try s.receive(hello()), .hello(ack: try ack(), isNew: true))
        XCTAssertEqual(try s.receive(hello()), .hello(ack: try ack(), isNew: false))
    }

    func testRetriesOnceFromTransportCompletionThenFails() throws {
        let s = session()
        let frame = try s.beginHello()
        XCTAssertNil(s.poll(now: 99))
        s.transportCompleted(frame, now: 0.1)
        XCTAssertNil(s.poll(now: 3.099))
        XCTAssertEqual(s.poll(now: 3.1), .retry(frame))
        XCTAssertNil(s.poll(now: 10))
        s.transportCompleted(frame, now: 10)
        XCTAssertEqual(s.poll(now: 13), .failed(1))
        XCTAssertFalse(s.isWaiting)
        XCTAssertEqual(try s.receive(ack()), .ignored)
        XCTAssertEqual(try s.beginHello().id, 2)
    }

    func testACKCancelsQueuedRetry() throws {
        let s = session()
        let frame = try s.beginHello()
        s.transportCompleted(frame, now: 0)
        _ = s.poll(now: 3)
        _ = try s.receive(ack())
        XCTAssertFalse(s.shouldSend(frame))
        XCTAssertTrue(s.shouldSend(try ack()))
    }

    func testFreshConnectionResetsIDsAndDeduplication() throws {
        let old = session()
        _ = try old.beginHello()
        _ = try old.receive(hello())
        let fresh = session()
        XCTAssertEqual(try fresh.beginHello().id, 1)
        XCTAssertEqual(try fresh.receive(hello()), .hello(ack: try ack(), isNew: true))
    }

    func testIDsNeverWrap() throws {
        let s = session()
        for id in 1...65535 {
            XCTAssertEqual(try s.beginHello().id, UInt16(id))
            _ = try s.receive(ack(UInt16(id)))
        }
        XCTAssertThrowsError(try s.beginHello())
    }

    func testSimultaneousBidirectionalExchangeWithLostACK() throws {
        let mac = session()
        let android = HelloSession(localHello: BleProtocol.androidHello, peerHello: BleProtocol.macHello)
        let macFrame = try mac.beginHello()
        let androidFrame = try android.beginHello()
        guard case let .hello(androidACK, true) = try android.receive(BleProtocol.decode(macFrame.encode())),
              case let .hello(macACK, true) = try mac.receive(BleProtocol.decode(androidFrame.encode())) else {
            return XCTFail("Both Hellos must be accepted")
        }
        XCTAssertEqual(try android.receive(BleProtocol.decode(macACK.encode())), .delivered(1))
        mac.transportCompleted(macFrame, now: 0)
        guard case let .retry(retry) = mac.poll(now: 3),
              case let .hello(duplicateACK, false) = try android.receive(BleProtocol.decode(retry.encode())) else {
            return XCTFail("Lost ACK must cause a deduplicated retry")
        }
        XCTAssertEqual(duplicateACK, androidACK)
        XCTAssertEqual(try mac.receive(BleProtocol.decode(duplicateACK.encode())), .delivered(1))
        XCTAssertFalse(mac.isWaiting)
        XCTAssertFalse(android.isWaiting)
    }

    func testStaleTransportCompletionDoesNotArmNextHelloTimeout() throws {
        let s = session()
        let old = try s.beginHello()
        _ = try s.receive(ack())
        let next = try s.beginHello()
        s.transportCompleted(old, now: 0)
        XCTAssertNil(s.poll(now: 3))
        s.transportCompleted(next, now: 5)
        XCTAssertNil(s.poll(now: 7.999))
        XCTAssertEqual(s.poll(now: 8), .retry(next))
    }
}
