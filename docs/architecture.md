# ClipboardBridge architecture — encrypted clipboard sharing

## Scope and roles

The current milestone supports manual sharing in both directions and opt-in
automatic Mac → Android text sharing, with application pairing and authenticated
encryption. Android reception continues in a user-started foreground service.
The committed fixed-Hello baseline is
`408d4a4`; its v1 codecs/tests remain as regression coverage. Both installed apps
must be updated to v2 together. The app keeps no clipboard history and supports
one trusted peer. Android → Mac
retains an explicit send action. Mac supports login launch, a menu-bar lifetime
and opt-in automatic peer selection/reconnection. See
[connection recovery](reliable-background-connection.md). See [automatic sharing design](automatic-mac-to-android.md).

| Platform | Role | Ownership |
| --- | --- | --- |
| macOS / SwiftUI / CoreBluetooth | Central / GATT client | Filtered scan, user-selected phone, discovery, TX subscription, serialized RX writes with response |
| Android / Compose / platform BLE | Peripheral / GATT server | Connectable advertising, service/CCCD, validated RX writes, serialized TX notifications |

BLE state, callbacks and queues run on the main thread. Android callbacks carry a
server generation; Mac callbacks check the current central/peripheral and service
UUIDs. Stopping invalidates pending callbacks, timers, queues and reassemblies.
Pure Swift/Kotlin protocol state machines are independent of the radio and UI.

## Pairing and connection

1. S23 explicitly generates a random 128-bit app-pairing secret. It is hidden by
   default; **코드 보기** reveals eight groups of four hexadecimal characters while
   disconnected. Android protects that screen with FLAG_SECURE and hides it on
   backgrounding. No code is copied to the OS clipboard automatically.
2. The user enters the code once in Mac's SecureField. Only one trusted secret is
   supported. The editable device alias is a local label, not proof of identity.
3. Mac stores the secret as a generic password in Keychain, device-only after
   first unlock. Android stores an AES-GCM-wrapped 16-byte secret in an AtomicFile
   under noBackupFilesDir; the AES-256 wrapping key stays in Android Keystore.
   Credentials are loaded on app UI/start actions, not by a protocol unit test.
4. From the visible S23 Activity, start the connectedDevice foreground receiver:
   check Nearby devices permissions, Bluetooth and advertising support; open server, await service registration, then advertise
   the service UUID without a device name. Mac scans on user action and connects
   to the chosen candidate, discovers RX/TX and subscribes to TX.
5. Android claims the app peer only on a valid TX enable-CCCD write. Android raw
   connection callbacks can refer to unrelated system BLE users; never claim or
   disconnect those links. Reject a second subscriber and stop advertising after
   claiming the selected peer.
6. Both apps exchange fresh public challenges, derive a session key with HKDF,
   and exchange encrypted AUTH messages and matching encrypted receipts. Enable
   clipboard buttons only after mutual authentication. Do not silently downgrade
   to v1 or plaintext. See [wire protocol](ble-protocol.md).

System Bluetooth pairing is separate and is not required by this app. BLE UUIDs,
advertised names and link connection success do not establish trust. Possession
of the manually registered high-entropy secret does. A wrong code, modified
ciphertext or replay from a previous connection fails closed. This PSK design
does not provide forward secrecy if the pairing secret is later compromised;
rotate the code on both apps if it is disclosed. Secret rotation/deletion requires
explicit UI action and clears session data. Code storage errors are recoverable
through re-registration; neither plaintext preferences nor payload logging is used.

## Clipboard actions and memory

**클립보드 보내기** reads only the current plain text, validates a nonempty strict
UTF-8 encoding up to 65,536 bytes, encrypts, chunks and sends it. Reject oversize,
non-text or malformed input without truncation. Never resolve clipboard URIs,
images or files. Optional **Mac 자동 보내기** polls only the change counter
about four times per second while authenticated. It reads text only on a new
change, debounces briefly and queues at most the latest pending copy. Enabling,
connecting and reconnecting arm a counter baseline without reading/sending an
existing clipboard. Disable/disconnect clears pending automatic text. Explicit
manual sends and copies of received Android text suppress an automatic echo.

The receiving app holds only the latest fully authenticated text in RAM and shows
its byte count, not its contents. **받은 내용 복사** explicitly writes it to the OS
clipboard. Android marks copied text sensitive to suppress the system preview.
Optional **받은 텍스트 자동 복사** applies only future Android receipts to its
clipboard, including while another app has focus. While device-locked it keeps
only the latest received text in RAM and applies on unlock if the session remains
authenticated and the setting remains on. A stop clears this deferred copy. The
Android service never reads the clipboard; manual phone sending requires the
focused Activity. The user can then paste. Delivery confirmation means the peer
app received the message; it does not guarantee the OS clipboard write or a paste.

