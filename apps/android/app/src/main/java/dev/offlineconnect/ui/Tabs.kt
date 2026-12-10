package dev.offlineconnect.ui

import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.compose.rememberLauncherForActivityResult
import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.offlineconnect.BuildConfig
import dev.offlineconnect.Graph
import dev.offlineconnect.data.Changes
import dev.offlineconnect.data.Event
import dev.offlineconnect.data.EventCategory
import dev.offlineconnect.data.MessageWithReceipts
import dev.offlineconnect.data.Person
import dev.offlineconnect.identity.Identity
import dev.offlineconnect.mesh.MeshService
import dev.offlineconnect.mesh.MeshStatus
import dev.offlineconnect.proto.Kind
import dev.offlineconnect.proto.MAX_TEXT_BYTES
import dev.offlineconnect.proto.utf8Size
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.US)
private fun time(ts: Long) = timeFormat.format(Date(ts))

/** Re-runs [query] on a background thread after every committed database write. */
@Composable
internal fun <T> dbState(initial: T, query: () -> T): T {
    val version by Changes.version.collectAsStateWithLifecycle()
    val value by produceState(initial, version) { value = withContext(Dispatchers.IO) { query() } }
    return value
}

/** Everyone this phone knows, keyed by device ID. */
@Composable
internal fun rememberPeople(me: Identity): List<Person> = dbState(emptyList()) { Graph.people.all(me.deviceId) }

/** "Name · 3fa2c1": names are chosen freely and are not unique, so always show the short ID too. */
internal fun label(id: String, people: List<Person>): String {
    val name = people.firstOrNull { it.id == id }?.name
    return if (name != null) "$name · ${Identity.shortId(id)}" else Identity.shortId(id)
}

// ------------------------------------------------------------------- send

@Composable
fun SendTab(me: Identity, status: MeshStatus, modifier: Modifier) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val people = rememberPeople(me)
    val nearby = status.authenticatedPeers.toSet()
    val proximity by MeshService.proximity.collectAsStateWithLifecycle()
    val heard by (proximity?.signals ?: kotlinx.coroutines.flow.flowOf(emptyMap())).collectAsStateWithLifecycle(emptyMap())
    /** null = everyone (public broadcast). */
    var recipient by rememberSaveable { mutableStateOf<String?>(null) }
    var showOlder by rememberSaveable { mutableStateOf(false) }
    // Old identities (reinstalls, "New identity") linger until their announcements expire. Show
    // people linked, heard by beacon or active in the last hour up front; fold the rest away.
    val cutoff = System.currentTimeMillis() - RECENT_PERSON_MS
    val (recent, older) = people.partition { it.id in nearby || it.id in heard || it.id == recipient || it.lastActive > cutoff }
    var text by rememberSaveable { mutableStateOf("") }
    val bytes = utf8Size(text)
    val outbox = dbState(emptyList()) { Graph.messages.outbox(me.deviceId) }

    LazyColumn(modifier.padding(horizontal = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            Column(Modifier.padding(top = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("To", style = MaterialTheme.typography.labelLarge)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = recipient == null,
                        onClick = { recipient = null },
                        label = { Text("Everyone nearby (public)") },
                    )
                    (if (showOlder) recent + older else recent).forEach { p ->
                        FilterChip(
                            selected = recipient == p.id,
                            onClick = { recipient = p.id },
                            label = {
                                val mark = when {
                                    p.id in nearby -> "● "
                                    p.id in heard -> "◐ "
                                    else -> ""
                                }
                                Text(mark + label(p.id, people) + if (p in older) " · ${ago(p.lastActive)}" else "")
                            },
                        )
                    }
                    if (older.isNotEmpty()) {
                        TextButton(onClick = { showOlder = !showOlder }) {
                            Text(if (showOlder) "Hide older" else "+${older.size} older")
                        }
                    }
                }
                Text(
                    if (people.isEmpty()) "People appear here once you meet them or hear their announcement. ● = linked right now."
                    else "● = linked right now, ◐ = in Bluetooth range. Others get the message through whoever carries it to them. " +
                        "Same name twice? Names aren't unique, and a reinstall creates a new identity; compare the 6-character ID with Diag on their phone.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.outline,
                )
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(if (recipient == null) "Public message (anyone can read it)" else "Private message (encrypted)") },
                    supportingText = { Text("$bytes / $MAX_TEXT_BYTES bytes · expires 24 h after sending") },
                    isError = bytes > MAX_TEXT_BYTES,
                    minLines = 2,
                )
                Button(
                    enabled = text.isNotBlank() && bytes <= MAX_TEXT_BYTES,
                    onClick = {
                        val to = recipient?.let { id -> people.firstOrNull { it.id == id } }
                        if (recipient != null && to == null) return@Button
                        val body = text.trim()
                        scope.launch {
                            try {
                                val msg = withContext(Dispatchers.IO) {
                                    Graph.messages.queueText(me, to, body, System.currentTimeMillis()).also {
                                        Graph.events.log(
                                            EventCategory.STORE,
                                            if (to == null) "queued new public broadcast" else "queued new private message to ${to.id}",
                                            peerId = to?.id, messageId = it.id,
                                        )
                                    }
                                }
                                text = ""
                                MeshService.engine.value?.onMessageQueued()
                                Toast.makeText(context, "Queued ${msg.id.take(8)}", Toast.LENGTH_SHORT).show()
                            } catch (e: Exception) {
                                Toast.makeText(context, e.message ?: "Could not queue", Toast.LENGTH_LONG).show()
                            }
                        }
                    },
                ) { Text("Send") }
                HorizontalDivider(Modifier.padding(top = 4.dp))
                Text("Sent from this phone", style = MaterialTheme.typography.titleSmall)
            }
        }
        if (outbox.isEmpty()) item { Empty("Nothing sent yet.") }
        items(outbox, key = { it.message.id }) { OutboxItem(it, people) }
    }
}

