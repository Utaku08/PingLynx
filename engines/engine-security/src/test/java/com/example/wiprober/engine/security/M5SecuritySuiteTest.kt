package com.example.wiprober.engine.security

import com.example.wiprober.core.dispatchers.DispatcherProvider
import com.example.wiprober.core.engine.DegradeCode
import com.example.wiprober.core.result.AppResult
import com.example.wiprober.core.result.ErrorCode
import com.example.wiprober.core.system.RuntimeAccessGuard
import com.example.wiprober.core.system.RuntimeAccessProbe
import com.example.wiprober.data.db.BleSightingHistory
import com.example.wiprober.data.db.GuardEventType
import com.example.wiprober.data.db.KnownDeviceTrust
import com.example.wiprober.data.db.NetworkGuardCodecs
import com.example.wiprober.data.db.NetworkGuardSchema
import com.example.wiprober.data.db.UnifiedV3Schema
import com.example.wiprober.engine.bus.DefaultEngineBus
import com.example.wiprober.engine.guard.GuardHostObservation
import com.example.wiprober.engine.guard.NetworkGuardDiffEngine
import com.example.wiprober.engine.guard.NetworkGuardSchedulePolicy
import com.example.wiprober.engine.privacy.BleAdvFrame
import com.example.wiprober.engine.privacy.BleProximityScorer
import com.example.wiprober.engine.privacy.BleStalkingDetector
import com.example.wiprober.engine.privacy.BleTrackerPayloadParser
import com.example.wiprober.engine.privacy.EmfAlertLevel
import com.example.wiprober.engine.privacy.EmfFieldDetector
import com.example.wiprober.engine.privacy.ProximitySessionTracker
import com.example.wiprober.engine.privacy.ProximityTrend
import com.example.wiprober.engine.privacy.StalkingRiskLevel
import com.example.wiprober.engine.privacy.TrackerBrand
import com.example.wiprober.engine.roaming.RawIe
import com.example.wiprober.engine.tools.VaultCipherBackend
import com.example.wiprober.engine.tools.VaultWifiEntry
import com.example.wiprober.engine.tools.WifiPasswordGenerator
import com.example.wiprober.engine.tools.WifiPasswordVault
import com.example.wiprober.mapper.engine.RfGridView
import com.example.wiprober.mapper.engine.tracking.CameraSessionCoordinator
import com.example.wiprober.mapper.engine.tracking.CameraXGateway
import com.example.wiprober.mapper.engine.tracking.VioAnalysisRequest
import java.security.SecureRandom
import java.util.TimeZone
import java.util.concurrent.Executor
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlin.math.abs
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Comprehensive pure-JVM M5 test suite (zero Mockito/Robolectric, zero network, zero Android framework). */
class M5SecuritySuiteTest {

