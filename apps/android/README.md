# Offline Connect: Android app

An **open** offline mesh for people who happen to be near each other, for example in a city during
an outage. There is no account, no group and no enrollment. Anyone who runs the app is a peer.
Phones find and link to each other over **Bluetooth LE Coded PHY** (Bluetooth 5 "long range",
S8 coding), using our own transport. They carry messages hop by hop (store-and-forward), so a
message reaches people who are never in range of the sender. The mesh uses Bluetooth only.
Airplane mode with Bluetooth on is enough for messaging and for the client and intermediate
phones in an internet relay.

> The original [demo spec](../../demo-implementation.md) describes the closed-group prototype.
> The current app uses open enrollment, BLE Coded PHY, and protocol version 3.

## Build

```sh
rustup target add aarch64-linux-android armv7-linux-androideabi i686-linux-android x86_64-linux-android
./gradlew assembleDebug testDebugUnitTest   # APK: app/build/outputs/apk/debug/app-debug.apk
cargo test --locked --manifest-path native/gateway/Cargo.toml --target-dir build/gateway-host
```

- AGP 9.5 with built-in Kotlin, Kotlin 2.4 and Jetpack Compose. No Google Play services are needed.
- `compileSdk 37`, `targetSdk 36`, `minSdk 26`. Crypto uses only the platform JCA, with no extra
  libraries.
- To assemble the APK, install stable Rust with Cargo on PATH and Android NDK
  `27.3.13750724` in the same Android SDK that Gradle uses. Gradle builds the gateway for
  arm64, ARMv7, x86, and x86-64.
- JVM tests cover signatures, encryption, link authentication, and live packet routing. Rust
  tests exercise the gateway's TCP and UDP forwarding against local sockets.

Install the same APK on each phone. Version 3 peers require version 3 on both ends of a link.
An APK upgrade preserves existing identities and saved messages. On first launch the app asks
for a display name.

## Transmission diagnostics

Install version 0.6.6 or newer on each phone in the diagnostics test. Open
**Settings → Transmission diagnostics** to run pings on the app's mesh.

1. Enable automatic date and time on both phones before going offline. Set a display name
   and tap **Start diagnostic pings**. Grant the requested Bluetooth and
   location permissions.
2. The test sends an authenticated direct ping to each linked phone every second, even while
   earlier pings are waiting for receipts. Use **Start networking only** on the other phone for
   a single-direction test, or **Start diagnostic pings** on both. After **Stop diagnostic pings**,
   the phone still answers incoming pings. The foreground service continues with the screen locked.
3. Use **Signal and distance** to mark measured distances as you walk apart, including the first
   point where neither beacon is heard. Watch the confirmed and unconfirmed counts. Walk
   back toward the other phone to observe reconnection and transmission recovery.
4. The app saves ping results and start/stop events automatically. Tap **Export log** next to
   the ping button to save a text file on each phone. Match records by probe ID. Each disconnect
   records the duration and confirmation counts for that link. Live counters restart on reconnect.

The sender records UTC when it submits a probe to the BLE transport. The receiver records
UTC after the final chunk and returns that timestamp. The confirmed record displays both
timestamps and a round-trip time measured with the sender's monotonic clock. The one-way
estimate includes any difference between the phones' clocks. A timestamp outside the
send-to-receipt window is logged as a clock mismatch. An outstanding probe is marked
unconfirmed after six seconds without a receipt, or when the link ends. A full BLE send queue
produces a skipped-ping entry. Compare both logs to tell whether a probe reached the peer without
a receipt returning.

Probes use the same chunked GATT transport as chat. Android confirms **LE Coded** in both
directions and exposes **S8** as the requested coding preference. Its PHY callback does
not report the actual S2/S8 coding on air. The **1M** signal is the comparison beacon.

## Screens

- **Chat.** Share hazards and requests for help in **Nearby updates**, or tap **New chat** to pick a person.
  Private threads combine sent and received messages and show the current handoff status. Use
  **Emergency text** in the bottom-right corner to queue a one-way test SMS. The app uses your
  saved destination and display name, captures a location fix, and picks an available relay.
