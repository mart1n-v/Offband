package dev.offlineconnect.mesh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FrameSendQueueTest {
    @Test
    fun replyGetsATurnWhilePingsKeepArriving() {
        val queue = FrameSendQueue<String>()
        queue.enqueue("ping 1", isData = false)
        queue.enqueue("ping 2", isData = false)
        queue.enqueue("reply", isData = true)

        assertEquals("ping 1", queue.takeNext())
        queue.enqueue("ping 3", isData = false)
        assertEquals("ping 2", queue.takeNext())
        queue.enqueue("ping 4", isData = false)
        assertEquals("reply", queue.takeNext())
        assertEquals("ping 3", queue.takeNext())
        assertEquals("ping 4", queue.takeNext())
        assertTrue(queue.isEmpty())
    }

    @Test
    fun dataAndControlEachKeepTheirOrder() {
        val queue = FrameSendQueue<String>()
        queue.enqueue("hello", isData = false)
        queue.enqueue("receipt", isData = false)
        assertEquals("hello", queue.takeNext())
        assertEquals("receipt", queue.takeNext())

        queue.enqueue("first message", isData = true)
        queue.enqueue("second message", isData = true)
        queue.enqueue("ping", isData = false)
        assertEquals("first message", queue.takeNext())
        assertEquals("ping", queue.takeNext())
        assertEquals("second message", queue.takeNext())
        assertNull(queue.takeNext())
    }
}
