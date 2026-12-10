package dev.offlineconnect.proto

import dev.offlineconnect.crypto.Crypto
import java.security.KeyPair
import java.security.MessageDigest

/** Directional MAC keys and replay protection for one authenticated BLE link. */
class ControlSession private constructor(private val txKey: ByteArray, private val rxKey: ByteArray) {
    private var sent = 0L
    private var received = 0L

    fun protect(control: Control): Frame.AuthenticatedControl {
        val counter = ++sent
        return Frame.AuthenticatedControl(control, counter, tag(txKey, control, counter))
    }

    fun verify(frame: Frame.AuthenticatedControl): Boolean {
        if (frame.counter <= received || !MessageDigest.isEqual(frame.tag, tag(rxKey, frame.control, frame.counter))) {
            return false
        }
        received = frame.counter
        return true
    }

    private fun tag(key: ByteArray, control: Control, counter: Long): ByteArray {
        val header = Crypto.canonical("offline-connect/v3/control", counter, control.type, control.messageId.orEmpty())
        val bytes = if (control is Control.ProbeControl) header + Crypto.canonical(control.timestampMs) else header
        return Crypto.hmacSha256(key, bytes)
    }

    companion object {
        /** Call only after verifying the peer's HELLO signature. */
        fun establish(
            localKey: KeyPair, localId: String, remote: Frame.Hello, token: ByteArray, direction: Direction,
        ): ControlSession {
            val localPublic = localKey.public.encoded
            val transcript = if (direction == Direction.INITIATOR) {
                Crypto.canonical(localId, localPublic, remote.deviceId, remote.ephemeralKey)
            } else {
                Crypto.canonical(remote.deviceId, remote.ephemeralKey, localId, localPublic)
            }
            val shared = Crypto.agree(localKey.private, Crypto.publicKey(remote.ephemeralKey))
            val keys = Crypto.hkdf(shared, token, Crypto.canonical("offline-connect/v3/session", transcript), 64)
            val initiatorKey = keys.copyOfRange(0, 32)
            val acceptorKey = keys.copyOfRange(32, 64)
            return if (direction == Direction.INITIATOR) ControlSession(initiatorKey, acceptorKey)
            else ControlSession(acceptorKey, initiatorKey)
        }
    }
}