- **Map.** Opens **Nearby updates** for sharing hazards while map reports are unavailable.
- **Settings.** Edit the display name, start or stop the mesh, and manage Android permissions
  and battery settings. Expand **Diagnostics** for link status, signal testing, and **Export log**.
  Open **Transmission diagnostics** for continuous pings, timing, and range markers. Debug builds
  show **Suppress next ACK** for testing interrupted handoffs.
- **Mesh internet.** Share a validated internet connection with one selected mesh peer, or
  accept a gateway's invitation and start the Android VPN.

## Code map

| Concern | Where |
| --- | --- |
| Protocol engine: tie-breaker, backoff, link cap and rotation, liveness, forwarding | [`mesh/MeshEngine.kt`](app/src/main/java/dev/offlineconnect/mesh/MeshEngine.kt) |
| BLE Coded PHY transport: GATT links, chunking, link handshake | [`mesh/CodedLink.kt`](app/src/main/java/dev/offlineconnect/mesh/CodedLink.kt) |
| Foreground service (`connectedDevice\|location`), notification, survives Recents removal | [`mesh/MeshService.kt`](app/src/main/java/dev/offlineconnect/mesh/MeshService.kt) |
| Self-generated identity (key pair + name) | [`identity/Identity.kt`](app/src/main/java/dev/offlineconnect/identity/Identity.kt) |
| ECDSA, ECIES (ECDH + HKDF + AES-GCM), device IDs | [`crypto/Crypto.kt`](app/src/main/java/dev/offlineconnect/crypto/Crypto.kt) |
| Frames and session authentication, protocol version 3 | [`proto/Frames.kt`](app/src/main/java/dev/offlineconnect/proto/Frames.kt), [`proto/HelloAuth.kt`](app/src/main/java/dev/offlineconnect/proto/HelloAuth.kt), [`proto/ControlSession.kt`](app/src/main/java/dev/offlineconnect/proto/ControlSession.kt) |
| Durable queue, receipts, rate limit, pruning | [`data/MessageStore.kt`](app/src/main/java/dev/offlineconnect/data/MessageStore.kt) |
| Known people (replaces the roster) | [`data/People.kt`](app/src/main/java/dev/offlineconnect/data/People.kt) |
| Beacons (discovery and RSSI) and signal diagnostics | [`mesh/Proximity.kt`](app/src/main/java/dev/offlineconnect/mesh/Proximity.kt), [`ui/SettingsScreen.kt`](app/src/main/java/dev/offlineconnect/ui/SettingsScreen.kt) |
| Diagnostics log | [`data/EventLog.kt`](app/src/main/java/dev/offlineconnect/data/EventLog.kt) |
| Mesh internet | [`internet/`](app/src/main/java/dev/offlineconnect/internet), [`native/gateway/`](native/gateway) |

## Identity and trust

- On first launch the phone generates a P-256 key pair. The **device ID** is the first 8 bytes of
  SHA-256 over the public key, in hex. That makes it self-certifying: nobody can use an ID without
  its private key.
- Names are free text and not unique. The UI always shows `Name · 3fa2c1`, the name plus the
  first 6 characters of the ID.
- **HELLO** signs the version, link token, device ID, name, ephemeral public key, and link
  direction. Each peer verifies the signature before deriving directional HMAC keys with
  ECDH and HKDF. `ACK`, `BUSY`, `PING`, and `PONG` carry a per-direction counter and a MAC.
- Every **DATA** frame is signed by its author over all of its fields. Each relay verifies the
  signature and that the sender ID matches the key, so messages can't be forged or edited in
  transit.

## Message kinds

