package dev.offlineconnect.proto

import dev.offlineconnect.crypto.Crypto
import org.json.JSONException
import org.json.JSONObject
import java.util.Base64

/** Version 2: open network. Identities are self-generated key pairs; there is no group secret. */
const val PROTOCOL_VERSION = 2

/** Maximum UTF-8 size of a message text (before encryption). */
const val MAX_TEXT_BYTES = 1024

/** Maximum UTF-8 size of a display name. */
const val MAX_NAME_BYTES = 48

/** Hard cap on an incoming frame before it is parsed. */
const val MAX_FRAME_BYTES = 8 * 1024

/** Forwarding lifetime of a newly queued message. */
const val MESSAGE_TTL_MS = 24L * 60 * 60 * 1000

/** Recipient of public broadcasts and presence announcements. */
const val EVERYONE = "*"

private val DEVICE_ID = Regex("^[0-9a-f]{16}$")
private val MESSAGE_ID = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")

fun isValidDeviceId(id: String): Boolean = DEVICE_ID.matches(id)
fun isValidMessageId(id: String): Boolean = MESSAGE_ID.matches(id)
fun utf8Size(text: String): Int = text.toByteArray(Charsets.UTF_8).size

enum class Kind {
    /** Private text, sealed to the recipient's public key. Relays cannot read it. */
    DIRECT,

    /** Public text for everyone the message reaches. */
    BROADCAST,

    /** "I exist": a sender's display name and key, so others can message it later. */
    ANNOUNCE,
}

private val b64 = Base64.getEncoder()
private val unb64 = Base64.getDecoder()

sealed interface Frame {
    val type: String

    /** Proves possession of [publicKey]'s private key on this specific Nearby connection. */
    class Hello(val deviceId: String, val publicKey: ByteArray, val name: String, val signature: ByteArray) : Frame {
        override val type get() = "HELLO"
    }

    /**
     * A signed, store-and-forward message. [body] is base64 ciphertext for DIRECT, the text for
     * BROADCAST, and the display name for ANNOUNCE. Every relay verifies the signature.
     */
    data class Data(
        val messageId: String,
        val kind: Kind,
        val senderId: String,
        val senderKey: String,
        val recipientId: String,
        /** Unix epoch milliseconds. */
        val expiresAt: Long,
        val body: String,
        val signature: String,
    ) : Frame {
        override val type get() = "DATA"

        fun signedBytes(): ByteArray = signedBytes(messageId, kind, senderId, senderKey, recipientId, expiresAt, body)

        fun verify(): Boolean =
            Crypto.deviceIdOf(unb64.decode(senderKey)) == senderId &&
                Crypto.verify(unb64.decode(senderKey), signedBytes(), unb64.decode(signature))

        companion object {
            fun signedBytes(
                messageId: String, kind: Kind, senderId: String, senderKey: String,
                recipientId: String, expiresAt: Long, body: String,
            ): ByteArray = Crypto.canonical(
                "offline-connect/v2/data", messageId, kind.name, senderId, senderKey, recipientId, expiresAt, body,
            )

            /** Associated data for DIRECT ciphertext: binds it to this message's header. */
            fun aad(messageId: String, senderId: String, recipientId: String): ByteArray =
                Crypto.canonical("offline-connect/v2/direct", messageId, senderId, recipientId)
        }
    }

    data class Ack(val messageId: String) : Frame {
        override val type get() = "ACK"
    }

    /** Liveness probe on an idle link; the peer answers with [Pong]. Carries no data. */
    data object Ping : Frame {
        override val type get() = "PING"
    }

    data object Pong : Frame {
        override val type get() = "PONG"
    }
}

class ProtocolException(message: String) : Exception(message)

/** One UTF-8 JSON object per Nearby byte payload. */
object FrameCodec {

