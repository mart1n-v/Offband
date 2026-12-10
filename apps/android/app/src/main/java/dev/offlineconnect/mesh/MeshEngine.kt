package dev.offlineconnect.mesh

import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import dev.offlineconnect.BuildConfig
import dev.offlineconnect.Settings
import dev.offlineconnect.crypto.Crypto
import dev.offlineconnect.data.Changes
import dev.offlineconnect.data.EventCategory
import dev.offlineconnect.data.EventCategory.ACK
import dev.offlineconnect.data.EventCategory.AUTH
import dev.offlineconnect.data.EventCategory.CONN
import dev.offlineconnect.data.EventCategory.DEBUG
import dev.offlineconnect.data.EventCategory.ERROR
import dev.offlineconnect.data.EventCategory.OFFER
import dev.offlineconnect.data.EventCategory.PROBE
import dev.offlineconnect.data.EventCategory.RADIO
import dev.offlineconnect.data.EventCategory.RETRY
import dev.offlineconnect.data.EventCategory.STORE
import dev.offlineconnect.data.EventLog
import dev.offlineconnect.data.MessageStore
import dev.offlineconnect.data.People
import dev.offlineconnect.data.StoreResult
import dev.offlineconnect.data.StoredMessage
import dev.offlineconnect.identity.Identity
import dev.offlineconnect.proto.Control
import dev.offlineconnect.proto.ControlSession
import dev.offlineconnect.proto.Direction
import dev.offlineconnect.proto.Frame
import dev.offlineconnect.proto.FrameCodec
import dev.offlineconnect.proto.HelloAuth
import dev.offlineconnect.proto.Kind
import dev.offlineconnect.proto.MESSAGE_TTL_MS
import dev.offlineconnect.proto.PROTOCOL_VERSION
import dev.offlineconnect.proto.ProtocolException
import dev.offlineconnect.proto.isValidDeviceId
import java.security.KeyPair
import java.time.Instant
import java.util.Base64
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

data class PeerLinkInfo(
    val endpointId: String,
    val hintId: String,
    val peerId: String?,
    val state: String,
    val since: Long,
    val inFlight: Int,
    /** Transport and PHY, e.g. "BLE long range · LE Coded (S8 requested)". */
    val medium: String = "?",
    val probes: ProbeCounts = ProbeCounts(),
)

data class ProbeCounts(val confirmed: Int = 0, val unconfirmed: Int = 0, val pending: Int = 0)

data class MeshStatus(
    val running: Boolean = false,
    /** This phone's Bluetooth supports LE Coded PHY, so it can link at all. */
    val codedAvailable: Boolean = false,
    /** Device IDs whose Coded PHY beacon was heard in the last 30 s. */
    val inRange: Set<String> = emptySet(),
    val links: List<PeerLinkInfo> = emptyList(),
) {
    val authenticatedPeers: List<String> get() = links.mapNotNull { if (it.state == "VERIFIED") it.peerId else null }
}

/**
 * Owns the store-and-forward protocol over long-range BLE links ([CodedLink], LE Coded PHY).
 *
 * The network is open: any phone running the app is a peer. Identities are self-generated key
 * pairs, the device ID is derived from the public key, and HELLO proves ownership of that key on
 * this link. Every message is signed by its author and verified by every relay.
 *
 * Every piece of mutable state is confined to one HandlerThread; transport callbacks and calls
 * from the UI are re-posted onto it. Device IDs drive routing and receipts; link keys only name
 * live connections. The beacon's device ID is a hint for tie-breaking and is trusted only after
 * the HELLO signature verifies.
 */