| Kind | Recipient | Body | Who can read it |
| --- | --- | --- | --- |
| `BROADCAST` | `*` | text | everyone it reaches |
| `DIRECT` | device ID | ECIES ciphertext: an ephemeral ECDH key, HKDF-SHA-256 and AES-256-GCM, with the message header as associated data | only the recipient |
| `ANNOUNCE` | `*` | display name | everyone. It lets people message you after it spreads. Sent at start and every 6 h |
| `INTERNET_INVITE` | selected client | sealed live gateway session | only the client |
| `INTERNET_PACKET` | client or gateway | sealed session ID and IPv4 packet | only the endpoint |

```json
{"v":3,"type":"HELLO","deviceId":"e5335a01b90460b5","publicKey":"<b64>","name":"Martin","ephemeralKey":"<b64>","signature":"<b64>"}
{"v":3,"type":"DATA","messageId":"<uuid>","kind":"DIRECT","senderId":"…","senderKey":"<b64>","recipientId":"…","expiresAt":1765372800000,"body":"<b64>","signature":"<b64>"}
{"v":3,"type":"ACK","messageId":"<uuid>","counter":1,"tag":"<b64>"}
{"v":3,"type":"BUSY","messageId":"<uuid>","counter":2,"tag":"<b64>"}
{"v":3,"type":"PING","counter":3,"tag":"<b64>"}
{"v":3,"type":"PONG","counter":4,"tag":"<b64>"}
```

## Forwarding rules

These are the same rules as in the spec, applied to everyone.

1. **Queue.** A message is committed to SQLite before it shows **Queued**. Limits: 1 KiB of text
   and a 24 h expiry.
2. **Offer.** Each peer has a four-message send window. Direct delivery to that peer goes first.
   A receipt frees a slot, and waiting for a retry frees the slot until the next attempt. The
   sender skips the author, the peer that supplied the copy, and peers that have acknowledged it.
3. **Store and acknowledge.** The message ID is the primary key. `ACK` is sent only after the
   commit. A repeat copy gets another `ACK` and the existing row is kept. These are rejected
   without an `ACK`: bad signatures, expired messages, conflicting contents, and undecryptable
   private messages addressed here.
4. **Retry** with backoff while a link is up, and again after reconnecting. Receipts count only
   for messages sent on that authenticated link.
5. **Storage limits.** The relay keeps acknowledged messages through expiry. A full relay
   sends `BUSY`, which temporarily pauses offers that require the peer to carry them. Messages
   addressed directly to the peer can still go through.
   - at most 60 new messages per sender per hour;
   - up to 1000 unexpired carried messages and 1000 unexpired received broadcasts;
   - 24 h expiry.

## Transport: BLE Coded PHY

The only transport is [`mesh/CodedLink.kt`](app/src/main/java/dev/offlineconnect/mesh/CodedLink.kt).
It carries the frames above. Both phones need a Bluetooth
chip with LE Coded PHY. The **Mesh connection** section in Settings shows the current radio state. A phone without Coded PHY
can't link at all.

- **Discovery:** each phone sends a connectable extended-advertising beacon on Coded PHY (S8). It
  carries service data `7f3c1e2a-…` with the 8-byte device ID. Scanning runs in low-latency mode
  while networking is on. The ID in the beacon is only a hint.
- **Who connects:** the **lower ID initiates**, and the higher one falls back after 10 s in case
  the beacon is only heard one way. Each phone prefers the strongest fresh beacon and abandons
  stalled connection attempts so another peer can take a turn. Retry backoff applies per peer.
- **Link.** Both sides request Coded S8 and wait for Android to report Coded PHY in both
  directions. A later change away from Coded closes the link. The central writes to
  RX `7f3c1e2c-…` with ATT responses. The peripheral sends confirmed indications on
  TX `7f3c1e2d-…` when subscribed in indication mode, and notifications for older peers.
  Both are in
  service `7f3c1e2b-…`. Each chunk is 1 header byte (bit 7 = last, low bits: 1 = handshake,
  2 = frame) plus payload. A whole chunk is at most min(MTU − 3, 512) bytes, because Bluetooth caps
  an attribute value at 512 bytes. One GATT operation is in flight at a time, and a send the stack
  rejects is logged and drops the link instead of being retried silently.
