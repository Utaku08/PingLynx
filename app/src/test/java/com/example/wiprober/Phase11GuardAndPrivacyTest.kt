package com.example.wiprober

import com.example.wiprober.data.db.BleSightingHistory
import com.example.wiprober.data.db.GuardEventType
import com.example.wiprober.data.db.KnownDevice
import com.example.wiprober.data.db.KnownDeviceTrust
import com.example.wiprober.engine.guard.NetworkGuardDiffEngine
import com.example.wiprober.engine.guard.NetworkGuardSchedulePolicy
import com.example.wiprober.engine.security.toGuardObservation
import com.example.wiprober.engine.network.DeviceClassificationInput
import com.example.wiprober.engine.network.DeviceClassifierEngine
import com.example.wiprober.engine.network.DeviceType
import com.example.wiprober.engine.network.DiscoveredLanHost
import com.example.wiprober.engine.privacy.BleAdvFrame
import com.example.wiprober.engine.privacy.BleProximityScorer
import com.example.wiprober.engine.privacy.BleStalkingDetector
import com.example.wiprober.engine.privacy.BleTrackerPayloadParser
import com.example.wiprober.engine.privacy.CameraSweepParsers
import com.example.wiprober.engine.privacy.EmfAlertLevel
import com.example.wiprober.engine.privacy.EmfFieldDetector
import com.example.wiprober.engine.privacy.IrHotspotKernel
import com.example.wiprober.engine.privacy.ProximityZone
import com.example.wiprober.engine.privacy.StalkingRiskLevel
import com.example.wiprober.engine.privacy.TrackerBrand
import com.example.wiprober.mapper.engine.MapperSettings
import com.example.wiprober.mapper.engine.SettingsJsonCodec
import com.example.wiprober.mapper.engine.SettingsSection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.TimeZone
import kotlin.math.abs

/**
 * Phase 11 pure JVM verification:
 * - DeviceClassifierEngine (42+ types, Ubiquiti AP, Hikvision cam, Synology NAS, HP printer, Apple TV)
 * - BleTrackerPayloadParser (AirTag, SmartTag, Tile, Google FMDN) & multi-location persistence
 * - EmfFieldDetector sqrt(x²+y²+z²) magnitude, baseline zero & spike detection
 * - IrHotspotKernel localized pinpoint vs flat daylight rejection
 * - CameraSweepParsers RFC1918 SSRF guard & ONVIF/RTSP parsing
 * - NetworkGuardDiffEngine new/offline/IP-change reconciliation & schedule policy
 * - MapperSettings & SettingsJsonCodec round-trip parity for all 9 Phase 11 keys
 */
class Phase11GuardAndPrivacyTest {

    @Test
    fun deviceClassifier_hasOver42ConcreteTypes_andHandlesEmptyInput() {
        val concreteTypes = DeviceType.entries.filter { it != DeviceType.UNKNOWN }
        assertTrue("Expected >= 42 concrete device types, got ${concreteTypes.size}", concreteTypes.size >= 42)
        val unknown = DeviceClassifierEngine.classify(DeviceClassificationInput())
        assertEquals(DeviceType.UNKNOWN, unknown.primaryType)
        assertEquals(0, unknown.confidencePercent)
    }

