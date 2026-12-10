package dev.offlineconnect.internet

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import dev.offlineconnect.Graph
import dev.offlineconnect.R
import dev.offlineconnect.data.EventCategory
import dev.offlineconnect.mesh.MeshService
import dev.offlineconnect.proto.INTERNET_CLIENT_ADDRESS
import dev.offlineconnect.proto.INTERNET_DNS
import dev.offlineconnect.proto.INTERNET_MTU
import dev.offlineconnect.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Android's TUN endpoint. The connected phone handles Internet sockets through its own uplink. */
class MeshVpnService : VpnService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var worker: Job? = null
    private var tunnel: ParcelFileDescriptor? = null
    private var relay: InternetRelay? = null
    private var client: InternetClient? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            end()
            return START_NOT_STICKY
        }
        val gateway = intent?.getStringExtra(EXTRA_GATEWAY)
        if (worker != null) return START_NOT_STICKY
        try {
            showNotification()
            val active = MeshService.internet.value
            val connection = gateway?.let { active?.attach(it) }
            if (active == null || connection == null) {
                end()
                return START_NOT_STICKY
            }
            relay = active
            client = connection
            val builder = Builder()
                .setSession("Offline Connect mesh internet")
                .setMtu(INTERNET_MTU)
                .addAddress(INTERNET_CLIENT_ADDRESS, 24)
                .addRoute("0.0.0.0", 0)
                .addDnsServer(INTERNET_DNS)
                .setBlocking(false)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) builder.setMetered(true)
            val file = builder.establish() ?: error("Android VPN permission is unavailable")
            tunnel = file
            Graph.events.log(EventCategory.SERVICE, "mesh internet VPN started", peerId = gateway)
            worker = scope.launch {
                try {
                    exchange(file, active, connection)
                } catch (e: java.io.IOException) {
                    if (isActive) Graph.events.log(EventCategory.ERROR, "mesh VPN I/O failed: ${e.message}")
                } catch (e: ErrnoException) {
                    if (isActive) Graph.events.log(EventCategory.ERROR, "mesh VPN I/O failed: ${e.message}")
                } finally {
                    if (isActive) end()
                }
            }
        } catch (e: Exception) {
            Graph.events.log(EventCategory.ERROR, "mesh VPN could not start: ${e.message}")
            end()
        }
        return START_NOT_STICKY
    }

    private suspend fun exchange(file: ParcelFileDescriptor, relay: InternetRelay, client: InternetClient) = coroutineScope {
        val descriptor = file.fileDescriptor
        val reader = launch(Dispatchers.IO) {
            val packet = ByteArray(INTERNET_MTU)
            val readable = arrayOf(StructPollfd().apply {
                fd = descriptor
                events = OsConstants.POLLIN.toShort()
            })
            while (isActive) {
                if (Os.poll(readable, 200) == 0) continue
                if (readable[0].revents.toInt() and OsConstants.POLLIN == 0) break
                val size = try {
                    Os.read(descriptor, packet, 0, packet.size)
                } catch (e: ErrnoException) {
                    if (e.errno == OsConstants.EAGAIN || e.errno == OsConstants.EINTR) continue
                    throw e
                }
                if (size <= 0) break
                relay.upload(client, packet.copyOf(size))
            }
            client.downloads.close()
        }
        try {
            kotlinx.coroutines.withContext(Dispatchers.IO) {
                for (bytes in client.downloads) {
                    try {
                        Os.write(descriptor, bytes, 0, bytes.size)
                    } catch (e: ErrnoException) {
                        if (e.errno != OsConstants.EAGAIN && e.errno != OsConstants.EINTR) throw e
                    }
                }
            }
        } finally {
            reader.cancel()
        }
    }

    override fun onRevoke() {
        scope.launch { end() }
    }

    override fun onDestroy() {
        release()
        scope.cancel()
        super.onDestroy()
    }

    private fun end() {
        release()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun release() {
        worker?.cancel()
        worker = null
        tunnel?.let { runCatching { it.close() } }
        tunnel = null
        client?.let {
            relay?.detach(it)
            Graph.events.log(EventCategory.SERVICE, "mesh internet VPN stopped", peerId = it.gateway.id)
        }
        client = null
        relay = null
    }

    private fun showNotification() {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Mesh internet", NotificationManager.IMPORTANCE_LOW),
        )
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 0, stopIntent(this), PendingIntent.FLAG_IMMUTABLE)
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_mesh)
            .setContentTitle("Mesh internet VPN")
            .setContentText("Routing IPv4 over the Bluetooth mesh")
            .setContentIntent(open)
            .addAction(0, "Disconnect", stop)
            .setOngoing(true)
            .build()
        val type = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, type)
    }

    internal companion object {
        private const val ACTION_STOP = "dev.offlineconnect.internet.DISCONNECT"
        private const val EXTRA_GATEWAY = "gateway"
        private const val CHANNEL_ID = "mesh-internet"
        private const val NOTIFICATION_ID = 31

        fun start(context: Context, gateway: String) {
            val intent = Intent(context, MeshVpnService::class.java).putExtra(EXTRA_GATEWAY, gateway)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            context.startService(stopIntent(context))
        }

        private fun stopIntent(context: Context) =
            Intent(context, MeshVpnService::class.java).setAction(ACTION_STOP)
    }
}
