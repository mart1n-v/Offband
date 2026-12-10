# Offline Connect: Android app

An **open** offline mesh for people who happen to be near each other, for example in a city during
an outage. There is no account, no group and no enrollment. Anyone who runs the app is a peer.
Phones find and link to each other over **Bluetooth LE Coded PHY** (Bluetooth 5 "long range",
S8 coding), using our own transport. They carry messages hop by hop (store-and-forward), so a
message reaches people who are never in range of the sender. Wi-Fi is never used; airplane mode
with Bluetooth on is enough.

> This started as the closed-group demo in [demo-implementation.md](../../demo-implementation.md),
> which used a fixed roster and a shared secret. Protocol version 2 removes both, because emergency
> groups are not known in advance. The transport, foreground service, durable queue, receipts,
> retries and deduplication from that spec are unchanged. Since v0.6 the spec's Nearby Connections
> transport is gone. Its Bluetooth/Wi-Fi switching was unreliable at range, and the medium it
> reported was misleading.

## Build

```sh
./gradlew assembleDebug testDebugUnitTest   # APK: app/build/outputs/apk/debug/app-debug.apk
```

- AGP 9.5 with built-in Kotlin, Kotlin 2.4 and Jetpack Compose. No Google Play services are needed.
- `compileSdk 37`, `targetSdk 36`, `minSdk 26`. Crypto uses only the platform JCA, with no extra
  libraries.
- Unit tests cover signatures, encryption, HELLO authentication and the frame codec.

Share the APK however you like and install it on each phone. On first launch the app asks only
for a display name.

## What a user sees

- **Send.** Pick **Everyone nearby (public)** or a person, then write up to 1 KiB.
  - People appear once you have met them, or once their announcement has reached you through
    other phones. So you can message someone who is far away.
  - `●` marks people linked right now.
- **Inbox.** Public messages from anyone, and private messages for you.
- **Relay.** Messages this phone carries for others. Private ones are encrypted, so this phone
  can't read them.
