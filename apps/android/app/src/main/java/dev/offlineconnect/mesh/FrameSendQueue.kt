package dev.offlineconnect.mesh

/** Keep control frames ordered while giving chat traffic a turn on a busy link. */
internal class FrameSendQueue<T : Any> {
    private val controls = ArrayDeque<T>()
    private val data = ArrayDeque<T>()
    private var controlBurst = 0

    fun enqueue(frame: T, isData: Boolean) {
        if (isData) data.addLast(frame) else controls.addLast(frame)
    }

    fun isEmpty() = controls.isEmpty() && data.isEmpty()

    fun takeNext(): T? {
        if (controls.isNotEmpty() && (data.isEmpty() || controlBurst < MAX_CONTROL_BURST)) {
            controlBurst = (controlBurst + 1).coerceAtMost(MAX_CONTROL_BURST)
            return controls.removeFirst()
        }
        controlBurst = 0
        return data.removeFirstOrNull()
    }

    private companion object {
        const val MAX_CONTROL_BURST = 2
    }
}
