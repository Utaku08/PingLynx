package com.example.wiprober.engine.security

import com.example.wiprober.data.db.BleSightingHistory
import com.example.wiprober.data.db.GuardEventType
import com.example.wiprober.data.db.KnownDeviceTrust
import com.example.wiprober.engine.guard.GuardHostObservation
import com.example.wiprober.engine.guard.NetworkGuardDiffEngine
import com.example.wiprober.engine.guard.NetworkGuardSchedulePolicy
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
import com.example.wiprober.engine.roaming.RawIe
import com.example.wiprober.engine.tools.InMemoryVaultBackend
import com.example.wiprober.engine.tools.RouterDefaultGuideRepository
import com.example.wiprober.engine.tools.VaultWifiEntry
import com.example.wiprober.engine.tools.WifiPasswordGenerator
import com.example.wiprober.engine.tools.WifiPasswordVault
import com.example.wiprober.mapper.engine.RfGridView
import java.util.TimeZone
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure-JVM tests for M5 auditors, BLE tracker parsers, EMF/IR/CameraSweep SSRF, Guard diff, Vault & Router Guide. */
class SecurityAuditorsAndVaultTest {

    @Test
    fun wifiSecurityAuditor_detectsRogueEvilTwinWeakCryptoWpsAndGridLeakage() {
        val auditor = WifiSecurityAuditor()
        val policies = KnownNetworkPolicy.parseFromSettingsCsv("CorpWiFi=AA:BB:CC")
        val wpsIe = RawIe(221, byteArrayOf(0x00, 0x50, 0xF2.toByte(), 0x04, 0x10, 0x57, 0x00, 0x01, 0x00))
        val perimeter = listOf(Point2F(0f, 0f), Point2F(10f, 0f), Point2F(10f, 10f), Point2F(0f, 10f))
        val fakeGrid = object : RfGridView {
            override val cols: Int = 2
            override val rows: Int = 1
            override fun cellCenterX(col: Int): Double = if (col == 0) 5.0 else 15.0
            override fun cellCenterY(row: Int): Double = 5.0
            override fun rssiFloatAt(col: Int, row: Int): Float = -60f
        }
        val obs = listOf(
            AuditApObservation("DE:AD:BE:00:00:01", "CorpWiFi", -55, 5180, "[WEP][WPS]", listOf(wpsIe), observedX = 14f, observedY = 5f),
            AuditApObservation("AA:BB:CC:00:00:02", "CorpWiFi", -60, 5220, "[WPA2-PSK-CCMP][MFPC][MFPR]", observedX = 5f, observedY = 5f)
        )

        val report = auditor.audit(obs, policies, perimeterPolygon = perimeter, leakageThresholdDbm = -72f, heatmapGrid = fakeGrid)
        val rules = report.findings.map { it.ruleId }.toSet()
        assertTrue(SecurityRuleId.ROGUE_AP_UNEXPECTED_OUI in rules)
        assertTrue(SecurityRuleId.EVIL_TWIN_CRYPTO_DOWNGRADE in rules)
        assertTrue(SecurityRuleId.WEAK_CRYPTO_WEP in rules)
        assertTrue(SecurityRuleId.WPS_ACTIVE in rules)
        assertTrue(SecurityRuleId.PERIMETER_LEAKAGE in rules)
        assertEquals(RiskGrade.CRITICAL, report.riskGrade)
        assertTrue(report.riskScore in 75..100)
    }

    @Test
    fun bleTrackerParsers_decodeBrandsAndPersistenceRisk() {
        val airTagBytes = ByteArray(27).apply {
            this[0] = 0x12; this[1] = 0x19; this[2] = 0x10; this[3] = 0xAA.toByte(); this[4] = 0xBB.toByte()
        }
        val airTag = BleTrackerPayloadParser.parse(
            BleAdvFrame("AA:BB:CC:DD:EE:01", -52, manufacturerData = mapOf(0x004C to airTagBytes))
        )
        assertEquals(TrackerBrand.APPLE_AIRTAG, airTag?.brand)
        assertTrue(airTag?.isSeparated == true)

        val dult = BleTrackerPayloadParser.parse(
            BleAdvFrame("AA:BB:CC:DD:EE:02", -65, serviceUuids16 = setOf(0xFCB2))
        )
        assertEquals(TrackerBrand.DULT_TRACKER, dult?.brand)
        assertEquals(ProximityZone.BURNING_HOT, BleProximityScorer.zoneFor(90))

        val b1 = BleStalkingDetector.quantizeLocationBucket(50.8503, 4.3517)
        val b2 = BleStalkingDetector.quantizeLocationBucket(50.8560, 4.3600)
        val sightings = listOf(
            BleSightingHistory(trackerKey = "k1", trackerBrand = "APPLE_AIRTAG", macAddress = "01", rssiDbm = -60, proximityScore = 60, locationBucket = b1, timestampMs = 0L),
            BleSightingHistory(trackerKey = "k1", trackerBrand = "APPLE_AIRTAG", macAddress = "01", rssiDbm = -58, proximityScore = 64, locationBucket = b1, timestampMs = 10 * 60_000L),
            BleSightingHistory(trackerKey = "k1", trackerBrand = "APPLE_AIRTAG", macAddress = "01", rssiDbm = -55, proximityScore = 70, locationBucket = b2, timestampMs = 25 * 60_000L)
        )
        assertEquals(StalkingRiskLevel.HIGH, BleStalkingDetector.assessPersistence("k1", "APPLE_AIRTAG", sightings).riskLevel)
    }

