package dev.offlineconnect

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.util.AtomicFile
import dev.offlineconnect.data.Db
import dev.offlineconnect.data.EventLog
import dev.offlineconnect.data.MessageStore
import dev.offlineconnect.data.People
import dev.offlineconnect.data.SmsDispatch
import dev.offlineconnect.identity.IdentityStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

class OfflineConnectApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // Remove the unpacked starter map left in the cache by older installs.
        AtomicFile(cacheDir.resolve("bratislava-region-f5db58bf.map")).delete()
        Graph.init(this)
    }
}

/** Process-wide singletons shared by the activity and the foreground service. */
object Graph {
    lateinit var db: Db
        private set
    lateinit var messages: MessageStore
        private set
    lateinit var events: EventLog
        private set
    lateinit var people: People
        private set
    lateinit var identity: IdentityStore
        private set
    lateinit var settings: Settings
        private set
    internal lateinit var smsDispatch: SmsDispatch
        private set

    fun init(context: Context) {
        if (::db.isInitialized) return
        val app = context.applicationContext
        db = Db(app)
        messages = MessageStore(db)
        smsDispatch = SmsDispatch(db, messages)
        events = EventLog(db)
        people = People(db)
        identity = IdentityStore(app)
        settings = Settings(app.getSharedPreferences("settings", Context.MODE_PRIVATE))
    }
}

class Settings(private val prefs: SharedPreferences) {
    /** True between "Start networking" and "Stop networking"; lets a sticky restart resume. */
    var networkingEnabled: Boolean
        get() = prefs.getBoolean(KEY_ENABLED, false)
        set(value) {
            prefs.edit().putBoolean(KEY_ENABLED, value).apply()
        }

    private val suppressState = MutableStateFlow(prefs.getBoolean(KEY_SUPPRESS_ACK, false))
    private val probeState = MutableStateFlow(prefs.getBoolean(KEY_SEND_PROBES, false))
    val sendProbes: StateFlow<Boolean> = probeState
    private val testSmsNumberState = MutableStateFlow(prefs.getString(KEY_TEST_SMS_NUMBER, null))
    val testSmsNumber: StateFlow<String?> = testSmsNumberState
    private val smsRelayState = MutableStateFlow(prefs.getLong(KEY_SMS_RELAY_ENABLED_AT, 0).takeIf { it > 0 })
    val smsRelayEnabledAt: StateFlow<Long?> = smsRelayState

    fun setTestSmsNumber(number: String?) {
        prefs.edit().putString(KEY_TEST_SMS_NUMBER, number).apply()
        testSmsNumberState.value = number
    }

    fun setSmsRelay(enabled: Boolean) {
        val since = if (enabled) smsRelayState.value ?: System.currentTimeMillis() else null
        prefs.edit().putLong(KEY_SMS_RELAY_ENABLED_AT, since ?: 0).apply()
        smsRelayState.value = since
    }

    fun setSendProbes(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_SEND_PROBES, enabled).apply()
        probeState.value = enabled
    }

    /** Debug builds only: withhold the ACK for the next new text addressed here, then disconnect. */
    val suppressNextAck: StateFlow<Boolean> = suppressState

    fun setSuppressNextAck(armed: Boolean) {
        prefs.edit().putBoolean(KEY_SUPPRESS_ACK, armed).commit()
        suppressState.value = armed
    }

    /** RSSI measured at 1 m for the distance estimate in the signal test. */
    var rangeRef1m: Int
        get() = prefs.getInt(KEY_REF_1M, dev.offlineconnect.mesh.Proximity.DEFAULT_REF_1M)
        set(value) {
            prefs.edit().putInt(KEY_REF_1M, value).apply()
        }

    private companion object {
        const val KEY_REF_1M = "range_ref_1m"
        const val KEY_ENABLED = "networking_enabled"
        const val KEY_SUPPRESS_ACK = "debug_suppress_next_ack"
        const val KEY_SEND_PROBES = "send_transmission_probes"
        const val KEY_TEST_SMS_NUMBER = "sender_test_sms_number"
        const val KEY_SMS_RELAY_ENABLED_AT = "sms_relay_enabled_at"
    }
}