@Composable
private fun OutboxItem(item: MessageWithReceipts, people: List<Person>) {
    val m = item.message
    val now = System.currentTimeMillis()
    val first = item.receipts.firstOrNull()
    val public = m.kind == Kind.BROADCAST
    val delivered = item.receipts.firstOrNull { it.peerId == m.recipientId }
    val (status, detail) = when {
        first != null && public -> "Handed off" to "to ${item.receipts.size} phone(s), first ${label(first.peerId, people)} at ${time(first.receivedAt)}"
        delivered != null -> "Delivered" to "${label(m.recipientId, people)} has it since ${time(delivered.receivedAt)}"
        first != null -> "Handed off" to "to relay ${label(first.peerId, people)} at ${time(first.receivedAt)}; delivery to the recipient not confirmed yet"
        m.isExpired(now) -> "Expired" to "never handed off"
        else -> "Queued" to "waiting for someone nearby"
    }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (public) "To everyone (public)" else "To ${label(m.recipientId, people)} (private)",
                    style = MaterialTheme.typography.labelLarge, modifier = Modifier.weight(1f),
                )
                AssistChip(onClick = {}, label = { Text(status, fontWeight = FontWeight.Bold) })
            }
            Text(m.plainText ?: "", style = MaterialTheme.typography.bodyLarge)
            Text("$detail · queued ${time(m.storedAt)}", style = MaterialTheme.typography.bodySmall)
            item.receipts.take(4).forEach { r -> ViaTail("→ ${label(r.peerId, people)} ${time(r.receivedAt)}", r.via) }
            if (item.receipts.size > 4) ViaTail("… and ${item.receipts.size - 4} more", null)
            MessageId(m.id)
        }
    }
}

// ------------------------------------------------------------------- inbox

@Composable
fun InboxTab(me: Identity, modifier: Modifier) {
    val inbox = dbState(emptyList()) { Graph.messages.inbox(me.deviceId) }
    val people = rememberPeople(me)
    LazyColumn(modifier.padding(horizontal = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item { Spacer(Modifier.padding(top = 4.dp)) }
        if (inbox.isEmpty()) item { Empty("No messages yet. Public messages from anyone nearby and private ones for you show up here.") }
        items(inbox, key = { it.message.id }) { item ->
            val m = item.message
            val public = m.kind == Kind.BROADCAST
            Card(
                Modifier.fillMaxWidth(),
                colors = if (public) CardDefaults.cardColors() else CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
            ) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        "${if (public) "Public" else "Private"} · from ${label(m.senderId, people)}",
                        style = MaterialTheme.typography.labelLarge,
                    )
                    Text(m.plainText ?: "(unreadable)", style = MaterialTheme.typography.bodyLarge)
                    Text(
                        "Received ${time(m.storedAt)}" + (m.receivedFrom?.let { " via ${label(it, people)}" } ?: ""),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    ViaTail("← in", m.receivedVia)
                    MessageId(m.id)
                }
            }
        }
    }
}

// ------------------------------------------------------------------- relay

