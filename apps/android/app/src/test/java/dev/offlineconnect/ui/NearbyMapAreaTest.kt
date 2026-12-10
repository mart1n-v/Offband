package dev.offlineconnect.ui

import dev.offlineconnect.proto.MapPoint
import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class NearbyMapAreaTest {
    @Test
    fun coverageUsesThePhoneLocationAndRoundTripsAfterRestart() {
        val bratislava = MapPoint(4_814_860, 1_710_770)
        val tokyo = MapPoint(3_567_620, 13_965_030)
        val local = NearbyMapArea.around(bratislava)
        val abroad = NearbyMapArea.around(tokyo)
        assertNotEquals(local, abroad)
        assertEquals(abroad, NearbyMapArea.restore(abroad.metadata))
        assertEquals(abroad, NearbyMapArea.around(abroad.center))
        assertTrue(tokyo.latitude in abroad.south..abroad.north)
        assertTrue(tokyo.longitude in abroad.west..abroad.east)
        assertTrue(MapCoverage(false, NearbyMapsState(available = true, saved = setOf(abroad))).hasWorldwideMap(tokyo))
        assertFalse(MapCoverage(false, NearbyMapsState(available = true, saved = setOf(abroad))).hasWorldwideMap(bratislava))
        assertNull(NearbyMapArea.restore("offband-nearby-v1/4096/12"))
    }

    @Test
    fun handlesTheDateLineAndMercatorLatitudeLimits() {
        assertEquals(NearbyMapArea(0, 0), NearbyMapArea.around(MapPoint(9_000_000, 18_000_000)))
        assertEquals(NearbyMapArea(0, 4095), NearbyMapArea.around(MapPoint(-9_000_000, -18_000_000)))
    }

    @Test
    fun rejectsStaleFutureAndUnstampedLocationFixes() {
        val point = MapPoint(0, 0)
        val now = 1_000_000L
        assertTrue(MapLocationFix(point, now - 30_000).usableAt(now))
        assertFalse(MapLocationFix(point, now - 900_001).usableAt(now))
        assertFalse(MapLocationFix(point, now + 1).usableAt(now))
        assertFalse(MapLocationFix(point, 0).usableAt(300))
    }

    @Test
    fun transferBudgetIsSharedAndDoesNotExceedItsLimits() {
        val budget = MapDownloadBudget(requestsLeft = 2, bytesLeft = 8)
        budget.beginRequest()
        budget.beginRequest()
        assertThrows(IOException::class.java) { budget.beginRequest() }
        assertEquals(5L, budget.reserveBytes(5))
        assertEquals(3L, budget.reserveBytes(5))
        budget.returnBytes(2)
        assertEquals(2L, budget.reserveBytes(5))
        assertThrows(IOException::class.java) { budget.reserveBytes(1) }
        assertTrue(budget.exhausted)
    }
}
