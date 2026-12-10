package dev.offlineconnect.ui

import java.io.IOException

/** Counts all resources, including styles and fonts, against the offline download limit. */
internal class MapDownloadBudget(
    private var requestsLeft: Int = 3_000,
    private var bytesLeft: Long = 49_000_000L,
) {
    @Volatile var exhausted = false
        private set

    @Synchronized
    fun beginRequest() {
        if (requestsLeft <= 0) fail()
        requestsLeft--
    }

    @Synchronized
    fun reserveBytes(requested: Long): Long {
        if (requested == 0L) return 0
        if (bytesLeft <= 0) fail()
        return minOf(requested, bytesLeft).also { bytesLeft -= it }
    }

    @Synchronized
    fun returnBytes(count: Long) {
        bytesLeft += count
    }

    private fun fail(): Nothing {
        exhausted = true
        throw IOException("Offline map download limit reached")
    }
}