- **Scheduling.** While data flows, the central requests the short connection interval
  (`CONNECTION_PRIORITY_HIGH`), and goes back to balanced after 20 s idle. A queued data frame
  gets a turn after at most two control frames. Verified links also check for pending messages
  every five seconds when there have been no other offers. The protocol ACK timer starts when the
  final data chunk completes.
- **Timing in the log (`DEBUG`):** `sent N B … in K chunk(s): X ms on air, Y ms queued` and
  `received N B … over X ms` for each message-sized frame. Each receipt line ends with
  `ACK X s after first send, N send(s)`.
- **Handshake:** each side sends `deviceId(8) ‖ nonce(16)`. The link token is
  `SHA-256("offline-connect/ble-token/v1" ‖ central nonce ‖ peripheral nonce)`. `HELLO` signs it,
  so key ownership is proven per link.
- **Crowds:** there are at most **4 simultaneous links**. When a phone is full and someone new is
  heard, it drops the link that has been idle longest (more than 30 s with nothing in flight).
  That peer gets a 3-minute cooldown, so a phone in a crowd keeps meeting new people.
- **Dead links:** a link with no traffic for 5 s gets a `PING`, which the peer answers with `PONG`.
  A link silent for 15 s is dropped. Three completed attempts of a message without any delivery
  receipt or accepted busy response since its first attempt also refresh the link, even while
  inbound traffic is arriving. If a peripheral disappears during a notification, the server
  releases its send slot for the next peer. Repeated notification stalls trigger a fresh GATT
  server registration while existing outbound links keep running. Discovery rearms the Coded
  beacon on link changes and refreshes scanning after a drop. Unacknowledged messages stay queued
  for the next encounter.
- **Debug tail:** every message card shows the link for each hop. `← in · …` shows how the message
  arrived. `→ Name · …` shows each handoff, recorded when the `ACK` came back. For example
  `BLE long range · LE Coded (S8 requested)`. The same `[via …]` tail is on the OFFER, STORE and
  ACK log lines. The PHY callback identifies Coded. The S8 suffix records the preference.
- The service is `connectedDevice|location`, because BLE scanning uses the location permission.
  It holds a partial wake lock while networking is on. Bluetooth coming back on restarts the
  beacon and the GATT server.

## Testing with two or three phones

1. Install the same APK on every phone, enter a name and switch on **Offline mesh** in Settings. Allow
   everything; for location choose **While using the app**.
2. Within seconds the phones link (`Linked: …`) and learn each other's names.
3. **Public:** send a text in **Nearby updates**. The text appears in that chat on each phone, including
   phones that only got it through a relay.
4. **Private through a stranger:**
   1. Let A and C meet once, or wait until their announcements have spread.
   2. Separate them, then send from A to C while A is linked only to B.
   3. Bring B to C. The text appears in C’s private chat with A. Reply from that chat while A
      and C remain out of direct range. Verify the reply reaches A and check both handoffs for
      each message in the diagnostics logs.
5. **Delayed delivery.** Repeat five times with a different text each time and rotate which phone
   relays. Keep B locked with its app dismissed from Recents before A hands off, then end the A–B
   link before bringing C into reach. Verify both handoffs for the same message ID report Coded
   PHY and C displays one copy.
6. **Recovery.** In a separate run, use C's debug control to suppress the ACK and disconnect
   after saving the message. Verify B retries on reconnect and C displays one copy. Repeat the
   delayed run with Bluetooth turned off and back on while B stays locked.
7. **Self-healing.** Link three phones. Keep A and B within mutual Coded PHY range while C moves
   out of range during a transfer. Once C is gone, send a private message each way between A and
   B. Verify both arrive while C remains out of range. Repeat with A and B discovering each other
   after C has left. Export the diagnostics on both remaining phones if they fail to reconnect.

### Test emergency SMS

