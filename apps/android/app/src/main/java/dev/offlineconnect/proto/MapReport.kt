package dev.offlineconnect.proto

import java.util.Locale
import kotlin.math.roundToInt
import org.json.JSONException
import org.json.JSONObject

internal const val MAP_REPORT_PREFIX = "Offband report v1\n"
internal const val MAP_NOTE_MAX_BYTES = 240
internal const val MAP_PLACE_NAME_MAX_BYTES = 64

internal data class MapPoint(val latitudeE5: Int, val longitudeE5: Int) {
    init {
        require(latitudeE5 in -9_000_000..9_000_000 && longitudeE5 in -18_000_000..18_000_000)
    }

    val latitude: Double get() = latitudeE5 / 100_000.0
    val longitude: Double get() = longitudeE5 / 100_000.0

    fun coordinates(): String = String.format(Locale.ROOT, "%.5f, %.5f", latitude, longitude)

    companion object {
        fun fromDegrees(latitude: Double, longitude: Double): MapPoint? {
            if (latitude !in -90.0..90.0 || longitude !in -180.0..180.0) return null
            return MapPoint((latitude * 100_000).roundToInt(), (longitude * 100_000).roundToInt())
        }
    }
}

internal enum class MapPinKind(val ttlMs: Long) {
    HAZARD(6 * 3_600_000L),
    HELP(2 * 3_600_000L),
    PLACE(MESSAGE_TTL_MS),
}

internal enum class MapCategory(val label: String, val kind: MapPinKind = MapPinKind.HAZARD) {
    ROAD_BLOCKED("Road blocked"),
    CRASH("Crash"),
    FLOOD("Flood"),
    FIRE("Fire"),
    DEBRIS("Debris"),
    OTHER_HAZARD("Other hazard"),
    MEDICAL("Medical help", MapPinKind.HELP),
    STRANDED("Stranded", MapPinKind.HELP),
    SUPPLIES("Supplies needed", MapPinKind.HELP),
    OTHER_HELP("Other help", MapPinKind.HELP),
    SHELTER("Shelter", MapPinKind.PLACE),
    WATER("Water", MapPinKind.PLACE),
    FOOD("Food", MapPinKind.PLACE),
    CHARGING("Charging", MapPinKind.PLACE),
    FIRST_AID("First aid", MapPinKind.PLACE),
    MEETING_POINT("Meeting point", MapPinKind.PLACE),
    OTHER_PLACE("Other place", MapPinKind.PLACE);

    val ttlMs: Long get() = kind.ttlMs
}

/** The report rides in a normal signed public broadcast, including on older mesh relays. */
internal data class MapReport(val category: MapCategory, val point: MapPoint, val note: String, val name: String? = null) {
    init {
        require(validMapNote(note))
        require(if (category.kind == MapPinKind.PLACE) name != null && validMapPlaceName(name) else name == null)
    }

    val title: String get() = name ?: category.label

    fun encode(): String = MAP_REPORT_PREFIX + JSONObject()
        .put("category", category.name)
        .put("latE5", point.latitudeE5)
        .put("lonE5", point.longitudeE5)
        .put("note", note)
        .apply { if (name != null) put("name", name) }
        .toString()

    companion object {
        fun decode(body: String): MapReport? {
            if (!body.startsWith(MAP_REPORT_PREFIX) || utf8Size(body) > MAX_TEXT_BYTES) return null
            return try {
                val json = JSONObject(body.removePrefix(MAP_REPORT_PREFIX))
                val category = json.opt("category") as? String ?: return null
                val latE5 = json.opt("latE5") as? Int ?: return null
                val lonE5 = json.opt("lonE5") as? Int ?: return null
                val note = json.opt("note") as? String ?: return null
                val name = if (json.has("name")) json.opt("name") as? String ?: return null else null
                MapReport(MapCategory.valueOf(category), MapPoint(latE5, lonE5), note, name)
            } catch (_: JSONException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            }
        }
    }
}

internal fun validMapNote(note: String): Boolean =
    utf8Size(note) <= MAP_NOTE_MAX_BYTES && note.none { it.isISOControl() && it != '\n' }

internal fun validMapPlaceName(name: String): Boolean =
    name.isNotBlank() && utf8Size(name) <= MAP_PLACE_NAME_MAX_BYTES && name.none { it.isISOControl() }
