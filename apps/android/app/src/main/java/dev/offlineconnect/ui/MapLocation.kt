package dev.offlineconnect.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationManager
import android.os.CancellationSignal
import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.produceState
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.offlineconnect.proto.MapPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.round

internal val mapLocationPermissions = arrayOf(
    Manifest.permission.ACCESS_COARSE_LOCATION,
    Manifest.permission.ACCESS_FINE_LOCATION,
)

private const val LAST_KNOWN_POLL_MS = 30_000L

/** Poll only while Offband is visible. This reads Android's cache and never starts GPS. */
@Composable
internal fun rememberLastKnownMapLocation(): State<MapLocationFix?> {
    val context = LocalContext.current.applicationContext
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    return produceState<MapLocationFix?>(null, context, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                value = withContext(Dispatchers.IO) { lastKnownMapLocation(context) }
                delay(LAST_KNOWN_POLL_MS)
            }
        }
    }
}

@SuppressLint("MissingPermission")
private fun lastKnownMapLocation(context: Context): MapLocationFix? {
    val missing = Permissions.missing(context, mapLocationPermissions.toList())
    if (missing.size == mapLocationPermissions.size) return null
    val fine = Manifest.permission.ACCESS_FINE_LOCATION !in missing
    val manager = context.getSystemService(LocationManager::class.java) ?: return null
    if (!LocationManagerCompat.isLocationEnabled(manager)) return null
    val now = SystemClock.elapsedRealtime()
    return manager.allProviders.asSequence()
        .filter { fine || it != LocationManager.GPS_PROVIDER }
        .mapNotNull { provider -> runCatching { manager.getLastKnownLocation(provider) }.getOrNull() }
        .mapNotNull { location -> location.toMapFix(fine)?.takeIf { it.usableAt(now) } }
        .maxByOrNull { it.measuredAtElapsedMs }
}

/** A foreground, one-shot lookup. GPS can supply the location while the phone is offline. */
@SuppressLint("MissingPermission")
internal suspend fun findMapLocation(context: Context): MapLocationFix? {
    val missing = Permissions.missing(context, mapLocationPermissions.toList())
    if (missing.size == mapLocationPermissions.size) return null
    val fine = Manifest.permission.ACCESS_FINE_LOCATION !in missing
    val manager = context.getSystemService(LocationManager::class.java) ?: return null
    val providers = buildList {
        if (fine) add(LocationManager.GPS_PROVIDER)
        add(LocationManager.NETWORK_PROVIDER)
    }.filter { runCatching { manager.isProviderEnabled(it) }.getOrDefault(false) }
    if (providers.isEmpty()) return null
    val responses = Channel<Location?>(providers.size)
    val requests = providers.associateWith { CancellationSignal() }
    try {
        for ((provider, signal) in requests) {
            try {
                LocationManagerCompat.getCurrentLocation(manager, provider, signal, ContextCompat.getMainExecutor(context)) {
                    responses.trySend(it)
                }
            } catch (_: RuntimeException) {
                responses.trySend(null)
            }
        }
        return withTimeoutOrNull(20_000L) {
            repeat(providers.size) {
                val location = responses.receive() ?: return@repeat
                location.toMapFix(fine)?.let { return@withTimeoutOrNull it }
            }
            null
        }
    } finally {
        requests.values.forEach { it.cancel() }
        responses.close()
    }
}

private fun Location.toMapFix(fine: Boolean): MapLocationFix? {
    val lat = if (fine) latitude else round(latitude * 1000) / 1000
    val lon = if (fine) longitude else round(longitude * 1000) / 1000
    val point = MapPoint.fromDegrees(lat, lon) ?: return null
    return MapLocationFix(point, elapsedRealtimeNanos / 1_000_000L)
}
