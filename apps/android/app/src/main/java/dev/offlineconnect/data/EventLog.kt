package dev.offlineconnect.data

import android.content.ContentValues
import android.database.Cursor
import android.util.Log
import java.time.Instant
import java.time.format.DateTimeFormatterBuilder
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

enum class EventCategory { SERVICE, RADIO, CONN, AUTH, STORE, OFFER, RETRY, ACK, RANGE, PROBE, DEBUG, ERROR }

data class Event(
    val id: Long,
    val ts: Long,
    val category: EventCategory,
    val text: String,
    val peerId: String?,
    val messageId: String?,
) {
    fun format(): String = buildString {
        append(TS.format(Instant.ofEpochMilli(ts)))
        append("  ").append(category.name.padEnd(7))
        append("  ").append(text)
        if (peerId != null) append("  peer=").append(peerId)
        if (messageId != null) append("  msg=").append(messageId)
    }

    companion object {
        private val TS = DateTimeFormatterBuilder().appendInstant(3).toFormatter()
    }
}

/** Timestamped diagnostics persisted in SQLite so they survive restarts and can be exported. */
class EventLog(private val db: Db) {
    private val counter = MutableStateFlow(0L)
    val version: StateFlow<Long> = counter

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
            counter.update { it + 1 }
            if (category != EventCategory.PROBE) Changes.bump()
        } catch (e: Exception) {
            Log.e(TAG, "failed to persist event", e)
        }
    }

    fun recent(limit: Int = 1000, vararg categories: EventCategory): List<Event> {
        val filter = if (categories.isEmpty()) "" else {
            " WHERE category IN (${categories.joinToString { "?" }})"
        }
        return db.readableDatabase.rawQuery(
            "SELECT id, ts, category, text, peer_id, message_id FROM events$filter ORDER BY id DESC LIMIT ?",
            (categories.map { it.name } + limit.toString()).toTypedArray(),
        ).use { c ->
            buildList {
                while (c.moveToNext()) add(c.event())
            }
        }
    }

    fun writeTo(output: Appendable, header: String) {
        output.appendLine(header)
        db.readableDatabase.rawQuery(
            "SELECT id, ts, category, text, peer_id, message_id FROM events ORDER BY id",
            null,
        ).use { c ->
            while (c.moveToNext()) output.appendLine(c.event().format())
        }
    }

    private fun Cursor.event() = Event(
        id = getLong(0),
        ts = getLong(1),
        category = runCatching { EventCategory.valueOf(getString(2)) }.getOrDefault(EventCategory.ERROR),
        text = getString(3),
        peerId = getString(4),
        messageId = getString(5),
    )

    fun clear() {
        db.writableDatabase.delete("events", null, null)
        counter.update { it + 1 }
    }

    companion object {
        const val TAG = "OfflineConnect"
    }
}
