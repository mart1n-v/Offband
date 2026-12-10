package dev.offlineconnect.proto

import dev.offlineconnect.crypto.Crypto
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HelloAuthTest {
    private val keys = Crypto.generateKeyPair()
    private val id = Crypto.deviceIdOf(keys.public.encoded)
    private val token = byteArrayOf(1, 2, 3, 4, 5)

    private fun hello(direction: Direction, t: ByteArray = token, name: String = "Martin", claimedId: String = id) =
        Frame.Hello(claimedId, keys.public.encoded, name, HelloAuth.sign(keys.private, PROTOCOL_VERSION, t, claimedId, name, direction))

    @Test fun acceptsSignatureFromExpectedDirection() {
        // Initiator sends HELLO; the acceptor expects the remote side to be the initiator.
        val h = hello(Direction.local(isIncomingConnection = false))
        assertTrue(HelloAuth.verify(h, PROTOCOL_VERSION, token, Direction.local(isIncomingConnection = true).opposite()))
    }

    @Test fun rejectsProofFromAnotherConnection() {
        assertFalse(HelloAuth.verify(hello(Direction.INITIATOR, t = byteArrayOf(9)), PROTOCOL_VERSION, token, Direction.INITIATOR))
    }

    @Test fun rejectsReflectedHello() {
        assertFalse(HelloAuth.verify(hello(Direction.ACCEPTOR), PROTOCOL_VERSION, token, Direction.INITIATOR))
    }

    @Test fun rejectsIdNotDerivedFromKey() {
        val other = Crypto.deviceIdOf(Crypto.generateKeyPair().public.encoded)
        assertFalse(HelloAuth.verify(hello(Direction.INITIATOR, claimedId = other), PROTOCOL_VERSION, token, Direction.INITIATOR))
    }

    @Test fun rejectsRenamedHello() {
        val h = hello(Direction.INITIATOR)
        val renamed = Frame.Hello(h.deviceId, h.publicKey, "Mallory", h.signature)
        assertFalse(HelloAuth.verify(renamed, PROTOCOL_VERSION, token, Direction.INITIATOR))
    }
}
