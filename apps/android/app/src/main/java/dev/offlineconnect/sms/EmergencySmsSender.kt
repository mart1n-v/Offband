package dev.offlineconnect.sms

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.CancellationSignal
import android.telephony.SmsMessage
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import dev.offlineconnect.Graph
import dev.offlineconnect.data.Changes
import dev.offlineconnect.data.EventCategory
import dev.offlineconnect.data.OutgoingEmergencySms
import dev.offlineconnect.data.Person
import dev.offlineconnect.identity.Identity
import dev.offlineconnect.mesh.MeshEngine
import dev.offlineconnect.mesh.Proximity
import dev.offlineconnect.proto.SmsRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.resume

internal object EmergencySmsSender {
    suspend fun run(context: Context, identity: Identity, engine: MeshEngine, proximity: Proximity) {
        while (coroutineContext.isActive) {
            try {
                process(context, identity, engine, proximity)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Graph.events.log(EventCategory.ERROR, "could not prepare emergency SMS (${e.javaClass.simpleName})")
            }
            delay(2_000)
        }
    }

    private suspend fun process(context: Context, identity: Identity, engine: MeshEngine, proximity: Proximity) {
        if (Graph.identity.current?.deviceId != identity.deviceId || !Graph.settings.networkingEnabled) return
        val dispatch = Graph.smsDispatch
        var draft = dispatch.outgoing(identity.deviceId) ?: return
        if (draft.expiresAt <= System.currentTimeMillis()) return
        if (draft.location == null) {
            val location = currentCoordinates(context) ?: "Unavailable"
            dispatch.updateLocation(draft, location)
            draft = dispatch.outgoing(identity.deviceId) ?: return
            Changes.bump()
        }

        val now = System.currentTimeMillis()
        val advertisements = Graph.messages.availableSmsRelays(identity.deviceId, now)
        val linked = engine.status.value.authenticatedPeers.toSet()
        val signals = proximity.signals.value.mapNotNull { (id, signal) ->
            signal.coded?.takeIf { it.ageMs() <= Proximity.BEACON_FRESH_MS }?.let { id to it.rssi }
        }.toMap()
        val routes = advertisements.map { SmsRelayRoute(it.senderId, it.senderId in linked, it.receivedFrom, it.expiresAt) }
        val selected = selectSmsRelay(routes, linked, signals, now) ?: return
        val advert = advertisements.first { it.senderId == selected }
        val relay = Person(advert.senderId, Identity.shortId(advert.senderId), advert.senderKey, advert.storedAt, null)
        val request = buildRequest(draft)
        if (dispatch.routeOutgoing(draft, identity, relay, request, now)) {
            Graph.events.log(EventCategory.OFFER, "queued one-tap test SMS for relay", peerId = relay.id)
            Changes.bump()
            engine.onMessageQueued()
        }
    }

    private fun buildRequest(draft: OutgoingEmergencySms): SmsRequest {
        val location = checkNotNull(draft.location)
        var name = draft.name.filterNot(Char::isISOControl).trim().ifEmpty { "Unknown" }
        while (true) {
            val request = SmsRequest(draft.number, name, location, "Help")
            if (SmsMessage.calculateLength(request.text, false)[0] == 1) return request
            name = name.substring(0, name.offsetByCodePoints(name.length, -1)).trimEnd().ifEmpty { "Unknown" }
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun currentCoordinates(context: Context): String? {
        val fine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!fine && !coarse) return null
        val manager = context.getSystemService(LocationManager::class.java) ?: return null
        return withTimeoutOrNull(12_000) {
            suspendCancellableCoroutine { continuation ->
                val provider = if (fine) LocationManager.GPS_PROVIDER else LocationManager.NETWORK_PROVIDER
                val signal = CancellationSignal()
                continuation.invokeOnCancellation { signal.cancel() }
                try {
                    LocationManagerCompat.getCurrentLocation(manager, provider, signal, ContextCompat.getMainExecutor(context)) { location ->
                        val format = if (fine) "%.5f,%.5f" else "~%.3f,%.3f"
                        continuation.resume(location?.let { String.format(Locale.US, format, it.latitude, it.longitude) })
                    }
                } catch (_: RuntimeException) {
                    continuation.resume(null)
                }
            }
        }
    }
}
