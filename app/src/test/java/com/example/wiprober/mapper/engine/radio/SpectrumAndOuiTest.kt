package com.example.wiprober.mapper.engine.radio

import com.example.wiprober.core.oui.OuiLookupRepository
import com.example.wiprober.mapper.engine.MapperSettings
import com.example.wiprober.mapper.engine.RadioPermissionStatus
import com.example.wiprober.mapper.engine.RfBand
import com.example.wiprober.mapper.engine.RfSample
import com.example.wiprober.mapper.engine.RoamingAdviceConfig
import com.example.wiprober.mapper.engine.RoamingAdvisorEngine
import com.example.wiprober.mapper.engine.WifiObservation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure JVM unit tests for [OuiLookupRepository], [WifiSpectrumAnalyzer], and sticky-client roaming. */
class SpectrumAndOuiTest {

    private val ouiRepo = OuiLookupRepository.fromLines(
        sequenceOf(
            "# test table",
            "24A43C\tUbiquiti",
            "00000C\tCisco",
            "A45E60\tApple",
            "000B86\tAruba"
        )
    )

    @Test
    fun ouiResolvesKnownVendorsAndRejectsLaaMulticastAndDisabled() {
        assertEquals("Ubiquiti", ouiRepo.lookupVendor("24:a4:3c:11:22:33"))
        assertEquals("Cisco", ouiRepo.lookupVendor("00-00-0C-AA-BB-CC"))
        assertEquals("Apple", ouiRepo.lookupVendor("A45E.6044.5566"))
        assertNull(ouiRepo.lookupVendor("00:11:22:33:44:55"))
        assertEquals("Unknown", ouiRepo.lookupOrFallback("00:11:22:33:44:55", fallback = "Unknown"))
        assertNull(ouiRepo.lookupVendor("24:A4:3C:11:22:33", enabled = false))

        val laa = ouiRepo.lookup("02:A4:3C:11:22:33")
        assertNotNull(laa)
        assertTrue(laa?.isLocallyAdministered == true)
        assertNull(laa?.vendor)

        val mcast = ouiRepo.lookup("01:00:5E:00:00:01")
        assertNotNull(mcast)
        assertTrue(mcast?.isMulticast == true)
        assertNull(mcast?.vendor)

        assertFalse(OuiLookupRepository.isLocallyAdministered("24:A4:3C:11:22:33"))
        assertEquals(-1, OuiLookupRepository.parseOui24("ZZ:11"))
    }

    @Test
    fun bestChannel24GhzSelectsLeastCongestedNonOverlappingChannel() {
        val aps = listOf(
            ap("00:00:0C:00:00:01", "Corp1", 2412, RfBand.GHZ_2_4, 1, 20, -45),
            ap("00:00:0C:00:00:02", "Corp2", 2417, RfBand.GHZ_2_4, 2, 20, -52),
            ap("00:00:0C:00:00:03", "Corp3", 2437, RfBand.GHZ_2_4, 6, 40, -50)
        )
        val (congestion, recs) = WifiSpectrumAnalyzer.computeCongestionAndRecommendations(
            aps, setOf(RfBand.GHZ_2_4)
        )
        val rec = recs[RfBand.GHZ_2_4]
        assertNotNull(rec)
        assertEquals(11, rec?.recommendedChannel)
        val ch1 = congestion[RfBand.GHZ_2_4]?.firstOrNull { it.channel == 1 }
        val ch11 = congestion[RfBand.GHZ_2_4]?.firstOrNull { it.channel == 11 }
        assertNotNull(ch1); assertNotNull(ch11)
        assertTrue((ch1?.congestionScore ?: 0) > (ch11?.congestionScore ?: 0))
    }

    @Test
    fun fiveGhzOverlapCurvesRespectChannelWidthsAndDfsRecommendations() {
        val aps = listOf(
            ap("24:A4:3C:00:00:01", "U6-20", 5180, RfBand.GHZ_5, 36, 20, -55),
            ap("24:A4:3C:00:00:02", "U6-40", 5220, RfBand.GHZ_5, 44, 40, -60),
            ap("24:A4:3C:00:00:03", "U6-80", 5775, RfBand.GHZ_5, 155, 80, -50),
            ap("24:A4:3C:00:00:04", "U6-160", 5570, RfBand.GHZ_5, 114, 160, -65)
        )
        val curves = WifiSpectrumAnalyzer.buildOverlapCurves(aps)
        assertEquals(4, curves.size)
        assertEquals(5170f, curves[0].startFreqMhz, 0.01f)
        assertEquals(5190f, curves[0].endFreqMhz, 0.01f)
        assertEquals(5200f, curves[1].startFreqMhz, 0.01f)
        assertEquals(5240f, curves[1].endFreqMhz, 0.01f)
        assertEquals(5735f, curves[2].startFreqMhz, 0.01f)
        assertEquals(5815f, curves[2].endFreqMhz, 0.01f)
        assertEquals(5490f, curves[3].startFreqMhz, 0.01f)
        assertEquals(5650f, curves[3].endFreqMhz, 0.01f)

        val (_, recs) = WifiSpectrumAnalyzer.computeCongestionAndRecommendations(aps, setOf(RfBand.GHZ_5))
        val rec5 = recs[RfBand.GHZ_5]
        assertNotNull(rec5)
        assertNotNull(rec5?.bestNonDfsChannel)
        assertNotNull(rec5?.bestDfsChannel)
    }

