package dev.offlineconnect.proto

import dev.offlineconnect.crypto.Crypto
import dev.offlineconnect.identity.Identity
import java.util.Base64
import java.util.UUID

internal const val INTERNET_MTU = 1280
internal const val INTERNET_CLIENT_ADDRESS = "10.77.0.2"
internal const val INTERNET_DNS = "1.1.1.1"
internal const val INTERNET_PACKET_TTL_MS = 60_000L
internal const val INTERNET_INVITE_TTL_MS = 120_000L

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

    fun seal(identity: Identity, recipientId: String, recipientKey: ByteArray, packet: ByteArray, now: Long): Frame.Data {
        require(packet.size in 20..INTERNET_MTU && Crypto.deviceIdOf(recipientKey) == recipientId)
        val messageId = UUID.randomUUID().toString()
        val expiresAt = now + INTERNET_PACKET_TTL_MS
        val aad = Crypto.canonical("offline-connect/ip/v1", messageId, identity.deviceId, recipientId)
        val body = Base64.getEncoder().encodeToString(Crypto.seal(recipientKey, packet, aad))
        val kind = Kind.INTERNET_PACKET
        val signed = Frame.Data.signedBytes(messageId, kind, identity.deviceId, identity.publicKeyB64, recipientId, expiresAt, body)
        val signature = Base64.getEncoder().encodeToString(Crypto.sign(identity.privateKey, signed))
        return Frame.Data(messageId, kind, identity.deviceId, identity.publicKeyB64, recipientId, expiresAt, body, signature)
    }

    /** Call after validating the signed envelope. */
    fun open(identity: Identity, frame: Frame.Data): ByteArray {
        require(frame.kind == Kind.INTERNET_PACKET && frame.recipientId == identity.deviceId)
        val aad = Crypto.canonical("offline-connect/ip/v1", frame.messageId, frame.senderId, frame.recipientId)
        return Crypto.open(identity.privateKey, identity.publicKey, Base64.getDecoder().decode(frame.body), aad)
    }
}
