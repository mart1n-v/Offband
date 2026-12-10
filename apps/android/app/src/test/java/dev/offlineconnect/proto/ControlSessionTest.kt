package dev.offlineconnect.proto

import dev.offlineconnect.crypto.Crypto
import java.security.KeyPair
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ControlSessionTest {
    private val token = ByteArray(32) { 5 }
    private val alice = Peer()
    private val bob = Peer()
    private val messageId = "3f1e2d4c-5b6a-4789-9abc-def012345678"

    private class Peer {
        val keys: KeyPair = Crypto.generateKeyPair()
        val ephemeral: KeyPair = Crypto.generateKeyPair()
        val id = Crypto.deviceIdOf(keys.public.encoded)

        fun hello(token: ByteArray, direction: Direction): Frame.Hello {
            val ephemeralPublic = ephemeral.public.encoded
            val proof = HelloAuth.sign(keys.private, PROTOCOL_VERSION, token, id, id, ephemeralPublic, direction)
            return Frame.Hello(id, keys.public.encoded, id, ephemeralPublic, proof)
        }
    }

    private fun sessions(linkToken: ByteArray = token): Pair<ControlSession, ControlSession> {
        val a = ControlSession.establish(alice.ephemeral, alice.id, bob.hello(linkToken, Direction.ACCEPTOR), linkToken, Direction.INITIATOR)
        val b = ControlSession.establish(bob.ephemeral, bob.id, alice.hello(linkToken, Direction.INITIATOR), linkToken, Direction.ACCEPTOR)
        return a to b
    }

    @Test fun bothDirectionsAuthenticateThroughTheWireCodec() {
        val (a, b) = sessions()
        listOf(Control.Ack(messageId), Control.Busy(messageId), Control.Ping, Control.Pong).forEach { control ->
            val fromA = FrameCodec.decode(FrameCodec.encode(a.protect(control))) as Frame.AuthenticatedControl
            val fromB = FrameCodec.decode(FrameCodec.encode(b.protect(control))) as Frame.AuthenticatedControl
            assertTrue(b.verify(fromA))
            assertTrue(a.verify(fromB))
        }
    }

    @Test fun rejectsTamperingAndReflectionWithoutAdvancingTheCounter() {
        val (a, b) = sessions()
        val ack = a.protect(Control.Ack(messageId))
        assertFalse(a.verify(ack))
        assertFalse(b.verify(Frame.AuthenticatedControl(Control.Busy(messageId), ack.counter, ack.tag)))
        assertFalse(b.verify(Frame.AuthenticatedControl(Control.Ack(java.util.UUID.randomUUID().toString()), ack.counter, ack.tag)))
        assertFalse(b.verify(Frame.AuthenticatedControl(ack.control, Long.MAX_VALUE, ack.tag)))
        assertTrue(b.verify(ack))
        assertFalse(b.verify(ack))
    }

    @Test fun reconnectReauthenticatesEvenTheFirstControlFrame() {
        val (a, b) = sessions()
        val first = a.protect(Control.Ping)
        val (newA, newB) = sessions(ByteArray(32) { 6 })
        assertTrue(b.verify(first))
        assertFalse(newB.verify(first))
        assertTrue(newB.verify(newA.protect(Control.Ping)))
    }

    @Test fun probeAndReceiptRoundTripWithAuthenticatedTimestamps() {
        val (a, b) = sessions()
        val sent = 1_800_000_000_000L
        val received = sent + 125
        val probe = FrameCodec.decode(FrameCodec.encode(a.protect(Control.Probe(messageId, sent)))) as Frame.AuthenticatedControl
        val receipt = FrameCodec.decode(FrameCodec.encode(b.protect(Control.ProbeReceipt(messageId, received)))) as Frame.AuthenticatedControl

        assertEquals(messageId, probe.messageId)
        assertEquals(messageId, receipt.messageId)
        assertEquals(sent, (probe.control as Control.Probe).timestampMs)
        assertEquals(received, (receipt.control as Control.ProbeReceipt).timestampMs)
        assertFalse(b.verify(Frame.AuthenticatedControl(Control.Probe(messageId, sent + 1), probe.counter, probe.tag)))
        assertFalse(a.verify(Frame.AuthenticatedControl(Control.ProbeReceipt(messageId, received + 1), receipt.counter, receipt.tag)))
        assertTrue(b.verify(probe))
        assertTrue(a.verify(receipt))
        assertFalse(a.verify(receipt))
    }
}
