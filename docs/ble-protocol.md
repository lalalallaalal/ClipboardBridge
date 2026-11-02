# ClipboardBridge BLE protocol v2

Current app protocol: v2 encrypted text plus the approved Mac → Android image extension (2026-11-02). Optional automatic Mac → Android sharing
uses authenticated TEXT/IMAGE and RECEIPT messages; see
[automatic sharing](automatic-mac-to-android.md). Upgrade both apps together; no fallback
to plaintext or v1. All integers below are unsigned little endian.

Current image sending uses the approved persistent LAN/TLS path, bootstrapped
through encrypted BLE LAN_OFFER below. The GATT image framing remains compatible
and tested, but the UI does not silently fall back to slow BLE image transfers.
See [LAN protocol](lan-protocol.md).

## GATT

All custom UUIDs are project constants, identical in Swift and Kotlin. RX/TX are
named from the Android server's perspective.

| Attribute | UUID | Properties / permissions |
| --- | --- | --- |
| Primary service | `9B6D0001-8F2A-4C3D-A75E-6D46E218C900` | Primary |
| RX (Mac → Android) | `9B6D0002-8F2A-4C3D-A75E-6D46E218C900` | WRITE + WRITE_NO_RESPONSE / write permitted; commands only for authenticated IMAGE_PART |
| TX (Android → Mac) | `9B6D0003-8F2A-4C3D-A75E-6D46E218C900` | NOTIFY |
| TX CCCD | `00002902-0000-1000-8000-00805F9B34FB` | READ + WRITE |

CCCD accepts only `01 00` (enable notifications) and `00 00` (disable), at offset
zero. A validated enable request to the service's TX claims the application peer;
raw Android GATT link connection events do not. Reads before a peer is selected
return disabled; afterward only the selected peer can access CCCD. A second
subscriber is rejected without cancelling its underlying system Bluetooth link.
Unsubscribed peers cannot send application frames.
Android replies to requests requiring responses, including invalid ones. A write
command is allowed only for authenticated IMAGE_PART from the subscribed peer.
TEXT, START, FINISH and all other control frames require responses. Prepared
writes, nonzero write offsets and unsupported reads/writes are rejected with GATT
errors; no partial frame is stored. TX notifications use `confirm=false`.
On API 33+ use the byte-array `notifyCharacteristicChanged` overload; API 29–32
use the legacy overload with a serialized queue.

## V2 frames and reassembly

One complete frame per GATT write/notification. Existing START/PART/FINISH frames
remain at most 20 bytes. The image-only IMAGE_PART frame can be up to 244 bytes,
bounded by both CoreBluetooth write-value limits (with and without response).
Image PARTs use the approved bounded command window described below. The
conservative size bound avoids long/prepared writes. At a 20-byte limit image chunks contain 12 bytes; at 244 they
contain 236. No explicit MTU request or notification-size change is introduced.

| Offset | Bytes | Field |
| --- | --- | --- |
| 0 | 1 | Version 02 |
| 1 | 1 | Frame type: START 10, PART 11, FINISH 12, IMAGE_PART 13 (hex) |
| 2 | 2 | Direction-local logical message ID, 1…65535 |
| 4 | 2 | Payload length, 0…14 (IMAGE_PART 3…238); must equal remaining frame bytes |
| 6 | 0…14 (IMAGE_PART up to 238) | Binary payload, by frame type below |

| Frame | Payload |
| --- | --- |
| START | kind UInt8 + total envelope length UInt32 (exactly five bytes) |
| PART | chunk index UInt16 starting at zero + 1…12 envelope bytes |
| IMAGE_PART | IMAGE only: chunk index UInt16 + 1…236 envelope bytes |
| FINISH | Empty; accept only after exactly the declared bytes arrived |

Image sending uses at most 15 writes without response followed by one write with
response as a checkpoint. The last IMAGE_PART is always sent with response even
for a short final window. Mac checks CoreBluetooth buffer availability before
every command and defers one frame without advancing its window if unavailable.
The ready-to-send delegate resumes it; a buffer stall of 10s fails the session.
A missing WRITE_NO_RESPONSE property falls back to response-only writes. Control
frames may interleave and their response completion also flushes the window.
An ATT checkpoint is not content delivery: only the encrypted final RECEIPT is.
See [throughput design](image-throughput-plan.md).

Reject unknown versions/types/kinds, zero IDs, bad lengths, repeated in-progress
START, missing/reordered/overflowing PART or incomplete FINISH. No text event
is emitted before FINISH, AEAD verification and strict UTF-8 or image validation. IMAGE_PART is rejected for
non-IMAGE assemblies, and PART is rejected for IMAGE.

At most five simultaneous incoming assemblies, only one content assembly (TEXT or IMAGE); the other
slots allow small control envelopes. Non-SESSION control envelopes are bounded
at 96 bytes, except LAN_OFFER at 128; TEXT at 65,564 and IMAGE at 524,322. IMAGE is accepted only by
Android after authentication. This also keeps maximum 12-byte image chunk indices
within UInt16. This prevents a receipt from waiting behind a large
transfer in the opposite direction. Outbound control messages have priority at
frame boundaries; each logical queue is capped at 32. Oversubscription fails the
session instead of allowing unbounded buffering.

