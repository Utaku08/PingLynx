package com.example.wiprober.ui.features.mapper

import com.example.wiprober.engine.predictive.WallAttenuationEngine
import com.example.wiprober.engine.predictive.WallSource
import com.example.wiprober.mapper.engine.ApLocatorEngine
import com.example.wiprober.mapper.engine.GeoAnchor
import com.example.wiprober.mapper.engine.MapperSettings
import com.example.wiprober.mapper.engine.PositionedWifiSample
import com.example.wiprober.mapper.engine.RfBand
import com.example.wiprober.mapper.engine.RfSpectrumMath
import com.example.wiprober.mapper.engine.WifiObservation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FeatureMapperLotATest {

    @Test
    fun cciAndAciInterferenceScoringDistinguishesCoAndAdjacentChannels() {
        val aps = listOf(
            WifiObservation("AA:BB:CC:00:00:01", "CorpA", -52, 2412, RfBand.GHZ_2_4, 20, 144, isConnected = true, centerFreqMhz = 2412),
            WifiObservation("AA:BB:CC:00:00:02", "CorpB", -60, 2412, RfBand.GHZ_2_4, 20, 144, centerFreqMhz = 2412),
            WifiObservation("AA:BB:CC:00:00:03", "Adj", -65, 2422, RfBand.GHZ_2_4, 20, 144, centerFreqMhz = 2422),
            WifiObservation("AA:BB:CC:00:00:04", "Clean5G", -55, 5180, RfBand.GHZ_5, 80, 866, centerFreqMhz = 5210)
        )
        val res = RfSpectrumMath.computeApInterference(aps)
        val a = res["AA:BB:CC:00:00:01"]!!
        assertEquals(1, a.coChannelCount)
        assertEquals(1, a.adjacentChannelCount)
        assertTrue(a.congestionScore > 0)
        assertTrue(a.interferenceDbm > -70.0)

        val clean = res["AA:BB:CC:00:00:04"]!!
        assertEquals(0, clean.coChannelCount)
        assertEquals(0, clean.adjacentChannelCount)
        assertEquals(0, clean.congestionScore)
    }

    @Test
    fun round2EliminatesEpsilonAndNegativeZeroArtifacts() {
        assertEquals(0.0, RfSpectrumMath.round2(2.220446049250313e-16), 0.0)
        assertEquals(0.0, RfSpectrumMath.round2(-2.22e-16), 0.0)
        assertEquals(12.35, RfSpectrumMath.round2(12.3456), 0.0)
        assertEquals(20.0, RfSpectrumMath.nominalTxPowerEirpDbm(RfBand.GHZ_2_4), 0.0)
        assertEquals(23.0, RfSpectrumMath.nominalTxPowerEirpDbm(RfBand.GHZ_5), 0.0)

        val locator = ApLocatorEngine()
        val samples = listOf(
            PositionedWifiSample(0.0, 0.0, WifiObservation("AA:BB:CC:11:22:33", "Test", -50, 5180, RfBand.GHZ_5, 80, 400)),
            PositionedWifiSample(1e-16, 0.0, WifiObservation("AA:BB:CC:22:33:44", "Test2", -50, 5180, RfBand.GHZ_5, 80, 400))
        )
        val spacing = locator.computeInterApSpacing(locator.estimateApPositions(samples))
        assertEquals(0.0, spacing.minSpacingMeters ?: -1.0, 0.0)
    }

    @Test
    fun autoGnssOriginProjectsNorthAndEastAccurately() {
        val origin = GeoAnchor(localX = 0.0, localY = 0.0, latitude = 50.850340, longitude = 4.351710)
        val projected = RfSpectrumMath.projectFromOrigin(localX = 10.0, localY = 20.0, origin = origin)
        assertTrue(projected.latitude > origin.latitude)
        assertTrue(projected.longitude > origin.longitude)
        assertEquals(50.85052, projected.latitude, 0.0001)
        assertEquals(4.35185, projected.longitude, 0.0001)
    }

    @Test
    fun rfDropWallDetectorTriggersOnlyForSuddenAttenuation() {
        assertNull(WallAttenuationEngine.detectRfDropWall(0.0, 0.0, -55, 0.8, 0.0, -61))
        assertNull(WallAttenuationEngine.detectRfDropWall(0.0, 0.0, -55, 4.0, 0.0, -75))
        val wall = WallAttenuationEngine.detectRfDropWall(0.0, 0.0, -52, 1.0, 0.0, -72)
        assertNotNull(wall)
        assertEquals(WallSource.RF_DROP, wall!!.source)
        assertEquals(20f, wall.effectiveLossDb, 0.01f)
    }

    @Test
    fun layerResetPolicyAndQuickScanIntervalsAreValid() {
        assertEquals(MapperOverlayLayer.RSSI, MapperLayerResetPolicy.onCloseComparison())
        assertEquals(MapperOverlayLayer.RSSI, MapperLayerResetPolicy.onSelectLayer(MapperOverlayLayer.DIFF_DB, false))
        assertEquals(MapperOverlayLayer.INTERFERENCE, MapperLayerResetPolicy.onSelectLayer(MapperOverlayLayer.INTERFERENCE, false))
        assertEquals(MapperOverlayLayer.RSSI, MapperLayerResetPolicy.onStartSurvey(MapperOverlayLayer.DIFF_DB, true, true))
        assertTrue(QUICK_SCAN_INTERVALS_MS.containsAll(listOf(500L, 1_000L, 1_500L, 2_000L, 3_000L, 5_000L)))
        assertEquals(500L, MapperSettings(scanIntervalMs = 100L).sanitized().scanIntervalMs)
        assertEquals(2_000L, MapperSettings(scanIntervalMs = 2_000L).sanitized().scanIntervalMs)
    }
}
