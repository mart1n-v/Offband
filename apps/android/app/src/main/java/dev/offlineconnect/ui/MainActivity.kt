package dev.offlineconnect.ui

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.offlineconnect.Graph
import dev.offlineconnect.data.EventCategory
import dev.offlineconnect.identity.Identity
import dev.offlineconnect.mesh.MeshService
import dev.offlineconnect.mesh.MeshStatus
import kotlinx.coroutines.flow.flowOf

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val dark = isSystemInDarkTheme()
            MaterialTheme(colorScheme = if (dark) darkColorScheme() else lightColorScheme()) {
                val identity by Graph.identity.identity.collectAsStateWithLifecycle()
                val me = identity
                if (me == null) WelcomeScreen() else MainScreen(me)
            }
        }
    }
}

// ------------------------------------------------------------------- first run

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun WelcomeScreen() {
    val context = LocalContext.current
    var name by rememberSaveable { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }

    Scaffold(topBar = { TopAppBar(title = { Text("Offline Connect") }) }) { pad ->
        Column(
            Modifier.padding(pad).padding(16.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("What should people nearby call you?", style = MaterialTheme.typography.headlineSmall)
            Text(
                "No account, no internet, no group to join. Your phone creates its own key and talks to anyone " +
                    "around who runs the app, passing messages on from phone to phone.",
                style = MaterialTheme.typography.bodyMedium,
            )
            OutlinedTextField(
                value = name,
                onValueChange = { name = it; error = null },
                label = { Text("Your name") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
                isError = error != null,
                supportingText = { error?.let { Text(it) } },
            )
            Button(
                enabled = name.isNotBlank(),
                onClick = {
                    try {
                        val me = Graph.identity.setName(name)
                        Graph.events.log(EventCategory.SERVICE, "created identity ${me.name} (${me.deviceId})")
                    } catch (e: Exception) {
                        error = e.message
                    }
                },
            ) { Text("Continue") }
            Text(
                "Public messages can be read by everyone. Private messages are encrypted so only the recipient can " +
                    "read them, even though strangers' phones carry them.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.outline,
            )
        }
    }
}

// ------------------------------------------------------------------- main

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MainScreen(me: Identity) {
    val context = LocalContext.current
    val engine by MeshService.engine.collectAsStateWithLifecycle()
    val status by (engine?.status ?: flowOf(MeshStatus())).collectAsStateWithLifecycle(MeshStatus())
    var missing by remember { mutableStateOf(Permissions.missing(context)) }
    LifecycleResumeEffect(Unit) {
        missing = Permissions.missing(context)
        onPauseOrDispose { }
    }

    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        missing = Permissions.missing(context)
        val stillRequired = Permissions.missing(context, Permissions.required())
        if (stillRequired.isEmpty()) {
            MeshService.start(context)
        } else {
            Toast.makeText(context, "Missing: ${stillRequired.joinToString { Permissions.shortName(it) }}", Toast.LENGTH_LONG).show()
        }
    }

    fun startNetworking() {
        val need = Permissions.missing(context)
        if (need.isEmpty()) MeshService.start(context) else permissionLauncher.launch(need.toTypedArray())
    }

    // After Force stop (or a reboot) networking was left "on": resume it as soon as the app is
    // visible again, so the saved queue is reloaded without an extra tap.
    LaunchedEffect(Unit) {
        if (Graph.settings.networkingEnabled && MeshService.engine.value == null &&
            Permissions.missing(context, Permissions.required()).isEmpty()
        ) {
            MeshService.start(context)
        }
    }

    var tab by rememberSaveable { mutableIntStateOf(0) }
    val tabs = listOf("Send", "Inbox", "Relay", "Range", "Diag")

    Scaffold(
        topBar = {
            TopAppBar(title = {
                Column {
                    Text("Offline Connect")
                    Text("${me.name} · ${me.shortId}", style = MaterialTheme.typography.labelMedium)
                }
            })
        },
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            NetworkingCard(
                people = rememberPeople(me),
                active = engine != null,
                status = status,
                missing = missing,
                onStart = ::startNetworking,
                onStop = { MeshService.stop(context) },
            )
            PrimaryTabRow(selectedTabIndex = tab) {
                tabs.forEachIndexed { i, title ->
                    Tab(selected = tab == i, onClick = { tab = i }, text = { Text(title) })
                }
            }
            when (tab) {
                0 -> SendTab(me, status, Modifier.weight(1f))
                1 -> InboxTab(me, Modifier.weight(1f))
                2 -> RelayTab(me, Modifier.weight(1f))
                3 -> RangeTab(me, status, Modifier.weight(1f))
                else -> DiagnosticsTab(me, status, missing, Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun NetworkingCard(
    people: List<dev.offlineconnect.data.Person>,
    active: Boolean,
    status: MeshStatus,
    missing: List<String>,
    onStart: () -> Unit,
    onStop: () -> Unit,
) {
    val activeColor = if (isSystemInDarkTheme()) Color(0xFF1E4D2B) else Color(0xFFD7F5DD)
    Card(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
        colors = if (active) CardDefaults.cardColors(containerColor = activeColor) else CardDefaults.cardColors(),
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Column(Modifier.weight(1f)) {
                    Text(
                        if (active) "Network service active" else "Network service stopped",
                        style = MaterialTheme.typography.titleMedium,
                    )
                    val peers = status.authenticatedPeers
                    Text(
                        when {
                            !active -> "Start networking to connect with people nearby."
                            !status.codedAvailable -> "This phone's Bluetooth has no LE Coded PHY, so it can't link with anyone."
                            peers.isEmpty() -> "Looking for people nearby… (${status.inRange.size} heard on BLE Coded PHY)"
                            else -> "Linked: " + peers.joinToString { label(it, people) }
                        },
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                if (active) OutlinedButton(onClick = onStop) { Text("Stop") } else Button(onClick = onStart) { Text("Start networking") }
            }
            if (missing.isNotEmpty()) {
                Text(
                    "Permissions not granted: ${missing.joinToString { Permissions.shortName(it) }}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}

private fun yesNo(b: Boolean) = if (b) "on" else "off"

internal fun openBatterySettings(context: android.content.Context) {
    val intent = Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
    try {
        context.startActivity(intent)
    } catch (e: Exception) {
        Toast.makeText(context, "Battery settings unavailable", Toast.LENGTH_SHORT).show()
    }
}

internal fun deviceDescription(): String =
    "${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"