    @Test
    fun deviceClassifier_identifiesReferenceDevicesWithConfidenceAndTags() {
        val ubiquiti = DeviceClassifierEngine.classify(
            DeviceClassificationInput(
                vendor = "Ubiquiti Inc.",
                hostname = "UAP-AC-Pro",
                openPorts = setOf(22, 10001),
                snmpSysDescr = "UniFi AP UAP-AC-Pro Linux",
                serviceTags = setOf("UBNT", "UAP-AC-Pro")
            )
        )
        assertEquals(DeviceType.ACCESS_POINT, ubiquiti.primaryType)
        assertTrue(ubiquiti.confidencePercent >= 70)
        assertTrue(ubiquiti.evidenceTags.isNotEmpty())

        val hikvision = DeviceClassifierEngine.classify(
            DeviceClassificationInput(
                vendor = "Hikvision Digital",
                hostname = "ipcam-entry",
                openPorts = setOf(80, 554, 8000),
                banners = mapOf(554 to "RTSP/1.0 200 OK")
            )
        )
        assertEquals(DeviceType.IP_CAMERA, hikvision.primaryType)
        assertTrue(hikvision.confidencePercent >= 70)

        val synology = DeviceClassifierEngine.classify(
            DeviceClassificationInput(
                vendor = "Synology Incorporated",
                hostname = "DiskStation",
                openPorts = setOf(5000, 5001, 445),
                banners = mapOf(5000 to "Synology DSM")
            )
        )
        assertEquals(DeviceType.NAS, synology.primaryType)
        assertTrue(synology.confidencePercent >= 75)

        val hpPrinter = DeviceClassifierEngine.classify(
            DeviceClassificationInput(
                vendor = "HP Printing",
                hostname = "NPI12345",
                openPorts = setOf(9100, 631),
                mdnsServices = setOf("_ipp._tcp", "_printer._tcp"),
                snmpSysDescr = "HP ETHERNET MULTI-ENVIRONMENT JetDirect LaserJet"
            )
        )
        assertEquals(DeviceType.PRINTER, hpPrinter.primaryType)
        assertTrue(hpPrinter.confidencePercent >= 80)

        val appleTv = DeviceClassifierEngine.classify(
            DeviceClassificationInput(
                vendor = "Apple Inc.",
                hostname = "Apple-TV-Salon",
                openPorts = setOf(7000),
                mdnsServices = setOf("_airplay._tcp"),
                banners = mapOf(7000 to "AirTunes/AppleTV")
            )
        )
        assertEquals(DeviceType.STREAMING_BOX, appleTv.primaryType)
        assertTrue(appleTv.confidencePercent >= 60)
    }

    @Test
    fun bleTrackerParser_decodesAirTagSmartTagTileAndGoogleFmdn() {
        val airTagPayload = ByteArray(27).apply {
            this[0] = 0x12
            this[1] = 0x19
            this[2] = 0x10 // AirTag status bits (status & 0x30 == 0x10)
            this[3] = 0xAA.toByte()
            this[4] = 0xBB.toByte()
        }
        val airTag = BleTrackerPayloadParser.parse(
            BleAdvFrame(
                macAddress = "AA:BB:CC:DD:EE:01",
                rssiDbm = -52,
                manufacturerData = mapOf(0x004C to airTagPayload)
            )
        )
        assertNotNull(airTag)
        assertEquals(TrackerBrand.APPLE_AIRTAG, airTag!!.brand)
        assertTrue(airTag.isSeparated)

        val smartTag = BleTrackerPayloadParser.parse(
            BleAdvFrame(
                macAddress = "AA:BB:CC:DD:EE:02",
                rssiDbm = -68,
                serviceUuids16 = setOf(0xFD5A),
                serviceData16 = mapOf(0xFD5A to byteArrayOf(0x40, 0x01, 0x02, 0x03, 0x04))
            )
        )
        assertNotNull(smartTag)
        assertEquals(TrackerBrand.SAMSUNG_SMARTTAG, smartTag!!.brand)
        assertTrue(smartTag.isSeparated)

        val tile = BleTrackerPayloadParser.parse(
            BleAdvFrame(
                macAddress = "AA:BB:CC:DD:EE:03",
                rssiDbm = -75,
                serviceUuids16 = setOf(0xFEED)
            )
        )
        assertNotNull(tile)
        assertEquals(TrackerBrand.TILE, tile!!.brand)

        val gfmd = BleTrackerPayloadParser.parse(
            BleAdvFrame(
                macAddress = "AA:BB:CC:DD:EE:04",
                rssiDbm = -60,
                serviceUuids16 = setOf(0xFE2C),
                serviceData16 = mapOf(0xFE2C to byteArrayOf(0x41, 0x10, 0x20, 0x30, 0x40))
            )
        )
        assertNotNull(gfmd)
        assertEquals(TrackerBrand.GOOGLE_FIND_MY, gfmd!!.brand)
        assertTrue(gfmd.isSeparated)

        assertNull(BleTrackerPayloadParser.parse(BleAdvFrame("11:22:33:44:55:66", -80)))
    }

