package com.example.wiprober.mapper.engine

import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class InteractiveMapExporterTest {
    private val exporter = InteractiveMapExporter()

    private fun sampleInput(anchors: List<GeoAnchor>, hostileSsid: Boolean = false): MapExportInput {
        val perms = RadioPermissionStatus(wifiGranted = true, cellularGranted = true, wifiEnabled = true, fallbackReasons = emptySet())
        val ssid = if (hostileSsid) "Corp</script><script>alert(1)</script>" else "WH-PROD"
        val s1 = SessionSampleRecord(
            seq = 1L, localX = 0.0, localY = 0.0, headingRad = 0.0,
            sample = RfSample(
                timestampMs = 1_000L, elapsedRealtimeMs = 1_000L,
                wifi = listOf(WifiObservation("AA:BB:CC:DD:EE:01", ssid, -52, 5180, RfBand.GHZ_5, 80, 433, true)),
                cells = listOf(CellObservation(CellTech.LTE_4G, -88, -9, 12, -85, 1001L, 42, "Orange", true, 1_000L)),
                permissionStatus = perms
            )
        )
        val s2 = SessionSampleRecord(
            seq = 2L, localX = 10.0, localY = 0.0, headingRad = 0.0,
            sample = RfSample(
                timestampMs = 2_000L, elapsedRealtimeMs = 2_000L,
                wifi = listOf(
                    WifiObservation("AA:BB:CC:DD:EE:01", ssid, -64, 5180, RfBand.GHZ_5, 80, 300, true),
                    WifiObservation("AA:BB:CC:DD:EE:02", "WH-GUEST", -70, 2412, RfBand.GHZ_2_4, 20, null, false)
                ),
                cells = emptyList(),
                permissionStatus = perms
            )
        )
        val s3 = SessionSampleRecord(
            seq = 3L, localX = 10.0, localY = 12.0, headingRad = 1.57,
            sample = RfSample(
                timestampMs = 3_000L, elapsedRealtimeMs = 3_000L,
                wifi = listOf(WifiObservation("AA:BB:CC:DD:EE:01", ssid, -86, 5180, RfBand.GHZ_5, 80, 54, true)),
                cells = listOf(CellObservation(CellTech.NR_5G, -95, -11, 8, null, 2002L, 77, "Orange", true, 3_000L)),
                permissionStatus = perms
            )
        )
        val summary = SessionSummary("walk-01", 1_000L, 3_000L, 3L, 28, 22.0, anchors)
        return MapExportInput("walk-01", listOf(s1, s2, s3), anchors, summary, IdwConfig(cellSize = 2.0))
    }

    private fun loadTemplate(): String {
        val candidates = listOf(
            File("src/main/assets/${InteractiveMapExporter.TEMPLATE_ASSET_NAME}"),
            File("app/src/main/assets/${InteractiveMapExporter.TEMPLATE_ASSET_NAME}")
        )
        val file = candidates.firstOrNull { it.isFile }
            ?: error("Unable to locate ${InteractiveMapExporter.TEMPLATE_ASSET_NAME} from ${File(".").absolutePath}")
        return file.readText()
    }

    @Test
    fun anchoredExportProducesValidRfc7946GeoJson() {
        val anchors = listOf(
            GeoAnchor(0.0, 0.0, 48.856600, 2.352200),
            GeoAnchor(20.0, 0.0, 48.856600, 2.352472),
            GeoAnchor(0.0, 20.0, 48.856780, 2.352200)
        )
        val geoJson = exporter.buildGeoJson(sampleInput(anchors))
        val root = JsonParser.parseString(geoJson).asJsonObject
        assertEquals("FeatureCollection", root.get("type").asString)
        val bbox = root.getAsJsonArray("bbox")
        assertNotNull(bbox)
        assertEquals(4, bbox.size())

        val features = root.getAsJsonArray("features").map { it.asJsonObject }
        val walk = features.first { it.getAsJsonObject("properties").get("kind").asString == "walk_path" }
        assertEquals("LineString", walk.getAsJsonObject("geometry").get("type").asString)
        assertEquals("WGS84", walk.getAsJsonObject("properties").get("crsMode").asString)
        val firstCoord = walk.getAsJsonObject("geometry").getAsJsonArray("coordinates")[0].asJsonArray
        assertEquals(2.3522, firstCoord[0].asDouble, 1e-3)
        assertEquals(48.8566, firstCoord[1].asDouble, 1e-3)

        val aps = features.filter { it.getAsJsonObject("properties").get("kind").asString == "estimated_ap" }
        assertEquals(2, aps.size)
        val mainApProps = aps.first { it.getAsJsonObject("properties").get("bssid").asString == "AA:BB:CC:DD:EE:01" }
            .getAsJsonObject("properties")
        assertEquals("WH-PROD", mainApProps.get("ssid").asString)
        assertEquals("GHZ_5", mainApProps.get("band").asString)
        assertEquals(-52, mainApProps.get("maxRssiDbm").asInt)
        assertTrue(mainApProps.get("latitude").asDouble in 48.85..48.86)
        assertTrue(mainApProps.get("longitude").asDouble in 2.35..2.36)

        val dzs = features.filter { it.getAsJsonObject("properties").get("kind").asString == "deadzone" }
        assertTrue("Expected at least one deadzone polygon", dzs.isNotEmpty())
        val dzGeom = dzs.first().getAsJsonObject("geometry")
        assertEquals("Polygon", dzGeom.get("type").asString)
        val ring = dzGeom.getAsJsonArray("coordinates")[0].asJsonArray
        assertEquals(5, ring.size())
        assertEquals(ring[0], ring[4])
        assertTrue(dzs.first().getAsJsonObject("properties").get("minRssiDbm").asDouble < -75.0)
    }

    @Test
    fun unanchoredExportFallsBackToLocalMetricCoordinates() {
        val result = exporter.export(sampleInput(emptyList()), loadTemplate())
        assertFalse(result.anchored)
        val root = JsonParser.parseString(result.geoJson).asJsonObject
        val walk = root.getAsJsonArray("features")[0].asJsonObject
        assertEquals("LOCAL_METRIC", walk.getAsJsonObject("properties").get("crsMode").asString)
        val second = walk.getAsJsonObject("geometry").getAsJsonArray("coordinates")[1].asJsonArray
        assertEquals(10.0, second[0].asDouble, 1e-6)
        assertEquals(0.0, second[1].asDouble, 1e-6)
    }

    @Test
    fun htmlExportInjectsEscapedPayloadAndStaysOfflineSelfContained() {
        val template = loadTemplate()
        val result = exporter.export(sampleInput(emptyList(), hostileSsid = true), template)
        assertTrue(result.html.isNotBlank())
        assertFalse(result.html.contains(InteractiveMapExporter.DATA_PLACEHOLDER))
        assertFalse(result.html.contains("<script src=\"http"))
        assertFalse(result.html.contains("</script><script>alert(1)"))
        assertTrue(result.html.contains("Corp<\\/script><script>alert(1)<\\/script>"))
        assertTrue(result.html.contains("Wi-Fi 2.4 GHz"))
        assertTrue(result.html.contains("GSM 4G/5G"))
        assertTrue(result.html.contains("Zones mortes"))
    }

    @Test
    fun exportToDirectoryWritesGeoJsonAndHtmlAtomically(): Unit = runBlocking {
        val tmpDir = Files.createTempDirectory("wiprober-export-test").toFile()
        try {
            val (geoFile, htmlFile) = exporter.exportToDirectory(sampleInput(emptyList()), loadTemplate(), tmpDir)
            assertTrue(geoFile.isFile && geoFile.length() > 0L)
            assertTrue(htmlFile.isFile && htmlFile.length() > 0L)
            assertEquals("walk-01.geojson", geoFile.name)
            assertEquals("walk-01.html", htmlFile.name)
            val parsed = JsonParser.parseString(geoFile.readText()).asJsonObject
            assertEquals("FeatureCollection", parsed.get("type").asString)
        } finally {
            tmpDir.deleteRecursively()
        }
    }
}
