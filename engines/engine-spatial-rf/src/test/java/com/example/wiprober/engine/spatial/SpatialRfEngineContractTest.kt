package com.example.wiprober.engine.spatial

import com.example.wiprober.core.engine.EngineState
import com.example.wiprober.core.result.AppResult
import com.example.wiprober.engine.bus.BusGpsAnchor
import com.example.wiprober.engine.bus.BusPose2D
import com.example.wiprober.engine.bus.BusTrackingSource
import com.example.wiprober.engine.bus.BusTrackingStatus
import com.example.wiprober.engine.bus.BusWifiSnapshot
import com.example.wiprober.engine.bus.DefaultEngineBus
import com.example.wiprober.engine.bus.EngineId
import com.example.wiprober.engine.mapper.ApOnStickMerger
import com.example.wiprober.engine.mapper.ApOnStickSurvey
import com.example.wiprober.mapper.engine.ApLocatorEngine
import com.example.wiprober.mapper.engine.GeoAffineTransform
import com.example.wiprober.mapper.engine.GeoAnchor
import com.example.wiprober.mapper.engine.HeatmapBounds
import com.example.wiprober.mapper.engine.HeatmapSample
import com.example.wiprober.mapper.engine.IdwConfig
import com.example.wiprober.mapper.engine.IdwHeatmapEngine
import com.example.wiprober.mapper.engine.MapperSettings
import com.example.wiprober.mapper.engine.PositionedWifiSample
import com.example.wiprober.mapper.engine.RfBand
import com.example.wiprober.mapper.engine.WifiObservation
import kotlin.math.hypot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure-JVM JUnit4 tests for M4 [DefaultSpatialRfEngine] and spatial kernels. */
class SpatialRfEngineContractTest {

    private fun newEngine(bus: DefaultEngineBus = DefaultEngineBus()): Pair<DefaultEngineBus, DefaultSpatialRfEngine> {
        val idw = IdwHeatmapEngine(Dispatchers.Unconfined)
        val locator = ApLocatorEngine(Dispatchers.Unconfined)
        val merger = ApOnStickMerger(idw, Dispatchers.Unconfined)
        val engine = DefaultSpatialRfEngine(
            engineBus = bus,
            idwEngine = idw,
            apLocator = locator,
            apOnStickMerger = merger,
            computeDispatcher = Dispatchers.Unconfined
        )
        return bus to engine
    }

    @Test
    fun subscribesToEngineBusWifiPoseAndGpsAnchors() = runBlocking {
        val (bus, engine) = newEngine()
        assertEquals(EngineId.M4_SPATIAL_RF.key, engine.id)
        engine.start()
        assertEquals(EngineState.Running, engine.state.value)
        yield()

        // Publish M3 GPS anchors -> GeoAffineTransform fitted automatically.
        bus.publishGpsAnchor(BusGpsAnchor(50.8500, 4.3500, 3.0f, 0.0, 0.0, 1L))
        bus.publishGpsAnchor(BusGpsAnchor(50.8500, 4.3502, 3.0f, 14.0, 0.0, 2L))
        bus.publishGpsAnchor(BusGpsAnchor(50.8502, 4.3500, 3.0f, 0.0, 22.0, 3L))
        yield()
        assertNotNull(engine.geoTransform.value)

        // Publish M3 pose + M1 Wi-Fi snapshot -> live IDW grid + AP barycenter updated.
        bus.publishPose(
            BusPose2D(2.0, 3.0, 0.0, 4, 3.6, BusTrackingSource.NATIVE_VIO, 100L),
            BusTrackingStatus(BusTrackingSource.NATIVE_VIO, true, null, 100L)
        )
        bus.publishWifi(
            BusWifiSnapshot(
                connectedSsid = "CorpWiFi",
                connectedBssid = "AA:BB:CC:DD:EE:01",
                connectedRssiDbm = -58,
                connectedFrequencyMhz = 5180,
                observations = listOf(
                    WifiObservation("AA:BB:CC:DD:EE:01", "CorpWiFi", -58, 5180, RfBand.GHZ_5, null, null, isConnected = true)
                ),
                timestampMs = 100L
            )
        )
        yield()
        assertNotNull(engine.liveGrid.value)
        assertEquals(1, engine.estimatedAps.value.size)
        assertEquals("AA:BB:CC:DD:EE:01", engine.estimatedAps.value.first().bssid)

        engine.stop()
        assertEquals(EngineState.Stopped, engine.state.value)
    }

    @Test
    fun idwMaskRadiusLeavesNanOutsideWalkedCorridorAndComputesDeltaAndDeadzones() = runBlocking {
        val (_, engine) = newEngine()
        val cfg = IdwConfig(cellSize = 1.0, maxInterpolationRadiusM = 5.0, deadzoneThresholdDbm = -75.0)
        val bounds = HeatmapBounds(0.0, 0.0, 30.0, 10.0)
        val baseSamples = listOf(
            HeatmapSample(2.5, 5.5, -55.0),
            HeatmapSample(4.5, 5.5, -82.0)
        )
        val gridA = engine.computeGrid(baseSamples, cfg, bounds)
        // Far corner (29.5, 5.5) is > 25 m from any sample -> strictly NaN.
        assertTrue(gridA.rssiFloatAt(29, 5).isNaN())
        assertTrue(gridA.deadzones.isNotEmpty())

        val afterSamples = listOf(
            HeatmapSample(2.5, 5.5, -50.0),
            HeatmapSample(4.5, 5.5, -64.0)
        )
        val gridB = engine.computeGrid(afterSamples, cfg, bounds)
        val delta = engine.computeDeltaGrid(gridA, gridB, clampDb = 30f)
        assertEquals(5.0f, delta.rssiFloatAt(2, 5), 0.5f)
        assertEquals(18.0f, delta.rssiFloatAt(4, 5), 0.5f)
        assertTrue(delta.rssiFloatAt(29, 5).isNaN())
    }

