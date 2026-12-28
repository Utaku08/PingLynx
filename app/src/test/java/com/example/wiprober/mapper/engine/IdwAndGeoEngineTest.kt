package com.example.wiprober.mapper.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sqrt

class IdwAndGeoEngineTest {
    private val idw = IdwHeatmapEngine()
    private val locator = ApLocatorEngine()

    @Test
    fun idwGridProducesKnownRssiValuesAndDetectsDeadzoneClusters() {
        val samples = listOf(
            HeatmapSample(0.5, 0.5, -50.0),
            HeatmapSample(1.5, 0.5, -50.0),
            HeatmapSample(3.5, 0.5, -86.0),
            HeatmapSample(4.5, 0.5, -84.0)
        )
        val grid = idw.computeSync(
            samples = samples,
            config = IdwConfig(
                cellSize = 1.0,
                power = 2.0,
                minDbm = -90.0,
                maxDbm = -35.0,
                deadzoneThresholdDbm = -75.0,
                maxRadius = 0.6
            ),
            bounds = HeatmapBounds(0.0, 0.0, 5.0, 1.0)
        )

        assertEquals(5, grid.cols)
        assertEquals(1, grid.rows)
        assertEquals(-50.0, grid.rssiAt(0, 0), 1e-6)
        assertEquals(-50.0, grid.rssiAt(1, 0), 1e-6)
        assertTrue(grid.rssiAt(2, 0).isNaN())
        assertEquals(-86.0, grid.rssiAt(3, 0), 1e-6)
        assertEquals(-84.0, grid.rssiAt(4, 0), 1e-6)

        assertEquals(1, grid.deadzones.size)
        val dz = grid.deadzones[0]
        assertEquals(2, dz.cellCount)
        assertEquals(4.0, dz.centroidX, 1e-6)
        assertEquals(0.5, dz.centroidY, 1e-6)
        assertEquals(-86.0, dz.minRssiDbm, 1e-6)
        assertEquals(-85.0, dz.meanRssiDbm, 1e-6)
        assertEquals(DeadzoneSeverity.CRITICAL, dz.severity)
    }

    @Test
    fun geoAffineRoundTripStaysWellWithinHalfMeter() {
        val anchors = listOf(
            GeoAnchor(0.0, 0.0, 48.856600, 2.352200),
            GeoAnchor(60.0, 0.0, 48.856610, 2.353020),
            GeoAnchor(0.0, 40.0, 48.856960, 2.352190),
            GeoAnchor(60.0, 40.0, 48.856970, 2.353010)
        )
        val transform = GeoAffineTransform.fit(anchors)
        assertEquals(AffineFitMode.AFFINE_LSQ, transform.mode)
        assertTrue("RMSE ${transform.rmseMeters}m must be < 0.5m", transform.rmseMeters < 0.5)

        val probes = listOf(
            LocalPoint(10.0, 5.0),
            LocalPoint(30.0, 20.0),
            LocalPoint(55.0, 35.0)
        )
        for (probe in probes) {
            val geo = transform.localToGeo(probe)
            val roundTrip = transform.geoToLocal(geo)
            val errM = hypotMeters(roundTrip.x - probe.x, roundTrip.y - probe.y)
            assertTrue("Round-trip error ${errM}m must be < 0.5m", errM < 0.5)
        }

        // Cross-check metric separation (~60m east between anchors 0 and 1).
        val p0 = transform.localToGeo(0.0, 0.0)
        val p1 = transform.localToGeo(60.0, 0.0)
        val eastMeters = Math.toRadians(p1.longitude - p0.longitude) * 6_378_137.0 * cos(Math.toRadians(p0.latitude))
        assertTrue("Expected ~60m span, got ${eastMeters}m", eastMeters in 58.0..62.0)
    }

    @Test
    fun apLocatorBarycenterMatchesWeightedRssiPositionAndProjectsGps() {
        val transform = GeoAffineTransform.fit(
            listOf(
                GeoAnchor(0.0, 0.0, 48.856600, 2.352200),
                GeoAnchor(50.0, 0.0, 48.856600, 2.352882),
                GeoAnchor(0.0, 50.0, 48.857049, 2.352200)
            )
        )
        val samples = listOf(
            PositionedWifiSample(0.0, 0.0, WifiObservation("10:20:30:40:50:60", "Rack-AP", -60, 5180, RfBand.GHZ_5, 80, 866)),
            PositionedWifiSample(10.0, 0.0, WifiObservation("10:20:30:40:50:60", "Rack-AP", -50, 5180, RfBand.GHZ_5, 80, 866)),
            PositionedWifiSample(0.0, 10.0, WifiObservation("10:20:30:40:50:60", "Rack-AP", -60, 5180, RfBand.GHZ_5, 80, 866))
        )
        // Weights: w(-50) = 1e-5, w(-60) = 1e-6 each -> sumW = 1.2e-5
        // x = (10 * 1e-5) / 1.2e-5 = 8.3333..., y = (10 * 1e-6) / 1.2e-5 = 0.8333...
        val result = locator.estimateApPositions(samples, geoTransform = transform)
        assertEquals(1, result.size)
        val ap = result[0]
        assertEquals(10.0 / 1.2, ap.localX, 0.01)
        assertEquals(1.0 / 1.2, ap.localY, 0.01)
        assertEquals(-50, ap.maxRssiDbm)
        assertNotNull(ap.geoPoint)
        val roundTrip = transform.geoToLocal(ap.geoPoint!!)
        assertTrue(hypotMeters(roundTrip.x - ap.localX, roundTrip.y - ap.localY) < 0.01)
    }

    private fun hypotMeters(dx: Double, dy: Double): Double = sqrt(dx * dx + dy * dy)
}
