package dev.offlineconnect.ui

import android.content.Context
import dev.offlineconnect.BuildConfig
import java.io.IOException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.ResponseBody
import okio.BufferedSource
import okio.Buffer
import okio.ForwardingSource
import okio.buffer
import org.maplibre.android.MapLibre
import org.maplibre.android.geometry.LatLngBounds
import org.maplibre.android.module.http.HttpRequestUtil
import org.maplibre.android.offline.OfflineManager
import org.maplibre.android.offline.OfflineRegion
import org.maplibre.android.offline.OfflineRegionError
import org.maplibre.android.offline.OfflineRegionStatus
import org.maplibre.android.offline.OfflineTilePyramidRegionDefinition

internal data class NearbyMapsState(
    val available: Boolean = false,
    val loaded: Boolean = false,
    val saved: Set<NearbyMapArea> = emptySet(),
    val latestSaved: NearbyMapArea? = null,
    val downloading: NearbyMapArea? = null,
    val downloadedTiles: Long = 0,
    val error: String? = null,
)

/** MapLibre persists complete and partial regions across process restarts. Called on the main thread. */
internal object NearbyMaps {
    private val current = MutableStateFlow(NearbyMapsState())
    val state = current.asStateFlow()
    private val regions = mutableMapOf<NearbyMapArea, OfflineRegion>()
    private var manager: OfflineManager? = null
    private var pixelRatio = 1f
    @Volatile private var budget: MapDownloadBudget? = null

    fun initialize(context: Context) {
        if (manager != null || state.value.loaded) return
        val source = try {
            val app = context.applicationContext
            MapLibre.getInstance(app)
            HttpRequestUtil.setLogEnabled(false)
            HttpRequestUtil.setOkHttpClient(mapClient())
            pixelRatio = app.resources.displayMetrics.density
            OfflineManager.getInstance(app)
        } catch (_: LinkageError) {
            current.value = NearbyMapsState(loaded = true, error = "Worldwide maps are unavailable on this device.")
            return
        } catch (_: RuntimeException) {
            current.value = NearbyMapsState(loaded = true, error = "Could not open worldwide maps.")
            return
        }
        manager = source
        current.value = NearbyMapsState(available = true)
        source.listOfflineRegions(object : OfflineManager.ListOfflineRegionsCallback {
            override fun onList(offlineRegions: Array<OfflineRegion>?) {
                for (region in offlineRegions.orEmpty()) {
                    val area = NearbyMapArea.restore(region.metadata.toString(Charsets.UTF_8)) ?: continue
                    if (region.definition.styleURL != OFFLINE_MAP_STYLE) continue
                    regions[area] = region
                }
                if (regions.isEmpty()) current.update { it.copy(loaded = true) }
                var outstanding = regions.size
                for ((area, region) in regions) {
                    region.getStatus(object : OfflineRegion.OfflineRegionStatusCallback {
                        override fun onStatus(status: OfflineRegionStatus?) = finish(status?.completePack == true)
                        override fun onError(error: String?) = finish(false)

                        private fun finish(complete: Boolean) {
                            outstanding--
                            current.update {
                                val saved = if (complete) it.saved + area else it.saved
                                it.copy(loaded = outstanding == 0, saved = saved, latestSaved = latest(saved))
                            }
                        }
                    })
                }
            }

            override fun onError(error: String) {
                current.update { it.copy(loaded = true, error = "Could not list saved maps.") }
            }
        })
    }