@Composable
fun RelayTab(me: Identity, modifier: Modifier) {
    val carried = dbState(emptyList()) { Graph.messages.carried(me.deviceId) }
    val people = rememberPeople(me)
    LazyColumn(modifier.padding(horizontal = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            Text(
                "Messages this phone carries for others until they expire. Private ones are encrypted: this phone " +
                    "cannot read them.",
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(top = 8.dp),
            )
        }
        if (carried.isEmpty()) item { Empty("Not carrying anything.") }
        items(carried, key = { it.message.id }) { item ->
            val m = item.message
            val now = System.currentTimeMillis()
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        "${label(m.senderId, people)} → " +
                            if (m.kind == Kind.BROADCAST) "everyone (public)" else "${label(m.recipientId, people)} (encrypted)",
                        style = MaterialTheme.typography.labelLarge,
                    )
                    Text(
                        "Stored ${time(m.storedAt)} from ${m.receivedFrom?.let { label(it, people) } ?: "?"} · " +
                            if (m.isExpired(now)) "expired" else "expires ${SimpleDateFormat("MMM d HH:mm", Locale.US).format(Date(m.expiresAt))}",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Text(
                        if (item.receipts.isEmpty()) "Not handed on yet"
                        else "Handed on to: " + item.receipts.joinToString { "${label(it.peerId, people)} @ ${time(it.receivedAt)}" } +
                            if (item.receipts.any { it.peerId == m.recipientId }) " · delivered to recipient" else "",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    ViaTail("← in", m.receivedVia)
                    item.receipts.take(4).forEach { r -> ViaTail("→ ${label(r.peerId, people)}", r.via) }
                    MessageId(m.id)
                }
            }
        }
    }
}

// ------------------------------------------------------------------- diagnostics

