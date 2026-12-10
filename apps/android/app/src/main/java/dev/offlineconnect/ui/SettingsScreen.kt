package dev.offlineconnect.ui

import androidx.compose.foundation.BorderStroke
import android.Manifest
import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.net.VpnService
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.offlineconnect.BuildConfig
import dev.offlineconnect.Graph
import dev.offlineconnect.data.EventCategory
import dev.offlineconnect.data.Person
import dev.offlineconnect.identity.Identity
import dev.offlineconnect.internet.InternetStatus
import dev.offlineconnect.internet.MeshVpnService
import dev.offlineconnect.mesh.MeshService
import dev.offlineconnect.mesh.MeshStatus
import dev.offlineconnect.mesh.Proximity.Companion.BEACON_FRESH_MS
import dev.offlineconnect.mesh.Signal
import dev.offlineconnect.sms.SmsGateway
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Date
import java.util.Locale

@Composable
internal fun SettingsScreen(
    me: Identity?,
    people: List<Person>,
    status: MeshStatus,
    active: Boolean,
    missing: List<String>,
    onProfile: () -> Unit,
    onNetworking: (Boolean) -> Unit,
    onPermissions: () -> Unit,
    onTransmission: () -> Unit,
    onTestSmsNumber: () -> Unit,
    onReset: () -> Unit,
) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    var diagnostics by rememberSaveable { mutableStateOf(false) }
    val requiredMissing = missing.any { it in Permissions.required() }
    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 18.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(19.dp),
    ) {
        item {
            SettingsGroup("Device") {
                Row(
                    Modifier.fillMaxWidth().padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    if (me != null) Avatar(me.name)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(me?.name ?: "Display name", style = MaterialTheme.typography.titleMedium)
                        if (me != null) SelectionContainer {
                            Text(
                                "Device ID ${me.shortId}", style = MaterialTheme.typography.bodySmall,
                                color = colors.onSurfaceVariant, fontFamily = FontFamily.Monospace,
                            )
                        } else {
                            Text("Choose the name others see.", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                        }
                    }
                    TextButton(onClick = onProfile) { Text(if (me == null) "Set name" else "Edit") }
                }
            }
        }
        item {
            SettingsGroup("Mesh connection") {
                val peers = status.authenticatedPeers.size
                val summary = when {
                    me == null -> "Set a display name to start."
                    !active -> "Off"
                    !status.codedAvailable -> "Long-range Bluetooth unavailable"
                    peers == 0 -> "Looking for nearby phones"
                    peers == 1 -> "1 phone connected"
                    else -> "$peers phones connected"
                }
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 15.dp, vertical = 13.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically,
                ) {
                    LineIcon(Glyph.Signal, if (active) colors.secondary else colors.outline)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text("Offline mesh", style = MaterialTheme.typography.titleMedium)
                        Text(summary, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                    }
                    Switch(
                        checked = active, onCheckedChange = onNetworking, enabled = me != null,
                        modifier = Modifier.semantics { contentDescription = "Offline mesh" },
                    )
                }
                SettingsDivider()
                SettingsRow(
                    title = "Permissions",
                    subtitle = when {
                        requiredMissing -> "Nearby devices or location permission needed"
                        Manifest.permission.POST_NOTIFICATIONS in missing -> "Notifications are off"
                        else -> "Granted"
                    },
                    onClick = {
                        if (missing.isNotEmpty()) onPermissions()
                        else openAppSettings(context)
                    },
                )
                if (missing.isNotEmpty()) {
                    SettingsDivider()
                    SettingsRow("Android app settings", "Manage access if a permission was denied") { openAppSettings(context) }
                }
                SettingsDivider()
                SettingsRow("Battery settings", "Manage how Android keeps the mesh running in the background") { openBatterySettings(context) }
            }
        }
        item {
            InternetSettings(people)
        }
        item {
            SmsSettings(onTestSmsNumber)
        }
        item {
            SettingsGroup("Tools and app") {
                SettingsRow(
                    "Diagnostics", "Logs, signal strength, and relay tests", expanded = diagnostics,
                    onClick = { diagnostics = !diagnostics },
                )
                if (diagnostics && me != null) {
                    SettingsDivider()
                    Diagnostics(me, people, status, missing, onReset)
                }
                SettingsDivider()
                SettingsRow("Transmission diagnostics", "Pings, signal strength, and timing", onClick = onTransmission)
                SettingsDivider()
                SettingsRow("Offline Connect", "Version ${BuildConfig.VERSION_NAME}")
            }
        }
    }
}

