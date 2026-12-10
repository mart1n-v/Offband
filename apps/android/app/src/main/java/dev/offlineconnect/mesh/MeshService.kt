package dev.offlineconnect.mesh

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.LocationManager
import android.os.BatteryManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import dev.offlineconnect.Graph
import dev.offlineconnect.BuildConfig
import dev.offlineconnect.R
import dev.offlineconnect.data.Changes
import dev.offlineconnect.data.EventCategory
import dev.offlineconnect.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Foreground service that owns discovery, connections and forwarding. It is started from the
 * visible activity, survives the activity closing or being removed from Recents
 * (stopWithTask=false), and is restarted by the system after a crash (START_STICKY). Android
 * "Force stop" ends it; the queue lives in SQLite, so the next start resumes pending handoffs.
 */
class MeshService : Service() {

    private var engine: MeshEngine? = null
    private var beacon: Proximity? = null
    private var longRange: CodedLink? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var scope: CoroutineScope? = null
    private var radioReceiverRegistered = false
    private var radioEnabled = false

    @SuppressLint("MissingPermission") // networking starts after Bluetooth permissions are granted
    private fun bluetoothEnabled(): Boolean = try {
        getSystemService(BluetoothManager::class.java)?.adapter?.isEnabled == true
    } catch (e: SecurityException) {
        false
    }

    private val radioReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val e = engine ?: return
            logDeviceState(intent.action?.substringAfterLast('.') ?: "system state change")
            if (intent.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
            // Read the adapter so a broadcast alone cannot cause a radio restart.
            val enabled = bluetoothEnabled()
            if (enabled == radioEnabled) return
            radioEnabled = enabled
            e.onRadioChanged("Bluetooth", enabled)
            longRange?.onRadioChanged(enabled)
            beacon?.onRadioChanged(enabled)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Graph.init(this)
        Graph.events.trace(EventCategory.DEVICE) { "Mesh service created · app=${BuildConfig.VERSION_NAME} sdk=${Build.VERSION.SDK_INT}" }
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            Graph.settings.networkingEnabled = false
            Graph.settings.setSendProbes(false)
            Graph.events.log(EventCategory.SERVICE, "networking stopped by user")
            shutdown()
            stopSelf()
            return START_NOT_STICKY
        }

        if (!enterForeground()) {
            stopSelf()
            return START_NOT_STICKY
        }

        if (intent == null) {
            Graph.events.log(EventCategory.SERVICE, "service restarted by the system")
        }
        val identity = Graph.identity.current
        if (identity == null || !Graph.settings.networkingEnabled) {
            Graph.events.log(EventCategory.SERVICE, if (identity == null) "no identity yet; service stopping" else "networking disabled; service stopping")
            shutdown()
            stopSelf()
            return START_NOT_STICKY
        }

