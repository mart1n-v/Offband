package dev.offlineconnect.mesh

import org.junit.Assert.assertEquals
import org.junit.Test

class PeerDiscoveryTest {
    @Test fun survivorsCanReconnectWithoutAnotherBeaconFromDepartedPeer() {
        val sightings = mapOf(
            "b" to PeerSighting(firstAt = 1_000, lastAt = 18_000, rssi = -80),
            "c" to PeerSighting(firstAt = 1_000, lastAt = 8_000, rssi = -65),
        )
        assertEquals(listOf("b"), reconnectCandidates("a", 20_000, sightings, emptySet(), emptySet()))
    }

    @Test fun strongestFreshUnlinkedPeerWinsAndBackoffAppliesPerPeer() {
        val sightings = mapOf(
            "b" to PeerSighting(1_000, 18_000, -98),
            "c" to PeerSighting(1_000, 17_000, -72),
            "d" to PeerSighting(1_000, 18_000, -45),
            "e" to PeerSighting(1_000, 18_000, -54),
        )
        assertEquals(listOf("c", "b"), reconnectCandidates("a", 20_000, sightings, setOf("d"), setOf("e")))
    }

    @Test fun higherIdTakesOverWhenThePreferredInitiatorDoesNotConnect() {
        val sightings = mapOf("a" to PeerSighting(10_000, 18_000, -90))
        assertEquals(emptyList<String>(), reconnectCandidates("b", 19_000, sightings, emptySet(), emptySet()))
        assertEquals(listOf("a"), reconnectCandidates("b", 20_000, sightings, emptySet(), emptySet()))
    }
}
