package dev.offlineconnect.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.offlineconnect.Graph
import dev.offlineconnect.data.Event
import dev.offlineconnect.data.EventCategory
import dev.offlineconnect.data.Person
import dev.offlineconnect.identity.Identity
import dev.offlineconnect.mesh.MeshStatus
import java.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

private val summaryCategories = EventCategory.entries.filterNot { it.detailed }.toTypedArray()

@Composable
internal fun TransmissionScreen(
    me: Identity?,
    people: List<Person>,
    status: MeshStatus,
    active: Boolean,
    missing: List<String>,
    onProfile: () -> Unit,
    onNetworking: (Boolean) -> Unit,
    onDiagnosticPings: (Boolean) -> Unit,
) {
    val sending by Graph.settings.sendProbes.collectAsStateWithLifecycle()
    val detailedLogging by Graph.settings.detailedLogging.collectAsStateWithLifecycle()
    var showAllEvents by rememberSaveable { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val links = status.links.filter { it.peerId != null }
    val events = dbState(emptyList(), key = showAllEvents, changes = Graph.events.version) {
        if (showAllEvents) Graph.events.recent(100) else Graph.events.recent(50, *summaryCategories)
    }
    val typography = MaterialTheme.typography
    val colors = MaterialTheme.colorScheme
    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    when {
                        me == null -> "Set a display name to start testing."
                        !active -> "Install this test build on both phones."
                        !status.running -> "Starting networking…"
                        !status.codedAvailable -> "BLE Coded PHY unavailable. Check Bluetooth and device support."
                        links.isEmpty() -> "Looking for test phones"
                        links.size == 1 -> "1 test phone connected"
                        else -> "${links.size} test phones connected"
                    },
                    style = typography.titleMedium,
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (me == null) {
                        Button(onClick = onProfile) { Text("Set name") }
                    } else {
                        if (sending) {
                            OutlinedButton(onClick = { onDiagnosticPings(false) }) { Text("Stop diagnostic pings") }
                        } else {
                            Button(onClick = { onDiagnosticPings(true) }) { Text("Start diagnostic pings") }
                        }
                        DiagnosticsExportButton(me, status, missing)
                    }
                }
                if (me != null) {
                    Text(
                        "Sends one ping per second to each linked phone. Results are saved automatically.",
                        style = typography.bodySmall, color = colors.onSurfaceVariant,
                    )
                    TextButton(onClick = { onNetworking(!active) }) {
                        Text(if (active) "Stop networking" else "Start networking only")
                    }
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Detailed logging", style = typography.titleSmall)
                            Text(
                                "Record discovery, GATT, frames, and device state.",
                                style = typography.bodySmall, color = colors.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = detailedLogging,
                            onCheckedChange = { enabled ->
                                Graph.settings.setDetailedLogging(enabled)
                                scope.launch(Dispatchers.IO) {
                                    Graph.events.log(EventCategory.SERVICE, "Detailed logging ${if (enabled) "enabled" else "paused"}")
                                }
                            },
                            modifier = Modifier.semantics { contentDescription = "Detailed logging" },
                        )
                    }
                }
            }
        }
        items(links, key = { it.endpointId }) { link ->
            val id = link.peerId ?: link.hintId
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("${peerName(id, people)} · ${Identity.shortId(id)}", style = typography.titleSmall)
                Text(link.medium, style = typography.bodySmall, color = colors.onSurfaceVariant)
                with(link.probes) {
                    Text(
                        "$confirmed confirmed · $unconfirmed unconfirmed · $pending pending",
                        style = typography.bodyMedium,
                    )
                }
            }
        }
        if (active) {
            item {
                HorizontalDivider()
                Column(Modifier.padding(top = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Signal and distance", style = typography.titleMedium)
                    SignalTest(people)
                }
            }
        }
        item {
            HorizontalDivider()
            Text("Recent transmission events", Modifier.padding(top = 12.dp), style = typography.titleMedium)
            FilterChip(selected = showAllEvents, onClick = { showAllEvents = !showAllEvents }, label = { Text("Show detailed events") })
            Text(
                "One-way estimates depend on both phone clocks. Round-trip time uses only the sender’s clock.",
                style = typography.bodySmall, color = colors.onSurfaceVariant,
            )
            if (events.isEmpty()) Text("No transmission events yet.", style = typography.bodySmall)
        }
        if (events.isNotEmpty()) {
            item(key = "latest-event") { TransmissionEvent(events.first(), people) }
            items(events.drop(1), key = { it.id }) { event ->
                TransmissionEvent(event, people)
            }
        }
    }
}

@Composable
private fun TransmissionEvent(event: Event, people: List<Person>) {
    val peer = event.peerId?.let { "${peerName(it, people)} · ${Identity.shortId(it)}" }
    val details = listOfNotNull(Instant.ofEpochMilli(event.ts).toString(), event.category.name, peer, event.messageId?.take(8))
    SelectionContainer {
        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(
                details.joinToString(" · "), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(event.text, style = MaterialTheme.typography.bodyMedium)
        }
    }
}
