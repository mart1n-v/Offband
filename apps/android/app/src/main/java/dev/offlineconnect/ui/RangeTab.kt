package dev.offlineconnect.ui

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.offlineconnect.Graph
import dev.offlineconnect.data.EventCategory
import dev.offlineconnect.identity.Identity
import dev.offlineconnect.mesh.MeshService
import dev.offlineconnect.mesh.MeshStatus
import dev.offlineconnect.mesh.Signal
import kotlinx.coroutines.flow.flowOf
import java.util.Locale

/** One row per phone: BLE signal (if heard) and link state (if linked). */
private data class RangeRow(val id: String, val signal: Signal?, val medium: String?)

@Composable
fun RangeTab(me: Identity, status: MeshStatus, modifier: Modifier) {
    val context = LocalContext.current
    val proximity by MeshService.proximity.collectAsStateWithLifecycle()
    val signals by (proximity?.signals ?: flowOf(emptyMap())).collectAsStateWithLifecycle(emptyMap())
    val people = rememberPeople(me)
    var ref1m by remember { mutableIntStateOf(Graph.settings.rangeRef1m) }
    var distance by rememberSaveable { mutableStateOf("") }


    val linked = status.links.filter { it.state == "VERIFIED" && it.peerId != null }.associate { it.peerId!! to it.medium }
    val rows = (signals.keys + linked.keys).distinct()
        .map { RangeRow(it, signals[it], linked[it]) }
        .sortedByDescending { it.signal?.rssi ?: -200 }

    fun describe(row: RangeRow): String = buildString {
        append(label(row.id, people)).append(": ")
        val s = row.signal
        if (s != null) {
            append("${s.rssi} dBm (~${meters(s.distanceMeters(ref1m))}, ${s.bars}/4 bars)")
            append("; 1M ").append(s.legacy?.takeIf { it.ageMs() < STALE_MS }?.let { "${it.rssi} dBm" } ?: "lost")
            append("; Coded ").append(s.coded?.takeIf { it.ageMs() < STALE_MS }?.let { "${it.rssi} dBm" } ?: "lost")
        } else append("no BLE signal")
        append(", ").append(if (row.medium != null) "linked via ${row.medium}" else "not linked")
    }

    LazyColumn(modifier.padding(horizontal = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            Column(Modifier.padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "Live Bluetooth signal from every phone running the app nearby, linked or not. Distance is a " +
                        "rough estimate: walls, bodies and how you hold the phone change it a lot.",
                    style = MaterialTheme.typography.bodySmall,
                )
                if (proximity == null) {
                    Text("Start networking to measure signal.", color = MaterialTheme.colorScheme.error)
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = distance,
                        onValueChange = { v -> distance = v.filter { it.isDigit() || it == '.' }.take(6) },
                        label = { Text("Distance (m)") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        modifier = Modifier.width(140.dp),
                    )
                    Button(
                        enabled = rows.isNotEmpty(),
                        onClick = {
                            val at = distance.ifBlank { "?" }
                            Graph.events.log(EventCategory.RANGE, "mark at $at m: ${rows.size} phone(s)")
                            rows.forEach { Graph.events.log(EventCategory.RANGE, "mark at $at m · ${describe(it)}", peerId = it.id) }
                            Toast.makeText(context, "Logged ${rows.size} reading(s) at $at m (Diag → RANGE)", Toast.LENGTH_SHORT).show()
                        },
                    ) { Text("Mark") }
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        enabled = rows.any { it.signal != null },
                        onClick = {
                            val strongest = rows.mapNotNull { it.signal }.maxBy { it.rssi }
                            ref1m = strongest.rssi
                            Graph.settings.rangeRef1m = strongest.rssi
                            Graph.events.log(EventCategory.RANGE, "calibrated: ${strongest.rssi} dBm = 1 m (from ${label(strongest.deviceId, people)})", peerId = strongest.deviceId)
                            Toast.makeText(context, "1 m = ${strongest.rssi} dBm", Toast.LENGTH_SHORT).show()
                        },
                    ) { Text("Calibrate: phones 1 m apart") }
                    OutlinedButton(onClick = { proximity?.resetExtremes() }) { Text("Reset min/max") }
                }
                Text("Reference: $ref1m dBm at 1 m", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.outline)
                proximity?.let { p ->
                    val active by p.codedActive.collectAsStateWithLifecycle()
                    Text(
                        "Long range (BLE Coded PHY) on this phone: " + when {
                            active -> "on air"
                            p.codedSupported -> "supported, not started"
                            else -> "not supported by this phone's Bluetooth chip"
                        },
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
            }
        }
        if (rows.isEmpty() && proximity != null) item { Text("No phones heard yet…", color = MaterialTheme.colorScheme.outline) }
        items(rows, key = { it.id }) { row -> RangeCard(row, people, ref1m) }
    }
}

@Composable
private fun RangeCard(row: RangeRow, people: List<dev.offlineconnect.data.Person>, ref1m: Int) {
    val s = row.signal
    val stale = s != null && s.ageMs() > STALE_MS
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(label(row.id, people), style = MaterialTheme.typography.titleMedium)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                SignalBars(if (s == null || stale) 0 else s.bars)
                Text(
                    if (s == null) "— dBm" else "${s.rssi} dBm",
                    fontSize = 28.sp, fontWeight = FontWeight.Bold,
                    color = if (stale || s == null) MaterialTheme.colorScheme.outline else MaterialTheme.colorScheme.onSurface,
                )
                if (s != null) Text("~${meters(s.distanceMeters(ref1m))}", style = MaterialTheme.typography.titleMedium)
            }
            Text(
                when {
                    row.medium != null -> "Linked via ${row.medium}"
                    s != null && !stale -> "In range, not linked"
                    else -> "Not linked"
                },
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
            )
            if (s != null) {
                Text(
                    "Normal 1M: ${s.legacy.describe()}   ·   Long range (Coded): ${s.coded.describe()}",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    "last heard ${s.ageMs() / 1000} s ago${if (stale) " (signal lost?)" else ""} · min ${s.min} / max ${s.max} dBm · ${s.samples} samples",
                    style = MaterialTheme.typography.bodySmall,
                )
            } else {
                Text("Linked, but its signal beacon isn't heard (Bluetooth off or advertising unsupported)", style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
private fun SignalBars(bars: Int) {
    val on = when (bars) {
        4, 3 -> Color(0xFF2E7D32)
        2 -> Color(0xFFF9A825)
        else -> Color(0xFFC62828)
    }
    Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
        for (i in 1..4) {
            Box(
                Modifier
                    .width(8.dp)
                    .height((8 * i).dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(if (i <= bars) on else MaterialTheme.colorScheme.outlineVariant),
            )
        }
    }
}

private fun meters(m: Double): String = when {
    m < 10 -> String.format(Locale.US, "%.1f m", m)
    m < 1000 -> String.format(Locale.US, "%.0f m", m)
    else -> ">1 km"
}

private const val STALE_MS = 10_000L

private fun dev.offlineconnect.mesh.Reading?.describe(): String = when {
    this == null -> "not heard"
    ageMs() > STALE_MS -> "lost (${ageMs() / 1000} s)"
    else -> "$rssi dBm"
}
