package dev.offlineconnect.mesh

/**
 * Splits a payload into GATT-sized chunks: one header byte (bit 7 = last chunk, bits 0..6 = type)
 * followed by payload bytes. A chunk is at most MTU - 3 bytes and never more than 512, the largest
 * attribute value Bluetooth allows (Android throws for longer values).
 */
object Chunks {
    const val MAX_ATTR_LEN = 512

    fun split(payload: ByteArray, mtu: Int, type: Int): List<ByteArray> {
        require(type in 0..0x7f)
        val size = (minOf(mtu - 3, MAX_ATTR_LEN) - 1).coerceAtLeast(1)
        val out = ArrayList<ByteArray>()
        var i = 0
        do {
            val end = minOf(i + size, payload.size)
            val last = end == payload.size
            val chunk = ByteArray(1 + end - i)
            chunk[0] = ((if (last) 0x80 else 0) or type).toByte()
            System.arraycopy(payload, i, chunk, 1, end - i)
            out += chunk
            i = end
        } while (!last)
        return out
    }
}
