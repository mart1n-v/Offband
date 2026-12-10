package dev.offlineconnect.mesh

/** The Android GATT server has a single notification stream shared by its peripheral links. */
internal class PeripheralNotifications {
    private val waiting = LinkedHashSet<String>()
    private var owner: String? = null
    private var lastStall: Long? = null

    fun enqueue(key: String) {
        if (key != owner) waiting.add(key)
    }

    fun takeNext(): String? {
        if (owner != null) return null
        val next = waiting.firstOrNull() ?: return null
        waiting.remove(next)
        owner = next
        return next
    }

    /** Release the slot when Android did not accept the notification. */
    fun release(key: String): Boolean {
        if (owner != key) return false
        owner = null
        return true
    }

    fun complete(key: String): Boolean {
        if (!release(key)) return false
        lastStall = null
        return true
    }

    /** A second callback lost in quick succession calls for a fresh GATT server registration. */
    fun disconnect(key: String, now: Long): Boolean {
        waiting.remove(key)
        if (!release(key)) return false
        val previous = lastStall
        lastStall = now
        return previous != null && now - previous <= CONGESTION_WINDOW_MS
    }

    fun clear() {
        waiting.clear()
        owner = null
        lastStall = null
    }

    private companion object {
        const val CONGESTION_WINDOW_MS = 20_000L
    }
}
