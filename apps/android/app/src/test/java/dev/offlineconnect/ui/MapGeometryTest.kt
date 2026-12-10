package dev.offlineconnect.ui

import dev.offlineconnect.proto.MapPoint
import org.junit.Assert.assertTrue
import org.junit.Test

class MapGeometryTest {
    @Test
    fun nearbyReportsAcrossTheDateLineKeepTheirShortDistance() {
        val center = MapPoint(0, 17_999_000)
        val nearby = MapPoint(1_000, -17_999_000)
        assertTrue(center.distanceTo(nearby) in 2_480.0..2_500.0)
    }
}
