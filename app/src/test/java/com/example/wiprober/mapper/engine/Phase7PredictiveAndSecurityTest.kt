package com.example.wiprober.mapper.engine

import com.example.wiprober.core.dispatchers.FixedDispatcherProvider
import com.example.wiprober.engine.predictive.ApCatalog
import com.example.wiprober.engine.predictive.PlacedAp
import com.example.wiprober.engine.predictive.PredictiveConfig
import com.example.wiprober.engine.predictive.WallAttenuationEngine
import com.example.wiprober.engine.predictive.WallMaterial
import com.example.wiprober.engine.predictive.WallSegment
import com.example.wiprober.engine.radio.ChannelApObservation
import com.example.wiprober.engine.radio.ChannelRatingEngine
import com.example.wiprober.engine.roaming.RawIe
import com.example.wiprober.engine.security.AuditApObservation
import com.example.wiprober.engine.security.KnownNetworkPolicy
import com.example.wiprober.engine.security.Point2F
import com.example.wiprober.engine.security.RiskGrade
import com.example.wiprober.engine.security.SecurityRuleId
import com.example.wiprober.engine.security.WifiSecurityAuditor
import com.google.gson.Gson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Deterministic Phase 7 JVM unit tests: predictive RF, directional beam, wall loss, security audit & channel rating. */
class Phase7PredictiveAndSecurityTest {

    private val engine = WallAttenuationEngine(FixedDispatcherProvider(Dispatchers.Unconfined))

    @Test
    fun u7OutdoorDirectionalFrontBackRollOffEnforces20dBRejection() = runBlocking {
        val u7Outdoor = ApCatalog.U7_OUTDOOR
        val ap = PlacedAp("dir-1", u7Outdoor, x = 10f, y = 10f, heightM = 1.2f, azimuthDeg = 0f, band = RfBand.GHZ_5)
        val bounds = HeatmapBounds(4.0, 9.5, 16.0, 10.5)
        val cfg = PredictiveConfig(cellSizeM = 1.0, receiverHeightM = 1.2f, enforceEtsiBelgium = true)

        val res = engine.solve(bounds, listOf(ap), emptyList(), cfg)
        // Bounds cols: 12 cells (x = 4.5 .. 15.5). Front at x=15.5 (d=5.5), back at x=4.5 (d=5.5)
        val frontRssi = res.grid.rssiAt(11, 0)
        val backRssi = res.grid.rssiAt(0, 0)
        val diff = frontRssi - backRssi

        assertEquals(20.0, diff, 0.5)
        assertEquals(19.0f, res.totalPoeWatts, 1e-3f)
        assertEquals(23.0f, u7Outdoor.effectiveEirpDbm(RfBand.GHZ_5, enforceEtsiBelgium = true) ?: 0f, 1e-3f)
    }

    @Test
    fun multiWallRaycastAppliesExactAttenuationLossInDb() = runBlocking {
        val ap = PlacedAp("ap-w", ApCatalog.U7_LR, x = 0.5f, y = 0.5f, heightM = 1.2f, band = RfBand.GHZ_5)
        val bounds = HeatmapBounds(0.0, 0.0, 10.0, 1.0)
        val cfg = PredictiveConfig(cellSizeM = 1.0, receiverHeightM = 1.2f, enforceEtsiBelgium = true)

        val freeSpace = engine.solve(bounds, listOf(ap), emptyList(), cfg)
        val concreteWall = listOf(WallSegment(5.0f, -2.0f, 5.0f, 3.0f, WallMaterial.BETON))
        val metalWall = listOf(WallSegment(5.0f, -2.0f, 5.0f, 3.0f, WallMaterial.METAL_RACK))
        val concreteAndSteel = listOf(
            WallSegment(4.0f, -2.0f, 4.0f, 3.0f, WallMaterial.BETON),
            WallSegment(6.0f, -2.0f, 6.0f, 3.0f, WallMaterial.BAC_ACIER)
        )

        val resConcrete = engine.solve(bounds, listOf(ap), concreteWall, cfg)
        val resMetal = engine.solve(bounds, listOf(ap), metalWall, cfg)
        val resBoth = engine.solve(bounds, listOf(ap), concreteAndSteel, cfg)

        // Same side of wall (x = 2.5): zero loss
        assertEquals(0.0, freeSpace.grid.rssiAt(2, 0) - resConcrete.grid.rssiAt(2, 0), 0.05)
        // Beyond wall (x = 8.5): exact material loss
        assertEquals(12.0, freeSpace.grid.rssiAt(8, 0) - resConcrete.grid.rssiAt(8, 0), 0.05)
        assertEquals(15.0, freeSpace.grid.rssiAt(8, 0) - resMetal.grid.rssiAt(8, 0), 0.05)
        assertEquals(32.0, freeSpace.grid.rssiAt(8, 0) - resBoth.grid.rssiAt(8, 0), 0.05)
    }

