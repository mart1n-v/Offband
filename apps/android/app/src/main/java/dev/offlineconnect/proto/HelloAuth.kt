package dev.offlineconnect.proto

import dev.offlineconnect.crypto.Crypto
import java.security.PrivateKey

/** Which side of a BLE connection a HELLO sender is on. */
enum class Direction(val wire: String) {
    INITIATOR("initiator"),
    ACCEPTOR("acceptor");

    fun opposite(): Direction = if (this == INITIATOR) ACCEPTOR else INITIATOR

    companion object {
        fun local(isIncomingConnection: Boolean) = if (isIncomingConnection) ACCEPTOR else INITIATOR
    }
}

/**
 * HELLO proof in the open network: an ECDSA signature by the device's own key over
 * (protocol version, link token, device ID, display name, ephemeral key, sender's direction).
 *
 * Anyone may join, so the proof does not show membership of anything. It shows that the peer owns
 * the private key behind its self-certifying device ID. Binding the token ties the proof to this
 * connection (no replay on another link); binding the direction stops reflection of our own HELLO.
 */
object HelloAuth {
    private fun signedBytes(
        version: Int, token: ByteArray, deviceId: String, name: String, ephemeralKey: ByteArray, direction: Direction,
    ): ByteArray = Crypto.canonical("offline-connect/v3/hello", version, token, deviceId, name, ephemeralKey, direction.wire)

    fun sign(
        privateKey: PrivateKey, version: Int, token: ByteArray, deviceId: String, name: String,
        ephemeralKey: ByteArray, direction: Direction,
    ): ByteArray = Crypto.sign(privateKey, signedBytes(version, token, deviceId, name, ephemeralKey, direction))

    fun verify(hello: Frame.Hello, version: Int, token: ByteArray, expectedRemoteDirection: Direction): Boolean =
        Crypto.deviceIdOf(hello.publicKey) == hello.deviceId &&
            Crypto.verify(
                hello.publicKey,
                signedBytes(version, token, hello.deviceId, hello.name, hello.ephemeralKey, expectedRemoteDirection),
                hello.signature,
            )
}
