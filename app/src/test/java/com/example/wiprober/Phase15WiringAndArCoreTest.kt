package com.example.wiprober

import com.example.wiprober.engine.ai.LlmBackend
import com.example.wiprober.mapper.engine.AppLanguage
import com.example.wiprober.mapper.engine.MapperSettings
import com.example.wiprober.mapper.engine.MapperSettingsRepository
import com.example.wiprober.mapper.engine.MapperSettingsStore
import com.example.wiprober.mapper.engine.SettingsJsonCodec
import com.example.wiprober.mapper.engine.SettingsPreset
import com.example.wiprober.mapper.engine.TrackingMode
import com.example.wiprober.mapper.engine.tracking.ArCoreAvailability
import com.example.wiprober.mapper.engine.tracking.Pose2D
import com.example.wiprober.mapper.engine.tracking.ProviderHealth
import com.example.wiprober.mapper.engine.tracking.ProviderStatus
import com.example.wiprober.mapper.engine.tracking.TrackingDiagnostics
import com.example.wiprober.mapper.engine.tracking.TrackingFallbackReason
import com.example.wiprober.mapper.engine.tracking.TrackingFusionStateMachine
import com.example.wiprober.mapper.engine.tracking.TrackingSource
import com.example.wiprober.mapper.engine.tracking.TrackingStatus
import com.example.wiprober.ui.features.tools.ToolDestination
import com.example.wiprober.ui.features.tools.ToolRoute
import com.example.wiprober.ui.features.tools.ToolsHubCatalog
import com.example.wiprober.ui.features.tools.toDefaultRoute
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.hypot

/**
 * Phase 15 regression suite:
 * - Verifies 24/24 [ToolsHubCatalog] items resolve to unique, non-null [ToolRoute] destinations.
 * - Verifies 3-tier tracking fallback (`ARCore -> NativeVio -> PDR`), C0 continuity, and [TrackingStatus] labels.
 * - Verifies [MapperSettingsRepository] presets and full P9/P12/P13 JSON codec round-trip persistence.
 */
class Phase15WiringAndArCoreTest {

    @Test
    fun all24ToolsHubDestinationsResolveToDistinctNonNullRoutes() {
        assertEquals(24, ToolDestination.entries.size)
        assertEquals(24, ToolsHubCatalog.ITEMS.size)

        val catalogDestinations = ToolsHubCatalog.ITEMS.map { it.destination }.toSet()
        assertEquals(ToolDestination.entries.toSet(), catalogDestinations)

        val resolvedRoutes = ToolDestination.entries.map { dest ->
            val route = dest.toDefaultRoute(defaultHost = "192.168.1.1")
            assertNotNull("Route must not be null for $dest", route)
            route::class
        }
        assertEquals("Every ToolDestination must map to a unique ToolRoute class", 24, resolvedRoutes.toSet().size)

        // Spot-check default host forwarding on parameterized network routes.
        assertEquals("192.168.1.1", (ToolDestination.PORT_SCANNER.toDefaultRoute("192.168.1.1") as ToolRoute.PortScanner).initialHost)
        assertEquals("192.168.1.1", (ToolDestination.SNMP_MIB.toDefaultRoute("192.168.1.1") as ToolRoute.SnmpMib).initialHost)
        assertEquals("192.168.1.1", (ToolDestination.SSH_TERMINAL.toDefaultRoute("192.168.1.1") as ToolRoute.SshTerminal).initialHost)
        assertEquals("192.168.1.1", (ToolDestination.PING.toDefaultRoute("192.168.1.1") as ToolRoute.Ping).initialHost)
        assertEquals("192.168.1.1", (ToolDestination.TRACEROUTE.toDefaultRoute("192.168.1.1") as ToolRoute.Traceroute).initialHost)
    }

