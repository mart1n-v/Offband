package dev.offlineconnect.proto

import dev.offlineconnect.crypto.Crypto
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class FrameCodecTest {
    private val id = "3f1e2d4c-5b6a-4789-9abc-def012345678"
    private val keys = Crypto.generateKeyPair()
    private val senderKey = Base64.getEncoder().encodeToString(keys.public.encoded)
    private val senderId = Crypto.deviceIdOf(keys.public.encoded)
    private val expires = 1_800_000_000_000L

    private fun signed(kind: Kind, recipient: String, body: String): Frame.Data {
        val sig = Crypto.sign(keys.private, Frame.Data.signedBytes(id, kind, senderId, senderKey, recipient, expires, body))
        return Frame.Data(id, kind, senderId, senderKey, recipient, expires, body, Base64.getEncoder().encodeToString(sig))
    }

    @Test fun broadcastRoundTripsAndVerifies() {
        val f = signed(Kind.BROADCAST, EVERYONE, "Bridge on Main St is flooded 🌊")
        val decoded = FrameCodec.decode(FrameCodec.encode(f)) as Frame.Data
        assertEquals(f, decoded)
        assertTrue(decoded.verify())
    }

    @Test fun tamperedBodyFailsVerification() {
        val f = signed(Kind.BROADCAST, EVERYONE, "all clear").copy(body = "evacuate now")
        assertFalse(f.verify())
    }

    @Test fun forgedSenderIdFailsVerification() {
        val f = signed(Kind.BROADCAST, EVERYONE, "hi").copy(senderId = "0000000000000000")
        assertFalse(f.verify())
    }

    @Test fun directMessageIsEncryptedForRecipient() {
        val bob = Crypto.generateKeyPair()
        val bobId = Crypto.deviceIdOf(bob.public.encoded)
        val aad = Frame.Data.aad(id, senderId, bobId)
        val body = Base64.getEncoder().encodeToString(Crypto.seal(bob.public.encoded, "secret".toByteArray(), aad))
        val f = FrameCodec.decode(FrameCodec.encode(signed(Kind.DIRECT, bobId, body))) as Frame.Data
        assertTrue(f.verify())
        assertArrayEquals("secret".toByteArray(), Crypto.open(bob.private, bob.public.encoded, Base64.getDecoder().decode(f.body), aad))
    }

    @Test fun pingAndPongRoundTrip() {
        assertEquals(Frame.Ping, FrameCodec.decode(FrameCodec.encode(Frame.Ping)))
        assertEquals(Frame.Pong, FrameCodec.decode(FrameCodec.encode(Frame.Pong)))
        assertEquals("""{"v":2,"type":"PING"}""", String(FrameCodec.encode(Frame.Ping), Charsets.UTF_8))
    }

    @Test fun helloRoundTrips() {
        val h = Frame.Hello(senderId, keys.public.encoded, "Ana", ByteArray(70) { 1 })
        val d = FrameCodec.decode(FrameCodec.encode(h)) as Frame.Hello
        assertEquals("Ana", d.name)
        assertArrayEquals(keys.public.encoded, d.publicKey)
    }

    @Test fun encodesVersionTwoUtf8Json() {
        val json = JSONObject(String(FrameCodec.encode(Frame.Ack(id)), Charsets.UTF_8))
        assertEquals(2, json.getInt("v"))
    }

    @Test fun rejectsBroadcastOverOneKibibyte() {
        val f = signed(Kind.BROADCAST, EVERYONE, "é".repeat(513))
        assertThrows(ProtocolException::class.java) { FrameCodec.decode(FrameCodec.encode(f)) }
    }

    @Test fun rejectsBroadcastToSpecificRecipientAndDirectToEveryone() {
        assertThrows(ProtocolException::class.java) { FrameCodec.decode(FrameCodec.encode(signed(Kind.BROADCAST, senderId, "x"))) }
        assertThrows(ProtocolException::class.java) { FrameCodec.decode(FrameCodec.encode(signed(Kind.DIRECT, EVERYONE, "eA=="))) }
    }

    @Test fun rejectsMalformedFrames() {
        listOf(
            "not json",
            """{"v":1,"type":"ACK","messageId":"$id"}""",
            """{"v":2,"type":"NOPE"}""",
            """{"v":2,"type":"ACK","messageId":"not-a-uuid"}""",
            """{"v":2,"type":"HELLO","deviceId":"xyz","publicKey":"AA==","name":"a","signature":"AA=="}""",
        ).forEach { raw ->
            assertThrows(raw, ProtocolException::class.java) { FrameCodec.decode(raw.toByteArray()) }
        }
    }
}
