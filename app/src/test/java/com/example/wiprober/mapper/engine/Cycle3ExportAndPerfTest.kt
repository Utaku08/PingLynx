package com.example.wiprober.mapper.engine

import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipFile

class Cycle3ExportAndPerfTest {

    private fun sampleInput(hostileSsid: Boolean = false): StructuredReportInput {
        val perms = RadioPermissionStatus(true, true, true, emptySet())
        val ssid = if (hostileSsid) "Corp</script><script>alert(1)</script>" else "WH-PROD"
        val anchors = listOf(
            GeoAnchor(0.0, 0.0, 48.856600, 2.352200),
            GeoAnchor(20.0, 0.0, 48.856600, 2.352472),
            GeoAnchor(0.0, 20.0, 48.856780, 2.352200)
        )
        val s1 = SessionSampleRecord(
            1L, 0.0, 0.0, 0.0,
            RfSample(
                1_000L, 1_000L,
                listOf(WifiObservation("AA:BB:CC:DD:EE:01", ssid, -50, 5180, RfBand.GHZ_5, 80, 433, true)),
                listOf(CellObservation(CellTech.LTE_4G, -88, -9, 12, -85, 1001L, 42, "Orange", true, 1_000L)),
                perms
            )
        )
        val s2 = SessionSampleRecord(
            2L, 12.0, 0.0, 0.0,
            RfSample(
                5_000L, 5_000L,
                listOf(WifiObservation("AA:BB:CC:DD:EE:02", "WH-OFFICE", -58, 2412, RfBand.GHZ_2_4, 20, 144, true)),
                listOf(CellObservation(CellTech.NR_5G, -94, -10, 9, null, 2002L, 77, "Orange", true, 5_000L)),
                perms
            )
        )
        val s3 = SessionSampleRecord(
            3L, 18.0, 18.0, 1.57,
            RfSample(
                9_000L, 9_000L,
                listOf(WifiObservation("AA:BB:CC:DD:EE:01", ssid, -88, 5180, RfBand.GHZ_5, 80, 54, true)),
                listOf(CellObservation(CellTech.LTE_4G, -108, -14, 2, -105, 1003L, 42, "SFR", false, 9_000L)),
                perms
            )
        )
        val roam = listOf(
            RoamingEvent(5_000L, "AA:BB:CC:DD:EE:01", "AA:BB:CC:DD:EE:02", ssid, 420L, false, -74, -58)
        )
        val pf = SystemPreflightEngine(FakeProbe(allOkSnapshot())).evaluate(allOkSnapshot())
        val summary = SessionSummary("cycle3-01", 1_000L, 9_000L, 3L, 42, 30.0, anchors)
        return StructuredReportInput(
            sessionId = "cycle3-01",
            samples = listOf(s1, s2, s3),
            anchors = anchors,
            summary = summary,
            settings = MapperSettings(deadzoneThresholdDbm = -75, pathLossExponentN = 2.8, referenceTxPowerDbm = -40.0),
            preflight = pf,
            roamingEvents = roam,
            deviceModel = "TestDevice",
            generatedAtMs = 1_700_000_000_000L,
            idwConfig = IdwConfig(cellSize = 2.0, deadzoneThresholdDbm = -75.0)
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
    fun idwFlatArraySpeedLiveDirtyTilesAndDeadzoneDetection(): Unit = runBlocking {
        val engine = IdwHeatmapEngine(computeDispatcher = Dispatchers.Unconfined)
        val samples = (0 until 250).map { i ->
            val x = (i % 25) * 1.0
            val y = (i / 25) * 1.0
            val dbm = if (x >= 18.0 && y >= 6.0) -86.0 else -52.0
            HeatmapSample(x, y, dbm)
        }
        val cfg = IdwConfig(cellSize = 1.0, deadzoneThresholdDbm = -75.0, minEmitIntervalMs = 200L)
        val grid = engine.computeSync(samples, cfg)
        assertTrue(grid.rssiDbm.isNotEmpty())
        assertTrue(grid.deadzones.isNotEmpty())

        assertNotNull(engine.pushLiveSample(HeatmapSample(0.0, 0.0, -50.0), cfg, nowMs = 1_000L))
        // Throttled update within 200ms should return null and defer to flushLive.
        val deferred = engine.pushLiveSample(HeatmapSample(1.0, 0.0, -86.0), cfg, nowMs = 1_050L)
        assertEquals(null, deferred)
        val flushed = engine.flushLive(cfg, nowMs = 1_100L)
        assertNotNull(flushed)
        assertTrue(flushed!!.version >= 2L)
        assertTrue(flushed.deadzones.isNotEmpty())
    }

    @Test
    fun structuredReportExporterProducesCompleteJsonAndMarkdown() {
        val exporter = StructuredReportExporter()
        val out = exporter.export(sampleInput())
        assertTrue(out.anchored)
        assertEquals(2, out.apCount)
        assertTrue(out.deadzoneCount >= 1)
        assertEquals(2, out.gsmOperatorCount)

        val root = JsonParser.parseString(out.json).asJsonObject
        assertEquals("1.0", root.get("schemaVersion").asString)
        assertEquals(3, root.getAsJsonArray("gpsAnchors").size())
        assertEquals(3, root.getAsJsonArray("samples").size())
        assertEquals(1, root.getAsJsonArray("roamingEvents").size())

        val walk = root.getAsJsonObject("walkSummary")
        assertEquals(30.0, walk.get("totalDistanceM").asDouble, 1e-2)
        assertEquals(42, walk.get("stepCount").asInt)
        assertNotNull(walk.getAsJsonObject("bboxMeters"))

        val aps = root.getAsJsonArray("installedApsEstimated")
        assertEquals(2, aps.size())
        val firstAp = aps[0].asJsonObject
        assertNotNull(firstAp.get("channel"))
        assertNotNull(firstAp.get("widthMhz"))
        assertEquals(-40.0, firstAp.get("avgTxPowerDbm").asDouble, 1e-3)
        assertNotNull(firstAp.get("estimatedLat"))
        assertNotNull(firstAp.get("nearestApDistanceM"))

        val dz = root.getAsJsonArray("deadzones")[0].asJsonObject
        assertEquals("DZ-1", dz.get("id").asString)
        assertNotNull(dz.get("nearestApBssid"))
        assertNotNull(dz.get("distanceToNearestApM"))

        assertTrue(out.markdown.contains("## Executive Metrics"))
        assertTrue(out.markdown.contains("## Auto-localized Existing APs"))
        assertTrue(out.markdown.contains("## Critical Deadzones"))
        assertTrue(out.markdown.contains("## GSM Indoor Coverage Summary"))
        assertTrue(out.markdown.contains("## Roaming Issues Log"))
    }

    @Test
    fun htmlTemplateInjectionIncludesAllLayersInspectorAndDownloads() {
        val input = sampleInput(hostileSsid = true)
        val mapExporter = InteractiveMapExporter()
        val result = mapExporter.export(
            MapExportInput(
                sessionId = input.sessionId,
                samples = input.samples,
                anchors = input.anchors,
                summary = input.summary,
                idwConfig = input.idwConfig,
                locatorConfig = input.locatorConfig,
                settings = input.settings,
                roamingEvents = input.roamingEvents,
                preflight = input.preflight
            ),
            loadTemplate()
        )
        assertFalse(result.html.contains(InteractiveMapExporter.DATA_PLACEHOLDER))
        assertFalse(result.html.contains("<script src=\"http"))
        assertFalse(result.html.contains("</script><script>alert(1)"))
        assertTrue(result.html.contains("Corp<\\/script><script>alert(1)<\\/script>"))
        listOf("lyHeat", "lyAnchors", "dlJsonBtn", "dlMdBtn", "dlGeoBtn", "osmMode", "apLinks", "downloads")
            .forEach { token -> assertTrue("Missing $token in HTML", result.html.contains(token)) }
    }

    @Test
    fun systemPreflightEngineEvaluatesOptimalWarningAndBlockingStates() {
        val okEngine = SystemPreflightEngine(FakeProbe(allOkSnapshot()))
        val okReport = okEngine.evaluate(allOkSnapshot())
        assertTrue(okReport.readyForSurvey)
        assertTrue(okReport.readyForFastWalk)
        assertEquals(0, okReport.blockingCount)
        assertEquals(0, okReport.warningCount)

        val warnSnap = allOkSnapshot().copy(
            wifiScanThrottleEnabled = true,
            ignoringBatteryOptimizations = false,
            cameraGranted = false
        )
        val warnReport = okEngine.evaluate(warnSnap)
        assertTrue(warnReport.readyForSurvey)
        assertFalse(warnReport.readyForFastWalk)
        assertEquals(PreflightActionKind.OPEN_DEV_OPTIONS, warnReport.item(PreflightCheckId.WIFI_SCAN_THROTTLE)?.action)
        assertEquals(PreflightActionKind.OPEN_BATTERY_SETTINGS, warnReport.item(PreflightCheckId.BATTERY_OPTIMIZATION)?.action)

        val blockSnap = allOkSnapshot().copy(fineLocationGranted = false, locationEnabled = false)
        val blockReport = okEngine.evaluate(blockSnap)
        assertFalse(blockReport.readyForSurvey)
        assertEquals(2, blockReport.blockingCount)
    }

    @Test
    fun storageExportManagerWritesSelectedFormatsOnlyAndZipArchive(): Unit = runBlocking {
        val tmpRoot = Files.createTempDirectory("wiprober-cycle3-export").toFile()
        try {
            val manager = StorageExportManager()
            val progressEvents = mutableListOf<ExportProgress>()
            val res = manager.exportToLocalDirectory(
                outputRootDir = tmpRoot,
                input = sampleInput(),
                templateHtml = loadTemplate(),
                formats = setOf(ExportFormat.JSON, ExportFormat.MARKDOWN),
                onProgress = { progressEvents += it }
            )
            assertEquals(2, res.artifacts.size)
            assertTrue(progressEvents.isNotEmpty())
            assertTrue(res.artifacts.all { it.localFile?.isFile == true && it.sizeBytes > 0L })
            assertEquals(setOf(ExportFormat.JSON, ExportFormat.MARKDOWN), res.artifacts.map { it.format }.toSet())

            val zipRes = manager.exportToLocalDirectory(
                outputRootDir = tmpRoot,
                input = sampleInput(),
                templateHtml = loadTemplate(),
                formats = setOf(ExportFormat.ZIP)
            )
            assertEquals(1, zipRes.artifacts.size)
            val zipFile = zipRes.artifacts.first().localFile!!
            ZipFile(zipFile).use { zf ->
                val exts = zf.entries().toList().map { it.name.substringAfterLast('.') }.toSet()
                assertEquals(setOf("html", "json", "md", "geojson"), exts)
            }
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    private fun allOkSnapshot() = PreflightSnapshot(
        wifiScanThrottleEnabled = false,
        fineLocationGranted = true,
        readPhoneStateGranted = true,
        activityRecognitionGranted = true,
        cameraGranted = true,
        postNotificationsGranted = true,
        locationEnabled = true,
        arCoreFallbackReason = null,
        hasStepDetector = true,
        hasGyroOrRotationSensor = true,
        ignoringBatteryOptimizations = true,
        switchCapability = SwitchCapability.STOCK_DISABLED,
        timestampMs = 1_000L
    )

    private class FakeProbe(private val snap: PreflightSnapshot) : PreflightProbe {
        override fun probe(): PreflightSnapshot = snap
    }
}
