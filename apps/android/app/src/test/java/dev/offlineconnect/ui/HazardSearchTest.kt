package dev.offlineconnect.ui

import dev.offlineconnect.proto.MapCategory
import dev.offlineconnect.proto.MapPinKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HazardSearchTest {
    @Test
    fun hazardSearchMatchesLabelsAndAliasesButNeverHelpTypes() {
        assertEquals(listOf(MapCategory.ROAD_BLOCKED), findHazardTypes("blocked ROAD"))
        assertEquals(listOf(MapCategory.DEBRIS), findHazardTypes("fallen tree"))
        assertEquals(listOf(MapCategory.FIRE), findHazardTypes("poziar"))
        assertEquals(listOf(MapCategory.CRASH), findHazardTypes("dopravná neh"))
        assertTrue(findHazardTypes("medical").isEmpty())
        assertEquals(MapCategory.entries.filter { it.kind == MapPinKind.HAZARD }, findHazardTypes("  "))
        assertTrue(findHazardTypes("charging").isEmpty())
    }
}