1. Install 0.6.10 or newer across the mesh and start the mesh on A, B, and C. On A, open
   **Settings → Emergency test number** and save a regular test number in international format.
2. On C, select an active SIM as Android's default for SMS. Turn on **Settings → Relay test SMS**
   and grant Android's SMS and phone permissions. C advertises availability on the mesh while
   its SMS SIM has cellular service.
3. Keep A and C outside direct BLE range with B linked to both. On A, tap **Emergency text** once.
   The request waits for an available relay and keeps its original 15-minute expiry. The app
   tries to get a location fix for 12 seconds and uses **Unavailable** if it cannot get one.
4. Verify the destination receives one message beginning with `TEST SOS`, with A's name and
   location when available. It comes from C's SIM. A shows **Test SMS sent** when C's Android
   SMS service confirms the send and the confirmation returns through the mesh.

The sender prefers the strongest fresh Coded PHY signal from a nearby relay. It uses a relay
learned through the mesh when one is unavailable directly. After choosing, it encrypts the
request for that relay so another phone cannot also send it. A relay retries explicit
no-service failures during the request window.

### Test mesh internet

1. Install 0.7.0 or newer on the client A, intermediate phone B, and gateway C. Enable automatic
   time and start the mesh on all three. Keep Wi-Fi or mobile data on at C and turn both off on
   A and B. Keep Bluetooth enabled.
2. Keep A and C outside direct BLE range, with B linked to both. On C, open
   **Settings → Mesh internet → Share this phone’s internet** and choose A by its device ID.
3. On A, tap **Connect through** C and approve the Android VPN prompt. Load a small HTTPS page
   from a browser. Try a fresh URL or private tab to rule out cache hits. Send a chat message
   in each direction during the transfer and verify that both receive a handoff receipt.
4. On C, tap **Stop sharing**. Upstream sockets close, and A's VPN disconnects when the last
   invitation expires within 30 seconds. Repeat with B leaving range while a page is loading.
5. To retest the queued-reply issue separately, send short and 1 KiB private messages in both
   directions across a direct link after reconnecting. Export a log on **each** phone if a
   message remains queued. Match the message ID against the recipient's STORE entry and
   the sender's ACK entry.

The client uses an IPv4 VPN. The gateway supports public IPv4 TCP and UDP through its validated
Wi-Fi or mobile connection. It uses the owner's data plan and public IP address. IPv6, ping, and
private-network access are outside the tunnel's scope. Both mesh legs must be up at the same time.
The relay keeps live packets in bounded memory queues and gives chat and control frames priority.
The two endpoints encrypt the packet contents on the mesh. The gateway opens the upstream sockets,
and HTTPS still provides encryption between the browser and the website.

## Measuring range

Open **Settings → Diagnostics → Signal test** to see the median RSSI of the last 7
samples (8 s) for each phone. There are two beacons: the Coded PHY one used for linking, and a
normal 1M one used only for comparison.

1. **Calibrate.** Hold two phones 1 m apart and wait about 10 s, then tap
   **Calibrate at 1 m**. The phone stores the reading as its 1 m reference. The
   default is −59 dBm. Calibrate on each phone, because phones differ.
2. **Walk.** Walk apart. At each stop, type the distance and tap **Mark**. Every reading is
   logged as a `RANGE` event, with RSSI, estimated distance and link state.
3. **Export.** **Export log** in Diagnostics saves the full log.

How to read the numbers:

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
- **Radio visibility.** Broadcasts and routing metadata are visible on the radio. `DATA` is
  signed, private bodies are sealed, and control frames are authenticated per link.
- **Both phones need LE Coded PHY.** Most Bluetooth 5 phones have it, but not all. There is no
  fallback to normal BLE.
- Coded S8 runs at 125 kbps: fine for 1 KiB messages, slow for anything bigger.
- **Relays still see metadata:** who sends to whom, and when.
- The private key is a file in app-private storage. It is not in the hardware keystore.
- Some vendors' battery managers may still kill the service. **Battery settings** in Settings opens
  the screen to exempt the app.
