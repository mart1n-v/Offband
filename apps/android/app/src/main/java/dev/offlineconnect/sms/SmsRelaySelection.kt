package dev.offlineconnect.sms

internal data class SmsRelayRoute(
    val deviceId: String,
    val directlyLinked: Boolean,
    val nextHop: String?,
    val expiresAt: Long,
)

/** Direct Coded PHY signal strength estimates proximity. A live first hop is preferred for indirect routes. */
internal fun selectSmsRelay(
    routes: List<SmsRelayRoute>, linked: Set<String>, freshSignals: Map<String, Int>, now: Long,
): String? = routes.filter { it.expiresAt > now }.maxWithOrNull(
    compareBy<SmsRelayRoute> {
        when {
            it.directlyLinked || it.deviceId in freshSignals -> 2
            it.nextHop in linked || it.nextHop in freshSignals -> 1
            else -> 0
        }
    }.thenBy {
        freshSignals[it.deviceId] ?: if (it.directlyLinked) Int.MIN_VALUE else freshSignals[it.nextHop] ?: Int.MIN_VALUE
    }.thenBy { it.expiresAt }.thenBy { it.deviceId },
)?.deviceId
