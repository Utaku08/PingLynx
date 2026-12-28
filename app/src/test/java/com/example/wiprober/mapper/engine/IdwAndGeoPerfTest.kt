package com.example.wiprober.mapper.engine

import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.hypot
import kotlin.system.measureNanoTime

class IdwAndGeoPerfTest {
    private val idw = IdwHeatmapEngine(computeDispatcher = Dispatchers.Unconfined)
    private val locator = ApLocatorEngine(computeDispatcher = Dispatchers.Unconfined)

    @Test
    fun idwHandles2000SamplesUnder50MsOnJvm() {
        val samples = ArrayList<HeatmapSample>(2_000)
        // Deterministic 50x40 grid (2,000 samples) spanning a 50x40 m floor.
        for (i in 0 until 2_000) {
            val x = (i % 50) + 0.5
            val y = (i / 50) + 0.5
            val rssi = -48.0 - ((i % 17) * 2.2)
            samples.add(HeatmapSample(x, y, rssi))
        }
        val cfg = IdwConfig(
            cellSize = 1.0,
            power = 2.0,
            maxRadius = 6.0,
            deadzoneThresholdDbm = -75.0
        )
        val bounds = HeatmapBounds(0.0, 0.0, 50.0, 40.0)

        // Warmup JIT once so the timed pass reflects steady-state runtime.
        idw.computeSync(samples, cfg, bounds)

        var grid: HeatmapGrid? = null
        val elapsedNs = measureNanoTime {
            grid = idw.computeSync(samples, cfg, bounds)
        }
        val elapsedMs = elapsedNs / 1_000_000.0
        val result = requireNotNull(grid)
        assertEquals(50, result.cols)
        assertEquals(40, result.rows)
        assertTrue("Expected 2,000-sample IDW < 50 ms, actual=${elapsedMs} ms", elapsedMs < 50.0)
    }

    @Test
    fun idwAccuratelyFlagsDeadzoneClustersBelowMinus75Dbm() {
        val samples = listOf(
            // Healthy zone
            HeatmapSample(1.5, 1.5, -55.0),
            HeatmapSample(2.5, 1.5, -58.0),
            // Critical contiguous cluster (2x2 cells around (6.0, 6.0))
            HeatmapSample(5.5, 5.5, -88.0),
            HeatmapSample(6.5, 5.5, -87.0),
            HeatmapSample(5.5, 6.5, -86.0),
            HeatmapSample(6.5, 6.5, -89.0),
            // Moderate isolated cell
            HeatmapSample(12.5, 2.5, -77.5)
        )
        val grid = idw.computeSync(
            samples = samples,
            config = IdwConfig(cellSize = 1.0, maxRadius = 0.6, deadzoneThresholdDbm = -75.0),
            bounds = HeatmapBounds(0.0, 0.0, 15.0, 10.0)
        )

        assertEquals(2, grid.deadzones.size)
        val critical = grid.deadzones[0]
        assertEquals(DeadzoneSeverity.CRITICAL, critical.severity)
        assertEquals(4, critical.cellCount)
        assertEquals(4.0, critical.areaSqUnits, 1e-6)
        assertEquals(6.0, critical.centroidX, 1e-6)
        assertEquals(6.0, critical.centroidY, 1e-6)
        assertEquals(-89.0, critical.minRssiDbm, 1e-6)
        assertEquals(-87.5, critical.meanRssiDbm, 1e-6)

        val moderate = grid.deadzones[1]
        assertEquals(DeadzoneSeverity.MODERATE, moderate.severity)
        assertEquals(1, moderate.cellCount)
        assertEquals(12.5, moderate.centroidX, 1e-6)
        assertEquals(2.5, moderate.centroidY, 1e-6)
    }

    @Test
    fun geoAffineAndApLocatorAchieveSubHalfMeterRoundTripPrecision() {
        val anchors = listOf(
            GeoAnchor(0.0, 0.0, 48.856600, 2.352200),
            GeoAnchor(60.0, 0.0, 48.856600, 2.353020),
            GeoAnchor(0.0, 40.0, 48.856960, 2.352200),
            GeoAnchor(60.0, 40.0, 48.856960, 2.353020)
        )
        val fitResult = GeoAffineTransform.fitValidated(anchors, maxRmseMeters = 0.5)
        assertTrue("Expected valid fit under 0.5 m RMSE", fitResult.isSuccess)
        val tx = fitResult.getOrThrow()
        assertTrue("Expected RMSE < 0.5 m, got ${tx.rmseMeters}", tx.rmseMeters < 0.5)

        val samples = listOf(
            PositionedWifiSample(10.0, 12.0, WifiObservation("AA:BB:CC:DD:EE:01", "WH-A", -52, 5180, RfBand.GHZ_5, 80, null)),
            PositionedWifiSample(12.0, 12.0, WifiObservation("AA:BB:CC:DD:EE:01", "WH-A", -42, 5180, RfBand.GHZ_5, 80, null)),
            PositionedWifiSample(35.0, 12.0, WifiObservation("AA:BB:CC:DD:EE:02", "WH-B", -45, 5240, RfBand.GHZ_5, 80, null))
        )
        val settings = MapperSettings(pathLossExponentN = 2.8, referenceTxPowerDbm = -40.0)
        val report = locator.locateAll(samples, emptyList(), settings, tx)
        assertEquals(2, report.aps.size)

        for (ap in report.aps) {
            val geo = requireNotNull(ap.geoPoint)
            val roundTrip = tx.geoToLocal(geo)
            val errM = hypot(roundTrip.x - ap.localX, roundTrip.y - ap.localY)
            assertTrue("AP ${ap.bssid} round-trip error ${errM}m >= 0.5m", errM < 0.5)
        }

        // Verify inter-AP spacing summary populated (~23.18 m apart on 5 GHz).
        assertEquals(1, report.spacing.pairs.size)
        val spacing = requireNotNull(report.spacing.minSpacingMeters)
        assertEquals(35.0 - (10.0 + 12.0 * 10.0) / 11.0, spacing, 0.01)
    }
}
