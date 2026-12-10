package dev.offlineconnect.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.offlineconnect.data.MapReportEntry
import dev.offlineconnect.proto.MapPinKind
import dev.offlineconnect.proto.MapPoint

internal fun markerColor(help: Boolean): Color = if (help) Color(0xFFBD3E47) else Color(0xFF99510E)

/** Keeps the position and zoom when a map view is replaced. */
internal class ReportMapCamera(
    point: MapPoint = MapPoint(0, 0),
    private var zoom: Byte = 2,
) {
    private var view: WorldwideReportMap? = null
    var target by mutableStateOf(point)
        private set

    fun focus(point: MapPoint, streetZoom: Boolean = false) {
        target = point
        if (streetZoom) zoom = 16
        view?.moveCamera(point, if (streetZoom) zoom else null)
    }

    fun attach(map: WorldwideReportMap) {
        view = map
        map.moveCamera(target, zoom)
    }

    fun detach(map: WorldwideReportMap) {
        if (view !== map) return
        map.displayedPoint?.let { target = it }
        zoom = map.displayedZoom
        view = null
    }
}

internal data class MapCoverage(val online: Boolean, val maps: NearbyMapsState) {
    fun hasWorldwideMap(point: MapPoint): Boolean =
        maps.available && (online || NearbyMapArea.around(point) in maps.saved)
}

@Composable
internal fun ReportMap(
    camera: ReportMapCamera,
    here: MapPoint?,
    reports: List<MapReportEntry>,
    modifier: Modifier = Modifier,
    coverage: MapCoverage,
    draft: MapPoint? = null,
    onSelect: (String) -> Unit = {},
    onPlacePin: ((MapPoint) -> Unit)? = null,
) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val streets = coverage.hasWorldwideMap(camera.target)
    val pins = remember(here, reports, draft) {
        buildList {
            if (here != null) add(MapPin(here, PinStyle.LOCATION))
            for (entry in reports.asReversed()) {
                add(MapPin(entry.report.point, entry.report.category.kind.pinStyle, entry.id))
            }
            if (draft != null) add(MapPin(draft, PinStyle.DRAFT))
        }
    }

    Box(modifier, contentAlignment = Alignment.Center) {
        if (coverage.maps.available) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { viewContext -> WorldwideReportMap(viewContext, lifecycle, streets).also(camera::attach) },
                update = {
                    it.updateStreetMap(streets)
                    it.updatePins(pins, onSelect, onPlacePin)
                },
                onRelease = {
                    camera.detach(it)
                    it.release()
                },
            )
        } else {
            Text(if (coverage.maps.loaded) "Street map unavailable" else "Opening map…")
        }
    }
}

internal enum class PinStyle(val color: Color) {
    LOCATION(Color(0xFF276DB3)), HAZARD(markerColor(false)), HELP(markerColor(true)),
    PLACE(Color(0xFF267454)), DRAFT(Color(0xFF276DB3)),
}

internal val MapPinKind.pinStyle: PinStyle
    get() = when (this) {
        MapPinKind.HAZARD -> PinStyle.HAZARD
        MapPinKind.HELP -> PinStyle.HELP
        MapPinKind.PLACE -> PinStyle.PLACE
    }

internal data class MapPin(val point: MapPoint, val style: PinStyle, val reportId: String? = null)
