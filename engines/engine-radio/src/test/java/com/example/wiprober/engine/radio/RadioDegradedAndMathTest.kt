package com.example.wiprober.engine.radio

import android.Manifest
import android.content.pm.PackageManager
import com.example.wiprober.WifiIeDecoder
import com.example.wiprober.WifiIeFactKind
import com.example.wiprober.WifiInformationElement
import com.example.wiprober.core.engine.DegradeCode
import com.example.wiprober.core.engine.RemediationAction
import com.example.wiprober.core.oui.OuiLookupRepository
import com.example.wiprober.core.result.AppResult
import com.example.wiprober.core.result.ErrorCode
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
import com.example.wiprober.mapper.engine.RfBand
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

/**
 * Isolated JVM unit & degraded-mode tests for `:engines:engine-radio` (M1):
 * permission/toggle/hardware Degraded emissions, unified OUI table, 1–5★ channel scoring,
 * IE 802.11r/k/v decoding, and Roaming E-Model MOS math.
 */
class RadioDegradedAndMathTest {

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
    fun wifiDeniedAndTogglesOffEmitDegradedWithoutThrowing() {
        val noPerm = RuntimeAccessGuard(
            FakeProbe(features = setOf(PackageManager.FEATURE_WIFI), granted = emptySet(), wifiOn = true, locationOn = true)
        )
        val denied = noPerm.check(AccessCapability.WIFI_SCAN) as AccessCheckResult.Denied
        assertEquals(DegradeCode.PERMISSION_DENIED, denied.degraded.code)
        assertTrue(denied.degraded.recoverable)
        assertTrue(denied.degraded.remediation is RemediationAction.RequestPermissions)

        val wifiOff = RuntimeAccessGuard(
            FakeProbe(
                features = setOf(PackageManager.FEATURE_WIFI),
                granted = setOf(Manifest.permission.ACCESS_FINE_LOCATION),
                wifiOn = false, locationOn = true
            )
        )
        val offRes = wifiOff.check(AccessCapability.WIFI_SCAN) as AccessCheckResult.Denied
        assertEquals(DegradeCode.OS_TOGGLE_OFF, offRes.degraded.code)
        assertEquals(RemediationAction.OpenWifiSettings, offRes.degraded.remediation)

        val locOff = RuntimeAccessGuard(
            FakeProbe(
                features = setOf(PackageManager.FEATURE_WIFI),
                granted = setOf(Manifest.permission.ACCESS_FINE_LOCATION),
                wifiOn = true, locationOn = false
            )
        )
        val locRes = locOff.check(AccessCapability.WIFI_SCAN) as AccessCheckResult.Denied
        assertEquals(DegradeCode.OS_TOGGLE_OFF, locRes.degraded.code)
        assertEquals(RemediationAction.OpenLocationSettings, locRes.degraded.remediation)
    }

    @Test
    fun bleAndCellularDeniedEmitDegradedAcrossApiLevelsAndSecurityException() {
        val bleNoPermApi34 = RuntimeAccessGuard(
            FakeProbe(sdkInt = 34, features = setOf(PackageManager.FEATURE_BLUETOOTH_LE), granted = emptySet(), btOn = true, locationOn = true)
        )
        val bleDenied34 = bleNoPermApi34.check(AccessCapability.BLE_SCAN) as AccessCheckResult.Denied
        assertEquals(DegradeCode.PERMISSION_DENIED, bleDenied34.degraded.code)
        val req34 = bleDenied34.degraded.remediation as RemediationAction.RequestPermissions
        assertTrue(Manifest.permission.BLUETOOTH_SCAN in req34.permissions)
        assertTrue(Manifest.permission.ACCESS_FINE_LOCATION in req34.permissions)

        val bleNoPermApi30 = RuntimeAccessGuard(
            FakeProbe(sdkInt = 30, features = setOf(PackageManager.FEATURE_BLUETOOTH_LE), granted = emptySet(), btOn = true, locationOn = true)
        )
        val bleDenied30 = bleNoPermApi30.check(AccessCapability.BLE_SCAN) as AccessCheckResult.Denied
        val req30 = bleDenied30.degraded.remediation as RemediationAction.RequestPermissions
        assertEquals(listOf(Manifest.permission.ACCESS_FINE_LOCATION), req30.permissions)

        val bleBtOff = RuntimeAccessGuard(
            FakeProbe(
                sdkInt = 34,
                features = setOf(PackageManager.FEATURE_BLUETOOTH_LE),
                granted = setOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.ACCESS_FINE_LOCATION),
                btOn = false, locationOn = true
            )
        )
        val btOffRes = bleBtOff.check(AccessCapability.BLE_SCAN) as AccessCheckResult.Denied
        assertEquals(DegradeCode.OS_TOGGLE_OFF, btOffRes.degraded.code)
        assertEquals(RemediationAction.OpenBluetoothSettings, btOffRes.degraded.remediation)

