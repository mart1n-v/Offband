package dev.offlineconnect.crypto

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CryptoTest {
    private val alice = Crypto.generateKeyPair()
    private val bob = Crypto.generateKeyPair()

    @Test fun deviceIdIsDerivedFromPublicKey() {
        val id = Crypto.deviceIdOf(alice.public.encoded)
        assertEquals(16, id.length)
        assertEquals(id, Crypto.deviceIdOf(alice.public.encoded))
        assertFalse(id == Crypto.deviceIdOf(bob.public.encoded))
    }

    @Test fun signatureVerifiesOnlyForSignerAndData() {
        val sig = Crypto.sign(alice.private, "hello".toByteArray())
        assertTrue(Crypto.verify(alice.public.encoded, "hello".toByteArray(), sig))
        assertFalse(Crypto.verify(alice.public.encoded, "hellO".toByteArray(), sig))
        assertFalse(Crypto.verify(bob.public.encoded, "hello".toByteArray(), sig))
    }

    @Test fun sealedTextOpensOnlyForRecipientWithMatchingHeader() {
        val aad = "header".toByteArray()
        val sealed = Crypto.seal(bob.public.encoded, "meet at the school".toByteArray(), aad)
        assertArrayEquals("meet at the school".toByteArray(), Crypto.open(bob.private, bob.public.encoded, sealed, aad))
        assertThrows(CryptoException::class.java) { Crypto.open(alice.private, alice.public.encoded, sealed, aad) }
        assertThrows(CryptoException::class.java) { Crypto.open(bob.private, bob.public.encoded, sealed, "other".toByteArray()) }
        val tampered = sealed.copyOf().also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() }
        assertThrows(CryptoException::class.java) { Crypto.open(bob.private, bob.public.encoded, tampered, aad) }
    }

    @Test fun keysRoundTripThroughEncoding() {
        val restored = Crypto.privateKey(alice.private.encoded)
        val sig = Crypto.sign(restored, byteArrayOf(1, 2, 3))
        assertTrue(Crypto.verify(alice.public.encoded, byteArrayOf(1, 2, 3), sig))
    }

    @Test fun canonicalEncodingIsUnambiguous() {
        assertFalse(Crypto.canonical("ab", "c").contentEquals(Crypto.canonical("a", "bc")))
    }
}
