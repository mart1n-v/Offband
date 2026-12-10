package dev.offlineconnect.sms

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SmsRelaySelectionTest {
    @Test
    fun prefersTheStrongestDirectRelay() {
        val routes = listOf(
            SmsRelayRoute("strong", false, "via", 200),
            SmsRelayRoute("weak", true, "weak", 260),
            SmsRelayRoute("indirect", false, "via", 280),
        )
        val signals = mapOf("strong" to -65, "weak" to -86, "via" to -55)
        assertEquals("strong", selectSmsRelay(routes, setOf("weak", "via"), signals, now = 100))
    }

    @Test
    fun prefersAnIndirectRelayWithAReachableNextHop() {
        val routes = listOf(
            SmsRelayRoute("expired", true, "expired", 100),
            SmsRelayRoute("reachable", false, "via", 200),
            SmsRelayRoute("disconnected", false, "gone", 280),
        )
        assertEquals("reachable", selectSmsRelay(routes, setOf("via"), emptyMap(), now = 100))
    }

    @Test
    fun returnsNoRelayWhenAllAdvertisementsHaveExpired() {
        val route = SmsRelayRoute("expired", true, "expired", 99)
        assertNull(selectSmsRelay(listOf(route), setOf("expired"), emptyMap(), now = 100))
    }
}