@Composable
fun DiagnosticsTab(me: Identity, status: MeshStatus, missing: List<String>, modifier: Modifier) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val events = dbState(emptyList<Event>()) { Graph.events.recent(1000) }
    val people = rememberPeople(me)
    val suppressArmed by Graph.settings.suppressNextAck.collectAsStateWithLifecycle()
    var confirmReset by remember { mutableStateOf(false) }
    var filter by rememberSaveable { mutableStateOf<String?>(null) }
    val shown = filter?.let { f -> events.filter { it.category.name == f } } ?: events

    /** Header for exported logs: who, what build, and the link state at export time. */
    fun exportHeader() = buildString {
        appendLine("Offline Connect diagnostics · ${me.name} ${me.deviceId} · ${deviceDescription()}")
        appendLine("App ${BuildConfig.VERSION_NAME} (${if (BuildConfig.DEBUG) "debug" else "release"}) · exported ${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())}")
        appendLine("Radio: BLE Coded PHY ${if (status.codedAvailable) "available" else "NOT supported"} · heard: ${status.inRange.joinToString { Identity.shortId(it) }.ifEmpty { "-" }}")
        appendLine("Links: ${status.links.joinToString { "${label(it.peerId ?: it.hintId, people)} ${it.state} inflight=${it.inFlight} [${it.medium}]" }.ifEmpty { "-" }}")
        append("Perms: ${if (missing.isEmpty()) "all granted" else "missing " + missing.joinToString { Permissions.shortName(it) }}")
    }

    // Saves the whole log (no size cap) to a file the user picks, e.g. in Downloads.
    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val header = exportHeader()
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val text = Graph.events.exportText(header)
                    context.contentResolver.openOutputStream(uri)?.use { it.write(text.toByteArray(Charsets.UTF_8)) }
                        ?: error("could not open the file")
                    text.lineSequence().count()
                }
            }
            Toast.makeText(
                context,
                result.fold({ "Exported $it lines" }, { "Export failed: ${it.message}" }),
                Toast.LENGTH_LONG,
            ).show()
        }
    }

    LazyColumn(modifier.padding(horizontal = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        item {
            Column(Modifier.padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Mono("Me       ${me.name} · ID ${me.deviceId}")
                Mono("Phone    ${deviceDescription()}")
                Mono("App      ${BuildConfig.VERSION_NAME} (${if (BuildConfig.DEBUG) "debug" else "release"})")
                Mono("Perms    ${if (missing.isEmpty()) "all granted" else "missing " + missing.joinToString { Permissions.shortName(it) }}")
                Mono("Radio    BLE Coded PHY ${if (status.codedAvailable) "available" else "NOT supported"}")
                Mono("Heard    ${status.inRange.joinToString { Identity.shortId(it) }.ifEmpty { "-" }}")
                Mono("Links    ${status.links.joinToString { "${Identity.shortId(it.peerId ?: it.hintId)}@${it.endpointId} ${it.state} inflight=${it.inFlight}" }.ifEmpty { "-" }}")
                Mono("Known    ${people.size} people: ${people.take(8).joinToString { label(it.id, people) }}${if (people.size > 8) ", …" else ""}")
            }
        }
        if (BuildConfig.DEBUG) {
            item {
                Card(Modifier.fillMaxWidth()) {
                    Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Debug: suppress next ACK", style = MaterialTheme.typography.titleSmall)
                            Text(
                                "For the next new private text addressed to this phone: commit it, withhold the ACK and disconnect.",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        Spacer(Modifier.width(8.dp))
                        Switch(checked = suppressArmed, onCheckedChange = {
                            Graph.settings.setSuppressNextAck(it)
                            Graph.events.log(EventCategory.DEBUG, if (it) "ACK suppression armed" else "ACK suppression disarmed")
                        })
                    }
                }
            }
        }
        item {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = {
                    scope.launch {
                        val header = exportHeader()
                        val text = withContext(Dispatchers.IO) { Graph.events.exportText(header) }
                        val send = Intent(Intent.ACTION_SEND).setType("text/plain")
                            .putExtra(Intent.EXTRA_SUBJECT, "Offline Connect log ${me.shortId}")
                            .putExtra(Intent.EXTRA_TEXT, text.takeLast(400_000))
                        context.startActivity(Intent.createChooser(send, "Share diagnostics"))
                    }
                }) { Text("Share log") }
                OutlinedButton(onClick = {
                    val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
                    exportLauncher.launch("offline-connect-${me.shortId}-$stamp.txt")
                }) { Text("Export log") }
                OutlinedButton(onClick = { scope.launch(Dispatchers.IO) { Graph.events.clear() } }) { Text("Clear log") }
                OutlinedButton(onClick = { openBatterySettings(context) }) { Text("Battery settings") }
                OutlinedButton(onClick = {
                    val keep = status.authenticatedPeers.toSet()
                    scope.launch(Dispatchers.IO) {
                        val n = Graph.people.forgetAllExcept(keep)
                        Graph.events.log(EventCategory.STORE, "forgot $n known people (kept ${keep.size} linked)")
                        dev.offlineconnect.data.Changes.bump()
                    }
                }) { Text("Forget unlinked people") }
                TextButton(onClick = { confirmReset = true }) { Text("New identity") }
            }
        }
        item {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                FilterChip(selected = filter == null, onClick = { filter = null }, label = { Text("All") })
                EventCategory.entries.forEach { c ->
                    FilterChip(selected = filter == c.name, onClick = { filter = c.name }, label = { Text(c.name) })
                }
            }
        }
        items(shown, key = { it.id }) { e ->
            Column {
                Text(
                    "${SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date(e.ts))}  ${e.category}",
                    fontFamily = FontFamily.Monospace, fontSize = 11.sp, fontWeight = FontWeight.Bold,
                    color = if (e.category == EventCategory.ERROR) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                )
                SelectionContainer {
                    Text(
                        e.text + (e.peerId?.let { "  peer=$it" } ?: "") + (e.messageId?.let { "  msg=$it" } ?: ""),
                        fontFamily = FontFamily.Monospace, fontSize = 11.sp,
                    )
                }
                HorizontalDivider(Modifier.padding(top = 4.dp))
            }
        }
    }

    if (confirmReset) {
        AlertDialog(
            onDismissRequest = { confirmReset = false },
            title = { Text("Start over with a new identity?") },
            text = {
                Text(
                    "Stops networking and throws away this phone's key. Everyone will see you as a new person, and " +
                        "private messages still on their way to your old identity can no longer be read.",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmReset = false
                    MeshService.stop(context)
                    Graph.identity.reset()
                    Graph.events.log(EventCategory.SERVICE, "identity reset")
                }) { Text("New identity") }
            },
            dismissButton = { TextButton(onClick = { confirmReset = false }) { Text("Cancel") } },
        )
    }
}

// ------------------------------------------------------------------- bits

@Composable
private fun MessageId(id: String) {
    SelectionContainer {
        Text("id $id", fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = MaterialTheme.colorScheme.outline)
    }
}

@Composable
private fun Mono(text: String) {
    Text(text, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
}

@Composable
private fun Empty(text: String) {
    Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.outline, modifier = Modifier.padding(vertical = 16.dp))
}

private const val RECENT_PERSON_MS = 60 * 60 * 1000L

private fun ago(t: Long): String {
    val m = (System.currentTimeMillis() - t) / 60_000
    return when {
        m < 60 -> "${m}m ago"
        m < 48 * 60 -> "${m / 60}h ago"
        else -> "${m / 1440}d ago"
    }
}

/** Debug tail: which transport and PHY a hop used. */
@Composable
private fun ViaTail(prefix: String, via: String?) {
    Text(
        "$prefix · ${via ?: "link type not recorded"}",
        style = MaterialTheme.typography.labelSmall,
        fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
        color = if (via?.startsWith("BLE long range") == true) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
    )
}
