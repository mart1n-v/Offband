package dev.offlineconnect.mesh

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertisingSet
import android.bluetooth.le.AdvertisingSetCallback
import android.bluetooth.le.AdvertisingSetParameters
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelUuid
import android.os.SystemClock
import dev.offlineconnect.data.EventCategory
import dev.offlineconnect.data.EventLog
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.math.pow

/** Recent readings received over one PHY. */
data class Reading(val rssi: Int, val samples: Int, val lastSeen: Long) {
    fun ageMs(now: Long = SystemClock.elapsedRealtime()) = now - lastSeen
}

/** Smoothed BLE signal readings for one nearby phone. */
data class Signal(
    val deviceId: String,
    /** Median of recent samples, dBm. */
    val rssi: Int,
    val min: Int,
    val max: Int,
    val samples: Int,
    /** SystemClock.elapsedRealtime() of the last sample. */
    val lastSeen: Long,
    /** Normal 1M PHY beacon, which every BLE phone can send and hear. */
    val legacy: Reading? = null,
    /** LE Coded PHY (Bluetooth 5 "long range") beacon; only if both phones support it. */
    val coded: Reading? = null,
) {
    fun ageMs(now: Long = SystemClock.elapsedRealtime()) = now - lastSeen

    /** 0..4 bars. */
    val bars: Int
        get() = when {
            rssi >= -60 -> 4
            rssi >= -70 -> 3
            rssi >= -80 -> 2
            rssi >= -90 -> 1
            else -> 0
        }

    /**
     * Log-distance path-loss estimate. Very rough: walls, bodies, phone orientation and the
     * radio chip move it by a factor of 2 or more. [ref1m] is the RSSI measured at 1 m.
     */
    fun distanceMeters(ref1m: Int, pathLossExponent: Double = 2.2): Double =
        10.0.pow((ref1m - rssi) / (10 * pathLossExponent))
}

/**
 * Each phone runs a small BLE beacon (it is also how phones find each other):
 * it advertises service data containing its device ID and scans for other phones' beacons. That
 * gives an RSSI per person, including people in range who are not linked yet.
 */
@SuppressLint("MissingPermission") // permissions are checked before networking starts; failures are caught
class Proximity(private val context: Context, private val selfId: String, private val events: EventLog) {

    private val idBytes = selfId.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private val thread = HandlerThread("proximity").apply { start() }
    private val h = Handler(thread.looper)
    private val samples = HashMap<String, ArrayDeque<Pair<Long, Int>>>()
    private val perPhy = HashMap<Pair<String, Boolean>, ArrayDeque<Pair<Long, Int>>>() // (id, coded)
    private var codedCallback: AdvertisingSetCallback? = null
    private var codedAdvertisingSet: AdvertisingSet? = null
    private var codedRequestAt = 0L
    private val lastCodedSighting = HashMap<String, Long>()

    /** Called (on the proximity thread) for every phone heard on Coded PHY, at most every 2 s each. */
    @Volatile var onCodedSighting: ((String, BluetoothDevice, Int, Long) -> Unit)? = null
    private val extremes = HashMap<String, Pair<Int, Int>>()
    private var running = false
    private var scanning = false
    private var scanStartedAt = 0L
    private var advertising = false

    private val _signals = MutableStateFlow<Map<String, Signal>>(emptyMap())
    val signals: StateFlow<Map<String, Signal>> = _signals

    private val adapter get() = context.getSystemService(BluetoothManager::class.java)?.adapter
    private val readyAdapter get() = try {
        adapter?.takeIf { it.isEnabled }
    } catch (e: SecurityException) {
        null
    }

    /** Whether this phone can send and hear Coded PHY (long range) beacons. */
    val codedSupported: Boolean
        get() = try {
            adapter?.let { it.isLeCodedPhySupported && it.isLeExtendedAdvertisingSupported } == true
        } catch (e: Exception) {
            false
        }

    private val _codedActive = MutableStateFlow(false)
    /** True once the Coded PHY beacon is actually on air. */
    val codedActive: StateFlow<Boolean> = _codedActive

