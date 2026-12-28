package com.example.wiprober.engine.radio

import com.example.wiprober.WifiIeDecoder
import com.example.wiprober.WifiIeFactKind
import com.example.wiprober.WifiInformationElement
import com.example.wiprober.core.engine.DegradeCode
import com.example.wiprober.core.engine.EngineState
import com.example.wiprober.core.radio.WifiRadioCodec
import com.example.wiprober.core.radio.WifiSecurityLevel
import com.example.wiprober.core.system.AccessCapability
import com.example.wiprober.core.system.AccessCheckResult
import com.example.wiprober.core.system.RuntimeAccessGuard
import com.example.wiprober.core.system.RuntimeAccessProbe
import com.example.wiprober.engine.bus.DefaultEngineBus
import com.example.wiprober.engine.bus.EngineEvent
import com.example.wiprober.engine.roaming.ActiveWifiLink
import com.example.wiprober.engine.roaming.GeoPositionSnapshot
import com.example.wiprober.engine.roaming.RoamEventKind
import com.example.wiprober.engine.roaming.RoamingCapabilities
import com.example.wiprober.engine.roaming.RoamingStressMath
import com.example.wiprober.mapper.engine.RadioPermissionStatus
import com.example.wiprober.mapper.engine.RfBand
import com.example.wiprober.mapper.engine.RfSample
import com.example.wiprober.mapper.engine.RoamingAdviceConfig
import com.example.wiprober.mapper.engine.RoamingAdvisorEngine
import com.example.wiprober.mapper.engine.WifiObservation
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure-JVM contract tests for `:engines:engine-radio` (M1) and `WifiRadioCodec`. */
class EngineRadioContractTest {

    private class FakeProbe(
        override val sdkInt: Int = 34,
        private val features: Set<String> = emptySet(),
        private val granted: Set<String> = emptySet(),
        private val wifiOn: Boolean = true,
        private val locationOn: Boolean = true,
        private val btOn: Boolean = true
    ) : RuntimeAccessProbe {
        override fun hasSystemFeature(feature: String): Boolean = feature in features
        override fun isPermissionGranted(permission: String): Boolean = permission in granted
        override fun isWifiEnabled(): Boolean = wifiOn
        override fun isLocationEnabled(): Boolean = locationOn
        override fun isBluetoothEnabled(): Boolean = btOn
        override fun hasUsageStatsAccess(): Boolean = false
        override fun canDrawOverlays(): Boolean = false
    }

    @Test
    fun wifiRadioCodecNormalizesBssidsMapsBandsAndClassifiesSecurity() {
        assertEquals("AA:BB:CC:DD:EE:FF", WifiRadioCodec.normalizeBssid("aa:bb:cc:dd:ee:ff"))
        assertNull(WifiRadioCodec.normalizeBssid("00:00:00:00:00:00"))
        assertNull(WifiRadioCodec.normalizeBssid("02:00:00:00:00:00"))

        assertEquals(RfBand.GHZ_2_4, WifiRadioCodec.band(2412))
        assertEquals(1, WifiRadioCodec.channel(2412))
        assertEquals(14, WifiRadioCodec.channel(2484))
        assertEquals(RfBand.GHZ_5, WifiRadioCodec.band(5180))
        assertEquals(36, WifiRadioCodec.channel(5180))
        assertEquals(RfBand.GHZ_6, WifiRadioCodec.band(5955))
        assertEquals(1, WifiRadioCodec.channel(5955))
        assertEquals(2, WifiRadioCodec.channel(5935))
        assertEquals(160, WifiRadioCodec.widthMhz(3))

        assertTrue(WifiSecurityLevel.WPA3_PERSONAL in WifiRadioCodec.security("[WPA2-PSK+SAE-CCMP][MFPC][ESS]"))
        assertTrue(WifiSecurityLevel.OWE in WifiRadioCodec.security("[RSN-OWE-CCMP][MFPR][MFPC][ESS]"))
        assertEquals(setOf(WifiSecurityLevel.OPEN), WifiRadioCodec.security("[ESS]"))
    }

    @Test
    fun ieDecoderExtracts80211rkvAndHandlesTruncatedRawBytesSafely() {
        val mde = WifiInformationElement(54, 0, listOf(0x12, 0x34, 0x01))
        val fte = WifiInformationElement(55, 0, listOf(0x00, 0x01, 0x02))
        val rmCaps = WifiInformationElement(70, 0, listOf(0x73, 0x00, 0x00, 0x00, 0x00))
        val extCaps = WifiInformationElement(127, 0, listOf(0x00, 0x00, 0x08))
        val rsnFt = WifiInformationElement(
            48, 0,
            listOf(
                0x01, 0x00,
                0x00, 0x0F, 0xAC, 0x04,
                0x01, 0x00, 0x00, 0x0F, 0xAC, 0x04,
                0x01, 0x00, 0x00, 0x0F, 0xAC, 0x04
            )
        )
        val caps = WifiIeDecoder.decodeRoamingCapabilities(listOf(mde, rmCaps, extCaps))
        assertTrue(caps.dot11r)
        assertTrue(caps.dot11k)
        assertTrue(caps.dot11v)
        assertTrue(WifiIeDecoder.decodeRoamingCapabilities(listOf(fte)).dot11r)
        assertTrue(WifiIeDecoder.decodeRoamingCapabilities(listOf(rsnFt)).dot11r)
        assertFalse(WifiIeDecoder.decodeRoamingCapabilities(emptyList()).dot11r)

        val raw = byteArrayOf(54, 3, 0x12, 0x34, 0x01, 70, 5, 0x01, 0, 0, 0, 0)
        val decoded = WifiIeDecoder.decodeBytes(raw)
        assertFalse(decoded.malformed)
        assertTrue(decoded.facts.any { it.kind == WifiIeFactKind.MOBILITY_DOMAIN })
        assertTrue(decoded.facts.any { it.kind == WifiIeFactKind.RM_CAPABILITIES })

        val truncated = WifiIeDecoder.decodeBytes(byteArrayOf(54, 10, 0x01, 0x02))
        assertTrue(truncated.malformed)
    }

