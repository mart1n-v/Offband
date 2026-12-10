package dev.offlineconnect.mesh

internal data class PeerSighting(val firstAt: Long, val lastAt: Long, val rssi: Int)

internal const val FRESH_BEACON_MS = 8_000L
private const val FALLBACK_INITIATE_MS = 10_000L

/** Use recent connectable beacons, with the strongest candidate first. */
internal fun reconnectCandidates(
    selfId: String,
    now: Long,
    sightings: Map<String, PeerSighting>,
    linked: Set<String>,
    backedOff: Set<String>,
): List<String> = sightings.entries.asSequence()
    .filter { (id, sighting) ->
        id !in linked && id !in backedOff && now - sighting.lastAt <= FRESH_BEACON_MS &&
            (selfId < id || now - sighting.firstAt >= FALLBACK_INITIATE_MS)
    }
    .sortedWith(compareByDescending<Map.Entry<String, PeerSighting>> { it.value.rssi }.thenByDescending { it.value.lastAt }.thenBy { it.key })
    .map { it.key }
    .toList()
