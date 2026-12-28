package com.example.wiprober.engine.spatial

import com.example.wiprober.mapper.engine.ApLocatorConfig
import com.example.wiprober.mapper.engine.ApLocatorEngine
import com.example.wiprober.mapper.engine.PositionedWifiSample
import com.example.wiprober.mapper.engine.RfBand
import com.example.wiprober.mapper.engine.WifiObservation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ApLocatorFreshnessAndGroupingTest {

    @Test
    fun frozenScanTimestampsAreDeduplicatedAndDistinctTimestampsConverge() {
        val locator = ApLocatorEngine()
        val frozen = (0 until 20).map { i ->
            PositionedWifiSample(
                localX = i * 1.0,
                localY = 0.0,
                observation = WifiObservation(
                    bssid = "AA:BB:CC:11:22:33",
                    ssid = "Corp",
                    rssiDbm = -50,
                    frequencyMhz = 5180,
                    band = RfBand.GHZ_5,
                    channelWidthMhz = 80,
                    linkSpeedMbps = null,
                    seenAtMicros = 1_000_000L
                )
            )
        }
        val frozenAps = locator.estimateApPositions(frozen, ApLocatorConfig(groupMultiBssidAps = false))
        assertEquals(1, frozenAps.size)
        assertEquals(1, frozenAps.first().sampleCount)
        assertEquals(0.0, frozenAps.first().localX, 0.01)

        val fresh = listOf(
            PositionedWifiSample(0.0, 0.0, WifiObservation("AA:BB:CC:11:22:33", "Corp", -45, 5180, RfBand.GHZ_5, 80, null, seenAtMicros = 1_000L)),
            PositionedWifiSample(2.0, 0.0, WifiObservation("AA:BB:CC:11:22:33", "Corp", -55, 5180, RfBand.GHZ_5, 80, null, seenAtMicros = 2_000L)),
            PositionedWifiSample(12.0, 0.0, WifiObservation("AA:BB:CC:44:55:66", "Corp", -45, 5580, RfBand.GHZ_5, 80, null, seenAtMicros = 3_000L))
        )
        val freshAps = locator.estimateApPositions(fresh, ApLocatorConfig(groupMultiBssidAps = true))
        assertEquals(2, freshAps.size)
        val dist = kotlin.math.hypot(freshAps[0].localX - freshAps[1].localX, freshAps[0].localY - freshAps[1].localY)
        assertTrue("Expected distinct positions > 8m, got $dist", dist > 8.0)
    }

    @Test
    fun multiBssidPairSamePhysicalApIsMergedWhenEnabledAndKeptSeparateWhenDisabled() {
        val locator = ApLocatorEngine()
        val samples = listOf(
            PositionedWifiSample(-1.43, -6.27, WifiObservation("DC:92:72:A2:22:68", "VOO-MB38PYL", -37, 5580, RfBand.GHZ_5, 160, null, seenAtMicros = 100L)),
            PositionedWifiSample(-1.39, -6.08, WifiObservation("DE:92:72:A2:22:69", "", -37, 5580, RfBand.GHZ_5, 160, null, seenAtMicros = 101L))
        )

        val merged = locator.estimateApPositions(samples, ApLocatorConfig(groupMultiBssidAps = true))
        assertEquals(1, merged.size)
        assertEquals("DC:92:72:A2:22:68", merged[0].bssid)
        assertEquals("VOO-MB38PYL", merged[0].ssid)
        assertEquals(listOf("DE:92:72:A2:22:69"), merged[0].groupedBssids)
        assertEquals(2, merged[0].sampleCount)

        val ungrouped = locator.estimateApPositions(samples, ApLocatorConfig(groupMultiBssidAps = false))
        assertEquals(2, ungrouped.size)
    }
}