    @Test
    fun wifiAuditor_scoresOpenWpa1TkipPmfOffWpsAndLeakageWithinBounds() {
        val auditor = WifiSecurityAuditor()
        val policies = KnownNetworkPolicy.parseFromSettingsCsv("CorpHQ=AA:BB:CC")
        val wpsIe = RawIe(221, byteArrayOf(0x00, 0x50, 0xF2.toByte(), 0x04, 0x10, 0x57, 0x00, 0x01, 0x00))
        val perimeter = listOf(Point2F(0f, 0f), Point2F(10f, 0f), Point2F(10f, 10f), Point2F(0f, 10f))
        val grid = object : RfGridView {
            override val cols = 2
            override val rows = 1
            override fun cellCenterX(col: Int) = if (col == 0) 5.0 else 16.0
            override fun cellCenterY(row: Int) = 5.0
            override fun rssiFloatAt(col: Int, row: Int) = -58f
        }
        val obs = listOf(
            AuditApObservation("AA:BB:CC:00:00:01", "CorpHQ", -55, 5180, "[WPA2-PSK-CCMP][MFPC][MFPR]", observedX = 5f, observedY = 5f),
            AuditApObservation("DE:AD:BE:00:00:02", "CorpHQ", -50, 2412, "[WEP][WPS]", listOf(wpsIe), observedX = 14f, observedY = 5f),
            AuditApObservation("11:22:33:00:00:03", "GuestOpen", -62, 2437, "[ESS]"),
            AuditApObservation("11:22:33:00:00:04", "LegacyWpa1", -68, 2462, "[WPA-PSK-TKIP]"),
            AuditApObservation("11:22:33:00:00:05", "LegacyWpa2Tkip", -70, 2412, "[WPA2-PSK-TKIP][MFPC][MFPR]"),
            AuditApObservation("11:22:33:00:00:06", "NoPmfWpa2", -65, 5200, "[WPA2-PSK-CCMP]")
        )
        val report = auditor.audit(obs, policies, perimeterPolygon = perimeter, leakageThresholdDbm = -72f, heatmapGrid = grid)
        val rules = report.findings.map { it.ruleId }.toSet()

        assertTrue(SecurityRuleId.ROGUE_AP_UNEXPECTED_OUI in rules)
        assertTrue(SecurityRuleId.EVIL_TWIN_CRYPTO_DOWNGRADE in rules)
        assertTrue(SecurityRuleId.WEAK_CRYPTO_WEP in rules)
        assertTrue(SecurityRuleId.WEAK_CRYPTO_OPEN in rules)
        assertTrue(SecurityRuleId.WEAK_CRYPTO_WPA1 in rules)
        assertTrue(SecurityRuleId.WEAK_CRYPTO_TKIP in rules)
        assertTrue(SecurityRuleId.PMF_DISABLED in rules)
        assertTrue(SecurityRuleId.WPS_ACTIVE in rules)
        assertTrue(SecurityRuleId.PERIMETER_LEAKAGE in rules)
        assertTrue(report.riskScore in 75..100)
        assertEquals(RiskGrade.CRITICAL, report.riskGrade)
    }

    @Test
    fun wifiAuditor_cleanWpa3PmfRequiredHasZeroRisk() {
        val report = WifiSecurityAuditor().audit(
            observations = listOf(
                AuditApObservation("AA:BB:CC:00:00:10", "SecureHQ", -55, 5955, "[WPA3-SAE-CCMP][MFPC][MFPR]")
            ),
            knownPolicies = KnownNetworkPolicy.parseFromSettingsCsv("SecureHQ=AA:BB:CC")
        )
        assertTrue(report.findings.isEmpty())
        assertEquals(0, report.riskScore)
        assertEquals(RiskGrade.LOW, report.riskGrade)
    }

    @Test
    fun wifiAuditor_summaryOnlyHealthyLabelsDoNotCreateFalseAlerts() {
        val report = WifiSecurityAuditor().audit(
            observations = listOf(
                AuditApObservation("AA:BB:CC:00:00:21", "Home5G", -55, 5180, "WPA2"),
                AuditApObservation("AA:BB:CC:00:00:22", "Home6G", -58, 5955, "WPA3"),
                AuditApObservation("AA:BB:CC:00:00:23", "Mesh", -60, 2412, "WPA2_WPA3"),
                AuditApObservation("AA:BB:CC:00:00:24", "UnknownAp", -70, 2437, "UNKNOWN")
            )
        )
        assertEquals(0, report.findings.size)
        assertEquals(0, report.riskScore)
    }

