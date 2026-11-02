import CoreBluetooth
import XCTest
@testable import ClipboardBridgeProtocol

final class BLEDelegateTests: XCTestCase {
    @MainActor
    func testGATTCallbacksAreExposedToObjectiveCRuntime() {
        let manager = BLECentralManager()
        // CBPeripheralDelegate callbacks are optional ObjC methods: compiling alone
        // does not prove the radio stack can invoke a Swift implementation.
        let callbacks = [
            #selector(CBCentralManagerDelegate.centralManagerDidUpdateState(_:)),
            #selector(CBPeripheralDelegate.peripheral(_:didDiscoverServices:)),
            #selector(CBPeripheralDelegate.peripheral(_:didDiscoverCharacteristicsFor:error:)),
            #selector(CBPeripheralDelegate.peripheral(_:didUpdateNotificationStateFor:error:)),
            NSSelectorFromString("peripheral:didUpdateValueForCharacteristic:error:"),
            NSSelectorFromString("peripheral:didWriteValueForCharacteristic:error:"),
            NSSelectorFromString("peripheralIsReadyToSendWriteWithoutResponse:"),
            #selector(CBPeripheralDelegate.peripheral(_:didModifyServices:))
        ]
        for callback in callbacks {
            XCTAssertTrue(manager.responds(to: callback), "Missing callback: \(callback)")
        }
    }
}
