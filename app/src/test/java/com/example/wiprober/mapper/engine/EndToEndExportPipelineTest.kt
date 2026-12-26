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
import java.util.zip.ZipFile
import kotlin.math.hypot
import kotlin.math.max

/**
 * End-to-end JVM verification of the Phase 5 export pipeline over a simulated 157 m warehouse walk:
 * Wi-Fi (2 APs) + GSM (LTE/5G) + 3 GPS anchors + 1 deadzone + roaming + offline OUI lookup.
 */
class EndToEndExportPipelineTest {

    private val ouiMap = mapOf(
        "AA:BB:CC:00:00:01" to "Cisco",
        "AA:BB:CC:00:00:02" to "Ubiquiti"
    )

    private fun buildWarehouseWalkInput(hostileSsid: Boolean = false): StructuredReportInput {
        val perms = RadioPermissionStatus(
            wifiGranted = true,
            cellularGranted = true,
            wifiEnabled = true,
            fallbackReasons = emptySet()
        )
        // 3 non-collinear WGS84 anchors covering the 60m x 40m warehouse plane.
        val anchors = listOf(
            GeoAnchor(0.0, 0.0, 48.856600, 2.352200),
            GeoAnchor(60.0, 0.0, 48.856600, 2.353017),
            GeoAnchor(0.0, 40.0, 48.856960, 2.352200)
        )
        val ap1Ssid = if (hostileSsid) "WH</script><script>alert(1)</script>" else "WH-CORE-5G"
        val ap2Ssid = "WH-IOT-24G"
        val ap1Pos = 10.0 to 10.0
        val ap2Pos = 42.0 to 12.0

        // Serpentine path totaling 157 m: (0,0)->(57,0) [57m] -> (57,20) [20m] -> (0,20) [57m] -> (0,43) [23m] = 157m
        val waypoints = mutableListOf<Pair<Double, Double>>()
        for (x in 0..57 step 3) waypoints += x.toDouble() to 0.0
        for (y in 3..20 step 3) waypoints += 57.0 to y.toDouble()
        for (x in 54 downTo 0 step 3) waypoints += x.toDouble() to 20.0
        for (y in 23..43 step 3) waypoints += 0.0 to y.toDouble()

        val samples = waypoints.mapIndexed { idx, (x, y) ->
            val ts = 1_700_000_000_000L + idx * 2_000L
            val d1 = max(1.0, hypot(x - ap1Pos.first, y - ap1Pos.second))
            val d2 = max(1.0, hypot(x - ap2Pos.first, y - ap2Pos.second))
            // Force a clear deadzone cluster in the far corner (y >= 32).
            val inDeadzone = y >= 32.0
            val rssi1 = if (inDeadzone) -88 else (-44 - (d1 * 0.9).toInt()).coerceIn(-82, -44)
            val rssi2 = if (inDeadzone) -90 else (-48 - (d2 * 0.85).toInt()).coerceIn(-85, -48)
            val cell = if (idx % 2 == 0) {
                CellObservation(CellTech.LTE_4G, -90 - (idx % 8), -9, 11, -86, 1001L, 42, "Orange", true, ts)
            } else {
                CellObservation(CellTech.NR_5G, -94 - (idx % 6), -11, 8, null, 2002L, 77, "Orange", true, ts)
            }
            SessionSampleRecord(
                seq = (idx + 1).toLong(),
                localX = x,
                localY = y,
                headingRad = 0.0,
                sample = RfSample(
                    timestampMs = ts,
                    elapsedRealtimeMs = idx * 2_000L,
                    wifi = listOf(
                        WifiObservation("AA:BB:CC:00:00:01", ap1Ssid, rssi1, 5180, RfBand.GHZ_5, 80, 433, rssi1 >= rssi2),
                        WifiObservation("AA:BB:CC:00:00:02", ap2Ssid, rssi2, 2437, RfBand.GHZ_2_4, 20, 144, rssi2 > rssi1)
                    ),
                    cells = listOf(cell),
                    permissionStatus = perms
                )
            )
        }

        val roaming = listOf(
            RoamingEvent(1_700_000_030_000L, "AA:BB:CC:00:00:01", "AA:BB:CC:00:00:02", ap1Ssid, 310L, false, -74, -56)
        )
        val settings = MapperSettings(
            deadzoneThresholdDbm = -75,
            pathLossExponentN = 2.8,
            referenceTxPowerDbm = -40.0,
            heatmapPalette = HeatmapPalette.VIRIDIS,
            resolveOuiVendors = true
        )
        val summary = SessionSummary(
            sessionId = "wh-157m-e2e",
            createdAtMs = 1_700_000_000_000L,
            updatedAtMs = 1_700_000_120_000L,
            sampleCount = samples.size.toLong(),
            totalSteps = 218,
            totalDistanceMeters = 157.0,
            anchors = anchors
        )
        return StructuredReportInput(
            sessionId = "wh-157m-e2e",
            samples = samples,
            anchors = anchors,
            summary = summary,
            settings = settings,
            roamingEvents = roaming,
            deviceModel = "E2E-Warehouse",
            generatedAtMs = 1_700_000_120_000L,
            idwConfig = IdwConfig(cellSize = 2.0, deadzoneThresholdDbm = -75.0),
            vendorLookup = { mac -> ouiMap[mac] }
        )
    }