    fun start() = h.post {
        if (running) return@post
        running = true
        startAll()
        h.postDelayed(refresh, REFRESH_MS)
        h.postDelayed(recover, RECOVER_MS)
        h.postDelayed(publishTick, 1_000)
    }

    fun stop() {
        h.post {
            running = false
            h.removeCallbacksAndMessages(null)
            stopAll()
            _signals.value = emptyMap()
            thread.quitSafely()
        }
    }

    fun onRadioChanged(enabled: Boolean) = h.post {
        if (!running) return@post
        stopAll()
        lastCodedSighting.clear()
        if (enabled) startAll()
    }

    fun resetExtremes() = h.post { extremes.clear(); publish() }

    /** A stack link event can silently stop a connectable advertising set. */
    fun rearmCoded(refreshScan: Boolean) = h.post {
        if (!running || readyAdapter == null || !codedSupported) return@post
        _codedActive.value = false
        h.removeCallbacks(ensureCoded)
        h.postDelayed(ensureCoded, REARM_DELAY_MS)
        if (refreshScan) {
            val delay = (scanStartedAt + RECOVER_MS - SystemClock.elapsedRealtime()).coerceAtLeast(REARM_DELAY_MS)
            h.removeCallbacks(ensureScan)
            h.postDelayed(ensureScan, delay)
        }
    }

    private val ensureScan = object : Runnable {
        override fun run() {
            if (!running || readyAdapter == null) return
            val delay = scanStartedAt + RECOVER_MS - SystemClock.elapsedRealtime()
            if (delay > 0) {
                h.postDelayed(this, delay)
                return
            }
            stopScan()
            startScan()
        }
    }

    private val ensureCoded = Runnable {
        if (!running || readyAdapter == null || !codedSupported || _codedActive.value) return@Runnable
        val now = SystemClock.elapsedRealtime()
        if (codedRequestAt != 0L && now - codedRequestAt < RECOVER_MS) return@Runnable
        if (codedRequestAt != 0L) {
            events.log(EventCategory.RADIO, "long-range: restarting Coded beacon after an advertising callback timed out")
            stopCoded()
        }
        val set = codedAdvertisingSet
        if (set == null) {
            startAdvertising()
        } else {
            try {
                codedRequestAt = now
                set.enableAdvertising(true, 0, 0)
            } catch (e: Exception) {
                events.log(EventCategory.ERROR, "long-range: could not rearm the Coded beacon: ${e.message}")
                stopCoded()
                startAdvertising()
            }
        }
    }

    private val refresh = object : Runnable {
        override fun run() {
            // Android downgrades scans that run for 30+ minutes; restart well before that.
            stopAll()
            startAll()
            h.postDelayed(this, REFRESH_MS)
        }
    }

    private val recover = object : Runnable {
        override fun run() {
            if (!running) return
            if (readyAdapter != null) {
                if (!advertising) startAdvertising()
                ensureCoded.run()
                if (!scanning) startScan()
            }
            h.postDelayed(this, RECOVER_MS)
        }
    }

    private val publishTick = object : Runnable {
        override fun run() {
            publish()
            h.postDelayed(this, 1_000)
        }
    }

    private fun startAll() {
        startAdvertising()
        startScan()
    }

    private fun stopAll() {
        stopCoded()
        stopScan()
        try {
            if (advertising) adapter?.bluetoothLeAdvertiser?.stopAdvertising(advertiseCallback)
        } catch (e: Exception) {
            // Adapter turned off or permission revoked: nothing left to stop.
        }
        advertising = false
    }

    private fun stopScan() {
        h.removeCallbacks(ensureScan)
        try {
            if (scanning) adapter?.bluetoothLeScanner?.stopScan(scanCallback)
        } catch (_: Exception) {
            // The adapter may already be turning off.
        }
        scanning = false
    }

    private fun stopCoded() {
        val callback = codedCallback
        codedCallback = null
        codedAdvertisingSet = null
        codedRequestAt = 0L
        _codedActive.value = false
        h.removeCallbacks(ensureCoded)
        try {
            if (callback != null) adapter?.bluetoothLeAdvertiser?.stopAdvertisingSet(callback)
        } catch (_: Exception) {
            // The adapter may already be turning off.
        }
    }

