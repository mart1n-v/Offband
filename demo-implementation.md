# Offline Connect — First Android protocol demo

> This is the original closed-group plan. The [current Android implementation and phone tests](apps/android/README.md) use the open BLE Coded PHY protocol.

## Goal

Prove on three physical Android phones that a text can reach its intended recipient through an intermediate phone, even when the two handoffs happen at different times. Repeat the delivery and recover from an interrupted handoff without showing duplicate messages. The phones use their built-in radios with cellular service and internet access disabled.

Install the same APK on all three phones. Every phone can send, receive, and relay in the same session. Once networking starts, the phones discover and connect to trusted peers automatically. The relay continues working with its screen locked and its app dismissed from Recents. The letters A, B, and C in the test procedure identify the phones for that run.

## Android app

- **Peer transport.** Use Google Play services Nearby Connections with `P2P_CLUSTER`, a shared service ID, and byte payloads. Each phone advertises and discovers. Use the advertised device ID as a connection hint and a deterministic tie-breaker so both phones do not initiate the same connection. Trust the ID only after authentication. Retry failed connections with backoff and resume discovery when local radios become available again. [Nearby Connections strategies](https://developers.google.com/nearby/connections/strategies) · [Advertising and discovery](https://developers.google.com/nearby/connections/android/discover-devices) · [Byte payloads](https://developers.google.com/nearby/connections/android/exchange-data#bytes)
- **Service lifecycle.** Request the permissions required by each phone's Android version and start an Android foreground service from the visible app. The service owns discovery, connections, and forwarding. Show an ongoing notification while networking is active. Closing the activity or removing it from Recents leaves the service active. Android **Force stop** ends networking. On the next start, reload the saved queue and resume pending handoffs. [Nearby setup and permissions](https://developers.google.com/nearby/connections/android/get-started) · [Android background Bluetooth guidance](https://developer.android.com/develop/connectivity/bluetooth/ble/background) · [Android service lifecycle](https://developer.android.com/guide/topics/manifest/service-element#stop) · [Android Force stop behavior](https://developer.android.com/about/versions/15/behavior-changes-all#stopped-state)
- **One-time enrollment.** Provision each phone offline with its stable device ID, a roster of device IDs and display names, and the same randomly generated demo group secret. Keep the secret in app-private storage and out of source control. The roster makes an offline recipient selectable. After enrollment, encounters require no pairing prompts. Keep enrollment independent of message forwarding so a later version can automate joining the network.

## Wire protocol and storage

Encode frames as UTF-8 JSON with protocol version `1` and send them in Nearby byte payloads. Encode expiry as Unix epoch milliseconds. Use app-assigned device IDs for routing and receipts. Nearby endpoint IDs identify live connections.

| Frame | Fields | Receiver action |
| --- | --- | --- |
| `HELLO` | Version, device ID, authentication proof | Verify group membership and bind the connection to the roster entry. |
| `DATA` | Version, message ID, sender ID, recipient ID, expiry, text | Validate and durably store the message. Display it in the inbox if addressed to this phone. |
| `ACK` | Version, message ID | Record that the authenticated peer has saved this message. |

Use the Nearby raw authentication token to bind each `HELLO` proof to its connection. Compute HMAC-SHA-256 with the demo group secret over a canonical encoding of the protocol version, token, claimed device ID, and connection direction. Verify the roster entry, expected remote direction, and proof before sending or accepting message frames. Close the connection if verification fails. The shared secret establishes group membership. Use sample text for the demo because trusted relays store the message body. [Nearby authentication token](https://developers.google.com/android/reference/com/google/android/gms/nearby/connection/ConnectionInfo#getRawAuthenticationToken())

Use SQLite for messages and per-peer receipts. Apply these rules on every phone.

1. **Queue.** When the user sends a text, generate a UUID and commit the message to local storage before showing **Queued**. Use a 1 KiB UTF-8 text limit and a 24-hour forwarding expiry for the demo.
2. **Offer.** On an authenticated encounter, send pending, unexpired messages for which that peer has no recorded receipt. Offer newly queued messages to peers that are already connected. A text addressed to this phone stays in its inbox.
3. **Store and acknowledge.** Use the message ID as a unique key. Send `ACK` after the database commit succeeds. On receipt of a repeat copy with identical contents, acknowledge it again and keep the existing row. Reject expired frames and conflicting contents for an existing ID.
4. **Retry.** Keep unacknowledged messages eligible for resend. Retry with backoff while a link remains active and resume on reconnect without user input. Persist a receipt only for a matching message sent to that authenticated peer. Preserve the message until expiry so other peers can still carry it.
5. **Show progress.** Change the sender's status to **Handed off** after the first peer receipt is saved. The recipient's inbox is the evidence of final delivery. Expiry ends forwarding and preserves received inbox entries.

## Build sequence

1. **Prove the Android transport.** Install a minimal build on two of the test phones. Start networking offline, dismiss and lock one phone, then bring the other into range. Verify the locked phone discovers or accepts the new peer and can exchange bytes. Check permissions and service state on all three phones before building on this path.
2. **Connect interchangeable peers.** Add enrollment, connection authentication, automatic discovery, and reconnects. Verify that every enrolled phone can encounter the other two without a pairing prompt.
3. **Prove the delayed handoff.** Add the durable queue, wire frames, retries, and deduplication. Use the same code on each device and complete the first A → B → C delivery across separate encounters.
4. **Add the demo controls.** Provide a recipient picker, short-text composer, inbox, and queue status. Add a diagnostics view with timestamped connection, store, retry, and acknowledgement events. Show peer IDs on connection events and both message and peer IDs on handoff events. Add a debug-build control on the receiver to suppress the first acknowledgement for the next new text addressed to it, then disconnect immediately after the database commit.
5. **Package the debug APK.** Install the same build on all three phones and run the acceptance procedure below.

## Acceptance test on three phones

### Setup

1. Install the same debug APK on all three phones. Enroll each phone and grant its required permissions.
2. Enable airplane mode on all three, then manually enable Bluetooth and Wi-Fi. Verify none is associated with a Wi-Fi access point or hotspot. Start networking and verify each phone shows the network service as active. [Android airplane mode settings](https://support.google.com/pixelphone/answer/12639358)

### Delayed delivery and repeatability

Use physical separation to control the encounters. In a small test space, leave B's radios on and control A and C by switching their Bluetooth and Wi-Fi off and back on. Keep all three networking services started.

1. Set up the run with all three phones isolated and confirm there are no active peer links. On B, dismiss the app from Recents, lock the screen, and then bring A and B into contact while C stays isolated. Leave B locked until delivery completes.
2. On A, send a unique text to C. Wait for A to show **Handed off**. This confirms B saved the message while C was isolated.
3. Separate A and B, then bring B and C into contact. If you are switching radios, switch off A's Bluetooth and Wi-Fi and wait for the A–B link to drop before turning C's radios back on.
4. Confirm C shows the exact text once. Check the diagnostics after delivery. The same message ID must appear for the A → B and B → C handoffs, the A–B link must end before the B–C link begins, and the logs must show zero A–C connections during the run.
5. Complete **five consecutive successful runs** with distinct texts. Rotate the phones through sender, relay, and recipient positions so each phone performs all three functions. Keep the enrollment and app settings the same.

### Interrupted handoff

1. In a separate run, arm C's debug control before B connects. Run the delayed handoff so C saves the text, suppresses its acknowledgement, and disconnects.
2. Let the phones reconnect automatically. Verify B retries the same message ID, C acknowledges the second copy, and C's inbox still shows exactly one entry for that ID. Keep B's UI closed throughout the run.
3. Record the phone models, Android versions, message IDs, and pass or fail results. The demo passes when all five delayed runs and the interruption run meet their criteria.
