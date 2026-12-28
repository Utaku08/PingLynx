package com.example.wiprober.mapper.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class GeoAndApLocatorEngineTest {
    private val locator = ApLocatorEngine()

    @Test
    fun twoAnchorSimilarityTransformRoundTripsAccurately() {
        val anchors = listOf(
            GeoAnchor(0.0, 0.0, 48.856600, 2.352200),
            GeoAnchor(50.0, 0.0, 48.856600, 2.352882)
        )
        val transform = GeoAffineTransform.fit(anchors)
        assertEquals(AffineFitMode.SIMILARITY_2PT, transform.mode)
        assertEquals(0.0, transform.rmseMeters, 1e-6)

        val testPt = LocalPoint(25.0, 15.0)
        val geo = transform.localToGeo(testPt)
        val back = transform.geoToLocal(geo)
        assertEquals(testPt.x, back.x, 1e-3)
        assertEquals(testPt.y, back.y, 1e-3)
    }

    @Test
    fun threeAnchorExactAndFourAnchorLeastSquaresAffineFit() {
        val exactAnchors = listOf(
            GeoAnchor(0.0, 0.0, 48.856600, 2.352200),
            GeoAnchor(40.0, 0.0, 48.856620, 2.352750),
            GeoAnchor(0.0, 30.0, 48.856870, 2.352180)
        )
        val exact = GeoAffineTransform.fit(exactAnchors)
        assertEquals(AffineFitMode.AFFINE_LSQ, exact.mode)
        assertEquals(0.0, exact.rmseMeters, 1e-5)

        val noisyAnchors = exactAnchors + GeoAnchor(40.0, 30.0, 48.856900, 2.352740)
        val lsq = GeoAffineTransform.fit(noisyAnchors)
        assertEquals(AffineFitMode.AFFINE_LSQ, lsq.mode)
        assertTrue(lsq.rmseMeters < 3.0)
    }

    @Test(expected = IllegalArgumentException::class)
    fun collinearThreeAnchorsAreRejected() {
        GeoAffineTransform.fit(
            listOf(
                GeoAnchor(0.0, 0.0, 48.856600, 2.352200),
                GeoAnchor(10.0, 10.0, 48.856690, 2.352330),
                GeoAnchor(20.0, 20.0, 48.856780, 2.352460)
            )
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun fewerThanTwoAnchorsAreRejected() {
        GeoAffineTransform.fit(listOf(GeoAnchor(0.0, 0.0, 48.8566, 2.3522)))
    }

    @Test
    fun logDistancePathLossRangeMatchesFormulaForMetalWarehouse() {
        // TxPower = -40 dBm, RSSI = -68 dBm, n = 2.8 -> 10^((-40 - (-68)) / 28) = 10^1 = 10.0 m
        val range = locator.estimateRangeMeters(rssiDbm = -68.0, txPowerAt1mDbm = -40.0, pathLossExponentN = 2.8)
        assertEquals(10.0, range, 1e-6)
    }

    @Test
    fun rssiWeightedBarycenterAndGpsProjectionLocateApsAndDeadzones() {
        val transform = GeoAffineTransform.fit(
            listOf(
                GeoAnchor(0.0, 0.0, 48.856600, 2.352200),
                GeoAnchor(40.0, 0.0, 48.856600, 2.352750),
                GeoAnchor(0.0, 30.0, 48.856870, 2.352200)
            )
        )
        val samples = listOf(
            PositionedWifiSample(0.0, 0.0, WifiObservation("aa:bb:cc:dd:ee:10", "WH-AP1", -60, 5180, RfBand.GHZ_5, 80, null)),
            PositionedWifiSample(10.0, 0.0, WifiObservation("AA:BB:CC:DD:EE:10", "WH-AP1", -50, 5180, RfBand.GHZ_5, 80, null)),
            PositionedWifiSample(5.0, 5.0, WifiObservation("invalid-mac", "BAD", -40, 2412, RfBand.GHZ_2_4, 20, null))
        )
        val deadzone = DeadzoneCluster(
            centroidX = 20.0,
            centroidY = 15.0,
            cellCount = 4,
            areaSqUnits = 4.0,
            minRssiDbm = -88.0,
            meanRssiDbm = -84.0,
            severity = DeadzoneSeverity.SEVERE
        )

        val report = locator.locateAll(samples, listOf(deadzone), geoTransform = transform)
        assertEquals(1, report.aps.size)
        val ap = report.aps[0]
        assertEquals("AA:BB:CC:DD:EE:10", ap.bssid)
        assertEquals(2, ap.sampleCount)
        assertEquals(-50, ap.maxRssiDbm)
        // w(-50) = 1e-5, w(-60) = 1e-6 -> x = 10/1.1 = 9.0909 m
        assertEquals(10.0 / 1.1, ap.localX, 0.01)
        assertEquals(0.0, ap.localY, 1e-6)
        assertNotNull(ap.geoPoint)
        val backAp = transform.geoToLocal(ap.geoPoint!!)
        assertTrue(abs(backAp.x - ap.localX) < 1e-3)

        assertEquals(1, report.deadzones.size)
        assertNotNull(report.deadzones[0].geoCentroid)
        val backDz = transform.geoToLocal(report.deadzones[0].geoCentroid!!)
        assertEquals(20.0, backDz.x, 1e-3)
        assertEquals(15.0, backDz.y, 1e-3)
    }
}
