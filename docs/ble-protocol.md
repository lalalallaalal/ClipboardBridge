# ClipboardBridge BLE protocol v1

## GATT

All custom UUIDs are project constants, identical in Swift and Kotlin. RX/TX are
named from the Android server's perspective.

| Attribute | UUID | Properties / permissions |
| --- | --- | --- |
| Primary service | `9B6D0001-8F2A-4C3D-A75E-6D46E218C900` | Primary |
| RX (Mac → Android) | `9B6D0002-8F2A-4C3D-A75E-6D46E218C900` | WRITE / write permitted; with response only |
| TX (Android → Mac) | `9B6D0003-8F2A-4C3D-A75E-6D46E218C900` | NOTIFY |
| TX CCCD | `00002902-0000-1000-8000-00805F9B34FB` | READ + WRITE |

CCCD accepts only `01 00` (enable notifications) and `00 00` (disable), at offset
zero. A validated enable request to the service's TX claims the application peer;
raw Android GATT link connection events do not. Reads before a peer is selected
return disabled; afterward only the selected peer can access CCCD. A second
subscriber is rejected without cancelling its underlying system Bluetooth link.
Unsubscribed peers cannot send Hello.
Android replies to requests requiring responses, including invalid ones. Prepared
writes, nonzero write offsets and unsupported reads/writes are rejected with GATT
errors; no partial frame is stored. TX notifications use `confirm=false`.
On API 33+ use the byte-array `notifyCharacteristicChanged` overload; API 29–32
use the legacy overload with a serialized queue.

## Frame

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

## Delivery and retries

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

## Shared test vectors (hex)

| Frame | Bytes |
| --- | --- |
| Mac HELLO, ID 1 | `01 01 01 00 0B 00 48 65 6C 6C 6F 20 6D 61 63 4F 53` |
| Android HELLO, ID 1 | `01 01 01 00 0D 00 48 65 6C 6C 6F 20 41 6E 64 72 6F 69 64` |
| ACK, ID 1 | `01 02 01 00 00 00` |
| ACK, ID 0x1234 | `01 02 34 12 00 00` |

These vectors are asserted independently by both platform test suites.
