package dev.offlineconnect.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

class Db(context: Context) : SQLiteOpenHelper(context, NAME, null, VERSION) {

    init {
        setWriteAheadLoggingEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE messages (
                id            TEXT PRIMARY KEY NOT NULL,
                kind          TEXT NOT NULL,      -- DIRECT, BROADCAST or ANNOUNCE
                sender_id     TEXT NOT NULL,
                sender_key    TEXT NOT NULL,      -- base64 X.509 public key; sender_id is derived from it
                recipient_id  TEXT NOT NULL,      -- device ID, or * for everyone
                expires_at    INTEGER NOT NULL,
                body          TEXT NOT NULL,      -- exactly as signed and forwarded (ciphertext for DIRECT)
                signature     TEXT NOT NULL,
                plain_text    TEXT,               -- local only: readable text, when this phone may read it
                origin        TEXT NOT NULL,      -- LOCAL (composed here) or REMOTE (received)
                stored_at     INTEGER NOT NULL,
                received_from TEXT,               -- authenticated peer it arrived from
                received_via  TEXT                -- debug: transport and PHY it arrived over
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE receipts (
                message_id  TEXT NOT NULL REFERENCES messages(id) ON DELETE CASCADE,
                peer_id     TEXT NOT NULL,
                received_at INTEGER NOT NULL,
                via         TEXT,                 -- debug: transport and PHY the handoff used
                PRIMARY KEY (message_id, peer_id)
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE people (
                id          TEXT PRIMARY KEY NOT NULL,
                name        TEXT NOT NULL,
                public_key  TEXT NOT NULL,
                name_at     INTEGER NOT NULL,     -- when the current name was asserted
                last_met    INTEGER               -- last direct, authenticated encounter
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE events (
                id         INTEGER PRIMARY KEY AUTOINCREMENT,
                ts         INTEGER NOT NULL,
                category   TEXT NOT NULL,
                text       TEXT NOT NULL,
                peer_id    TEXT,
                message_id TEXT
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX messages_recipient ON messages(recipient_id)")
        db.execSQL("CREATE INDEX messages_expiry ON messages(expires_at)")
        db.execSQL("CREATE INDEX messages_sender ON messages(sender_id, stored_at)")
        createSmsDispatch(db)
        createSmsOutgoing(db)
    }

    override fun onConfigure(db: SQLiteDatabase) {
        db.setForeignKeyConstraintsEnabled(true)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            // Demo app: the closed-group v1 schema is simply replaced.
            listOf("receipts", "messages", "people", "events").forEach { db.execSQL("DROP TABLE IF EXISTS $it") }
            onCreate(db)
            return
        }
        if (oldVersion < 3) {
            db.execSQL("ALTER TABLE messages ADD COLUMN received_via TEXT")
            db.execSQL("ALTER TABLE receipts ADD COLUMN via TEXT")
        }
        if (oldVersion < 4) createSmsDispatch(db)
        if (oldVersion < 5) createSmsOutgoing(db)
    }

    private fun createSmsDispatch(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE sms_dispatch (
                request_id TEXT PRIMARY KEY NOT NULL REFERENCES messages(id) ON DELETE CASCADE,
                state TEXT NOT NULL,
                attempt_token TEXT,
                changed_at INTEGER NOT NULL,
                reported INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent(),
        )
    }

    private fun createSmsOutgoing(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE sms_outgoing (
                sender_id TEXT PRIMARY KEY NOT NULL,
                number TEXT NOT NULL,
                name TEXT NOT NULL,
                created_at INTEGER NOT NULL,
                location TEXT
            )
            """.trimIndent(),
        )
    }

    companion object {
        const val NAME = "offline-connect.db"
        const val VERSION = 5
    }
}

/** Bumped after every committed write so the UI can re-query. */
object Changes {
    private val counter = MutableStateFlow(0L)
    val version: StateFlow<Long> = counter
    fun bump() = counter.update { it + 1 }
}
