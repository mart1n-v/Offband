package dev.offlineconnect.data

import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import dev.offlineconnect.crypto.Crypto
import dev.offlineconnect.identity.Identity
import dev.offlineconnect.proto.EVERYONE
import dev.offlineconnect.proto.Frame
import dev.offlineconnect.proto.Kind
import dev.offlineconnect.proto.MAX_TEXT_BYTES
import dev.offlineconnect.proto.MESSAGE_TTL_MS
import dev.offlineconnect.proto.utf8Size
import java.util.Base64
import java.util.UUID

enum class Origin { LOCAL, REMOTE }

data class StoredMessage(
    val id: String,
    val kind: Kind,
    val senderId: String,
    val senderKey: String,
    val recipientId: String,
    val expiresAt: Long,
    val body: String,
    val signature: String,
    /** Readable text when this phone may read it (own messages, broadcasts, DIRECT addressed here). */
    val plainText: String?,
    val origin: Origin,
    val storedAt: Long,
    val receivedFrom: String?,
    /** Debug: transport and PHY it arrived over, e.g. "BLE long range · LE Coded (S8 requested)". */
    val receivedVia: String? = null,
) {
    fun isExpired(now: Long) = expiresAt <= now

    fun toFrame() = Frame.Data(id, kind, senderId, senderKey, recipientId, expiresAt, body, signature)

    fun sameContentAs(f: Frame.Data) = toFrame() == f
}

data class Receipt(val peerId: String, val receivedAt: Long, val via: String? = null)

data class MessageWithReceipts(val message: StoredMessage, val receipts: List<Receipt>)

sealed interface StoreResult {
    data class Stored(val message: StoredMessage) : StoreResult
    data class Duplicate(val message: StoredMessage) : StoreResult
    data class Conflict(val existing: StoredMessage) : StoreResult
}

/**
 * Durable queue + per-peer receipts. The message ID is the primary key, which makes storing a
 * repeat copy idempotent across relays, retries and app restarts.
 */
class MessageStore(private val db: Db) {
    private val b64 = Base64.getEncoder()

    /**
     * Signs (and for DIRECT, encrypts) a new message and commits it. The caller shows "Queued" only
     * after this returns. [recipient] is null for a public broadcast.
     */
    fun queueText(identity: Identity, recipient: Person?, text: String, now: Long): StoredMessage {
        require(text.isNotEmpty()) { "Message is empty" }
        require(utf8Size(text) <= MAX_TEXT_BYTES) { "Message exceeds $MAX_TEXT_BYTES bytes" }
        require(recipient?.id != identity.deviceId) { "Pick someone else" }
        val id = UUID.randomUUID().toString()
        return if (recipient == null) {
            insertLocal(identity, id, Kind.BROADCAST, EVERYONE, text, plainText = text, now)
        } else {
            val sealed = Crypto.seal(
                Base64.getDecoder().decode(recipient.publicKey),
                text.toByteArray(Charsets.UTF_8),
                Frame.Data.aad(id, identity.deviceId, recipient.id),
            )
            insertLocal(identity, id, Kind.DIRECT, recipient.id, b64.encodeToString(sealed), plainText = text, now)
        }
    }

    /** "I am here, this is my name and key": spread to everyone so they can message us later. */
    fun queueAnnounce(identity: Identity, now: Long): StoredMessage =
        insertLocal(identity, UUID.randomUUID().toString(), Kind.ANNOUNCE, EVERYONE, identity.name, identity.name, now)

    private fun insertLocal(
        identity: Identity, id: String, kind: Kind, recipientId: String, body: String, plainText: String, now: Long,
    ): StoredMessage {
        val expiresAt = now + MESSAGE_TTL_MS
        val signature = Crypto.sign(
            identity.privateKey,
            Frame.Data.signedBytes(id, kind, identity.deviceId, identity.publicKeyB64, recipientId, expiresAt, body),
        )
        val msg = StoredMessage(
            id, kind, identity.deviceId, identity.publicKeyB64, recipientId, expiresAt, body,
            b64.encodeToString(signature), plainText, Origin.LOCAL, now, null,
        )
        db.writableDatabase.insertOrThrow("messages", null, msg.toValues())
        return msg
    }

