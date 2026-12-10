package dev.offlineconnect.ui

import dev.offlineconnect.proto.MapPoint
import kotlin.math.atan
import kotlin.math.ln
import kotlin.math.sinh
import kotlin.math.tan
import kotlin.math.PI

internal const val OFFLINE_MAP_STYLE = "https://tiles.openfreemap.org/styles/liberty"
internal const val MAP_MAX_LATITUDE = 85.051128
private const val AREA_ZOOM = 12
private const val GRID_SIZE = 1 shl AREA_ZOOM
private const val MAX_LOCATION_AGE_MS = 15 * 60 * 1000L

/** Fixed slippy-map cells keep downloads small, including at high latitudes. */
internal data class NearbyMapArea(val x: Int, val y: Int) {
    init {
        require(x in 0 until GRID_SIZE && y in 0 until GRID_SIZE)
    }

    val west: Double get() = longitude(x)
    val east: Double get() = longitude(x + 1)
    val north: Double get() = latitude(y)
    val south: Double get() = latitude(y + 1)
    val center: MapPoint get() = checkNotNull(MapPoint.fromDegrees((north + south) / 2, (west + east) / 2))
    val metadata: String get() = "offband-nearby-v1/$x/$y"

    companion object {
        fun around(point: MapPoint): NearbyMapArea {
            val longitude = if (point.longitude == 180.0) -180.0 else point.longitude
            val latitude = Math.toRadians(point.latitude.coerceIn(-MAP_MAX_LATITUDE, MAP_MAX_LATITUDE))
            val x = ((longitude + 180.0) / 360.0 * GRID_SIZE).toInt().coerceIn(0, GRID_SIZE - 1)
            val y = ((1.0 - ln(tan(PI / 4.0 + latitude / 2.0)) / PI) / 2.0 * GRID_SIZE)
                .toInt().coerceIn(0, GRID_SIZE - 1)
            return NearbyMapArea(x, y)
        }

        fun restore(metadata: String): NearbyMapArea? {
            val parts = metadata.split('/')
            if (parts.size != 3 || parts[0] != "offband-nearby-v1") return null
            val x = parts[1].toIntOrNull()?.takeIf { it in 0 until GRID_SIZE } ?: return null
            val y = parts[2].toIntOrNull()?.takeIf { it in 0 until GRID_SIZE } ?: return null
            return NearbyMapArea(x, y)
        }

        private fun longitude(x: Int): Double = x.toDouble() / GRID_SIZE * 360.0 - 180.0
        private fun latitude(y: Int): Double = Math.toDegrees(atan(sinh(PI * (1.0 - 2.0 * y / GRID_SIZE))))
    }
}

internal data class MapLocationFix(val point: MapPoint, val measuredAtElapsedMs: Long) {
    fun usableAt(nowElapsedMs: Long): Boolean =
        measuredAtElapsedMs > 0 && nowElapsedMs - measuredAtElapsedMs in 0..MAX_LOCATION_AGE_MS
}