    @Test
    fun bleTrackerParser_decodesAirTagSmartTagTileFmdnDultAndIgnoresUnknown() {
        val airTagBytes = ByteArray(27).apply {
            this[0] = 0x12; this[1] = 0x19; this[2] = 0x10
            this[3] = 0xA1.toByte(); this[4] = 0xB2.toByte(); this[5] = 0xC3.toByte()
        }
        val airTag = BleTrackerPayloadParser.parse(BleAdvFrame("00:00:00:00:00:01", -50, manufacturerData = mapOf(0x004C to airTagBytes)))
        assertEquals(TrackerBrand.APPLE_AIRTAG, airTag?.brand)
        assertTrue(airTag?.isSeparated == true)

        val nearbyFindMy = BleTrackerPayloadParser.parse(BleAdvFrame("00:00:00:00:00:02", -62, manufacturerData = mapOf(0x004C to byteArrayOf(0x12, 0x02))))
        assertEquals(TrackerBrand.APPLE_FIND_MY_ACCESSORY, nearbyFindMy?.brand)
        assertFalse(nearbyFindMy?.isSeparated ?: true)

        val smartTagSvc = BleTrackerPayloadParser.parse(
            BleAdvFrame("00:00:00:00:00:03", -58, serviceUuids16 = setOf(0xFD5A), serviceData16 = mapOf(0xFD5A to byteArrayOf(0xE0.toByte(), 1, 2, 3, 4)))
        )
        assertEquals(TrackerBrand.SAMSUNG_SMARTTAG, smartTagSvc?.brand)
        assertTrue(smartTagSvc?.isSeparated == true)

        val smartTagMfg = BleTrackerPayloadParser.parse(BleAdvFrame("00:00:00:00:00:04", -66, manufacturerData = mapOf(0x0075 to byteArrayOf(0x42, 0x0C))))
        assertEquals(TrackerBrand.SAMSUNG_SMARTTAG, smartTagMfg?.brand)

        val tileUuid = BleTrackerPayloadParser.parse(BleAdvFrame("00:00:00:00:00:05", -60, serviceUuids16 = setOf(0xFEED)))
        assertEquals(TrackerBrand.TILE, tileUuid?.brand)

        val tileSig = BleTrackerPayloadParser.parse(BleAdvFrame("00:00:00:00:00:06", -64, manufacturerData = mapOf(0x067C to byteArrayOf(1, 2, 3, 4))))
        assertEquals(TrackerBrand.TILE, tileSig?.brand)

        val fmdn = BleTrackerPayloadParser.parse(BleAdvFrame("00:00:00:00:00:07", -57, serviceData16 = mapOf(0xFE2C to byteArrayOf(0x41, 9, 8, 7, 6))))
        assertEquals(TrackerBrand.GOOGLE_FIND_MY, fmdn?.brand)
        assertTrue(fmdn?.isSeparated == true)

        val dult = BleTrackerPayloadParser.parse(BleAdvFrame("00:00:00:00:00:08", -61, serviceUuids16 = setOf(0xFCB2)))
        assertEquals(TrackerBrand.DULT_TRACKER, dult?.brand)

        assertNull(BleTrackerPayloadParser.parse(BleAdvFrame("00:00:00:00:00:09", -70, deviceName = "SmartTV")))

        val keyA = BleTrackerPayloadParser.privacySafeKey("apple:a1b2c3")
        assertEquals(16, keyA.length)
        assertEquals(keyA, BleTrackerPayloadParser.privacySafeKey("apple:a1b2c3"))
        assertNotEquals(keyA, BleTrackerPayloadParser.privacySafeKey("tile:11223344"))
    }