class MeshEngine(
    private var identity: Identity,
    private val store: MessageStore,
    private val people: People,
    private val events: EventLog,
    private val settings: Settings,
    private val coded: CodedLink,
    private val codedAvailable: () -> Boolean,
) {
    private enum class LinkState { CONNECTED, VERIFIED }

    private class Outstanding(
        val expiresAt: Long,
        val directToPeer: Boolean,
        var attempts: Int = 0,
        var nextRetryAt: Long? = null,
        var occupyingSlot: Boolean = true,
        val firstSentAt: Long = SystemClock.elapsedRealtime(),
    )

    private data class PendingProbe(val id: String, val sentAtMs: Long, val sentElapsedMs: Long)

    private class Link(val endpointId: String, var hintId: String) {
        var state = LinkState.CONNECTED
        var incoming = false
        var token: ByteArray? = null
        var ephemeralKey: KeyPair? = null
        var controls: ControlSession? = null
        var peerId: String? = null
        var connectedAt = SystemClock.elapsedRealtime()
        var since = connectedAt
        val sent = LinkedHashMap<String, Outstanding>()
        var carryRetryAt = 0L
        /** Last DATA/ACK sent or received; pings don't count, so idle rotation still works. */
        var lastActivity = connectedAt
        /** Last time any bytes arrived from the peer, pings included: proof the link is alive. */
        var lastHeard = connectedAt
        var lastPing = 0L
        val pendingProbes = LinkedHashMap<String, PendingProbe>()
        var probesConfirmed = 0
        var probesUnconfirmed = 0
        val label get() = peerId ?: "$hintId?"
    }

    private class Backoff(var failures: Int = 0, var nextAt: Long = 0)

    private val thread = HandlerThread("mesh-engine").apply { start() }
    private val h = Handler(thread.looper)
    private val selfId = identity.deviceId
    private var lastHousekeeping = 0L
    private var lastStatusLog = 0L
    private var lastTick = 0L
    private var supportsCoded = false

    private val links = HashMap<String, Link>() // link key -> link
    private val backoff = HashMap<String, Backoff>() // hinted device ID -> connect backoff
    private val sightings = HashMap<String, Pair<Long, Long>>() // hint -> (first, last) beacon sighting
    private var running = false
    private var probing = false

    private val _status = MutableStateFlow(MeshStatus())
    val status: StateFlow<MeshStatus> = _status

    // ---------------------------------------------------------------- lifecycle

    fun start() = h.post {
        if (running) return@post
        running = true
        supportsCoded = codedAvailable()
        val pending = store.countPending(selfId, System.currentTimeMillis())
        log(EventCategory.SERVICE, "networking started as ${identity.name} ($selfId); $pending pending message(s) reloaded from storage")
        if (!supportsCoded) {
            log(RADIO, "Coded PHY unavailable; check Bluetooth state and device support")
        }
        housekeeping()
        h.postDelayed(tick, TICK_MS)
        publish()
    }

    fun stop() {
        h.post {
            if (!running) return@post
            running = false
            updateProbeRun(false)
            h.removeCallbacksAndMessages(null)
            links.values.forEach {
                logLinkEnd(it, "networking stopped")
                coded.close(it.endpointId)
            }
            links.clear()
            publish()
            thread.quitSafely()
        }
    }

    /** A new local message was committed; offer it to peers that are already linked. */
    fun onMessageQueued() = h.post { if (running) offerToAll(except = null) }

    /** Publish a new name for this device without interrupting its current connections. */
    fun updateIdentity(updated: Identity) = h.post {
        if (!running || updated.deviceId != selfId || updated.name == identity.name) return@post
        identity = updated
        housekeeping()
    }

    fun onRadioChanged(description: String, enabled: Boolean) = h.post {
        if (!running) return@post
        log(RADIO, "$description ${if (enabled) "on" else "off"}")
        if (enabled) supportsCoded = codedAvailable()
        backoff.clear()
        sightings.clear()
        publish()
    }

    // ---------------------------------------------------------------- connecting

    /**
     * A phone's Coded PHY beacon was heard. One link per peer; the lower ID initiates (the higher
     * one only after [FALLBACK_INITIATE_MS], in case the beacon is heard one way only); the link
     * cap and per-peer backoff apply.
     */
    fun onCodedSighting(hint: String) = h.post {
        if (!running || hint == selfId || !isValidDeviceId(hint)) return@post
        val now = SystemClock.elapsedRealtime()
        val first = sightings[hint]?.takeIf { now - it.second < IN_RANGE_MS }?.first ?: now
        sightings[hint] = first to now
        val backoffMs = (backoff[hint]?.nextAt ?: 0L) - now
        val fallbackMs = FALLBACK_INITIATE_MS - (now - first)
        val skip = when {
            links.values.any { it.peerId == hint || it.hintId == hint } -> return@post
            links.size >= MAX_LINKS -> "link limit reached ($MAX_LINKS)"
            backoffMs > 0 -> "reconnect backoff has ${backoffMs} ms remaining"
            selfId > hint && fallbackMs > 0 -> "lower peer ID gives the other device priority for another ${fallbackMs} ms"
            else -> null
        }
        if (skip != null) {
            events.trace(EventCategory.ROUTING, hint) { "Connection deferred · $skip" }
            return@post
        }
        coded.connect(hint)
    }

    val codedListener = object : CodedLink.Listener {
        override fun onCodedLinkUp(key: String, hint: String, incoming: Boolean, token: ByteArray) {
            h.post { onLinkUp(key, hint, incoming, token) }
        }

        override fun onCodedBytes(key: String, bytes: ByteArray, sequence: Int, receivedAtMs: Long, receivedElapsedMs: Long) {
            h.post { onBytes(key, bytes, sequence, receivedAtMs, receivedElapsedMs) }
        }

        override fun onCodedDataSent(key: String, messageId: String) {
            h.post {
                val out = links[key]?.sent?.get(messageId) ?: return@post
                out.nextRetryAt = SystemClock.elapsedRealtime() + ACK_WAIT_MS
                events.trace(EventCategory.ROUTING, links[key]?.peerId, messageId) {
                    "link=$key waiting up to $ACK_WAIT_MS ms for DATA receipt · attempt=${out.attempts}"
                }
            }
        }

        override fun onCodedLinkDown(key: String, reason: String) {
            h.post {
                val link = links.remove(key) ?: return@post
                sightings.remove(link.peerId ?: link.hintId) // re-arm the tie-breaker window
                logLinkEnd(link, reason)
                publish()
            }
        }

        override fun onCodedConnectFailed(hint: String, reason: String) {
            h.post {
                val delay = recordConnectFailure(hint)
                log(CONN, "link to $hint failed: $reason; retry in ${delay / 1000}s", peerId = hint)
            }
        }

    }

    private fun onLinkUp(key: String, hint: String, incoming: Boolean, token: ByteArray) {
        // The peer relinking while our old link has gone quiet means the old one is dead.
        val now = SystemClock.elapsedRealtime()
        links.values.filter { (it.peerId == hint || it.hintId == hint) && now - it.lastHeard > PING_AFTER_MS }.toList()
            .forEach { disconnect(it, "peer relinked; old link was silent") }
        val reason = when {
            !running -> "networking stopped"
            !isValidDeviceId(hint) -> "invalid device ID hint"
            links.values.any { it.peerId == hint || it.hintId == hint } -> "already linked to $hint"
            links.size >= MAX_LINKS -> "at capacity ($MAX_LINKS links)"
            else -> null
        }
        if (reason != null) {
            log(CONN, "closing new link with $hint: $reason", peerId = hint)
            coded.close(key)
            return
        }
        val link = Link(key, hint).apply {
            this.incoming = incoming
            this.token = token
        }
        links[key] = link
        log(CONN, "link up with $hint (${if (incoming) "incoming" else "outgoing"}, BLE Coded PHY), authenticating · link=$key", peerId = hint)
        sendHello(link)
        publish()
    }

    private fun recordConnectFailure(hint: String): Long {
        val b = backoff.getOrPut(hint) { Backoff() }
        b.failures++
        val delay = backoffDelay(b.failures, CONNECT_RETRY_BASE_MS, CONNECT_RETRY_MAX_MS)
        b.nextAt = SystemClock.elapsedRealtime() + delay
        return delay
    }

    private fun disconnect(link: Link, reason: String) {
        coded.close(link.endpointId)
        if (links[link.endpointId] === link) links.remove(link.endpointId)
        sightings.remove(link.peerId ?: link.hintId)
        logLinkEnd(link, reason)
        publish()
    }

    private fun logLinkEnd(link: Link, reason: String) {
        for (probe in link.pendingProbes.values) logUnconfirmed(link, probe, "link ended: $reason")
        link.pendingProbes.clear()
        val secs = (SystemClock.elapsedRealtime() - link.since) / 1000
        val summary = if (link.peerId == null) "" else {
            " [probes: ${link.probesConfirmed} confirmed, ${link.probesUnconfirmed} unconfirmed]"
        }
        log(CONN, "link ended with ${link.label} after ${secs}s: $reason$summary · link=${link.endpointId}", peerId = link.peerId ?: link.hintId)
    }

    // CodedLink only reports a connection after both directions confirm this PHY.
    private val medium = "BLE long range · ${CodedLink.CODED_PHY_LABEL}"

    // ---------------------------------------------------------------- authentication

    private fun sendHello(link: Link) {
        val token = link.token ?: return
        val ephemeral = Crypto.generateKeyPair()
        link.ephemeralKey = ephemeral
        val signature = HelloAuth.sign(
            identity.privateKey, PROTOCOL_VERSION, token, selfId, identity.name, ephemeral.public.encoded,
            Direction.local(link.incoming),
        )
        val hello = Frame.Hello(selfId, identity.publicKey, identity.name, ephemeral.public.encoded, signature)
        coded.send(link.endpointId, hello)
    }

    private fun onHello(link: Link, hello: Frame.Hello) {
        if (link.state == LinkState.VERIFIED) {
            log(AUTH, "ignoring repeated HELLO", peerId = link.peerId)
            return
        }
        val token = link.token
        val direction = Direction.local(link.incoming)
        val ephemeral = link.ephemeralKey
        val failure = when {
            token == null || ephemeral == null -> "missing local handshake state"
            hello.deviceId == selfId -> "peer claims our own device ID"
            !HelloAuth.verify(hello, PROTOCOL_VERSION, token, direction.opposite()) ->
                "invalid signature (key does not match ID, or wrong token or direction)"
            else -> null
        }
        if (failure != null) {
            log(AUTH, "authentication failed on link ${link.endpointId}: $failure", peerId = hello.deviceId)
            disconnect(link, "authentication failed")
            return
        }
        val controls = try {
            ControlSession.establish(requireNotNull(ephemeral), selfId, hello, requireNotNull(token), direction)
        } catch (e: Exception) {
            disconnect(link, "invalid peer session key")
            return
        }
        // The peer proved its identity on a new link, so it considers any old one gone.
        links.values.filter { it !== link && it.peerId == hello.deviceId }.toList().forEach {
            disconnect(it, "replaced by a new link from the same peer")
        }
        if (hello.deviceId != link.hintId) {
            log(AUTH, "authenticated ID ${hello.deviceId} differs from advertised hint ${link.hintId}", peerId = hello.deviceId)
        }
        link.peerId = hello.deviceId
        link.controls = controls
        link.ephemeralKey = null
        link.token = null
        link.state = LinkState.VERIFIED
        link.lastHeard = SystemClock.elapsedRealtime()
        backoff.remove(link.hintId)
        backoff.remove(hello.deviceId)
        people.met(hello.deviceId, hello.name, Base64.getEncoder().encodeToString(hello.publicKey), System.currentTimeMillis())
        Changes.bump()
        log(AUTH, "authenticated ${hello.name} (${hello.deviceId}) on link ${link.endpointId}", peerId = hello.deviceId)
        publish()
        offer(link)
    }

    // ---------------------------------------------------------------- frames

    private fun onBytes(key: String, bytes: ByteArray, sequence: Int, receivedAtMs: Long, receivedElapsedMs: Long) {
        val link = links[key]
        if (link == null) {
            events.trace(EventCategory.FRAME) { "link=$key rx=$sequence frame ignored after link closed · bytes=${bytes.size}" }
            return
        }
        val frame = try {
            FrameCodec.decode(bytes)
        } catch (e: ProtocolException) {
            log(ERROR, "protocol error from ${link.label}: ${e.message} · link=$key rx=$sequence bytes=${bytes.size}", peerId = link.peerId)
            if (link.state != LinkState.VERIFIED) disconnect(link, "protocol error before authentication")
            return
        }
        events.trace(EventCategory.FRAME, link.peerId ?: link.hintId, frame.messageId) {
            val counter = (frame as? Frame.AuthenticatedControl)?.counter
            "link=$key rx=$sequence decoded ${frame.type} · bytes=${bytes.size} state=${link.state} " +
                "engineQueueMs=${SystemClock.elapsedRealtime() - receivedElapsedMs}" +
                if (counter == null) "" else " counter=$counter"
        }
        if (frame is Frame.Hello) {
            onHello(link, frame)
            return
        }
        if (link.state != LinkState.VERIFIED) {
            log(AUTH, "${frame.type} received before authentication", peerId = link.hintId)
            disconnect(link, "message frame before HELLO")
            return
        }
        when (frame) {
            is Frame.Data -> onData(link, frame)
            is Frame.AuthenticatedControl -> onControl(link, frame, receivedAtMs, receivedElapsedMs)
            is Frame.Hello -> Unit
        }
    }

    private fun onControl(link: Link, frame: Frame.AuthenticatedControl, receivedAtMs: Long, receivedElapsedMs: Long) {
        if (link.controls?.verify(frame) != true) {
            disconnect(link, "invalid or replayed ${frame.type}")
            return
        }
        link.lastHeard = SystemClock.elapsedRealtime()
        when (val control = frame.control) {
            is Control.Ack -> onAck(link, control.messageId)
            is Control.Busy -> onBusy(link, control.messageId)
            Control.Ping -> sendControl(link, Control.Pong)
            Control.Pong -> Unit
            is Control.Probe -> {
                sendControl(link, Control.ProbeReceipt(control.messageId, receivedAtMs))
                val delta = receivedAtMs - control.timestampMs
                log(
                    PROBE, "Received · ${probeTimes(control.timestampMs, receivedAtMs)} · wall delta $delta ms · $medium",
                    link.peerId, control.messageId,
                )
            }
            is Control.ProbeReceipt -> confirmProbe(link, control, receivedElapsedMs)
        }
    }

    private fun tickProbe(link: Link, now: Long) {
        val expired = link.pendingProbes.values.takeWhile { now - it.sentElapsedMs >= PROBE_TIMEOUT_MS }
        for (probe in expired) {
            link.pendingProbes.remove(probe.id)
            logUnconfirmed(link, probe, "no receipt within ${PROBE_TIMEOUT_MS / 1000} s")
        }
        if (!probing) return
        if (coded.queued(link.endpointId) >= MAX_QUEUED_FRAMES_FOR_PROBE) {
            log(PROBE, "Skipped · BLE send queue is busy · $medium", link.peerId)
            return
        }
        val id = UUID.randomUUID().toString()
        val sent = PendingProbe(id, System.currentTimeMillis(), SystemClock.elapsedRealtime())
        link.pendingProbes[id] = sent
        sendControl(link, Control.Probe(id, sent.sentAtMs))
        log(PROBE, "Sent · sent ${Instant.ofEpochMilli(sent.sentAtMs)} · $medium", link.peerId, id)
    }

    private fun confirmProbe(link: Link, receipt: Control.ProbeReceipt, receivedElapsedMs: Long) {
        val sent = link.pendingProbes.remove(receipt.messageId)
        if (sent == null) {
            events.trace(EventCategory.FRAME, link.peerId, receipt.messageId) {
                "link=${link.endpointId} probe receipt without a pending ping · remoteReceivedAt=${Instant.ofEpochMilli(receipt.timestampMs)}"
            }
            return
        }
        val rtt = receivedElapsedMs - sent.sentElapsedMs
        if (rtt >= PROBE_TIMEOUT_MS) {
            logUnconfirmed(link, sent, "receipt arrived after $rtt ms")
            return
        }
        link.probesConfirmed++
        val delta = receipt.timestampMs - sent.sentAtMs
        val oneWay = if (delta in 0..rtt) "one-way estimate $delta ms" else "clock mismatch (wall delta $delta ms)"
        log(PROBE, "Confirmed · ${probeTimes(sent.sentAtMs, receipt.timestampMs)} · $oneWay · RTT $rtt ms · $medium", link.peerId, sent.id)
    }

    private fun logUnconfirmed(link: Link, sent: PendingProbe, reason: String) {
        link.probesUnconfirmed++
        log(PROBE, "Unconfirmed · sent ${Instant.ofEpochMilli(sent.sentAtMs)} · $reason · $medium", link.peerId, sent.id)
    }

    private fun updateProbeRun(enabled: Boolean) {
        if (probing == enabled) return
        probing = enabled
        log(PROBE, if (enabled) "Diagnostic pings started · one per second per peer" else "Diagnostic pings stopped")
    }

    private fun probeTimes(sentAtMs: Long, receivedAtMs: Long): String =
        "sent ${Instant.ofEpochMilli(sentAtMs)} · received ${Instant.ofEpochMilli(receivedAtMs)}"

    private fun onData(link: Link, f: Frame.Data) {
        val peer = link.peerId ?: return
        val now = System.currentTimeMillis()
        val existing = store.get(f.messageId)
        val rejection = when {
            f.expiresAt <= now -> "expired"
            f.expiresAt > now + MESSAGE_TTL_MS + CLOCK_SKEW_MS -> "expiry too far in the future"
            f.senderId == selfId && existing == null -> "claims to be from this phone"
            !f.verify() -> "bad signature or sender key"
            existing == null && store.countFromSenderSince(f.senderId, now - RATE_WINDOW_MS) >= RATE_LIMIT ->
                "sender over rate limit ($RATE_LIMIT per hour)"
            else -> null
        }
        if (rejection != null) {
            log(STORE, "rejected ${f.kind} from $peer: $rejection", peerId = peer, messageId = f.messageId)
            return
        }
        link.lastHeard = SystemClock.elapsedRealtime()
        link.lastActivity = link.lastHeard

        // Only the recipient can read a DIRECT message; broadcasts and announcements are public.
        val plain = when (f.kind) {
            Kind.DIRECT -> if (f.recipientId != selfId || existing != null) null else try {
                String(
                    Crypto.open(
                        identity.privateKey, identity.publicKey, Base64.getDecoder().decode(f.body),
                        Frame.Data.aad(f.messageId, f.senderId, f.recipientId),
                    ),
                    Charsets.UTF_8,
                )
            } catch (e: Exception) {
                log(STORE, "rejected DIRECT from $peer: cannot decrypt (${e.message})", peerId = peer, messageId = f.messageId)
                return
            }
            Kind.BROADCAST, Kind.ANNOUNCE -> f.body
        }

        val result = try {
            store.storeIncoming(f, peer, selfId, plain, now, CARRY_CAP, medium)
        } catch (e: Exception) {
            log(ERROR, "database write failed: ${e.message}", peerId = peer, messageId = f.messageId)
            return
        }
        when (result) {
            is StoreResult.Stored -> {
                if (f.kind == Kind.ANNOUNCE) {
                    people.announced(f.senderId, f.body, f.senderKey, f.expiresAt - MESSAGE_TTL_MS)
                }
                Changes.bump()
                val forMe = f.recipientId == selfId
                log(
                    STORE,
                    when {
                        forMe -> "stored new private message ${f.senderId} -> me from $peer; in inbox"
                        f.kind == Kind.BROADCAST -> "stored new public broadcast from ${f.senderId} via $peer; in inbox and spreading"
                        f.kind == Kind.ANNOUNCE -> "learned ${f.body} (${f.senderId}) via $peer; spreading"
                        else -> "stored new private message ${f.senderId} -> ${f.recipientId} from $peer; carrying (encrypted)"
                    } + " [via $medium]",
                    peerId = peer, messageId = f.messageId,
                )
                if (forMe && BuildConfig.DEBUG && settings.suppressNextAck.value) {
                    settings.setSuppressNextAck(false)
                    log(DEBUG, "suppressing ACK after commit and disconnecting (debug control)", peerId = peer, messageId = f.messageId)
                    disconnect(link, "debug: ACK suppressed")
                    return
                }
                sendAck(link, f.messageId)
                if (!forMe) offerToAll(except = link)
            }
            is StoreResult.Duplicate -> {
                log(STORE, "repeat copy with identical contents from $peer; keeping existing row", peerId = peer, messageId = f.messageId)
                sendAck(link, f.messageId)
            }
            is StoreResult.Conflict -> {
                log(STORE, "rejected DATA from $peer: contents conflict with stored message", peerId = peer, messageId = f.messageId)
            }
            StoreResult.Full -> {
                log(STORE, "relay storage full; asking $peer to retry later", peerId = peer, messageId = f.messageId)
                sendControl(link, Control.Busy(f.messageId))
            }
        }
    }

    private fun sendAck(link: Link, messageId: String) {
        sendControl(link, Control.Ack(messageId))
        log(ACK, "queued ACK to ${link.peerId} [via $medium]", peerId = link.peerId, messageId = messageId)
    }

    private fun onAck(link: Link, messageId: String) {
        val peer = link.peerId ?: return
        // A receipt counts only for a message we actually sent to this authenticated peer.
        val out = link.sent[messageId]
        if (out == null) {
            log(ACK, "ignoring ACK for a message not sent on this link", peerId = peer, messageId = messageId)
            return
        }
        val msg = store.get(messageId)
        if (msg == null) {
            events.trace(EventCategory.ROUTING, peer, messageId) { "ACK matched a send but the local message was removed" }
            link.sent.remove(messageId)
            offer(link)
            return
        }
        val result = try {
            store.addReceipt(messageId, peer, System.currentTimeMillis(), medium)
        } catch (e: Exception) {
            log(ERROR, "could not save receipt: ${e.message}", peerId = peer, messageId = messageId)
            return
        }
        link.lastActivity = link.lastHeard
        link.sent.remove(messageId)
        Changes.bump()
        val detail = buildString {
            append("receipt saved: $peer stored the message")
            if (peer == msg.recipientId) append(" (final recipient)")
            if (result.first && msg.senderId == selfId) append("; status Handed off")
            if (!result.inserted) append(" (receipt already recorded)")
            append(" [via $medium; ACK ${"%.1f".format(java.util.Locale.US, (SystemClock.elapsedRealtime() - out.firstSentAt) / 1000.0)} s after first send, ${out.attempts} send(s)]")
        }
        log(ACK, detail, peerId = peer, messageId = messageId)
        offer(link)
    }

    private fun onBusy(link: Link, messageId: String) {
        val out = link.sent[messageId] ?: return
        if (out.directToPeer) {
            events.trace(EventCategory.ROUTING, link.peerId, messageId) { "Ignored BUSY for a direct delivery to this peer" }
            return
        }
        link.sent.remove(messageId)
        link.lastActivity = link.lastHeard
        link.carryRetryAt = link.lastHeard + CARRY_RETRY_MS
        log(RETRY, "peer storage full; pausing relay offers to ${link.label}", peerId = link.peerId, messageId = messageId)
        offer(link)
    }

    // ---------------------------------------------------------------- offering and retries

    private fun offerToAll(except: Link?) {
        links.values.filter { it !== except && it.state == LinkState.VERIFIED }.forEach { offer(it) }
    }

    /** Fill a small window. Each receipt frees a slot for the next eligible message. */
    private fun offer(link: Link) {
        val peer = link.peerId ?: return
        var slots = SEND_WINDOW - link.sent.values.count { it.occupyingSlot }
        if (slots == 0) return
        val now = SystemClock.elapsedRealtime()
        val wall = System.currentTimeMillis()
        var offset = 0
        while (slots > 0) {
            val pending = store.pendingFor(peer, selfId, wall, OFFER_PAGE_SIZE, offset, link.carryRetryAt != 0L)
            events.trace(EventCategory.ROUTING, peer) {
                "Send window checked · slots=$slots eligible=${pending.size} pageOffset=$offset directOnly=${link.carryRetryAt != 0L}"
            }
            for (msg in pending) {
                val out = link.sent[msg.id]
                if (out != null && (out.occupyingSlot || now < (out.nextRetryAt ?: Long.MAX_VALUE))) continue
                sendData(link, msg)
                if (--slots == 0) return
            }
            if (pending.size < OFFER_PAGE_SIZE) return
            offset += pending.size
        }
    }

    private fun sendData(link: Link, msg: StoredMessage) {
        val out = link.sent.getOrPut(msg.id) { Outstanding(msg.expiresAt, msg.recipientId == link.peerId) }
        out.attempts++
        out.occupyingSlot = true
        out.nextRetryAt = null // the transport starts the ACK timer after the last chunk
        val ahead = coded.queued(link.endpointId)
        link.lastActivity = SystemClock.elapsedRealtime()
        coded.send(link.endpointId, msg.toFrame())
        val route = "${msg.senderId} -> ${msg.recipientId}"
        if (out.attempts == 1) {
            log(OFFER, "handing off message $route to ${link.peerId} [via $medium; ~$ahead frame(s) queued ahead]", peerId = link.peerId, messageId = msg.id)
        } else {
            log(RETRY, "resending message $route to ${link.peerId} (attempt ${out.attempts}, no ACK yet) [via $medium]", peerId = link.peerId, messageId = msg.id)
        }
    }

    private fun sendControl(link: Link, control: Control) {
        val session = link.controls ?: return
        if (control is Control.Ack || control is Control.Busy) link.lastActivity = SystemClock.elapsedRealtime()
        coded.send(link.endpointId, session.protect(control))
    }

    /** Pings idle links and drops any that stay silent, so phones relink once back in range. */
    private fun checkAlive(link: Link, now: Long) {
        val silent = now - link.lastHeard
        if (silent > LINK_DEAD_MS) {
            log(CONN, "no response from ${link.label} for ${silent / 1000}s; link presumed dead", peerId = link.peerId)
            disconnect(link, "peer unresponsive")
        } else if (silent > PING_AFTER_MS && now - link.lastPing > PING_AFTER_MS / 2) {
            link.lastPing = now
            sendControl(link, Control.Ping)
        }
    }

    private val tick = object : Runnable {
        override fun run() {
            if (!running) return
            val now = SystemClock.elapsedRealtime()
            val wall = System.currentTimeMillis()
            val tickGap = now - lastTick
            if (lastTick != 0L && tickGap >= TICK_DELAY_LOG_MS) {
                events.trace(EventCategory.DEVICE) { "Mesh timer ran late · intervalMs=$tickGap expectedMs=$TICK_MS" }
            }
            lastTick = now
            updateProbeRun(settings.sendProbes.value)
            for (link in links.values.toList()) {
                when (link.state) {
                    LinkState.CONNECTED -> if (now - link.connectedAt > HELLO_TIMEOUT_MS) {
                        log(AUTH, "no valid HELLO within ${HELLO_TIMEOUT_MS / 1000}s", peerId = link.hintId)
                        disconnect(link, "authentication timeout")
                    }
                    LinkState.VERIFIED -> {
                        if (link.carryRetryAt != 0L && now >= link.carryRetryAt) {
                            link.carryRetryAt = 0
                            offer(link)
                        }
                        retryOutstanding(link, now, wall)
                        if (links[link.endpointId] === link) checkAlive(link, now)
                        if (links[link.endpointId] === link) tickProbe(link, now)
                    }
                }
            }
            watchdog(now)
            if (now - lastStatusLog >= STATUS_LOG_MS && events.detailedLogging) {
                lastStatusLog = now
                events.trace(EventCategory.DEVICE) {
                    "Mesh status · codedAvailable=$supportsCoded nearby=${sightings.size} linked=${links.size} " +
                        "verified=${links.values.count { it.state == LinkState.VERIFIED }} pendingLocal=${store.countPending(selfId, wall)}"
                }
            }
            publish()
            h.postDelayed(this, TICK_MS)
        }
    }

    private fun watchdog(now: Long) {
        sightings.entries.removeAll { (peer, sighting) ->
            val expired = now - sighting.second > IN_RANGE_MS
            if (expired) events.trace(EventCategory.DISCOVERY, peer) { "Connectable Coded beacon sighting expired" }
            expired
        }
        if (links.values.none { it.state != LinkState.VERIFIED }) rotateIdleLink(now) // let handshakes finish first
        if (now - lastHousekeeping > HOUSEKEEPING_MS) housekeeping()
    }

    /**
     * Only a few simultaneous links are kept. When full and someone unlinked is in range, drop the
     * longest-idle link (nothing in flight) and cool that peer down, so a phone in a crowd keeps
     * meeting new people instead of sticking to its first few.
     */
    private fun rotateIdleLink(now: Long) {
        if (links.size < MAX_LINKS) return
        val linkedIds = links.values.flatMap { listOfNotNull(it.peerId, it.hintId) }.toSet()
        if (sightings.keys.none { it !in linkedIds }) return
        val idle = links.values
            .filter { it.state == LinkState.VERIFIED && it.sent.values.none { out -> out.occupyingSlot } && now - it.lastActivity > IDLE_LINK_MS }
            .minByOrNull { it.lastActivity } ?: return
        val peer = idle.peerId ?: idle.hintId
        backoff.getOrPut(peer) { Backoff() }.nextAt = now + ROTATION_COOLDOWN_MS
        disconnect(idle, "rotating out an idle link to meet others")
    }

    /** Re-announces this phone every few hours and bounds what strangers can make it store. */
    private fun housekeeping() {
        lastHousekeeping = SystemClock.elapsedRealtime()
        val now = System.currentTimeMillis()
        val last = store.latestOwnAnnounce(selfId)
        if (last == null || last.body != identity.name || now - last.storedAt > ANNOUNCE_EVERY_MS) {
            val announce = store.queueAnnounce(identity, now)
            log(OFFER, "announcing ${identity.name} to everyone", messageId = announce.id)
            Changes.bump()
            offerToAll(except = null)
        }
        val pruned = store.prune(selfId, now, CARRY_CAP)
        if (pruned > 0) {
            log(STORE, "pruned $pruned expired message(s)")
            Changes.bump()
        }
    }

    /** A slow receipt frees its slot while the message waits for its next retry. */
    private fun retryOutstanding(link: Link, now: Long, wall: Long) {
        val iterator = link.sent.entries.iterator()
        var needsOffer = false
        while (iterator.hasNext()) {
            val (id, out) = iterator.next()
            if (out.expiresAt <= wall) {
                iterator.remove()
                needsOffer = true
                log(RETRY, "stopped retrying: message expired", peerId = link.peerId, messageId = id)
                continue
            }
            val retryAt = out.nextRetryAt ?: continue
            if (now < retryAt) continue
            if (out.occupyingSlot) {
                out.occupyingSlot = false
                val delay = backoffDelay(out.attempts, ACK_RETRY_BASE_MS, ACK_RETRY_MAX_MS)
                out.nextRetryAt = now + delay
                events.trace(EventCategory.ROUTING, link.peerId, id) {
                    "DATA receipt timed out · attempt=${out.attempts} retryInMs=$delay"
                }
                needsOffer = true
            } else if (link.carryRetryAt == 0L || out.directToPeer) {
                needsOffer = true
            }
        }
        if (needsOffer) offer(link)
    }

    // ---------------------------------------------------------------- helpers

    private fun publish() {
        _status.value = MeshStatus(
            running = running,
            codedAvailable = supportsCoded,
            inRange = sightings.keys.toSet(),
            links = links.values.map {
                PeerLinkInfo(
                    it.endpointId, it.hintId, it.peerId, it.state.name, it.since,
                    it.sent.values.count { out -> out.occupyingSlot }, medium,
                    ProbeCounts(it.probesConfirmed, it.probesUnconfirmed, it.pendingProbes.size),
                )
            }.sortedBy { it.hintId },
        )
    }

    private fun log(category: EventCategory, text: String, peerId: String? = null, messageId: String? = null) =
        events.log(category, text, peerId, messageId)

    companion object {
        private const val TICK_MS = 1_000L
        private const val STATUS_LOG_MS = 15_000L
        private const val TICK_DELAY_LOG_MS = 1_500L
        private const val PROBE_TIMEOUT_MS = 6_000L
        private const val MAX_QUEUED_FRAMES_FOR_PROBE = 4
        private const val HELLO_TIMEOUT_MS = 15_000L
        private const val PING_AFTER_MS = 8_000L
        private const val LINK_DEAD_MS = 25_000L
        private const val FALLBACK_INITIATE_MS = 10_000L
        private const val IN_RANGE_MS = 30_000L
        private const val CONNECT_RETRY_BASE_MS = 2_000L
        private const val CONNECT_RETRY_MAX_MS = 20_000L
        private const val ACK_WAIT_MS = 5_000L
        private const val ACK_RETRY_BASE_MS = 2_000L
        private const val ACK_RETRY_MAX_MS = 60_000L
        private const val CARRY_RETRY_MS = 30_000L
        private const val SEND_WINDOW = 4
        private const val OFFER_PAGE_SIZE = 32
        private const val CLOCK_SKEW_MS = 60 * 60 * 1000L
        private const val MAX_LINKS = 4
        private const val IDLE_LINK_MS = 30_000L
        private const val ROTATION_COOLDOWN_MS = 180_000L
        private const val HOUSEKEEPING_MS = 60_000L
        private const val ANNOUNCE_EVERY_MS = 6 * 60 * 60 * 1000L
        private const val CARRY_CAP = 1000
        private const val RATE_LIMIT = 60
        private const val RATE_WINDOW_MS = 60 * 60 * 1000L

        /** base * 2^(attempt-1), capped, with up to 20% jitter. */
        fun backoffDelay(attempt: Int, baseMs: Long, maxMs: Long): Long {
            val exp = baseMs shl (attempt - 1).coerceIn(0, 16)
            val capped = exp.coerceAtMost(maxMs)
            return capped + (capped * Math.random() * 0.2).toLong()
        }
    }
}
