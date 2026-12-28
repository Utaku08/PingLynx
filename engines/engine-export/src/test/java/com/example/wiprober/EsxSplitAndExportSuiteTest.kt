package com.example.wiprober

import com.example.wiprober.data.db.FloorSurvey
import com.example.wiprober.data.db.SiteProject
import com.example.wiprober.engine.export.AuditPdfInput
import com.example.wiprober.engine.export.AuditPdfSummaryCalculator
import com.example.wiprober.engine.predictive.ApCatalog
import com.example.wiprober.engine.predictive.PlacedAp
import com.example.wiprober.mapper.engine.CellObservation
import com.example.wiprober.mapper.engine.CellTech
import com.example.wiprober.mapper.engine.ExportFormat
import com.example.wiprober.mapper.engine.FloorExportSlice
import com.example.wiprober.mapper.engine.HeatmapGrid
import com.example.wiprober.mapper.engine.InteractiveMapExporter
import com.example.wiprober.mapper.engine.MapExportInput
import com.example.wiprober.mapper.engine.MapperSettings
import com.example.wiprober.mapper.engine.MultiFloorProjectZipInput
import com.example.wiprober.mapper.engine.MultiFloorZipBundler
import com.example.wiprober.mapper.engine.RadioPermissionStatus
import com.example.wiprober.mapper.engine.RfBand
import com.example.wiprober.mapper.engine.RfSample
import com.example.wiprober.mapper.engine.SessionSampleRecord
import com.example.wiprober.mapper.engine.StorageExportManager
import com.example.wiprober.mapper.engine.StructuredReportExporter
import com.example.wiprober.mapper.engine.StructuredReportInput
import com.example.wiprober.mapper.engine.WifiObservation
import com.google.gson.GsonBuilder
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure-JVM M6 suite: split ESX stores, immutable overlay SHA-256 preservation, and offline exporters. */
class EsxSplitAndExportSuiteTest {

    private val gson = GsonBuilder().setPrettyPrinting().create()