    @Test
    fun trackingStatusReportsExact3TierLabelsAndArCoreFallbackReasons() {
        val arActive = TrackingStatus.fromDiagnostics(
            TrackingDiagnostics(
                activeSource = TrackingSource.ARCORE,
                requestedMode = TrackingMode.AUTO_AR_VIO_PDR,
                arStatus = ProviderStatus(TrackingSource.ARCORE, ProviderHealth.TRACKING, fps = 15f)
            ),
            probedAvailability = ArCoreAvailability.AVAILABLE
        )
        assertEquals("ARCore Actif", arActive.label)
        assertEquals(15f, arActive.activeFps, 1e-3f)
        assertFalse(arActive.canInstallArServices)

        val vioNotInstalled = TrackingStatus.fromDiagnostics(
            TrackingDiagnostics(
                activeSource = TrackingSource.NATIVE_VIO,
                requestedMode = TrackingMode.AUTO_AR_VIO_PDR,
                arStatus = ProviderStatus(TrackingSource.ARCORE, ProviderHealth.UNAVAILABLE, TrackingFallbackReason.ARCORE_NOT_INSTALLED),
                vioStatus = ProviderStatus(TrackingSource.NATIVE_VIO, ProviderHealth.TRACKING, fps = 18f)
            ),
            probedAvailability = ArCoreAvailability.NOT_INSTALLED
        )
        assertEquals("VIO Caméra Natif (sans ARCore)", vioNotInstalled.label)
        assertEquals("AR Services non installé", vioNotInstalled.arCoreReason)
        assertTrue(vioNotInstalled.canInstallArServices)

        val pdrUnsupported = TrackingStatus.fromDiagnostics(
            TrackingDiagnostics(
                activeSource = TrackingSource.PDR,
                requestedMode = TrackingMode.AUTO_AR_VIO_PDR,
                arStatus = ProviderStatus(TrackingSource.ARCORE, ProviderHealth.UNAVAILABLE, TrackingFallbackReason.ARCORE_UNSUPPORTED_DEVICE),
                vioStatus = ProviderStatus(TrackingSource.NATIVE_VIO, ProviderHealth.UNAVAILABLE, TrackingFallbackReason.CAMERA_PERMISSION_DENIED)
            ),
            probedAvailability = ArCoreAvailability.UNSUPPORTED_DEVICE
        )
        assertEquals("PDR Inertiel", pdrUnsupported.label)
        assertFalse(pdrUnsupported.canInstallArServices)
        assertTrue(pdrUnsupported.cameraPermissionMissing)
    }

    @Test
    fun trackingOrchestratorFallsBackWithContinuousCoordinates() {
        val sm = TrackingFusionStateMachine(recoveryStableTicks = 5, maxStepJumpM = 3.5)
        sm.reset(xM = 2.0, yM = 3.0, yawRad = 0.0)

        val arOk = ProviderStatus(TrackingSource.ARCORE, ProviderHealth.TRACKING)
        val arGone = ProviderStatus(TrackingSource.ARCORE, ProviderHealth.UNAVAILABLE, TrackingFallbackReason.ARCORE_NOT_INSTALLED)
        val vioOk = ProviderStatus(TrackingSource.NATIVE_VIO, ProviderHealth.TRACKING)
        val vioDark = ProviderStatus(TrackingSource.NATIVE_VIO, ProviderHealth.LOW_LIGHT, TrackingFallbackReason.VIO_LOW_LIGHT)
        val pdrOk = ProviderStatus(TrackingSource.PDR, ProviderHealth.TRACKING)

        val ar0 = Pose2D(0.0, 0.0, 0.0, 0.95f, TrackingSource.ARCORE)
        val vio0 = Pose2D(10.0, -5.0, 0.5, 0.8f, TrackingSource.NATIVE_VIO)
        val pdr0 = Pose2D(-4.0, 8.0, 0.2, 0.6f, TrackingSource.PDR)

        var pose = pdr0
        repeat(5) { idx ->
            pose = sm.step(TrackingMode.AUTO_AR_VIO_PDR, ar0, arOk, vio0, vioOk, pdr0, pdrOk, null, 8f, (idx + 1) * 66L)
        }
        assertEquals(TrackingSource.ARCORE, pose.source)

        pose = sm.step(TrackingMode.AUTO_AR_VIO_PDR, ar0.copy(yM = 1.25), arOk, vio0, vioOk, pdr0, pdrOk, null, 8f, 400L)
        val xBeforeVio = pose.xM; val yBeforeVio = pose.yM
        pose = sm.step(TrackingMode.AUTO_AR_VIO_PDR, ar0, arGone, vio0, vioOk, pdr0, pdrOk, null, 8f, 466L)
        assertEquals(TrackingSource.NATIVE_VIO, pose.source)
        assertEquals(0.0, hypot(pose.xM - xBeforeVio, pose.yM - yBeforeVio), 1e-6)

        val xBeforePdr = pose.xM; val yBeforePdr = pose.yM
        pose = sm.step(TrackingMode.AUTO_AR_VIO_PDR, ar0, arGone, vio0, vioDark, pdr0, pdrOk, null, 8f, 532L)
        assertEquals(TrackingSource.PDR, pose.source)
        assertEquals(0.0, hypot(pose.xM - xBeforePdr, pose.yM - yBeforePdr), 1e-6)
    }