    @Test
    fun solverCompletes12VirtualApsUnder30MsBudget() = runBlocking {
        val aps = (0 until 12).map { i ->
            PlacedAp(
                id = "ap-$i",
                profile = if (i % 3 == 0) ApCatalog.U7_OUTDOOR else ApCatalog.U7_PRO,
                x = (i % 4) * 10f + 5f,
                y = (i / 4) * 10f + 5f,
                azimuthDeg = (i * 45f) % 360f,
                band = RfBand.GHZ_5
            )
        }
        val walls = listOf(
            WallSegment(12f, 0f, 12f, 30f, WallMaterial.METAL_RACK),
            WallSegment(28f, 0f, 28f, 30f, WallMaterial.BETON)
        )
        val bounds = HeatmapBounds(0.0, 0.0, 40.0, 30.0)
        val cfg = PredictiveConfig(cellSizeM = 1.0, maxGridCells = 1200)

        // Warmup once for JIT before asserting budget
        engine.solve(bounds, aps, walls, cfg)
        val res = engine.solve(bounds, aps, walls, cfg)

        assertTrue("Expected solver < 30 ms for 12 APs, got ${res.computeTimeMs} ms", res.computeTimeMs < 30f)
        assertTrue(res.totalPoeWatts > 200f)
        assertTrue(res.coveragePctAboveThreshold in 0f..100f)
    }

    @Test
    fun securityAuditorDetectsRogueApWepWpsAndPerimeterLeakage() {
        val auditor = WifiSecurityAuditor()
        val policy = KnownNetworkPolicy(
            ssid = "CorpWiFi",
            allowedOuis = setOf("AA:BB:CC"),
            expectedMinSecurity = com.example.wiprober.engine.security.SecurityTier.WPA2_AES,
            requirePmf = true
        )
        val wpsIe = RawIe(
            id = 221,
            bytes = byteArrayOf(
                0x00, 0x50, 0xF2.toByte(), 0x04, // WSC OUI + type
                0x10, 0x57, 0x00, 0x01, 0x00    // AP Setup Locked = 0 (unlocked)
            )
        )
        val perimeter = listOf(Point2F(0f, 0f), Point2F(10f, 0f), Point2F(10f, 10f), Point2F(0f, 10f))
        val obs = listOf(
            AuditApObservation("DE:AD:BE:00:00:01", "CorpWiFi", -55, 5180, "[WEP][WPS]", listOf(wpsIe), observedX = 15f, observedY = 5f),
            AuditApObservation("AA:BB:CC:00:00:02", "CorpWiFi", -60, 5220, "[WPA2-PSK-CCMP][MFPC][MFPR]", emptyList(), observedX = 5f, observedY = 5f)
        )

        val report = auditor.audit(obs, listOf(policy), perimeterPolygon = perimeter, leakageThresholdDbm = -72f)
        val ruleIds = report.findings.map { it.ruleId }.toSet()

        assertTrue(SecurityRuleId.ROGUE_AP_UNEXPECTED_OUI in ruleIds)
        assertTrue(SecurityRuleId.EVIL_TWIN_CRYPTO_DOWNGRADE in ruleIds)
        assertTrue(SecurityRuleId.WEAK_CRYPTO_WEP in ruleIds)
        assertTrue(SecurityRuleId.WPS_ACTIVE in ruleIds)
        assertTrue(SecurityRuleId.PERIMETER_LEAKAGE in ruleIds)
        assertTrue(report.riskScore >= 75)
        assertEquals(RiskGrade.CRITICAL, report.riskGrade)
        assertTrue(report.remediations.isNotEmpty())
    }

    @Test
    fun channelRatingScoresCleanChannel5StarsAndCongestedLower() {
        val clean = ChannelRatingEngine.rateBand(RfBand.GHZ_2_4, emptyList())
        val ch1Clean = clean.ratings.first { it.channel == 1 }
        assertEquals(5.0f, ch1Clean.stars, 1e-4f)
        assertEquals(5, ch1Clean.wholeStars)

        val congestedObs = listOf(
            ChannelApObservation("00:11:22:33:44:01", "Net1", RfBand.GHZ_2_4, 1, 2412, 20, -45),
            ChannelApObservation("00:11:22:33:44:02", "Net2", RfBand.GHZ_2_4, 1, 2412, 20, -48),
            ChannelApObservation("00:11:22:33:44:03", "Net3", RfBand.GHZ_2_4, 3, 2422, 20, -50) // adjacent overlap on ch 1
        )
        val busy = ChannelRatingEngine.rateBand(RfBand.GHZ_2_4, congestedObs)
        val ch1Busy = busy.ratings.first { it.channel == 1 }
        val ch11Clean = busy.ratings.first { it.channel == 11 }

        assertTrue("Congested ch1 (${ch1Busy.stars}) must score below clean ch11 (${ch11Clean.stars})", ch1Busy.stars < ch11Clean.stars)
        assertEquals(11, busy.bestChannel?.channel)
        assertEquals(5.0f, ch11Clean.stars, 1e-4f)
        assertNotNull(busy.bestNonDfsChannel)
    }

    @Test
    fun phase7SettingsSanitizeAndRestoreLegacyJsonDefaults() {
        val clamped = MapperSettings(
            defaultWallAttenuationDb = 99f,
            targetCoverageDbm = -10,
            leakageThresholdDbm = -120
        ).sanitized()
        assertEquals(60f, clamped.defaultWallAttenuationDb, 1e-4f)
        assertEquals(-40, clamped.targetCoverageDbm)
        assertEquals(-95, clamped.leakageThresholdDbm)

        val legacyJson = """{"scanIntervalMs":1500}"""
        val restored = Gson().fromJson(legacyJson, MapperSettings::class.java).sanitized()
        assertTrue(restored.etsiPowerEnforcement)
        assertEquals(12.0f, restored.defaultWallAttenuationDb, 1e-4f)
        assertEquals(-65, restored.targetCoverageDbm)
        assertEquals(-72, restored.leakageThresholdDbm)
    }
}
