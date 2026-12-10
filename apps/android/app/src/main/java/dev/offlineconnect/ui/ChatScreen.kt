package dev.offlineconnect.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.offlineconnect.Graph
import dev.offlineconnect.data.EventCategory
import dev.offlineconnect.data.MessageWithReceipts
import dev.offlineconnect.data.Origin
import dev.offlineconnect.data.Person
import dev.offlineconnect.identity.Identity
import dev.offlineconnect.mesh.MeshService
import dev.offlineconnect.mesh.MeshStatus
import dev.offlineconnect.proto.EVERYONE
import dev.offlineconnect.proto.Kind
import dev.offlineconnect.proto.MAX_TEXT_BYTES
import dev.offlineconnect.proto.utf8Size
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat

@Composable
internal fun ChatList(
    me: Identity?,
    people: List<Person>,
    status: MeshStatus,
    smsStatus: EmergencySmsState?,
    onReviewSms: (() -> Unit)?,
    onEmergency: () -> Unit,
    onProfile: () -> Unit,
    onStart: () -> Unit,
    onThread: (String) -> Unit,
) {
    val messages = dbState(emptyList(), me?.deviceId) {
        me?.let { Graph.messages.outbox(it.deviceId) + Graph.messages.inbox(it.deviceId) }.orEmpty()
    }
    val previews = remember(messages) {
        messages.sortedByDescending { it.message.storedAt }.distinctBy { threadFor(it) }.associateBy(::threadFor)
    }
    val known = remember(people) { people.associateBy { it.id } }
    val linked = status.authenticatedPeers.toSet()
    val colors = MaterialTheme.colorScheme

    Column(Modifier.fillMaxSize()) {
        LazyColumn(
            Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item { ConnectionStrip(status, showStart = me != null, onStart = onStart) }
            if (onReviewSms != null) item { SmsReviewAction(onReviewSms) }
            if (me == null) {
                item {
                    EmptyPanel(
                        Glyph.Person, "Set your display name",
                        "Use a name people can recognize when you send an update or ask for help.",
                        "Choose name", onProfile,
                    )
                }
            } else {
                item {
                    val last = previews[EVERYONE]
                    Surface(
                        shape = RoundedCornerShape(16.dp), color = colors.surface,
                        border = BorderStroke(1.dp, colors.outlineVariant),
                    ) {
                        ChatRow(
                            name = "Nearby updates", public = true, preview = last,
                            description = "Public channel for safety updates", onClick = { onThread(EVERYONE) },
                        )
                    }
                }
                item {
                    Text("Private chats", Modifier.padding(start = 4.dp, top = 7.dp), style = MaterialTheme.typography.titleLarge)
                }
                val privateThreads = previews.keys.filter { it != EVERYONE }
                if (privateThreads.isEmpty()) {
                    item {
                        EmptyPanel(
                            Glyph.Lock, "No private chats yet",
                            if (people.isEmpty()) "People will appear in New chat when the mesh discovers their phones." else "Use New chat to reach someone directly.",
                        )
                    }
                } else {
                    items(privateThreads, key = { it }) { id ->
                        val person = known[id]
                        Surface(
                            shape = RoundedCornerShape(14.dp), color = colors.surface,
                            border = BorderStroke(1.dp, colors.outlineVariant),
                        ) {
                            ChatRow(
                                name = person?.name ?: peerName(id, people), preview = previews[id], connected = id in linked,
                                description = Identity.shortId(id), onClick = { onThread(id) },
                            )
                        }
                    }
                }
            }
        }
        EmergencySmsAction(
            smsStatus, onEmergency, Modifier.align(Alignment.End).padding(horizontal = 16.dp, vertical = 10.dp),
        )
    }
}

private fun threadFor(item: MessageWithReceipts): String {
    val message = item.message
    return when {
        message.kind == Kind.BROADCAST -> EVERYONE
        message.origin == Origin.LOCAL -> message.recipientId
        else -> message.senderId
    }
}

