import XCTest
@testable import ClipboardBridgeProtocol

final class DisplayTextTests: XCTestCase {
    func testSizesUseTheUnitPeopleExpect() {
        XCTAssertEqual(sizeText(0), "0바이트")
        XCTAssertEqual(sizeText(1023), "1023바이트")
        XCTAssertEqual(sizeText(1024), "1KB")
        XCTAssertEqual(sizeText(65_536), "64KB")
        XCTAssertEqual(sizeText(1_048_575), "1.0MB")
        XCTAssertEqual(sizeText(1_445_123), "1.4MB")
        XCTAssertEqual(sizeText(8_388_608), "8.0MB")
        XCTAssertEqual(sizeText(1_073_636_966), "1023.9MB")
        XCTAssertEqual(sizeText(1_073_741_823), "1.0GB")
    }
    func testDurationsUseSeconds() {
        XCTAssertEqual(durationText(0), "0.1초 미만")
        XCTAssertEqual(durationText(0.099), "0.1초 미만")
        XCTAssertEqual(durationText(0.1), "0.1초")
        XCTAssertEqual(durationText(3.06), "3.1초")
    }
}
