package com.example.wiprober.engine.export

import com.example.wiprober.BinaryDataSerializer
import com.example.wiprober.BinaryTrackReader
import com.example.wiprober.EkahauFloorInput
import com.example.wiprober.EkahauReportBuilder
import com.example.wiprober.EsxReportValidator
import com.example.wiprober.EsxWifiAdapterInformation
import com.example.wiprober.FloorScalePolicy
import com.example.wiprober.MapInfo
import com.example.wiprober.ScanPoint
import com.example.wiprober.WifiNetworkInfo
import com.example.wiprober.data.db.FloorSurvey
import com.example.wiprober.data.db.SiteProject
import com.example.wiprober.engine.bus.EngineId
import com.example.wiprober.engine.mapper.PhotoScaleMath
import com.example.wiprober.mapper.engine.CellObservation
import com.example.wiprober.mapper.engine.CellTech
import com.example.wiprober.mapper.engine.FloorExportSlice
import com.example.wiprober.mapper.engine.MultiFloorProjectZipInput
import com.example.wiprober.mapper.engine.MultiFloorZipBundler
import com.example.wiprober.mapper.engine.RadioPermissionStatus
import com.example.wiprober.mapper.engine.RfBand
import com.example.wiprober.mapper.engine.RfSample
import com.example.wiprober.mapper.engine.SessionSampleRecord
import com.example.wiprober.mapper.engine.StructuredReportExporter
import com.example.wiprober.mapper.engine.StructuredReportInput
import com.example.wiprober.mapper.engine.WifiObservation
import java.nio.file.Files
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure-JVM contract tests for M6 `:engines:engine-export` codecs, scale policy, and offline exporters. */
class ExportEngineContractTest {

    @Test
    fun engineIdMatchesCanonicalM6Key() {
        assertEquals("m6-engine-export", EngineId.M6_EXPORT.key)
    }

    @Test
    fun binaryTrackSerializerAndReader_roundTripHeader0201BigEndian() {
        val net = WifiNetworkInfo(
            ssid = "CorpWiFi",
            bssid = "AA:BB:CC:DD:EE:01",
            level = -52,
            frequency = 5180,
            security = "[WPA2-PSK-CCMP]",
            technologies = listOf("802.11ax"),
            informationElements = ""
        )
        val bytes = BinaryDataSerializer.serialize(
            listOf(
                BinaryDataSerializer.MeasurementEntry(150, 0, net),
                BinaryDataSerializer.MeasurementEntry(300, 0, net.copy(level = -58))
            )
        )
        assertEquals(0x02.toByte(), bytes[0])
        assertEquals(0x01.toByte(), bytes[1])
        val parsed = BinaryTrackReader.readStrict(bytes)
        assertEquals(2, parsed.size)
        assertEquals(150, parsed[0].timestamp)
        assertEquals(-52, parsed[0].level)
        assertEquals(5180, parsed[0].frequency)
        assertEquals(300, parsed[1].timestamp)
        assertEquals(-58, parsed[1].level)
    }

    @Test
    fun ekahauReportBuilderAndValidator_produceValidUuidCrossRefs() {
        val net = WifiNetworkInfo("SiteNet", "00:11:22:33:44:55", -60, 2412, "[WPA2-PSK-CCMP]", listOf("802.11n"), "")
        val report = EkahauReportBuilder().build(
            projectName = "TestProject",
            floors = listOf(
                EkahauFloorInput(
                    name = "Ground",
                    mapInfo = MapInfo("floor.png", 800, 600),
                    metersPerUnit = 0.025,
                    scanPoints = listOf(ScanPoint(timestamp = 1_000L, x = 100f, y = 200f, wifiNetworks = listOf(net))),
                    continuousSessions = emptyList(),
                    notes = emptyList()
                )
            )
        )
        EsxReportValidator.validate(report, EsxWifiAdapterInformation(name = "PingLynx Test"))
        assertEquals(1, report.floorPlans.floorPlans.size)
        assertEquals(1, report.binaryData.size)
    }

    @Test
    fun floorScalePolicy_treatsNullAsUncalibratedAnd0025AsConfirmed() {
        assertFalse(FloorScalePolicy.isConfirmed(null))
        assertFalse(FloorScalePolicy.isConfirmed(0.0))
        assertFalse(FloorScalePolicy.isConfirmed(Double.NaN))
        assertTrue(FloorScalePolicy.isConfirmed(0.025))
        assertEquals(0.025, FloorScalePolicy.forExport(null), 1e-12)
        assertEquals(0.05, FloorScalePolicy.forExport(0.05), 1e-12)
    }

    @Test
    fun structuredReportAndMultiFloorZipBundler_exportOfflineAndSanitizePaths() = runBlocking {
        val sample = SessionSampleRecord(
            seq = 1L, localX = 0.0, localY = 0.0, headingRad = 0.0,
            sample = RfSample(
                timestampMs = 1_000L, elapsedRealtimeMs = 1_000L,
                wifi = listOf(WifiObservation("AA:BB:CC:DD:EE:01", "HQ", -55, 5180, RfBand.GHZ_5, 80, 433, true, security = "[WPA2-PSK-CCMP]")),
                cells = listOf(CellObservation(CellTech.LTE_4G, -90, -10, 8, -85, 100L, 12, "Proximus", true, 1_000L)),
                permissionStatus = RadioPermissionStatus(true, true, true, emptySet())
            )
        )
        val input = StructuredReportInput("sess-1", listOf(sample))
        val structured = StructuredReportExporter().export(input)
        assertTrue(structured.json.contains("\"schemaVersion\": \"2.0\""))
        assertTrue(structured.markdown.contains("# PingLynx RF Audit Report"))

        val tmp = Files.createTempDirectory("pinglynx-m6-zip-test").toFile()
        try {
            val proj = SiteProject(id = 1L, client = "ACME", siteName = "HQ")
            val floor = FloorSurvey(id = 10L, projectId = 1L, floorName = "Floor 1", levelIndex = 0)
            val res = MultiFloorZipBundler(ioDispatcher = Dispatchers.Unconfined).exportToLocalDir(
                tmp,
                MultiFloorProjectZipInput(proj, listOf(FloorExportSlice(floor = floor, reportInput = input)), generatedAtMs = 1_700_000_000_000L)
            )
            assertTrue(res.localFile?.isFile == true && res.sizeBytes > 0L)
            assertEquals("floors/00_Floor_1/survey.json", MultiFloorZipBundler.sanitizeZipPath("../../floors/00_Floor_1/survey.json"))
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun photoScaleMath_enforcesMaxDimension1280() {
        val (w, h) = PhotoScaleMath.computeTargetSize(4000, 3000)
        assertEquals(1280, w)
        assertEquals(960, h)
    }
}
