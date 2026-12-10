package dev.offlineconnect.ui

import android.os.SystemClock
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.offlineconnect.Graph
import dev.offlineconnect.data.EventCategory
import dev.offlineconnect.data.Person
import dev.offlineconnect.identity.Identity
import dev.offlineconnect.mesh.MeshService
import dev.offlineconnect.mesh.MeshStatus
import dev.offlineconnect.proto.MapPinKind
import dev.offlineconnect.proto.MapPoint
import dev.offlineconnect.proto.MapReport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class MapPanel { ADD, PLACEMENT, EDIT, NEARBY, PIN, OFFLINE }

@Composable
internal fun MapScreen(
    me: Identity?,
    people: List<Person>,
    status: MeshStatus,
    lastKnownLocation: MapLocationFix?,
    onProfile: () -> Unit,
    onStart: () -> Unit,
    navigation: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val online by rememberMapConnectivity()
    val maps by NearbyMaps.state.collectAsStateWithLifecycle()
    val coverage = MapCoverage(online, maps)
    LaunchedEffect(context) { NearbyMaps.initialize(context) }
    val entries = dbState(emptyList(), me?.deviceId) {
        me?.let { Graph.messages.activeMapReports(it.deviceId, System.currentTimeMillis()) }.orEmpty()
    }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(10_000)
            now = System.currentTimeMillis()
        }
    }

    var panel by rememberSaveable(me?.deviceId) { mutableStateOf<MapPanel?>(null) }
    var kind by rememberSaveable(me?.deviceId) { mutableStateOf<MapPinKind?>(null) }
    var point by rememberSaveable(stateSaver = mapPointSaver) { mutableStateOf<MapPoint?>(null) }
    var confirmedPoint by rememberSaveable(stateSaver = mapPointSaver) { mutableStateOf<MapPoint?>(null) }
    var selectedId by rememberSaveable(me?.deviceId) { mutableStateOf<String?>(null) }
    var sending by remember { mutableStateOf(false) }
    var error by rememberSaveable { mutableStateOf<String?>(null) }
    val form = rememberSaveableStateHolder()

    var manualFix by remember { mutableStateOf<MapLocationFix?>(null) }
    val elapsed = SystemClock.elapsedRealtime()
    val here = listOfNotNull(lastKnownLocation, manualFix)
        .filter { it.usableAt(elapsed) }.maxByOrNull { it.measuredAtElapsedMs }?.point
    val area = here?.let(NearbyMapArea::around)
    val camera = remember { ReportMapCamera() }
    var centeredArea by remember { mutableStateOf<NearbyMapArea?>(null) }
    var openedSavedArea by remember { mutableStateOf(false) }
    val lastSaved = maps.latestSaved
    val drafting = panel == MapPanel.PLACEMENT || panel == MapPanel.EDIT
    LaunchedEffect(here, area, lastSaved, maps.loaded, drafting) {
        if (drafting) return@LaunchedEffect
        if (here != null && area != centeredArea) {
            centeredArea = area
            camera.focus(here, streetZoom = true)
        } else if (here == null && centeredArea == null && maps.loaded && lastSaved != null && !openedSavedArea) {
            openedSavedArea = true
            camera.focus(lastSaved.center, streetZoom = true)
        }
    }
    LaunchedEffect(Unit) {
        // A restored draft should open on its pin even if the Activity was recreated.
        if (drafting) point?.let { camera.focus(it, streetZoom = true) }
    }

    val active = remember(entries, now, here) {
        val visible = entries.filter { it.expiresAt > now }
        if (here == null) visible else visible.sortedBy { here.distanceTo(it.report.point) }
    }
    val selected = active.firstOrNull { it.id == selectedId }

    fun focusHere(fix: MapLocationFix) {
        manualFix = fix
        centeredArea = NearbyMapArea.around(fix.point)
        camera.focus(fix.point, streetZoom = true)
    }

    fun choose(newKind: MapPinKind) {
        form.removeState("details")
        kind = newKind
        confirmedPoint = null
        point = here
        here?.let { camera.focus(it, streetZoom = true) }
        error = null
        panel = MapPanel.PLACEMENT
    }

    fun back() {
        if (sending) return
        panel = when (panel) {
            MapPanel.EDIT -> MapPanel.PLACEMENT
            MapPanel.PLACEMENT -> {
                point = confirmedPoint
                if (confirmedPoint != null) MapPanel.EDIT else MapPanel.ADD
            }
            else -> null
        }
    }

    fun openPin(id: String) {
        val entry = active.firstOrNull { it.id == id } ?: return
        selectedId = id
        camera.focus(entry.report.point, streetZoom = true)
        panel = MapPanel.PIN
    }

    fun publish(report: MapReport) {
        val author = me ?: return
        if (sending) return
        sending = true
        error = null
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val message = Graph.messages.queueMapReport(author, report, System.currentTimeMillis())
                    Graph.events.log(EventCategory.STORE, "queued map pin ${report.category.name}", messageId = message.id)
                    MeshService.engine.value?.onMessageQueued()
                }
                camera.focus(report.point, streetZoom = true)
                panel = null
                form.removeState("details")
                Toast.makeText(context, "Pin queued for the mesh.", Toast.LENGTH_SHORT).show()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                error = "Could not queue the pin. Try again."
            } finally {
                sending = false
            }
        }
    }

    BackHandler(enabled = panel != null, onBack = ::back)

    Box(Modifier.fillMaxSize()) {
        ReportMap(
            camera, here, active, Modifier.matchParentSize(), coverage,
            draft = point.takeIf { drafting },
            onSelect = { if (panel in listOf(null, MapPanel.NEARBY, MapPanel.PIN)) openPin(it) },
            onPlacePin = if (panel == MapPanel.PLACEMENT) { newPoint -> point = newPoint } else null,
        )
        BoxWithConstraints(
            Modifier.fillMaxSize().safeDrawingPadding().imePadding().padding(horizontal = 12.dp, vertical = 8.dp),
        ) {
            val maxPanelHeight = maxHeight * 0.72f
            if (panel == null) {
                Surface(
                    Modifier.align(Alignment.TopCenter).widthIn(max = 480.dp).fillMaxWidth(),
                    shape = RoundedCornerShape(20.dp),
                    shadowElevation = 4.dp,
                ) {
                    Column(Modifier.padding(horizontal = 10.dp)) {
                        ConnectionStrip(status, showStart = me != null, onStart = onStart)
                    }
                }
            }

            Column(
                Modifier.align(Alignment.BottomCenter).widthIn(max = 560.dp).fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (panel == null) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.Bottom,
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Surface(shape = RoundedCornerShape(16.dp), shadowElevation = 3.dp) {
                                TextButton(onClick = { panel = MapPanel.NEARBY }) { Text("Nearby pins") }
                            }
                            Surface(shape = RoundedCornerShape(16.dp), shadowElevation = 3.dp) {
                                TextButton(onClick = { panel = MapPanel.OFFLINE }) {
                                    Text(if (maps.downloading != null) "Saving map…" else "Offline maps")
                                }
                            }
                        }
                        Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Surface(shape = RoundedCornerShape(16.dp), shadowElevation = 3.dp) {
                                LocateButton(onLocation = ::focusHere)
                            }
                            val colors = MaterialTheme.colorScheme
                            ExtendedFloatingActionButton(
                                text = { Text("Add pin") },
                                icon = { LineIcon(Glyph.Add, colors.onPrimary) },
                                onClick = { if (me == null) onProfile() else panel = MapPanel.ADD },
                                containerColor = colors.primary,
                                contentColor = colors.onPrimary,
                            )
                        }
                    }
                } else {
                    Surface(
                        Modifier.fillMaxWidth().heightIn(max = maxPanelHeight),
                        shape = RoundedCornerShape(24.dp),
                        shadowElevation = 8.dp,
                    ) {
                        when (panel) {
                            MapPanel.ADD -> PinKindChooser(onSelect = ::choose, onClose = ::back)
                            MapPanel.PLACEMENT -> PlacePinPanel(
                                point, here, onBack = ::back,
                                onUseHere = {
                                    point = it
                                    camera.focus(it, streetZoom = true)
                                },
                                onLocate = { focusHere(it); point = it.point },
                                onConfirm = {
                                    confirmedPoint = point
                                    panel = MapPanel.EDIT
                                },
                            )
                            MapPanel.EDIT -> {
                                val pinKind = kind
                                val pinPoint = confirmedPoint
                                if (pinKind != null && pinPoint != null) {
                                    form.SaveableStateProvider("details") {
                                        MapPinForm(
                                            pinKind, pinPoint, sending, error,
                                            onClose = { panel = null; form.removeState("details") },
                                            onMove = ::back,
                                            onPublish = ::publish,
                                        )
                                    }
                                }
                            }
                            MapPanel.NEARBY -> NearbyPins(active, here, people, onSelect = ::openPin, onClose = ::back)
                            MapPanel.PIN -> {
                                val entry = selected
                                if (entry == null) MapPanelMessage("Pin expired", onClose = ::back)
                                else PinDetails(entry, here, peerName(entry.senderId, people), onClose = ::back)
                            }
                            MapPanel.OFFLINE -> OfflineMapsPanel(coverage, area, onOpen = {
                                camera.focus(it.center, streetZoom = true)
                                panel = null
                            }, onClose = ::back)
                            null -> Unit
                        }
                    }
                }
                MapCredits(coverage.hasWorldwideMap(camera.target), maps.available, maps.loaded)
                if (panel == null) Surface(shape = RoundedCornerShape(24.dp), shadowElevation = 4.dp) {
                    navigation()
                }
            }
        }
    }
}

private val mapPointSaver = listSaver<MapPoint?, Int>(
    save = { it?.let { value -> listOf(value.latitudeE5, value.longitudeE5) }.orEmpty() },
    restore = { if (it.size == 2) MapPoint(it[0], it[1]) else null },
)