    /** Inserts a received, already verified DATA frame in one transaction. Returns after the commit. */
    fun storeIncoming(f: Frame.Data, fromPeer: String, plainText: String?, now: Long, via: String? = null): StoreResult {
        val w = db.writableDatabase
        w.beginTransaction()
        try {
            val existing = get(w, f.messageId)
            val result = when {
                existing == null -> {
                    val msg = StoredMessage(
                        f.messageId, f.kind, f.senderId, f.senderKey, f.recipientId, f.expiresAt, f.body,
                        f.signature, plainText, Origin.REMOTE, now, fromPeer, via,
                    )
                    w.insertOrThrow("messages", null, msg.toValues())
                    StoreResult.Stored(msg)
                }
                existing.sameContentAs(f) -> StoreResult.Duplicate(existing)
                else -> StoreResult.Conflict(existing)
            }
            w.setTransactionSuccessful()
            return result
        } finally {
            w.endTransaction()
        }
    }

    fun get(id: String): StoredMessage? = get(db.readableDatabase, id)

    /**
     * Messages to offer an authenticated peer: unexpired, not addressed only to this phone (those
     * stay in the inbox), with no receipt from that peer, and not handed back to the device that
     * wrote it or the peer it came from (both already hold it). Broadcasts and announcements are
     * addressed to everyone, so they keep spreading. Own messages go first, then the newest, so a
     * fresh message isn't stuck behind everything this phone carries; announcements go last.
     */
    fun pendingFor(peerId: String, selfId: String, now: Long): List<StoredMessage> =
        db.readableDatabase.rawQuery(
            """
            SELECT * FROM messages m
            WHERE m.expires_at > ?
              AND m.recipient_id != ?
              AND m.sender_id != ?
              AND (m.received_from IS NULL OR m.received_from != ?)
              AND NOT EXISTS (SELECT 1 FROM receipts r WHERE r.message_id = m.id AND r.peer_id = ?)
            ORDER BY CASE m.kind WHEN 'ANNOUNCE' THEN 1 ELSE 0 END,
                     CASE m.origin WHEN 'LOCAL' THEN 0 ELSE 1 END,
                     m.stored_at DESC
            LIMIT 200
            """.trimIndent(),
            arrayOf(now.toString(), selfId, peerId, peerId, peerId),
        ).use { c -> c.messages() }

    fun hasReceipt(messageId: String, peerId: String): Boolean =
        db.readableDatabase.rawQuery(
            "SELECT 1 FROM receipts WHERE message_id = ? AND peer_id = ?",
            arrayOf(messageId, peerId),
        ).use { it.moveToFirst() }

    fun addReceipt(messageId: String, peerId: String, now: Long, via: String? = null): ReceiptResult {
        val w = db.writableDatabase
        w.beginTransaction()
        try {
            val before = receiptCount(w, messageId)
            val values = ContentValues().apply {
                put("message_id", messageId)
                put("peer_id", peerId)
                put("received_at", now)
                put("via", via)
            }
            val inserted = w.insertWithOnConflict("receipts", null, values, SQLiteDatabase.CONFLICT_IGNORE) != -1L
            w.setTransactionSuccessful()
            return ReceiptResult(inserted = inserted, first = inserted && before == 0)
        } finally {
            w.endTransaction()
        }
    }

    data class ReceiptResult(val inserted: Boolean, val first: Boolean)

    /** Own or carried user messages that no peer has taken yet. */
    fun countPending(selfId: String, now: Long): Int =
        db.readableDatabase.rawQuery(
            """
            SELECT COUNT(*) FROM messages m
            WHERE m.expires_at > ? AND m.recipient_id != ? AND m.kind != 'ANNOUNCE'
              AND NOT EXISTS (SELECT 1 FROM receipts r WHERE r.message_id = m.id)
            """.trimIndent(),
            arrayOf(now.toString(), selfId),
        ).use { if (it.moveToFirst()) it.getInt(0) else 0 }

