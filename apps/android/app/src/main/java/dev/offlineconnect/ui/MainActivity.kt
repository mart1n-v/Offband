package dev.offlineconnect.ui

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.offlineconnect.Graph
import dev.offlineconnect.data.Changes
import dev.offlineconnect.data.EventCategory
import dev.offlineconnect.data.Person
import dev.offlineconnect.identity.Identity
import dev.offlineconnect.mesh.MeshService
import dev.offlineconnect.mesh.MeshStatus
import dev.offlineconnect.proto.EVERYONE
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { OfflineTheme { OfflineConnect() } }
    }

    override fun onStart() {
        super.onStart()
        Graph.events.trace(EventCategory.DEVICE) { "App activity visible" }
    }

    override fun onStop() {
        Graph.events.trace(EventCategory.DEVICE) { "App activity left foreground" }
        super.onStop()
    }
}

private enum class Screen(val title: String, val glyph: Glyph) {
    Transmission("Transmission", Glyph.Signal), Chat("Chat", Glyph.Chat), Settings("Settings", Glyph.Settings),
}

private enum class PermissionAction { GrantOnly, StartNetworking, StartDiagnosticPings }

@Composable
private fun OfflineConnect() {
    val context = LocalContext.current
    val me by Graph.identity.identity.collectAsStateWithLifecycle()
    val engine by MeshService.engine.collectAsStateWithLifecycle()
    val statusFlow = remember(engine) { engine?.status ?: flowOf(MeshStatus()) }
    val status by statusFlow.collectAsStateWithLifecycle(MeshStatus())
    val people = dbState(emptyList(), me?.deviceId) { me?.let { Graph.people.all(it.deviceId) }.orEmpty() }
    var missing by remember { mutableStateOf(Permissions.missing(context)) }
    var permissionAction by rememberSaveable { mutableStateOf(PermissionAction.GrantOnly) }
    var screen by rememberSaveable { mutableStateOf(Screen.Transmission) }
    var thread by rememberSaveable { mutableStateOf<String?>(null) }
    var choosing by rememberSaveable { mutableStateOf(false) }
    var editingProfile by rememberSaveable { mutableStateOf(false) }
    val drafts = rememberSaveableStateHolder()

    LifecycleResumeEffect(Unit) {
        missing = Permissions.missing(context)
        onPauseOrDispose { }
    }

    fun applyPermissionAction(action: PermissionAction) {
        if (action == PermissionAction.GrantOnly) return
        if (Permissions.missing(context, Permissions.required()).isNotEmpty()) {
            Toast.makeText(context, "Allow nearby devices and location to start networking.", Toast.LENGTH_LONG).show()
            return
        }
        if (action == PermissionAction.StartDiagnosticPings) Graph.settings.setSendProbes(true)
        if (engine == null) MeshService.start(context)
    }

    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        missing = Permissions.missing(context)
        Graph.events.trace(EventCategory.DEVICE) {
            "Permission result · requestedAction=$permissionAction remaining=${missing.joinToString { Permissions.shortName(it) }.ifEmpty { "none" }}"
        }
        applyPermissionAction(permissionAction)
        permissionAction = PermissionAction.GrantOnly
    }

    fun requestPermissions(action: PermissionAction = PermissionAction.GrantOnly) {
        val needed = Permissions.missing(context)
        if (needed.isEmpty()) {
            applyPermissionAction(action)
        } else {
            Graph.events.trace(EventCategory.DEVICE) {
                "Requesting permissions · action=$action permissions=${needed.joinToString { Permissions.shortName(it) }}"
            }
            permissionAction = action
            permissionLauncher.launch(needed.toTypedArray())
        }
    }

    LaunchedEffect(me?.deviceId) {
        if (me != null && Graph.settings.networkingEnabled && MeshService.engine.value == null &&
            Permissions.missing(context, Permissions.required()).isEmpty()
        ) MeshService.start(context)
    }

    val current = me
    val openThread = thread.takeIf { screen == Screen.Chat && current != null }
    val storedContact = dbState<Person?>(null, openThread) {
        openThread?.takeIf { it != EVERYONE }?.let(Graph.people::get)
    }
    val person = people.firstOrNull { it.id == openThread } ?: storedContact?.takeIf { it.id == openThread }
    BackHandler(enabled = openThread != null) { thread = null }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            if (openThread == null) {
                PageHeader(screen.title, action = if (screen == Screen.Chat && current != null) {
                    {
                        TextButton(onClick = { choosing = true }) {
                            Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                                LineIcon(Glyph.Add, MaterialTheme.colorScheme.primary, size = 17.dp)
                                Text("New chat")
                            }
                        }
                    }
                } else null)
            } else {
                val public = openThread == EVERYONE
                PageHeader(
                    if (public) "Nearby chat" else person?.name ?: Identity.shortId(openThread),
                    subtitle = if (public) "Public conversation" else "Private conversation",
                    onBack = { thread = null },
                )
            }
        },
        bottomBar = {
            if (openThread == null) NavigationBar(
                containerColor = MaterialTheme.colorScheme.surface,
                tonalElevation = 0.dp,
            ) {
                Screen.entries.forEach { destination ->
                    val selected = screen == destination
                    NavigationBarItem(
                        selected = selected,
                        onClick = { screen = destination },
                        icon = { LineIcon(destination.glyph, if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant) },
                        label = { Text(destination.title) },
                        colors = NavigationBarItemDefaults.colors(indicatorColor = MaterialTheme.colorScheme.primaryContainer),
                    )
                }
            }
        },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)) {
            when (screen) {
                Screen.Chat -> if (openThread != null && current != null) {
                    drafts.SaveableStateProvider("${current.deviceId}:$openThread") {
                        ConversationScreen(current, openThread, person, people, status)
                    }
                } else {
                    ChatList(
                        me = current, people = people, status = status,
                        onProfile = { editingProfile = true },
                        onStart = { requestPermissions(PermissionAction.StartNetworking) },
                        onThread = { thread = it },
                    )
                }
                Screen.Transmission -> TransmissionScreen(
                    me = current, people = people, status = status, active = engine != null, missing = missing,
                    onProfile = { editingProfile = true },
                    onNetworking = { enabled ->
                        if (enabled) requestPermissions(PermissionAction.StartNetworking) else MeshService.stop(context)
                    },
                    onDiagnosticPings = { enabled ->
                        if (enabled && engine == null) requestPermissions(PermissionAction.StartDiagnosticPings)
                        else Graph.settings.setSendProbes(enabled)
                    },
                )
                Screen.Settings -> SettingsScreen(
                    me = current, people = people, status = status, active = engine != null, missing = missing,
                    onProfile = { editingProfile = true },
                    onNetworking = { enabled ->
                        if (enabled) requestPermissions(PermissionAction.StartNetworking) else MeshService.stop(context)
                    },
                    onPermissions = { requestPermissions() },
                    onReset = {
                        MeshService.stop(context)
                        Graph.identity.reset()
                        Graph.events.log(EventCategory.SERVICE, "identity reset")
                        thread = null
                    },
                )
            }
        }
    }

    if (choosing && current != null) {
        PeoplePicker(
            people, status.authenticatedPeers.toSet(),
            onDismiss = { choosing = false },
            onSelect = { thread = it; choosing = false },
        )
    }
    if (editingProfile) ProfileDialog(current, onDismiss = { editingProfile = false })
}

