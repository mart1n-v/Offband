package dev.offlineconnect.proto

import dev.offlineconnect.crypto.Crypto
import org.json.JSONException
import org.json.JSONObject
import java.util.Base64

/** Version 3: signed session keys and authenticated control frames. */
const val PROTOCOL_VERSION = 3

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

    /** Encrypted for a single SMS gateway or the original requester, respectively. */
    SMS_REQUEST,
    SMS_AUTO_REQUEST,
    SMS_RESULT,
    /** A signed, short-lived availability advertisement. */
    SMS_AVAILABILITY,
    INTERNET_INVITE,
    INTERNET_PACKET;

    internal val isInternet get() = this == INTERNET_INVITE || this == INTERNET_PACKET
    val sealed get() = this == DIRECT || this == SMS_REQUEST || this == SMS_AUTO_REQUEST || this == SMS_RESULT ||
        isInternet
    val ttlMs get() = when (this) {
        SMS_REQUEST, SMS_AUTO_REQUEST -> SMS_REQUEST_TTL_MS
        SMS_AVAILABILITY -> SMS_AVAILABILITY_TTL_MS
        INTERNET_INVITE -> INTERNET_INVITE_TTL_MS
        INTERNET_PACKET -> INTERNET_PACKET_TTL_MS
        else -> MESSAGE_TTL_MS
    }
}

private val b64 = Base64.getEncoder()
private val unb64 = Base64.getDecoder()

sealed interface Frame {
    val type: String

    /** Binds an ephemeral session key to this link and the device's long-term identity. */
    class Hello(
        val deviceId: String,
        val publicKey: ByteArray,
        val name: String,
        val ephemeralKey: ByteArray,
        val signature: ByteArray,
    ) : Frame {
        override val type get() = "HELLO"
    }

    /**
     * A signed, store-and-forward message. [body] is base64 ciphertext for sealed kinds, the
     * text for BROADCAST, and the display name for ANNOUNCE. Every relay verifies the signature.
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
            // Existing queued DATA stays valid across upgrades to the link protocol.
            ): ByteArray = Crypto.canonical(
                "offline-connect/v2/data", messageId, kind.name, senderId, senderKey, recipientId, expiresAt, body,
            )

            /** Associated data for DIRECT ciphertext: binds it to this message's header. */
            fun aad(messageId: String, senderId: String, recipientId: String): ByteArray =
                Crypto.canonical("offline-connect/v2/direct", messageId, senderId, recipientId)
        }
    }

    class AuthenticatedControl(val control: Control, val counter: Long, val tag: ByteArray) : Frame {
        override val type get() = control.type
    }
}

sealed class Control(val type: String) {
    open val messageId: String? get() = null

    class Ack(override val messageId: String) : Control("ACK")
    class Busy(override val messageId: String) : Control("BUSY")
    data object Ping : Control("PING")
    data object Pong : Control("PONG")

    sealed class ProbeControl(type: String, override val messageId: String, val timestampMs: Long) : Control(type)
    class Probe(id: String, sentAtMs: Long) : ProbeControl("PROBE", id, sentAtMs)
    class ProbeReceipt(id: String, receivedAtMs: Long) : ProbeControl("PROBE_RECEIPT", id, receivedAtMs)
}

class ProtocolException(message: String) : Exception(message)

/** One UTF-8 JSON object per BLE protocol frame. */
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
                o.put("ephemeralKey", b64.encodeToString(frame.ephemeralKey))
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
            is Frame.AuthenticatedControl -> {
                val control = frame.control
                control.messageId?.let { o.put("messageId", it) }
                if (control is Control.ProbeControl) o.put("timestampMs", control.timestampMs)
                o.put("counter", frame.counter)
                o.put("tag", b64.encodeToString(frame.tag))
            }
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
                Frame.Hello(deviceId, o.bytes("publicKey"), name, o.bytes("ephemeralKey"), o.bytes("signature"))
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
                if (kind.sealed) {
                    if (!isValidDeviceId(recipientId)) throw ProtocolException("invalid recipientId")
                } else if (recipientId != EVERYONE) {
                    throw ProtocolException("$kind must be addressed to everyone")
                }
                val expires = o.opt("expiresAt")
                if (expires !is Number || expires.toDouble() != expires.toLong().toDouble()) {
                    throw ProtocolException("invalid expiresAt")
                }
                val body = o.str("body")
                if (body.isEmpty()) throw ProtocolException("empty body")
                val limit = when (kind) {
                    Kind.DIRECT, Kind.SMS_REQUEST, Kind.SMS_AUTO_REQUEST, Kind.SMS_RESULT, Kind.INTERNET_INVITE -> (MAX_TEXT_BYTES + 256) * 4 / 3 + 4
                    Kind.INTERNET_PACKET -> (INTERNET_MTU + 256) * 4 / 3 + 4
                    Kind.BROADCAST -> MAX_TEXT_BYTES
                    Kind.ANNOUNCE -> MAX_NAME_BYTES
                    Kind.SMS_AVAILABILITY -> if (body == SMS_RELAY_READY || body == SMS_RELAY_UNAVAILABLE) {
                        SMS_RELAY_UNAVAILABLE.length
                    } else throw ProtocolException("invalid SMS availability")
                }
                if (utf8Size(body) > limit) throw ProtocolException("body too large")
                val senderKey = o.str("senderKey")
                val signature = o.str("signature")
                o.bytes("senderKey")
                o.bytes("signature")
                Frame.Data(o.messageId(), kind, senderId, senderKey, recipientId, expires.toLong(), body, signature)
            }
            "ACK" -> o.authenticated(Control.Ack(o.messageId()))
            "BUSY" -> o.authenticated(Control.Busy(o.messageId()))
            "PING" -> o.authenticated(Control.Ping)
            "PONG" -> o.authenticated(Control.Pong)
            "PROBE" -> o.authenticated(Control.Probe(o.messageId(), o.probeTimestamp()))
            "PROBE_RECEIPT" -> o.authenticated(Control.ProbeReceipt(o.messageId(), o.probeTimestamp()))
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

    private fun JSONObject.authenticated(control: Control): Frame.AuthenticatedControl {
        val value = opt("counter")
        if (value !is Int && value !is Long) throw ProtocolException("invalid control counter")
        val counter = (value as Number).toLong()
        if (counter <= 0) throw ProtocolException("invalid control counter")
        val tag = bytes("tag")
        if (tag.size != 32) throw ProtocolException("invalid control tag")
        return Frame.AuthenticatedControl(control, counter, tag)
    }

    private fun JSONObject.probeTimestamp(): Long {
        val value = opt("timestampMs")
        if (value !is Int && value !is Long) throw ProtocolException("invalid probe timestamp")
        val timestamp = (value as Number).toLong()
        if (timestamp <= 0) throw ProtocolException("invalid probe timestamp")
        return timestamp
    }
}
