package dev.offlineconnect.identity

import android.content.Context
import android.util.AtomicFile
import dev.offlineconnect.crypto.Crypto
import dev.offlineconnect.proto.MAX_NAME_BYTES
import dev.offlineconnect.proto.utf8Size
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONObject
import java.io.File
import java.security.PrivateKey
import java.util.Base64

/**
 * This phone's identity in the open network: a key pair it generated itself and a display name its
 * owner chose. The device ID is derived from the public key, so nobody can claim it without the
 * private key, and nothing has to be provisioned in advance.
 */
class Identity(val name: String, val publicKey: ByteArray, val privateKey: PrivateKey) {
    val deviceId: String = Crypto.deviceIdOf(publicKey)
    val publicKeyB64: String = Base64.getEncoder().encodeToString(publicKey)

    /** Short code shown next to names, since names are not unique. */
    val shortId: String get() = shortId(deviceId)

    companion object {
        fun shortId(deviceId: String) = deviceId.take(6)

        fun validateName(name: String): String {
            val trimmed = name.trim()
            require(trimmed.isNotEmpty()) { "Enter a name" }
            require(utf8Size(trimmed) <= MAX_NAME_BYTES) { "Name is too long" }
            return trimmed
        }
    }
}

/** Keeps the identity in app-private storage (excluded from backups). */
class IdentityStore(context: Context) {
    private val file = AtomicFile(File(context.filesDir, FILE_NAME))
    private val state = MutableStateFlow(load())

    val identity: StateFlow<Identity?> = state
    val current: Identity? get() = state.value

    /** Creates a new key pair on first use; afterwards only the display name changes. */
    fun setName(name: String): Identity {
        val clean = Identity.validateName(name)
        val existing = state.value
        val updated = if (existing != null) {
            Identity(clean, existing.publicKey, existing.privateKey)
        } else {
            val pair = Crypto.generateKeyPair()
            Identity(clean, pair.public.encoded, pair.private)
        }
        write(updated)
        state.value = updated
        return updated
    }

    /** Forgets the key pair: the phone becomes a new, unknown person to everyone else. */
    fun reset() {
        file.delete()
        state.value = null
    }

    private fun write(identity: Identity) {
        val enc = Base64.getEncoder()
        val json = JSONObject()
            .put("format", 1)
            .put("name", identity.name)
            .put("publicKey", enc.encodeToString(identity.publicKey))
            .put("privateKey", enc.encodeToString(identity.privateKey.encoded))
            .toString()
        val out = file.startWrite()
        try {
            out.write(json.toByteArray(Charsets.UTF_8))
            file.finishWrite(out)
        } catch (e: Exception) {
            file.failWrite(out)
            throw e
        }
    }

    private fun load(): Identity? = try {
        if (!file.baseFile.exists()) {
            null
        } else {
            val o = JSONObject(String(file.readFully(), Charsets.UTF_8))
            val dec = Base64.getDecoder()
            Identity(
                o.getString("name"),
                dec.decode(o.getString("publicKey")),
                Crypto.privateKey(dec.decode(o.getString("privateKey"))),
            )
        }
    } catch (e: Exception) {
        null
    }

    companion object {
        const val FILE_NAME = "identity.json"
    }
}