    @Test
    fun idw2000SamplesComputeWithinBudgetAndMaskOutsideRadius() = runBlocking {
        val (_, engine) = newEngine()
        val samples = List(2_000) { i ->
            val x = (i % 50) * 0.6
            val y = (i / 50) * 0.6
            val rssi = -50.0 - (i % 35)
            HeatmapSample(x, y, rssi)
        }
        val cfg = IdwConfig(cellSize = 1.0, maxInterpolationRadiusM = 6.0, deadzoneThresholdDbm = -75.0)
        val bounds = HeatmapBounds(0.0, 0.0, 60.0, 30.0)
        engine.computeGrid(samples, cfg, bounds) // warm JIT
        val grid = engine.computeGrid(samples, cfg, bounds)
        assertTrue("2,000-sample IDW took ${grid.computeTimeMs}ms", grid.computeTimeMs <= 250f)
        assertTrue("Sampled interior cell must be finite", grid.rssiFloatAt(10, 10).isFinite())
        assertTrue("Far cell outside mask radius must be NaN", grid.rssiFloatAt(55, 25).isNaN())
    }

    @Test
    fun geoAffineRoundTripAccuracyUnderHalfMeter() {
        val anchors = listOf(
            GeoAnchor(0.0, 0.0, 50.85000, 4.35000),
            GeoAnchor(20.0, 0.0, 50.85000, 4.350284),
            GeoAnchor(0.0, 15.0, 50.850135, 4.35000)
        )
        val tx = GeoAffineTransform.fit(anchors)
        assertTrue("RMSE=${tx.rmseMeters}m", tx.rmseMeters < 0.5)
        val testPoints = listOf(0.0 to 0.0, 10.0 to 7.5, 18.0 to 12.0)
        for ((lx, ly) in testPoints) {
            val geo = tx.localToGeo(lx, ly)
            val back = tx.geoToLocal(geo)
            val err = hypot(back.x - lx, back.y - ly)
            assertTrue("Round-trip error=${err}m at ($lx,$ly)", err < 0.5)
        }
    }

    @Test
    fun apLocatorBarycenterWeightsStrongerRssiCloser() {
        val (_, engine) = newEngine()
        val samples = listOf(
            PositionedWifiSample(0.0, 0.0, WifiObservation("AA:BB:CC:DD:EE:10", "Lab", -45, 5180, RfBand.GHZ_5, null, null)),
            PositionedWifiSample(10.0, 0.0, WifiObservation("aa:bb:cc:dd:ee:10", "Lab", -75, 5180, RfBand.GHZ_5, null, null))
        )
        val est = engine.estimateApLocations(samples, MapperSettings())
        assertEquals(1, est.size)
        val ap = est.first()
        assertEquals("AA:BB:CC:DD:EE:10", ap.bssid)
        assertTrue("Stronger -45 dBm sample must dominate barycenter x=${ap.localX}", ap.localX < 0.1)
        assertTrue(ap.estimatedRangeMeters > 0.25)
    }

    @Test
    fun rejectsCollinearGpsAnchorsCleanly() {
        val (_, engine) = newEngine()
        val collinear = listOf(
            GeoAnchor(0.0, 0.0, 50.8500, 4.3500),
            GeoAnchor(5.0, 0.0, 50.8500, 4.3501),
            GeoAnchor(10.0, 0.0, 50.8500, 4.3502)
        )
        val res = engine.fitGeoAffine(collinear, MapperSettings())
        assertTrue(res is AppResult.Failure)
    }

    @Test
    fun apOnStickMergerComputesMaxRssiCompositeAndOverlapPct() = runBlocking {
        val (_, engine) = newEngine()
        val s1 = ApOnStickSurvey("ap1", "North", listOf(HeatmapSample(2.0, 5.0, -55.0), HeatmapSample(8.0, 5.0, -65.0)))
        val s2 = ApOnStickSurvey("ap2", "South", listOf(HeatmapSample(2.0, 5.0, -66.0), HeatmapSample(8.0, 5.0, -54.0)))
        val composite = engine.mergeApOnStick(
            surveys = listOf(s1, s2),
            cfg = IdwConfig(cellSize = 1.0, maxInterpolationRadiusM = 10.0),
            coverageThresholdDbm = -67.0,
            bounds = HeatmapBounds(0.0, 0.0, 10.0, 10.0)
        )
        assertTrue(composite.validCellCount > 0)
        assertTrue(composite.overlapCoveragePct > 0.0)
        assertEquals(2, composite.perApMetrics.size)
    }
}
