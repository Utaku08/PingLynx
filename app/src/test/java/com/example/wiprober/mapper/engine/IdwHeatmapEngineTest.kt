package com.example.wiprober.mapper.engine

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class IdwHeatmapEngineTest {
    private val engine = IdwHeatmapEngine(computeDispatcher = Dispatchers.Unconfined)

    @Test
    fun exactSampleCoincidenceAndInverseSquareMidpointAndClamping() {
        val samples = listOf(
            HeatmapSample(0.5, 0.5, -20.0), // clamped to -35.0
            HeatmapSample(2.5, 0.5, -100.0) // clamped to -90.0
        )
        val grid = engine.computeSync(
            samples = samples,
            config = IdwConfig(cellSize = 1.0, power = 2.0, minDbm = -90.0, maxDbm = -35.0),
            bounds = HeatmapBounds(0.0, 0.0, 3.0, 1.0)
        )

        assertEquals(3, grid.cols)
        assertEquals(1, grid.rows)
        assertEquals(-35.0, grid.rssiAt(0, 0), 1e-6)
        assertEquals(1.0f, grid.normalizedAt(0, 0), 1e-5f)
        // Midpoint at x=1.5 is equidistant from both samples -> mean (-20 + -100)/2 = -60 dBm.
        assertEquals(-60.0, grid.rssiAt(1, 0), 1e-6)
        assertEquals(((-60.0 - (-90.0)) / 55.0).toFloat(), grid.normalizedAt(1, 0), 1e-5f)
        assertEquals(-90.0, grid.rssiAt(2, 0), 1e-6)
        assertEquals(0.0f, grid.normalizedAt(2, 0), 1e-5f)
    }

    @Test
    fun detectsDisjointDeadzoneClustersWithCentroidsAndSeverity() {
        val samples = listOf(
            HeatmapSample(0.5, 0.5, -88.0), // CRITICAL
            HeatmapSample(2.5, 0.5, -50.0), // Healthy barrier >= -75 dBm
            HeatmapSample(4.5, 0.5, -82.0)  // SEVERE
        )
        val grid = engine.computeSync(
            samples = samples,
            config = IdwConfig(cellSize = 1.0, deadzoneThresholdDbm = -75.0, maxRadius = 0.6),
            bounds = HeatmapBounds(0.0, 0.0, 5.0, 1.0)
        )

        assertEquals(2, grid.deadzones.size)
        val critical = grid.deadzones[0]
        val severe = grid.deadzones[1]
        assertEquals(DeadzoneSeverity.CRITICAL, critical.severity)
        assertEquals(0.5, critical.centroidX, 1e-6)
        assertEquals(0.5, critical.centroidY, 1e-6)
        assertEquals(1, critical.cellCount)
        assertEquals(-88.0, critical.minRssiDbm, 1e-6)

        assertEquals(DeadzoneSeverity.SEVERE, severe.severity)
        assertEquals(4.5, severe.centroidX, 1e-6)
        assertEquals(0.5, severe.centroidY, 1e-6)
        assertEquals(1, severe.cellCount)
    }

    @Test
    fun moderateDeadzoneClassificationAndHealthyCellsExcluded() {
        val grid = engine.computeSync(
            samples = listOf(
                HeatmapSample(0.5, 0.5, -77.0),
                HeatmapSample(1.5, 0.5, -75.0)
            ),
            config = IdwConfig(cellSize = 1.0, deadzoneThresholdDbm = -75.0, maxRadius = 0.5),
            bounds = HeatmapBounds(0.0, 0.0, 2.0, 1.0)
        )

        assertEquals(1, grid.deadzones.size)
        assertEquals(DeadzoneSeverity.MODERATE, grid.deadzones[0].severity)
        assertEquals(1, grid.deadzones[0].cellCount)
    }

    @Test
    fun emptyAndNonFiniteSamplesReturnEmptyGrid() {
        val grid = engine.computeSync(
            samples = listOf(
                HeatmapSample(Double.NaN, 1.0, -60.0),
                HeatmapSample(1.0, Double.POSITIVE_INFINITY, -60.0)
            )
        )
        assertEquals(0, grid.cols)
        assertEquals(0, grid.rows)
        assertTrue(grid.rssiDbm.isEmpty())
        assertTrue(grid.normalized.isEmpty())
        assertTrue(grid.deadzones.isEmpty())
    }

    @Test
    fun maxRadiusLeavesOutOfRangeCellsNaNAndSuspendMatchesSync() = runBlocking {
        val samples = listOf(HeatmapSample(0.5, 0.5, -60.0))
        val config = IdwConfig(cellSize = 1.0, maxRadius = 0.6)
        val bounds = HeatmapBounds(0.0, 0.0, 3.0, 1.0)
        val syncGrid = engine.computeSync(samples, config, bounds)
        val asyncGrid = engine.compute(samples, config, bounds)

        assertEquals(-60.0, syncGrid.rssiAt(0, 0), 1e-6)
        assertTrue(syncGrid.rssiAt(2, 0).isNaN())
        assertTrue(syncGrid.normalizedAt(2, 0).isNaN())
        assertEquals(syncGrid.cols, asyncGrid.cols)
        assertEquals(syncGrid.rows, asyncGrid.rows)
        assertEquals(syncGrid.deadzones, asyncGrid.deadzones)
        assertEquals(syncGrid.rssiAt(0, 0), asyncGrid.rssiAt(0, 0), 1e-6)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsExcessiveGridSize() {
        engine.computeSync(
            samples = listOf(HeatmapSample(0.0, 0.0, -60.0), HeatmapSample(100.0, 100.0, -70.0)),
            config = IdwConfig(cellSize = 1.0, maxGridCells = 100)
        )
    }
}