    fun encode(frame: Frame): ByteArray {
        val o = JSONObject()
        o.put("v", PROTOCOL_VERSION)
        o.put("type", frame.type)
        when (frame) {
            is Frame.Hello -> {
                o.put("deviceId", frame.deviceId)
                o.put("publicKey", b64.encodeToString(frame.publicKey))
                o.put("name", frame.name)
                o.put("signature", b64.encodeToString(frame.signature))
            }
            is Frame.Data -> {
                o.put("messageId", frame.messageId)
                o.put("kind", frame.kind.name)
                o.put("senderId", frame.senderId)
                o.put("senderKey", frame.senderKey)
                o.put("recipientId", frame.recipientId)
                o.put("expiresAt", frame.expiresAt)
                o.put("body", frame.body)
                o.put("signature", frame.signature)
            }
            is Frame.Ack -> o.put("messageId", frame.messageId)
            Frame.Ping, Frame.Pong -> Unit
        }
        return o.toString().toByteArray(Charsets.UTF_8)
    }

    /** Parses and structurally validates a frame. Signatures and expiry are checked by the receiver. */
    fun decode(bytes: ByteArray): Frame {
        if (bytes.size > MAX_FRAME_BYTES) throw ProtocolException("frame too large (${bytes.size} bytes)")
        val o = try {
            JSONObject(String(bytes, Charsets.UTF_8))
        } catch (e: JSONException) {
            throw ProtocolException("malformed JSON")
        }
        val v = o.opt("v")
        if (v !is Number || v.toDouble() != PROTOCOL_VERSION.toDouble()) {
            throw ProtocolException("unsupported protocol version $v")
        }
        return when (val type = o.str("type")) {
            "HELLO" -> {
                val deviceId = o.str("deviceId")
                if (!isValidDeviceId(deviceId)) throw ProtocolException("invalid deviceId")
                val name = o.str("name").trim()
                if (name.isEmpty() || utf8Size(name) > MAX_NAME_BYTES) throw ProtocolException("invalid name")
                Frame.Hello(deviceId, o.bytes("publicKey"), name, o.bytes("signature"))
            }
            "DATA" -> {
                val kind = try {
                    Kind.valueOf(o.str("kind"))
                } catch (e: IllegalArgumentException) {
                    throw ProtocolException("unknown kind")
                }
                val senderId = o.str("senderId")
                val recipientId = o.str("recipientId")
                if (!isValidDeviceId(senderId)) throw ProtocolException("invalid senderId")
                when (kind) {
                    Kind.DIRECT -> if (!isValidDeviceId(recipientId)) throw ProtocolException("invalid recipientId")
                    else -> if (recipientId != EVERYONE) throw ProtocolException("$kind must be addressed to everyone")
                }
                val expires = o.opt("expiresAt")
                if (expires !is Number || expires.toDouble() != expires.toLong().toDouble()) {
                    throw ProtocolException("invalid expiresAt")
                }
                val body = o.str("body")
                if (body.isEmpty()) throw ProtocolException("empty body")
                val limit = when (kind) {
                    Kind.DIRECT -> (MAX_TEXT_BYTES + 256) * 4 / 3 + 4 // base64 of ciphertext + header
                    Kind.BROADCAST -> MAX_TEXT_BYTES
                    Kind.ANNOUNCE -> MAX_NAME_BYTES
                }
                if (utf8Size(body) > limit) throw ProtocolException("body too large")
                val senderKey = o.str("senderKey")
                val signature = o.str("signature")
                o.bytes("senderKey")
                o.bytes("signature")
                Frame.Data(o.messageId(), kind, senderId, senderKey, recipientId, expires.toLong(), body, signature)
            }
            "ACK" -> Frame.Ack(o.messageId())
            "PING" -> Frame.Ping
            "PONG" -> Frame.Pong
            else -> throw ProtocolException("unknown frame type $type")
        }
    }

    private fun JSONObject.str(key: String): String {
        val value = opt(key)
        if (value !is String) throw ProtocolException("missing or non-string field $key")
        return value
    }

    private fun JSONObject.bytes(key: String): ByteArray = try {
        unb64.decode(str(key)).also { if (it.isEmpty() || it.size > 256) throw ProtocolException("invalid $key") }
    } catch (e: IllegalArgumentException) {
        throw ProtocolException("invalid $key encoding")
    }

    private fun JSONObject.messageId(): String {
        val id = str("messageId")
        if (!isValidMessageId(id)) throw ProtocolException("invalid messageId")
        return id.lowercase()
    }
}
