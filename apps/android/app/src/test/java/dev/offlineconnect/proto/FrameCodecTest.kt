package dev.offlineconnect.proto

import dev.offlineconnect.crypto.Crypto
import dev.offlineconnect.crypto.CryptoException
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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

    @Test fun emergencySmsIsSealedToItsGatewayAndKeepsTheTemplate() {
        val gateway = Crypto.generateKeyPair()
        val gatewayId = Crypto.deviceIdOf(gateway.public.encoded)
        val relay = Crypto.generateKeyPair()
        val request = SmsRequest(normalizeTestNumber("+1 (202) 555-0143")!!, "Ana", "Library entrance", "Need transport")
        val aad = Frame.Data.aad(id, senderId, gatewayId)
        val sealed = Crypto.seal(gateway.public.encoded, request.encode().toByteArray(), aad)
        val received = FrameCodec.decode(
            FrameCodec.encode(signed(Kind.SMS_REQUEST, gatewayId, Base64.getEncoder().encodeToString(sealed))),
        ) as Frame.Data
        assertTrue(received.verify())
        assertEquals(SMS_REQUEST_TTL_MS, received.kind.ttlMs)
        assertEquals(request, SmsRequest.decode(String(Crypto.open(gateway.private, gateway.public.encoded, sealed, aad))))
        assertEquals("TEST SOS\nName: Ana\nLocation: Library entrance\nNeed: Need transport", request.text)
        assertThrows(CryptoException::class.java) {
            Crypto.open(relay.private, relay.public.encoded, sealed, aad)
        }
    }

    @Test fun emergencySmsRejectsShortNumbersAndPublicAddresses() {
        assertNull(normalizeTestNumber("112"))
        assertNull(normalizeTestNumber("+911"))
        assertNull(SmsRequest.decode("""{"number":"+12025550143","name":"Ana","need":"Need transport"}"""))
        assertThrows(ProtocolException::class.java) {
            FrameCodec.decode(FrameCodec.encode(signed(Kind.SMS_REQUEST, EVERYONE, "eA==")))
        }
        assertThrows(ProtocolException::class.java) {
            FrameCodec.decode(FrameCodec.encode(signed(Kind.SMS_RESULT, EVERYONE, "eA==")))
        }
    }

    @Test fun emergencySmsReportContainsOnlyTheRequestIdAndOutcome() {
        val report = SmsReport(id, SmsOutcome.SENT)
        assertEquals(report, SmsReport.decode(report.encode()))
        assertNull(SmsReport.decode("$id:hello there"))
        assertNull(SmsReport.decode("wrong-id:SENT"))
    }

    @Test fun signedSmsRelayAvailabilityCanBeWithdrawnAndDoesNotCarryNumbers() {
        listOf(SMS_RELAY_READY, SMS_RELAY_UNAVAILABLE).forEach { state ->
            val frame = signed(Kind.SMS_AVAILABILITY, EVERYONE, state)
            val decoded = FrameCodec.decode(FrameCodec.encode(frame)) as Frame.Data
            assertEquals(frame, decoded)
            assertTrue(decoded.verify())
            assertEquals(SMS_AVAILABILITY_TTL_MS, decoded.kind.ttlMs)
        }
        assertThrows(ProtocolException::class.java) {
            FrameCodec.decode(FrameCodec.encode(signed(Kind.SMS_AVAILABILITY, EVERYONE, "+12025550143")))
        }
        assertThrows(ProtocolException::class.java) {
            FrameCodec.decode(FrameCodec.encode(signed(Kind.SMS_AUTO_REQUEST, EVERYONE, "eA==")))
        }
    }

    @Test fun authenticatedControlsRoundTrip() {
        listOf(Control.Ack(id), Control.Busy(id), Control.Ping, Control.Pong).forEach { control ->
            val frame = Frame.AuthenticatedControl(control, 1, ByteArray(32) { 2 })
            val decoded = FrameCodec.decode(FrameCodec.encode(frame)) as Frame.AuthenticatedControl
            assertEquals(control.type, decoded.control.type)
            assertEquals(control.messageId, decoded.control.messageId)
            assertEquals(1L, decoded.counter)
            assertArrayEquals(frame.tag, decoded.tag)
        }
    }

    @Test fun helloRoundTrips() {
        val ephemeral = Crypto.generateKeyPair().public.encoded
        val h = Frame.Hello(senderId, keys.public.encoded, "Ana", ephemeral, ByteArray(70) { 1 })
        val d = FrameCodec.decode(FrameCodec.encode(h)) as Frame.Hello
        assertEquals("Ana", d.name)
        assertArrayEquals(keys.public.encoded, d.publicKey)
        assertArrayEquals(ephemeral, d.ephemeralKey)
    }

    @Test fun encodesVersionThreeUtf8Json() {
        val frame = Frame.AuthenticatedControl(Control.Ack(id), 1, ByteArray(32))
        val json = JSONObject(String(FrameCodec.encode(frame), Charsets.UTF_8))
        assertEquals(3, json.getInt("v"))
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
            """{"v":2,"type":"ACK","messageId":"$id"}""",
            """{"v":3,"type":"NOPE"}""",
            """{"v":3,"type":"ACK","messageId":"not-a-uuid"}""",
            """{"v":3,"type":"HELLO","deviceId":"xyz","publicKey":"AA==","name":"a","signature":"AA=="}""",
            """{"v":3,"type":"ACK","messageId":"$id"}""",
            """{"v":3,"type":"PING","counter":1,"tag":"AA=="}""",
        ).forEach { raw ->
            assertThrows(raw, ProtocolException::class.java) { FrameCodec.decode(raw.toByteArray()) }
        }
    }

    @Test fun rejectsMissingOrInvalidProbeTimestamps() {
        val frame = Frame.AuthenticatedControl(Control.Probe(id, expires), 1, ByteArray(32))
        val json = JSONObject(String(FrameCodec.encode(frame), Charsets.UTF_8))
        json.remove("timestampMs")
        assertThrows(ProtocolException::class.java) { FrameCodec.decode(json.toString().toByteArray()) }
        listOf(-1L, 1.5, "1800000000000").forEach { invalid ->
            json.put("timestampMs", invalid)
            assertThrows(ProtocolException::class.java) { FrameCodec.decode(json.toString().toByteArray()) }
        }
    }
}