    @Test
    fun channelRatingPrefersCleanChannelAndAppliesEtsiRules() {
        val report = ChannelRatingEngine.rateBand(
            band = RfBand.GHZ_2_4,
            observations = listOf(
                ChannelApObservation("AA:BB:CC:00:00:01", "Busy", RfBand.GHZ_2_4, 1, 2412, 20, -45),
                ChannelApObservation("AA:BB:CC:00:00:02", "Mid", RfBand.GHZ_2_4, 6, 2437, 20, -52)
            ),
            etsiBelgiumOnly = true
        )
        assertNotNull(report.bestChannel)
        assertEquals(11, report.bestChannel?.channel)
        assertTrue((report.bestChannel?.stars ?: 0f) >= 4.0f)
    }

    @Test
    fun runtimeAccessGuardEmitsDegradedWithoutCrashing() {
        val guard = RuntimeAccessGuard(FakeProbe(features = emptySet(), granted = emptySet(), wifiOn = false, btOn = false))
        val cellDenied = guard.check(AccessCapability.CELLULAR_INFO) as AccessCheckResult.Denied
        assertEquals(DegradeCode.HARDWARE_UNAVAILABLE, cellDenied.degraded.code)

        val wifiGuard = RuntimeAccessGuard(
            FakeProbe(features = setOf("android.hardware.wifi"), granted = emptySet(), wifiOn = false)
        )
        val wifiDenied = wifiGuard.check(AccessCapability.WIFI_SCAN) as AccessCheckResult.Denied
        assertEquals(DegradeCode.PERMISSION_DENIED, wifiDenied.degraded.code)
    }

    @Test
    fun roamingMonitorTracksHandoffMosStickyClientAndPublishesBusEvent() = runBlocking {
        val bus = DefaultEngineBus()
        val capturedEvents = mutableListOf<EngineEvent>()
        val collectJob = launch(start = CoroutineStart.UNDISPATCHED) { bus.events.collect { capturedEvents += it } }

        val monitor = RoamingMonitorEngine(
            linkSource = { null },
            advisor = RoamingAdvisorEngine(RoamingAdviceConfig(deltaThresholdDbm = 8, sustainDurationMs = 2_000L)),
            engineBus = bus
        )
        val caps = RoamingCapabilities(dot11r = true, dot11k = true, dot11v = true)
        val apA = ActiveWifiLink("AA:BB:CC:00:00:01", "Corp", -68, 5180, caps)
        val apB = ActiveWifiLink("AA:BB:CC:00:00:02", "Corp", -54, 5220, caps)

        val s1 = monitor.recordTick(1_000L, 4.0, apA, GeoPositionSnapshot(0.0, 0.0))
        assertTrue(s1.voipMos in 4.0..4.5)
        val s2 = monitor.recordTick(1_200L, null, apA, GeoPositionSnapshot(1.0, 0.0))
        val s3 = monitor.recordTick(1_400L, 5.0, apB, GeoPositionSnapshot(2.0, 0.0))

        assertEquals(1, s3.events.size)
        assertEquals(RoamEventKind.HANDOFF, s3.events.first().kind)
        assertEquals(200L, s3.events.first().outageDurationMs)
        assertEquals(1, s2.probesLost)
        assertTrue(RoamingStressMath.computeVoipMos(2.0, 0.5, 0.0) > RoamingStressMath.computeVoipMos(120.0, 30.0, 10.0))

        val baseSample = RfSample(
            timestampMs = 1_000L, elapsedRealtimeMs = 1_000L,
            wifi = listOf(
                WifiObservation(apA.bssid, "Corp", -75, 5180, RfBand.GHZ_5, 40, 400, isConnected = true),
                WifiObservation(apB.bssid, "Corp", -55, 5220, RfBand.GHZ_5, 40, null, isConnected = false)
            ),
            cells = emptyList(),
            permissionStatus = RadioPermissionStatus(true, false, true, emptySet())
        )
        assertNull(monitor.processRfSample(baseSample).suggestion)
        val sticky = monitor.processRfSample(baseSample.copy(timestampMs = 3_500L, elapsedRealtimeMs = 3_500L)).suggestion
        assertNotNull(sticky)
        assertEquals(20, sticky?.gainDbm)

        yield()
        val emitted = capturedEvents.filterIsInstance<EngineEvent.RoamingEventDetected>().firstOrNull()
        assertNotNull(emitted)
        assertEquals(apA.bssid, emitted?.fromBssid)
        assertEquals(apB.bssid, emitted?.toBssid)
        collectJob.cancel()
    }
}