    @Test
    fun bleProximityAndStalkingDetector_trackTrendAndMultiLocationRisk() {
        val tracker = ProximitySessionTracker(alpha = 0.5)
        assertEquals(ProximityTrend.STEADY, tracker.update("t1", -80).third)
        assertEquals(ProximityTrend.APPROACHING, tracker.update("t1", -60).third)
        assertEquals(ProximityTrend.RECEDING, tracker.update("t1", -90).third)
        assertTrue(BleProximityScorer.computeScore(-40) > BleProximityScorer.computeScore(-90))

        val b1 = BleStalkingDetector.quantizeLocationBucket(50.8503, 4.3517)
        val b2 = BleStalkingDetector.quantizeLocationBucket(50.8560, 4.3600)
        assertEquals(StalkingRiskLevel.NONE, BleStalkingDetector.assessPersistence("k", "TILE", emptyList()).riskLevel)
        val low = BleStalkingDetector.assessPersistence(
            "k", "TILE",
            listOf(
                BleSightingHistory(trackerKey = "k", trackerBrand = "TILE", macAddress = "01", rssiDbm = -70, proximityScore = 40, locationBucket = b1, timestampMs = 0L),
                BleSightingHistory(trackerKey = "k", trackerBrand = "TILE", macAddress = "01", rssiDbm = -68, proximityScore = 45, locationBucket = b1, timestampMs = 10 * 60_000L),
                BleSightingHistory(trackerKey = "k", trackerBrand = "TILE", macAddress = "01", rssiDbm = -65, proximityScore = 50, locationBucket = b1, timestampMs = 20 * 60_000L)
            )
        )
        assertEquals(StalkingRiskLevel.LOW, low.riskLevel)

        val elevated = BleStalkingDetector.assessPersistence(
            "k", "TILE",
            listOf(
                BleSightingHistory(trackerKey = "k", trackerBrand = "TILE", macAddress = "01", rssiDbm = -70, proximityScore = 40, locationBucket = b1, timestampMs = 0L),
                BleSightingHistory(trackerKey = "k", trackerBrand = "TILE", macAddress = "01", rssiDbm = -65, proximityScore = 50, locationBucket = b2, timestampMs = 9 * 60_000L)
            )
        )
        assertEquals(StalkingRiskLevel.ELEVATED, elevated.riskLevel)
    }

    @Test
    fun emfFieldDetector_computesMagnitudeAlertsPeakHoldAndSafeNonFiniteInputs() {
        val emf = EmfFieldDetector(16)
        val base = emf.process(3f, 4f, 12f, 1_000L)
        assertTrue(abs(base.magnitudeUt - 13f) < 0.01f)
        emf.zeroBaseline()
        assertEquals(EmfAlertLevel.NORMAL, emf.process(3f, 4f, 12f, 1_100L).alertLevel)

        val elevated = emf.process(40f, 0f, 0f, 1_200L)
        assertTrue(elevated.deltaUt > 20f)
        val spike = emf.process(100f, 0f, 0f, 1_300L)
        assertTrue(spike.alertLevel == EmfAlertLevel.SPIKE_WARNING || spike.alertLevel == EmfAlertLevel.STRONG_ANOMALY)
        val strong = emf.process(250f, 0f, 0f, 1_400L)
        assertEquals(EmfAlertLevel.STRONG_ANOMALY, strong.alertLevel)
        assertTrue(strong.peakDeltaUt >= 200f)

        emf.resetPeak()
        val safe = emf.process(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, 1_500L)
        assertEquals(0f, safe.magnitudeUt, 0.001f)
    }

    @Test
    fun missingHardware_setsDegradedWithoutCrashing() = runBlocking {
        val deniedProbe = FakeProbe(cameraFeature = false, cameraGranted = false)
        val guard = RuntimeAccessGuard(deniedProbe)
        val engine = DefaultSecurityEngine(engineBus = DefaultEngineBus(), accessGuard = guard, dispatchers = unconfinedDispatchers)
        engine.start()
        engine.startEmf()
        engine.startBleTrackerWatch()
        assertEquals(DegradeCode.HARDWARE_UNAVAILABLE, engine.data.value.emfDegraded?.code)
        assertEquals(DegradeCode.HARDWARE_UNAVAILABLE, engine.data.value.bleDegraded?.code)
        engine.stop()

        val coordinator = CameraSessionCoordinator(guard, FakeGateway(), unconfinedDispatchers)
        val req = VioAnalysisRequest(160, 120, 10, Executor { it.run() }) { it.close() }
        val res = coordinator.acquireForIr(req)
        assertTrue(res is AppResult.Failure && res.code == ErrorCode.HARDWARE_UNAVAILABLE)

        val permDenied = CameraSessionCoordinator(RuntimeAccessGuard(FakeProbe(cameraFeature = true, cameraGranted = false)), FakeGateway(), unconfinedDispatchers)
        val permRes = permDenied.acquireForIr(req)
        assertTrue(permRes is AppResult.Failure && permRes.code == ErrorCode.PERMISSION_DENIED)
    }

