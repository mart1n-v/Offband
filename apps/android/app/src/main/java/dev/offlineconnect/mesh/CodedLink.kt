package dev.offlineconnect.mesh

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import dev.offlineconnect.crypto.Crypto
import dev.offlineconnect.data.EventCategory
import dev.offlineconnect.data.EventLog
import dev.offlineconnect.proto.MAX_FRAME_BYTES
import java.io.ByteArrayOutputStream
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.UUID

/**
 * The app's only transport: links over BLE LE Coded PHY (S8 coding: 125 kbps, about 4x the range
 * of normal BLE in the open), carrying the protocol frames only after both PHYs report Coded.
 *
 * - Discovery: the connectable Coded PHY beacon from [Proximity]. Each sighting is handed to the
 *   engine, which decides (tie-breaker, capacity, backoff) whether to call [connect].
 * - Link: a GATT connection. The central writes chunks to [RX]; the peripheral notifies on [TX].
 * - Chunks: one header byte (bit 7 = last chunk, bits 0..6 = type), then payload. Type 1 is the
 *   transport handshake, type 2 a protocol frame. Frames are sent one at a time, in order.
 * - Handshake: each side sends its 8-byte device ID hint and a 16-byte random nonce. The link
 *   token is SHA-256("offline-connect/ble-token/v1" | central nonce | peripheral nonce); HELLO
 *   signs it, so key ownership is proven per link and a HELLO can't be replayed on another one.
 *
 * All state is confined to one HandlerThread; GATT callbacks are delivered on it.
 */