@Composable
private fun ConnectionStrip(status: MeshStatus, showStart: Boolean, onStart: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val count = status.authenticatedPeers.size
    val label = when {
        !status.running -> "Mesh is off"
        !status.codedAvailable -> "Long-range Bluetooth unavailable"
        count == 0 -> "Looking for nearby phones"
        count == 1 -> "1 phone connected"
        else -> "$count phones connected"
    }
    Row(
        Modifier.fillMaxWidth().heightIn(min = 40.dp).padding(horizontal = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        LineIcon(Glyph.Signal, colors.onSurfaceVariant, size = 17.dp)
        Text(label, Modifier.weight(1f), color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        if (showStart && !status.running) TextButton(onClick = onStart) { Text("Start mesh") }
    }
}

@Composable
private fun ChatRow(
    name: String,
    description: String,
    onClick: () -> Unit,
    public: Boolean = false,
    connected: Boolean = false,
    preview: MessageWithReceipts? = null,
) {
    val colors = MaterialTheme.colorScheme
    val message = preview?.message
    Row(
        Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick).padding(horizontal = 14.dp, vertical = 13.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        Box {
            Avatar(name, public = public)
            if (connected) Box(
                Modifier.align(Alignment.BottomEnd).size(12.dp).background(colors.surface, CircleShape).padding(2.dp)
                    .background(colors.secondary, CircleShape).semantics { contentDescription = "Connected" },
            )
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                if (message == null) description else if (message.origin == Origin.LOCAL) "You: ${message.plainText.orEmpty()}" else message.plainText.orEmpty(),
                style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant,
                maxLines = if (public && message == null) 2 else 1, overflow = TextOverflow.Ellipsis,
            )
            if (message != null) Text(description, style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
        }
        if (message != null) {
            Text(shortTime(message.storedAt), style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant, maxLines = 1)
        } else {
            LineIcon(Glyph.Next, colors.outline, size = 17.dp)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PeoplePicker(
    people: List<Person>, linked: Set<String>, onDismiss: () -> Unit, onSelect: (String) -> Unit,
) {
    var search by rememberSaveable { mutableStateOf("") }
    val filtered = people.filter { it.name.contains(search.trim(), ignoreCase = true) || it.id.contains(search.trim(), ignoreCase = true) }
        .sortedByDescending { it.id in linked }
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = MaterialTheme.colorScheme.surface) {
        LazyColumn(contentPadding = PaddingValues(start = 18.dp, end = 18.dp, bottom = 20.dp)) {
            item {
                Text("New chat", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.padding(bottom = 12.dp))
                if (people.isNotEmpty()) OutlinedTextField(
                    value = search, onValueChange = { search = it },
                    label = { Text("Find a person") }, singleLine = true,
                    modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp), shape = RoundedCornerShape(14.dp),
                )
                ChatRow("Nearby updates", "Public channel", public = true, onClick = { onSelect(EVERYONE) })
                HorizontalDivider()
            }
            if (filtered.isEmpty()) {
                item {
                    Text(
                        if (people.isEmpty()) "No people discovered yet." else "No matching people.",
                        color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(14.dp),
                    )
                }
            }
            items(filtered, key = { it.id }) { person ->
                ChatRow(
                    person.name,
                    if (person.id in linked) "${Identity.shortId(person.id)} · Connected" else Identity.shortId(person.id),
                    connected = person.id in linked, onClick = { onSelect(person.id) },
                )
            }
        }
    }
}

@Composable
internal fun ConversationScreen(me: Identity, thread: String, person: Person?, people: List<Person>, status: MeshStatus) {
    val messages = dbState(emptyList(), me.deviceId to thread) { Graph.messages.conversation(me.deviceId, thread) }
    val public = thread == EVERYONE
    val colors = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    val list = rememberLazyListState()
    var text by rememberSaveable { mutableStateOf("") }
    var sending by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val bytes = utf8Size(text.trim())
    val newest = messages.firstOrNull()?.message
    val canSend = public || person != null
    LaunchedEffect(newest?.id) {
        if (newest != null && (newest.origin == Origin.LOCAL || list.firstVisibleItemIndex <= 1)) list.scrollToItem(0)
    }

    Column(Modifier.fillMaxSize().imePadding()) {
        val detail = when {
            public -> "Anyone on the mesh can read these updates"
            person == null -> "Waiting for this person’s key"
            thread in status.authenticatedPeers -> "${person.shortCode()} · Connected"
            else -> "${person.shortCode()} · Sends when a route is available"
        }
        Row(
            Modifier.fillMaxWidth().background(if (public) colors.secondaryContainer else colors.surfaceContainer).padding(horizontal = 16.dp, vertical = 9.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically,
        ) {
            val tint = if (public) colors.onSecondaryContainer else colors.onSurfaceVariant
            LineIcon(if (public) Glyph.Public else Glyph.Lock, tint, size = 16.dp)
            Text(detail, style = MaterialTheme.typography.bodySmall, color = tint)
        }
        if (messages.isEmpty()) {
            Box(Modifier.weight(1f).fillMaxWidth().padding(20.dp), contentAlignment = Alignment.Center) {
                EmptyPanel(
                    if (public) Glyph.Chat else Glyph.Lock,
                    if (public) "No nearby updates yet" else "Start a private chat",
                    if (public) "Share a hazard, a safe route, or a request for help." else "Messages can travel through other phones. Only the two of you can read them.",
                )
            }
        } else {
            LazyColumn(
                Modifier.weight(1f).fillMaxWidth(), state = list, reverseLayout = true,
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 15.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                items(messages, key = { it.message.id }) { item -> MessageBubble(item, people) }
            }
        }
        Surface(color = colors.surface) {
            Column(Modifier.fillMaxWidth()) {
                HorizontalDivider(color = colors.outlineVariant)
                val warning = error ?: if (bytes > MAX_TEXT_BYTES) "Message is too long. Keep it under 1 KiB." else null
                if (warning != null) Text(warning, color = colors.error, style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(start = 16.dp, top = 8.dp, end = 16.dp))
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.Bottom,
                ) {
                    OutlinedTextField(
                        value = text, onValueChange = { text = it.take(MAX_TEXT_BYTES * 2); error = null },
                        enabled = canSend, placeholder = { Text(if (public) "Write a public update" else "Write a message") },
                        modifier = Modifier.weight(1f).semantics { contentDescription = "Message" },
                        maxLines = 5, isError = warning != null, shape = RoundedCornerShape(20.dp),
                    )
                    Button(
                        enabled = canSend && !sending && text.isNotBlank() && bytes <= MAX_TEXT_BYTES,
                        onClick = {
                            sending = true
                            val submitted = text
                            val body = submitted.trim()
                            scope.launch {
                                try {
                                    withContext(Dispatchers.IO) {
                                        val recipient = if (public) null else checkNotNull(person?.takeIf { it.id == thread })
                                        val msg = Graph.messages.queueText(me, recipient, body, System.currentTimeMillis())
                                        MeshService.engine.value?.onMessageQueued()
                                        Graph.events.log(
                                            EventCategory.STORE,
                                            if (public) "queued new public broadcast" else "queued new private message to $thread",
                                            peerId = recipient?.id, messageId = msg.id,
                                        )
                                    }
                                    if (text == submitted) text = ""
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    error = e.message ?: "Could not queue the message."
                                } finally {
                                    sending = false
                                }
                            }
                        },
                        modifier = Modifier.size(52.dp).semantics { contentDescription = "Send message" },
                        contentPadding = PaddingValues(0.dp), shape = RoundedCornerShape(17.dp),
                        colors = ButtonDefaults.buttonColors(disabledContainerColor = colors.surfaceVariant, disabledContentColor = colors.outline),
                    ) {
                        LineIcon(Glyph.Send, if (canSend && !sending && text.isNotBlank() && bytes <= MAX_TEXT_BYTES) colors.onPrimary else colors.outline)
                    }
                }
            }
        }
    }
}

@Composable
private fun MessageBubble(item: MessageWithReceipts, people: List<Person>) {
    val message = item.message
    val colors = MaterialTheme.colorScheme
    val outgoing = message.origin == Origin.LOCAL
    Row(Modifier.fillMaxWidth(), horizontalArrangement = if (outgoing) Arrangement.End else Arrangement.Start) {
        Column(Modifier.fillMaxWidth(0.86f), horizontalAlignment = if (outgoing) Alignment.End else Alignment.Start) {
            if (!outgoing && message.kind == Kind.BROADCAST) {
                Text(
                    peerName(message.senderId, people), Modifier.padding(start = 5.dp, bottom = 4.dp),
                    color = colors.onSurfaceVariant, style = MaterialTheme.typography.labelMedium,
                )
            }
            Surface(
                color = if (outgoing) colors.inverseSurface else colors.surface,
                contentColor = if (outgoing) colors.inverseOnSurface else colors.onSurface,
                shape = if (outgoing) RoundedCornerShape(18.dp, 18.dp, 5.dp, 18.dp) else RoundedCornerShape(18.dp, 18.dp, 18.dp, 5.dp),
                border = if (outgoing) null else BorderStroke(1.dp, colors.outlineVariant),
            ) {
                SelectionContainer {
                    Text(message.plainText.orEmpty(), Modifier.padding(horizontal = 13.dp, vertical = 9.dp), style = MaterialTheme.typography.bodyLarge)
                }
            }
            Row(
                Modifier.padding(horizontal = 5.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(shortTime(message.storedAt), color = colors.onSurfaceVariant, style = MaterialTheme.typography.labelSmall)
                if (outgoing) {
                    val state = handoffState(item)
                    LineIcon(state.icon, colors.onSurfaceVariant, size = 13.dp)
                    Text(state.label, color = colors.onSurfaceVariant, style = MaterialTheme.typography.labelMedium)
                }
            }
        }
    }
}

private enum class HandoffState(val label: String, val icon: Glyph) {
    Delivered("Delivered", Glyph.DoubleCheck), Relayed("Handed off", Glyph.Check),
    Expired("Expired", Glyph.Clock), Queued("Queued", Glyph.Clock),
}

private fun handoffState(item: MessageWithReceipts): HandoffState = when {
    item.message.kind == Kind.DIRECT && item.receipts.any { it.peerId == item.message.recipientId } -> HandoffState.Delivered
    item.receipts.isNotEmpty() -> HandoffState.Relayed
    item.message.isExpired(System.currentTimeMillis()) -> HandoffState.Expired
    else -> HandoffState.Queued
}

private fun Person.shortCode() = Identity.shortId(id)
private fun shortTime(ts: Long) = DateFormat.getTimeInstance(DateFormat.SHORT).format(java.util.Date(ts))

@Composable
internal fun EmptyPanel(glyph: Glyph, title: String, body: String, action: String? = null, onAction: (() -> Unit)? = null) {
    val colors = MaterialTheme.colorScheme
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp), horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            Modifier.size(56.dp).background(colors.surfaceVariant, RoundedCornerShape(20.dp)),
            contentAlignment = Alignment.Center,
        ) { LineIcon(glyph, colors.primary, size = 26.dp) }
        Text(title, style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
        Text(body, color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium,
            textAlign = TextAlign.Center)
        if (action != null && onAction != null) Button(onClick = onAction) { Text(action) }
    }
}

@Composable
internal fun MapScreen(hasName: Boolean, onUpdates: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
        Surface(
            color = colors.surface, shape = RoundedCornerShape(18.dp), border = BorderStroke(1.dp, colors.outlineVariant),
        ) {
            EmptyPanel(
                Glyph.Pin, "Map reports are unavailable",
                "Share hazards, blocked roads, and requests for help in Nearby updates.",
                if (hasName) "Open Nearby updates" else "Set display name", onUpdates,
            )
        }
    }
}