    /** For the per-sender rate limit applied to strangers' messages. */
    fun countFromSenderSince(senderId: String, since: Long): Int =
        db.readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM messages WHERE sender_id = ? AND stored_at > ? AND origin = 'REMOTE'",
            arrayOf(senderId, since.toString()),
        ).use { if (it.moveToFirst()) it.getInt(0) else 0 }

    /** The newest announcement this phone made, to decide when to announce again. */
    fun latestOwnAnnounce(selfId: String): StoredMessage? =
        db.readableDatabase.rawQuery(
            "SELECT * FROM messages WHERE origin = 'LOCAL' AND kind = 'ANNOUNCE' AND sender_id = ? ORDER BY stored_at DESC LIMIT 1",
            arrayOf(selfId),
        ).use { it.messages().firstOrNull() }

    /**
     * Bounds what strangers can make this phone store. Expired messages carried for others are
     * deleted (received inbox entries are kept), then the oldest carried ones beyond [cap].
     */
    fun prune(selfId: String, now: Long, cap: Int): Int {
        val w = db.writableDatabase
        val carried = "origin = 'REMOTE' AND recipient_id != ? AND kind != 'BROADCAST'"
        var deleted = w.delete("messages", "$carried AND expires_at <= ?", arrayOf(selfId, now.toString()))
        deleted += w.delete(
            "messages",
            "id IN (SELECT id FROM messages WHERE $carried ORDER BY stored_at DESC LIMIT -1 OFFSET ?)",
            arrayOf(selfId, cap.toString()),
        )
        deleted += w.delete(
            "messages",
            "id IN (SELECT id FROM messages WHERE origin = 'REMOTE' AND kind = 'BROADCAST' ORDER BY stored_at DESC LIMIT -1 OFFSET ?)",
            arrayOf(cap.toString()),
        )
        return deleted
    }

    fun outbox(selfId: String): List<MessageWithReceipts> =
        withReceipts(
            "SELECT * FROM messages WHERE origin = 'LOCAL' AND kind != 'ANNOUNCE' AND sender_id = ? ORDER BY stored_at DESC LIMIT 200",
            selfId,
        )

    /** Private messages addressed here, plus public broadcasts from others. */
    fun inbox(selfId: String): List<MessageWithReceipts> =
        withReceipts(
            "SELECT * FROM messages WHERE origin = 'REMOTE' AND (recipient_id = ?1 OR kind = 'BROADCAST') " +
                "AND sender_id != ?1 ORDER BY stored_at DESC LIMIT 300",
            selfId,
        )

    fun carried(selfId: String): List<MessageWithReceipts> =
        withReceipts(
            "SELECT * FROM messages WHERE origin = 'REMOTE' AND recipient_id != ? AND kind != 'ANNOUNCE' " +
                "ORDER BY stored_at DESC LIMIT 200",
            selfId,
        )

    private fun withReceipts(sql: String, arg: String): List<MessageWithReceipts> {
        val r = db.readableDatabase
        val messages = r.rawQuery(sql, arrayOf(arg)).use { it.messages() }
        return messages.map { m ->
            val receipts = r.rawQuery(
                "SELECT peer_id, received_at, via FROM receipts WHERE message_id = ? ORDER BY received_at",
                arrayOf(m.id),
            ).use { c ->
                buildList { while (c.moveToNext()) add(Receipt(c.getString(0), c.getLong(1), if (c.isNull(2)) null else c.getString(2))) }
            }
            MessageWithReceipts(m, receipts)
        }
    }

    private fun receiptCount(d: SQLiteDatabase, messageId: String): Int =
        d.rawQuery("SELECT COUNT(*) FROM receipts WHERE message_id = ?", arrayOf(messageId))
            .use { if (it.moveToFirst()) it.getInt(0) else 0 }

    private fun get(d: SQLiteDatabase, id: String): StoredMessage? =
        d.rawQuery("SELECT * FROM messages WHERE id = ?", arrayOf(id)).use { it.messages().firstOrNull() }

    private fun StoredMessage.toValues() = ContentValues().apply {
        put("id", id)
        put("kind", kind.name)
        put("sender_id", senderId)
        put("sender_key", senderKey)
        put("recipient_id", recipientId)
        put("expires_at", expiresAt)
        put("body", body)
        put("signature", signature)
        put("plain_text", plainText)
        put("origin", origin.name)
        put("stored_at", storedAt)
        put("received_from", receivedFrom)
        put("received_via", receivedVia)
    }

    private fun Cursor.messages(): List<StoredMessage> = buildList {
        fun str(col: String) = getString(getColumnIndexOrThrow(col))
        fun opt(col: String) = getColumnIndexOrThrow(col).let { if (isNull(it)) null else getString(it) }
        while (moveToNext()) {
            add(
                StoredMessage(
                    id = str("id"),
                    kind = Kind.valueOf(str("kind")),
                    senderId = str("sender_id"),
                    senderKey = str("sender_key"),
                    recipientId = str("recipient_id"),
                    expiresAt = getLong(getColumnIndexOrThrow("expires_at")),
                    body = str("body"),
                    signature = str("signature"),
                    plainText = opt("plain_text"),
                    origin = Origin.valueOf(str("origin")),
                    storedAt = getLong(getColumnIndexOrThrow("stored_at")),
                    receivedFrom = opt("received_from"),
                    receivedVia = opt("received_via"),
                )
            )
        }
    }
}
