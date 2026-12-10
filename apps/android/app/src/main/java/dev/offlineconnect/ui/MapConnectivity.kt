package dev.offlineconnect.ui

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.produceState
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow

@Composable
internal fun rememberMapConnectivity(): State<Boolean> {
    val context = LocalContext.current.applicationContext
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    return produceState(false, context, lifecycle) {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return@produceState
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            callbackFlow {
                fun refresh() {
                    val capabilities = manager.getNetworkCapabilities(manager.activeNetwork)
                    trySend(capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true)
                }
                val callback = object : ConnectivityManager.NetworkCallback() {
                    override fun onLost(network: Network) {
                        trySend(false)
                    }

                    override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                        trySend(caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))
                    }
                }
                manager.registerDefaultNetworkCallback(callback)
                refresh()
                awaitClose { manager.unregisterNetworkCallback(callback) }
            }.collect { value = it }
        }
    }
}