## Logical messages and cryptography

| Kind | Value | Envelope / decrypted body |
| --- | --- | --- |
| SESSION | 00 | Plaintext random 16-byte public challenge, ID must be 1 |
| AUTH | 01 | Encrypted one-byte sender role (Mac 01, Android 02) |
| TEXT | 02 | Encrypted nonempty strict UTF-8, 1…65,536 bytes |
| IMAGE | 04 | Mac → Android only: version 01, format 01 (PNG), width UInt16LE, height UInt16LE, PNG bytes (33…524,288) |
| LAN_OFFER | 05 | Android → Mac only, after mutual auth: version 01 (legacy) or 02 (duplex) + IPv4[4] + port UInt16LE + SHA256(certificate DER)[32] + one-use token[32]; exactly 71 plaintext bytes |
| RECEIPT | 03 | Encrypted target ID UInt16 + SHA-256 of exact target envelope (32 bytes) |

SESSION is not authenticated text and generates no receipt. Derive the same
32-byte AES key on both sides:

```
IKM  = 16-byte app pairing secret
salt = MacChallenge[16] || AndroidChallenge[16]
info = ASCII("ClipboardBridge/v2/session")
key  = HKDF-SHA256(IKM, salt, info, 32)
```

The pairing secret is never sent by BLE. Every connection generates new random
challenges. Each encrypted envelope is `nonce[12] || ciphertext || tag[16]`,
using AES-256-GCM with a fresh random 96-bit nonce and full 128-bit tag. Associated
data is exactly nine bytes:

```
02 || kind[1] || senderRole[1] || messageID UInt16LE || envelopeLength UInt32LE
```

Both sides send AUTH after receiving the other challenge. AUTH, TEXT, IMAGE and LAN_OFFER generate
an encrypted RECEIPT; receipts generate no further receipt. Authentication is
complete only after a valid peer AUTH and a matching receipt for one's own AUTH.
TEXT/IMAGE/LAN_OFFER are rejected before this state. An offer receipt confirms
control-message delivery only and never increments clipboard delivery counters.
Offers use ordinary PART frames and the same AES-GCM/AAD, ID, hash, timeout and
deduplication rules. Only the offer's envelope limit is raised (71+28=99 bytes,
bounded at 128). The token expires after 60 seconds and is consumed once by TLS;
the exact pinned certificate must also match. No endpoint/token logging is allowed.
Version 02 advertises the approved phone→Mac LAN extension. Both installed apps
must be updated for it; a new Mac also accepts version 01 without phone LAN sends.
The BLE text and image directions do not change. See [duplex sharing](android-to-mac-sharing.md).
Image dimensions must be 1…1600 and
match the PNG IHDR. Android fully decodes and stores the PNG before enqueuing the
receipt; invalid images never change the clipboard. See [image design](image-sharing-plan.md). Roles, IDs, lengths and kinds are bound to
the ciphertext. Wrong keys/metadata, invalid AEAD or UTF-8 cause session failure;
never expose a partial/plaintext error payload. No plaintext preview or logs.

## IDs, delivery and retries

IDs are allocated for *every* local logical message, including RECEIPT, starting
at SESSION=1. IDs are independent per direction. Do not reuse/wrap during a
connection; ID exhaustion closes the session and requires reconnecting. A receipt
refers to an opposite-direction pending AUTH/TEXT/IMAGE/LAN_OFFER ID and its exact envelope hash;
an authenticated wrong hash is a failure. Unknown/stale receipt targets have no
delivery effect. Transport callbacks alone never increment delivery counts.

AUTH/TEXT/IMAGE/LAN_OFFER receipt timeout is five seconds after successful transport completion
of FINISH. Early valid receipts are accepted. Retry once with the identical ID,
nonce and ciphertext; after the second timeout close and clear the session. A
challenge with no peer challenge has the same five-second/one-retry behavior.
No background resend occurs after cancellation or reconnect.

Deduplicate completed incoming IDs for the entire connection (at most 65,535).
Retain envelope hashes and exact outgoing receipt envelopes for the most recent
64 completed messages. A matching duplicate resends its cached receipt but emits
no content/delivery event. A conflicting duplicate fails. Replays older than that
cache fail instead of being redisplayed. Queued retries whose receipt arrives
before their START are skipped; once START was sent, finish the identical retry
so the receiver is not left with a partial assembly.

| Limit | Value |
| --- | --- |
| Mac Bluetooth/scan/connect/discovery | 15 seconds per phase |
| Android service registration | 10 seconds |
| Authentication after subscription | 30 seconds |
| Individual GATT write/notification / reassembly inactivity | 10 seconds |
| Total logical send / assembly lifetime | 600 seconds |
| Receipt timeout / retries | 5 seconds after FINISH transport completion / once |

