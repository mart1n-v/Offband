package dev.offlineconnect.ui

import android.content.Context
import android.view.MotionEvent
import androidx.compose.ui.graphics.toArgb
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import dev.offlineconnect.proto.MapPoint
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapLibreMapOptions
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.maplibre.android.style.expressions.Expression.eq
import org.maplibre.android.style.expressions.Expression.get
import org.maplibre.android.style.expressions.Expression.literal
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.PropertyFactory.circleColor
import org.maplibre.android.style.layers.PropertyFactory.circleRadius
import org.maplibre.android.style.layers.PropertyFactory.circleStrokeColor
import org.maplibre.android.style.layers.PropertyFactory.circleStrokeWidth
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.geojson.Feature
import org.maplibre.geojson.FeatureCollection
import org.maplibre.geojson.Point
import kotlin.math.hypot
import kotlin.math.roundToInt

internal class WorldwideReportMap(
    context: Context,
    private val lifecycle: Lifecycle,
    private var showStreets: Boolean,
) : MapView(
    context, MapLibreMapOptions.createFromAttributes(context).textureMode(true),
), DefaultLifecycleObserver {
    private var map: MapLibreMap? = null
    private var source: GeoJsonSource? = null
    private var pendingCamera: Pair<MapPoint, Byte>? = null
    private var pins: List<MapPin> = emptyList()
    private var select: (String) -> Unit = {}
    private var placePin: ((MapPoint) -> Unit)? = null
    private var started = false
    private var resumed = false
    private var released = false
    private var styleRequest = 0

    val displayedPoint: MapPoint?
        get() = map?.cameraPosition?.target?.toMapPoint() ?: pendingCamera?.first
    val displayedZoom: Byte
        get() = map?.cameraPosition?.zoom?.roundToInt()?.toByte() ?: pendingCamera?.second ?: 13

    init {
        contentDescription = "Worldwide street map"
        onCreate(null)
        lifecycle.addObserver(this)
        getMapAsync { ready ->
            if (released) return@getMapAsync
            map = ready
            ready.uiSettings.isRotateGesturesEnabled = false
            ready.uiSettings.isTiltGesturesEnabled = false
            ready.uiSettings.isLogoEnabled = false
            ready.uiSettings.isAttributionEnabled = false
            ready.setPrefetchZoomDelta(0)
            pendingCamera?.let { (point, zoom) -> moveCamera(point, zoom) }
            ready.addOnMapClickListener(::onMapClick)
            applyStyle(ready)
        }
    }

    fun moveCamera(point: MapPoint, zoom: Byte?) {
        val targetZoom = zoom ?: displayedZoom
        pendingCamera = point to targetZoom
        map?.moveCamera(CameraUpdateFactory.newCameraPosition(CameraPosition.Builder()
            .target(point.toLatLng()).zoom(targetZoom.toDouble()).build()))
    }

    fun updateStreetMap(visible: Boolean) {
        if (showStreets == visible) return
        showStreets = visible
        map?.let(::applyStyle)
    }

    private fun applyStyle(map: MapLibreMap) {
        source = null
        val request = ++styleRequest
        val style = Style.Builder()
        if (showStreets) style.fromUri(OFFLINE_MAP_STYLE) else style.fromJson(PINS_ONLY_STYLE)
        map.setStyle(style) { loaded ->
            if (released || request != styleRequest) return@setStyle
            val data = GeoJsonSource(PIN_SOURCE)
            loaded.addSource(data)
            for (kind in PinStyle.entries) {
                loaded.addLayer(CircleLayer("offband-pin-${kind.name}", PIN_SOURCE)
                    .withFilter(eq(get("kind"), literal(kind.name)))
                    .withProperties(
                        circleColor(kind.color.toArgb()), circleRadius(if (kind == PinStyle.LOCATION) 7f else 10f),
                        circleStrokeWidth(2f), circleStrokeColor(android.graphics.Color.WHITE),
                    ))
            }
            source = data
            refreshPins()
        }
    }

    fun updatePins(pins: List<MapPin>, onSelect: (String) -> Unit, onPlacePin: ((MapPoint) -> Unit)?) {
        select = onSelect
        placePin = onPlacePin
        if (this.pins == pins) return
        this.pins = pins
        refreshPins()
    }

    private fun refreshPins() {
        source?.setGeoJson(FeatureCollection.fromFeatures(pins.map { pin ->
            Feature.fromGeometry(Point.fromLngLat(pin.point.longitude, pin.point.latitude.coerceIn(-MAP_MAX_LATITUDE, MAP_MAX_LATITUDE)))
                .also { it.addStringProperty("kind", pin.style.name) }
        }))
    }

    private fun onMapClick(coordinates: LatLng): Boolean {
        val point = coordinates.toMapPoint() ?: return false
        placePin?.let { it(point); return true }
        val projection = map?.projection ?: return false
        val tap = projection.toScreenLocation(coordinates)
        val hitRadius = 24 * resources.displayMetrics.density
        val hit = pins.asReversed().firstOrNull {
            if (it.reportId == null) return@firstOrNull false
            val pixel = projection.toScreenLocation(it.point.toLatLng())
            hypot(pixel.x - tap.x, pixel.y - tap.y) <= hitRadius
        } ?: return false
        hit.reportId?.let(select)
        return true
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> parent?.requestDisallowInterceptTouchEvent(true)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> parent?.requestDisallowInterceptTouchEvent(false)
        }
        return super.onTouchEvent(event)
    }

    override fun onStart(owner: LifecycleOwner) {
        super<MapView>.onStart()
        started = true
    }

    override fun onResume(owner: LifecycleOwner) {
        super<MapView>.onResume()
        resumed = true
    }

    override fun onPause(owner: LifecycleOwner) {
        if (resumed) super<MapView>.onPause()
        resumed = false
    }

    override fun onStop(owner: LifecycleOwner) {
        if (started) super<MapView>.onStop()
        started = false
    }

    override fun onDestroy(owner: LifecycleOwner) = release()

    fun release() {
        if (released) return
        released = true
        lifecycle.removeObserver(this)
        if (resumed) super<MapView>.onPause()
        if (started) super<MapView>.onStop()
        map = null
        source = null
        super<MapView>.onDestroy()
    }

    private companion object {
        const val PIN_SOURCE = "offband-report-pins"
        const val PINS_ONLY_STYLE = """
            {
                "version": 8,
                "sources": {},
                "layers": [
                    {"id": "background", "type": "background", "paint": {"background-color": "#e8e9ed"}}
                ]
            }
        """
    }
}

private fun MapPoint.toLatLng(): LatLng = LatLng(latitude.coerceIn(-MAP_MAX_LATITUDE, MAP_MAX_LATITUDE), longitude)
private fun LatLng.toMapPoint(): MapPoint? = MapPoint.fromDegrees(latitude, Math.IEEEremainder(longitude, 360.0))