    @Test
    fun vaultAesGcm_roundTripsDetectsTamperingAndEnforcesPinLockout() {
        val backend = JvmAesGcmVaultBackend()
        var nowMs = 1_000L
        val vault = WifiPasswordVault(backend, autoLockMs = 30_000L, clockMs = { nowMs })

        assertFalse(vault.configurePin("123"))
        assertTrue(vault.configurePin("135790"))
        assertTrue(vault.isPinConfigured())

        repeat(5) { assertFalse(vault.unlock("999999")) }
        assertTrue(vault.remainingLockoutMs() >= 59_000L)
        assertFalse(vault.unlock("135790"))

        repeat(3) {
            nowMs += 61_000L
            assertFalse(vault.unlock("888888"))
        }
        assertTrue(vault.remainingLockoutMs() >= 299_000L)

        nowMs += 301_000L
        assertTrue(vault.unlock("135790"))
        val entry = VaultWifiEntry(id = "v1", ssid = "LabWiFi", password = "TopSecretValue!42", locationNote = "Rack A")
        assertFalse(entry.toString().contains("TopSecretValue!42"))
        assertTrue(vault.upsertEntry(entry))
        assertEquals("TopSecretValue!42", vault.listEntries()?.singleOrNull()?.password)
        assertFalse(vault.exportRedactedSummaries().toString().contains("TopSecretValue!42"))

        // Tamper with ciphertext -> GCM authentication tag fails -> loadDecrypted returns null
        backend.corruptFirstByte("vault_wifi_entries_v1")
        assertNull(backend.loadDecrypted("vault_wifi_entries_v1"))

        assertTrue(vault.deleteEntry("v1"))
        assertTrue(vault.listEntries()?.isEmpty() == true)

        nowMs += 35_000L
        assertFalse(vault.isUnlocked())
        assertNull(vault.listEntries())

        val pw = WifiPasswordGenerator.generatePassword(20, includeSymbols = true)
        assertEquals(20, pw.length)
        assertTrue(WifiPasswordGenerator.estimateEntropyBits(pw) >= 80.0)
    }

    @Test
    fun networkGuardDiff_reconcilesAllEventsAndMatchesUnifiedV3Schema() {
        val gw = GuardHostObservation("192.168.10.1", "AA:BB:CC:00:00:01", "gw", "Ubiquiti", "ROUTER", 95)
        val seed = NetworkGuardDiffEngine.reconcile("Office", emptyList(), listOf(gw), 1_000L)
        assertTrue(seed.seededBaseline)
        assertEquals(KnownDeviceTrust.TRUSTED, seed.updatedDevices.single().trust)

        val watchedOffline = seed.updatedDevices.single().copy(watched = true, isOnline = false)
        val backOnlineChanged = GuardHostObservation("192.168.10.254", "aa:bb:cc:00:00:01", "gw", "Ubiquiti", "FIREWALL", 90)
        val intruder = GuardHostObservation("192.168.10.99", "DE:AD:BE:EF:00:01", "cam", "Hikvision", "IP_CAMERA", 80)

        val diff = NetworkGuardDiffEngine.reconcile("Office", listOf(watchedOffline), listOf(backOnlineChanged, intruder), 2_000L)
        val types = diff.events.map { it.eventType }.toSet()
        assertTrue(GuardEventType.WATCHED_DEVICE_ONLINE in types)
        assertTrue(GuardEventType.IP_CHANGED in types)
        assertTrue(GuardEventType.DEVICE_TYPE_CHANGED in types)
        assertTrue(GuardEventType.UNKNOWN_DEVICE_JOINED in types)

        assertEquals("aa:bb:cc:00:00:01".uppercase(), NetworkGuardCodecs.normalizeMacOrKey("aa:bb:cc:00:00:01"))
        assertEquals(1L, NetworkGuardSchedulePolicy.clampedIntervalHours(0))
        assertEquals(24L, NetworkGuardSchedulePolicy.clampedIntervalHours(48))
        assertTrue(NetworkGuardSchedulePolicy.computeInitialDelayMillis(1_000L, 4, 30, TimeZone.getTimeZone("UTC")) > 0L)

        // Verify Network Guard tables live strictly in unified v3 schema (zero ad-hoc CREATE TABLE)
        val ddl = UnifiedV3Schema.MIGRATION_2_TO_3.joinToString("\n")
        assertTrue(ddl.contains(NetworkGuardSchema.TABLE_KNOWN_DEVICES))
        assertTrue(ddl.contains(NetworkGuardSchema.TABLE_GUARD_EVENTS))
        assertTrue(ddl.contains(NetworkGuardSchema.TABLE_BLE_SIGHTINGS))
        assertTrue(ddl.contains("idx_known_devices_ssid_seen"))
        assertTrue(ddl.contains("idx_guard_events_ts"))
        assertTrue(ddl.contains("idx_ble_sightings_key_ts"))
    }

