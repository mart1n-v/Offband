package dev.offlineconnect.proto

import dev.offlineconnect.crypto.Crypto
import dev.offlineconnect.identity.Identity
import java.util.Base64
import java.util.UUID

internal const val INTERNET_MTU = 1280
internal const val INTERNET_CLIENT_ADDRESS = "10.77.0.2"
internal const val INTERNET_DNS = "1.1.1.1"
internal const val INTERNET_PACKET_TTL_MS = 15_000L
internal const val INTERNET_INVITE_TTL_MS = 30_000L

internal object InternetPackets {
    private val tunnelAddress = byteArrayOf(10, 77, 0, 2)

    fun valid(packet: ByteArray, fromClient: Boolean): Boolean {
        if (packet.size !in 20..INTERNET_MTU || (packet[0].toInt() and 0xf0) != 0x40) return false
        val headerBytes = (packet[0].toInt() and 0x0f) * 4
        val length = (packet[2].toInt() and 0xff) * 256 + (packet[3].toInt() and 0xff)
        if (headerBytes !in 20..packet.size || length != packet.size) return false
        val addressOffset = if (fromClient) 12 else 16
        return tunnelAddress.indices.all { packet[addressOffset + it] == tunnelAddress[it] }
    }

    fun seal(
        identity: Identity,
        recipientId: String,
        recipientKey: ByteArray,
        kind: Kind,
        session: UUID,
        packet: ByteArray = byteArrayOf(),
        now: Long,
    ): Frame.Data {
        require(kind.isInternet && Crypto.deviceIdOf(recipientKey) == recipientId)
        require(if (kind == Kind.INTERNET_INVITE) packet.isEmpty() else packet.size in 20..INTERNET_MTU)
        val messageId = UUID.randomUUID().toString()
        val expiresAt = now + kind.ttlMs
        val aad = aad(kind, messageId, identity.deviceId, recipientId)
        val payload = java.nio.ByteBuffer.allocate(16 + packet.size)
            .putLong(session.mostSignificantBits).putLong(session.leastSignificantBits).put(packet).array()
        val body = Base64.getEncoder().encodeToString(Crypto.seal(recipientKey, payload, aad))
        val signed = Frame.Data.signedBytes(messageId, kind, identity.deviceId, identity.publicKeyB64, recipientId, expiresAt, body)
        val signature = Base64.getEncoder().encodeToString(Crypto.sign(identity.privateKey, signed))
        return Frame.Data(messageId, kind, identity.deviceId, identity.publicKeyB64, recipientId, expiresAt, body, signature)
    }

    data class Payload(val session: UUID, val packet: ByteArray)

    /** Call after validating the signed envelope. */
    fun open(identity: Identity, frame: Frame.Data): Payload {
        require(frame.kind.isInternet && frame.recipientId == identity.deviceId)
        val aad = aad(frame.kind, frame.messageId, frame.senderId, frame.recipientId)
        val bytes = Crypto.open(identity.privateKey, identity.publicKey, Base64.getDecoder().decode(frame.body), aad)
        require(if (frame.kind == Kind.INTERNET_INVITE) bytes.size == 16 else bytes.size in 36..(16 + INTERNET_MTU))
        val payload = java.nio.ByteBuffer.wrap(bytes)
        return Payload(UUID(payload.long, payload.long), bytes.copyOfRange(16, bytes.size))
    }

    private fun aad(kind: Kind, messageId: String, senderId: String, recipientId: String) =
        Crypto.canonical("offline-connect/ip/v1", kind.name, messageId, senderId, recipientId)
}
