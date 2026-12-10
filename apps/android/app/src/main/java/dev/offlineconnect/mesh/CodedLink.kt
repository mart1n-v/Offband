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
import dev.offlineconnect.proto.Frame
import dev.offlineconnect.proto.FrameCodec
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
        fun onCodedBytes(key: String, bytes: ByteArray, sequence: Int, receivedAtMs: Long, receivedElapsedMs: Long)
        fun onCodedDataSent(key: String, messageId: String)
        fun onCodedLinkDown(key: String, reason: String)
        fun onCodedConnectFailed(hint: String, reason: String)
    }

    /** Called when a central connects to us, so the Coded advertising set can be re-enabled. */
    @Volatile var onPeripheralConnected: (() -> Unit)? = null

    private inner class Conn(val key: String, val device: BluetoothDevice, val central: Boolean) {
        var gatt: BluetoothGatt? = null
        var rx: BluetoothGattCharacteristic? = null
        var mtu = 23
        var hint: String? = null
        val nonce = ByteArray(16).also { random.nextBytes(it) }
        var ready = false
        var up = false
        var coded = false
        var handshakeSent = false
        var peerNonce: ByteArray? = null
        val controls = ArrayDeque<OutFrame>()
        val data = ArrayDeque<OutFrame>()
        /** Finish the current frame before selecting a higher-priority one. */
        var sending: OutFrame? = null
        var busySince = 0L
        var inStartedAt = 0L
        var inChunks = 0
        var rxSequence = 0
        var txSequence = 0
        var fastInterval = false
        var lastDataAt = 0L
        /** When the stack first refused the chunk at the head of the queue (0 = not refused). */
        var refusedSince = 0L
        val inBuf = ByteArrayOutputStream()
        var inType = -1
        var phy: String? = null
    }

    /** One queued frame, for timing logs and the engine's "anything still queued?" check. */
    private class OutFrame(
        val bytes: Int, val chunks: List<ByteArray>, val enqueuedAt: Long, val isFrame: Boolean, val messageId: String?,
        val kind: String, val sequence: Int,
    ) {
        val isData get() = kind == "DATA"
        var firstSentAt = 0L
        var doneChunks = 0
    }

    private val random = SecureRandom()
    private val queuedFrames = ConcurrentHashMap<String, Int>() // link key -> frames not fully sent
    private val thread = HandlerThread("coded-link").apply { start() }
    private val h = Handler(thread.looper)
    private val manager = context.getSystemService(BluetoothManager::class.java)
    private var server: BluetoothGattServer? = null
    private var serverTx: BluetoothGattCharacteristic? = null
    private var serverGeneration = 0L
    private var nextServerAttempt = 0L
    private var nextLinkId = 0L
    private val linkGroup = UUID.randomUUID().toString().take(8)
    private val sightings = HashMap<String, BluetoothDevice>() // device ID hint -> last Coded sighting
    private val conns = HashMap<String, Conn>() // link key -> connection
    private var running = false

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
            conns.values.toList().forEach { teardown(it, "networking stopped", notify = false) }
            closeServer()
            thread.quitSafely()
        }
    }

    fun onRadioChanged(enabled: Boolean) = h.post {
        if (!running) return@post
        conns.values.toList().forEach { teardown(it, "Bluetooth restarted", notify = true) }
        sightings.clear()
        closeServer()
        nextServerAttempt = 0
        if (enabled) openServer()
    }

    /** A Coded PHY beacon from [hint] was heard; remember where to connect. */
    fun seen(hint: String, device: BluetoothDevice) = h.post {
        val previous = sightings.put(hint, device)
        if (previous != null && previous != device) {
            events.trace(EventCategory.DISCOVERY, hint) { "Peer advertising address changed" }
        }
    }

    /** Opens a long-range link to [hint] if one isn't already up or being set up. */
    fun connect(hint: String) = h.post {
        if (!running) return@post
        val device = sightings[hint]
        val skip = when {
            conns.values.any { it.hint == hint } -> "already connected or connecting"
            conns.values.any { it.central && !it.up } -> "another connection is in progress"
            device == null -> "peer has no current advertising address"
            conns.containsKey(device.address) -> "address already has a connection"
            else -> null
        }
        if (skip != null || device == null) {
            events.trace(EventCategory.GATT, hint) { "Connect skipped · $skip" }
            return@post
        }
        val address = device.address
        val conn = Conn(nextLinkKey(), device, central = true).also { it.hint = hint }
        conns[address] = conn
        events.log(EventCategory.CONN, "long-range: connecting to $hint over BLE Coded PHY · link=${conn.key}", peerId = hint)
        try {
            conn.gatt = device.connectGatt(
                context, false, gattCallback, BluetoothDevice.TRANSPORT_LE,
                BluetoothDevice.PHY_LE_CODED_MASK, h,
            )
            if (conn.gatt == null) teardown(conn, "connectGatt returned null", notify = true)
        } catch (e: Exception) {
            teardown(conn, "connect failed: ${e.message}", notify = true)
        }
        watchHandshake(conn)
    }

    /** Queues one protocol frame. A link that is gone reports itself down instead. */
    fun send(key: String, frame: Frame) {
        val bytes = FrameCodec.encode(frame)
        val kind = frame.type
        val messageId = frame.messageId
        h.post {
            val conn = conns.values.firstOrNull { it.key == key }
            if (conn == null || !conn.up) {
                events.trace(EventCategory.FRAME, messageId = messageId) { "Tx $kind refused · link=$key is closed" }
                listener?.onCodedLinkDown(key, "send on a closed long-range link")
                return@post
            }
            enqueue(conn, TYPE_FRAME, bytes, kind, messageId)
            pump(conn)
        }
    }

    private fun nextLinkKey() = "ble:$linkGroup:${++nextLinkId}"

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
        val tx = BluetoothGattCharacteristic(TX, BluetoothGattCharacteristic.PROPERTY_NOTIFY, BluetoothGattCharacteristic.PERMISSION_READ)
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
        } else {
            events.trace(EventCategory.GATT) { "GATT server service registration requested" }
        }
    }

    private fun closeServer() {
        serverGeneration++
        if (server != null) events.trace(EventCategory.GATT) { "Closing GATT server" }
        try {
            server?.close()
        } catch (e: Exception) {
            events.trace(EventCategory.GATT) { "GATT server close failed · ${e.javaClass.simpleName}" }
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
            h.post {
                if (generation != serverGeneration) return@post
                events.trace(EventCategory.GATT) { "GATT server service registration callback · status=$status" }
                if (status == BluetoothGatt.GATT_SUCCESS) return@post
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
                    val conn = Conn(nextLinkKey(), device, central = false)
                    conns[address] = conn
                    traceGatt(conn) { "Peripheral connected · status=$status" }
                    onPeripheralConnected?.invoke()
                    watchHandshake(conn)
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED && existing != null) {
                    teardown(existing, "remote disconnected or out of range (status $status)", notify = true)
                }
            }
        }

        override fun onMtuChanged(device: BluetoothDevice, mtu: Int) {
            h.post {
                if (generation != serverGeneration) return@post
                val conn = conns[device.address]?.takeIf { !it.central } ?: return@post
                traceGatt(conn) { "Peripheral MTU changed · mtu=$mtu previous=${conn.mtu}" }
                conn.mtu = mtu
            }
        }

        override fun onDescriptorWriteRequest(
            device: BluetoothDevice, requestId: Int, descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray?,
        ) {
            h.post {
                if (generation != serverGeneration) return@post
                if (responseNeeded) respond(device, requestId)
                val conn = conns[device.address]?.takeIf { !it.central } ?: return@post
                val enable = descriptor.uuid == CCCD && value?.contentEquals(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == true
                traceGatt(conn) {
                    "Descriptor write · notificationsEnabled=$enable prepared=$preparedWrite responseNeeded=$responseNeeded offset=$offset"
                }
                if (enable) {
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
                if (status != BluetoothGatt.GATT_SUCCESS) teardown(conn, "notification failed (status $status)", notify = true) else chunkDone(conn)
            }
        }
    }

    private fun respond(device: BluetoothDevice, requestId: Int) {
        try {
            if (server?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null) != true) {
                events.trace(EventCategory.GATT, conns[device.address]?.hint) { "GATT response rejected · requestId=$requestId" }
            }
        } catch (e: Exception) {
            events.trace(EventCategory.GATT, conns[device.address]?.hint) { "GATT response failed · requestId=$requestId ${e.javaClass.simpleName}" }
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
            traceGatt(conn) { "Central connection state · status=$status state=$newState" }
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                val requested = gatt.requestMtu(MTU)
                traceGatt(conn) { "MTU request · mtu=$MTU accepted=$requested" }
                if (!requested) discoverServices(conn, gatt)
            } else {
                teardown(conn, if (conn.up) "remote disconnected or out of range (status $status)" else "connection failed (status $status)", notify = true)
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            val conn = connOf(gatt) ?: return
            traceGatt(conn) { "Central MTU callback · status=$status mtu=$mtu previous=${conn.mtu}" }
            if (status == BluetoothGatt.GATT_SUCCESS) conn.mtu = mtu
            if (!discoverServices(conn, gatt)) teardown(conn, "service discovery could not start", notify = true)
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            val conn = connOf(gatt) ?: return
            val service = gatt.getService(SERVICE)
            val rx = service?.getCharacteristic(RX)
            val tx = service?.getCharacteristic(TX)
            val cccd = tx?.getDescriptor(CCCD)
            traceGatt(conn) {
                "Service discovery callback · status=$status service=${service != null} rx=${rx != null} tx=${tx != null} cccd=${cccd != null}"
            }
            if (status != BluetoothGatt.GATT_SUCCESS || rx == null || cccd == null) {
                teardown(conn, "peer has no Offline Connect long-range service", notify = true)
                return
            }
            conn.rx = rx
            val localNotifications = gatt.setCharacteristicNotification(tx, true)
            val ok = if (Build.VERSION.SDK_INT >= 33) {
                gatt.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                @Suppress("DEPRECATION")
                gatt.writeDescriptor(cccd)
            }
            traceGatt(conn) { "Enable notifications requested · localAccepted=$localNotifications descriptorWriteAccepted=$ok" }
            if (!ok) teardown(conn, "could not enable notifications", notify = true)
        }

        override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            val conn = connOf(gatt) ?: return
            traceGatt(conn) { "Descriptor write callback · status=$status" }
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

    private fun discoverServices(conn: Conn, gatt: BluetoothGatt): Boolean {
        val started = gatt.discoverServices()
        traceGatt(conn) { "GATT service discovery requested · accepted=$started" }
        return started
    }

    // ------------------------------------------------------------------ chunking and handshake

    private fun sendHandshake(conn: Conn) {
        if (conn.handshakeSent) return
        conn.handshakeSent = true
        enqueue(conn, TYPE_HANDSHAKE, hexToBytes(selfId) + conn.nonce, "HANDSHAKE", null)
        pump(conn)
    }

    private fun enqueue(conn: Conn, type: Int, payload: ByteArray, kind: String, messageId: String?) {
        val chunks = Chunks.split(payload, conn.mtu, type)
        val frame = OutFrame(payload.size, chunks, SystemClock.elapsedRealtime(), type == TYPE_FRAME, messageId, kind, ++conn.txSequence)
        if (frame.isData) conn.data.addLast(frame) else conn.controls.addLast(frame)
        if (type == TYPE_FRAME) queuedFrames.merge(conn.key, 1, Int::plus)
        traceTx(conn, frame) {
            "Queued · bytes=${frame.bytes} chunks=${chunks.size} mtu=${conn.mtu} controlQueue=${conn.controls.size} dataQueue=${conn.data.size}"
        }
        if (frame.isData) markData(conn)
    }

    /** The stack finished sending the in-flight chunk: account for it and send the next one. */
    private fun chunkDone(conn: Conn) {
        val completedAt = SystemClock.elapsedRealtime()
        val submittedAt = conn.busySince
        conn.busySince = 0
        val frame = conn.sending
        if (frame == null) {
            traceGatt(conn) { "Send completion callback with no active frame" }
            return
        }
        traceTx(conn, frame) {
            "Chunk ${frame.doneChunks + 1}/${frame.chunks.size} completed · callbackMs=" +
                if (submittedAt == 0L) "unknown" else (completedAt - submittedAt).toString()
        }
        if (++frame.doneChunks == frame.chunks.size) {
            conn.sending = null
            if (frame.isFrame) queuedFrames.computeIfPresent(conn.key) { _, n -> (n - 1).takeIf { it > 0 } }
            if (frame.isData) frame.messageId?.let { listener?.onCodedDataSent(conn.key, it) }
            traceTx(conn, frame) {
                "Frame completed · bytes=${frame.bytes} queueMs=${frame.firstSentAt - frame.enqueuedAt} " +
                    "gattMs=${completedAt - frame.firstSentAt} remaining=${queued(conn.key)}"
            }
            if (frame.bytes >= DATA_FRAME_BYTES) {
                events.log(
                    EventCategory.DEBUG,
                    "long-range: sent ${frame.bytes} B to ${conn.hint} in ${frame.chunks.size} chunk(s): " +
                        "${completedAt - frame.firstSentAt} ms through GATT, ${frame.firstSentAt - frame.enqueuedAt} ms queued " +
                        "(MTU ${conn.mtu}, ${queued(conn.key)} frame(s) still queued)",
                    peerId = conn.hint, messageId = frame.messageId,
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
            traceGatt(conn) { "Connection priority request threw ${e.javaClass.simpleName}" }
            false
        }
        traceGatt(conn) { "Connection priority requested · priority=${if (fast) "high" else "balanced"} accepted=$ok" }
        if (ok) conn.fastInterval = fast
        if (fast) conn.lastDataAt = SystemClock.elapsedRealtime()
    }

    /** Sends the next queued chunk; GATT allows only one outstanding operation per link. */
    private fun pump(conn: Conn) {
        if (conns[conn.device.address] !== conn || !conn.ready || !conn.coded || conn.busySince != 0L) return
        val frame = conn.sending ?: (conn.controls.removeFirstOrNull() ?: conn.data.removeFirstOrNull()) ?: return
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
                if (conn.refusedSince != 0L) {
                    traceTx(conn, frame) { "Stack busy cleared · busyMs=${now - conn.refusedSince}" }
                }
                conn.refusedSince = 0
                conn.busySince = now
                if (frame.firstSentAt == 0L) frame.firstSentAt = now
                traceTx(conn, frame) { "Chunk ${frame.doneChunks + 1}/${frame.chunks.size} submitted · bytes=${chunk.size}" }
            }
            SEND_BUSY -> {
                if (conn.refusedSince == 0L) {
                    conn.refusedSince = now
                    traceTx(conn, frame) { "Stack busy · chunk=${frame.doneChunks + 1} retryInMs=$RETRY_PUMP_MS" }
                }
                if (now - conn.refusedSince > OP_TIMEOUT_MS) {
                    events.log(EventCategory.ERROR, "long-range: Bluetooth stack refused to send to ${conn.hint} for ${OP_TIMEOUT_MS / 1000}s", peerId = conn.hint)
                    teardown(conn, "send stalled", notify = true)
                } else {
                    h.postDelayed({ pump(conn) }, RETRY_PUMP_MS) // the stack is busy; try again shortly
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
            statusOf(gatt.writeCharacteristic(rx, chunk, writeType()))
        } else {
            @Suppress("DEPRECATION")
            rx.value = chunk
            rx.writeType = writeType()
            @Suppress("DEPRECATION")
            if (gatt.writeCharacteristic(rx)) SEND_OK else SEND_BUSY
        }
    }

    /**
     * Without-response writes don't wait a connection event for each ATT response, so several
     * packets fit in one event. Link-layer delivery is still acknowledged, and our protocol ACKs
     * every message. Android 10+ paces them through onCharacteristicWrite; older versions could
     * overflow, so they keep acknowledged writes.
     */
    private fun writeType() =
        if (Build.VERSION.SDK_INT >= 29) BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE else BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT

    private fun notifyChunk(conn: Conn, chunk: ByteArray): Int {
        val s = server ?: return SEND_NO_LINK
        val tx = serverTx ?: return SEND_NO_LINK
        return if (Build.VERSION.SDK_INT >= 33) {
            statusOf(s.notifyCharacteristicChanged(conn.device, tx, false, chunk))
        } else {
            @Suppress("DEPRECATION")
            tx.value = chunk
            @Suppress("DEPRECATION")
            if (s.notifyCharacteristicChanged(conn.device, tx, false)) SEND_OK else SEND_BUSY
        }
    }

    private fun statusOf(code: Int) = when (code) {
        BluetoothStatusCodes.SUCCESS -> SEND_OK
        BluetoothStatusCodes.ERROR_GATT_WRITE_REQUEST_BUSY, BluetoothStatusCodes.ERROR_UNKNOWN -> SEND_BUSY
        else -> code
    }

    private fun receive(conn: Conn, chunk: ByteArray) {
        if (chunk.isEmpty()) {
            traceGatt(conn) { "Ignored empty incoming chunk" }
            return
        }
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
            conn.rxSequence++
        }
        conn.inType = type
        conn.inChunks++
        traceRx(conn) { "Chunk ${conn.inChunks} received · type=$type bytes=${chunk.size} last=$last" }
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
        traceRx(conn) {
            "Frame assembled · type=$type bytes=${payload.size} chunks=${conn.inChunks} assemblyMs=${receivedElapsedMs - conn.inStartedAt}"
        }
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
                listener?.onCodedBytes(conn.key, payload, conn.rxSequence, receivedAtMs, receivedElapsedMs)
            } else {
                teardown(conn, "frame before Coded handshake", notify = true)
            }
            else -> teardown(conn, "protocol error: unknown chunk type $type", notify = true)
        }
    }

    private fun onHandshake(conn: Conn, payload: ByteArray) {
        if (conn.peerNonce != null) {
            traceGatt(conn) { "Ignored repeated transport handshake" }
            return
        }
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
        traceGatt(conn) { "Peer transport handshake accepted" }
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
                "chunks up to ${minOf(conn.mtu - 3, Chunks.MAX_ATTR_LEN)} B" +
                if (conn.central) ", ${if (Build.VERSION.SDK_INT >= 29) "unacknowledged" else "acknowledged"} writes" else "",
            peerId = hint,
        )
        listener?.onCodedLinkUp(conn.key, hint, !conn.central, token)
    }

    private fun requestCodedPhy(conn: Conn) {
        val mask = BluetoothDevice.PHY_LE_CODED_MASK
        val option = BluetoothDevice.PHY_OPTION_S8
        traceGatt(conn) { "Requesting LE Coded in both directions · S8 preferred" }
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
        traceGatt(conn) { "PHY callback · tx=${phyName(txPhy)}($txPhy) rx=${phyName(rxPhy)}($rxPhy) status=$status" }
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
        traceGatt(conn) {
            "Closing connection · reason=$reason up=${conn.up} ready=${conn.ready} phy=${conn.phy} mtu=${conn.mtu} " +
                "queued=${queued(conn.key)} tx=${conn.sending?.sequence} rxChunks=${if (conn.inType == -1) 0 else conn.inChunks}"
        }
        conns.remove(conn.device.address)
        queuedFrames.remove(conn.key)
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
            traceGatt(conn) { "Connection cleanup threw ${e.javaClass.simpleName}" }
        }
        if (!notify) return
        when {
            conn.up -> listener?.onCodedLinkDown(conn.key, reason)
            conn.central && conn.hint != null -> listener?.onCodedConnectFailed(conn.hint!!, reason)
        }
    }

    /** Drops links whose GATT operation never completed. */
    private val watchdog = object : Runnable {
        override fun run() {
            if (!running) return
            val now = SystemClock.elapsedRealtime()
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

    private fun traceGatt(conn: Conn, text: () -> String) =
        events.trace(EventCategory.GATT, conn.hint) { "link=${conn.key} ${text()}" }

    private fun traceRx(conn: Conn, text: () -> String) =
        events.trace(EventCategory.FRAME, conn.hint) { "link=${conn.key} rx=${conn.rxSequence} ${text()}" }

    private fun traceTx(conn: Conn, frame: OutFrame, text: () -> String) =
        events.trace(EventCategory.FRAME, conn.hint, frame.messageId) {
            "link=${conn.key} tx=${frame.sequence} ${frame.kind} ${text()}"
        }

    private fun phyName(phy: Int) = when (phy) {
        BluetoothDevice.PHY_LE_1M -> "1M"
        BluetoothDevice.PHY_LE_2M -> "2M"
        BluetoothDevice.PHY_LE_CODED -> "Coded"
        else -> "unknown"
    }

    companion object {
        const val CODED_PHY_LABEL = "LE Coded (S8 requested)"
        val SERVICE: UUID = UUID.fromString("7f3c1e2b-5b4d-4c6e-9a8b-0f1e2d3c4b5b")
        val RX: UUID = UUID.fromString("7f3c1e2c-5b4d-4c6e-9a8b-0f1e2d3c4b5b")
        val TX: UUID = UUID.fromString("7f3c1e2d-5b4d-4c6e-9a8b-0f1e2d3c4b5b")
        private val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        private val TOKEN_LABEL = "offline-connect/ble-token/v1".toByteArray(Charsets.UTF_8)
        private const val TYPE_HANDSHAKE = 1
        private const val TYPE_FRAME = 2
        private const val MTU = 517
        private const val HANDSHAKE_TIMEOUT_MS = 20_000L
        private const val OP_TIMEOUT_MS = 8_000L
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