    private fun loadTemplate(): String {
        val file = listOf(
            File("src/main/assets/${InteractiveMapExporter.TEMPLATE_ASSET_NAME}"),
            File("app/src/main/assets/${InteractiveMapExporter.TEMPLATE_ASSET_NAME}")
        ).firstOrNull { it.isFile } ?: error("Missing ${InteractiveMapExporter.TEMPLATE_ASSET_NAME}")
        return file.readText()
    }

    @Test
    fun structuredJsonAndMarkdownContainAllWarehouseMetrics() {
        val input = buildWarehouseWalkInput()
        val out = StructuredReportExporter().export(input)
        assertTrue(out.anchored)
        assertEquals(2, out.apCount)
        assertTrue("Expected at least 1 deadzone", out.deadzoneCount >= 1)
        assertEquals(1, out.gsmOperatorCount)
        assertEquals(input.samples.size, out.sampleCount)

        val root = JsonParser.parseString(out.json).asJsonObject
        assertEquals("1.0", root.get("schemaVersion").asString)

        val walk = root.getAsJsonObject("walkSummary")
        assertEquals(157.0, walk.get("totalDistanceM").asDouble, 0.5)
        assertEquals(218, walk.get("stepCount").asInt)
        assertNotNull(walk.getAsJsonObject("bboxMeters"))
        assertEquals(3, root.getAsJsonArray("gpsAnchors").size())

        val aps = root.getAsJsonArray("installedApsEstimated")
        assertEquals(2, aps.size())
        aps.forEach { el ->
            val ap = el.asJsonObject
            assertNotNull(ap.get("bssid"))
            assertNotNull(ap.get("ssid"))
            assertNotNull(ap.get("vendor"))
            assertNotNull(ap.get("channel"))
            assertNotNull(ap.get("widthMhz"))
            assertNotNull(ap.get("maxRssiDbm"))
            assertEquals(-40.0, ap.get("avgTxPowerDbm").asDouble, 1e-3)
            assertNotNull(ap.get("estimatedLat"))
            assertNotNull(ap.get("estimatedLon"))
            assertNotNull(ap.get("estimatedRangeM"))
            assertNotNull(ap.get("nearestApDistanceM"))
        }

        val spacing = root.getAsJsonObject("interApSpacing")
        assertNotNull(spacing)
        assertTrue(root.getAsJsonArray("deadzones").size() >= 1)
        val dz0 = root.getAsJsonArray("deadzones")[0].asJsonObject
        assertNotNull(dz0.get("centroidLat"))
        assertNotNull(dz0.get("centroidLon"))
        assertNotNull(dz0.get("areaM2"))
        assertNotNull(dz0.get("minDbm"))
        assertNotNull(dz0.get("avgDbm"))
        assertNotNull(dz0.get("nearestApBssid"))
        assertNotNull(dz0.get("distanceToNearestApM"))

        val gsm = root.getAsJsonArray("gsmSummary")
        assertTrue(gsm.size() >= 2) // LTE + NR_5G
        gsm.forEach { el ->
            val g = el.asJsonObject
            assertEquals("Orange", g.get("operator").asString)
            assertNotNull(g.get("avgRsrp"))
            assertNotNull(g.get("minRsrp"))
            assertTrue(g.getAsJsonArray("cellIds").size() >= 1)
        }
        assertEquals(1, root.getAsJsonArray("roamingEvents").size())

        listOf(
            "## Executive Metrics",
            "## Auto-localized Existing APs",
            "## Critical Deadzones",
            "## GSM Indoor Coverage Summary",
            "## Roaming Issues Log",
            "Cisco",
            "Ubiquiti",
            "TxPower",
            "157.00 m",
            "48.85"
        ).forEach { token -> assertTrue("Missing '$token' in Markdown", out.markdown.contains(token)) }
    }

