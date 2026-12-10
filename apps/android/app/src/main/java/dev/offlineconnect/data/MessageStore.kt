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
import dev.offlineconnect.proto.MAP_REPORT_PREFIX
import dev.offlineconnect.proto.MapReport
import dev.offlineconnect.proto.SMS_AVAILABILITY_TTL_MS
import dev.offlineconnect.proto.SMS_RELAY_READY
import dev.offlineconnect.proto.SMS_RELAY_UNAVAILABLE
import dev.offlineconnect.proto.SmsReport
import dev.offlineconnect.proto.SmsRequest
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

internal data class MapReportEntry(
    val id: String,
    val senderId: String,
    val report: MapReport,
    val expiresAt: Long,
    val isLocal: Boolean,
    val handedOff: Boolean,
)

sealed interface StoreResult {
    data class Stored(val message: StoredMessage) : StoreResult
    data class Duplicate(val message: StoredMessage) : StoreResult
    data class Conflict(val existing: StoredMessage) : StoreResult
    data object Full : StoreResult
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
        return if (recipient == null) {
            insertLocal(identity, UUID.randomUUID().toString(), Kind.BROADCAST, EVERYONE, text, plainText = text, now)
        } else queueSealed(identity, recipient, Kind.DIRECT, text, now)
    }

    internal fun queueMapReport(identity: Identity, report: MapReport, now: Long): StoredMessage {
        val body = report.encode()
        require(utf8Size(body) <= MAX_TEXT_BYTES)
        return insertLocal(
            identity, UUID.randomUUID().toString(), Kind.BROADCAST, EVERYONE, body, body, now,
            expiresAt = now + report.category.ttlMs,
        )
    }

    internal fun activeMapReports(selfId: String, now: Long): List<MapReportEntry> = db.readableDatabase.rawQuery(
        """
        SELECT m.id, m.sender_id, m.body, m.expires_at, m.origin,
               EXISTS (SELECT 1 FROM receipts r WHERE r.message_id = m.id) AS handed_off
        FROM messages m
        WHERE m.kind = 'BROADCAST' AND m.expires_at > ?
          AND ((m.origin = 'LOCAL' AND m.sender_id = ?) OR m.origin = 'REMOTE')
          AND instr(m.body, ?) = 1
        ORDER BY m.stored_at DESC, m.id DESC
        LIMIT 1000
        """.trimIndent(),
        arrayOf(now.toString(), selfId, MAP_REPORT_PREFIX),
    ).use { cursor ->
        buildList {
            while (cursor.moveToNext()) {
                val report = MapReport.decode(cursor.getString(2)) ?: continue
                add(MapReportEntry(
                    id = cursor.getString(0),
                    senderId = cursor.getString(1),
                    report = report,
                    expiresAt = cursor.getLong(3),
                    isLocal = cursor.getString(4) == Origin.LOCAL.name,
                    handedOff = cursor.getInt(5) != 0,
                ))
            }
        }
    }

    internal fun queueAutomaticSms(identity: Identity, gateway: Person, request: SmsRequest, now: Long, expiresAt: Long) =
        queueSealed(identity, gateway, Kind.SMS_AUTO_REQUEST, request.encode(), now, expiresAt)

    internal fun announceSmsRelay(identity: Identity, available: Boolean, now: Long) {
        val body = if (available) SMS_RELAY_READY else SMS_RELAY_UNAVAILABLE
        insertLocal(identity, UUID.randomUUID().toString(), Kind.SMS_AVAILABILITY, EVERYONE, body, body, now)
    }

    internal fun lastSmsRelayAnnouncement(selfId: String): StoredMessage? = db.readableDatabase.rawQuery(
        "SELECT * FROM messages WHERE kind = 'SMS_AVAILABILITY' AND origin = 'LOCAL' AND sender_id = ? " +
            "ORDER BY expires_at DESC, id DESC LIMIT 1",
        arrayOf(selfId),
    ).use { it.messages().firstOrNull() }

    internal fun availableSmsRelays(selfId: String, now: Long): List<StoredMessage> = db.readableDatabase.rawQuery(
        """
        SELECT * FROM messages m
        WHERE m.kind = 'SMS_AVAILABILITY' AND m.sender_id != ? AND m.origin = 'REMOTE'
          AND m.body = ? AND m.expires_at > ? AND m.stored_at > ?
          AND NOT EXISTS (
              SELECT 1 FROM messages newer
              WHERE newer.kind = m.kind AND newer.sender_id = m.sender_id
                AND (newer.expires_at > m.expires_at OR (newer.expires_at = m.expires_at AND newer.id > m.id))
          )
        """.trimIndent(),
        arrayOf(selfId, SMS_RELAY_READY, now.toString(), (now - SMS_AVAILABILITY_TTL_MS).toString()),
    ).use { it.messages() }

    internal fun queueSmsReport(identity: Identity, request: StoredMessage, report: SmsReport, now: Long) =
        queueSealed(
            identity, Person(request.senderId, Identity.shortId(request.senderId), request.senderKey, request.storedAt, null),
            Kind.SMS_RESULT, report.encode(), now,
        )

    private fun queueSealed(
        identity: Identity, person: Person, kind: Kind, text: String, now: Long, expiresAt: Long = now + kind.ttlMs,
    ): StoredMessage {
        require(person.id != identity.deviceId && kind.sealed && utf8Size(text) <= MAX_TEXT_BYTES)
        val id = UUID.randomUUID().toString()
        val sealed = Crypto.seal(
            Base64.getDecoder().decode(person.publicKey), text.toByteArray(Charsets.UTF_8),
            Frame.Data.aad(id, identity.deviceId, person.id),
        )
        return insertLocal(identity, id, kind, person.id, b64.encodeToString(sealed), text, now, expiresAt)
    }

    /** "I am here, this is my name and key": spread to everyone so they can message us later. */
    fun queueAnnounce(identity: Identity, now: Long): StoredMessage =
        insertLocal(identity, UUID.randomUUID().toString(), Kind.ANNOUNCE, EVERYONE, identity.name, identity.name, now)

    private fun insertLocal(
        identity: Identity, id: String, kind: Kind, recipientId: String, body: String, plainText: String, now: Long,
        expiresAt: Long = now + kind.ttlMs,
    ): StoredMessage {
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
    fun storeIncoming(
        f: Frame.Data, fromPeer: String, selfId: String, plainText: String?, now: Long, cap: Int, via: String? = null,
    ): StoreResult {
        val w = db.writableDatabase
        w.beginTransaction()
        try {
            val existing = get(w, f.messageId)
            val result = when {
                existing != null -> if (existing.sameContentAs(f)) StoreResult.Duplicate(existing) else StoreResult.Conflict(existing)
                f.recipientId != selfId && !hasRoom(w, f.kind, selfId, now, cap) -> StoreResult.Full
                else -> {
                    val msg = StoredMessage(
                        f.messageId, f.kind, f.senderId, f.senderKey, f.recipientId, f.expiresAt, f.body,
                        f.signature, plainText, Origin.REMOTE, now, fromPeer, via,
                    )
                    w.insertOrThrow("messages", null, msg.toValues())
                    StoreResult.Stored(msg)
                }
            }
            w.setTransactionSuccessful()
            return result
        } finally {
            w.endTransaction()
        }
    }

    private fun hasRoom(w: SQLiteDatabase, kind: Kind, selfId: String, now: Long, cap: Int): Boolean {
        val (bucket, args) = if (kind == Kind.BROADCAST) {
            REMOTE_BROADCASTS to arrayOf(now.toString())
        } else {
            CARRIED to arrayOf(selfId, now.toString())
        }
        return w.rawQuery("SELECT COUNT(*) FROM messages WHERE $bucket AND expires_at > ?", args)
            .use { it.moveToFirst() && it.getInt(0) < cap }
    }

    fun get(id: String): StoredMessage? = get(db.readableDatabase, id)

    /**
     * Messages to offer an authenticated peer: unexpired, not addressed only to this phone (those
     * stay in the inbox), with no receipt from that peer, and not handed back to the device that
     * wrote it or the peer it came from (both already hold it). Broadcasts and announcements are
     * addressed to everyone, so they keep spreading. Direct delivery goes first, then queued
     * texts, then announcements. Older messages go first within each group.
     */
    fun pendingFor(
        peerId: String, selfId: String, now: Long, limit: Int, offset: Int, recipientOnly: Boolean,
    ): List<StoredMessage> =
        db.readableDatabase.rawQuery(
            """
            SELECT * FROM messages m
            WHERE m.expires_at > ?
              AND m.recipient_id != ?
              AND m.sender_id != ?
              AND (m.received_from IS NULL OR m.received_from != ?)
              AND NOT EXISTS (SELECT 1 FROM receipts r WHERE r.message_id = m.id AND r.peer_id = ?)
              AND (? = '0' OR m.recipient_id = ?)
            ORDER BY CASE WHEN m.recipient_id = ? THEN 0
                          WHEN m.kind IN ('SMS_REQUEST', 'SMS_AUTO_REQUEST', 'SMS_RESULT', 'SMS_AVAILABILITY') THEN 1
                          WHEN m.kind = 'ANNOUNCE' THEN 3 ELSE 2 END,
                     m.stored_at, m.id
            LIMIT ? OFFSET ?
            """.trimIndent(),
            arrayOf(
                now.toString(), selfId, peerId, peerId, peerId, if (recipientOnly) "1" else "0",
                peerId, peerId, limit.toString(), offset.toString(),
            ),
        ).use { c -> c.messages() }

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
            WHERE m.expires_at > ? AND m.recipient_id != ? AND m.kind NOT IN ('ANNOUNCE', 'SMS_AVAILABILITY')
              AND NOT EXISTS (SELECT 1 FROM receipts r WHERE r.message_id = m.id)
            """.trimIndent(),
            arrayOf(now.toString(), selfId),
        ).use { if (it.moveToFirst()) it.getInt(0) else 0 }

    /** For the per-sender rate limit applied to strangers' messages. */
    fun countFromSenderSince(senderId: String, since: Long, availability: Boolean): Int =
        db.readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM messages WHERE sender_id = ? AND stored_at > ? AND origin = 'REMOTE' " +
                "AND kind ${if (availability) "=" else "!="} 'SMS_AVAILABILITY'",
            arrayOf(senderId, since.toString()),
        ).use { if (it.moveToFirst()) it.getInt(0) else 0 }

    /** The newest announcement this phone made, to decide when to announce again. */
    fun latestOwnAnnounce(selfId: String): StoredMessage? =
        db.readableDatabase.rawQuery(
            "SELECT * FROM messages WHERE origin = 'LOCAL' AND kind = 'ANNOUNCE' AND sender_id = ? ORDER BY stored_at DESC LIMIT 1",
            arrayOf(selfId),
        ).use { it.messages().firstOrNull() }

    /**
     * Frees expired relay storage. Keep recent public inbox entries, while preserving all
     * unexpired messages for which this phone may already have sent a storage acknowledgement.
     */
    fun prune(selfId: String, now: Long, cap: Int): Int {
        val w = db.writableDatabase
        var deleted = w.delete("messages", "$CARRIED AND expires_at <= ?", arrayOf(selfId, now.toString()))
        deleted += w.delete("messages", "kind = 'SMS_AVAILABILITY' AND origin = 'LOCAL' AND expires_at <= ?", arrayOf(now.toString()))
        deleted += w.delete(
            "messages",
            "expires_at <= ? AND id IN (SELECT id FROM messages WHERE $REMOTE_BROADCASTS ORDER BY stored_at DESC LIMIT -1 OFFSET ?)",
            arrayOf(now.toString(), cap.toString()),
        )
        return deleted
    }

    fun outbox(selfId: String): List<MessageWithReceipts> =
        withReceipts(
            "SELECT * FROM messages WHERE origin = 'LOCAL' AND kind IN ('DIRECT', 'BROADCAST') AND sender_id = ? ORDER BY stored_at DESC LIMIT 200",
            selfId,
        )

    /** Private messages addressed here, plus public broadcasts from others. */
    fun inbox(selfId: String): List<MessageWithReceipts> =
        withReceipts(
            "SELECT * FROM messages WHERE origin = 'REMOTE' AND ((kind = 'DIRECT' AND recipient_id = ?1) OR kind = 'BROADCAST') " +
                "AND sender_id != ?1 ORDER BY stored_at DESC LIMIT 300",
            selfId,
        )

    fun latestSmsRequest(selfId: String): MessageWithReceipts? =
        withReceipts(
            "SELECT * FROM messages WHERE kind IN ('SMS_REQUEST', 'SMS_AUTO_REQUEST') AND origin = 'LOCAL' AND sender_id = ? " +
                "ORDER BY stored_at DESC, id DESC LIMIT 1", selfId,
        ).firstOrNull()

    fun smsReport(request: StoredMessage): SmsReport? =
        db.readableDatabase.rawQuery(
            "SELECT plain_text FROM messages WHERE kind = 'SMS_RESULT' AND origin = 'REMOTE' " +
                "AND sender_id = ? AND recipient_id = ? AND plain_text LIKE ? ORDER BY stored_at DESC LIMIT 1",
            arrayOf(request.recipientId, request.senderId, "${request.id}:%"),
        ).use { if (it.moveToFirst()) SmsReport.decode(it.getString(0))?.takeIf { report -> report.requestId == request.id } else null }

    fun countCarried(selfId: String, now: Long): Int = db.readableDatabase.rawQuery(
        "SELECT COUNT(*) FROM messages WHERE origin = 'REMOTE' AND recipient_id != ? AND kind != 'ANNOUNCE' AND expires_at > ?",
        arrayOf(selfId, now.toString()),
    ).use { if (it.moveToFirst()) it.getInt(0) else 0 }

    /** A relayed private message contains a verified sender key even if its announcement hasn't arrived. */
    fun replyContact(selfId: String, peerId: String): Person? = db.readableDatabase.rawQuery(
        "SELECT sender_key, stored_at FROM messages " +
            "WHERE origin = 'REMOTE' AND kind = 'DIRECT' AND sender_id = ? AND recipient_id = ? " +
            "AND plain_text IS NOT NULL ORDER BY stored_at DESC LIMIT 1",
        arrayOf(peerId, selfId),
    ).use { cursor ->
        if (cursor.moveToFirst()) {
            Person(peerId, Identity.shortId(peerId), cursor.getString(0), cursor.getLong(1), lastMet = null)
        } else null
    }

    /** Inbound and outbound messages in one conversation, newest first. */
    fun conversation(selfId: String, peerId: String): List<MessageWithReceipts> = if (peerId == EVERYONE) {
        withReceipts(
            "SELECT * FROM messages WHERE kind = 'BROADCAST' AND " +
                "((origin = 'LOCAL' AND sender_id = ?1) OR (origin = 'REMOTE' AND sender_id != ?1)) " +
                "ORDER BY stored_at DESC, id DESC LIMIT 300",
            selfId,
        )
    } else {
        withReceipts(
            "SELECT * FROM messages WHERE kind = 'DIRECT' AND " +
                "((origin = 'LOCAL' AND sender_id = ?1 AND recipient_id = ?2) OR " +
                "(origin = 'REMOTE' AND sender_id = ?2 AND recipient_id = ?1)) " +
                "ORDER BY stored_at DESC, id DESC LIMIT 300",
            selfId, peerId,
        )
    }

    private fun withReceipts(sql: String, vararg args: String): List<MessageWithReceipts> {
        val r = db.readableDatabase
        val messages = r.rawQuery(sql, args).use { it.messages() }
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

    private companion object {
        const val CARRIED = "origin = 'REMOTE' AND recipient_id != ? AND kind != 'BROADCAST'"
        const val REMOTE_BROADCASTS = "origin = 'REMOTE' AND kind = 'BROADCAST'"
    }
}
