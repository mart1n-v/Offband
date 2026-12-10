package dev.offlineconnect.mesh

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReceiptPathTest {
    @Test
    fun repeatedCompletedSendsWithoutReceiptsRefreshAnOtherwiseLiveLink() {
        val firstSend = 1_100L
        val lastReceiptBeforeSend = 1_000L
        assertFalse(receiptPathStalled(1, firstSend, lastReceiptBeforeSend))
        assertFalse(receiptPathStalled(2, firstSend, lastReceiptBeforeSend))
        assertTrue(receiptPathStalled(3, firstSend, lastReceiptBeforeSend))
        assertFalse(receiptPathStalled(3, firstSend, 1_200L))
    }
}
