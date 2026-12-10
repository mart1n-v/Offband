package dev.offlineconnect.mesh

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import kotlin.random.Random

class ChunksTest {
    private fun join(chunks: List<ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        chunks.forEachIndexed { i, c ->
            val last = c[0].toInt() and 0x80 != 0
            assertEquals("only the final chunk is marked last", i == chunks.lastIndex, last)
            out.write(c, 1, c.size - 1)
        }
        return out.toByteArray()
    }

    @Test fun neverExceedsTheBluetoothAttributeLimitEvenWithLargeMtu() {
        val frame = Random(1).nextBytes(1500) // a private message is ~600+ bytes
        for (mtu in listOf(517, 515, 247, 185, 23)) {
            val chunks = Chunks.split(frame, mtu, 2)
            assertTrue(chunks.all { it.size <= Chunks.MAX_ATTR_LEN && it.size <= mtu - 3 })
            assertArrayEquals(frame, join(chunks))
        }
    }

    @Test fun headerCarriesTypeAndSmallPayloadsAreOneChunk() {
        val chunks = Chunks.split(ByteArray(24) { it.toByte() }, 517, 1)
        assertEquals(1, chunks.size)
        assertEquals(0x81, chunks[0][0].toInt() and 0xff)
    }

    @Test fun emptyPayloadStillSendsOneFinalChunk() {
        val chunks = Chunks.split(ByteArray(0), 517, 2)
        assertEquals(1, chunks.size)
        assertEquals(0x82, chunks[0][0].toInt() and 0xff)
    }
}
