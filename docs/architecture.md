# ClipboardBridge BLE architecture — milestone 1

## Scope

macOS and Galaxy S23 exchange only the constants `Hello macOS` and `Hello Android`.
Neither app reads, writes, persists, or logs clipboard contents. This milestone is
foreground-only, single-peer, and requires no prior system pairing. The service
UUID identifies the protocol, not a trusted device. Authentication/encryption and
background clipboard synchronization require a separate design before real data.

## Roles and ownership

| Platform | BLE / GATT role | Responsibility |
| --- | --- | --- |
| macOS / CoreBluetooth | Central / Client | Filtered scan, user-selected connection, service discovery, TX subscription, RX writes with response |
| Android / platform BLE | Peripheral / Server | Connectable advertising, service/CCCD hosting, RX validation, TX notifications |

The UI owns a long-lived BLE manager. BLE state and queues are serialized on the
main thread on both platforms. Pure protocol/session code is independent of BLE
and UI, and is unit tested on each platform. Every asynchronous Android callback
is checked against the server generation; macOS callbacks are checked against the
current peripheral/session. Stopping cancels timers and clears pending work.

## Connection sequence

1. User starts Android while the Activity is visible. Check permissions, adapter,
   BLE advertising support; open GATT server and add the service.
2. Wait for successful `onServiceAdded`, then start connectable legacy advertising
   containing only the 128-bit service UUID (no local name).
3. User starts a filtered Mac scan and selects the discovered phone. Stop scanning,
   connect, discover the service and required characteristic properties.
4. Subscribe using `setNotifyValue`; Android validates and stores per-peer CCCD.
5. Android claims its application peer only when a valid enable-CCCD request for
   this service's TX arrives. Raw server connection callbacks can include existing
   links from other GATT users and must not select a peer or disconnect a device.
   Mac waits for successful notification subscription before sending its Hello.
6. Android acknowledges that Hello and sends its own initial Hello once. Mac
   acknowledges it. Both UIs then allow independent fixed Hello transmissions.

Connection/subscription is not application delivery: only a matching protocol ACK
marks an outgoing Hello delivered. ACKs never receive ACKs. See [protocol](ble-protocol.md).

## Queues and failure handling

Only one user Hello can await ACK per direction. Both directions can be active
simultaneously. Mac writes are serialized through `didWriteValueFor`; Android
notifications through `onNotificationSent`. Transport operations have a bounded
timeout; scan/connect/discovery also time out. Protocol ACK timeout is three
seconds after successful transport completion, with one same-ID retry. An early
ACK received before transport completion is accepted. ACK timeout reports failure
without treating an unacknowledged send as delivered.

Incoming Hellos are deduplicated per connection. Disconnect/stop clears IDs,
subscriptions, queues, pending ACKs and initial-Hello state. IDs never wrap in an
active session. Scan/reconnect is user initiated. On service invalidation or BLE
errors the UI reports the failure and lets the user restart. Android rejects
additional application subscribers and stops advertising after the first valid
TX subscription. Unrelated BLE links are ignored and left connected; after the
selected application peer disconnects the foreground user can start a new session.

Android stops and closes the server when the Activity goes to the background;
configuration changes may also require restarting. macOS stops on application
deactivation or window close. This intentionally makes screen-lock/background
behavior explicit and avoids implying persistent background operation.

## Permissions

- macOS: generated Info.plist includes `NSBluetoothAlwaysUsageDescription`;
  App Sandbox includes `com.apple.security.device.bluetooth`. Start BLE on user
  action; distinguish powered off, unauthorized, unsupported and ready states.
- Android API 31+: runtime `BLUETOOTH_ADVERTISE` and `BLUETOOTH_CONNECT`.
  No Android scanning or location use. API 29–30: legacy `BLUETOOTH` and
  `BLUETOOTH_ADMIN` declarations limited to maxSdkVersion 30.
- Android declares `android.hardware.bluetooth_le`; also validate advertising
  availability at runtime. Bluetooth enablement uses the system request UI.
- Permission refusal, revocation and Bluetooth-off states must remain recoverable.

## Source layout

- `android/app/src/main/java/com/lala/clipboardbridge/protocol/`: codec/session.
- `android/app/src/main/java/com/lala/clipboardbridge/ble/`: Android GATT manager.
- `macos/ClipboardBridgeMac/ClipboardBridgeMac/Protocol/`: Swift codec/session.
- `macos/ClipboardBridgeMac/ClipboardBridgeMac/BLE/`: CoreBluetooth manager.
- Swift Package tests live outside the Xcode app source group and exercise the
  same protocol sources compiled into the app.

## Platform references

- [Android Bluetooth permissions](https://developer.android.com/develop/connectivity/bluetooth/bt-permissions)
- [Android GATT server](https://developer.android.com/reference/android/bluetooth/BluetoothGattServer)
- [Android server callbacks](https://developer.android.com/reference/android/bluetooth/BluetoothGattServerCallback)
- [Apple subscription API](https://developer.apple.com/documentation/corebluetooth/cbperipheral/setnotifyvalue(_:for:))
- [Apple Bluetooth sandbox entitlement](https://developer.apple.com/documentation/bundleresources/entitlements/com.apple.security.device.bluetooth)
