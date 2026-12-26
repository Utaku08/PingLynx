package com.example.wiprober.mapper.engine

import com.example.wiprober.engine.mapper.ApOnStickMerger
import com.example.wiprober.engine.mapper.ApOnStickSurvey
import com.example.wiprober.engine.mapper.PhotoScaleMath
import com.example.wiprober.engine.roaming.ActiveWifiLink
import com.example.wiprober.engine.roaming.GeoPositionSnapshot
import com.example.wiprober.engine.roaming.RawIe
import com.example.wiprober.engine.roaming.RoamEventKind
import com.example.wiprober.engine.roaming.RoamingCapabilities
import com.example.wiprober.engine.roaming.RoamingStressEngine
import com.example.wiprober.engine.roaming.RoamingStressMath
import com.google.gson.Gson
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.ArrayDeque

/** Deterministic Phase 6 unit tests covering IDW mask/delta, AP-on-a-Stick, Roaming MOS, Undo/Resume, and Settings. */
class Phase6SurveyProTest {

    private val idw = IdwHeatmapEngine(computeDispatcher = Dispatchers.Unconfined)

    @Test
    fun idwStrictRadiusMaskLeavesFarCellsNaNAndNoHallucinatedDeadzones() {
        val samples = listOf(HeatmapSample(0.5, 0.5, -55.0))
        val cfg = IdwConfig(cellSize = 1.0, maxRadius = null, maxInterpolationRadiusM = 2.0, deadzoneThresholdDbm = -75.0)
        val grid = idw.computeSync(samples, cfg, HeatmapBounds(0.0, 0.0, 10.0, 1.0))

        assertEquals(-55.0, grid.rssiAt(0, 0), 1e-4)
        assertTrue(grid.rssiAt(1, 0).isFinite())
        // Cells >= 2.0 m away must remain strictly NaN so deadzones are never hallucinated.
        assertTrue(grid.rssiAt(4, 0).isNaN())
        assertTrue(grid.normalizedAt(9, 0).isNaN())
        assertTrue(grid.deadzones.isEmpty())
    }

    @Test
    fun computeDeltaGridReturnsExactGainLossAndClampsBounds() {
        val bounds = HeatmapBounds(0.0, 0.0, 3.0, 1.0)
        val cfg = IdwConfig(cellSize = 1.0, maxRadius = 0.6)
        val baseline = idw.computeSync(
            listOf(HeatmapSample(0.5, 0.5, -80.0), HeatmapSample(1.5, 0.5, -50.0), HeatmapSample(2.5, 0.5, -85.0)),
            cfg, bounds
        )
        val after = idw.computeSync(
            listOf(HeatmapSample(0.5, 0.5, -62.0), HeatmapSample(1.5, 0.5, -65.0), HeatmapSample(2.5, 0.5, -40.0)),
            cfg, bounds
        )
        val delta = idw.computeDeltaGrid(baseline, after, maxDeltaDb = 30f)

        assertEquals(18.0, delta.rssiAt(0, 0), 1e-4)   // +18 dB gain
        assertEquals(-15.0, delta.rssiAt(1, 0), 1e-4)  // -15 dB loss
        assertEquals(30.0, delta.rssiAt(2, 0), 1e-4)   // +45 clamped to +30 dB
        assertEquals(0.8f, delta.normalizedAt(0, 0), 1e-4f)
        assertEquals(0.25f, delta.normalizedAt(1, 0), 1e-4f)
        assertEquals(1.0f, delta.normalizedAt(2, 0), 1e-4f)
    }

    @Test
    fun apOnStickMergerComputesCompositeMaxRssiAndOverlapCoverage() {
        val merger = ApOnStickMerger(idw, Dispatchers.Unconfined)
        val bounds = HeatmapBounds(0.0, 0.0, 3.0, 1.0)
        val cfg = IdwConfig(cellSize = 1.0, maxRadius = 0.6)
        val ap1 = ApOnStickSurvey("ap-1", "AP1", listOf(
            HeatmapSample(0.5, 0.5, -50.0),
            HeatmapSample(1.5, 0.5, -62.0),
            HeatmapSample(2.5, 0.5, -82.0)
        ))
        val ap2 = ApOnStickSurvey("ap-2", "AP2", listOf(
            HeatmapSample(0.5, 0.5, -78.0),
            HeatmapSample(1.5, 0.5, -60.0),
            HeatmapSample(2.5, 0.5, -52.0)
        ))
        val merged = merger.mergeSync(listOf(ap1, ap2), cfg, coverageThresholdDbm = -67.0, bounds = bounds)

        assertEquals(-50.0, merged.compositeGrid.rssiAt(0, 0), 1e-4)
        assertEquals(-60.0, merged.compositeGrid.rssiAt(1, 0), 1e-4)
        assertEquals(-52.0, merged.compositeGrid.rssiAt(2, 0), 1e-4)
        assertEquals(0, merged.winningApIndex[0])
        assertEquals(1, merged.winningApIndex[1])
        assertEquals(1, merged.winningApIndex[2])
        assertEquals(1, merged.overlapCount[0])
        assertEquals(2, merged.overlapCount[1])
        assertEquals(1, merged.overlapCount[2])
        assertEquals(100.0, merged.coveragePct, 1e-4)
        assertEquals(100.0 / 3.0, merged.overlapCoveragePct, 1e-3)
    }

