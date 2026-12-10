package dev.offlineconnect.data

import android.content.ContentValues

data class Person(
    val id: String,
    val name: String,
    val publicKey: String,
    val nameAt: Long,
    /** Last direct, authenticated encounter; null if only heard about through announcements. */
    val lastMet: Long?,
) {
    /** Last sign of life: a direct meeting or the newest announcement heard. */
    val lastActive get() = maxOf(lastMet ?: 0L, nameAt)
}

/**
 * Everyone this phone has met or heard announce themselves. This replaces the fixed roster: it is
 * what makes a person who is out of range selectable as a recipient.
 */
class People(private val db: Db) {

    /** A verified HELLO: the peer is in range right now and proved its key. */
    fun met(id: String, name: String, publicKey: String, now: Long) {
        val w = db.writableDatabase
        w.beginTransaction()
        try {
            val existing = get(id)
            val values = ContentValues().apply {
                put("id", id)
                put("public_key", publicKey)
                put("last_met", now)
                put("name", name)
                put("name_at", now)
            }
            if (existing == null) w.insert("people", null, values) else w.update("people", values, "id = ?", arrayOf(id))
            w.setTransactionSuccessful()
        } finally {
            w.endTransaction()
        }
    }

    /** A verified ANNOUNCE. Only a newer assertion replaces the stored name. */
    fun announced(id: String, name: String, publicKey: String, assertedAt: Long): Boolean {
        val w = db.writableDatabase
        w.beginTransaction()
        try {
            val existing = get(id)
            val changed = when {
                existing == null -> {
                    w.insert("people", null, ContentValues().apply {
                        put("id", id)
                        put("name", name)
                        put("public_key", publicKey)
                        put("name_at", assertedAt)
                    })
                    true
                }
                assertedAt > existing.nameAt && name != existing.name -> {
                    w.update("people", ContentValues().apply {
                        put("name", name)
                        put("name_at", assertedAt)
                    }, "id = ?", arrayOf(id))
                    true
                }
                else -> false
            }
            w.setTransactionSuccessful()
            return changed
        } finally {
            w.endTransaction()
        }
    }

    fun get(id: String): Person? =
        db.readableDatabase.rawQuery("SELECT id, name, public_key, name_at, last_met FROM people WHERE id = ?", arrayOf(id))
            .use { c -> if (c.moveToFirst()) c.person() else null }

    /** Most recently active first. */
    fun all(selfId: String): List<Person> =
        db.readableDatabase.rawQuery(
            "SELECT id, name, public_key, name_at, last_met FROM people WHERE id != ? " +
                "ORDER BY MAX(COALESCE(last_met, 0), name_at) DESC LIMIT 200",
            arrayOf(selfId),
        ).use { c -> buildList { while (c.moveToNext()) add(c.person()) } }

    fun nameOf(id: String): String? = get(id)?.name

    /** Forgets everyone except [keep]. They reappear when met again or when a new announcement arrives. */
    fun forgetAllExcept(keep: Set<String>): Int {
        val ids = keep.toList()
        val where = if (ids.isEmpty()) null else "id NOT IN (${ids.joinToString { "?" }})"
        return db.writableDatabase.delete("people", where, ids.toTypedArray().ifEmpty { null })
    }

    private fun android.database.Cursor.person() = Person(
        id = getString(0),
        name = getString(1),
        publicKey = getString(2),
        nameAt = getLong(3),
        lastMet = if (isNull(4)) null else getLong(4),
    )
}