- **Range.** Live Bluetooth signal strength from each phone running the app nearby, whether
  it's linked or not. Shows dBm, bars, a rough distance, min/max and the link medium. See
  [Measuring range](#measuring-range).
- **Diag.** Your ID, radio and link state, known people, and a timestamped event log.
  **Share log** sends it to another app. **Export log** saves the full log as a `.txt` file wherever
  you choose, with a header showing the build and the current links. Debug builds also have the "suppress next ACK" control for testing interrupted
  handoffs.

## Code map

| Concern | Where |
| --- | --- |
| Protocol engine: tie-breaker, backoff, link cap and rotation, liveness, forwarding | [`mesh/MeshEngine.kt`](app/src/main/java/dev/offlineconnect/mesh/MeshEngine.kt) |
| BLE Coded PHY transport: GATT links, chunking, link handshake | [`mesh/CodedLink.kt`](app/src/main/java/dev/offlineconnect/mesh/CodedLink.kt) |
| Foreground service (`connectedDevice\|location`), notification, survives Recents removal | [`mesh/MeshService.kt`](app/src/main/java/dev/offlineconnect/mesh/MeshService.kt) |
| Self-generated identity (key pair + name) | [`identity/Identity.kt`](app/src/main/java/dev/offlineconnect/identity/Identity.kt) |
| ECDSA, ECIES (ECDH + HKDF + AES-GCM), device IDs | [`crypto/Crypto.kt`](app/src/main/java/dev/offlineconnect/crypto/Crypto.kt) |
| Frames, protocol version 2 | [`proto/Frames.kt`](app/src/main/java/dev/offlineconnect/proto/Frames.kt), [`proto/HelloAuth.kt`](app/src/main/java/dev/offlineconnect/proto/HelloAuth.kt) |
| Durable queue, receipts, rate limit, pruning | [`data/MessageStore.kt`](app/src/main/java/dev/offlineconnect/data/MessageStore.kt) |
| Known people (replaces the roster) | [`data/People.kt`](app/src/main/java/dev/offlineconnect/data/People.kt) |
| Beacons (discovery and RSSI) and the Range tab | [`mesh/Proximity.kt`](app/src/main/java/dev/offlineconnect/mesh/Proximity.kt), [`ui/RangeTab.kt`](app/src/main/java/dev/offlineconnect/ui/RangeTab.kt) |
| Diagnostics log | [`data/EventLog.kt`](app/src/main/java/dev/offlineconnect/data/EventLog.kt) |

## Identity and trust

- On first launch the phone generates a P-256 key pair. The **device ID** is the first 8 bytes of
  SHA-256 over the public key, in hex. That makes it self-certifying: nobody can use an ID without
  its private key.
- Names are free text and not unique. The UI always shows `Name · 3fa2c1`, the name plus the
  first 6 characters of the ID.
- **HELLO** is an ECDSA signature over (version, link token, device ID, name,
  direction). It proves the peer owns the key behind its ID on *this* connection. It no longer
  proves membership of anything: anyone may join.
- Every **DATA** frame is signed by its author over all of its fields. Each relay verifies the
  signature and that the sender ID matches the key, so messages can't be forged or edited in
  transit.

## Message kinds

| Kind | Recipient | Body | Who can read it |
| --- | --- | --- | --- |
| `BROADCAST` | `*` | text | everyone it reaches |
| `DIRECT` | device ID | ECIES ciphertext: an ephemeral ECDH key, HKDF-SHA-256 and AES-256-GCM, with the message header as associated data | only the recipient |
| `ANNOUNCE` | `*` | display name | everyone. It lets people message you after it spreads. Sent at start and every 6 h |

```json
{"v":2,"type":"HELLO","deviceId":"e5335a01b90460b5","publicKey":"<b64>","name":"Martin","signature":"<b64>"}
{"v":2,"type":"DATA","messageId":"<uuid>","kind":"DIRECT","senderId":"…","senderKey":"<b64>","recipientId":"…","expiresAt":1765372800000,"body":"<b64>","signature":"<b64>"}
{"v":2,"type":"ACK","messageId":"<uuid>"}
{"v":2,"type":"PING"}   {"v":2,"type":"PONG"}   // liveness on idle links, after HELLO only
```

## Forwarding rules

These are the same rules as in the spec, applied to everyone.

1. **Queue.** A message is committed to SQLite before it shows **Queued**. Limits: 1 KiB of text
   and a 24 h expiry.
2. **Offer.** After `HELLO`, and whenever something new is queued or relayed in, the phone offers
   every unexpired message the peer has no receipt for. It never hands a message back to its
   author or to the peer it came from. Broadcasts and announcements keep spreading to everyone.
3. **Store and acknowledge.** The message ID is the primary key. `ACK` is sent only after the
   commit. A repeat copy gets another `ACK` and the existing row is kept. These are rejected
   without an `ACK`: bad signatures, expired messages, conflicting contents, and undecryptable
   private messages addressed here.
4. **Retry** with backoff while a link is up, and again after reconnecting. Receipts count only
   for messages sent on that authenticated link.
5. **Limits against strangers:**
   - at most 60 new messages per sender per hour;
   - at most 1000 carried messages, with expired ones pruned first;
   - 24 h expiry.

## Transport: BLE Coded PHY

The only transport is [`mesh/CodedLink.kt`](app/src/main/java/dev/offlineconnect/mesh/CodedLink.kt).
It carries the frames above (`HELLO`, `DATA`, `ACK`, `PING`, `PONG`). Both phones need a Bluetooth
chip with LE Coded PHY. Diag → `Radio` shows whether this phone has one, and a phone without it
can't link at all.

- **Discovery:** each phone sends a connectable extended-advertising beacon on Coded PHY (S8). It
  carries service data `7f3c1e2a-…` with the 8-byte device ID. Scanning runs in low-latency mode
  while networking is on. The ID in the beacon is only a hint.
- **Who connects:** the **lower ID initiates**, and the higher one falls back after 10 s in case
  the beacon is only heard one way. Failures back off from 2 s up to 20 s per peer. Only one
  connection attempt runs at a time.
- **Link:** a GATT connection that stays on Coded S8 (`setPreferredPhy`). The central writes to
  RX `7f3c1e2c-…` with responses. The peripheral sends notifications on TX `7f3c1e2d-…`. Both are in
  service `7f3c1e2b-…`. Each chunk is 1 header byte (bit 7 = last, low bits: 1 = handshake,
  2 = frame) plus payload. A whole chunk is at most min(MTU − 3, 512) bytes, because Bluetooth caps
  an attribute value at 512 bytes. One GATT operation is in flight at a time, and a send the stack
  rejects is logged and drops the link instead of being retried silently.
- **Speed:** writes go without ATT responses (Android 10+), so several packets fit in one
  connection event. While data flows, the central requests the short connection interval
  (`CONNECTION_PRIORITY_HIGH`), and goes back to balanced after 20 s idle. Own and newest messages
  are offered first. An overdue `ACK` isn't resent while frames are still queued on the link,
  because the link delivers in order or dies. Resending would only pile duplicates onto a slow
  queue.
- **Timing in the log (`DEBUG`):** `sent N B … in K chunk(s): X ms on air, Y ms queued` and
  `received N B … over X ms` for each message-sized frame. Each receipt line ends with
  `ACK X s after first send, N send(s)`.
- **Handshake:** each side sends `deviceId(8) ‖ nonce(16)`. The link token is
  `SHA-256("offline-connect/ble-token/v1" ‖ central nonce ‖ peripheral nonce)`. `HELLO` signs it,
  so key ownership is proven per link.
- **Crowds:** there are at most **4 simultaneous links**. When a phone is full and someone new is
  heard, it drops the link that has been idle longest (more than 30 s with nothing in flight).
  That peer gets a 3-minute cooldown, so a phone in a crowd keeps meeting new people.
- **Dead links:** a link with no traffic for 8 s gets a `PING`, which the peer answers with `PONG`.
  A link silent for 25 s is dropped. If a peer relinks while our old link to it has gone quiet,
  the old link is replaced. Unacknowledged messages stay queued and go out on the next link.
- **Debug tail:** every message card shows the link for each hop. `← in · …` shows how the message
  arrived. `→ Name · …` shows each handoff, recorded when the `ACK` came back. For example
  `BLE long range · LE Coded (S8 requested)`, or `LE 1M` if a link fell back. The same `[via …]` tail is on
  the OFFER, STORE and ACK log lines. Android reports Coded vs 1M/2M, but not S8 vs S2.
- The service is `connectedDevice|location`, because BLE scanning uses the location permission.
  It holds a partial wake lock while networking is on. Bluetooth coming back on restarts the
  beacon and the GATT server.

## Testing with two or three phones

1. Install the same APK on every phone, enter a name and tap **Start networking**. Allow
   everything; for location choose **While using the app**.
2. Within seconds the phones link (`Linked: …`) and learn each other's names.
3. **Public:** send to *Everyone nearby*. The text appears in every phone's Inbox, including
   phones that only got it through a relay.
4. **Private through a stranger:**
   1. Let A and C meet once, or wait until their announcements have spread.
   2. Separate them, then send from A to C while A is linked only to B.
   3. Bring B to C. The message arrives on C. B's Relay tab shows it as *encrypted*.

## Measuring range

Every phone hears the others' beacons, so the Range tab can show the median RSSI of the last 7
samples (8 s) for each phone. There are two beacons: the Coded PHY one used for linking, and a
normal 1M one used only for comparison.

1. **Calibrate.** Hold two phones 1 m apart and wait about 10 s, then tap
   **Calibrate: phones 1 m apart**. The phone stores the reading as its 1 m reference. The
   default is −59 dBm. Calibrate on each phone, because phones differ.
2. **Walk.** Walk apart. At each stop, type the distance and tap **Mark**. Every reading is
   logged as a `RANGE` event, with RSSI, estimated distance and link state.
3. **Export.** **Share log** in Diag exports the readings for a spreadsheet.

How to read the numbers:

- **Bars:** at least −60 dBm is 4 bars, −70 is 3, −80 is 2, −90 is 1, and anything weaker is 0.
  A reading older than 10 s is greyed out, and that usually means it's out of range.
- **Distance:** a log-distance estimate with a path-loss exponent of 2.2. Treat it as a
  rough guide only. Bodies, walls and how the phone is held can change it 2–3×.
- **Normal 1M vs Long range (Coded):** each card shows both. The interesting spot is where 1M is
  **lost** but Coded is still heard. Coded hears about 8–12 dB weaker signals. Messages travel
  over Coded, so the real test of range is whether they still arrive. Use **Mark** to record
  where they stop.

## Known limits

- **The open network is open.** Anyone can send public messages, and names can be spoofed (only
  the ID can't). Verified emergency services would need signed authority keys. That's on the
  roadmap in [mesh_limitations.md](../../mesh_limitations.md).
- **Links are not encrypted on the radio.** Content is still safe:
  `DATA` is signed and private bodies are sealed. But someone relaying the radio traffic could
  drop messages or forge an `ACK` or `PONG`. The fix is to key a per-link MAC from `HELLO`.
- **Both phones need LE Coded PHY.** Most Bluetooth 5 phones have it, but not all. There is no
  fallback to normal BLE.
- Coded S8 runs at 125 kbps: fine for 1 KiB messages, slow for anything bigger.
- **Relays still see metadata:** who sends to whom, and when.
- The private key is a file in app-private storage. It is not in the hardware keystore.
- Some vendors' battery managers may still kill the service. **Battery settings** in Diag opens
  the screen to exempt the app.
