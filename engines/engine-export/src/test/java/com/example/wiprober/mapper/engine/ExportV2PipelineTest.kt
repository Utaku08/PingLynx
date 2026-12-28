package com.example.wiprober.mapper.engine

import com.example.wiprober.engine.mapper.SitePhotoPin
import com.example.wiprober.engine.predictive.WallMaterial
import com.example.wiprober.engine.predictive.WallSegment
import com.example.wiprober.engine.predictive.WallSource
import com.google.gson.JsonParser
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExportV2PipelineTest {

    private fun loadTemplate(): String {
        val f = listOf(
            File("../../app/src/main/assets/${InteractiveMapExporter.TEMPLATE_ASSET_NAME}"),
            File("app/src/main/assets/${InteractiveMapExporter.TEMPLATE_ASSET_NAME}"),
            File("src/main/assets/${InteractiveMapExporter.TEMPLATE_ASSET_NAME}")
        ).firstOrNull { it.isFile } ?: error("Template not found from ${File(".").absolutePath}")
        return f.readText()
    }

    private fun buildInput(): StructuredReportInput {
        val perms = RadioPermissionStatus(true, true, true, emptySet())
        val walls = listOf(WallSegment(2f, -3f, 2f, 5f, WallMaterial.BETON, source = WallSource.AUTO_PLAN))
        val pins = listOf(SitePhotoPin("pin-1", "proj", "f1", null, 0L, 0, 0, "Rack IT", 1.0, 2.0, null, null, "00:15:6D:11:22:33", -52, 1_000L))
        val s1 = SessionSampleRecord(1L, 0.0, 0.0, 0.0, RfSample(1_000L, 1_000L, listOf(
            WifiObservation("00:15:6D:11:22:33", "Corp", -52, 2412, RfBand.GHZ_2_4, 20, 144, isConnected = true, security = "[RSN-PSK-CCMP]", wifiStandard = "Wi-Fi 6", ie80211rkv = "802.11r/k/v", vendor = "Ubiquiti", centerFreqMhz = 2412),
            WifiObservation("04:18:D6:44:55:66", "Guest", -61, 2412, RfBand.GHZ_2_4, 20, 144, isConnected = false, security = "[ESS]", wifiStandard = "Wi-Fi 5", vendor = "Ubiquiti", centerFreqMhz = 2412)
        ), listOf(
            CellObservation(CellTech.LTE_4G, -90, -10, 12, null, 101L, 1, "Proximus", isRegistered = true),
            CellObservation(CellTech.LTE_4G, -138, null, null, null, 102L, 2, "Proximus", isRegistered = false)
        ), perms))
        val s2 = SessionSampleRecord(2L, 8.0, 0.0, 0.0, RfSample(3_000L, 3_000L, listOf(
            WifiObservation("04:18:D6:44:55:66", "Corp", -58, 5180, RfBand.GHZ_5, 80, 866, isConnected = true, security = "[RSN-SAE-CCMP]", wifiStandard = "Wi-Fi 6", vendor = "Ubiquiti", centerFreqMhz = 5210)
        ), emptyList(), perms))
        return StructuredReportInput(
            sessionId = "v2-test", samples = listOf(s1, s2),
            autoGnssOrigin = GeoAnchor(0.0, 0.0, 50.850340, 4.351710),
            detectedWalls = walls, photoPins = pins,
            vendorLookup = { mac -> if (mac.startsWith("00:15:6D") || mac.startsWith("04:18:D6")) "Ubiquiti" else null }
        )
    }

    @Test
    fun structuredExportV2ContainsFullSpectrumWallsPinsGsmCleanAndNoEpsilonNoise() {
        val out = StructuredReportExporter().export(buildInput())
        assertFalse(out.json.contains("e-16", ignoreCase = true))
        assertFalse(out.markdown.contains("e-16", ignoreCase = true))
        val root = JsonParser.parseString(out.json).asJsonObject
        assertEquals("2.0", root["schemaVersion"].asString)
        assertEquals("AUTO_GNSS_ORIGIN", root.getAsJsonObject("meta")["coordinateSource"].asString)
        assertEquals(1, root.getAsJsonArray("detectedWalls").size())
        assertEquals(1, root.getAsJsonArray("photoPins").size())
        assertEquals(1, root.getAsJsonArray("roamingEvents").size())
        assertEquals(1, root.getAsJsonArray("gsmSummary").size())
        assertTrue(root.getAsJsonArray("interferenceSummary").size() >= 1)
        val ap = root.getAsJsonArray("installedApsEstimated")[0].asJsonObject
        assertNotNull(ap["ouiVendor"])
        assertNotNull(ap["wifiStandard"])
        assertNotNull(ap["security"])
        assertNotNull(ap["txPowerEirpDbm"])
        assertNotNull(ap["refRssi1mDbm"])
        assertNotNull(ap["coChannelCount"])
        assertNotNull(ap["adjacentChannelCount"])
        assertNotNull(ap["congestionScore"])
        assertNotNull(ap["estimatedLat"])
        assertNotNull(ap["estimatedLon"])
    }

    @Test
    fun htmlExportV2HasZeroDownloadsDuplicationAndValidEmbeddedJson() {
        val input = buildInput()
        val template = loadTemplate()
        val res = InteractiveMapExporter().export(
            MapExportInput(input.sessionId, input.samples, input.anchors, input.summary, input.idwConfig, input.locatorConfig, input.generatedAtMs, input.settings, input.roamingEvents, input.preflight, input.vendorLookup, null, input.photoPins, input.roamDropEvents, input.deltaGrid, input.securityReport, emptyList(), emptyList(), emptyList(), emptyList(), input.placedVirtualAps, input.detectedWalls, input.autoGnssOrigin),
            template
        )
        assertFalse(res.html.contains(InteractiveMapExporter.DATA_PLACEHOLDER))
        assertFalse(res.html.contains("\"downloads\":"))
        assertFalse(res.html.contains("structuredJson"))
        assertFalse(res.geoJson.contains("e-16", ignoreCase = true))

        val marker = "const REPORT = "
        val start = res.html.indexOf(marker)
        assertTrue(start >= 0)
        val jsonStart = start + marker.length
        val jsonEnd = res.html.indexOf(";\n", jsonStart)
        val embedded = res.html.substring(jsonStart, jsonEnd)
        val parsed = JsonParser.parseString(embedded).asJsonObject
        assertEquals("2.0", parsed["schemaVersion"].asString)
        assertEquals(1, parsed.getAsJsonArray("detectedWalls").size())
        assertEquals(1, parsed.getAsJsonArray("photoPins").size())
        assertTrue(parsed.getAsJsonArray("aps").size() >= 1)

        val geo = JsonParser.parseString(res.geoJson).asJsonObject
        val kinds = geo.getAsJsonArray("features").map { it.asJsonObject.getAsJsonObject("properties")["kind"].asString }.toSet()
        assertTrue(kinds.containsAll(setOf("walk_path", "estimated_ap", "detected_wall", "photo_pin")))
    }
}