    /** Pure-JVM AES-256-GCM backend mirroring AndroidKeystoreVaultBackend framing (1B ivLen + IV + CT+tag). */
    private class JvmAesGcmVaultBackend : VaultCipherBackend {
        private val key: SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        private val rng = SecureRandom()
        private val store = HashMap<String, ByteArray>()

        override fun saveEncrypted(key: String, plain: ByteArray) {
            val iv = ByteArray(12).also { rng.nextBytes(it) }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
                init(Cipher.ENCRYPT_MODE, this@JvmAesGcmVaultBackend.key, GCMParameterSpec(128, iv))
            }
            val ct = cipher.doFinal(plain)
            store[key] = ByteArray(1 + iv.size + ct.size).apply {
                this[0] = iv.size.toByte()
                System.arraycopy(iv, 0, this, 1, iv.size)
                System.arraycopy(ct, 0, this, 1 + iv.size, ct.size)
            }
        }

        override fun loadDecrypted(key: String): ByteArray? {
            val packed = store[key] ?: return null
            return runCatching {
                val ivLen = packed[0].toInt() and 0xFF
                val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
                    init(Cipher.DECRYPT_MODE, this@JvmAesGcmVaultBackend.key, GCMParameterSpec(128, packed.copyOfRange(1, 1 + ivLen)))
                }
                cipher.doFinal(packed.copyOfRange(1 + ivLen, packed.size))
            }.getOrNull()
        }

        override fun remove(key: String) { store.remove(key)?.fill(0) }
        override fun hasKey(key: String): Boolean = store.containsKey(key)
        fun corruptFirstByte(key: String) { store[key]?.let { if (it.size > 15) it[it.size - 1] = (it[it.size - 1].toInt() xor 0xFF).toByte() } }
    }

    private class FakeProbe(private val cameraFeature: Boolean, private val cameraGranted: Boolean) : RuntimeAccessProbe {
        override val sdkInt = 34
        override fun hasSystemFeature(feature: String) = cameraFeature
        override fun isPermissionGranted(permission: String) = cameraGranted
        override fun isWifiEnabled() = true
        override fun isLocationEnabled() = true
        override fun isBluetoothEnabled() = false
        override fun hasUsageStatsAccess() = false
        override fun canDrawOverlays() = false
    }

    private class FakeGateway : CameraXGateway {
        override suspend fun bindSingleSession(lifecycleToken: Any, previewSurface: Any?, vioRequest: VioAnalysisRequest?) = AppResult.Success(Unit)
        override suspend fun unbindAll() = AppResult.Success(Unit)
    }

    private val unconfinedDispatchers = object : DispatcherProvider {
        override val main: CoroutineDispatcher = Dispatchers.Unconfined
        override val io: CoroutineDispatcher = Dispatchers.Unconfined
        override val default: CoroutineDispatcher = Dispatchers.Unconfined
    }
}