Frames and timers are serialized on the main thread using monotonic clocks.
Disconnect/stop discards all partial work, received item references and session state.
Closing Mac settings does not stop the application-owned BLE manager. Automatic
recovery creates a fresh session after failure/wake; it never retries old-session
ciphertext or replays an offline clipboard. Android Activity backgrounding does not stop the
foreground receiver; explicit service stop/destruction does. A new connection uses
new keys and IDs. Delivery means the receiving app authenticated and accepted
text/image, not OS clipboard copy. Image URI cache files have a separate bounded
lifetime so reconnecting does not invalidate an already copied URI.

## Image public fixture

Both suites use the same public 2×2 RGBA PNG (77 bytes), with body header
`01 01 02 00 02 00`. SHA-256 of the complete 83-byte body is
`c23bdf14c04cf15cb20f371c858d1128503f39e73870ef8ae04476d31061842b`.
For Mac IMAGE ID 7, envelope length 111, AAD is `02040107006f000000`.
PNG base64: `iVBORw0KGgoAAAANSUhEUgAAAAIAAAACCAYAAABytg0kAAAAFElEQVR4nGP4z8DwHwgbGMA0EAAAP9cIeY8TiooAAAAASUVORK5CYII=`.
Existing authentication vectors below remain unchanged.

## Shared public test vectors (hex)

These values are public fixtures, never production credentials. Both platform
suites assert the same results. Secret=bytes 00…0F, Mac challenge=10…1F,
Android challenge=20…2F, nonce=30…3B, AUTH plaintext=01, Mac ID=2.

| Value | Hex |
| --- | --- |
| HKDF key | `df3fa177f5dd2a5dcd583ef0095e21c7550b9f1b141c5dd7f6a1551f6ca47035` |
| AAD | `02010102001d000000` |
| Combined envelope | `303132333435363738393a3bafd921a5f2bb0d1c99569138289e6381f8` |
| START AUTH ID 2 | `021002000500011d000000` |
| FINISH ID 2 | `021202000000` |

HKDF fixture was independently calculated with HMAC-SHA256; AEAD output matches
Java JCA and CryptoKit. Random nonce/challenge generation is used in app sessions.

## Historical v1 — commit 408d4a4 only

The codecs/tests below preserve the fixed-Hello milestone. Current BLE managers
reject these frames with an update-needed error. They must never carry clipboard
text, and v1 acceptance results do not validate v2 hardware operation.

### V1 frame

Exactly one complete frame per RX write / TX notification. No delimiter, JSON,
fragmentation, long write or MTU negotiation is needed. Maximum frame = 20 bytes
(ATT MTU 23 minus three bytes). Larger negotiated MTUs do not change this limit.

| Offset | Size | Field |
| --- | --- | --- |
| 0 | 1 | Version = `01` |
| 1 | 1 | Type: HELLO = `01`, ACK = `02` |
| 2 | 2 | Nonzero message ID, unsigned 16-bit little endian |
| 4 | 2 | Payload byte length, unsigned 16-bit little endian |
| 6 | 0–14 | Strict UTF-8 payload |

HELLO payload is exactly `Hello macOS` (11 bytes) or `Hello Android` (13 bytes).
Receivers accept only the other platform's constant. ACK has zero payload and
copies the ID of the opposite direction's Hello. Reject unknown version/type,
zero ID, invalid UTF-8, unsupported text, length mismatch and frame size overflow.
Do not log rejected payloads.

### V1 delivery and retries

- Each direction allocates IDs 1…65535 independently. Reconnect to reset; do not
  reuse or wrap an ID during a connection.
- One outstanding Hello per direction. ACK writes/notifications share the transport
  queue and do not become outstanding Hellos.
- Start the three-second ACK timer after successful transport completion. Accept
  an ACK arriving earlier too. On expiry retry once with identical bytes/ID, then
  display failure. A late ACK after failure is ignored.
- Deduplicate accepted Hello IDs for the connection; retransmissions get another
  ACK but do not increment received count or trigger another automatic Hello.
- A duplicate ID with different payload is invalid (v1 fixed peer payload makes
  this impossible after validation). Unknown/stale ACKs are ignored.
- Mac sends the initial Hello after subscription succeeds. Android sends its
  initial Hello only after its first valid Mac Hello, once per connection. If the
  Android user already sent manually after subscription, that serves as its
  initial Hello and no additional automatic Hello is sent.
- Transport completion/Write Response alone is not proof of application delivery.

### V1 shared test vectors (hex)

| Frame | Bytes |
| --- | --- |
| Mac HELLO, ID 1 | `01 01 01 00 0B 00 48 65 6C 6C 6F 20 6D 61 63 4F 53` |
| Android HELLO, ID 1 | `01 01 01 00 0D 00 48 65 6C 6C 6F 20 41 6E 64 72 6F 69 64` |
| ACK, ID 1 | `01 02 01 00 00 00` |
| ACK, ID 0x1234 | `01 02 34 12 00 00` |

These vectors are asserted independently by both platform test suites.