        if (engine == null) {
            val p = Proximity(this, identity.deviceId, Graph.events)
            val c = CodedLink(this, identity.deviceId, Graph.events)
            val e = MeshEngine(identity, Graph.messages, Graph.people, Graph.events, Graph.settings, c) { p.codedSupported }
            c.listener = e.codedListener
            engine = e
            current.value = e
            acquireWakeLock()
            observeForNotification(e)
            c.onPeripheralConnected = { p.rearmCoded() }
            p.onCodedSighting = { id, device ->
                c.seen(id, device)
                e.onCodedSighting(id)
            }
            longRange = c
            e.start()
            c.start()
            beacon = p
            currentProximity.value = p
            p.start()
            radioEnabled = bluetoothEnabled()
            registerRadioReceiver()
            Graph.events.log(
                EventCategory.SERVICE,
                "transport: BLE Coded PHY (S8 requested)",
            )
            logDeviceState("Networking started")
        }
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        Graph.events.log(EventCategory.SERVICE, "app removed from Recents; networking continues")
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        logDeviceState("Mesh service destroyed")
        shutdown()
        super.onDestroy()
    }

    private fun shutdown() {
        scope?.cancel()
        scope = null
        engine?.let {
            it.stop()
            Graph.events.log(EventCategory.SERVICE, "networking service stopped")
        }
        engine = null
        current.value = null
        longRange?.stop()
        longRange = null
        beacon?.stop()
        beacon = null
        currentProximity.value = null
        if (radioReceiverRegistered) {
            unregisterReceiver(radioReceiver)
            radioReceiverRegistered = false
        }
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
    }

    /**
     * BLE scanning checks the location permission (on Android 11 and older always; newer versions
     * still filter some results without it). A "while using the app" grant only reaches a
     * backgrounded or locked phone through a foreground service of type `location` started while
     * the app is visible, so ask for connectedDevice|location and fall back to connectedDevice
     * (e.g. on a sticky restart from the background, where the location type is not allowed).
     */
    private fun enterForeground(): Boolean {
        val notification = buildNotification("Starting…")
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return try {
                startForeground(NOTIFICATION_ID, notification)
                Graph.events.trace(EventCategory.DEVICE) { "Foreground service entered · legacy service type" }
                true
            } catch (e: Exception) {
                Graph.events.log(EventCategory.ERROR, "could not enter foreground: ${e.message}")
                false
            }
        }
        val connected = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        val withLocation = connected or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
        val hasLocation = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        if (hasLocation) {
            try {
                ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, withLocation)
                Graph.events.trace(EventCategory.DEVICE) { "Foreground service entered · connected device and location" }
                return true
            } catch (e: Exception) {
                Graph.events.log(
                    EventCategory.ERROR,
                    "location foreground type refused (${e.javaClass.simpleName}); discovery may fail while the " +
                        "app is in the background. Open the app and restart networking.",
                )
            }
        }
        return try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, connected)
            Graph.events.trace(EventCategory.DEVICE) { "Foreground service entered · connected device" }
            true
        } catch (e: Exception) {
            Graph.events.log(EventCategory.ERROR, "could not enter foreground: ${e.message}")
            false
        }
    }

    /** Keeps the CPU awake for timers (retries, reconnects) while the screen is locked. */
    @SuppressLint("WakelockTimeout")
    private fun acquireWakeLock() {
        val pm = getSystemService(PowerManager::class.java)
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "OfflineConnect:mesh").apply {
            setReferenceCounted(false)
            acquire()
        }
        Graph.events.trace(EventCategory.DEVICE) { "CPU wake lock acquired · held=${wakeLock?.isHeld}" }
    }

    private fun registerRadioReceiver() {
        val filter = IntentFilter().apply {
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
            addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
            addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
            addAction(LocationManager.MODE_CHANGED_ACTION)
        }
        // Android's Bluetooth process runs under a separate UID.
        ContextCompat.registerReceiver(this, radioReceiver, filter, ContextCompat.RECEIVER_EXPORTED)
        radioReceiverRegistered = true
    }

    @SuppressLint("MissingPermission") // capability reads can still fail if permissions are revoked
    private fun logDeviceState(reason: String) = Graph.events.trace(EventCategory.DEVICE) {
        val power = getSystemService(PowerManager::class.java)
        val battery = getSystemService(BatteryManager::class.java)
        val level = battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY).takeIf { it in 0..100 }
        val location = getSystemService(LocationManager::class.java)
        val locationEnabled = if (Build.VERSION.SDK_INT >= 28) location.isLocationEnabled else {
            location.isProviderEnabled(LocationManager.GPS_PROVIDER) || location.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
        }
        val capabilities = runCatching {
            val adapter = getSystemService(BluetoothManager::class.java)?.adapter
            "coded=${adapter?.isLeCodedPhySupported} extendedAdvertising=${adapter?.isLeExtendedAdvertisingSupported}"
        }.getOrDefault("Bluetooth capabilities unavailable")
        val thermalStatus = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) power.currentThermalStatus.toString() else "unavailable"
        "$reason · bluetooth=${bluetoothEnabled()} $capabilities location=$locationEnabled interactive=${power.isInteractive} " +
            "powerSaver=${power.isPowerSaveMode} idle=${power.isDeviceIdleMode} " +
            "charging=${battery.isCharging} batteryPct=${level ?: "unknown"} thermalStatus=$thermalStatus wakeLock=${wakeLock?.isHeld == true}"
    }

    @OptIn(FlowPreview::class)
    private fun observeForNotification(e: MeshEngine) {
        val s = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        scope = s
        s.launch {
            while (isActive) {
                delay(30_000)
                logDeviceState("Device status")
            }
        }
        val self = Graph.identity.current?.deviceId ?: return
        combine(e.status, Changes.version) { status, _ -> status }
            .debounce(500)
            .onEach { status ->
                val pending = Graph.messages.countPending(self, System.currentTimeMillis())
                val peers = status.authenticatedPeers.map { Graph.people.nameOf(it) ?: it }
                val text = buildString {
                    append(if (peers.isEmpty()) "Looking for people nearby" else "Linked: ${peers.joinToString()}")
                    append(" · $pending awaiting handoff")
                }
                getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification(text))
            }
            .flowOn(Dispatchers.IO)
            .launchIn(s)
    }

    private fun createChannel() {
        val channel = NotificationChannel(CHANNEL_ID, getString(R.string.channel_networking), NotificationManager.IMPORTANCE_LOW)
        channel.description = "Shown while the test app is networking"
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun buildNotification(text: String): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, MeshService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val who = Graph.identity.current?.let { "· ${it.name}" } ?: ""
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_mesh)
            .setContentTitle("Offline Connect Test networking active $who".trim())
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(open)
            .addAction(0, "Stop networking", stop)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "networking"
        private const val NOTIFICATION_ID = 1
        private const val ACTION_STOP = "dev.offlineconnect.action.STOP"

        private val current = MutableStateFlow<MeshEngine?>(null)

        /** The running engine, or null when networking is stopped. */
        val engine: StateFlow<MeshEngine?> = current

        private val currentProximity = MutableStateFlow<Proximity?>(null)

        /** BLE signal-strength beacon, running alongside the engine. */
        val proximity: StateFlow<Proximity?> = currentProximity

        /** Call from the visible activity after permissions are granted. */
        fun start(context: Context) {
            Graph.settings.networkingEnabled = true
            ContextCompat.startForegroundService(context, Intent(context, MeshService::class.java))
        }

        fun stop(context: Context) {
            context.startService(Intent(context, MeshService::class.java).setAction(ACTION_STOP))
        }
    }
}