A stop, disconnect, failure or new pairing clears received text, partial transfers,
queues and session keys from application references. Runtime memory zeroization
is not guaranteed by Swift/Kotlin. Manually or automatically copied OS clipboard
text remains
available for pasting and is managed by the OS/user. No clipboard history is saved.
Logs contain only operation IDs, lengths/statuses and counters; never text, pairing
codes, keys or ciphertext. Diagnostics must use harmless user-copied fixtures.

## Queues, limits and lifecycle

One outgoing TEXT may await its receipt per direction. RX writes and TX
notifications each have one transport operation in flight. Small control messages
have priority and may interleave between TEXT frames; one inbound text plus small
control assemblies fit within a five-assembly bound. The pending logical queue
is capped at 32 messages. Same-ID retries reuse ciphertext; duplicate texts do
not increment the receive count. Connection-local IDs never wrap. Detailed bounds
and timeout behavior are in the protocol reference.

- Mac keeps the connection on focus loss and minimization, allowing copy/paste in
  other apps. Its application-owned manager is shared by menu and settings;
  closing settings leaves it running. Explicit pause disables automatic retry
  persistently. Quit releases BLE but preserves the automatic startup preference.
  Auto mode retries transient errors with bounded backoff and fresh authentication,
  suspends on system sleep and resumes after wake. Radio-off/denied waits with
  guidance; powered-on or explicit retry recovers. No sleep prevention is used.
- Android's Application owns one shared manager; a non-exported connectedDevice
  foreground service owns its radio lifetime. Home, lock, rotation and task swipe
  do not stop the user-started receiver. An ongoing notification opens the app or
  stops the service. Explicit stop, service destruction, force-stop, revoked
  permissions close BLE and clear RAM text. Recoverable link/protocol/advertising
  failures clear the session and retry while the foreground receiver remains
  user-enabled. Bluetooth-off waits for adapter-on. There is no autonomous start
  after process death, force-stop or boot.
- Scan/connect/discovery, authentication, frame operations and logical transfers
  have timeouts. Cancel disconnects instead of leaving a partial message active.
- Reconnect creates fresh challenges/session keys; saved pairing avoids code
  entry. Android re-advertises after selected-peer disconnect/unsubscription so
  Mac automatically rediscovers/authenticates the peer in auto mode. Candidate
  identity/RSSI is never authorization; only the shared-secret handshake permits
  clipboard transfer. Fatal permission/setup failures require user intervention.

## Permissions and source layout

macOS declares NSBluetoothAlwaysUsageDescription and the App Sandbox Bluetooth
entitlement. Android API 31+ requests BLUETOOTH_ADVERTISE and BLUETOOTH_CONNECT;
API 29–30 uses legacy BLUETOOTH/BLUETOOTH_ADMIN with maxSdkVersion 30. Android
scanning/location permissions are not used. Android declares FOREGROUND_SERVICE,
FOREGROUND_SERVICE_CONNECTED_DEVICE and POST_NOTIFICATIONS; runtime notification
visibility is requested on API 33+. Refusal does not grant clipboard read access
and does not prevent starting an otherwise permitted foreground service.
Bluetooth enablement uses
the platform prompt. Denied/revoked permission and powered-off states show guidance.
Clipboard reads on Android remain restricted to its focused Activity. Automatic
Mac reads and Android writes require the respective explicit local opt-ins.

- Android `protocol/`: original v1 codec/session, v2 SecureProtocol/SecureSession/
  SecureOutbox, GattPeerGate and IncomingClipboard. `security/`: PairingStore. `ble/`: GATT manager.
- Mac `Protocol/`: original v1 codec/session and v2 codec/session/outbox.
  `Security/`: Keychain store. `BLE/`: CoreBluetooth manager with a connection-local
  ClipboardForwarder. Swift Package tests
  compile the same manager/protocol sources as the Xcode app.
- UI: Android MainActivity; Mac application-owned BridgeAppModel, one AppKit-hosted
  SwiftUI settings window and a MenuBarExtra. Login startup uses SMAppService.mainApp
  from the installed ~/Applications/ClipboardBridgeMac.app. No secret
  or received plaintext is stored in saveable UI state; Android's visible code is
  not rememberSaveable and is cleared when the Activity leaves the foreground.

Hardware validation and known lower-level BLE history: [testing guide](testing.md).
