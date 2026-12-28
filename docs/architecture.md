# ClipboardBridge architecture — encrypted clipboard sharing

## QR pairing — 2026-12-22

Pairing now starts on the Mac: it creates the 16-byte secret, shows it as a QR and
the phone scans it. Only who creates the secret changed. The secret format, BLE
authentication, LAN offer and TLS rules are unchanged, so older versions still connect.

- QR text is `CLIPBOARDBRIDGE1:` + 32 uppercase hex digits, deliberately not a URL.
  Galaxy accepts exactly this form and rejects any other QR.
- Mac keeps the offered secret in memory and stores it in Keychain only after a phone
  has authenticated with it. Cancelling, 180 s, sleep or closing the window drops it
  and resumes the previous pairing.
- While offering, Mac tries every nearby phone in turn with short retries (5/10/15 s),
  because a phone answers with its old secret until it has scanned.
- Galaxy scans with Google Play services' code scanner, so the app has no camera
  permission. A running receiver switches to the new secret in place.
- Manual entry of a code made on the Galaxy remains as the fallback.

## Files from Mac to Galaxy — 2026-12-28

Files are sent only on an explicit action: dropped on the window, picked in a panel, or
through the Finder service declared in `Info.plist`. The frames mirror the other direction,
see [LAN protocol](lan-protocol.md#파일-규칙).

- Mac: `FileSender` (queue, stop, continue) → `FileUpload` (one file, four parts in flight)
  → `LanClient.sendFile`. `FileReader` reads on its own queue. Text and images keep going
  out between the parts, so `waiting` does not cover files.
- Galaxy: `LanServer` hands the frames to `FileInbox` on its own worker, never on the main
  thread. `ReceivedDownloads` writes a pending MediaStore row and publishes it when the file
  is complete. No storage permission is needed.
- `ReceivedNotifier` shows one notification per share. The file name stays off a lock
  screen that hides sensitive content.
- The history keeps only the name and size. Opening an entry looks the file up again.

## Private clipboard items — 2026-12-22

Automatic Mac → Galaxy sending skips items marked `org.nspasteboard.ConcealedType` or
`org.nspasteboard.TransientType`. The mark is checked after the debounce because some
apps add it after the text. An explicit send is not blocked.

## JPEG photo transport — 2026-12-03

Photos were slow because they were converted to PNG (5–7 MiB, about 2 s on the
S23). They now travel as JPEG; screenshots, graphics and transparent images stay
PNG. Both apps must be updated together.

- Negotiation: LAN OFFER version 03 means both sides accept JPEG in the existing
  IMAGE/PHONE_IMAGE frames. Frame kinds, receipts, limits, TLS and tokens are
  unchanged. An older Mac rejects 03; a new Mac with an older Android stays PNG-only.
  BLE images stay PNG-only.
- `ClipboardImage` is format-aware on both platforms. `JpegStructure` (Kotlin) /
  `JPEGStructure` (Swift) is the shared structural rule: coding segments, plain
  JFIF and ICC only. Senders strip EXIF/XMP/comments/extra images from encoder
  output; receivers reject them and still fully decode pixels. See
  [LAN protocol](lan-protocol.md#jpeg-사진-규칙).
- Android: JPEG/HEIC/HEIF sources without alpha → JPEG quality 90 at the existing
  2560px/6MP photo size; Ultra HDR gain maps are dropped. PNG passthrough unchanged.
- Mac: clipboard image → JPEG only when every pixel is opaque and fewer than 40% of
  sampled neighbouring pixels are identical (photo-like); same 2560px/6MP size.
  A PNG is tested only when it is ≥1 MiB and ≥0.75 bytes/pixel, so ordinary
  screenshots keep the untouched PNG fast path. The Mac also reads `public.jpeg`
  from the pasteboard and writes received JPEG as `public.jpeg` + TIFF.
- History keeps the received bytes; old PNG records remain readable. Copy, resend,
  preview and thumbnails are decoder-agnostic. Save uses `.jpg`/`image/jpeg` for JPEG.
- Any failure on the JPEG path falls back to the previous PNG path.

## History photo viewer and save — 2026-12-02

Tapping a history photo opens the archived image locally; no peer connection is
needed. Mac uses a separate window (1–4× zoom, drag, pinch, wheel, 90° rotation);
Galaxy uses a full-screen viewer (pinch, double-tap, pan). Rotation is view-only.

**저장** on image cards and in both viewers exports the archived PNG bytes unchanged.
The encrypted record, BLE/LAN wire formats and history storage are untouched.

- Mac: the system save panel chooses the location. The sandbox entitlement changed
  from user-selected read-only to **user-selected read-write**; the app can write
  only the file the user picks. No Pictures-wide access is added.
  Since 2026-12-24 the Downloads entitlement is also used, only to store files
  shared from the phone in `Downloads/ClipboardBridge`. The user can pick another folder
  in the settings. It is remembered with an app-scoped security bookmark, and the
  standard folder is used while the picked one cannot be found.
- Galaxy: MediaStore insert into `Pictures/ClipboardBridge`, pending until fully
  written. No new permission (API 29+ own-media insert).
- Full new-image mode skips rows in that album. Saved copies were already shared,
  so they are never auto-sent back to the Mac. Screenshot-folder mode watches other
  folders and is unaffected.

## Android image preparation speed — 2026-11-04

Preparation favors fast everyday sharing with readable screenshot text and useful
photo detail. Android keeps compliant PNG pixel/color/alpha chunks
after bounded chunk/CRC checks and full pixel decoding, avoiding re-encoding.
EXIF orientation, animation and unknown chunks use the normalizer instead. JPEG/
HEIF photos decode directly within 2560px/6MP; PNG screenshots retain their previous
limits. Existing TLS/PNG framing, receipts and encrypted history remain compatible.

## New Android images — 2026-11-03

The receiver service owns an opt-in file observer in screenshot-folder mode or a
MediaStore observer in full-image mode, which also covers camera and downloaded
images. Full mode requires explicit READ_MEDIA_IMAGES permission; partial
selected-photo access does not enable future full-image observation.

Folder mode takes a metadata baseline and never opens old file contents. Full mode
uses a volume version/generation baseline and accepts only later GENERATION_ADDED
rows, excluding pending/trash. Database reset/version changes fail closed. Both
share bounded stabilization/dedup/latest-first preparation and existing TLS image/
receipt/history paths. No ClipboardManager polling, new network role or video/all-file
permission is added. Whole mode can read new images while soft-locked after first
unlock; folder mode re-baselines on unlock.

## Simplified light interface — 2026-11-03

Both apps use a light ivory/mint/lavender palette with Share, History and Settings
navigation. Primary sharing actions and connection state stay on Share; automation,
pairing and diagnostics move to Settings. Background lifetime and wire formats are
unchanged. Mac validates the existing 32-character ASCII hex format with explicit
show/hide, invalid-position/count feedback and distinct Keychain save errors.
Visibility resets on window/app focus loss and navigation; codes are never logged.

## Optional persistent Android receiver — 2026-11-03

An opt-in always-on flag plus a separate active user request control sticky service
recovery. App/notification Stop clears the request before stopping the service;
disabling always-on clears both. A private, credential-storage-only boot/update
receiver resumes only a paired, permitted, unlocked user with an active opt-in.
Recent user-initiated exits suppress automatic restoration on API 34+. No clipboard
payload is persisted for replay, and this adds no new BLE/LAN protocol messages.

The existing LOW notification channel uses a silent, fixed, local-only notification
with a Stop action, avoiding updates on every connection change. System settings
control minimization/icons and existing user channel choices remain intact.
Sticky recovery is best effort. On an S23, recovery after a package update, a reboot
with first unlock and a killed process passed; some earlier kills did not recover.

## Quick send and recovery — 2026-11-03

Android offers an opt-in “공유하면 바로 보내기” preference (default off). Each new
sharesheet item can make one automatic attempt after the Activity is visible,
focused, unlocked, prepared and connected. Cancellation, leaving/focus loss,
recreation or a 15-second deadline prevents a later automatic replay. Toggling
the preference applies to future selections only. Manual sending remains available.

The “Mac으로 보내기” Quick Settings tile opens a non-exported QuickSendActivity;
the system binds its exported TileService through BIND_QUICK_SETTINGS_TILE. The
service never reads clipboard contents. The focused, unlocked Activity reads one
text/image item for this explicit user action, using existing bounds and URI
validation. Returning to the Activity does not reread or resend; explicit reread
starts a new selection. No new permission, background clipboard monitor or wire
format is introduced.

A previously ready Mac TLS client entering Network.framework waiting immediately
invalidates its sendable state and awaits a fresh BLE-authenticated offer. Healthy
LAN clipboard observation stays at 100 ms during BLE recovery. Certificate/token
validation remains unchanged; interrupted work is never replayed automatically.

## Galaxy → Mac sharesheet — 2026-11-02

Android's exported ShareActivity accepts one ACTION_SEND text/plain or image/*
item. It previews only the selected payload, normalizes bounded content-URI image
input off-main and sends on confirmation or the opt-in quick-send action above. No gallery-wide permission,
background clipboard read, Wi-Fi Direct or new network role is added.

The existing TLS connection now carries independent phone-direction IDs and
PHONE_TEXT/PHONE_IMAGE/PHONE_RECEIPT. OFFER 02 advertises this extension; both
apps require an update, while new Mac retains legacy OFFER 01 sending. Android
serializes whole frame writes across its reader/receipt and sender workers. Mac
validates the complete payload, optionally applies it to the OS clipboard and
returns exact ID/hash/copy status. Remote copies cancel pending automatic work
and re-arm observation so they do not echo. Both histories record the new direction.
History image resend is now available on Galaxy over LAN. The old focused BLE
text fallback remains, with its existing app-receipt/manual-copy semantics.

## Shared history — 2026-11-02

Both apps now retain actual shared text/images in encrypted local history,
newest-first by local date/time. Sender entries are added only on authenticated
delivery; receiver entries follow validation/acceptance. Connection failure,
pending local copies and control/probe messages do not create entries. Existing
protocol deduplication prevents retry duplicates.

Retention is 7 days / 100 entries / 128 MiB of encrypted files. Users can disable
future retention, copy offline, resend through supported current transports and
delete locally. Per-record AES-256-GCM covers all metadata, thumbnail and payload,
binding version/UUID in AAD. A distinct device-only Keychain/Keystore key protects
history; data is excluded from backups. Serial background work bounds pending
record writes at 8 and does not delay network delivery on disk I/O. A lost key or
unreadable file never triggers plaintext fallback or silent key replacement.

History persists across disconnect, pairing changes and restart until expiration
or explicit deletion. Current clipboard URI files remain a separate short-lived
cache. History copy does not echo automatically, and resend creates a new share.
Records/deletions are not synchronized: each device assigns its own stable UUID
and local event time. History itself needed no BLE/LAN wire change. Android history
now sends text/images over the duplex LAN extension, retaining focused BLE text fallback.

## Current high-speed path — 2026-11-02

The implementation uses authenticated BLE to bootstrap a persistent
TLS 1.3 connection on the same LAN. Android's existing foreground receiver owns
the TLS server; Mac's Network.framework client follows the OS route, including
Ethernet. No Wi-Fi credentials, hotspot setup or Internet relay are involved.
See [LAN protocol](lan-protocol.md).

After mutual BLE authentication, Android sends an encrypted LAN_OFFER containing
the IPv4 endpoint, exact certificate SHA-256 pin and a single-use 60-second token.
Mac verifies the pinned certificate and sends the token inside TLS. Images use
LAN exclusively; text prefers LAN and retains BLE fallback. Android → Mac uses
explicit sharesheet/clipboard/history actions. Both apps must be updated together.

Healthy LAN survives transient BLE reconnection. Explicit stop, code rotation or
deletion, Mac sleep/quit, Android receiver shutdown and data-channel failure clear
the relevant connection and pending work. Wake/network recovery establishes a new
channel through fresh authenticated BLE offers; old offline clipboard data is
never replayed. The foreground service owns unlock events even during BLE recovery.

LAN images preserve resolution within PNG 8 MiB, long edge 8192 and 16,777,216
pixels; exceeding bounds triggers Mac downsampling. PNG metadata is stripped,
conversion runs off the main thread, and Android validates/decodes before storage.
The temporary FileProvider cache is now 8 files / 64 MiB / 24 hours, cleaned on
start/write, with possible earlier OS eviction. This is not clipboard history.
Legacy BLE image limits below describe that transport only, not current LAN sends.

LAN mode observes Mac clipboard changes at 100 ms intervals with a 50 ms debounce.
Only the latest pending copy is kept. A hashed receipt distinguishes stored,
OS-applied, locked/deferred and copy-failed results; an app receipt does not prove
the user's destination app accepted a paste. No clipboard contents or secrets are
logged. Mac adds network.client and local-network usage text; Android declares
INTERNET/ACCESS_NETWORK_STATE and requests ACCESS_LOCAL_NETWORK on API 37+.
Permission denial leaves BLE text available and explains why images cannot send.

## Scope and roles

The current milestone supports manual sharing in both directions and opt-in
automatic Mac → Android text/image sharing, with application pairing and authenticated
encryption. Android reception continues in a user-started foreground service.
The codecs/tests of the first fixed-Hello version (v1) remain as regression coverage. Both installed apps
must be updated to v2 together. The app keeps bounded encrypted shared history and supports
one trusted peer. Android → Mac
uses an explicit send action. Mac supports login launch, a menu-bar lifetime
and opt-in automatic peer selection/reconnection.

| Platform | Role | Ownership |
| --- | --- | --- |
| macOS / SwiftUI / CoreBluetooth | Central / GATT client | Filtered scan, user-selected phone, discovery, TX subscription, serialized RX writes; bounded image-only command windows with response checkpoints |
| Android / Compose / platform BLE | Peripheral / GATT server | Connectable advertising, service/CCCD, validated RX writes, serialized TX notifications |

BLE state, callbacks and queues run on the main thread. Android callbacks carry a
server generation; Mac callbacks check the current central/peripheral and service
UUIDs. Stopping invalidates pending callbacks, timers, queues and reassemblies.
Pure Swift/Kotlin protocol state machines are independent of the radio and UI.

## Pairing and connection

This is the manual-code fallback. QR pairing is described at the top.

1. The phone explicitly generates a random 128-bit app-pairing secret. It is hidden by
   default; **코드 보기** reveals eight groups of four hexadecimal characters while
   disconnected. Android protects that screen with FLAG_SECURE and hides it on
   backgrounding. No code is copied to the OS clipboard automatically.
2. The user enters the code once in Mac's SecureField. Only one trusted secret is
   supported. The editable device alias is a local label, not proof of identity.
3. Mac stores the secret as a generic password in Keychain, device-only after
   first unlock. Android stores an AES-GCM-wrapped 16-byte secret in an AtomicFile
   under noBackupFilesDir; the AES-256 wrapping key stays in Android Keystore.
   Credentials are loaded on app UI/start actions, not by a protocol unit test.
4. From the visible Android Activity, start the connectedDevice foreground receiver:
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

Mac **클립보드 보내기** reads the current text or PNG/TIFF image representation.
Text remains nonempty strict UTF-8 up to 64 KiB, without truncation. ImageIO
normalizes image data to PNG without source metadata, downsamples to at most
8192px on the long edge / 16MP and reduces further if needed to fit 8 MiB on LAN
(legacy BLE image normalization is 1600px / 512 KiB). Conversion
runs off the main thread; stale results are ignored after new copies, opt-out or
disconnect. Clipboard file URLs are never followed.
Android → Mac supports sharesheet text/image and history resend over LAN;
focused clipboard reads and BLE fallback remain text-only.

Optional **Mac 자동 보내기** polls the change counter about ten times per second
on LAN (four times per second on BLE)
while authenticated. Only new changes are read. Text/images share a latest-only
pending slot with a short debounce; enabling or reconnecting never sends an old
clipboard. Explicit manual sends and copies of Android text suppress an echo.

Android holds the latest received item reference. Images are fully decoded and
saved atomically under app-private cache, exposed only through a narrow,
non-exported FileProvider with temporary URI read grants. Cache retention is at
most 24h, 8 images, 64 MiB, cleaned on next store/manager creation; OS can evict it
sooner. This is not history. No media-library/storage permission is added.

**받은 내용 복사** writes the current item to the OS clipboard. Android's opt-in
**받은 내용 자동 복사** applies new text/images while backgrounded, deferring only
the latest item while locked until unlock in the same authenticated session.
ClipData is marked sensitive to suppress previews. A stop clears deferred work.
Images can be pasted only by apps supporting image URI input. Delivery confirms
accepted/validated content, not the OS clipboard write or target-app paste.

Stop, data-channel disconnect, failure or new pairing clears received item references, pending
copies, partial transfers, queues and session keys. It does not invalidate an
already copied image URI immediately; bounded cache policy handles those files.
OS clipboard content remains managed by OS/user. Runtime zeroization is not
guaranteed. Logs contain metadata only, never contents, images, pairing codes,
keys or ciphertext. Diagnostics use public fixtures.

## Queues, limits and lifecycle

One outgoing TEXT or IMAGE may await its receipt per direction. Mac bounds image writes to 15 commands plus a response checkpoint, respecting
CoreBluetooth backpressure. Other writes remain response-based. RX response writes
and TX notifications each have one operation in flight. Small control messages
have priority and may interleave between content frames; one inbound content message plus small
control assemblies fit within a five-assembly bound. The pending logical queue
is capped at 32 messages. Same-ID retries reuse ciphertext; duplicate items do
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

## 2026-11-02: 재연결 시 GATT 데이터베이스 유지

이미지 반복 시험에서 Mac의 Service Changed → 연결 해제 → Android GATT 서버
재생성 → 다음 서비스 변경으로 이어질 수 있는 반복 경로를 확인했다.
정상 peer 연결 해제나 CCCD 해제 시에는 등록된 Android GATT 서버/특성을 유지하고,
peer·인증 키·조립 중 데이터·송신 큐·지연 복사를 비운 뒤 다시 광고한다.
새 구독에서는 새 challenge와 인증을 사용하며 이전 내용을 자동 재전송하지 않는다.

알림 완료 콜백이 아직 남아 있으면 기존의 서버 재생성 경로를 유지해 늦은 콜백이
새 세션 알림으로 오인되지 않게 한다. 권한/무선/프로토콜/알림 오류와 명시적 중지는
기존 전체 정리 정책을 유지한다. 실제 기기가 현재 서비스를 무효화하면 Mac은
계속 안전하게 연결을 정리하고 재검색한다. 무효화된 서비스를 임의로 무시하지 않는다.