    private fun startAdvertising() {
        val advertiser = readyAdapter?.bluetoothLeAdvertiser ?: return
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(false)
            .build()
        val data = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .setIncludeTxPowerLevel(false)
            .addServiceData(SERVICE, idBytes)
            .build()
        if (!advertising) {
            try {
                advertiser.startAdvertising(settings, data, advertiseCallback)
                advertising = true
            } catch (e: Exception) {
                events.log(EventCategory.ERROR, "signal beacon could not advertise: ${e.message}")
            }
        }
        if (codedSupported && codedCallback == null) startCodedAdvertising(advertiser, data)
    }

    /**
     * A second, long-range copy of the beacon on LE Coded PHY (S8 coding, ~4x the 1M range in the
     * open). It is connectable: [CodedLink] accepts long-range message links through it.
     */
    private fun startCodedAdvertising(advertiser: android.bluetooth.le.BluetoothLeAdvertiser, data: AdvertiseData) {
        val params = AdvertisingSetParameters.Builder()
            .setLegacyMode(false)
            .setConnectable(true)
            .setScannable(false)
            .setPrimaryPhy(BluetoothDevice.PHY_LE_CODED)
            .setSecondaryPhy(BluetoothDevice.PHY_LE_CODED)
            .setInterval(AdvertisingSetParameters.INTERVAL_LOW)
            .setTxPowerLevel(AdvertisingSetParameters.TX_POWER_HIGH)
            .build()
        val callback = newCodedCallback()
        codedCallback = callback
        codedRequestAt = SystemClock.elapsedRealtime()
        try {
            advertiser.startAdvertisingSet(params, data, null, null, null, callback)
        } catch (e: Exception) {
            events.log(EventCategory.ERROR, "long-range (Coded PHY) beacon could not start: ${e.message}")
            stopCoded()
        }
    }

    private fun newCodedCallback() = object : AdvertisingSetCallback() {
        override fun onAdvertisingSetStarted(set: AdvertisingSet?, txPower: Int, status: Int) {
            h.post {
                if (codedCallback !== this) return@post
                codedRequestAt = 0L
                if (status == ADVERTISE_SUCCESS && set != null) {
                    codedAdvertisingSet = set
                    _codedActive.value = true
                    events.log(EventCategory.RANGE, "long-range (Coded PHY) beacon on air at $txPower dBm")
                } else {
                    stopCoded()
                    events.log(EventCategory.ERROR, "long-range (Coded PHY) beacon failed (status $status)")
                }
            }
        }

        override fun onAdvertisingEnabled(set: AdvertisingSet?, enable: Boolean, status: Int) {
            h.post {
                if (codedCallback !== this || set !== codedAdvertisingSet) return@post
                codedRequestAt = 0L
                if (status == ADVERTISE_SUCCESS || (enable && status == ADVERTISE_FAILED_ALREADY_STARTED)) {
                    _codedActive.value = enable
                    if (!enable) {
                        h.removeCallbacks(ensureCoded)
                        h.postDelayed(ensureCoded, REARM_DELAY_MS)
                    }
                } else {
                    events.log(EventCategory.ERROR, "long-range (Coded PHY) beacon could not rearm (status $status)")
                    stopCoded()
                    h.postDelayed(ensureCoded, REARM_DELAY_MS)
                }
            }
        }
    }