@Composable
private fun PageHeader(
    title: String,
    subtitle: String? = null,
    onBack: (() -> Unit)? = null,
    action: (@Composable () -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    Surface(color = colors.surface) {
        Column(Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.statusBars)) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = if (onBack == null) 72.dp else 64.dp)
                    .padding(start = if (onBack == null) 20.dp else 4.dp, end = 12.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (onBack != null) GlyphButton(Glyph.Back, "Back to chats", onClick = onBack)
                Column(Modifier.weight(1f)) {
                    Text(
                        title,
                        style = if (onBack == null) MaterialTheme.typography.headlineLarge else MaterialTheme.typography.titleLarge,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                    if (subtitle != null) Text(subtitle, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                }
                action?.invoke()
            }
            HorizontalDivider(color = colors.outlineVariant)
        }
    }
}

@Composable
internal fun GlyphButton(glyph: Glyph, description: String, onClick: () -> Unit) {
    IconButton(onClick = onClick, modifier = Modifier.semantics { contentDescription = description }) {
        LineIcon(glyph, MaterialTheme.colorScheme.primary)
    }
}

@Composable
private fun ProfileDialog(me: Identity?, onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    var name by rememberSaveable(me?.name) { mutableStateOf(me?.name.orEmpty()) }
    var error by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = { if (!saving) onDismiss() },
        title = { Text(if (me == null) "Set up your profile" else "Edit display name") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (me == null) Text("Choose the name others will see when you message them.")
                OutlinedTextField(
                    value = name, onValueChange = { name = it; error = null }, enabled = !saving,
                    label = { Text("Display name") }, singleLine = true, isError = error != null,
                    supportingText = error?.let { message -> { Text(message) } }, modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            Button(enabled = name.isNotBlank() && !saving, onClick = {
                saving = true
                scope.launch {
                    try {
                        val saved = withContext(Dispatchers.IO) {
                            Graph.identity.setName(name).also {
                                Graph.events.log(EventCategory.SERVICE, if (me == null) "created identity ${it.deviceId}" else "updated display name")
                            }
                        }
                        MeshService.engine.value?.updateIdentity(saved)
                        onDismiss()
                    } catch (e: Exception) {
                        error = e.message ?: "Could not save your profile."
                    } finally {
                        saving = false
                    }
                }
            }) { Text("Save") }
        },
        dismissButton = { TextButton(enabled = !saving, onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
internal fun <T> dbState(
    initial: T,
    key: Any? = Unit,
    changes: StateFlow<Long> = Changes.version,
    query: () -> T,
): T {
    val version by changes.collectAsStateWithLifecycle()
    val value by produceState(initial, key, version) { value = withContext(Dispatchers.IO) { query() } }
    return value
}

internal fun peerName(id: String, people: List<Person>): String =
    people.firstOrNull { it.id == id }?.name ?: Identity.shortId(id)

internal fun openBatterySettings(context: Context) {
    try {
        context.startActivity(Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
    } catch (e: Exception) {
        Toast.makeText(context, "Battery settings unavailable", Toast.LENGTH_SHORT).show()
    }
}

internal fun deviceDescription(): String =
    "${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"