@Composable
private fun InternetSettings(people: List<Person>) {
    val context = LocalContext.current
    val relay by MeshService.internet.collectAsStateWithLifecycle()
    val statusFlow = remember(relay) { relay?.status ?: flowOf(InternetStatus()) }
    val internet by statusFlow.collectAsStateWithLifecycle(initialValue = InternetStatus())
    var chooseRecipient by rememberSaveable { mutableStateOf(false) }
    var requestedGateway by rememberSaveable { mutableStateOf<String?>(null) }
    val consent = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val gateway = requestedGateway
        requestedGateway = null
        if (result.resultCode == Activity.RESULT_OK && gateway != null) MeshVpnService.start(context, gateway)
    }

    SettingsGroup("Mesh internet") {
        val sharing = internet.sharingWith
        val connected = internet.connectedTo
        when {
            relay == null -> SettingsRow("Mesh internet is off", "Start the offline mesh to share or use internet.")
            sharing != null -> SettingsRow(
                title = "Stop sharing with ${peerName(sharing, people)}",
                subtitle = if (internet.upstreamReady) "Sharing this phone’s connection" else "Waiting for internet on this phone",
            ) { relay?.shareWith(null) }
            connected != null -> SettingsRow("Disconnect", "Using ${peerName(connected, people)} as the internet gateway") {
                MeshVpnService.stop(context)
            }
            else -> {
                SettingsRow("Share this phone’s internet", if (people.isEmpty()) "Meet a mesh peer first." else "Choose one device to allow.") {
                    if (people.isNotEmpty()) chooseRecipient = true
                }
                SettingsDivider()
                if (internet.gateways.isEmpty()) {
                    SettingsRow("Use mesh internet", "Waiting for a phone to share with this device.")
                }
                internet.gateways.forEach { gateway ->
                    SettingsRow("Connect through ${peerName(gateway, people)}", "Route IPv4 through an Android VPN.") {
                        val permission = VpnService.prepare(context)
                        if (permission == null) MeshVpnService.start(context, gateway)
                        else {
                            requestedGateway = gateway
                            consent.launch(permission)
                        }
                    }
                }
            }
        }
    }

    if (chooseRecipient && relay != null) {
        AlertDialog(
            onDismissRequest = { chooseRecipient = false },
            title = { Text("Share internet with") },
            text = {
                LazyColumn(Modifier.fillMaxWidth().heightIn(max = 320.dp)) {
                    items(people, key = { it.id }) { person ->
                        SettingsRow(peerName(person.id, people), "Allow this device to use your connection.") {
                            chooseRecipient = false
                            relay?.shareWith(person)
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { chooseRecipient = false }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun SmsSettings(onTestSmsNumber: () -> Unit) {
    val context = LocalContext.current
    val testNumber by Graph.settings.testSmsNumber.collectAsStateWithLifecycle()
    val enabledAt by Graph.settings.smsRelayEnabledAt.collectAsStateWithLifecycle()
    val supported = SmsGateway.supported(context)
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (SmsGateway.hasRelayPermissions(context)) Graph.settings.setSmsRelay(true)
        else Toast.makeText(context, "Allow SMS and phone permissions to relay test texts.", Toast.LENGTH_LONG).show()
    }

    SettingsGroup("Emergency text") {
        SettingsRow("Emergency test number", testNumber ?: "Set where this phone sends test messages", onClick = onTestSmsNumber)
        SettingsDivider()
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 15.dp, vertical = 13.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text("Relay test SMS", style = MaterialTheme.typography.titleSmall)
                Text(
                    if (supported) "Allow automatic test SMS from the mesh. Carrier charges may apply."
                    else "This phone cannot send carrier SMS.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(
                checked = enabledAt != null && SmsGateway.hasRelayPermissions(context),
                enabled = supported,
                onCheckedChange = { enabled ->
                    if (!enabled || SmsGateway.hasRelayPermissions(context)) Graph.settings.setSmsRelay(enabled)
                    else permission.launch(SmsGateway.relayPermissions)
                },
                modifier = Modifier.semantics { contentDescription = "Relay test SMS" },
            )
        }
    }
}

@Composable
private fun SettingsGroup(title: String, content: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(title, Modifier.padding(start = 4.dp), style = MaterialTheme.typography.titleMedium)
        Surface(
            modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(19.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        ) { Column { content() } }
    }
}

@Composable
private fun SettingsRow(title: String, subtitle: String, expanded: Boolean? = null, onClick: (() -> Unit)? = null) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier)
            .heightIn(min = 60.dp).padding(horizontal = 15.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        }
        if (onClick != null) {
            LineIcon(if (expanded == false) Glyph.Down else if (expanded == true) Glyph.Up else Glyph.Next, colors.outline, size = 17.dp)
        }
    }
}

@Composable
private fun SettingsDivider() = HorizontalDivider(Modifier.padding(horizontal = 15.dp), color = MaterialTheme.colorScheme.outlineVariant)

@Composable
private fun Diagnostics(me: Identity, people: List<Person>, status: MeshStatus, missing: List<String>, onReset: () -> Unit) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    val armed by Graph.settings.suppressNextAck.collectAsStateWithLifecycle()
    var showEvents by rememberSaveable { mutableStateOf(false) }
    var showSignal by rememberSaveable { mutableStateOf(false) }
    var confirm by remember { mutableStateOf<String?>(null) }
    val carried = dbState(0, me.deviceId) { Graph.messages.countCarried(me.deviceId, System.currentTimeMillis()) }

    Column(Modifier.fillMaxWidth().padding(horizontal = 15.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SelectionContainer {
            Text(
                "${deviceDescription()}\nDevice ID ${me.deviceId}\nMessages carried: $carried",
                style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
            )
        }
        status.links.forEach { link ->
            val id = link.peerId ?: link.hintId
            Text("${peerName(id, people)} · ${Identity.shortId(id)} · ${link.medium}", style = MaterialTheme.typography.bodySmall)
        }
        if (BuildConfig.DEBUG) {
            Row(
                Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Suppress next ACK", style = MaterialTheme.typography.titleSmall)
                    Text(
                        "Save the next private message and disconnect before acknowledging it.",
                        style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = armed,
                    onCheckedChange = {
                        scope.launch(Dispatchers.IO) {
                            Graph.settings.setSuppressNextAck(it)
                            Graph.events.log(EventCategory.DEBUG, if (it) "ACK suppression armed" else "ACK suppression disarmed")
                        }
                    },
                    modifier = Modifier.semantics { contentDescription = "Suppress next ACK" },
                )
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            DiagnosticsExportButton(me, status, missing)
            TextButton(onClick = {
                val title = diagnosticsHeader(me, status, missing)
                scope.launch {
                    val body = withContext(Dispatchers.IO) {
                        title + "\n" + Graph.events.recent(2_000).asReversed().joinToString("\n") { it.format() }.takeLast(120_000)
                    }
                    val send = Intent(Intent.ACTION_SEND).setType("text/plain")
                        .putExtra(Intent.EXTRA_SUBJECT, "Offline Connect diagnostics")
                        .putExtra(Intent.EXTRA_TEXT, body)
                    context.startActivity(Intent.createChooser(send, "Share diagnostics"))
                }
            }) { Text("Share log") }
        }
        SettingsDivider()
        SettingsRow("Recent events", "Inspect handoffs and connection errors", expanded = showEvents) { showEvents = !showEvents }
        if (showEvents) {
            val events = dbState(emptyList(), changes = Graph.events.version) { Graph.events.recent(20) }
            if (events.isEmpty()) Text("No events recorded.", style = MaterialTheme.typography.bodySmall)
            events.forEach { event ->
                SelectionContainer {
                    Text(
                        event.format(), style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace,
                        color = if (event.category == EventCategory.ERROR) colors.error else colors.onSurfaceVariant,
                    )
                }
            }
        }
        SettingsRow("Signal test", "Read signal strength and mark test distances", expanded = showSignal) { showSignal = !showSignal }
        if (showSignal) SignalTest(people)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            TextButton(onClick = { confirm = "Clear log" }) { Text("Clear log") }
            TextButton(onClick = { confirm = "Forget people" }) { Text("Forget unlinked people") }
            TextButton(onClick = { confirm = "New identity" }) { Text("New identity") }
        }
    }

    confirm?.let { action ->
        AlertDialog(
            onDismissRequest = { confirm = null }, title = { Text(action) },
            text = { Text(when (action) {
                "Clear log" -> "Delete the diagnostic history from this phone?"
                "Forget people" -> "Remove people who are currently disconnected from this phone’s contact list?"
                else -> "Delete this device’s key and stop networking? Private messages sent to this identity may become unreadable."
            }) },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("Cancel") } },
            confirmButton = {
                TextButton(onClick = {
                    confirm = null
                    when (action) {
                        "Clear log" -> scope.launch(Dispatchers.IO) { Graph.events.clear() }
                        "Forget people" -> scope.launch(Dispatchers.IO) {
                            val count = Graph.people.forgetAllExcept(status.authenticatedPeers.toSet())
                            Graph.events.log(EventCategory.STORE, "forgot $count unlinked people")
                        }
                        else -> onReset()
                    }
                }) { Text(action) }
            },
        )
    }
}