    @Test
    fun emfIrAndCameraSweep_rejectPublicCidrsAndDetectPinpoint() {
        val emf = EmfFieldDetector(16)
        assertTrue(abs(emf.process(3f, 4f, 12f, 1L).magnitudeUt - 13f) < 0.01f)
        emf.zeroBaseline()
        assertEquals(EmfAlertLevel.SPIKE_WARNING, emf.process(60f, 80f, 0f, 2L).alertLevel)

        val kernel = IrHotspotKernel(32, 24)
        val grid = IntArray(32 * 24) { 20 }
        grid[12 * 32 + 16] = 252
        grid[12 * 32 + 17] = 248
        assertEquals(1, kernel.analyzeLumaGrid(grid).hotspots.size)

        assertTrue(CameraSweepParsers.parsePrivateCidr("8.8.8.8/24").isEmpty())
        assertTrue(CameraSweepParsers.parsePrivateCidr("127.0.0.1/32").isEmpty())
        assertEquals(2, CameraSweepParsers.parsePrivateCidr("192.168.1.0/30").size)
    }

    @Test
    fun networkGuardDiff_reconcilesBaselineUnknownAndOffline() {
        val gw = GuardHostObservation("192.168.1.1", "AA:00:00:00:00:01", "router", "MikroTik", "ROUTER", 90)
        val seed = NetworkGuardDiffEngine.reconcile("Office", emptyList(), listOf(gw), 1_000L)
        assertTrue(seed.seededBaseline)
        assertEquals(KnownDeviceTrust.TRUSTED, seed.updatedDevices.first().trust)

        val watchedGw = seed.updatedDevices.first().copy(watched = true)
        val rogue = GuardHostObservation("192.168.1.77", "DE:AD:BE:EF:00:99", "cam", "Hikvision", "IP_CAMERA", 85)
        val diff = NetworkGuardDiffEngine.reconcile("Office", listOf(watchedGw), listOf(rogue), 60_000L)
        assertTrue(diff.events.any { it.eventType == GuardEventType.UNKNOWN_DEVICE_JOINED })
        assertTrue(diff.events.any { it.eventType == GuardEventType.WATCHED_DEVICE_OFFLINE })
        assertEquals(24L, NetworkGuardSchedulePolicy.clampedIntervalHours(99))
        assertTrue(NetworkGuardSchedulePolicy.computeInitialDelayMillis(1_000L, 3, 0, TimeZone.getTimeZone("UTC")) > 0L)
    }

    @Test
    fun vaultAndRouterGuide_enforcePinLockRedactionAnd55PlusEntries() {
        var nowMs = 1_000L
        val vault = WifiPasswordVault(InMemoryVaultBackend(), autoLockMs = 60_000L, clockMs = { nowMs })
        assertTrue(vault.configurePin("246810"))
        repeat(5) { assertFalse(vault.unlock("000000")) }
        assertFalse(vault.unlock("246810")) // locked out

        nowMs += 61_000L
        assertTrue(vault.unlock("246810"))
        val entry = VaultWifiEntry(ssid = "Corp", password = "SuperSecretKey#99")
        assertFalse(entry.toString().contains("SuperSecretKey"))
        assertTrue(vault.upsertEntry(entry))
        assertFalse(vault.exportRedactedSummaries().toString().contains("SuperSecretKey"))

        nowMs += 65_000L
        assertFalse(vault.isUnlocked())
        assertNull(vault.listEntries())

        val generated = WifiPasswordGenerator.generatePassword(24, true)
        assertEquals(24, generated.length)
        assertTrue(RouterDefaultGuideRepository.ENTRIES.size >= 55)
        assertNotNull(RouterDefaultGuideRepository.search("proximus", "BE").firstOrNull())
    }
}
