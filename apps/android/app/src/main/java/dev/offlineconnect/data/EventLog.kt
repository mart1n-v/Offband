package dev.offlineconnect.data

import android.content.ContentValues
import android.util.Log
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class EventCategory { SERVICE, RADIO, CONN, AUTH, STORE, OFFER, RETRY, ACK, RANGE, DEBUG, ERROR }

data class Event(
    val id: Long,
    val ts: Long,
    val category: EventCategory,
    val text: String,
    val peerId: String?,
    val messageId: String?,
) {
    fun format(): String = buildString {
        append(TS.get()!!.format(Date(ts)))
        append("  ").append(category.name.padEnd(7))
        append("  ").append(text)
        if (peerId != null) append("  peer=").append(peerId)
        if (messageId != null) append("  msg=").append(messageId)
    }

    companion object {
        private val TS = ThreadLocal.withInitial { SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US) }
    }
}

/** Timestamped diagnostics persisted in SQLite so they survive restarts and can be exported. */
class EventLog(private val db: Db) {

    fun log(
        category: EventCategory,
        text: String,
        peerId: String? = null,
        messageId: String? = null,
        now: Long = System.currentTimeMillis(),
    ) {
        val event = Event(0, now, category, text, peerId, messageId)
        Log.i(TAG, event.format())
        try {
            db.writableDatabase.insert("events", null, ContentValues().apply {
                put("ts", now)
                put("category", category.name)
                put("text", text)
                put("peer_id", peerId)
                put("message_id", messageId)
            })
            Changes.bump()
        } catch (e: Exception) {
            Log.e(TAG, "failed to persist event", e)
        }
    }

    fun recent(limit: Int = 1000): List<Event> =
        db.readableDatabase.rawQuery(
            "SELECT id, ts, category, text, peer_id, message_id FROM events ORDER BY id DESC LIMIT ?",
            arrayOf(limit.toString()),
        ).use { c ->
            buildList {
                while (c.moveToNext()) {
                    add(
                        Event(
                            id = c.getLong(0),
                            ts = c.getLong(1),
                            category = runCatching { EventCategory.valueOf(c.getString(2)) }
                                .getOrDefault(EventCategory.ERROR),
                            text = c.getString(3),
                            peerId = if (c.isNull(4)) null else c.getString(4),
                            messageId = if (c.isNull(5)) null else c.getString(5),
                        )
                    )
                }
            }
        }

    fun exportText(header: String): String = buildString {
        appendLine(header)
        recent(Int.MAX_VALUE).asReversed().forEach { appendLine(it.format()) }
    }

    fun clear() {
        db.writableDatabase.delete("events", null, null)
        Changes.bump()
    }

    companion object {
        const val TAG = "OfflineConnect"
    }
}
