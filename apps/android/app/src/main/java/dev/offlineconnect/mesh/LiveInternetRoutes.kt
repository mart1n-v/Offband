package dev.offlineconnect.mesh

import dev.offlineconnect.proto.Frame
import dev.offlineconnect.proto.Kind

/** Short-lived return routes and loop suppression. Persistent message delivery does not use this table. */
internal class LiveInternetRoutes {
    private data class Route(val endpoint: String, val until: Long)

    private val seen = LinkedHashMap<String, Long>()
    private val routes = LinkedHashMap<String, Route>()

    fun markSeen(frame: Frame.Data, now: Long): Boolean {
        if (frame.expiresAt <= now || frame.expiresAt > now + frame.kind.ttlMs + CLOCK_TOLERANCE_MS) return false
        if ((seen[frame.messageId] ?: 0) > now) return false
        seen[frame.messageId] = frame.expiresAt
        if (seen.size > MAX_SEEN) seen.remove(seen.keys.first())
        return true
    }

    fun learn(frame: Frame.Data, incoming: String, now: Long) {
        routes.remove(frame.senderId)
        routes[frame.senderId] = Route(incoming, now + ROUTE_LIFETIME_MS)
        if (routes.size > MAX_ROUTES) routes.remove(routes.keys.first())
    }

    /** Invitations explore every current link. Packets prefer a direct link, then a recent route. */
    fun nextHops(frame: Frame.Data, peers: Map<String, String>, incoming: String?, now: Long): List<String> {
        val direct = peers[frame.recipientId]
        if (direct != null && direct != incoming) return listOf(direct)
        if (frame.kind == Kind.INTERNET_PACKET) {
            val learned = routes[frame.recipientId]?.takeIf { it.until > now }?.endpoint
            if (learned != null && learned != incoming && learned in peers.values) return listOf(learned)
        }
        return peers.values.filter { it != incoming }
    }

    private companion object {
        const val MAX_SEEN = 4096
        const val MAX_ROUTES = 128
        const val CLOCK_TOLERANCE_MS = 5_000L
        const val ROUTE_LIFETIME_MS = 22_000L
    }
}