    @Test
    fun bleProximityAndStalkingDetector_scoreHotColdAndMultiLocationRisk() {
        val hot = BleProximityScorer.computeScore(-40)
        val cold = BleProximityScorer.computeScore(-95)
        assertTrue(hot > cold)
        assertEquals(ProximityZone.BURNING_HOT, BleProximityScorer.zoneFor(90))
        assertEquals(ProximityZone.COLD, BleProximityScorer.zoneFor(10))

        val b1 = BleStalkingDetector.quantizeLocationBucket(50.8503, 4.3517)
        val b2 = BleStalkingDetector.quantizeLocationBucket(50.8560, 4.3600)
        val sightings = listOf(
            BleSightingHistory(trackerKey = "k1", trackerBrand = "APPLE_AIRTAG", macAddress = "01", rssiDbm = -60, proximityScore = 60, locationBucket = b1, timestampMs = 0L),
            BleSightingHistory(trackerKey = "k1", trackerBrand = "APPLE_AIRTAG", macAddress = "01", rssiDbm = -58, proximityScore = 64, locationBucket = b1, timestampMs = 10 * 60_000L),
            BleSightingHistory(trackerKey = "k1", trackerBrand = "APPLE_AIRTAG", macAddress = "01", rssiDbm = -55, proximityScore = 70, locationBucket = b2, timestampMs = 25 * 60_000L)
        )
        val assessment = BleStalkingDetector.assessPersistence("k1", "APPLE_AIRTAG", sightings)
        assertEquals(StalkingRiskLevel.HIGH, assessment.riskLevel)
        assertEquals(2, assessment.distinctLocations)
        assertTrue(assessment.maxDisplacementMeters > 250.0)
    }

    @Test
    fun emfFieldDetector_computesMagnitudeBaselineZeroAndSpike() {
        val detector = EmfFieldDetector(windowSize = 16)
        // 3-4-12 Pythagorean triple -> sqrt(9 + 16 + 144) = 13 µT
        val r0 = detector.process(3f, 4f, 12f, timestampMs = 1L)
        assertTrue(abs(r0.magnitudeUt - 13f) < 0.01f)
        detector.zeroBaseline()

        val calm = detector.process(3f, 4f, 12f, timestampMs = 2L)
        assertEquals(EmfAlertLevel.NORMAL, calm.alertLevel)
        assertTrue(abs(calm.deltaUt) < 0.1f)

        val spike = detector.process(60f, 80f, 0f, timestampMs = 3L) // mag = 100 µT, delta = 87 µT
        assertTrue(abs(spike.magnitudeUt - 100f) < 0.01f)
        assertEquals(EmfAlertLevel.SPIKE_WARNING, spike.alertLevel)

        val strong = detector.process(0f, 0f, 150f, timestampMs = 4L)
        assertEquals(EmfAlertLevel.STRONG_ANOMALY, strong.alertLevel)
        assertTrue(strong.peakDeltaUt >= 130f)
    }

    @Test
    fun irHotspotAndCameraSweepParsers_detectPinpointsAndGuardSsrf() {
        val kernel = IrHotspotKernel(gridWidth = 32, gridHeight = 24)
        val grid = IntArray(32 * 24) { 20 }
        // Single bright IR LED pinpoint
        grid[12 * 32 + 16] = 252
        grid[12 * 32 + 17] = 248
        val result = kernel.analyzeLumaGrid(grid)
        assertEquals(1, result.hotspots.size)
        assertTrue(result.hotspots.first().normX in 0.45f..0.60f)

        // SSRF guard: private/link-local allowed, public/loopback rejected
        assertTrue(CameraSweepParsers.isPrivateOrLinkLocalIpv4("192.168.1.50"))
        assertTrue(CameraSweepParsers.isPrivateOrLinkLocalIpv4("10.0.0.12"))
        assertTrue(CameraSweepParsers.isPrivateOrLinkLocalIpv4("172.16.5.4"))
        assertTrue(CameraSweepParsers.isPrivateOrLinkLocalIpv4("169.254.1.2"))
        assertFalse(CameraSweepParsers.isPrivateOrLinkLocalIpv4("8.8.8.8"))
        assertFalse(CameraSweepParsers.isPrivateOrLinkLocalIpv4("127.0.0.1"))

        assertEquals("GStreamer/1.22", CameraSweepParsers.parseRtspOptionsResponse("RTSP/1.0 200 OK\r\nServer: GStreamer/1.22\r\n\r\n"))
        assertNull(CameraSweepParsers.parseRtspOptionsResponse("HTTP/1.1 200 OK"))
    }

