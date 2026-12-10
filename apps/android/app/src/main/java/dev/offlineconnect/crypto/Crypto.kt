package dev.offlineconnect.crypto

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class CryptoException(message: String) : Exception(message)

/**
 * P-256 everywhere, through the standard JCA providers available on every Android version we
 * support (and on the JVM for tests): ECDSA for signatures, ECDH + HKDF-SHA-256 + AES-256-GCM for
 * sealing private messages to a recipient's public key.
 */
object Crypto {
    private const val CURVE = "secp256r1"
    private const val SIGNATURE = "SHA256withECDSA"
    private val random = SecureRandom()

    fun generateKeyPair(): KeyPair =
        KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec(CURVE), random) }.generateKeyPair()

    fun publicKey(encoded: ByteArray): PublicKey = try {
        KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(encoded))
    } catch (e: Exception) {
        throw CryptoException("invalid public key")
    }

    fun privateKey(encoded: ByteArray): PrivateKey =
        KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(encoded))

    /** Self-certifying device ID: the first 8 bytes of SHA-256 over the X.509 public key, as hex. */
    fun deviceIdOf(publicKey: ByteArray): String = sha256(publicKey).take(8).toHex()

    fun sha256(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)

    fun sign(privateKey: PrivateKey, data: ByteArray): ByteArray =
        Signature.getInstance(SIGNATURE).run {
            initSign(privateKey)
            update(data)
            sign()
        }

    fun verify(publicKey: ByteArray, data: ByteArray, signature: ByteArray): Boolean = try {
        Signature.getInstance(SIGNATURE).run {
            initVerify(publicKey(publicKey))
            update(data)
            verify(signature)
        }
    } catch (e: Exception) {
        false
    }

    /**
     * ECIES: an ephemeral P-256 key agrees a secret with the recipient's key; HKDF turns it into an
     * AES-256-GCM key. Output = len‖ephemeralPublicKey ‖ 12-byte nonce ‖ ciphertext+tag. [aad] binds
     * the ciphertext to the message header so a relay cannot move it into another message.
     */
    fun seal(recipientPublicKey: ByteArray, plaintext: ByteArray, aad: ByteArray): ByteArray {
        val ephemeral = generateKeyPair()
        val ephemeralPublic = ephemeral.public.encoded
        val key = deriveKey(ephemeral.private, publicKey(recipientPublicKey), ephemeralPublic, recipientPublicKey)
        val nonce = ByteArray(12).also { random.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD(aad)
        val ciphertext = cipher.doFinal(plaintext)
        return ByteArrayOutputStream().apply {
            DataOutputStream(this).writeShort(ephemeralPublic.size)
            write(ephemeralPublic)
            write(nonce)
            write(ciphertext)
        }.toByteArray()
    }

    fun open(recipientPrivateKey: PrivateKey, recipientPublicKey: ByteArray, sealed: ByteArray, aad: ByteArray): ByteArray {
        try {
            val keyLength = ((sealed[0].toInt() and 0xff) shl 8) or (sealed[1].toInt() and 0xff)
            val ephemeralPublic = sealed.copyOfRange(2, 2 + keyLength)
            val nonce = sealed.copyOfRange(2 + keyLength, 2 + keyLength + 12)
            val ciphertext = sealed.copyOfRange(2 + keyLength + 12, sealed.size)
            val key = deriveKey(recipientPrivateKey, publicKey(ephemeralPublic), ephemeralPublic, recipientPublicKey)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
            cipher.updateAAD(aad)
            return cipher.doFinal(ciphertext)
        } catch (e: Exception) {
            throw CryptoException("cannot decrypt message")
        }
    }

    private fun deriveKey(priv: PrivateKey, pub: PublicKey, ephemeralPublic: ByteArray, recipientPublic: ByteArray): ByteArray {
        val shared = agree(priv, pub)
        return hkdf(shared, salt = ephemeralPublic + recipientPublic, info = "offline-connect/v2/direct".toByteArray(), length = 32)
    }

    fun agree(privateKey: PrivateKey, publicKey: PublicKey): ByteArray = KeyAgreement.getInstance("ECDH").run {
        init(privateKey)
        doPhase(publicKey, true)
        generateSecret()
    }

    fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(key, "HmacSHA256")); doFinal(data) }

    /** RFC 5869 HKDF-SHA-256. */
    fun hkdf(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
        val prk = hmacSha256(salt, ikm)
        val out = ByteArrayOutputStream()
        var t = ByteArray(0)
        var counter = 1
        while (out.size() < length) {
            t = hmacSha256(prk, t + info + byteArrayOf(counter.toByte()))
            out.write(t)
            counter++
        }
        return out.toByteArray().copyOf(length)
    }

    /** Length-prefixed concatenation, so distinct field lists never share an encoding. */
    fun canonical(vararg fields: Any): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            for (f in fields) {
                when (f) {
                    is ByteArray -> { out.writeInt(f.size); out.write(f) }
                    is String -> f.toByteArray(Charsets.UTF_8).let { out.writeInt(it.size); out.write(it) }
                    is Int -> out.writeInt(f)
                    is Long -> out.writeLong(f)
                    else -> throw IllegalArgumentException("unsupported field ${f::class}")
                }
            }
        }
        return bytes.toByteArray()
    }

    private fun List<Byte>.toHex() = joinToString("") { "%02x".format(it) }
}
