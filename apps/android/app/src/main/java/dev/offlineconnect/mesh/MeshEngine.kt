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
import dev.offlineconnect.data.EventCategory.RADIO
import dev.offlineconnect.data.EventCategory.RETRY
import dev.offlineconnect.data.EventCategory.STORE
import dev.offlineconnect.data.EventLog
import dev.offlineconnect.data.MessageStore
import dev.offlineconnect.data.People
import dev.offlineconnect.data.StoreResult
import dev.offlineconnect.data.StoredMessage
import dev.offlineconnect.identity.Identity
import dev.offlineconnect.proto.Direction
import dev.offlineconnect.proto.Frame
import dev.offlineconnect.proto.FrameCodec
import dev.offlineconnect.proto.HelloAuth
import dev.offlineconnect.proto.Kind
import dev.offlineconnect.proto.MESSAGE_TTL_MS
import dev.offlineconnect.proto.PROTOCOL_VERSION
import dev.offlineconnect.proto.ProtocolException
import dev.offlineconnect.proto.isValidDeviceId
import java.util.Base64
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
)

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
    private val identity: Identity,
    private val store: MessageStore,
    private val people: People,
    private val events: EventLog,
    private val settings: Settings,
    /** The only transport; null if this phone has no LE Coded PHY. */
    private val coded: CodedLink?,
) {
    private enum class LinkState { CONNECTED, VERIFIED }

    private class Outstanding(var attempts: Int = 0, var nextRetryAt: Long = 0, val firstSentAt: Long = SystemClock.elapsedRealtime())

    private class Link(val endpointId: String, var hintId: String) {
        var state = LinkState.CONNECTED
        var incoming = false
        var token: ByteArray? = null
        var peerId: String? = null
        var connectedAt = SystemClock.elapsedRealtime()
        var since = connectedAt
        val sent = LinkedHashMap<String, Outstanding>()
        /** Last DATA/ACK sent or received; pings don't count, so idle rotation still works. */
        var lastActivity = connectedAt
        /** Last time any bytes arrived from the peer, pings included: proof the link is alive. */
        var lastHeard = connectedAt
        var lastPing = 0L
        /** The PHY CodedLink reports. */
        var phy: String? = null
        val label get() = peerId ?: "$hintId?"
    }

    private class Backoff(var failures: Int = 0, var nextAt: Long = 0)

    private val thread = HandlerThread("mesh-engine").apply { start() }
    private val h = Handler(thread.looper)
    private val selfId = identity.deviceId
    private var lastHousekeeping = 0L

    private val links = HashMap<String, Link>() // link key -> link
    private val backoff = HashMap<String, Backoff>() // hinted device ID -> connect backoff
    private val sightings = HashMap<String, Pair<Long, Long>>() // hint -> (first, last) beacon sighting
    private var running = false

    private val _status = MutableStateFlow(MeshStatus())
    val status: StateFlow<MeshStatus> = _status

    // ---------------------------------------------------------------- lifecycle

    fun start() = h.post {
        if (running) return@post
        running = true
        val pending = store.countPending(selfId, System.currentTimeMillis())
        log(EventCategory.SERVICE, "networking started as ${identity.name} ($selfId); $pending pending message(s) reloaded from storage")
        if (coded == null) {
            log(ERROR, "this phone's Bluetooth has no LE Coded PHY; it cannot link with anyone")
        }
        housekeeping()
        h.postDelayed(tick, TICK_MS)
        publish()
    }

    fun stop() {
        h.post {
            if (!running) return@post
            running = false
            h.removeCallbacksAndMessages(null)
            links.values.forEach {
                logLinkEnd(it, "networking stopped")
                coded?.close(it.endpointId)
            }
            links.clear()
            publish()
            thread.quitSafely()
        }
    }

    /** A new local message was committed; offer it to peers that are already linked. */
    fun onMessageQueued() = h.post { if (running) offerToAll(except = null) }

    fun onRadioChanged(description: String, enabled: Boolean) = h.post {
        if (!running) return@post
        log(RADIO, "$description ${if (enabled) "on" else "off"}")
        // Failures from before the radio change say nothing about reaching peers now.
        if (enabled) backoff.clear()
    }

    // ---------------------------------------------------------------- connecting

    /**
     * A phone's Coded PHY beacon was heard. One link per peer; the lower ID initiates (the higher
     * one only after [FALLBACK_INITIATE_MS], in case the beacon is heard one way only); the link
     * cap and per-peer backoff apply.
     */
    fun onCodedSighting(hint: String) = h.post {
        val transport = coded ?: return@post
        if (!running || hint == selfId || !isValidDeviceId(hint)) return@post
        val now = SystemClock.elapsedRealtime()
        val first = sightings[hint]?.takeIf { now - it.second < IN_RANGE_MS }?.first ?: now
        sightings[hint] = first to now
        if (links.values.any { it.peerId == hint || it.hintId == hint }) return@post
        if (links.size >= MAX_LINKS) return@post // the watchdog rotates idle links to make room
        if (now < (backoff[hint]?.nextAt ?: 0L)) return@post
        if (selfId > hint && now - first < FALLBACK_INITIATE_MS) return@post
        transport.connect(hint)
    }

    val codedListener = object : CodedLink.Listener {
        override fun onCodedLinkUp(key: String, hint: String, incoming: Boolean, token: ByteArray) {
            h.post { onLinkUp(key, hint, incoming, token) }
        }

        override fun onCodedBytes(key: String, bytes: ByteArray) {
            h.post { onBytes(key, bytes) }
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

        override fun onCodedPhy(key: String, phy: String) {
            h.post {
                val link = links[key] ?: return@post
                link.phy = phy
                publish()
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
            coded?.close(key)
            return
        }
        val link = Link(key, hint).apply {
            this.incoming = incoming
            this.token = token
        }
        links[key] = link
        log(CONN, "link up with $hint (${if (incoming) "incoming" else "outgoing"}, BLE Coded PHY), authenticating", peerId = hint)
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
        coded?.close(link.endpointId)
        if (links[link.endpointId] === link) links.remove(link.endpointId)
        sightings.remove(link.peerId ?: link.hintId)
        logLinkEnd(link, reason)
        publish()
    }

    private fun logLinkEnd(link: Link, reason: String) {
        val secs = (SystemClock.elapsedRealtime() - link.since) / 1000
        log(CONN, "link ended with ${link.label} after ${secs}s: $reason", peerId = link.peerId ?: link.hintId)
    }

    /** Transport and PHY of a link; shown on links and as the "via" tail on messages. */
    private fun mediumOf(link: Link) = "BLE long range · ${link.phy ?: "LE Coded (PHY not reported yet)"}"

    // ---------------------------------------------------------------- authentication

    private fun sendHello(link: Link) {
        val token = link.token ?: return
        val signature = HelloAuth.sign(
            identity.privateKey, PROTOCOL_VERSION, token, selfId, identity.name, Direction.local(link.incoming),
        )
        send(link, Frame.Hello(selfId, identity.publicKey, identity.name, signature))
    }

    private fun onHello(link: Link, hello: Frame.Hello) {
        if (link.state == LinkState.VERIFIED) {
            log(AUTH, "ignoring repeated HELLO", peerId = link.peerId)
            return
        }
        val token = link.token
        val expectedRemote = Direction.local(link.incoming).opposite()
        val failure = when {
            token == null -> "missing authentication token"
            hello.deviceId == selfId -> "peer claims our own device ID"
            !HelloAuth.verify(hello, PROTOCOL_VERSION, token, expectedRemote) ->
                "invalid signature (key does not match ID, or wrong token or direction)"
            else -> null
        }
        if (failure != null) {
            log(AUTH, "authentication failed on link ${link.endpointId}: $failure", peerId = hello.deviceId)
            disconnect(link, "authentication failed")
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
        link.state = LinkState.VERIFIED
        backoff.remove(link.hintId)
        backoff.remove(hello.deviceId)
        people.met(hello.deviceId, hello.name, Base64.getEncoder().encodeToString(hello.publicKey), System.currentTimeMillis())
        Changes.bump()
        log(AUTH, "authenticated ${hello.name} (${hello.deviceId}) on link ${link.endpointId}", peerId = hello.deviceId)
        publish()
        offer(link)
    }

    // ---------------------------------------------------------------- frames

    private fun onBytes(key: String, bytes: ByteArray) {
        val link = links[key] ?: return
        link.lastHeard = SystemClock.elapsedRealtime()
        val frame = try {
            FrameCodec.decode(bytes)
        } catch (e: ProtocolException) {
            log(ERROR, "protocol error from ${link.label}: ${e.message}", peerId = link.peerId)
            if (link.state != LinkState.VERIFIED) disconnect(link, "protocol error before authentication")
            return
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
            is Frame.Data -> { link.lastActivity = link.lastHeard; onData(link, frame) }
            is Frame.Ack -> { link.lastActivity = link.lastHeard; onAck(link, frame) }
            Frame.Ping -> send(link, Frame.Pong)
            Frame.Pong, is Frame.Hello -> Unit
        }
    }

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
            store.storeIncoming(f, peer, plain, now, mediumOf(link))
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
                    } + " [via ${mediumOf(link)}]",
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
        }
    }

    private fun sendAck(link: Link, messageId: String) {
        send(link, Frame.Ack(messageId))
        log(ACK, "sent ACK to ${link.peerId} [via ${mediumOf(link)}]", peerId = link.peerId, messageId = messageId)
    }

    private fun onAck(link: Link, ack: Frame.Ack) {
        val peer = link.peerId ?: return
        // A receipt counts only for a message we actually sent to this authenticated peer.
        val out = link.sent.remove(ack.messageId)
        if (out == null) {
            log(ACK, "ignoring ACK for a message not sent on this link", peerId = peer, messageId = ack.messageId)
            return
        }
        val msg = store.get(ack.messageId) ?: return
        val via = mediumOf(link)
        val result = store.addReceipt(ack.messageId, peer, System.currentTimeMillis(), via)
        Changes.bump()
        val detail = buildString {
            append("receipt saved: $peer stored the message")
            if (peer == msg.recipientId) append(" (final recipient)")
            if (result.first && msg.senderId == selfId) append("; status Handed off")
            if (!result.inserted) append(" (receipt already recorded)")
            append(" [via $via; ACK ${"%.1f".format(java.util.Locale.US, (SystemClock.elapsedRealtime() - out.firstSentAt) / 1000.0)} s after first send, ${out.attempts} send(s)]")
        }
        log(ACK, detail, peerId = peer, messageId = ack.messageId)
    }

    // ---------------------------------------------------------------- offering and retries

    private fun offerToAll(except: Link?) {
        links.values.filter { it !== except && it.state == LinkState.VERIFIED }.forEach { offer(it) }
    }

    /** Sends every eligible message that is not already awaiting an ACK on this link. */
    private fun offer(link: Link) {
        val peer = link.peerId ?: return
        val pending = store.pendingFor(peer, selfId, System.currentTimeMillis())
        for (msg in pending) {
            if (link.sent.containsKey(msg.id)) continue
            sendData(link, msg)
        }
    }

    private fun sendData(link: Link, msg: StoredMessage) {
        val out = link.sent.getOrPut(msg.id) { Outstanding() }
        out.attempts++
        out.nextRetryAt = SystemClock.elapsedRealtime() + backoffDelay(out.attempts, ACK_RETRY_BASE_MS, ACK_RETRY_MAX_MS)
        val ahead = queuedOn(link) // approximate: the transport counts on its own thread
        send(link, msg.toFrame())
        val route = "${msg.senderId} -> ${msg.recipientId}"
        if (out.attempts == 1) {
            log(OFFER, "handing off message $route to ${link.peerId} [via ${mediumOf(link)}; ~$ahead frame(s) queued ahead]", peerId = link.peerId, messageId = msg.id)
        } else {
            log(RETRY, "resending message $route to ${link.peerId} (attempt ${out.attempts}, no ACK yet) [via ${mediumOf(link)}]", peerId = link.peerId, messageId = msg.id)
        }
    }

    private fun send(link: Link, frame: Frame) {
        if (frame != Frame.Ping && frame != Frame.Pong) link.lastActivity = SystemClock.elapsedRealtime()
        // CodedLink reports a dead link through onCodedLinkDown.
        coded?.send(link.endpointId, FrameCodec.encode(frame)) ?: disconnect(link, "no transport")
    }

    /** Pings idle links and drops any that stay silent, so phones relink once back in range. */
    private fun checkAlive(link: Link, now: Long) {
        val silent = now - link.lastHeard
        if (silent > LINK_DEAD_MS) {
            log(CONN, "no response from ${link.label} for ${silent / 1000}s; link presumed dead", peerId = link.peerId)
            disconnect(link, "peer unresponsive")
        } else if (silent > PING_AFTER_MS && now - link.lastPing > PING_AFTER_MS / 2) {
            link.lastPing = now
            send(link, Frame.Ping)
        }
    }

    private val tick = object : Runnable {
        override fun run() {
            if (!running) return
            val now = SystemClock.elapsedRealtime()
            val wall = System.currentTimeMillis()
            for (link in links.values.toList()) {
                when (link.state) {
                    LinkState.CONNECTED -> if (now - link.connectedAt > HELLO_TIMEOUT_MS) {
                        log(AUTH, "no valid HELLO within ${HELLO_TIMEOUT_MS / 1000}s", peerId = link.hintId)
                        disconnect(link, "authentication timeout")
                    }
                    LinkState.VERIFIED -> {
                        retryOutstanding(link, now, wall)
                        if (links[link.endpointId] === link) checkAlive(link, now)
                    }
                }
            }
            watchdog(now)
            publish()
            h.postDelayed(this, TICK_MS)
        }
    }

    private fun watchdog(now: Long) {
        sightings.entries.removeAll { now - it.value.second > IN_RANGE_MS }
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
            .filter { it.state == LinkState.VERIFIED && it.sent.isEmpty() && now - it.lastActivity > IDLE_LINK_MS }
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
            log(STORE, "pruned $pruned expired or excess carried message(s)")
            Changes.bump()
        }
    }

    private fun queuedOn(link: Link) = coded?.queued(link.endpointId) ?: 0

    /**
     * Resends messages whose ACK is overdue. The BLE link delivers in order or dies, so while
     * frames are still queued on it an overdue ACK only means the link is slow: resending then
     * would just pile duplicates onto the same slow queue. Retry once the queue has drained.
     */
    private fun retryOutstanding(link: Link, now: Long, wall: Long) {
        val peer = link.peerId ?: return
        if (queuedOn(link) > 0) {
            link.sent.values.forEach { if (it.nextRetryAt < now + ACK_RETRY_BASE_MS) it.nextRetryAt = now + ACK_RETRY_BASE_MS }
            return
        }
        val iterator = link.sent.entries.iterator()
        val due = mutableListOf<StoredMessage>()
        while (iterator.hasNext()) {
            val (id, out) = iterator.next()
            if (now < out.nextRetryAt) continue
            val msg = store.get(id)
            if (msg == null || msg.isExpired(wall) || store.hasReceipt(id, peer)) {
                iterator.remove()
                if (msg != null && msg.isExpired(wall)) log(RETRY, "stopped retrying: message expired", peerId = peer, messageId = id)
                continue
            }
            due += msg
        }
        due.forEach { sendData(link, it) }
    }

    // ---------------------------------------------------------------- helpers

    private fun publish() {
        _status.value = MeshStatus(
            running = running,
            codedAvailable = coded != null,
            inRange = sightings.keys.toSet(),
            links = links.values.map {
                PeerLinkInfo(it.endpointId, it.hintId, it.peerId, it.state.name, it.since, it.sent.size, mediumOf(it))
            }.sortedBy { it.hintId },
        )
    }

    private fun log(category: EventCategory, text: String, peerId: String? = null, messageId: String? = null) =
        events.log(category, text, peerId, messageId)

    companion object {
        private const val TICK_MS = 1_000L
        private const val HELLO_TIMEOUT_MS = 15_000L
        private const val PING_AFTER_MS = 8_000L
        private const val LINK_DEAD_MS = 25_000L
        private const val FALLBACK_INITIATE_MS = 10_000L
        private const val IN_RANGE_MS = 30_000L
        private const val CONNECT_RETRY_BASE_MS = 2_000L
        private const val CONNECT_RETRY_MAX_MS = 20_000L
        private const val ACK_RETRY_BASE_MS = 5_000L
        private const val ACK_RETRY_MAX_MS = 60_000L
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
