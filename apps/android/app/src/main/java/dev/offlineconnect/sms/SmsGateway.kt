package dev.offlineconnect.sms

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.telephony.PhoneNumberUtils
import android.telephony.SmsManager
import android.telephony.ServiceState
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import androidx.core.app.NotificationCompat
import dev.offlineconnect.Graph
import dev.offlineconnect.R
import dev.offlineconnect.data.Changes
import dev.offlineconnect.data.EventCategory
import dev.offlineconnect.identity.Identity
import dev.offlineconnect.mesh.MeshService
import dev.offlineconnect.proto.Kind
import dev.offlineconnect.proto.SMS_RELAY_READY
import dev.offlineconnect.proto.SMS_REQUEST_TTL_MS
import dev.offlineconnect.proto.SmsOutcome
import dev.offlineconnect.proto.SmsRequest
import dev.offlineconnect.proto.isValidMessageId
import dev.offlineconnect.ui.MainActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.coroutines.coroutineContext

internal object SmsGateway {
    private const val REVIEW_CHANNEL = "sms_review"
    private const val REVIEW_NOTIFICATION = 2

    fun hasPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.SEND_SMS) == PackageManager.PERMISSION_GRANTED

    val relayPermissions = arrayOf(Manifest.permission.SEND_SMS, Manifest.permission.READ_PHONE_STATE)

    fun hasRelayPermissions(context: Context) = relayPermissions.all {
        ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
    }

    fun supported(context: Context): Boolean =
        context.packageManager.hasSystemFeature(
            if (Build.VERSION.SDK_INT >= 33) PackageManager.FEATURE_TELEPHONY_MESSAGING else PackageManager.FEATURE_TELEPHONY,
        )

    /** Null means Android could not check the number. Wait for the telephony service in that case. */
    @Suppress("DEPRECATION")
    fun isEmergencyNumber(context: Context, number: String): Boolean? = try {
        if (Build.VERSION.SDK_INT >= 29) context.getSystemService(TelephonyManager::class.java)?.isEmergencyNumber(number)
        else PhoneNumberUtils.isEmergencyNumber(number)
    } catch (_: RuntimeException) {
        null
    }

    @SuppressLint("MissingPermission")
    private fun inServiceSubscription(context: Context): Int? {
        if (!supported(context) || !hasRelayPermissions(context)) return null
        val id = SubscriptionManager.getDefaultSmsSubscriptionId()
        if (id < 0) return null
        val state = runCatching {
            context.getSystemService(TelephonyManager::class.java)?.createForSubscriptionId(id)?.serviceState
        }.getOrNull()
        return id.takeIf { state?.state == ServiceState.STATE_IN_SERVICE }
    }

    suspend fun run(context: Context, identity: Identity) {
        val notifications = context.getSystemService(NotificationManager::class.java)
        var notified: String? = null
        try {
            while (coroutineContext.isActive) {
                try {
                    if (notifications != null) {
                        val review = if (supported(context) && notifications.areNotificationsEnabled()) {
                            Graph.smsDispatch.nextReview(identity.deviceId, System.currentTimeMillis())?.id
                        } else null
                        if (review != notified) {
                            if (review == null) notifications.cancel(REVIEW_NOTIFICATION)
                            else notifyReview(context, notifications)
                            notified = review
                        }
                    }
                    val enabledSince = Graph.settings.smsRelayEnabledAt.value
                    val now = System.currentTimeMillis()
                    val subscription = if (enabledSince != null) inServiceSubscription(context) else null
                    val available = subscription != null && Graph.smsDispatch.hasAutomaticCapacity(now)
                    advertise(identity, now, available)
                    process(context, identity, now, enabledSince, subscription.takeIf { available })
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Graph.events.log(EventCategory.ERROR, "SMS relay check failed (${e.javaClass.simpleName})")
                }
                delay(3_000)
            }
        } finally {
            if (notified != null) notifications?.cancel(REVIEW_NOTIFICATION)
        }
    }

    private fun advertise(identity: Identity, now: Long, available: Boolean) {
        if (!Graph.settings.networkingEnabled || Graph.identity.current?.deviceId != identity.deviceId) return
        val last = Graph.messages.lastSmsRelayAnnouncement(identity.deviceId)
        val wasAvailable = last?.body == SMS_RELAY_READY
        if (available == wasAvailable && (!available || now - checkNotNull(last).storedAt < 90_000)) return
        Graph.messages.announceSmsRelay(identity, available, now)
        MeshService.engine.value?.onMessageQueued()
    }

    private fun notifyReview(context: Context, notifications: NotificationManager) {
        notifications.createNotificationChannel(
            NotificationChannel(REVIEW_CHANNEL, "SMS requests", NotificationManager.IMPORTANCE_DEFAULT),
        )
        val intent = Intent(context, MainActivity::class.java)
            .setAction("dev.offlineconnect.action.REVIEW_SMS")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val open = PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_IMMUTABLE)
        notifications.notify(
            REVIEW_NOTIFICATION,
            NotificationCompat.Builder(context, REVIEW_CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_mesh)
                .setContentTitle("Test SMS request")
                .setContentText("Open ${context.getString(R.string.app_name)} to review and send.")
                .setContentIntent(open)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setAutoCancel(true)
                .build(),
        )
    }

    @SuppressLint("MissingPermission")
    private fun process(context: Context, identity: Identity, now: Long, enabledSince: Long?, automaticSubscription: Int?) {
        if (!Graph.settings.networkingEnabled || Graph.identity.current?.deviceId != identity.deviceId) return
        val dispatch = Graph.smsDispatch
        dispatch.expireUnconfirmed(now)
        if (dispatch.publishResult(identity, now)) {
            Changes.bump()
            MeshService.engine.value?.onMessageQueued()
        }
        val acceptingSince = enabledSince.takeIf { automaticSubscription != null }
        if (acceptingSince != null) dispatch.authorizeAutomatic(identity.deviceId, acceptingSince, now)
        val stored = dispatch.nextApprovedRequest(identity.deviceId, now, acceptingSince) ?: return
        val automatic = stored.kind == Kind.SMS_AUTO_REQUEST
        val request = stored.plainText?.let(SmsRequest::decode)
        if (request == null) {
            dispatch.reject(stored.id, now)
            return
        }
        if (!supported(context) || !hasPermission(context)) {
            dispatch.reject(stored.id, now)
            return
        }
        when (isEmergencyNumber(context, request.number)) {
            true -> {
                dispatch.reject(stored.id, now)
                return
            }
            null -> return
            false -> Unit
        }
        val subId = if (automatic) automaticSubscription ?: return else SubscriptionManager.getDefaultSmsSubscriptionId()
        if (subId < 0) return
        val manager = smsManager(context, subId) ?: return
        val body = request.text
        if (manager.divideMessage(body).size != 1) {
            dispatch.reject(stored.id, now)
            return
        }
        val sendAt = System.currentTimeMillis()
        if (stored.isExpired(sendAt) || sendAt - stored.storedAt >= SMS_REQUEST_TTL_MS ||
            !Graph.settings.networkingEnabled ||
            Graph.identity.current?.deviceId != identity.deviceId
        ) return
        val token = dispatch.claim(stored.id, sendAt) ?: return
        try {
            val callback = Intent(context, SmsSentReceiver::class.java).setData(
                Uri.Builder().scheme("offline-connect-sms").authority("sent")
                    .appendPath(stored.id).appendPath(token).build(),
            )
            val sent = PendingIntent.getBroadcast(context, 0, callback, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT)
            if (!Graph.settings.networkingEnabled ||
                Graph.identity.current?.deviceId != identity.deviceId ||
                (automatic && Graph.settings.smsRelayEnabledAt.value != enabledSince)
            ) {
                sent.cancel()
                dispatch.finish(stored.id, token, SmsOutcome.REJECTED, System.currentTimeMillis())
                return
            }
            manager.sendTextMessage(request.number, null, body, sent, null)
            Graph.events.log(EventCategory.SERVICE, "submitted test SMS to Android", messageId = stored.id)
        } catch (_: SecurityException) {
            dispatch.finish(stored.id, token, SmsOutcome.REJECTED, System.currentTimeMillis())
        } catch (_: IllegalArgumentException) {
            dispatch.finish(stored.id, token, SmsOutcome.FAILED, System.currentTimeMillis())
        } catch (_: RuntimeException) {
            dispatch.finish(stored.id, token, SmsOutcome.UNCONFIRMED, System.currentTimeMillis())
        }
    }

    @Suppress("DEPRECATION")
    private fun smsManager(context: Context, subId: Int): SmsManager? =
        if (Build.VERSION.SDK_INT >= 31) context.getSystemService(SmsManager::class.java)?.createForSubscriptionId(subId)
        else SmsManager.getSmsManagerForSubscriptionId(subId)
}

class SmsSentReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val ids = intent.data?.pathSegments ?: return
        if (ids.size != 2 || ids.any { !isValidMessageId(it) }) return
        val (requestId, token) = ids
        val code = resultCode
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                Graph.init(context)
                val outcome = when (code) {
                    Activity.RESULT_OK -> SmsOutcome.SENT
                    SmsManager.RESULT_ERROR_NO_SERVICE, SmsManager.RESULT_ERROR_RADIO_OFF,
                    SmsManager.RESULT_RADIO_NOT_AVAILABLE -> null
                    else -> SmsOutcome.FAILED
                }
                if (Graph.smsDispatch.finish(requestId, token, outcome, System.currentTimeMillis())) {
                    Graph.events.log(EventCategory.SERVICE, "test SMS outcome ${outcome?.name ?: "waiting for service"} (Android $code)", messageId = requestId)
                }
            } catch (e: RuntimeException) {
                Graph.events.log(EventCategory.ERROR, "could not store SMS outcome (${e.javaClass.simpleName})", messageId = requestId)
            } finally {
                pending.finish()
            }
        }
    }
}
