package com.example.wiprober.mapper.engine

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MapperSettingsRepositoryTest {

    @Test
    fun allFourPresetsApplyExactRfAndTrackingParameters(): Unit = runBlocking {
        val repo = MapperSettingsRepository(InMemorySettingsStore(), Dispatchers.Unconfined)

        val metal = repo.applyPreset(SettingsPreset.METAL_WAREHOUSE)
        assertEquals(1_200L, metal.scanIntervalMs)
        assertEquals(TrackingMode.AUTO_AR_VIO_PDR, metal.trackingMode)
        assertTrue(metal.antiMetalGyroOnly)
        assertEquals(-75, metal.deadzoneThresholdDbm)
        assertEquals(PathLossEnvironment.METAL_WAREHOUSE.exponent, metal.pathLossExponentN, 1e-6)
        assertEquals(1.0, metal.idwCellSizeM, 1e-6)
        assertEquals(8, metal.roamDeltaDbm)
        assertEquals(3, metal.roamHoldSec)

        val office = repo.applyPreset(SettingsPreset.OFFICE)
        assertEquals(1_500L, office.scanIntervalMs)
        assertEquals(TrackingMode.AUTO_AR_VIO_PDR, office.trackingMode)
        assertEquals(false, office.antiMetalGyroOnly)
        assertEquals(-70, office.deadzoneThresholdDbm)
        assertEquals(PathLossEnvironment.CONCRETE_INDOOR.exponent, office.pathLossExponentN, 1e-6)
        assertEquals(0.75, office.idwCellSizeM, 1e-6)
        assertEquals(6, office.roamDeltaDbm)
        assertEquals(2, office.roamHoldSec)

        val outdoor = repo.applyPreset(SettingsPreset.OUTDOOR)
        assertEquals(2_000L, outdoor.scanIntervalMs)
        assertEquals(TrackingMode.GPS, outdoor.trackingMode)
        assertEquals(-80, outdoor.deadzoneThresholdDbm)
        assertEquals(PathLossEnvironment.OPEN_SPACE.exponent, outdoor.pathLossExponentN, 1e-6)
        assertEquals(6.0f, outdoor.gpsMaxAccuracyM, 1e-4f)
        assertEquals(2.0, outdoor.idwCellSizeM, 1e-6)

        val diag = repo.applyPreset(SettingsPreset.QUICK_DIAG)
        assertEquals(1_000L, diag.scanIntervalMs)
        assertEquals(TrackingMode.PDR_ONLY, diag.trackingMode)
        assertTrue(diag.enableBleScan)
        assertEquals(BleScanMode.LOW_LATENCY, diag.bleScanMode)
        assertEquals(10, diag.spectrumGraphHz)
        assertEquals(400, diag.lanTimeoutMs)
        assertEquals(48, diag.lanConcurrency)
    }

    @Test
    fun jsonExportImportRoundTripPreservesAllFields(): Unit = runBlocking {
        val original = MapperSettings(
            autoPreflightOnLaunch = false,
            preferOneClickThrottleDisable = false,
            warnBatteryOptimization = false,
            scanIntervalMs = 2_500L,
            enabledBands = setOf(RfBand.GHZ_5, RfBand.GHZ_6),
            ssidFilter = "CORP-WIFI",
            bssidFilter = "AA:BB:CC:DD:EE:FF",
            minRssiDbm = -88,
            spectrumGraphHz = 12,
            resolveOuiVendors = false,
            enableGsm = false,
            cellularPollIntervalMs = 4_000L,
            includeNeighborCells = false,
            enableBleScan = true,
            bleScanMode = BleScanMode.LOW_LATENCY,
            bleMinRssiDbm = -78,
            trackingMode = TrackingMode.NATIVE_VIO,
            vioResolution = VioResolution.HD_1280X720,
            vioTargetFps = 20,
            stepLengthCm = 76,
            antiMetalGyroOnly = false,
            gpsMaxAccuracyM = 5.5f,
            affineRmseToleranceM = 1.8,
            deadzoneThresholdDbm = -72,
            heatmapMinDbm = -95,
            heatmapMaxDbm = -30,
            heatmapPalette = HeatmapPalette.VIRIDIS,
            idwCellSizeM = 0.8,
            idwPowerP = 2.5,
            pathLossExponentN = 3.2,
            referenceTxPowerDbm = -42.0,
            apClusterRadiusM = 4.5,
            roamDeltaDbm = 10,
            roamHoldSec = 5,
            roamAlertSound = true,
            roamAlertVibrate = false,
            enableRootSwitch = true,
            lanCidr = "10.0.10.0/24",
            lanTimeoutMs = 800,
            lanConcurrency = 24,
            lanProtocols = setOf(LanDiscoveryProtocol.ARP, LanDiscoveryProtocol.MDNS, LanDiscoveryProtocol.SNMP),
            lanTcpPorts = listOf(22, 80, 443, 8443),
            speedtestUrl = "https://speed.example.local",
            iperf3Host = "10.0.10.5",
            iperf3Port = 5202,
            iperf3DurationSec = 15,
            iperf3Streams = 6,
            safTreeUri = "content://com.android.externalstorage.documents/tree/primary%3AWiProber",
            filenameTemplate = "site_{session}_{date}",
            enabledExportFormats = setOf(ExportFormat.HTML, ExportFormat.JSON, ExportFormat.ESX, ExportFormat.ZIP),
            autoExportOnStop = true,
            exportHeatmapCellSizeM = 0.4,
            exportIncludeRawSamples = false,
            sessionRetentionDays = 14,
            uiTheme = UiThemeMode.SYSTEM,
            distanceUnit = DistanceUnit.FEET,
            keepScreenOn = false,
            logLevel = AppLogLevel.DEBUG
        ).sanitized()

        val sourceRepo = MapperSettingsRepository(InMemorySettingsStore(original), Dispatchers.Unconfined)
        val backupJson = sourceRepo.exportBackupJson(exportedAtMs = 1_700_000_000_000L)

        val targetRepo = MapperSettingsRepository(InMemorySettingsStore(), Dispatchers.Unconfined)
        val imported = targetRepo.importBackupJson(backupJson)

        assertTrue(imported.isSuccess)
        assertEquals(original, imported.getOrThrow())
        assertEquals(original, targetRepo.settings.value)
    }

    @Test
    fun resetSectionResetsOnlyTargetSectionAndLeavesOthersIntact(): Unit = runBlocking {
        val repo = MapperSettingsRepository(InMemorySettingsStore(), Dispatchers.Unconfined)
        repo.update {
            it.copy(
                ssidFilter = "KEEP-ME",
                scanIntervalMs = 3_000L,
                deadzoneThresholdDbm = -68,
                heatmapPalette = HeatmapPalette.TURBO,
                iperf3Host = "192.168.50.10"
            )
        }

        val afterReset = repo.resetSection(SettingsSection.RF_HEATMAP)

        assertEquals(MapperSettings().deadzoneThresholdDbm, afterReset.deadzoneThresholdDbm)
        assertEquals(MapperSettings().heatmapPalette, afterReset.heatmapPalette)
        assertEquals("KEEP-ME", afterReset.ssidFilter)
        assertEquals(3_000L, afterReset.scanIntervalMs)
        assertEquals("192.168.50.10", afterReset.iperf3Host)
    }

    @Test
    fun importBackupJsonRejectsInvalidPayload() = runBlocking {
        val repo = MapperSettingsRepository(InMemorySettingsStore(), Dispatchers.Unconfined)
        val result = repo.importBackupJson("not-json-at-all")
        assertTrue(result.isFailure)
    }

    private class InMemorySettingsStore(
        private var current: MapperSettings? = null
    ) : MapperSettingsStore {
        override suspend fun read(): MapperSettings? = current
        override suspend fun write(settings: MapperSettings) {
            current = settings
        }
    }
}
