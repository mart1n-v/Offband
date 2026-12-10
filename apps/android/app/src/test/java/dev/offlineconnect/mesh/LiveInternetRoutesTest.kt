package dev.offlineconnect.mesh

import dev.offlineconnect.crypto.Crypto
import dev.offlineconnect.identity.Identity
import dev.offlineconnect.proto.Frame
import dev.offlineconnect.proto.FrameCodec
import dev.offlineconnect.proto.INTERNET_MTU
import dev.offlineconnect.proto.InternetPackets
import dev.offlineconnect.proto.Kind
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

class LiveInternetRoutesTest {
    @Test
    fun invitationAndPacketTravelThroughAThirdNodeInBothDirections() {
        val gateway = identity("Gateway")
        val client = identity("Client")
        val relay = identity("Relay")
        val now = 1_000_000L
        val session = UUID.randomUUID()
        val routes = LiveInternetRoutes()
        val links = mapOf(gateway.deviceId to "to-gateway", client.deviceId to "to-client")

        val invite = roundTrip(InternetPackets.seal(
            gateway, client.deviceId, client.publicKey, Kind.INTERNET_INVITE, session, now = now,
        ))
        assertTrue(invite.verify())
        assertTrue(routes.markSeen(invite, now))
        routes.learn(invite, "to-gateway", now)
        assertEquals(listOf("to-client"), routes.nextHops(invite, links, "to-gateway", now))
        assertFalse(routes.markSeen(invite, now + 1))
        assertThrows(IllegalArgumentException::class.java) { InternetPackets.open(relay, invite) }
        assertEquals(session, InternetPackets.open(client, invite).session)

        val request = ipv4(fromClient = true)
        val outbound = roundTrip(InternetPackets.seal(
            client, gateway.deviceId, gateway.publicKey, Kind.INTERNET_PACKET, session, request, now + 2,
        ))
        assertTrue(routes.markSeen(outbound, now + 2))
        assertTrue(outbound.verify())
        routes.learn(outbound, "to-client", now + 2)
        assertEquals(listOf("to-gateway"), routes.nextHops(outbound, links, "to-client", now + 2))
        assertArrayEquals(request, InternetPackets.open(gateway, outbound).packet)
        assertFalse(outbound.copy(recipientId = relay.deviceId).verify())
        assertFalse(routes.markSeen(outbound, outbound.expiresAt))

        val reply = ipv4(fromClient = false)
        val download = roundTrip(InternetPackets.seal(
            gateway, client.deviceId, client.publicKey, Kind.INTERNET_PACKET, session, reply, now + 3,
        ))
        assertEquals(listOf("to-client"), routes.nextHops(download, links, "to-gateway", now + 3))
        assertArrayEquals(reply, InternetPackets.open(client, download).packet)
        assertTrue(InternetPackets.valid(reply, fromClient = false))
        assertFalse(InternetPackets.valid(reply, fromClient = true))
    }

    @Test
    fun forwardedPacketsUseAnIndirectRouteAndRecoverWhenItsLinkDisappears() {
        val gateway = identity("Gateway")
        val client = identity("Client")
        val now = 1_000_000L
        val session = UUID.randomUUID()
        val routes = LiveInternetRoutes()
        routes.learn(InternetPackets.seal(
            gateway, client.deviceId, client.publicKey, Kind.INTERNET_INVITE, session, now = now,
        ), "expected-hop", now)
        val frame = InternetPackets.seal(
            client, gateway.deviceId, gateway.publicKey, Kind.INTERNET_PACKET, session, ipv4(fromClient = true), now,
        )
        val peerA = "1234567890abcdef"
        val peerB = "fedcba0987654321"
        val peers = mapOf(peerA to "expected-hop", peerB to "alternative")
        assertEquals(listOf("expected-hop"), routes.nextHops(frame, peers, null, now))
        assertEquals(listOf("alternative"), routes.nextHops(frame, peers - peerA, null, now))
        assertEquals(listOf("alternative"), routes.nextHops(frame, peers, "expected-hop", now))
    }

    private fun identity(name: String): Identity {
        val keys = Crypto.generateKeyPair()
        return Identity(name, keys.public.encoded, keys.private)
    }

    private fun roundTrip(frame: Frame.Data): Frame.Data = FrameCodec.decode(FrameCodec.encode(frame)) as Frame.Data

    private fun ipv4(fromClient: Boolean) = ByteArray(INTERNET_MTU).apply {
        this[0] = 0x45
        this[2] = (size shr 8).toByte()
        this[3] = size.toByte()
        byteArrayOf(10, 77, 0, 2).copyInto(this, if (fromClient) 12 else 16)
        byteArrayOf(1, 1, 1, 1).copyInto(this, if (fromClient) 16 else 12)
    }
}
