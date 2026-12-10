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
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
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

@Composable
internal fun TransmissionScreen(
    me: Identity?,
    people: List<Person>,
    status: MeshStatus,
    active: Boolean,
    missing: List<String>,
    onProfile: () -> Unit,
    onNetworking: (Boolean) -> Unit,
) {
    val sending by Graph.settings.sendProbes.collectAsStateWithLifecycle()
    val links = status.links.filter { it.peerId != null }
    val events = dbState(emptyList(), changes = Graph.events.version) {
        Graph.events.recent(50, EventCategory.PROBE, EventCategory.CONN, EventCategory.AUTH, EventCategory.RANGE, EventCategory.RADIO)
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
                        !active -> "Install this build on both phones and start networking."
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
                        if (active) {
                            OutlinedButton(onClick = { onNetworking(false) }) { Text("Stop networking") }
                        } else {
                            Button(onClick = { onNetworking(true) }) { Text("Start networking") }
                        }
                        DiagnosticsExportButton(me, status, missing)
                    }
                }
                if (me != null) {
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("Send test messages", style = typography.titleSmall)
                            Text(
                                "One probe per linked phone about every 2 seconds when idle.",
                                style = typography.bodySmall, color = colors.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = sending, onCheckedChange = Graph.settings::setSendProbes,
                            modifier = Modifier.semantics { contentDescription = "Send test messages" },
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
    val details = listOfNotNull(Instant.ofEpochMilli(event.ts).toString(), peer, event.messageId?.take(8))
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