    @Test
    fun settingsPresetsAndP9P12P13CodecRoundTripPreserveAllKeys() = runBlocking {
        val store = InMemorySettingsStore()
        val repo = MapperSettingsRepository(store)

        val warehouse = repo.applyPreset(SettingsPreset.METAL_WAREHOUSE)
        assertTrue(warehouse.antiMetalGyroOnly)
        assertEquals(TrackingMode.AUTO_AR_VIO_PDR, warehouse.trackingMode)

        val quick = repo.applyPreset(SettingsPreset.QUICK_DIAG)
        assertEquals(TrackingMode.PDR_ONLY, quick.trackingMode)
        assertEquals(48, quick.lanConcurrency)

        val custom = MapperSettings(
            etsiPowerEnforcement = false,
            defaultWallAttenuationDb = 18.5f,
            targetCoverageDbm = -62,
            authorizedSsidsAndOuis = "CORP:AA:BB:CC",
            leakageThresholdDbm = -76,
            roamStressProbeHz = 10,
            roamMosAlertThreshold = 3.8,
            idwMaskRadiusM = 16.0,
            unifiControllerUrl = "https://192.168.1.10:8443",
            unifiSiteName = "hq",
            unifiTrustLocalCert = true,
            photoMaxWidthPx = 1024,
            photoWebpQuality = 82,
            pdfCompanyHeader = "PingLynx Field Ops",
            pdfIncludePhotos = false,
            pdfIncludeRawTables = false,
            poeHeadroomPercent = 25.0f,
            aiBackend = LlmBackend.OLLAMA_LOCAL,
            aiModelName = "llama3.2",
            ollamaBaseUrl = "http://192.168.1.50:11434",
            aiAnonymizeIdentifiers = false,
            aiAutoRunTools = false,
            fileTransferPort = 8099,
            fileTransferRequirePin = false,
            vaultLockTimeoutSec = 300,
            sitesCheckIntervalMin = 30,
            snmpDefaultVersion = 3,
            sshDefaultPort = 2222,
            lanAgentUrl = "http://192.168.1.20:9000",
            appLanguage = AppLanguage.FR
        )
        val codec = SettingsJsonCodec()
        val decoded = codec.decode(codec.encodeBackup(custom, 1_700_000_000_000L))
        assertNotNull(decoded)
        decoded!!
        assertEquals(custom.etsiPowerEnforcement, decoded.etsiPowerEnforcement)
        assertEquals(custom.defaultWallAttenuationDb, decoded.defaultWallAttenuationDb, 1e-3f)
        assertEquals(custom.targetCoverageDbm, decoded.targetCoverageDbm)
        assertEquals(custom.authorizedSsidsAndOuis, decoded.authorizedSsidsAndOuis)
        assertEquals(custom.leakageThresholdDbm, decoded.leakageThresholdDbm)
        assertEquals(custom.roamStressProbeHz, decoded.roamStressProbeHz)
        assertEquals(custom.roamMosAlertThreshold, decoded.roamMosAlertThreshold, 1e-3)
        assertEquals(custom.idwMaskRadiusM, decoded.idwMaskRadiusM, 1e-3)
        assertEquals(custom.unifiControllerUrl, decoded.unifiControllerUrl)
        assertEquals(custom.unifiSiteName, decoded.unifiSiteName)
        assertEquals(custom.unifiTrustLocalCert, decoded.unifiTrustLocalCert)
        assertEquals(custom.photoMaxWidthPx, decoded.photoMaxWidthPx)
        assertEquals(custom.photoWebpQuality, decoded.photoWebpQuality)
        assertEquals(custom.pdfCompanyHeader, decoded.pdfCompanyHeader)
        assertEquals(custom.pdfIncludePhotos, decoded.pdfIncludePhotos)
        assertEquals(custom.pdfIncludeRawTables, decoded.pdfIncludeRawTables)
        assertEquals(custom.poeHeadroomPercent, decoded.poeHeadroomPercent, 1e-3f)
        assertEquals(LlmBackend.OLLAMA_LOCAL, decoded.aiBackend)
        assertEquals("llama3.2", decoded.aiModelName)
        assertEquals("http://192.168.1.50:11434", decoded.ollamaBaseUrl)
        assertFalse(decoded.aiAnonymizeIdentifiers)
        assertFalse(decoded.aiAutoRunTools)
        assertEquals(8099, decoded.fileTransferPort)
        assertFalse(decoded.fileTransferRequirePin)
        assertEquals(300, decoded.vaultLockTimeoutSec)
        assertEquals(30, decoded.sitesCheckIntervalMin)
        assertEquals(3, decoded.snmpDefaultVersion)
        assertEquals(2222, decoded.sshDefaultPort)
        assertEquals("http://192.168.1.20:9000", decoded.lanAgentUrl)
        assertEquals(AppLanguage.FR, decoded.appLanguage)
    }

    private class InMemorySettingsStore : MapperSettingsStore {
        private var current: MapperSettings? = null
        override suspend fun read(): MapperSettings? = current
        override suspend fun write(settings: MapperSettings) { current = settings }
    }
}