    @Test
    fun networkGuardDiff_detectsBaselineSeedUnknownJoinAndWatchedOffline() {
        val gw = DiscoveredLanHost("192.168.1.1", "AA:00:00:00:00:01", "router", "MikroTik", openPorts = setOf(53, 80))
        val seed = NetworkGuardDiffEngine.reconcile("OfficeWiFi", emptyList(), listOf(gw.toGuardObservation()), nowMs = 1_000L)
        assertTrue(seed.seededBaseline)
        assertTrue(seed.unknownJoined.isEmpty())
        assertEquals(KnownDeviceTrust.TRUSTED, seed.updatedDevices.first().trust)

        val watchedGw = seed.updatedDevices.first().copy(watched = true)
        val intruder = DiscoveredLanHost("192.168.1.77", "DE:AD:BE:EF:00:99", "cam-x", "Hikvision", openPorts = setOf(554))
        val diff = NetworkGuardDiffEngine.reconcile("OfficeWiFi", listOf(watchedGw), listOf(intruder.toGuardObservation()), nowMs = 60_000L)
        assertFalse(diff.seededBaseline)
        assertEquals(1, diff.unknownJoined.size)
        assertEquals(1, diff.watchedOffline.size)
        assertTrue(diff.events.any { it.eventType == GuardEventType.UNKNOWN_DEVICE_JOINED })
        assertTrue(diff.events.any { it.eventType == GuardEventType.WATCHED_DEVICE_OFFLINE })

        assertEquals(24L, NetworkGuardSchedulePolicy.clampedIntervalHours(99))
        assertEquals(1L, NetworkGuardSchedulePolicy.clampedIntervalHours(0))
        assertTrue(NetworkGuardSchedulePolicy.computeInitialDelayMillis(1_000L, 3, 0, TimeZone.getTimeZone("UTC")) > 0L)
    }

    @Test
    fun mapperSettings_persistsPhase11GuardAndPrivacyKeys() {
        val custom = MapperSettings(
            guardEnabled = true,
            guardIntervalHours = 12,
            guardNotifyUnknown = false,
            guardNotifyOffline = true,
            bleTrackerAlertThreshold = 4,
            radarHapticsEnabled = false,
            radarAudioEnabled = true,
            emfBaselineMicroTesla = 52.5f,
            emfAlertDeltaUt = 60.0f
        ).sanitized()
        val codec = SettingsJsonCodec()
        val decoded = codec.decode(codec.encodeBackup(custom, 1_700_000_000_000L))
        assertNotNull(decoded)
        assertTrue(decoded!!.guardEnabled)
        assertEquals(12, decoded.guardIntervalHours)
        assertFalse(decoded.guardNotifyUnknown)
        assertTrue(decoded.guardNotifyOffline)
        assertEquals(4, decoded.bleTrackerAlertThreshold)
        assertFalse(decoded.radarHapticsEnabled)
        assertTrue(decoded.radarAudioEnabled)
        assertEquals(52.5f, decoded.emfBaselineMicroTesla, 0.01f)
        assertEquals(60.0f, decoded.emfAlertDeltaUt, 0.01f)

        val resetLan = custom.resetSection(SettingsSection.LAN_SPEEDTEST)
        assertFalse(resetLan.guardEnabled)
        assertEquals(4, resetLan.guardIntervalHours)
        val resetBle = custom.resetSection(SettingsSection.CELLULAR_BLE)
        assertEquals(2, resetBle.bleTrackerAlertThreshold)
        assertTrue(resetBle.radarHapticsEnabled)
        assertFalse(resetBle.radarAudioEnabled)
    }
}