    @Test
    fun interactiveHtmlInjectsEscapedJsonWithZeroBrokenPlaceholdersAndOfflineAssets() {
        val input = buildWarehouseWalkInput(hostileSsid = true)
        val result = InteractiveMapExporter().export(
            MapExportInput(
                sessionId = input.sessionId,
                samples = input.samples,
                anchors = input.anchors,
                summary = input.summary,
                idwConfig = input.idwConfig,
                locatorConfig = input.locatorConfig,
                generatedAtMs = input.generatedAtMs,
                settings = input.settings,
                roamingEvents = input.roamingEvents,
                vendorLookup = input.vendorLookup
            ),
            loadTemplate()
        )
        assertTrue(result.anchored)
        assertEquals(2, result.apCount)
        assertTrue(result.deadzoneCount >= 1)
        assertFalse(result.html.contains(InteractiveMapExporter.DATA_PLACEHOLDER))
        assertFalse(result.html.contains("<script src=\"http"))
        assertFalse(result.html.contains("</script><script>alert(1)"))
        assertTrue(result.html.contains("WH<\\/script><script>alert(1)<\\/script>"))
        assertTrue(result.html.contains("\"heatmapPalette\":\"VIRIDIS\""))
        listOf(
            "lyHeat", "lyDz", "lyAps", "lyGsm", "lyPath", "lyAnchors",
            "bandFilter", "ssidFilter", "osmMode", "dlJsonBtn", "dlMdBtn", "dlGeoBtn",
            "apLinks", "downloads", "Wi-Fi 2.4 GHz", "GSM 4G/5G", "Zones mortes"
        ).forEach { token -> assertTrue("Missing '$token' in HTML", result.html.contains(token)) }

        val geo = JsonParser.parseString(result.geoJson).asJsonObject
        assertEquals("FeatureCollection", geo.get("type").asString)
        assertEquals(4, geo.getAsJsonArray("bbox").size())
        val feats = geo.getAsJsonArray("features").map { it.asJsonObject }
        assertEquals(1, feats.count { it.getAsJsonObject("properties").get("kind").asString == "walk_path" })
        assertEquals(2, feats.count { it.getAsJsonObject("properties").get("kind").asString == "estimated_ap" })
        assertTrue(feats.any { it.getAsJsonObject("properties").get("kind").asString == "deadzone" })
    }

    @Test
    fun storageExportManagerProducesConsistentZipBundleForWarehouseWalk(): Unit = runBlocking {
        val tmpDir = Files.createTempDirectory("wiprober-e2e-157m").toFile()
        try {
            val res = StorageExportManager().exportToLocalDirectory(
                outputRootDir = tmpDir,
                input = buildWarehouseWalkInput(),
                templateHtml = loadTemplate(),
                formats = setOf(ExportFormat.ZIP)
            )
            assertEquals(1, res.artifacts.size)
            val zipFile = res.artifacts.first().localFile
            assertNotNull(zipFile)
            ZipFile(zipFile).use { zf ->
                val exts = zf.entries().toList().map { it.name.substringAfterLast('.') }.toSet()
                assertEquals(setOf("html", "json", "md", "geojson"), exts)
            }
        } finally {
            tmpDir.deleteRecursively()
        }
    }
}
