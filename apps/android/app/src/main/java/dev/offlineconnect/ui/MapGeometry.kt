package dev.offlineconnect.ui

import dev.offlineconnect.proto.MapPoint
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

private const val EARTH_RADIUS_METERS = 6_371_000.0

internal fun MapPoint.distanceTo(other: MapPoint): Double {
    val latitudeDelta = Math.toRadians(other.latitude - latitude)
    val longitudeDelta = Math.toRadians(wrapLongitude(other.longitude - longitude))
    val angle = sin(latitudeDelta / 2).let { it * it } +
        cos(Math.toRadians(latitude)) * cos(Math.toRadians(other.latitude)) * sin(longitudeDelta / 2).let { it * it }
    return 2 * EARTH_RADIUS_METERS * asin(sqrt(angle.coerceIn(0.0, 1.0)))
}

private fun wrapLongitude(degrees: Double): Double = ((degrees + 180.0) % 360.0 + 360.0) % 360.0 - 180.0