    private fun startScan() {
        val scanner = readyAdapter?.bluetoothLeScanner ?: return
        val filter = ScanFilter.Builder().setServiceData(SERVICE, ByteArray(0)).build()
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY) // the beacon is the only discovery now
            .apply {
                // Extended scanning on every PHY hears both the 1M and the Coded beacons.
                if (codedSupported) setLegacy(false).setPhy(ScanSettings.PHY_LE_ALL_SUPPORTED)
            }
            .build()
        try {
            scanStartedAt = SystemClock.elapsedRealtime()
            scanner.startScan(listOf(filter), settings, scanCallback)
            scanning = true
        } catch (e: Exception) {
            events.log(EventCategory.ERROR, "signal scan could not start: ${e.message}")
        }
    }

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartFailure(errorCode: Int) {
            h.post {
                advertising = errorCode == ADVERTISE_FAILED_ALREADY_STARTED
                if (!advertising) {
                    events.log(EventCategory.ERROR, "signal beacon advertise failed (code $errorCode)")
                }
            }
        }
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val data = result.scanRecord?.getServiceData(SERVICE) ?: return
            if (data.size != 8) return
            val id = data.joinToString("") { "%02x".format(it) }
            val rssi = result.rssi
            val coded = result.primaryPhy == BluetoothDevice.PHY_LE_CODED
            val device = result.device
            val seenAt = TimeUnit.NANOSECONDS.toMillis(result.timestampNanos)
            h.post {
                if (!running) return@post
                record(id, rssi, coded)
                if (coded && id != selfId && result.isConnectable) {
                    if (seenAt - (lastCodedSighting[id] ?: 0L) >= SIGHTING_EVERY_MS) {
                        lastCodedSighting[id] = seenAt
                        onCodedSighting?.invoke(id, device, rssi, seenAt)
                    }
                }
            }
        }

        override fun onScanFailed(errorCode: Int) {
            h.post {
                scanning = false
                events.log(EventCategory.ERROR, "signal scan failed (code $errorCode)")
            }
        }
    }

    private fun record(id: String, rssi: Int, coded: Boolean) {
        if (id == selfId) return
        val now = SystemClock.elapsedRealtime()
        perPhy.getOrPut(id to coded) { ArrayDeque() }.apply {
            addLast(now to rssi)
            while (size > WINDOW || (isNotEmpty() && now - first().first > WINDOW_MS)) removeFirst()
        }
        val q = samples.getOrPut(id) { ArrayDeque() }
        q.addLast(now to rssi)
        while (q.size > WINDOW || (q.isNotEmpty() && now - q.first().first > WINDOW_MS)) q.removeFirst()
        val median = q.map { it.second }.sorted()[q.size / 2]
        val (lo, hi) = extremes[id] ?: (median to median)
        extremes[id] = minOf(lo, median) to maxOf(hi, median)
    }

    private fun publish() {
        val now = SystemClock.elapsedRealtime()
        samples.entries.removeAll { now - (it.value.lastOrNull()?.first ?: 0) > FORGET_MS }
        perPhy.entries.removeAll { now - (it.value.lastOrNull()?.first ?: 0) > FORGET_MS }
        fun reading(id: String, coded: Boolean): Reading? = perPhy[id to coded]
            ?.takeIf { it.isNotEmpty() && now - it.last().first < BEACON_FRESH_MS }
            ?.let { q -> Reading(q.map { it.second }.sorted()[q.size / 2], q.size, q.last().first) }
        _signals.value = samples.mapValues { (id, q) ->
            val values = q.map { it.second }.sorted()
            val (lo, hi) = extremes[id] ?: (values[values.size / 2] to values[values.size / 2])
            Signal(id, values[values.size / 2], lo, hi, q.size, q.last().first, reading(id, false), reading(id, true))
        }
    }

    companion object {
        /** Random 128-bit UUID identifying Offline Connect beacons. */
        val SERVICE: ParcelUuid = ParcelUuid(UUID.fromString("7f3c1e2a-5b4d-4c6e-9a8b-0f1e2d3c4b5a"))
        private const val WINDOW = 7
        private const val WINDOW_MS = 8_000L
        const val BEACON_FRESH_MS = 10_000L
        private const val FORGET_MS = 120_000L
        private const val REFRESH_MS = 10 * 60 * 1000L
        private const val RECOVER_MS = 7_000L
        private const val REARM_DELAY_MS = 300L
        private const val SIGHTING_EVERY_MS = 2_000L

        /** Typical BLE RSSI at 1 m with high TX power; replaced by calibration. */
        const val DEFAULT_REF_1M = -59
    }
}
