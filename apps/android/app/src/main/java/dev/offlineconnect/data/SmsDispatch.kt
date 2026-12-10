package dev.offlineconnect.data

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import dev.offlineconnect.identity.Identity
import dev.offlineconnect.proto.Kind
import dev.offlineconnect.proto.SMS_REQUEST_TTL_MS
import dev.offlineconnect.proto.SmsOutcome
import dev.offlineconnect.proto.SmsReport
import dev.offlineconnect.proto.SmsRequest
import java.util.UUID

internal data class OutgoingEmergencySms(
    val senderId: String, val number: String, val name: String, val createdAt: Long, val location: String?,
) {
    val expiresAt get() = createdAt + SMS_REQUEST_TTL_MS
}

/** Persistent gateway state. A mesh receipt or an app restart cannot submit a second SMS. */
internal class SmsDispatch(private val db: Db, private val messages: MessageStore) {
    fun outgoing(selfId: String): OutgoingEmergencySms? = outgoing(db.readableDatabase, selfId)

    private fun outgoing(db: SQLiteDatabase, selfId: String): OutgoingEmergencySms? = db.rawQuery(
        "SELECT number, name, created_at, location FROM sms_outgoing WHERE sender_id = ?", arrayOf(selfId),
    ).use { if (it.moveToFirst()) OutgoingEmergencySms(selfId, it.getString(0), it.getString(1), it.getLong(2), it.getString(3)) else null }

    fun queueOutgoing(identity: Identity, number: String, now: Long): Boolean {
        val w = db.writableDatabase
        w.beginTransaction()
        try {
            if (outgoing(w, identity.deviceId)?.let { it.expiresAt > now } == true) return false
            val sent = messages.latestSmsRequest(identity.deviceId)?.message
            if (sent?.kind == Kind.SMS_AUTO_REQUEST && !sent.isExpired(now) && messages.smsReport(sent) == null) return false
            w.insertWithOnConflict(
                "sms_outgoing", null, ContentValues().apply {
                    put("sender_id", identity.deviceId)
                    put("number", number)
                    put("name", identity.name)
                    put("created_at", now)
                }, SQLiteDatabase.CONFLICT_REPLACE,
            ).also { check(it != -1L) }
            w.setTransactionSuccessful()
            return true
        } finally {
            w.endTransaction()
        }
    }

    fun updateLocation(draft: OutgoingEmergencySms, location: String) {
        db.writableDatabase.update(
            "sms_outgoing", ContentValues().apply { put("location", location) },
            "sender_id = ? AND created_at = ? AND location IS NULL", arrayOf(draft.senderId, draft.createdAt.toString()),
        )
    }

    /** Pin the encrypted request to one relay and remove the draft in the same commit. */
    fun routeOutgoing(draft: OutgoingEmergencySms, identity: Identity, gateway: Person, request: SmsRequest, now: Long): Boolean {
        val w = db.writableDatabase
        w.beginTransaction()
        try {
            if (draft.expiresAt <= now || outgoing(w, draft.senderId) != draft) return false
            messages.queueAutomaticSms(identity, gateway, request, now, draft.expiresAt)
            w.delete("sms_outgoing", "sender_id = ?", arrayOf(draft.senderId))
            w.setTransactionSuccessful()
            return true
        } finally {
            w.endTransaction()
        }
    }

    fun nextReview(selfId: String, now: Long): StoredMessage? = db.readableDatabase.rawQuery(
        """
        SELECT m.id FROM messages m LEFT JOIN sms_dispatch s ON s.request_id = m.id
        WHERE m.kind = 'SMS_REQUEST' AND m.origin = 'REMOTE' AND m.recipient_id = ?
          AND m.expires_at > ? AND m.stored_at > ? AND s.request_id IS NULL
        ORDER BY m.stored_at, m.id LIMIT 1
        """.trimIndent(),
        arrayOf(selfId, now.toString(), (now - SMS_REQUEST_TTL_MS).toString()),
    ).use { if (it.moveToFirst()) messages.get(it.getString(0)) else null }

    fun nextApprovedRequest(selfId: String, now: Long, automaticSince: Long?): StoredMessage? = db.readableDatabase.rawQuery(
        """
        SELECT m.id FROM messages m JOIN sms_dispatch s ON s.request_id = m.id
        WHERE (m.kind = 'SMS_REQUEST' OR (m.kind = 'SMS_AUTO_REQUEST' AND m.stored_at >= ?))
          AND m.origin = 'REMOTE' AND m.recipient_id = ?
          AND m.expires_at > ? AND m.stored_at > ?
          AND s.state = 'WAITING' AND (s.attempt_token IS NULL OR s.changed_at <= ?)
        ORDER BY m.stored_at, m.id LIMIT 1
        """.trimIndent(),
        arrayOf((automaticSince ?: Long.MAX_VALUE).toString(), selfId, now.toString(),
            (now - SMS_REQUEST_TTL_MS).toString(), (now - RETRY_MS).toString()),
    ).use { if (it.moveToFirst()) messages.get(it.getString(0)) else null }