    @Test
    fun roamingStressEngineComputesEModelMosOutageAnd11rkvFlags() {
        val cleanMos = RoamingStressMath.computeVoipMos(oneWayDelayMs = 15.0, jitterMs = 2.0, packetLossPct = 0.0)
        val degradedMos = RoamingStressMath.computeVoipMos(oneWayDelayMs = 120.0, jitterMs = 25.0, packetLossPct = 8.0)
        assertTrue("Clean MOS should be > 4.0, got $cleanMos", cleanMos > 4.0)
        assertTrue("Degraded MOS should be < clean MOS", degradedMos < cleanMos)

        val caps = RoamingStressMath.decodeCapabilities(listOf(
            RawIe(54, byteArrayOf(1, 2, 3)),               // 802.11r MDE
            RawIe(70, byteArrayOf(0x02, 0, 0, 0, 0)),      // 802.11k RM Caps
            RawIe(127, byteArrayOf(0, 0, 0x08))            // 802.11v BSS Transition
        ))
        assertEquals(RoamingCapabilities(dot11r = true, dot11k = true, dot11v = true), caps)

        val engine = RoamingStressEngine(linkSource = { null })
        val linkA = ActiveWifiLink("AA:BB:CC:00:00:01", "Corp", -62, 5180, caps)
        val linkB = ActiveWifiLink("AA:BB:CC:00:00:02", "Corp", -54, 5220, caps)
        val pos = GeoPositionSnapshot(localX = 12.5, localY = 4.0, lat = 48.85, lon = 2.35)

        engine.recordTick(1_000L, 12.0, linkA, pos)
        engine.recordTick(1_200L, null, linkA, pos)
        engine.recordTick(1_400L, null, linkA, pos)
        val afterRoam = engine.recordTick(1_600L, 14.0, linkB, pos)

        assertEquals(1, afterRoam.events.size)
        val ev = afterRoam.events.first()
        assertEquals(RoamEventKind.HANDOFF, ev.kind)
        assertEquals(400L, ev.outageDurationMs)
        assertEquals(2, ev.droppedPackets)
        assertEquals(12.5, ev.localX, 1e-6)
        assertEquals("AA:BB:CC:00:00:01", ev.fromBssid)
        assertEquals("AA:BB:CC:00:00:02", ev.toBssid)
    }

    @Test
    fun undoAndResumePreserveSampleIntegrityAndPhotoScalingBounds() {
        val samples = ArrayList<HeatmapSample>()
        val undoStack = ArrayDeque<HeatmapSample>()
        fun record(s: HeatmapSample) { samples.add(s); undoStack.addLast(s) }

        record(HeatmapSample(0.5, 0.5, -52.0))
        record(HeatmapSample(1.5, 0.5, -58.0))
        record(HeatmapSample(2.5, 0.5, -88.0)) // bad point to undo
        undoStack.removeLast(); samples.removeAt(samples.lastIndex)
        record(HeatmapSample(2.5, 0.5, -60.0)) // resumed point at same pose

        assertEquals(3, samples.size)
        assertEquals(-60.0, samples.last().rssiDbm, 1e-6)
        val (tw, th) = PhotoScaleMath.computeTargetSize(4000, 3000, maxDim = 1280)
        assertEquals(1280, tw)
        assertEquals(960, th)
        assertFalse(PhotoScaleMath.sanitizeSegment("../evil/site").contains("/"))
    }

    @Test
    fun phase6SettingsSanitizeAndRestoreLegacyJsonWithoutDataLoss() {
        val clamped = MapperSettings(
            idwMaskRadiusM = -5.0,
            roamStressProbeHz = 99,
            roamMosAlertThreshold = 9.0,
            photoMaxWidthPx = 8000,
            photoWebpQuality = 5,
            undoStackMaxSize = 1
        ).sanitized()

        assertEquals(1.0, clamped.idwMaskRadiusM, 1e-6)
        assertEquals(10, clamped.roamStressProbeHz)
        assertEquals(4.5, clamped.roamMosAlertThreshold, 1e-6)
        assertEquals(2560, clamped.photoMaxWidthPx)
        assertEquals(30, clamped.photoWebpQuality)
        assertEquals(8, clamped.undoStackMaxSize)

        // Legacy v1 JSON lacking Phase 6 keys must deserialize with safe defaults.
        val legacyJson = """{"scanIntervalMs":2000,"deadzoneThresholdDbm":-72}"""
        val restored = Gson().fromJson(legacyJson, MapperSettings::class.java).sanitized()
        assertEquals(2000L, restored.scanIntervalMs)
        assertEquals(-72, restored.deadzoneThresholdDbm)
        assertEquals(12.0, restored.idwMaskRadiusM, 1e-6)
        assertEquals(5, restored.roamStressProbeHz)
        assertEquals(1280, restored.photoMaxWidthPx)
        assertEquals(78, restored.photoWebpQuality)
    }
}