    fun save(area: NearbyMapArea) {
        val source = manager ?: return
        val state = current.value
        if (!state.loaded || state.downloading != null || area in state.saved) return
        current.value = state.copy(downloading = area, downloadedTiles = 0, error = null)
        val attempt = MapDownloadBudget()
        budget = attempt
        val existing = regions[area]
        if (existing != null) {
            download(area, existing, attempt)
            return
        }
        val definition = OfflineTilePyramidRegionDefinition(
            OFFLINE_MAP_STYLE,
            LatLngBounds.from(area.north - 1e-8, area.east - 1e-8, area.south + 1e-8, area.west + 1e-8),
            10.0, 16.0, pixelRatio,
        )
        source.createOfflineRegion(definition, area.metadata.toByteArray(), object : OfflineManager.CreateOfflineRegionCallback {
            override fun onCreate(offlineRegion: OfflineRegion) {
                if (budget !== attempt) {
                    offlineRegion.delete(object : OfflineRegion.OfflineRegionDeleteCallback {
                        override fun onDelete() = Unit
                        override fun onError(error: String) = Unit
                    })
                    return
                }
                regions[area] = offlineRegion
                download(area, offlineRegion, attempt)
            }

            override fun onError(error: String) = finish(area, attempt, error = "Could not start saving the map. Try again.")
        })
    }

    fun pause() {
        val area = current.value.downloading ?: return
        val attempt = budget ?: return
        finish(area, attempt, error = "Map download paused. Save nearby map to resume.")
    }

    private fun download(area: NearbyMapArea, region: OfflineRegion, attempt: MapDownloadBudget) {
        region.setObserver(object : OfflineRegion.OfflineRegionObserver {
            override fun onStatusChanged(status: OfflineRegionStatus) {
                if (budget !== attempt) return
                if (status.completedTileCount > 3_000 || status.completedResourceSize > 49_000_000L) {
                    finish(area, attempt, error = "The map reached the download limit.")
                } else if (status.completePack) finish(area, attempt)
                else current.update { it.copy(downloadedTiles = status.completedTileCount) }
            }

            override fun onError(error: OfflineRegionError) = finish(
                area, attempt, if (attempt.exhausted) "The map reached the download limit."
                else "Map download paused. Check your connection and try again.",
            )

            override fun mapboxTileCountLimitExceeded(limit: Long) =
                finish(area, attempt, error = "The map reached the download limit.")
        })
        region.setDownloadState(OfflineRegion.STATE_ACTIVE)
    }

    private fun finish(area: NearbyMapArea, attempt: MapDownloadBudget, error: String? = null) {
        if (budget !== attempt) return
        regions[area]?.let {
            it.setDownloadState(OfflineRegion.STATE_INACTIVE)
            it.setObserver(null)
        }
        budget = null
        current.update {
            val saved = if (error == null) it.saved + area else it.saved
            it.copy(downloading = null, saved = saved, latestSaved = latest(saved), error = error)
        }
    }

    private fun latest(saved: Set<NearbyMapArea>): NearbyMapArea? =
        saved.maxByOrNull { regions[it]?.id ?: 0L }

    private fun mapClient(): OkHttpClient = OkHttpClient.Builder()
        .dispatcher(Dispatcher().apply { maxRequests = 4; maxRequestsPerHost = 4 })
        .followRedirects(false)
        .addNetworkInterceptor { chain ->
            val original = chain.request()
            if (!original.url.isHttps || original.url.host != "tiles.openfreemap.org") {
                throw IOException("Unsupported map resource host")
            }
            val request = original.newBuilder()
                .header("User-Agent", "Offband/${BuildConfig.VERSION_NAME} (+https://github.com/mart1n-v/aiHackaton)")
                .build()
            val quota = budget
            quota?.beginRequest()
            val response = chain.proceed(request)
            val body = response.body
            if (quota == null || body == null) response else response.newBuilder().body(LimitedMapBody(body, quota)).build()
        }
        .build()
}

private val OfflineRegionStatus.completePack: Boolean
    get() = isRequiredResourceCountPrecise && completedTileCount > 0 && isComplete

private class LimitedMapBody(private val body: ResponseBody, budget: MapDownloadBudget) : ResponseBody() {
    private val input = object : ForwardingSource(body.source()) {
        override fun read(sink: Buffer, byteCount: Long): Long {
            val allowed = budget.reserveBytes(byteCount)
            var received = 0L
            try {
                val count = super.read(sink, allowed)
                received = count.coerceAtLeast(0)
                return count
            } finally {
                budget.returnBytes(allowed - received)
            }
        }
    }.buffer()

    override fun contentType() = body.contentType()
    override fun contentLength() = body.contentLength()
    override fun source(): BufferedSource = input
}