private fun diagnosticsHeader(me: Identity, status: MeshStatus, missing: List<String>) = buildString {
    appendLine("Offline Connect diagnostics · ${me.name} ${me.deviceId} · ${deviceDescription()}")
    appendLine("App ${BuildConfig.VERSION_NAME} · exported ${Date()}")
    appendLine("Radio: BLE Coded PHY ${if (status.codedAvailable) "available" else "unavailable"}")
    appendLine("Links: " + status.links.joinToString { "${it.peerId ?: it.hintId} ${it.state} [${it.medium}]" }.ifEmpty { "-" })
    append("Permissions: ${missing.joinToString { Permissions.shortName(it) }.ifEmpty { "all granted" }}")
}

@Composable
internal fun DiagnosticsExportButton(me: Identity, status: MeshStatus, missing: List<String>) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val title = diagnosticsHeader(me, status, missing)
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    context.contentResolver.openOutputStream(uri)?.bufferedWriter(Charsets.UTF_8)?.use {
                        Graph.events.writeTo(it, title)
                    } ?: error("Could not open the file.")
                }
            }
            Toast.makeText(context, if (result.isSuccess) "Log exported" else "Could not export the log", Toast.LENGTH_SHORT).show()
        }
    }
    OutlinedButton(onClick = { export.launch("offline-connect-${me.shortId}-${System.currentTimeMillis()}.txt") }) {
        Text("Export log")
    }
}

