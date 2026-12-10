package dev.offlineconnect.mesh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PeripheralNotificationsTest {
    @Test fun departingPhoneReleasesTheServerSlotForTheRemainingPeer() {
        val queue = PeripheralNotifications()
        queue.enqueue("departing")
        assertEquals("departing", queue.takeNext())
        queue.enqueue("remaining")
        assertNull(queue.takeNext())

        assertFalse(queue.disconnect("departing", 6_000))
        assertEquals("remaining", queue.takeNext())
        assertFalse(queue.complete("departing"))
        assertTrue(queue.complete("remaining"))
        assertNull(queue.takeNext())
    }

    @Test fun peersTakeTurnsAndBusySubmissionsDoNotHoldTheServer() {
        val queue = PeripheralNotifications()
        queue.enqueue("first")
        queue.enqueue("second")
        assertEquals("first", queue.takeNext())
        assertTrue(queue.release("first"))
        queue.enqueue("first")
        assertEquals("second", queue.takeNext())
        queue.enqueue("second")
        assertTrue(queue.complete("second"))
        assertEquals("first", queue.takeNext())
        assertTrue(queue.complete("first"))
        assertNull(queue.takeNext())
    }

    @Test fun twoStallsWithoutAnyCompletionTriggerServerRecovery() {
        val queue = PeripheralNotifications()
        queue.enqueue("departing")
        queue.enqueue("other-peer")
        assertEquals("departing", queue.takeNext())
        assertFalse(queue.disconnect("departing", 6_000))
        assertEquals("other-peer", queue.takeNext())
        assertTrue(queue.disconnect("other-peer", 12_000))
        queue.clear()

        queue.enqueue("reconnected")
        assertEquals("reconnected", queue.takeNext())
        assertTrue(queue.complete("reconnected"))
    }

    @Test fun aSuccessfulNotificationClearsThePreviousStall() {
        val queue = PeripheralNotifications()
        queue.enqueue("old")
        assertEquals("old", queue.takeNext())
        assertFalse(queue.disconnect("old", 6_000))
        queue.enqueue("working")
        assertEquals("working", queue.takeNext())
        assertTrue(queue.complete("working"))
        queue.enqueue("later")
        assertEquals("later", queue.takeNext())
        assertFalse(queue.disconnect("later", 12_000))
    }
}