    /** Materialize consent only for requests received during this opt-in period. */
    fun authorizeAutomatic(selfId: String, enabledSince: Long, now: Long) {
        db.writableDatabase.execSQL(
            """
            INSERT OR IGNORE INTO sms_dispatch (request_id, state, changed_at)
            SELECT m.id, 'WAITING', ? FROM messages m LEFT JOIN sms_dispatch s ON s.request_id = m.id
            WHERE m.kind = 'SMS_AUTO_REQUEST' AND m.origin = 'REMOTE' AND m.recipient_id = ?
              AND m.expires_at > ? AND m.stored_at > ? AND m.stored_at >= ? AND s.request_id IS NULL
            ORDER BY m.stored_at, m.id LIMIT 1
            """.trimIndent(),
            arrayOf<Any>(now, selfId, now, now - SMS_REQUEST_TTL_MS, enabledSince),
        )
    }

    fun hasAutomaticCapacity(now: Long): Boolean = db.readableDatabase.rawQuery(
        """
        SELECT COUNT(*) FROM sms_dispatch s JOIN messages m ON m.id = s.request_id
        WHERE m.kind = 'SMS_AUTO_REQUEST' AND s.changed_at > ?
          AND s.state IN ('SENDING', 'SENT', 'FAILED', 'UNCONFIRMED')
        """.trimIndent(),
        arrayOf((now - SMS_REQUEST_TTL_MS).toString()),
    ).use { it.moveToFirst() && it.getInt(0) < MAX_AUTOMATIC_SENDS }

    /** A local review applies only to this request, destination, and receiving identity. */
    fun review(requestId: String, selfId: String, approve: Boolean, now: Long): Boolean {
        val w = db.writableDatabase
        val state = if (approve) "WAITING" else SmsOutcome.REJECTED.name
        return w.compileStatement(
            """
            INSERT OR IGNORE INTO sms_dispatch (request_id, state, changed_at)
            SELECT id, ?, ? FROM messages
            WHERE id = ? AND recipient_id = ? AND kind = 'SMS_REQUEST' AND origin = 'REMOTE'
              AND expires_at > ? AND stored_at > ?
            """.trimIndent(),
        ).use { statement ->
            statement.bindString(1, state)
            statement.bindLong(2, now)
            statement.bindString(3, requestId)
            statement.bindString(4, selfId)
            statement.bindLong(5, now)
            statement.bindLong(6, now - SMS_REQUEST_TTL_MS)
            statement.executeInsert() != -1L
        }
    }

    /** Claim before calling Android. An interrupted or unconfirmed attempt is never resubmitted. */
    fun claim(requestId: String, now: Long): String? {
        val w = db.writableDatabase
        w.beginTransaction()
        try {
            val busy = w.rawQuery(
                "SELECT 1 FROM sms_dispatch WHERE state = 'SENDING' OR (attempt_token IS NOT NULL AND changed_at > ?) LIMIT 1",
                arrayOf((now - RATE_MS).toString()),
            ).use { it.moveToFirst() }
            if (busy) return null
            val token = UUID.randomUUID().toString()
            val row = values("SENDING", now).apply { put("attempt_token", token) }
            val claimed = w.update("sms_dispatch", row, "request_id = ? AND state = 'WAITING'", arrayOf(requestId)) == 1
            w.setTransactionSuccessful()
            return token.takeIf { claimed }
        } finally {
            w.endTransaction()
        }
    }

    fun reject(requestId: String, now: Long) {
        db.writableDatabase.update(
            "sms_dispatch", values(SmsOutcome.REJECTED.name, now), "request_id = ? AND state = 'WAITING'", arrayOf(requestId),
        )
    }

    /** A null outcome means Android explicitly reported no service, so retry later. */
    fun finish(requestId: String, token: String, outcome: SmsOutcome?, now: Long): Boolean =
        db.writableDatabase.update(
            "sms_dispatch", values(outcome?.name ?: "WAITING", now),
            "request_id = ? AND attempt_token = ? AND state = 'SENDING'", arrayOf(requestId, token),
        ) == 1

    fun expireUnconfirmed(now: Long) {
        db.writableDatabase.update(
            "sms_dispatch", values(SmsOutcome.UNCONFIRMED.name, now), "state = 'SENDING' AND changed_at <= ?",
            arrayOf((now - CALLBACK_MS).toString()),
        )
    }

    /** Publish the result and mark it reported in the same commit, including after a restart. */
    fun publishResult(identity: Identity, now: Long): Boolean {
        val w = db.writableDatabase
        w.beginTransaction()
        try {
            val report = w.rawQuery(
                """
                SELECT s.request_id, s.state FROM sms_dispatch s JOIN messages m ON m.id = s.request_id
                WHERE m.recipient_id = ? AND s.reported = 0 AND s.state NOT IN ('WAITING', 'SENDING')
                ORDER BY s.changed_at LIMIT 1
                """.trimIndent(),
                arrayOf(identity.deviceId),
            ).use { if (it.moveToFirst()) SmsReport(it.getString(0), SmsOutcome.valueOf(it.getString(1))) else null }
                ?: return false
            val request = checkNotNull(messages.get(report.requestId))
            messages.queueSmsReport(identity, request, report, now)
            w.update("sms_dispatch", ContentValues().apply { put("reported", 1) }, "request_id = ?", arrayOf(request.id))
            w.setTransactionSuccessful()
            return true
        } finally {
            w.endTransaction()
        }
    }

    private fun values(state: String, now: Long) = ContentValues().apply {
        put("state", state)
        put("changed_at", now)
    }

    private companion object {
        const val RATE_MS = 15_000L
        const val RETRY_MS = 30_000L
        const val CALLBACK_MS = 120_000L
        const val MAX_AUTOMATIC_SENDS = 5
    }
}
