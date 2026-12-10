package dev.offlineconnect.proto

import dev.offlineconnect.crypto.Crypto
import dev.offlineconnect.identity.Identity
import java.util.Base64
import org.junit.Assert.*
import org.junit.Test

class MapReportTest {
    @Test
    fun mapPinsRideSignedPublicBroadcasts() {
        val keys = Crypto.generateKeyPair()
        val author = Identity("Test", keys.public.encoded, keys.private)
        val point = requireNotNull(MapPoint.fromDegrees(48.14860, 17.10770))
        val reports = listOf(
            MapReport(MapCategory.ROAD_BLOCKED, point, "Fallen tree\nOne lane blocked."),
            MapReport(MapCategory.STRANDED, point, "Need a lift 🌧"),
            MapReport(MapCategory.WATER, point, "Bottle refill station", "Park fountain"),
        )
        reports.forEachIndexed { index, report ->
            val id = "3f1e2d4c-5b6a-4789-9abc-def01234567$index"
            val expiry = 1_800_000_000_000L + report.category.ttlMs
            val body = report.encode()
            val signature = Crypto.sign(author.privateKey, Frame.Data.signedBytes(
                id, Kind.BROADCAST, author.deviceId, author.publicKeyB64, EVERYONE, expiry, body,
            ))
            val frame = Frame.Data(
                id, Kind.BROADCAST, author.deviceId, author.publicKeyB64, EVERYONE, expiry, body,
                Base64.getEncoder().encodeToString(signature),
            )
            val relayed = FrameCodec.decode(FrameCodec.encode(frame)) as Frame.Data
            assertEquals(Kind.BROADCAST, relayed.kind)
            assertTrue(relayed.verify())
            assertEquals(report, MapReport.decode(relayed.body))
            assertEquals(expiry, relayed.expiresAt)
            assertFalse(relayed.copy(body = body.replace("4814860", "4814861")).verify())
        }
        assertEquals(6 * 3_600_000L, MapCategory.ROAD_BLOCKED.ttlMs)
        assertEquals(2 * 3_600_000L, MapCategory.STRANDED.ttlMs)
        assertEquals(Kind.BROADCAST.ttlMs, MapCategory.WATER.ttlMs)
    }

    @Test
    fun rejectsMalformedCoordinatesCategoriesAndOversizedNotes() {
        assertNull(MapReport.decode("This road is blocked"))
        assertNull(MapReport.decode(MAP_REPORT_PREFIX + """{"category":"UNKNOWN","latE5":0,"lonE5":0,"note":""}"""))
        assertNull(MapReport.decode(MAP_REPORT_PREFIX + """{"category":"CRASH","latE5":9000001,"lonE5":0,"note":""}"""))
        assertNull(MapReport.decode(MAP_REPORT_PREFIX + """{"category":"CRASH","latE5":"0","lonE5":0,"note":""}"""))
        val note = "🌊".repeat(60)
        val report = MapReport(MapCategory.FLOOD, MapPoint(0, 0), note)
        assertEquals(report, MapReport.decode(report.encode()))
        assertNull(MapReport.decode(report.encode().replace(note, note + "🌊")))
        assertNull(MapPoint.fromDegrees(Double.NaN, 0.0))
        assertNull(MapPoint.fromDegrees(0.0, -180.001))
        assertEquals(MapPoint(-3_364_868, 15_120_930), MapPoint.fromDegrees(-33.64868, 151.20930))
    }

    @Test
    fun placesRequireAValidNameWhileOlderReportsKeepTheirFormat() {
        val unnamed = MAP_REPORT_PREFIX + """{"category":"SHELTER","latE5":0,"lonE5":0,"note":""}"""
        assertNull(MapReport.decode(unnamed))
        assertNull(MapReport.decode(unnamed.dropLast(1) + ""","name":"  "}"""))
        assertNull(MapReport.decode(unnamed.dropLast(1) + ""","name":42}"""))
        assertNull(MapReport.decode(unnamed.dropLast(1) + ""","name":"${"🌳".repeat(17)}"}"""))
        val legacy = unnamed.replace("SHELTER", "FLOOD")
        val decoded = requireNotNull(MapReport.decode(legacy))
        assertEquals("Flood", decoded.title)
        assertEquals(legacy, decoded.encode())
    }
}
