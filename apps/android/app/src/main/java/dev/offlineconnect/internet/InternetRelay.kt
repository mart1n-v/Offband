package dev.offlineconnect.internet

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.SystemClock
import dev.offlineconnect.Graph
import dev.offlineconnect.data.EventCategory
import dev.offlineconnect.data.Person
import dev.offlineconnect.identity.Identity
import dev.offlineconnect.mesh.MeshEngine
import dev.offlineconnect.proto.Frame
import dev.offlineconnect.proto.InternetPackets
import dev.offlineconnect.proto.Kind
import java.io.Closeable
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select

internal data class InternetStatus(
    val sharingWith: String? = null,
    val upstreamReady: Boolean = false,
    val gateways: List<String> = emptyList(),
    val connectedTo: String? = null,
)

internal data class GatewayOffer(val id: String, val key: ByteArray, val session: UUID, val expiresAt: Long)

internal class InternetClient(val gateway: GatewayOffer) {
    val downloads = Channel<ByteArray>(16)
}

/** One opt-in gateway or VPN client per phone, owned by the active mesh service. */
internal class InternetRelay(
    context: Context,
    private val identity: Identity,
    private val engine: MeshEngine,
) : Closeable {
    private data class Sharing(val id: String, val key: ByteArray)

    private class Gateway(val sharing: Sharing, val network: Network) : Closeable {
        val session: UUID = UUID.randomUUID()
        val stack = NativeGateway(network.networkHandle)
        var nextInvite = 0L

        override fun close() = stack.close()
    }

    private data class Upload(val client: InternetClient, val packet: ByteArray)

    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val scope = CoroutineScope(Dispatchers.IO)
    private val incoming = Channel<Frame.Data>(32)
    private val uploads = Channel<Upload>(16)
    private val offers = LinkedHashMap<String, GatewayOffer>()
    private val state = MutableStateFlow(InternetStatus())
    val status = state.asStateFlow()
    private var client: InternetClient? = null
    @Volatile private var sharing: Sharing? = null
    @Volatile private var closed = false

    init {
        engine.onInternetFrame = { incoming.trySend(it) }
        scope.launch { run() }
    }

    @Synchronized
    fun shareWith(peer: Person?) {
        if (closed || client != null) return
        val next = peer?.let { Sharing(it.id, Base64.getDecoder().decode(it.publicKey)) }
        sharing = next
        state.update { it.copy(sharingWith = next?.id, upstreamReady = false) }
        Graph.events.log(EventCategory.SERVICE, if (next == null) "mesh internet sharing stopped"
            else "mesh internet sharing enabled for ${next.id}", peerId = next?.id)
    }

    @Synchronized
    fun attach(gatewayId: String): InternetClient? {
        if (closed || sharing != null || client != null) return null
        val offer = offers[gatewayId]?.takeIf { it.expiresAt > System.currentTimeMillis() } ?: return null
        return InternetClient(offer).also {
            client = it
            state.update { status -> status.copy(connectedTo = gatewayId) }
        }
    }

    @Synchronized
    fun detach(connection: InternetClient) {
        connection.downloads.cancel()
        if (client !== connection) return
        client = null
        state.update { it.copy(connectedTo = null) }
    }

    fun upload(connection: InternetClient, packet: ByteArray) {
        if (InternetPackets.valid(packet, fromClient = true)) uploads.trySend(Upload(connection, packet))
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private suspend fun run() {
        var gateway: Gateway? = null
        var network: Network? = null
        var nextNetworkCheck = 0L
        var nextPacket = 0L
        try {
            while (scope.isActive) {
                val now = SystemClock.elapsedRealtime()
                val desired = sharing
                if (desired == null) {
                    network = null
                    nextNetworkCheck = 0L
                } else if (now >= nextNetworkCheck) {
                    network = validatedNetwork()
                    nextNetworkCheck = now + 1_000
                }
                if (gateway != null && (gateway.sharing !== desired || gateway.network != network)) {
                    gateway.close()
                    gateway = null
                }
                if (gateway == null && desired != null && network != null) gateway = Gateway(desired, network)
                state.update { if (it.sharingWith == desired?.id) it.copy(upstreamReady = gateway != null) else it }
                val active = gateway
                refreshOffers()
                if (active != null && now >= active.nextInvite) {
                    send(active.sharing.id, active.sharing.key, Kind.INTERNET_INVITE, active.session)
                    active.nextInvite = now + INVITE_INTERVAL_MS
                }
                if (active != null && now >= nextPacket) {
                    active.stack.poll()?.let {
                        send(active.sharing.id, active.sharing.key, Kind.INTERNET_PACKET, active.session, it)
                    }
                    nextPacket = now + PACKET_INTERVAL_MS
                }
                select<Unit> {
                    incoming.onReceive { receive(it, active) }
                    uploads.onReceive { upload ->
                        if (isActiveClient(upload.client)) {
                            val offer = upload.client.gateway
                            send(offer.id, offer.key, Kind.INTERNET_PACKET, offer.session, upload.packet)
                        }
                    }
                    onTimeout(if (active != null) PACKET_INTERVAL_MS else 250L) {}
                }
            }
        } finally {
            gateway?.close()
        }
    }

    private fun validatedNetwork(): Network? {
        val manager = connectivity ?: return null
        val network = manager.activeNetwork ?: return null
        val caps = manager.getNetworkCapabilities(network) ?: return null
        return network.takeIf {
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        }
    }

    @Synchronized
    private fun refreshOffers() {
        val now = System.currentTimeMillis()
        offers.values.removeAll { it.expiresAt <= now }
        client?.let {
            if (offers[it.gateway.id]?.session != it.gateway.session) detach(it)
        }
        state.update { it.copy(gateways = offers.keys.toList()) }
    }

    @Synchronized
    private fun isActiveClient(connection: InternetClient): Boolean =
        !closed && client === connection && offers[connection.gateway.id]?.session == connection.gateway.session

    private fun receive(frame: Frame.Data, gateway: Gateway?) {
        if (closed || frame.expiresAt <= System.currentTimeMillis()) return
        val payload = try {
            InternetPackets.open(identity, frame)
        } catch (_: Exception) {
            return
        }
        when (frame.kind) {
            Kind.INTERNET_INVITE -> remember(frame, payload.session)
            Kind.INTERNET_PACKET -> {
                if (gateway != null && gateway.sharing === sharing && frame.senderId == gateway.sharing.id &&
                    payload.session == gateway.session && InternetPackets.valid(payload.packet, fromClient = true)
                ) gateway.stack.offer(payload.packet)
                deliver(frame.senderId, payload)
            }
            else -> Unit
        }
    }

    @Synchronized
    private fun remember(frame: Frame.Data, session: UUID) {
        if (closed || (offers[frame.senderId]?.expiresAt ?: 0L) >= frame.expiresAt) return
        val key = Base64.getDecoder().decode(frame.senderKey)
        offers.remove(frame.senderId)
        offers[frame.senderId] = GatewayOffer(frame.senderId, key, session, frame.expiresAt)
        if (offers.size > MAX_OFFERS) offers.remove(offers.keys.first())
    }

    @Synchronized
    private fun deliver(from: String, payload: InternetPackets.Payload) {
        val connection = client ?: return
        if (from == connection.gateway.id && payload.session == connection.gateway.session &&
            InternetPackets.valid(payload.packet, fromClient = false)
        ) connection.downloads.trySend(payload.packet)
    }

    private fun send(id: String, key: ByteArray, kind: Kind, session: UUID, packet: ByteArray = byteArrayOf()) {
        if (!closed) engine.sendInternet(InternetPackets.seal(identity, id, key, kind, session, packet, System.currentTimeMillis()))
    }

    @Synchronized
    override fun close() {
        closed = true
        sharing = null
        client?.let(::detach)
        scope.cancel()
        offers.clear()
        state.value = InternetStatus()
    }

    private companion object {
        const val MAX_OFFERS = 12
        const val INVITE_INTERVAL_MS = 7_000L
        const val PACKET_INTERVAL_MS = 70L
    }
}

/** Worker-confined handle to the gateway's userspace TCP/UDP stack. */
internal class NativeGateway(networkHandle: Long) : Closeable {
    private val handle = create(networkHandle, SecureRandom().nextLong())

    fun offer(packet: ByteArray) { offer(handle, packet) }
    fun poll(): ByteArray? = poll(handle)
    override fun close() = destroy(handle)

    private external fun create(network: Long, seed: Long): Long
    private external fun offer(handle: Long, packet: ByteArray): Boolean
    private external fun poll(handle: Long): ByteArray?
    private external fun destroy(handle: Long)

    private companion object {
        init { System.loadLibrary("offline_connect_gateway") }
    }
}