@Composable
internal fun SignalTest(people: List<Person>) {
    val proximity by MeshService.proximity.collectAsStateWithLifecycle()
    val signalsFlow = remember(proximity) { proximity?.signals ?: flowOf(emptyMap<String, Signal>()) }
    val signals by signalsFlow.collectAsStateWithLifecycle(emptyMap())
    val scope = rememberCoroutineScope()
    var distance by rememberSaveable { mutableStateOf("") }
    var reference by remember { mutableIntStateOf(Graph.settings.rangeRef1m) }
    val live = signals.values.filter { it.ageMs() < BEACON_FRESH_MS }.sortedByDescending { it.rssi }
    if (live.isEmpty()) Text("No nearby signals.", style = MaterialTheme.typography.bodySmall)
    live.forEach { signal ->
        val coded = signal.coded?.rssi?.let { "$it dBm" } ?: "out of range"
        val legacy = signal.legacy?.rssi?.let { "$it dBm" } ?: "out of range"
        val estimate = "%.1f".format(Locale.getDefault(), signal.distanceMeters(reference))
        Text("${peerName(signal.deviceId, people)} · Coded $coded · 1M $legacy · about $estimate m", style = MaterialTheme.typography.bodySmall)
    }
    val meters = distance.trim().replace(',', '.').toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0 }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(
            value = distance, onValueChange = { distance = it }, singleLine = true,
            label = { Text("Distance (m)") }, modifier = Modifier.weight(1f),
        )
        OutlinedButton(enabled = meters != null, onClick = {
            scope.launch(Dispatchers.IO) {
                if (live.isEmpty()) Graph.events.log(EventCategory.RANGE, "mark at $meters m · no live beacons")
                live.forEach { signal ->
                    val coded = signal.coded?.rssi?.let { "$it dBm" } ?: "out of range"
                    val legacy = signal.legacy?.rssi?.let { "$it dBm" } ?: "out of range"
                    Graph.events.log(EventCategory.RANGE, "mark at $meters m · Coded $coded · 1M $legacy", signal.deviceId)
                }
            }
        }) { Text("Mark") }
    }
    val strongest = live.firstOrNull()
    if (strongest != null) TextButton(onClick = {
        Graph.settings.rangeRef1m = strongest.rssi
        reference = strongest.rssi
        proximity?.resetExtremes()
        scope.launch(Dispatchers.IO) {
            Graph.events.log(EventCategory.RANGE, "calibrated 1 m reference to ${strongest.rssi} dBm", strongest.deviceId)
        }
    }) { Text("Calibrate at 1 m") }
}

private fun openAppSettings(context: android.content.Context) {
    context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")))
}
