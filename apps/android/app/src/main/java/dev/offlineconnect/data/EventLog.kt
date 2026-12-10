package dev.offlineconnect.data

import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.os.SystemClock
import android.util.Log
import java.time.Instant
import java.time.format.DateTimeFormatterBuilder
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

enum class EventCategory(val detailed: Boolean = false) {
    SERVICE, RADIO, CONN, AUTH, STORE, OFFER, RETRY, ACK, RANGE, PROBE, DEBUG, ERROR,
    DISCOVERY(true), GATT(true), FRAME(true), ROUTING(true), DEVICE(true),
}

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
        append("  ").append(text.replace("\r", "\\r").replace("\n", "\\n"))
        if (peerId != null) append("  peer=").append(peerId)
        if (messageId != null) append("  msg=").append(messageId)
    }

    companion object {
        private val TS = DateTimeFormatterBuilder().appendInstant(3).toFormatter()
    }
}

/** Timestamped diagnostics persisted in SQLite so they survive restarts and can be exported. */
class EventLog(private val db: Db, private val captureDetails: () -> Boolean) {
    private val counter = MutableStateFlow(0L)
    val version: StateFlow<Long> = counter

    private val worker = Executors.newSingleThreadScheduledExecutor()
    private val traceLock = Any()
    private val exportLock = Any()
    @Volatile private var exporting = false
    private val traceQueue = ArrayDeque<Event>()
    private var traceScheduled = false
    private var droppedTraces = 0
    private var failedTraces = 0
    private var tracesSincePrune = 0
    private val traceCategories = EventCategory.entries.filter { it.detailed }
    val detailedLogging get() = captureDetails()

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
            insert(db.writableDatabase, event)
            counter.update { it + 1 }
            if (category != EventCategory.PROBE) Changes.bump()
        } catch (e: Exception) {
            Log.e(TAG, "failed to persist event", e)
        }
    }

    /** Queue metadata from hot radio callbacks and write it away from the BLE threads. */
    fun trace(category: EventCategory, peerId: String? = null, messageId: String? = null, text: () -> String) {
        if (!detailedLogging) return
        val now = System.currentTimeMillis()
        val elapsed = SystemClock.elapsedRealtime()
        val detail = try {
            text()
        } catch (e: Exception) {
            "Could not collect detail · ${e.javaClass.simpleName}"
        }
        val event = Event(0, now, category, "[elapsedMs=$elapsed] $detail", peerId, messageId)
        synchronized(traceLock) {
            if (traceQueue.size < MAX_PENDING_TRACES) traceQueue.addLast(event) else droppedTraces++
            if (!traceScheduled) {
                traceScheduled = true
                worker.schedule({ persistTraces(scheduled = true) }, TRACE_FLUSH_MS, TimeUnit.MILLISECONDS)
            }
        }
    }

    private fun persistTraces(scheduled: Boolean = false) {
        val (batch, dropped) = synchronized(traceLock) {
            val pending = traceQueue.toList()
            traceQueue.clear()
            val lost = droppedTraces
            droppedTraces = 0
            if (scheduled) traceScheduled = false
            pending to lost
        }
        if (batch.isEmpty()) return
        try {
            val database = db.writableDatabase
            database.beginTransactionNonExclusive()
            try {
                batch.forEach { insert(database, it) }
                if (dropped > 0) insert(database, traceWarning("Trace buffer full · $dropped detailed events dropped"))
                if (failedTraces > 0) insert(database, traceWarning("Earlier trace write failed · $failedTraces detailed events lost"))
                tracesSincePrune += batch.size
                if (tracesSincePrune >= TRACE_PRUNE_INTERVAL && !exporting) {
                    pruneTraces(database)
                    tracesSincePrune = 0
                }
                database.setTransactionSuccessful()
            } finally {
                database.endTransaction()
            }
            failedTraces = 0
            counter.update { it + 1 }
        } catch (e: Exception) {
            failedTraces += batch.size + dropped
            Log.e(TAG, "failed to persist ${batch.size} detailed events", e)
        }
    }

    private fun pruneTraces(database: SQLiteDatabase) {
        val cutoff = "id <= (SELECT MAX(id) - $TRACE_HISTORY_ROWS FROM events)"
        val filter = traceCategories.joinToString { "?" }
        val deleted = database.delete("events", "$cutoff AND category IN ($filter)", traceCategories.map { it.name }.toTypedArray())
        if (deleted > 0) insert(database, traceWarning("Trace history limit · removed $deleted oldest detailed events"))
    }

    private fun traceWarning(text: String) = Event(0, System.currentTimeMillis(), EventCategory.ERROR, text, null, null)

    private fun insert(database: SQLiteDatabase, event: Event) {
        database.insertOrThrow("events", null, ContentValues().apply {
            put("ts", event.ts)
            put("category", event.category.name)
            put("text", event.text)
            put("peer_id", event.peerId)
            put("message_id", event.messageId)
        })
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

    fun writeTo(output: Appendable, header: String) = synchronized(exportLock) {
        exporting = true
        try {
            worker.submit { persistTraces() }.get()
            output.appendLine(header)
            val database = db.readableDatabase
            val lastId = database.rawQuery("SELECT MAX(id) FROM events", null).use { c ->
                if (c.moveToFirst()) c.getLong(0) else 0
            }
            database.rawQuery(
                "SELECT id, ts, category, text, peer_id, message_id FROM events WHERE id <= ? ORDER BY ts, id",
                arrayOf(lastId.toString()),
            ).use { c ->
                while (c.moveToNext()) output.appendLine(c.event().format())
            }
        } finally {
            exporting = false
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

    fun clear() = synchronized(exportLock) {
        worker.submit {
            synchronized(traceLock) {
                traceQueue.clear()
                droppedTraces = 0
            }
            failedTraces = 0
            tracesSincePrune = 0
            db.writableDatabase.delete("events", null, null)
        }.get()
        counter.update { it + 1 }
    }

    companion object {
        const val TAG = "OfflineConnect"
        private const val TRACE_FLUSH_MS = 750L
        private const val MAX_PENDING_TRACES = 4_096
        private const val TRACE_PRUNE_INTERVAL = 4_096
        private const val TRACE_HISTORY_ROWS = 250_000
    }
}