    @Test
    fun wifiGenerationAndIpv4PrefixMaskMapAccurately() {
        assertEquals(WifiGeneration.WIFI_4, WifiSpectrumAnalyzer.generationFrom(4, RfBand.GHZ_2_4))
        assertEquals(WifiGeneration.WIFI_5, WifiSpectrumAnalyzer.generationFrom(5, RfBand.GHZ_5))
        assertEquals(WifiGeneration.WIFI_6, WifiSpectrumAnalyzer.generationFrom(6, RfBand.GHZ_5))
        assertEquals(WifiGeneration.WIFI_6E, WifiSpectrumAnalyzer.generationFrom(6, RfBand.GHZ_6))
        assertEquals(WifiGeneration.WIFI_7, WifiSpectrumAnalyzer.generationFrom(8, RfBand.GHZ_6))

        assertEquals("0.0.0.0", WifiSpectrumAnalyzer.ipv4PrefixToMask(0))
        assertEquals("255.0.0.0", WifiSpectrumAnalyzer.ipv4PrefixToMask(8))
        assertEquals("255.255.255.0", WifiSpectrumAnalyzer.ipv4PrefixToMask(24))
        assertEquals("255.255.255.255", WifiSpectrumAnalyzer.ipv4PrefixToMask(32))
    }

    @Test
    fun filterApsHonorsEnabledBandsMinRssiAndSsidFilter() {
        val aps = listOf(
            ap("24:A4:3C:00:00:01", "CorpNet", 5180, RfBand.GHZ_5, 36, 40, -60),
            ap("24:A4:3C:00:00:02", "CorpNet", 2412, RfBand.GHZ_2_4, 1, 20, -58),
            ap("24:A4:3C:00:00:03", "GuestNet", 5200, RfBand.GHZ_5, 40, 20, -55),
            ap("24:A4:3C:00:00:04", "CorpNet", 5220, RfBand.GHZ_5, 44, 20, -92)
        )
        val settings = MapperSettings(
            enabledBands = setOf(RfBand.GHZ_5),
            minRssiDbm = -80,
            ssidFilter = "Corp"
        )
        val filtered = WifiSpectrumAnalyzer.filterAps(aps, settings)
        assertEquals(1, filtered.size)
        assertEquals("24:A4:3C:00:00:01", filtered[0].bssid)
    }

    @Test
    fun stickyClientTriggersOnlyAfterGainHeldBeyondHoldDuration() {
        val advisor = RoamingAdvisorEngine(RoamingAdviceConfig(deltaThresholdDbm = 8, sustainDurationMs = 3_000L))
        val s1 = rfSample(elapsedMs = 1_000L, curRssi = -72, betterRssi = -60)
        assertNull(advisor.processSample(s1).suggestion)

        val s2 = rfSample(elapsedMs = 3_500L, curRssi = -72, betterRssi = -60)
        assertNull(advisor.processSample(s2).suggestion)

        val s3 = rfSample(elapsedMs = 4_100L, curRssi = -72, betterRssi = -59)
        val suggestion = advisor.processSample(s3).suggestion
        assertNotNull(suggestion)
        assertEquals(13, suggestion?.gainDbm)
        assertEquals(3_100L, suggestion?.heldDurationMs)

        // Gain drops below threshold -> timer and alert reset.
        val s4 = rfSample(elapsedMs = 5_000L, curRssi = -65, betterRssi = -60)
        assertNull(advisor.processSample(s4).suggestion)
    }

    private fun ap(
        bssid: String, ssid: String, freqMhz: Int, band: RfBand, ch: Int, widthMhz: Int, rssi: Int
    ) = ScannedAp(
        bssid = bssid, ssid = ssid, vendor = ouiRepo.lookupVendor(bssid), rssiDbm = rssi,
        frequencyMhz = freqMhz, band = band, channel = ch, channelWidthMhz = widthMhz,
        centerFreqMhz = freqMhz, generation = WifiGeneration.WIFI_6, security = "WPA2_ENTERPRISE",
        isConnected = false, seenAtMicros = 0L
    )

    private fun rfSample(elapsedMs: Long, curRssi: Int, betterRssi: Int) = RfSample(
        timestampMs = elapsedMs,
        elapsedRealtimeMs = elapsedMs,
        wifi = listOf(
            WifiObservation("AA:BB:CC:00:00:01", "Warehouse", curRssi, 5180, RfBand.GHZ_5, 40, 400, isConnected = true),
            WifiObservation("AA:BB:CC:00:00:02", "Warehouse", betterRssi, 5220, RfBand.GHZ_5, 40, null, isConnected = false)
        ),
        cells = emptyList(),
        permissionStatus = RadioPermissionStatus(wifiGranted = true, cellularGranted = true, wifiEnabled = true, fallbackReasons = emptySet())
    )
}