@SuppressLint("MissingPermission") // permissions are granted before networking starts; failures are caught
class CodedLink(
    private val context: Context,
    private val selfId: String,
    private val events: EventLog,
) {
    /** Receives link events; set before [start]. */
    @Volatile var listener: Listener? = null

    interface Listener {
        fun onCodedLinkUp(key: String, hint: String, incoming: Boolean, token: ByteArray)
        fun onCodedBytes(key: String, bytes: ByteArray, receivedAtMs: Long, receivedElapsedMs: Long)
        fun onCodedDataSent(key: String, messageId: String)
        fun onCodedLinkDown(key: String, reason: String)
        fun onCodedConnectFailed(hint: String, reason: String)
    }

    /** A link change may have stopped the connectable Coded advertising set. */
    @Volatile var onDiscoveryRefresh: ((refreshScan: Boolean) -> Unit)? = null

    private inner class Conn(val key: String, val device: BluetoothDevice, val central: Boolean) {
        var gatt: BluetoothGatt? = null
        var rx: BluetoothGattCharacteristic? = null
        var mtu = 23
        var hint: String? = null
        val nonce = ByteArray(16).also { random.nextBytes(it) }
        var connected = !central
        var ready = false
        var indications = false
        var up = false
        var coded = false
        var handshakeSent = false
        var peerNonce: ByteArray? = null
        val outbound = FrameSendQueue<OutFrame>()
        /** Finish the current frame before selecting a higher-priority one. */
        var sending: OutFrame? = null
        var busySince = 0L
        var inStartedAt = 0L
        var inChunks = 0
        var fastInterval = false
        var lastDataAt = 0L
        /** When the stack first refused the chunk at the head of the queue (0 = not refused). */
        var refusedSince = 0L
        var retryScheduled = false
        val inBuf = ByteArrayOutputStream()
        var inType = -1
        var phy: String? = null
    }

    /** One queued frame, for timing logs and the engine's "anything still queued?" check. */
    private class OutFrame(
        val bytes: Int, val chunks: List<ByteArray>, val enqueuedAt: Long, val isFrame: Boolean, val messageId: String?,
    ) {
        var firstSentAt = 0L
        var doneChunks = 0
    }

    private val random = SecureRandom()
    private val notifications = PeripheralNotifications()
    private val queuedFrames = ConcurrentHashMap<String, Int>() // link key -> frames not fully sent
    private val thread = HandlerThread("coded-link").apply { start() }
    private val h = Handler(thread.looper)
    private val manager = context.getSystemService(BluetoothManager::class.java)
    private var server: BluetoothGattServer? = null
    private var serverTx: BluetoothGattCharacteristic? = null
    private var serverGeneration = 0L
    private var nextServerAttempt = 0L
    private var nextLinkId = 0L
    private data class SightedDevice(val device: BluetoothDevice, val seenAt: Long)

    private val sightings = HashMap<String, SightedDevice>()
    private val conns = HashMap<String, Conn>() // link key -> connection
    private var running = false
    private var drainPosted = false
    private var serverRecoveryPending = false

    fun start() = h.post {
        if (running) return@post
        running = true
        openServer()
        h.postDelayed(watchdog, 1_000)
    }

    fun stop() {
        h.post {
            running = false
            h.removeCallbacksAndMessages(null)
            notifications.clear()
            conns.values.toList().forEach { teardown(it, "networking stopped", notify = false) }
            closeServer()
            thread.quitSafely()
        }
    }

    fun onRadioChanged(enabled: Boolean) = h.post {
        if (!running) return@post
        h.removeCallbacks(recoverServer)
        serverRecoveryPending = false
        notifications.clear()
        conns.values.toList().forEach { teardown(it, "Bluetooth restarted", notify = true) }
        sightings.clear()
        closeServer()
        nextServerAttempt = 0
        if (enabled) openServer()
    }

    /** A Coded PHY beacon from [hint] was heard; remember where to connect. */
    fun seen(hint: String, device: BluetoothDevice, seenAt: Long) = h.post {
        if (running && seenAt >= (sightings[hint]?.seenAt ?: 0L)) sightings[hint] = SightedDevice(device, seenAt)
    }

    /** Start one outgoing attempt, skipping candidates that have already connected or gone quiet. */
    fun connect(candidates: List<String>) = h.post {
        if (!running || conns.values.any { it.central && !it.up }) return@post
        val now = SystemClock.elapsedRealtime()
        val (hint, device) = candidates.firstNotNullOfOrNull { hint ->
            val sighting = sightings[hint] ?: return@firstNotNullOfOrNull null
            if (now - sighting.seenAt > FRESH_BEACON_MS || conns.containsKey(sighting.device.address) ||
                conns.values.any { it.hint == hint }
            ) return@firstNotNullOfOrNull null
            hint to sighting.device
        } ?: return@post
        val address = device.address
        val conn = Conn(KEY_PREFIX + address + ":" + ++nextLinkId, device, central = true).also { it.hint = hint }
        conns[address] = conn
        events.log(EventCategory.CONN, "long-range: connecting to $hint over BLE Coded PHY", peerId = hint)
        try {
            conn.gatt = device.connectGatt(
                context, false, gattCallback, BluetoothDevice.TRANSPORT_LE,
                BluetoothDevice.PHY_LE_CODED_MASK, h,
            )
            if (conn.gatt == null) teardown(conn, "connectGatt returned null", notify = true)
        } catch (e: Exception) {
            teardown(conn, "connect failed: ${e.message}", notify = true)
        }
        h.postDelayed({
            if (conns[address] === conn && !conn.connected) teardown(conn, "GATT connection timed out", notify = true)
        }, CONNECT_TIMEOUT_MS)
    }

    /** Queues one protocol frame. A link that is gone reports itself down instead. */
    fun send(key: String, frame: ByteArray, messageId: String? = null) = h.post {
        val conn = conns.values.firstOrNull { it.key == key }
        if (conn == null || !conn.up) {
            listener?.onCodedLinkDown(key, "send on a closed long-range link")
            return@post
        }
        enqueue(conn, TYPE_FRAME, frame, messageId)
        pump(conn)
    }

    /** Live IP packets may be dropped under backpressure. TCP handles retransmission. */
    internal fun sendPacket(key: String, bytes: ByteArray) = h.post {
        val conn = conns.values.firstOrNull { it.key == key && it.up } ?: return@post
        val frame = OutFrame(bytes.size, Chunks.split(bytes, conn.mtu, TYPE_FRAME), SystemClock.elapsedRealtime(), false, null)
        if (conn.outbound.enqueuePacket(frame)) {
            markData(conn)
            pump(conn)
        }
    }

    fun close(key: String) = h.post {
        conns.values.firstOrNull { it.key == key }?.let { teardown(it, "closed", notify = false) }
    }

    /** Frames queued on [key] that have not fully left the phone yet. Safe from any thread. */
    fun queued(key: String): Int = queuedFrames[key] ?: 0

    // ------------------------------------------------------------------ peripheral (GATT server)

    private fun openServer() {
        nextServerAttempt = SystemClock.elapsedRealtime() + SERVER_RETRY_MS
        val s = try {
            val bluetooth = manager ?: return
            val adapter = bluetooth.adapter ?: return
            if (!adapter.isEnabled || !adapter.isLeCodedPhySupported || !adapter.isLeExtendedAdvertisingSupported) return
            bluetooth.openGattServer(context, serverCallback(++serverGeneration))
        } catch (e: Exception) {
            events.log(EventCategory.ERROR, "long-range: GATT server could not open: ${e.message}")
            null
        } ?: return
        val service = BluetoothGattService(SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        val rx = BluetoothGattCharacteristic(
            RX,
            BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
            BluetoothGattCharacteristic.PERMISSION_WRITE,
        )
        val tx = BluetoothGattCharacteristic(
            TX,
            BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_INDICATE,
            BluetoothGattCharacteristic.PERMISSION_READ,
        )
        tx.addDescriptor(
            BluetoothGattDescriptor(CCCD, BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE),
        )
        service.addCharacteristic(rx)
        service.addCharacteristic(tx)
        server = s
        serverTx = tx
        val registering = try {
            s.addService(service)
        } catch (e: Exception) {
            events.log(EventCategory.ERROR, "long-range: GATT service registration failed: ${e.message}")
            closeServer()
            return
        }
        if (!registering) {
            events.log(EventCategory.ERROR, "long-range: GATT service registration could not start")
            closeServer()
        }
    }

    private fun closeServer() {
        serverGeneration++
        try {
            server?.close()
        } catch (e: Exception) {
        }
        server = null
        serverTx = null
    }

    private fun watchHandshake(conn: Conn) {
        h.postDelayed({
            if (conns[conn.device.address] === conn && !conn.up) {
                val reason = if (conn.coded) "handshake timeout" else "Coded PHY not confirmed (${conn.phy ?: "unknown"})"
                teardown(conn, reason, notify = true)
            }
        }, HANDSHAKE_TIMEOUT_MS)
    }

    private fun serverCallback(generation: Long) = object : BluetoothGattServerCallback() {
        override fun onServiceAdded(status: Int, service: BluetoothGattService) {
            if (status == BluetoothGatt.GATT_SUCCESS) return
            h.post {
                if (generation != serverGeneration) return@post
                events.log(EventCategory.ERROR, "long-range: GATT service registration failed (status $status)")
                closeServer()
            }
        }

        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            h.post {
                if (generation != serverGeneration) return@post
                val address = device.address
                val existing = conns[address]
                if (existing?.central == true) return@post // our own outgoing connection; the client callback owns it
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    if (!running || existing != null) return@post
                    val conn = Conn(KEY_PREFIX + address + ":" + ++nextLinkId, device, central = false)
                    conns[address] = conn
                    onDiscoveryRefresh?.invoke(false)
                    watchHandshake(conn)
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED && existing != null) {
                    teardown(existing, "remote disconnected or out of range (status $status)", notify = true)
                }
            }
        }

        override fun onMtuChanged(device: BluetoothDevice, mtu: Int) {
            h.post { if (generation == serverGeneration) conns[device.address]?.takeIf { !it.central }?.mtu = mtu }
        }

        override fun onDescriptorWriteRequest(
            device: BluetoothDevice, requestId: Int, descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray?,
        ) {
            h.post {
                if (generation != serverGeneration) return@post
                if (responseNeeded) respond(device, requestId)
                val conn = conns[device.address]?.takeIf { !it.central } ?: return@post
                if (descriptor.uuid != CCCD || preparedWrite || offset != 0) return@post
                val indication = value?.contentEquals(BluetoothGattDescriptor.ENABLE_INDICATION_VALUE) == true
                if (indication || value?.contentEquals(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == true) {
                    conn.indications = indication
                    conn.ready = true
                    requestCodedPhy(conn)
                    advanceHandshake(conn)
                }
            }
        }

        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice, requestId: Int, characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray?,
        ) {
            h.post {
                if (generation != serverGeneration) return@post
                if (responseNeeded) respond(device, requestId)
                val bytes = value ?: return@post
                val conn = conns[device.address]?.takeIf { !it.central } ?: return@post
                if (characteristic.uuid == RX) receive(conn, bytes)
            }
        }

        override fun onPhyUpdate(device: BluetoothDevice, txPhy: Int, rxPhy: Int, status: Int) {
            postPhy(device, txPhy, rxPhy, status)
        }

        override fun onPhyRead(device: BluetoothDevice, txPhy: Int, rxPhy: Int, status: Int) {
            postPhy(device, txPhy, rxPhy, status)
        }

        private fun postPhy(device: BluetoothDevice, txPhy: Int, rxPhy: Int, status: Int) {
            h.post {
                if (generation != serverGeneration) return@post
                conns[device.address]?.takeIf { !it.central }?.let { updatePhy(it, txPhy, rxPhy, status) }
            }
        }

        override fun onNotificationSent(device: BluetoothDevice, status: Int) {
            h.post {
                if (generation != serverGeneration) return@post
                val conn = conns[device.address]?.takeIf { !it.central } ?: return@post
                if (!notifications.complete(conn.key)) return@post
                if (status != BluetoothGatt.GATT_SUCCESS) teardown(conn, "notification failed (status $status)", notify = true) else chunkDone(conn)
                scheduleNotifications()
            }
        }
    }

    private fun respond(device: BluetoothDevice, requestId: Int) {
        try {
            server?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
        } catch (e: Exception) {
        }
    }

    // ------------------------------------------------------------------ central (GATT client)

    private fun connOf(gatt: BluetoothGatt): Conn? = conns[gatt.device.address]?.takeIf { it.central && it.gatt === gatt }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            val conn = connOf(gatt)
            if (conn == null) {
                if (newState == BluetoothProfile.STATE_DISCONNECTED) gatt.close()
                return
            }
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                if (conn.connected) return
                conn.connected = true
                watchHandshake(conn)
                if (!gatt.requestMtu(MTU) && !gatt.discoverServices()) {
                    teardown(conn, "service discovery could not start", notify = true)
                }
            } else {
                teardown(conn, if (conn.up) "remote disconnected or out of range (status $status)" else "connection failed (status $status)", notify = true)
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            val conn = connOf(gatt) ?: return
            if (status == BluetoothGatt.GATT_SUCCESS) conn.mtu = mtu
            if (!gatt.discoverServices()) teardown(conn, "service discovery could not start", notify = true)
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            val conn = connOf(gatt) ?: return
            val service = gatt.getService(SERVICE)
            val rx = service?.getCharacteristic(RX)
            val tx = service?.getCharacteristic(TX)
            val cccd = tx?.getDescriptor(CCCD)
            if (status != BluetoothGatt.GATT_SUCCESS || rx == null || tx == null || cccd == null) {
                teardown(conn, "peer has no Offline Connect long-range service", notify = true)
                return
            }
            conn.rx = rx
            if (!gatt.setCharacteristicNotification(tx, true)) {
                teardown(conn, "could not register for incoming GATT chunks", notify = true)
                return
            }
            conn.indications = tx.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0
            val subscription = if (conn.indications) BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
                else BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            val ok = if (Build.VERSION.SDK_INT >= 33) {
                gatt.writeDescriptor(cccd, subscription) == BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                cccd.value = subscription
                @Suppress("DEPRECATION")
                gatt.writeDescriptor(cccd)
            }
            if (!ok) teardown(conn, "could not enable notifications", notify = true)
        }

        override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            val conn = connOf(gatt) ?: return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                teardown(conn, "enabling notifications failed (status $status)", notify = true)
                return
            }
            conn.ready = true
            setFastInterval(conn, true) // the first exchange (HELLO, offers) is the busiest moment
            requestCodedPhy(conn)
            advanceHandshake(conn)
        }

        override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            val conn = connOf(gatt) ?: return
            if (status != BluetoothGatt.GATT_SUCCESS) teardown(conn, "write failed (status $status)", notify = true) else chunkDone(conn)
        }

        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
            val conn = connOf(gatt) ?: return
            if (characteristic.uuid == TX) receive(conn, value)
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            // API 33+ also calls the variant above; only older versions need this one.
            if (Build.VERSION.SDK_INT >= 33) return
            val conn = connOf(gatt) ?: return
            @Suppress("DEPRECATION")
            val value = characteristic.value ?: return
            if (characteristic.uuid == TX) receive(conn, value)
        }

        override fun onPhyUpdate(gatt: BluetoothGatt, txPhy: Int, rxPhy: Int, status: Int) {
            connOf(gatt)?.let { updatePhy(it, txPhy, rxPhy, status) }
        }

        override fun onPhyRead(gatt: BluetoothGatt, txPhy: Int, rxPhy: Int, status: Int) {
            connOf(gatt)?.let { updatePhy(it, txPhy, rxPhy, status) }
        }
    }

    // ------------------------------------------------------------------ chunking and handshake

    private fun sendHandshake(conn: Conn) {
        if (conn.handshakeSent) return
        conn.handshakeSent = true
        enqueue(conn, TYPE_HANDSHAKE, hexToBytes(selfId) + conn.nonce)
        pump(conn)
    }

    private fun enqueue(conn: Conn, type: Int, payload: ByteArray, messageId: String? = null) {
        val chunks = Chunks.split(payload, conn.mtu, type)
        val frame = OutFrame(payload.size, chunks, SystemClock.elapsedRealtime(), type == TYPE_FRAME, messageId)
        conn.outbound.enqueue(frame, isData = messageId != null)
        if (type == TYPE_FRAME) queuedFrames.merge(conn.key, 1, Int::plus)
        if (messageId != null) markData(conn)
    }

    /** The stack finished sending the in-flight chunk: account for it and send the next one. */
    private fun chunkDone(conn: Conn) {
        conn.busySince = 0
        val frame = conn.sending ?: return
        if (++frame.doneChunks == frame.chunks.size) {
            conn.sending = null
            if (frame.isFrame) queuedFrames.computeIfPresent(conn.key) { _, n -> (n - 1).takeIf { it > 0 } }
            frame.messageId?.let { listener?.onCodedDataSent(conn.key, it) }
            if (frame.bytes >= DATA_FRAME_BYTES) {
                val now = SystemClock.elapsedRealtime()
                events.log(
                    EventCategory.DEBUG,
                    "long-range: sent ${frame.bytes} B to ${conn.hint} in ${frame.chunks.size} chunk(s): " +
                        "${now - frame.firstSentAt} ms on air, ${frame.firstSentAt - frame.enqueuedAt} ms queued " +
                        "(MTU ${conn.mtu}, ${if (conn.fastInterval) "fast" else "balanced"} interval, ${queued(conn.key)} frame(s) still queued)",
                    peerId = conn.hint,
                )
            }
        }
        pump(conn)
    }

    /** Data is flowing: on the central, ask for a short connection interval (more radio time). */
    private fun markData(conn: Conn) {
        conn.lastDataAt = SystemClock.elapsedRealtime()
        if (conn.central && !conn.fastInterval) setFastInterval(conn, true)
    }

    private fun setFastInterval(conn: Conn, fast: Boolean) {
        val gatt = conn.gatt ?: return
        val ok = try {
            gatt.requestConnectionPriority(if (fast) BluetoothGatt.CONNECTION_PRIORITY_HIGH else BluetoothGatt.CONNECTION_PRIORITY_BALANCED)
        } catch (e: Exception) {
            false
        }
        if (ok) conn.fastInterval = fast
        if (fast) conn.lastDataAt = SystemClock.elapsedRealtime()
    }

    /** Client writes are per link. All server notifications share one callback stream. */
    private fun pump(conn: Conn) {
        if (conns[conn.device.address] !== conn || !conn.ready || !conn.coded || conn.busySince != 0L || conn.retryScheduled) return
        if (conn.sending == null && conn.outbound.isEmpty()) return
        if (conn.central) sendNextChunk(conn) else {
            notifications.enqueue(conn.key)
            scheduleNotifications()
        }
    }

    private fun scheduleNotifications() {
        if (!running || drainPosted || serverRecoveryPending) return
        drainPosted = true
        h.post(drainNotifications)
    }

    private val drainNotifications = Runnable {
        drainPosted = false
        while (running && !serverRecoveryPending) {
            val key = notifications.takeNext() ?: break
            val conn = conns.values.firstOrNull { it.key == key }
            if (conn != null && conn.ready && conn.coded) sendNextChunk(conn)
            if (conn != null && conn.busySince != 0L) break
            notifications.release(key)
        }
    }

    private fun sendNextChunk(conn: Conn) {
        val frame = conn.sending ?: conn.outbound.takeNext() ?: return
        conn.sending = frame
        val chunk = frame.chunks[frame.doneChunks]
        val result = try {
            if (conn.central) writeChunk(conn, chunk) else notifyChunk(conn, chunk)
        } catch (e: Exception) {
            // Never retry silently: a chunk the stack rejects outright would block the queue forever.
            events.log(EventCategory.ERROR, "long-range: sending ${chunk.size}-byte chunk to ${conn.hint} failed: ${e.javaClass.simpleName}: ${e.message}", peerId = conn.hint)
            teardown(conn, "send failed (${e.javaClass.simpleName})", notify = true)
            return
        }
        val now = SystemClock.elapsedRealtime()
        when (result) {
            SEND_OK -> {
                conn.refusedSince = 0
                conn.busySince = now
                if (frame.firstSentAt == 0L) frame.firstSentAt = now
            }
            SEND_BUSY -> {
                if (conn.refusedSince == 0L) conn.refusedSince = now
                if (now - conn.refusedSince > OP_TIMEOUT_MS) {
                    events.log(EventCategory.ERROR, "long-range: Bluetooth stack refused to send to ${conn.hint} for ${OP_TIMEOUT_MS / 1000}s", peerId = conn.hint)
                    teardown(conn, "send stalled", notify = true)
                } else {
                    conn.retryScheduled = true
                    h.postDelayed({
                        conn.retryScheduled = false
                        pump(conn)
                    }, RETRY_PUMP_MS)
                }
            }
            else -> {
                events.log(EventCategory.ERROR, "long-range: sending to ${conn.hint} failed with status $result", peerId = conn.hint)
                teardown(conn, "send failed (status $result)", notify = true)
            }
        }
    }

    /** [SEND_OK], [SEND_BUSY] (try again shortly) or an Android status code meaning failure. */
    private fun writeChunk(conn: Conn, chunk: ByteArray): Int {
        val gatt = conn.gatt ?: return SEND_NO_LINK
        val rx = conn.rx ?: return SEND_NO_LINK
        return if (Build.VERSION.SDK_INT >= 33) {
            statusOf(gatt.writeCharacteristic(rx, chunk, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT))
        } else {
            @Suppress("DEPRECATION")
            rx.value = chunk
            rx.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            @Suppress("DEPRECATION")
            if (gatt.writeCharacteristic(rx)) SEND_OK else SEND_BUSY
        }
    }

    private fun notifyChunk(conn: Conn, chunk: ByteArray): Int {
        val s = server ?: return SEND_NO_LINK
        val tx = serverTx ?: return SEND_NO_LINK
        return if (Build.VERSION.SDK_INT >= 33) {
            statusOf(s.notifyCharacteristicChanged(conn.device, tx, conn.indications, chunk))
        } else {
            @Suppress("DEPRECATION")
            tx.value = chunk
            @Suppress("DEPRECATION")
            if (s.notifyCharacteristicChanged(conn.device, tx, conn.indications)) SEND_OK else SEND_BUSY
        }
    }

    private fun statusOf(code: Int) = when (code) {
        BluetoothStatusCodes.SUCCESS -> SEND_OK
        BluetoothStatusCodes.ERROR_GATT_WRITE_REQUEST_BUSY, BluetoothStatusCodes.ERROR_UNKNOWN -> SEND_BUSY
        else -> code
    }

    private fun receive(conn: Conn, chunk: ByteArray) {
        if (chunk.isEmpty()) return
        val header = chunk[0].toInt() and 0xff
        val type = header and 0x7f
        val last = header and 0x80 != 0
        if (conn.inType != -1 && conn.inType != type) {
            teardown(conn, "protocol error: interleaved chunks", notify = true)
            return
        }
        if (conn.inType == -1) {
            conn.inStartedAt = SystemClock.elapsedRealtime()
            conn.inChunks = 0
        }
        conn.inType = type
        conn.inChunks++
        conn.inBuf.write(chunk, 1, chunk.size - 1)
        if (conn.inBuf.size() > MAX_FRAME_BYTES + 64) {
            teardown(conn, "protocol error: frame too large", notify = true)
            return
        }
        if (!last) return
        val receivedElapsedMs = SystemClock.elapsedRealtime()
        val receivedAtMs = System.currentTimeMillis()
        val payload = conn.inBuf.toByteArray()
        conn.inBuf.reset()
        conn.inType = -1
        if (payload.size >= DATA_FRAME_BYTES) {
            markData(conn)
            events.log(
                EventCategory.DEBUG,
                "long-range: received ${payload.size} B from ${conn.hint} in ${conn.inChunks} chunk(s) over " +
                    "${receivedElapsedMs - conn.inStartedAt} ms",
                peerId = conn.hint,
            )
        }
        when (type) {
            TYPE_HANDSHAKE -> onHandshake(conn, payload)
            TYPE_FRAME -> if (conn.up && conn.coded) {
                listener?.onCodedBytes(conn.key, payload, receivedAtMs, receivedElapsedMs)
            } else {
                teardown(conn, "frame before Coded handshake", notify = true)
            }
            else -> teardown(conn, "protocol error: unknown chunk type $type", notify = true)
        }
    }

    private fun onHandshake(conn: Conn, payload: ByteArray) {
        if (conn.peerNonce != null) return
        if (payload.size != 24) {
            teardown(conn, "protocol error: bad handshake", notify = true)
            return
        }
        val hint = payload.copyOfRange(0, 8).joinToString("") { "%02x".format(it) }
        val peerNonce = payload.copyOfRange(8, 24)
        if (hint == selfId) {
            teardown(conn, "peer claims our own ID", notify = true)
            return
        }
        if (conn.central && conn.hint != null && conn.hint != hint) {
            events.log(EventCategory.CONN, "long-range: peer at ${conn.hint}'s address says it is $hint", peerId = hint)
        }
        conn.hint = hint
        conn.peerNonce = peerNonce
        advanceHandshake(conn)
    }

    private fun advanceHandshake(conn: Conn) {
        if (!conn.ready || !conn.coded || conn.up) return
        if (conn.central) sendHandshake(conn)
        val peerNonce = conn.peerNonce ?: return
        val hint = conn.hint ?: return
        if (!conn.central) sendHandshake(conn)
        if (conns[conn.device.address] !== conn) return
        val central = if (conn.central) conn.nonce else peerNonce
        val peripheral = if (conn.central) peerNonce else conn.nonce
        val token = Crypto.sha256(TOKEN_LABEL + central + peripheral)
        conn.up = true
        events.log(
            EventCategory.CONN,
            "long-range: link with $hint up as ${if (conn.central) "central" else "peripheral"}; MTU ${conn.mtu}, " +
                "chunks up to ${minOf(conn.mtu - 3, Chunks.MAX_ATTR_LEN)} B, " +
                if (conn.indications) "confirmed indications" else "notifications",
            peerId = hint,
        )
        listener?.onCodedLinkUp(conn.key, hint, !conn.central, token)
    }

    private fun requestCodedPhy(conn: Conn) {
        val mask = BluetoothDevice.PHY_LE_CODED_MASK
        val option = BluetoothDevice.PHY_OPTION_S8
        try {
            if (conn.central) {
                conn.gatt?.setPreferredPhy(mask, mask, option)
                conn.gatt?.readPhy()
            } else {
                server?.setPreferredPhy(conn.device, mask, mask, option)
                server?.readPhy(conn.device)
            }
        } catch (e: Exception) {
            events.log(EventCategory.ERROR, "long-range: could not request or read PHY: ${e.message}", peerId = conn.hint)
        }
    }

    private fun updatePhy(conn: Conn, txPhy: Int, rxPhy: Int, status: Int) {
        if (status != BluetoothGatt.GATT_SUCCESS) return
        val label = when {
            txPhy == rxPhy && txPhy == BluetoothDevice.PHY_LE_CODED -> CODED_PHY_LABEL
            txPhy == rxPhy -> "LE ${phyName(txPhy)}"
            else -> "LE tx ${phyName(txPhy)} / rx ${phyName(rxPhy)}"
        }
        if (label == conn.phy) return
        conn.phy = label
        events.log(EventCategory.CONN, "long-range: link with ${conn.hint ?: conn.key} on PHY $label", peerId = conn.hint)
        val wasCoded = conn.coded
        conn.coded = txPhy == BluetoothDevice.PHY_LE_CODED && rxPhy == BluetoothDevice.PHY_LE_CODED
        if (wasCoded && !conn.coded) teardown(conn, "link switched away from Coded PHY ($label)", notify = true)
        else advanceHandshake(conn)
    }

    private fun teardown(conn: Conn, reason: String, notify: Boolean) {
        if (conns[conn.device.address] !== conn) return
        conns.remove(conn.device.address)
        queuedFrames.remove(conn.key)
        if (notifications.disconnect(conn.key, SystemClock.elapsedRealtime()) && !serverRecoveryPending) {
            serverRecoveryPending = true
            h.post(recoverServer)
        }
        try {
            if (conn.central) {
                conn.gatt?.disconnect()
                conn.gatt?.close()
            } else if (conn.ready) {
                // Only drop connections that actually spoke our protocol. The GATT server also
                // hears about other apps' BLE connections (a watch, earbuds); leave those alone.
                server?.cancelConnection(conn.device)
            }
        } catch (e: Exception) {
        }
        scheduleNotifications()
        if (running && (conn.up || !conn.central)) onDiscoveryRefresh?.invoke(true)
        if (!notify) return
        when {
            conn.up -> listener?.onCodedLinkDown(conn.key, reason)
            conn.central && conn.hint != null -> listener?.onCodedConnectFailed(conn.hint!!, reason)
        }
    }

    /** Android shares congestion state across links on one GATT server registration. */
    private val recoverServer = Runnable {
        if (!running) return@Runnable
        events.log(EventCategory.CONN, "long-range: restarting the GATT server after repeated notification stalls")
        notifications.clear()
        conns.values.filter { !it.central }.forEach { teardown(it, "GATT server recovery", notify = true) }
        closeServer()
        openServer()
        serverRecoveryPending = false
        onDiscoveryRefresh?.invoke(true)
    }

    /** Drops links whose GATT operation never completed. */
    private val watchdog = object : Runnable {
        override fun run() {
            if (!running) return
            val now = SystemClock.elapsedRealtime()
            sightings.entries.removeAll { now - it.value.seenAt > FRESH_BEACON_MS }
            if (server == null && now >= nextServerAttempt) openServer()
            conns.values.filter { it.busySince != 0L && now - it.busySince > OP_TIMEOUT_MS }.forEach {
                teardown(it, "GATT operation stalled", notify = true)
            }
            // Back to a power-saving interval once no data has moved for a while.
            conns.values.filter { it.central && it.fastInterval && now - it.lastDataAt > IDLE_INTERVAL_MS }.forEach {
                setFastInterval(it, false)
            }
            h.postDelayed(this, 1_000)
        }
    }

    private fun hexToBytes(hex: String) = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private fun phyName(phy: Int) = when (phy) {
        BluetoothDevice.PHY_LE_1M -> "1M"
        BluetoothDevice.PHY_LE_2M -> "2M"
        BluetoothDevice.PHY_LE_CODED -> "Coded"
        else -> "unknown"
    }

    companion object {
        const val KEY_PREFIX = "ble:"
        const val CODED_PHY_LABEL = "LE Coded (S8 requested)"
        val SERVICE: UUID = UUID.fromString("7f3c1e2b-5b4d-4c6e-9a8b-0f1e2d3c4b5a")
        val RX: UUID = UUID.fromString("7f3c1e2c-5b4d-4c6e-9a8b-0f1e2d3c4b5a")
        val TX: UUID = UUID.fromString("7f3c1e2d-5b4d-4c6e-9a8b-0f1e2d3c4b5a")
        private val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        private val TOKEN_LABEL = "offline-connect/ble-token/v1".toByteArray(Charsets.UTF_8)
        private const val TYPE_HANDSHAKE = 1
        private const val TYPE_FRAME = 2
        private const val MTU = 517
        private const val CONNECT_TIMEOUT_MS = 8_000L
        private const val HANDSHAKE_TIMEOUT_MS = 12_000L
        private const val OP_TIMEOUT_MS = 6_000L
        private const val SERVER_RETRY_MS = 5_000L
        private const val RETRY_PUMP_MS = 50L
        /** Frames at least this big are messages (DATA); pings, pongs and ACKs are smaller. */
        private const val DATA_FRAME_BYTES = 200
        private const val IDLE_INTERVAL_MS = 20_000L
        private const val SEND_OK = 0
        private const val SEND_BUSY = -1
        private const val SEND_NO_LINK = -2
    }
}