    @Test
    fun esxWorkspaceSupport_migratesV1AndV2ManifestsAndRejectsPathTraversal() {
        val root = Files.createTempDirectory("pinglynx-m6-manifest").toFile()
        try {
            val floorManager = EsxFloorManager(gson, { UUID.randomUUID().toString() }, unusedTrackStore())
            val projV1 = File(root, "proj_v1").apply { mkdirs() }
            File(projV1, "map/floor.png").apply { parentFile?.mkdirs(); writeBytes(byteArrayOf(1, 2, 3)) }
            File(projV1, "survey.json").writeText("{}")
            val v1 = LegacyProjectManifest(
                id = "proj_v1", title = "Legacy", floorName = "Ground",
                mapFileName = "floor.png", mapRelativePath = "map/floor.png",
                mapWidth = 800, mapHeight = 600, sourceType = ProjectSourceType.NEW,
                createdAt = 1L, updatedAt = 2L, lastOpenedAt = 3L
            )
            EsxWorkspaceSupport.writeJsonAtomically(gson, File(projV1, EsxWorkspaceSupport.MANIFEST_FILE), v1) { "t1" }
            val migratedV1 = EsxWorkspaceSupport.readManifest(projV1, gson, floorManager) { UUID.randomUUID().toString() }
            assertEquals(EsxWorkspaceSupport.PROJECT_SCHEMA_VERSION, migratedV1.schemaVersion)
            assertEquals(1, migratedV1.floors.size)
            assertTrue(runCatching { UUID.fromString(migratedV1.floors.single().esxFloorPlanId) }.isSuccess)

            val projV2 = File(root, "proj_v2").apply { mkdirs() }
            File(projV2, "map/f1.png").apply { parentFile?.mkdirs(); writeBytes(byteArrayOf(1, 2, 3)) }
            File(projV2, "survey.json").writeText("{}")
            val v2 = SchemaTwoProjectManifest(
                id = "proj_v2", title = "V2 Site", sourceType = ProjectSourceType.NEW, activeFloorId = "floor-1",
                floors = listOf(SchemaTwoFloorManifest("floor-1", "F1", "f1.png", "map/f1.png", "survey.json", 640, 480)),
                createdAt = 1L, updatedAt = 2L, lastOpenedAt = 3L
            )
            EsxWorkspaceSupport.writeJsonAtomically(gson, File(projV2, EsxWorkspaceSupport.MANIFEST_FILE), v2) { "t2" }
            val migratedV2 = EsxWorkspaceSupport.readManifest(projV2, gson, floorManager) { UUID.randomUUID().toString() }
            assertEquals(EsxWorkspaceSupport.PROJECT_SCHEMA_VERSION, migratedV2.schemaVersion)
            assertEquals("floor-1", migratedV2.activeFloorId)

            assertTrue(runCatching { EsxWorkspaceSupport.resolveProjectFile(projV1, "../escape.txt") }.isFailure)
            assertEquals("A_B_C", EsxWorkspaceSupport.sanitizeDisplayName("A/B:C", "fallback"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun esxFloorManager_checksScalePreflightIdsAndMimeExtensions() {
        val fm = EsxFloorManager(gson, { UUID.randomUUID().toString() }, unusedTrackStore())
        val validUuid = UUID.randomUUID().toString()
        assertEquals(validUuid, fm.repairLocalEsxId("scope", validUuid))
        val repaired = fm.repairLocalEsxId("scope", "not-a-uuid")
        assertTrue(runCatching { UUID.fromString(repaired) }.isSuccess)
        assertEquals(repaired, fm.repairLocalEsxId("scope", "not-a-uuid"))

        assertEquals("png", fm.extensionForMime("image/png"))
        assertEquals("jpg", fm.extensionForMime("image/jpeg"))
        assertEquals("floor.png", fm.ensureExtension("floor", "png"))
        assertEquals("floor.png", fm.ensureExtension("floor.png", "png"))

        val dummyMap = File("f1.png")
        val fCal = FloorExportSnapshot(
            "f1", "Floor 1", dummyMap, UUID.randomUUID().toString(), UUID.randomUUID().toString(),
            importedFromSource = false, sourceMetersPerUnit = null,
            survey = ProjectSnapshot(MapInfo("f1.png", 100, 100), 0.025, emptyList(), emptyList(), emptyList())
        )
        val fUncal = FloorExportSnapshot(
            "f2", "Floor 2", dummyMap, UUID.randomUUID().toString(), UUID.randomUUID().toString(),
            importedFromSource = false, sourceMetersPerUnit = null,
            survey = ProjectSnapshot(MapInfo("f2.png", 100, 100), null, emptyList(), emptyList(), emptyList())
        )
        val snap = ProjectExportSnapshot("p1", "Site", null, listOf(fCal, fUncal))
        assertEquals(listOf("f2"), fm.checkScalePreflight(snap).map { it.id })
    }

    @Test
    fun esxArchiveOverlayWriter_preservesUntouchedFixtureEntriesByteForByte() {
        val tmp = Files.createTempDirectory("pinglynx-m6-overlay").toFile()
        try {
            val baseFile = File(tmp, "base.esx")
            val outFile = File(tmp, "out.esx")
            val fpId = UUID.randomUUID().toString()
            val imgId = UUID.randomUUID().toString()
            val opaqueTrack = byteArrayOf(0x02, 0x01, 0x00, 0x09, 0x7F, 0x55)
            val opaqueSpectrum = byteArrayOf(0x53, 0x50, 0x45, 0x43, 0x01, 0x02)
            val unknownEntry = byteArrayOf(0x13, 0x37, 0x42, 0x00)
            val origHashes = linkedMapOf<String, String>()

            ZipOutputStream(baseFile.outputStream()).use { zip ->
                val entries = mapOf(
                    "project.json" to """{"project":{"id":"${UUID.randomUUID()}","name":"Fixture","schemaVersion":"1.8.0"}}""".toByteArray(),
                    "floorPlans.json" to """{"floorPlans":[{"id":"$fpId","name":"Ground","imageId":"$imgId","width":800,"height":600,"metersPerUnit":0.025}]}""".toByteArray(),
                    "surveys.json" to """{"surveys":[]}""".toByteArray(),
                    "surveyLookups.json" to """{"surveyLookups":[]}""".toByteArray(),
                    "accessPoints.json" to """{"accessPoints":[]}""".toByteArray(),
                    "accessPointMeasurements.json" to """{"accessPointMeasurements":[]}""".toByteArray(),
                    "measuredRadios.json" to """{"measuredRadios":[]}""".toByteArray(),
                    "track-opaque.bin" to opaqueTrack,
                    "spectrum-opaque.bin" to opaqueSpectrum,
                    "future/entity.bin" to unknownEntry
                )
                for ((name, bytes) in entries) {
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(bytes)
                    zip.closeEntry()
                    origHashes[name] = sha256(bytes)
                }
            }

            val compat = EsxArchiveReader(baseFile).use(EsxArchiveReader::compatibilityInventory)
            assertEquals("1.8.0", compat.projectSchemaVersion)

            val mapFile = File(tmp, "ground.png").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            val localPoint = ScanPoint(
                timestamp = 5_000L, x = 120f, y = 240f,
                wifiNetworks = listOf(WifiNetworkInfo("Corp", "AA:BB:CC:DD:EE:11", -58, 5180, "[WPA2-PSK-CCMP]", listOf("802.11ax"), ""))
            )
            val snap = ProjectExportSnapshot(
                id = "p-fixture",
                title = "Fixture",
                sourceArchive = baseFile,
                floors = listOf(
                    FloorExportSnapshot(
                        id = "f-1",
                        name = "Ground",
                        mapFile = mapFile,
                        esxFloorPlanId = fpId,
                        esxImageId = imgId,
                        importedFromSource = true,
                        sourceMetersPerUnit = 0.025,
                        survey = ProjectSnapshot(MapInfo("ground.png", 800, 600), 0.025, listOf(localPoint), emptyList(), emptyList())
                    )
                ),
                sourceCompatibility = compat
            )
            val addition = EkahauReportBuilder().build(
                projectName = "Fixture",
                floors = listOf(
                    EkahauFloorInput(
                        name = "Ground",
                        mapInfo = MapInfo("ground.png", 800, 600),
                        metersPerUnit = 0.025,
                        scanPoints = listOf(localPoint),
                        continuousSessions = emptyList(),
                        notes = emptyList(),
                        floorPlanId = fpId,
                        imageId = imgId
                    )
                )
            )
            val adapter = EsxWifiAdapterInformation(
                id = WIFI_ADAPTER_ID,
                name = "Test Adapter"
            )
            EsxArchiveOverlayWriter(gson).write(
                sourceArchive = baseFile,
                destinationArchive = outFile,
                snapshot = snap,
                report = addition,
                adapterInformation = adapter,
                additionalPayloads = emptyMap()
            )

            ZipFile(outFile).use { zip ->
                for (name in listOf("project.json", "floorPlans.json", "track-opaque.bin", "spectrum-opaque.bin", "future/entity.bin")) {
                    val entry = zip.getEntry(name)
                    assertNotNull("Missing preserved entry $name", entry)
                    val outBytes = zip.getInputStream(entry).readBytes()
                    assertEquals("Untouched entry changed: $name", origHashes[name], sha256(outBytes))
                }
            }
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun offlineExporters_generateJsonMdHtmlGeoJsonPdfSummaryAndMultiFloorZip() = runBlocking {
        val sample = SessionSampleRecord(
            seq = 1L, localX = 1.0, localY = 2.0, headingRad = 0.0,
            sample = RfSample(
                timestampMs = 10_000L, elapsedRealtimeMs = 10_000L,
                wifi = listOf(WifiObservation("AA:BB:CC:DD:EE:01", "HQ</script>", -55, 5180, RfBand.GHZ_5, 80, 433, true, security = "[WPA2-PSK-CCMP]")),
                cells = listOf(CellObservation(CellTech.LTE_4G, -90, -10, 8, -85, 100L, 12, "Proximus", true, 10_000L)),
                permissionStatus = RadioPermissionStatus(true, true, true, emptySet())
            )
        )
        val settings = MapperSettings(enabledExportFormats = setOf(ExportFormat.JSON, ExportFormat.MARKDOWN, ExportFormat.GEOJSON, ExportFormat.HTML))
        val reportInput = StructuredReportInput("sess-m6", listOf(sample), settings = settings, generatedAtMs = 1_700_000_000_000L)
        val structured = StructuredReportExporter().export(reportInput)
        assertTrue(structured.json.contains("\"schemaVersion\": \"2.0\""))
        assertTrue(structured.markdown.contains("# PingLynx RF Audit Report"))

        val template = "<!doctype html><script>window.DATA=${InteractiveMapExporter.DATA_PLACEHOLDER};</script>"
        val mapRes = InteractiveMapExporter().export(MapExportInput("sess-m6", listOf(sample), settings = settings), template)
        assertTrue(mapRes.geoJson.contains("\"FeatureCollection\""))
        assertFalse("XSS script closing tag must be escaped", mapRes.html.contains("HQ</script>"))
        assertTrue(mapRes.html.contains("HQ<\\/script>"))

        val grid = HeatmapGrid(2, 1, 1.0, 0.0, 0.0, floatArrayOf(-60f, -72f), floatArrayOf(0.5f, 0.2f), emptyList())
        val base = HeatmapGrid(2, 1, 1.0, 0.0, 0.0, floatArrayOf(-68f, -70f), floatArrayOf(0.3f, 0.25f), emptyList())
        val delta = HeatmapGrid(2, 1, 1.0, 0.0, 0.0, floatArrayOf(8f, -2f), floatArrayOf(0.8f, 0.4f), emptyList())
        val kpis = AuditPdfSummaryCalculator.compute(
            AuditPdfInput("HQ", "ACME", "F1", "sess-m6", heatmapGrid = grid, baselineGrid = base, deltaGrid = delta, placedVirtualAps = listOf(PlacedAp("ap1", ApCatalog.U7_LR, 2f, 2f))),
            grid, delta
        )
        assertEquals(50.0, kpis.coveragePctAtThreshold, 0.01)
        assertEquals(0.0, kpis.baselineCoveragePct ?: -1.0, 0.01)
        assertEquals(3.0, kpis.deltaMeanDb ?: -99.0, 0.01)
        assertEquals(50.0, kpis.deltaImprovedPct ?: -1.0, 0.01)
        assertEquals(50.0, kpis.deltaDegradedPct ?: -1.0, 0.01)
        assertNotNull(kpis.poePlan)

        val tmp = Files.createTempDirectory("pinglynx-m6-bundle").toFile()
        try {
            val bundle = StorageExportManager(ioDispatcher = Dispatchers.Unconfined).exportToLocalDirectory(tmp, reportInput, template)
            assertTrue(bundle.artifacts.any { it.fileName.endsWith(".json") })
            assertTrue(bundle.artifacts.any { it.fileName.endsWith(".md") })
            assertTrue(bundle.artifacts.any { it.fileName.endsWith(".geojson") })
            assertTrue(bundle.artifacts.any { it.fileName.endsWith(".html") })

            val zipRes = MultiFloorZipBundler(ioDispatcher = Dispatchers.Unconfined).exportToLocalDir(
                tmp,
                MultiFloorProjectZipInput(
                    SiteProject(id = 1L, client = "ACME", siteName = "HQ"),
                    listOf(FloorExportSlice(FloorSurvey(id = 1L, projectId = 1L, floorName = "Floor 1", levelIndex = 0), reportInput)),
                    generatedAtMs = 1_700_000_000_000L
                )
            )
            assertTrue(zipRes.localFile?.isFile == true && zipRes.sizeBytes > 0L)
            ZipFile(zipRes.localFile).use { zf ->
                assertNotNull(zf.getEntry("project-manifest.json"))
                assertNotNull(zf.getEntry("floors/00_Floor_1/survey.json"))
                assertNotNull(zf.getEntry("floors/00_Floor_1/report.md"))
                assertNotNull(zf.getEntry("floors/00_Floor_1/map.geojson"))
            }
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun binaryTrackValidation_rejectsNegativeTimestampAndOutOfRangeRssi() {
        val okNet = WifiNetworkInfo("Site", "00:11:22:33:44:55", -60, 2412, "[WPA2-PSK-CCMP]", listOf("802.11n"), "")
        val bytes = BinaryDataSerializer.serialize(listOf(BinaryDataSerializer.MeasurementEntry(100, 0, okNet)))
        assertEquals(1, BinaryTrackReader.readStrict(bytes).size)
        assertTrue(runCatching { BinaryDataSerializer.serialize(listOf(BinaryDataSerializer.MeasurementEntry(-1, 0, okNet))) }.isFailure)
        assertTrue(runCatching { BinaryDataSerializer.serialize(listOf(BinaryDataSerializer.MeasurementEntry(0, 0, okNet.copy(level = -200)))) }.isFailure)
    }

    private fun unusedTrackStore(): EsxSurveyTrackStore {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val field = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }
        val unsafe = field.get(null)
        val alloc = unsafeClass.getMethod("allocateInstance", Class::class.java)
        val ctx = alloc.invoke(unsafe, android.content.ContextWrapper::class.java) as android.content.Context
        return EsxSurveyTrackStore(ctx, gson) { UUID.randomUUID().toString() }
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
