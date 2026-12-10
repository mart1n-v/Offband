package dev.offlineconnect.ui

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat

/** Runtime permissions BLE advertising, scanning and GATT links need on this Android version. */
object Permissions {
    fun required(): List<String> = buildList {
        val sdk = Build.VERSION.SDK_INT
        // BLE scanning needs location up to Android 11; without it newer versions filter results.
        add(Manifest.permission.ACCESS_COARSE_LOCATION)
        add(Manifest.permission.ACCESS_FINE_LOCATION)
        if (sdk >= Build.VERSION_CODES.S) {
            add(Manifest.permission.BLUETOOTH_SCAN)
            add(Manifest.permission.BLUETOOTH_ADVERTISE)
            add(Manifest.permission.BLUETOOTH_CONNECT)
        }
    }

    /** Needed to show the ongoing networking notification on Android 13+. */
    fun recommended(): List<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) listOf(Manifest.permission.POST_NOTIFICATIONS) else emptyList()

    fun all() = required() + recommended()

    fun missing(context: Context, perms: List<String> = all()): List<String> =
        perms.filter { ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED }

    fun shortName(permission: String) = permission.substringAfterLast('.')
}