        val bleNoHw = RuntimeAccessGuard(FakeProbe(features = emptySet()))
        val hwRes = bleNoHw.check(AccessCapability.BLE_SCAN) as AccessCheckResult.Denied
        assertEquals(DegradeCode.HARDWARE_UNAVAILABLE, hwRes.degraded.code)
        assertFalse(hwRes.degraded.recoverable)

        val cellNoPerm = RuntimeAccessGuard(
            FakeProbe(features = setOf(PackageManager.FEATURE_TELEPHONY), granted = setOf(Manifest.permission.ACCESS_FINE_LOCATION))
        )
        val cellDenied = cellNoPerm.check(AccessCapability.CELLULAR_INFO) as AccessCheckResult.Denied
        assertEquals(DegradeCode.PERMISSION_DENIED, cellDenied.degraded.code)

        val grantedWifi = RuntimeAccessGuard(
            FakeProbe(
                features = setOf(PackageManager.FEATURE_WIFI),
                granted = setOf(Manifest.permission.ACCESS_FINE_LOCATION),
                wifiOn = true, locationOn = true
            )
        )
        val caught = grantedWifi.guard(AccessCapability.WIFI_SCAN) { throw SecurityException("revoked mid-call") }
        assertTrue(caught is AppResult.Failure)
        assertEquals(ErrorCode.SECURITY_EXCEPTION, (caught as AppResult.Failure).code)
    }

    @Test
    fun unifiedOuiRepositoryResolvesVendorsAndFiltersLaaMulticastAndInvalid() {
        val repo = OuiLookupRepository.fromLines(
            sequenceOf(
                "# unified compact table",
                "24A43C\tUbiquiti Inc.",
                "00000C\tCisco Systems",
                "A45E60\tApple Inc."
            )
        )
        assertEquals(3, repo.entryCount)
        assertEquals("Ubiquiti Inc.", repo.lookupVendor("24:a4:3c:11:22:33"))
        assertEquals("Cisco Systems", repo.lookupVendor("00-00-0c-aa-bb-cc"))
        assertEquals("Apple Inc.", repo.lookupVendor("A45E.6001.0203"))
        assertEquals("Unknown", repo.lookupOrFallback("DE:AD:BE:EF:00:01", fallback = "Unknown"))
        assertNull(repo.lookupVendor("24:A4:3C:11:22:33", enabled = false))

        val laa = repo.lookup("02:A4:3C:11:22:33")
        assertNotNull(laa)
        assertTrue(laa?.isLocallyAdministered == true)
        assertNull(laa?.vendor)

        val multicast = repo.lookup("01:00:5E:00:00:01")
        assertNotNull(multicast)
        assertTrue(multicast?.isMulticast == true)
        assertNull(multicast?.vendor)
        assertEquals(-1, OuiLookupRepository.parseOui24("ZZ:11:22"))
    }

    @Test
    fun channelRatingScores1To5StarsAppliesEtsiBelgiumAndExcludeBssid() {
        val clean = ChannelRatingEngine.rateBand(RfBand.GHZ_2_4, emptyList(), etsiBelgiumOnly = true)
        assertEquals(5.0f, clean.bestChannel?.stars ?: 0f, 0.01f)

        val obs = listOf(
            ChannelApObservation("AA:BB:CC:00:00:01", "Self", RfBand.GHZ_2_4, 1, 2412, 20, -40),
            ChannelApObservation("AA:BB:CC:00:00:02", "Busy", RfBand.GHZ_2_4, 1, 2412, 20, -42),
            ChannelApObservation("AA:BB:CC:00:00:03", "Adj", RfBand.GHZ_2_4, 6, 2437, 20, -50)
        )
        val busy = ChannelRatingEngine.rateBand(RfBand.GHZ_2_4, obs, etsiBelgiumOnly = true, excludeBssid = "aa-bb-cc-00-00-01")
        val ch1 = busy.ratings.first { it.channel == 1 }
        val ch11 = busy.ratings.first { it.channel == 11 }
        assertEquals(1, ch1.coChannelCount)
        assertTrue(ch11.qualityScore > ch1.qualityScore)
        assertTrue(ch11.stars in 1.0f..5.0f)
        assertEquals(11, busy.bestChannel?.channel)

        val band5Be = ChannelRatingEngine.rateBand(RfBand.GHZ_5, emptyList(), etsiBelgiumOnly = true)
        assertFalse(band5Be.ratings.any { it.channel == 144 })
        val band6Be = ChannelRatingEngine.rateBand(RfBand.GHZ_6, emptyList(), etsiBelgiumOnly = true)
        assertEquals(listOf(5, 21, 37, 53, 69, 85), band6Be.ratings.map { it.channel })
    }

    @Test
    fun ieDecoderExtracts80211rkvFlagsAndResistsTruncatedPayloads() {
        val mde = WifiInformationElement(54, 0, listOf(0xAB, 0xCD, 0x01))
        val fte = WifiInformationElement(55, 0, listOf(0x00, 0x01))
        val rsnFtPsk = WifiInformationElement(
            48, 0,
            listOf(0x01, 0x00, 0x00, 0x0F, 0xAC, 0x04, 0x01, 0x00, 0x00, 0x0F, 0xAC, 0x04, 0x01, 0x00, 0x00, 0x0F, 0xAC, 0x04)
        )
        val rmZero = WifiInformationElement(70, 0, listOf(0, 0, 0, 0, 0))
        val rmActive = WifiInformationElement(70, 0, listOf(0x02, 0, 0, 0, 0))
        val extNoBtm = WifiInformationElement(127, 0, listOf(0, 0, 0x00))
        val extBtm = WifiInformationElement(127, 0, listOf(0, 0, 0x08))

        val none = WifiIeDecoder.decodeRoamingCapabilities(listOf(rmZero, extNoBtm))
        assertFalse(none.dot11r || none.dot11k || none.dot11v)

        val full = WifiIeDecoder.decodeRoamingCapabilities(listOf(mde, rmActive, extBtm))
        assertTrue(full.dot11r && full.dot11k && full.dot11v)
        assertTrue(WifiIeDecoder.decodeRoamingCapabilities(listOf(fte)).dot11r)
        assertTrue(WifiIeDecoder.decodeRoamingCapabilities(listOf(rsnFtPsk)).dot11r)

        val rawOk = byteArrayOf(54, 3, 0x12, 0x34, 0x01, 127, 3, 0, 0, 0x08)
        val decoded = WifiIeDecoder.decodeBytes(rawOk)
        assertFalse(decoded.malformed)
        assertTrue(decoded.facts.any { it.kind == WifiIeFactKind.MOBILITY_DOMAIN })
        assertTrue(decoded.facts.any { it.kind == WifiIeFactKind.EXT_CAPABILITIES })

        val truncated = WifiIeDecoder.decodeBytes(byteArrayOf(54, 9, 0x01, 0x02))
        assertTrue(truncated.malformed)
    }

    @Test
    fun roamingMosMathAndEventKindsPublishToEngineBus() = runBlocking {
        val ideal = RoamingStressMath.computeVoipMos(oneWayDelayMs = 2.0, jitterMs = 0.5, packetLossPct = 0.0)
        val degraded = RoamingStressMath.computeVoipMos(oneWayDelayMs = 150.0, jitterMs = 40.0, packetLossPct = 15.0)
        assertTrue(ideal in 4.0..4.5)
        assertTrue(degraded in 1.0..3.0)
        assertTrue(ideal > degraded)

        val bus = DefaultEngineBus()
        val capturedEvents = mutableListOf<EngineEvent>()
        val collector = launch(start = CoroutineStart.UNDISPATCHED) { bus.events.collect { capturedEvents += it } }
        val monitor = RoamingMonitorEngine(linkSource = { null }, engineBus = bus)
        val ap1 = ActiveWifiLink("AA:BB:CC:00:00:11", "Corp", -62, 5180, RoamingCapabilities(dot11r = true))
        val ap2 = ActiveWifiLink("AA:BB:CC:00:00:22", "Corp", -52, 5220, RoamingCapabilities(dot11r = true))

        monitor.recordTick(1_000L, 4.0, ap1, GeoPositionSnapshot())
        val seamless = monitor.recordTick(1_100L, 4.5, ap2, GeoPositionSnapshot())
        assertEquals(RoamEventKind.SEAMLESS_HANDOFF, seamless.events.last().kind)

        monitor.recordTick(2_000L, null, ap2, GeoPositionSnapshot())
        monitor.recordTick(2_200L, null, ap2, GeoPositionSnapshot())
        val linkDrop = monitor.recordTick(2_400L, 5.0, ap2, GeoPositionSnapshot())
        assertEquals(RoamEventKind.LINK_DROP, linkDrop.events.last().kind)

        yield()
        val busEvent = capturedEvents.filterIsInstance<EngineEvent.RoamingEventDetected>().firstOrNull()
        assertNotNull(busEvent)
        assertEquals(ap1.bssid, busEvent?.fromBssid)
        assertEquals(ap2.bssid, busEvent?.toBssid)
        collector.cancel()
    }

    @Test
    fun selectPreferredGatewayAddressPrioritizesIpv4AndSkipsUnscopedLinkLocal() {
        val linkLocalV6 = java.net.InetAddress.getByName("fe80::de92:72ff:fea2:2262")
        val ipv4Gw = java.net.InetAddress.getByName("172.18.0.1")
        val anyV4 = java.net.InetAddress.getByName("0.0.0.0")
        val globalV6 = java.net.InetAddress.getByName("2001:db8::1")

        assertEquals(
            ipv4Gw,
            WifiRadioEngine.selectPreferredGatewayAddress(listOf(linkLocalV6, ipv4Gw))
        )
        assertEquals(
            ipv4Gw,
            WifiRadioEngine.selectPreferredGatewayAddress(listOf(anyV4, linkLocalV6, ipv4Gw))
        )
        assertNull(WifiRadioEngine.selectPreferredGatewayAddress(listOf(linkLocalV6)))
        assertEquals(
            globalV6,
            WifiRadioEngine.selectPreferredGatewayAddress(listOf(linkLocalV6, globalV6))
        )
    }
}
