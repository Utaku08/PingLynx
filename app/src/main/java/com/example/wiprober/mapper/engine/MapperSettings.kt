package com.example.wiprober.mapper.engine

import com.example.wiprober.engine.ai.LlmBackend

/** Supported offline export artifact formats. */
enum class ExportFormat(val key: String, val extension: String) {
    HTML("html", "html"),
    JSON("json", "json"),
    MARKDOWN("md", "md"),
    GEOJSON("geojson", "geojson"),
    ESX("esx", "esx"),
    ZIP("zip", "zip")
}

/** Active localization pipeline (`AUTO_AR_PDR`/`GPS_OUTDOOR` kept for UI compatibility). */
enum class TrackingMode {
    AUTO_AR_VIO_PDR,
    NATIVE_VIO,
    PDR_ONLY,
    GPS,
    AUTO_AR_PDR,
    GPS_OUTDOOR;

    fun canonical(): TrackingMode = when (this) {
        AUTO_AR_PDR -> AUTO_AR_VIO_PDR
        GPS_OUTDOOR -> GPS
        else -> this
    }
}

/** Capture resolution for the Native VIO camera pipeline. */
enum class VioResolution(val width: Int, val height: Int) {
    QVGA_320X240(320, 240),
    VGA_640X480(640, 480),
    HD_1280X720(1280, 720)
}

/** Android BLE scan latency/power profile. */
enum class BleScanMode { LOW_POWER, BALANCED, LOW_LATENCY }

/** Color ramp palette for rendered RF heatmaps. */
enum class HeatmapPalette { THERMAL, VIRIDIS, TURBO, HIGH_CONTRAST }

/** LAN discovery protocols supported by the offline network scanner. */
enum class LanDiscoveryProtocol { ARP, MDNS, UPNP, NETBIOS, SNMP, UBNT }

/** Application appearance theme mode. */
enum class UiThemeMode { DARK, LIGHT, SYSTEM }

/** Operator display unit for distances and step length. */
enum class DistanceUnit { METERS, FEET }

/** Application UI language preference (`AUTO` follows system locale). */
enum class AppLanguage { FR, EN, AUTO }

/** File/diagnostic verbosity level. */
enum class AppLogLevel { ERROR, WARN, INFO, DEBUG }

/** Gesture/hardware trigger used to exit Stealth dim-lock mode. */
enum class StealthUnlockMethod { LONG_PRESS, VOLUME_DOUBLE, SWIPE }

/** Dual dashboard presentation mode (Simple vs Pro). */
enum class DashboardMode { SIMPLE, PRO }

/** Customizable quick-action tiles pinned on the Status dashboard strip. */
enum class QuickActionId(val label: String) {
    SMART_DIAGNOSE("Smart Diagnose"),
    ESX_PROJECTS("Projets .esx"),
    DEEP_SCAN("Deep Scan"),
    SPEEDTEST("Speedtest"),
    PRIVACY_SHIELD("Privacy Shield"),
    PINGLYNX_AI("PingLynx AI")
}

/** Preset RF path-loss exponents (`n`) for AP trilateration. */
enum class PathLossEnvironment(val exponent: Double) {
    OPEN_SPACE(2.0),
    METAL_WAREHOUSE(2.8),
    CONCRETE_INDOOR(3.5)
}

/** Logical settings categories supporting targeted section reset. */
enum class SettingsSection {
    SYSTEM_PREFLIGHT,
    WIFI_SPECTRUM,
    CELLULAR_BLE,
    TRACKING,
    RF_HEATMAP,
    ROAMING_ALERTS,
    LAN_SPEEDTEST,
    STORAGE_EXPORT,
    UI_LOGS
}

/** One-click environment presets applied by [MapperSettingsRepository.applyPreset]. */
enum class SettingsPreset { METAL_WAREHOUSE, OFFICE, OUTDOOR, QUICK_DIAG }

/** Immutable snapshot of all 9 exhaustive PingLynx Mapper settings categories. */
data class MapperSettings(
    // 1. System / Preflight
    val autoPreflightOnLaunch: Boolean = true,
    val preferOneClickThrottleDisable: Boolean = true,
    val warnBatteryOptimization: Boolean = true,
    // 2. Wi-Fi / Spectrum
    val scanIntervalMs: Long = 1_500L,
    val enabledBands: Set<RfBand> = setOf(RfBand.GHZ_2_4, RfBand.GHZ_5, RfBand.GHZ_6),
    val ssidFilter: String = "",
    val bssidFilter: String = "",
    val minRssiDbm: Int = -95,
    val spectrumGraphHz: Int = 5,
    val resolveOuiVendors: Boolean = true,
    // 3. Cellular / BLE
    val enableGsm: Boolean = true,
    val cellularPollIntervalMs: Long = 2_000L,
    val includeNeighborCells: Boolean = true,
    val enableBleScan: Boolean = false,
    val bleScanMode: BleScanMode = BleScanMode.BALANCED,
    val bleMinRssiDbm: Int = -90,
    // 4. Tracking
    val trackingMode: TrackingMode = TrackingMode.AUTO_AR_VIO_PDR,
    val vioResolution: VioResolution = VioResolution.VGA_640X480,
    val vioTargetFps: Int = 30,
    val stepLengthCm: Int = 72,
    val antiMetalGyroOnly: Boolean = true,
    val gpsMaxAccuracyM: Float = 8.0f,
    val affineRmseToleranceM: Double = 2.5,
    // 5. RF / Heatmap
    val deadzoneThresholdDbm: Int = -75,
    val heatmapMinDbm: Int = -90,
    val heatmapMaxDbm: Int = -35,
    val heatmapPalette: HeatmapPalette = HeatmapPalette.THERMAL,
    val idwCellSizeM: Double = 1.0,
    val idwPowerP: Double = 2.0,
    val idwMaskRadiusM: Double = 12.0,
    val pathLossExponentN: Double = PathLossEnvironment.METAL_WAREHOUSE.exponent,
    val referenceTxPowerDbm: Double = -40.0,
    val apClusterRadiusM: Double = 3.0,
    // 5b. Phase 7 Predictive RF & Security Audit
    val etsiPowerEnforcement: Boolean = true,
    val defaultWallAttenuationDb: Float = 12.0f,
    val targetCoverageDbm: Int = -65,
    val authorizedSsidsAndOuis: String = "",
    val leakageThresholdDbm: Int = -72,
    val customApProfilesJson: String = "",
    // 6. Roaming / Alerts
    val roamDeltaDbm: Int = 8,
    val roamHoldSec: Int = 3,
    val roamStressProbeHz: Int = 5,
    val roamMosAlertThreshold: Double = 3.5,
    val roamAlertSound: Boolean = false,
    val roamAlertVibrate: Boolean = true,
    val enableRootSwitch: Boolean = false,
    // 7. LAN / Speedtest
    val lanCidr: String = "192.168.1.0/24",
    val lanTimeoutMs: Int = 600,
    val lanConcurrency: Int = 32,
    val lanProtocols: Set<LanDiscoveryProtocol> = LanDiscoveryProtocol.entries.toSet(),
    val lanTcpPorts: List<Int> = DEFAULT_LAN_TCP_PORTS,
    val snmpEnabled: Boolean = true,
    val snmpCommunity: String = "public",
    val enableIpv6Discovery: Boolean = true,
    val enableBannerGrab: Boolean = true,
    val customDnsServer: String = "",
    val enablePcapDroidBridge: Boolean = false,
    // Phase 9 UniFi local metadata ONLY (credentials stay strictly in Android Keystore)
    val unifiControllerUrl: String = "",
    val unifiSiteName: String = "default",
    val unifiTrustLocalCert: Boolean = false,
    val speedtestUrl: String = "",
    val iperf3Host: String = "",
    val iperf3Port: Int = 5201,
    val iperf3DurationSec: Int = 10,
    val iperf3Streams: Int = 4,
    // Phase 11 Network Guard & Privacy Shield
    val guardEnabled: Boolean = false,
    val guardIntervalHours: Int = 4,
    val guardNotifyUnknown: Boolean = true,
    val guardNotifyOffline: Boolean = true,
    val bleTrackerAlertThreshold: Int = 2,
    val radarHapticsEnabled: Boolean = true,
    val radarAudioEnabled: Boolean = false,
    val emfBaselineMicroTesla: Float = 45.0f,
    val emfAlertDeltaUt: Float = 45.0f,
    // 8. Storage / Export SAF
    val safTreeUri: String? = null,
    val filenameTemplate: String = DEFAULT_FILENAME_TEMPLATE,
    val enabledExportFormats: Set<ExportFormat> = setOf(
        ExportFormat.HTML,
        ExportFormat.JSON,
        ExportFormat.GEOJSON
    ),
    val autoExportOnStop: Boolean = false,
    val exportHeatmapCellSizeM: Double = 0.5,
    val exportIncludeRawSamples: Boolean = true,
    val sessionRetentionDays: Int = 30,
    val photoMaxWidthPx: Int = 1280,
    val photoWebpQuality: Int = 78,
    // Phase 9 PDF & PoE reporting preferences (no secrets)
    val pdfCompanyHeader: String = "",
    val pdfIncludePhotos: Boolean = true,
    val pdfIncludeRawTables: Boolean = true,
    val poeHeadroomPercent: Float = 20.0f,
    // 9. UI / Logs (+ opt-in Floating HUD & legacy Stealth fields)
    val uiTheme: UiThemeMode = UiThemeMode.DARK,
    val dashboardMode: DashboardMode = DashboardMode.SIMPLE,
    val pinnedQuickActions: List<QuickActionId> = DEFAULT_PINNED_QUICK_ACTIONS,
    val distanceUnit: DistanceUnit = DistanceUnit.METERS,
    val keepScreenOn: Boolean = true,
    val enableFloatingHud: Boolean = false,
    val floatingHudOpacity: Float = 0.90f,
    val floatingHudFields: String = DEFAULT_FLOATING_HUD_FIELDS,
    val undoStackMaxSize: Int = 128,
    val logLevel: AppLogLevel = AppLogLevel.INFO,
    val stealthMinBrightness: Float = 0.01f,
    val stealthUnlockMethod: StealthUnlockMethod = StealthUnlockMethod.LONG_PRESS,
    val stealthAutoDimSec: Int = 15,
    // 10. PingLynx AI (non-secret preferences; API keys live ONLY in Android Keystore)
    val aiBackend: LlmBackend = LlmBackend.LOCAL_EXPERT_ONLY,
    val aiModelName: String = "",
    val ollamaBaseUrl: String = "http://127.0.0.1:11434",
    val aiAnonymizeIdentifiers: Boolean = true,
    val aiAutoRunTools: Boolean = true,
    // 11. Phase 13 Pro Sysadmin Power Tools (non-secret preferences; zero credentials)
    val fileTransferPort: Int = 8080,
    val fileTransferRequirePin: Boolean = true,
    val vaultLockTimeoutSec: Int = 180,
    val sitesCheckIntervalMin: Int = 15,
    val snmpDefaultVersion: Int = 2,
    val sshDefaultPort: Int = 22,
    val lanAgentUrl: String = "",
    val appLanguage: AppLanguage = AppLanguage.AUTO
) {
    /** Returns a copy with all numeric bounds, strings, sets, and ports safely clamped. */
    fun sanitized(): MapperSettings {
        val safeTemplate = filenameTemplate
            .replace(UNSAFE_FILENAME_CHARS, "_")
            .replace("..", "_")
            .trim()
            .take(80)
            .ifEmpty { DEFAULT_FILENAME_TEMPLATE }
        val safeMinDbm = heatmapMinDbm.coerceIn(-110, -45)
        val safeMaxDbm = heatmapMaxDbm.coerceIn(-85, -10).let { if (it <= safeMinDbm) safeMinDbm + 10 else it }
        val safePorts = lanTcpPorts.filter { it in 1..65535 }.distinct().take(64).ifEmpty { DEFAULT_LAN_TCP_PORTS }
        return copy(
            scanIntervalMs = scanIntervalMs.coerceIn(500L, 60_000L),
            enabledBands = enabledBands.ifEmpty { setOf(RfBand.GHZ_2_4, RfBand.GHZ_5, RfBand.GHZ_6) },
            ssidFilter = ssidFilter.trim(),
            bssidFilter = bssidFilter.trim().uppercase(),
            minRssiDbm = minRssiDbm.coerceIn(-110, -30),
            spectrumGraphHz = spectrumGraphHz.coerceIn(1, 30),
            cellularPollIntervalMs = cellularPollIntervalMs.coerceIn(500L, 60_000L),
            bleMinRssiDbm = bleMinRssiDbm.coerceIn(-110, -30),
            vioTargetFps = vioTargetFps.coerceIn(10, 60),
            stepLengthCm = stepLengthCm.coerceIn(30, 150),
            gpsMaxAccuracyM = clampFloat(gpsMaxAccuracyM, 1.0f, 50.0f, 8.0f),
            affineRmseToleranceM = clampDouble(affineRmseToleranceM, 0.25, 25.0, 2.5),
            deadzoneThresholdDbm = deadzoneThresholdDbm.coerceIn(-95, -50),
            heatmapMinDbm = safeMinDbm,
            heatmapMaxDbm = safeMaxDbm,
            idwCellSizeM = clampDouble(idwCellSizeM, 0.25, 10.0, 1.0),
            idwPowerP = clampDouble(idwPowerP, 0.5, 6.0, 2.0),
            idwMaskRadiusM = clampDouble(idwMaskRadiusM, 1.0, 50.0, 12.0),
            pathLossExponentN = clampDouble(pathLossExponentN, 1.5, 6.0, PathLossEnvironment.METAL_WAREHOUSE.exponent),
            referenceTxPowerDbm = clampDouble(referenceTxPowerDbm, -80.0, -10.0, -40.0),
            apClusterRadiusM = clampDouble(apClusterRadiusM, 0.5, 25.0, 3.0),
            defaultWallAttenuationDb = clampFloat(defaultWallAttenuationDb, 0.0f, 60.0f, 12.0f),
            targetCoverageDbm = targetCoverageDbm.coerceIn(-90, -40),
            authorizedSsidsAndOuis = authorizedSsidsAndOuis.trim().take(2048),
            leakageThresholdDbm = leakageThresholdDbm.coerceIn(-95, -45),
            customApProfilesJson = customApProfilesJson.trim().take(16_384),
            roamDeltaDbm = roamDeltaDbm.coerceIn(1, 40),
            roamHoldSec = roamHoldSec.coerceIn(0, 60),
            roamStressProbeHz = roamStressProbeHz.coerceIn(1, 10),
            roamMosAlertThreshold = clampDouble(roamMosAlertThreshold, 1.0, 4.5, 3.5),
            lanCidr = lanCidr.trim().ifEmpty { "192.168.1.0/24" },
            lanTimeoutMs = lanTimeoutMs.coerceIn(100, 10_000),
            lanConcurrency = lanConcurrency.coerceIn(1, 128),
            lanProtocols = lanProtocols.ifEmpty { setOf(LanDiscoveryProtocol.ARP) },
            lanTcpPorts = safePorts,
            snmpCommunity = snmpCommunity.filter { it.code in 0x20..0x7E }.trim().take(32).ifEmpty { "public" },
            customDnsServer = customDnsServer.trim().take(253),
            unifiControllerUrl = unifiControllerUrl.trim().take(253),
            unifiSiteName = unifiSiteName.trim().replace(Regex("[^A-Za-z0-9_-]"), "").take(64).ifEmpty { "default" },
            speedtestUrl = speedtestUrl.trim(),
            iperf3Host = iperf3Host.trim(),
            iperf3Port = iperf3Port.coerceIn(1, 65535),
            iperf3DurationSec = iperf3DurationSec.coerceIn(1, 300),
            iperf3Streams = iperf3Streams.coerceIn(1, 16),
            guardIntervalHours = guardIntervalHours.coerceIn(1, 24),
            bleTrackerAlertThreshold = bleTrackerAlertThreshold.coerceIn(2, 10),
            emfBaselineMicroTesla = clampFloat(emfBaselineMicroTesla, 0.0f, 200.0f, 45.0f),
            emfAlertDeltaUt = clampFloat(emfAlertDeltaUt, 5.0f, 200.0f, 45.0f),
            safTreeUri = safTreeUri?.trim()?.ifEmpty { null },
            filenameTemplate = safeTemplate,
            enabledExportFormats = enabledExportFormats.ifEmpty { setOf(ExportFormat.JSON) },
            exportHeatmapCellSizeM = clampDouble(exportHeatmapCellSizeM, 0.2, 5.0, 0.5),
            sessionRetentionDays = sessionRetentionDays.coerceIn(1, 365),
            photoMaxWidthPx = photoMaxWidthPx.coerceIn(320, 2560),
            photoWebpQuality = photoWebpQuality.coerceIn(30, 95),
            pdfCompanyHeader = pdfCompanyHeader.trim().take(120),
            poeHeadroomPercent = clampFloat(poeHeadroomPercent, 0.0f, 100.0f, 20.0f),
            undoStackMaxSize = undoStackMaxSize.coerceIn(8, 512),
            floatingHudOpacity = clampFloat(floatingHudOpacity, 0.40f, 1.0f, 0.90f),
            floatingHudFields = floatingHudFields.trim().take(120).ifEmpty { DEFAULT_FLOATING_HUD_FIELDS },
            pinnedQuickActions = pinnedQuickActions.distinct().ifEmpty { DEFAULT_PINNED_QUICK_ACTIONS },
            stealthMinBrightness = clampFloat(stealthMinBrightness, 0.01f, 0.25f, 0.01f),
            stealthAutoDimSec = stealthAutoDimSec.coerceIn(0, 600),
            aiModelName = aiModelName.trim().take(80),
            ollamaBaseUrl = ollamaBaseUrl.trim().take(256).ifEmpty { "http://127.0.0.1:11434" },
            fileTransferPort = fileTransferPort.coerceIn(1024, 65535),
            vaultLockTimeoutSec = vaultLockTimeoutSec.coerceIn(30, 1800),
            sitesCheckIntervalMin = sitesCheckIntervalMin.coerceIn(15, 1440),
            snmpDefaultVersion = snmpDefaultVersion.coerceIn(1, 3),
            sshDefaultPort = sshDefaultPort.coerceIn(1, 65535),
            lanAgentUrl = lanAgentUrl.trim().take(256)
        )
    }

    /** Resets only the fields belonging to [section] back to their defaults. */
    fun resetSection(section: SettingsSection): MapperSettings {
        val d = MapperSettings()
        return when (section) {
            SettingsSection.SYSTEM_PREFLIGHT -> copy(
                autoPreflightOnLaunch = d.autoPreflightOnLaunch,
                preferOneClickThrottleDisable = d.preferOneClickThrottleDisable,
                warnBatteryOptimization = d.warnBatteryOptimization
            )
            SettingsSection.WIFI_SPECTRUM -> copy(
                scanIntervalMs = d.scanIntervalMs, enabledBands = d.enabledBands,
                ssidFilter = d.ssidFilter, bssidFilter = d.bssidFilter,
                minRssiDbm = d.minRssiDbm, spectrumGraphHz = d.spectrumGraphHz,
                resolveOuiVendors = d.resolveOuiVendors
            )
            SettingsSection.CELLULAR_BLE -> copy(
                enableGsm = d.enableGsm, cellularPollIntervalMs = d.cellularPollIntervalMs,
                includeNeighborCells = d.includeNeighborCells, enableBleScan = d.enableBleScan,
                bleScanMode = d.bleScanMode, bleMinRssiDbm = d.bleMinRssiDbm,
                bleTrackerAlertThreshold = d.bleTrackerAlertThreshold,
                radarHapticsEnabled = d.radarHapticsEnabled,
                radarAudioEnabled = d.radarAudioEnabled,
                emfBaselineMicroTesla = d.emfBaselineMicroTesla,
                emfAlertDeltaUt = d.emfAlertDeltaUt
            )
            SettingsSection.TRACKING -> copy(
                trackingMode = d.trackingMode, vioResolution = d.vioResolution,
                vioTargetFps = d.vioTargetFps, stepLengthCm = d.stepLengthCm,
                antiMetalGyroOnly = d.antiMetalGyroOnly, gpsMaxAccuracyM = d.gpsMaxAccuracyM,
                affineRmseToleranceM = d.affineRmseToleranceM
            )
            SettingsSection.RF_HEATMAP -> copy(
                deadzoneThresholdDbm = d.deadzoneThresholdDbm, heatmapMinDbm = d.heatmapMinDbm,
                heatmapMaxDbm = d.heatmapMaxDbm, heatmapPalette = d.heatmapPalette,
                idwCellSizeM = d.idwCellSizeM, idwPowerP = d.idwPowerP, idwMaskRadiusM = d.idwMaskRadiusM,
                pathLossExponentN = d.pathLossExponentN, referenceTxPowerDbm = d.referenceTxPowerDbm,
                apClusterRadiusM = d.apClusterRadiusM,
                etsiPowerEnforcement = d.etsiPowerEnforcement,
                defaultWallAttenuationDb = d.defaultWallAttenuationDb,
                targetCoverageDbm = d.targetCoverageDbm,
                authorizedSsidsAndOuis = d.authorizedSsidsAndOuis,
                leakageThresholdDbm = d.leakageThresholdDbm,
                customApProfilesJson = d.customApProfilesJson
            )
            SettingsSection.ROAMING_ALERTS -> copy(
                roamDeltaDbm = d.roamDeltaDbm, roamHoldSec = d.roamHoldSec,
                roamStressProbeHz = d.roamStressProbeHz, roamMosAlertThreshold = d.roamMosAlertThreshold,
                roamAlertSound = d.roamAlertSound, roamAlertVibrate = d.roamAlertVibrate,
                enableRootSwitch = d.enableRootSwitch
            )
            SettingsSection.LAN_SPEEDTEST -> copy(
                lanCidr = d.lanCidr, lanTimeoutMs = d.lanTimeoutMs,
                lanConcurrency = d.lanConcurrency, lanProtocols = d.lanProtocols,
                lanTcpPorts = d.lanTcpPorts,
                snmpEnabled = d.snmpEnabled, snmpCommunity = d.snmpCommunity,
                enableIpv6Discovery = d.enableIpv6Discovery, enableBannerGrab = d.enableBannerGrab,
                customDnsServer = d.customDnsServer, enablePcapDroidBridge = d.enablePcapDroidBridge,
                unifiControllerUrl = d.unifiControllerUrl, unifiSiteName = d.unifiSiteName,
                unifiTrustLocalCert = d.unifiTrustLocalCert,
                speedtestUrl = d.speedtestUrl,
                iperf3Host = d.iperf3Host, iperf3Port = d.iperf3Port,
                iperf3DurationSec = d.iperf3DurationSec, iperf3Streams = d.iperf3Streams,
                guardEnabled = d.guardEnabled, guardIntervalHours = d.guardIntervalHours,
                guardNotifyUnknown = d.guardNotifyUnknown, guardNotifyOffline = d.guardNotifyOffline
            )
            SettingsSection.STORAGE_EXPORT -> copy(
                safTreeUri = d.safTreeUri, filenameTemplate = d.filenameTemplate,
                enabledExportFormats = d.enabledExportFormats, autoExportOnStop = d.autoExportOnStop,
                exportHeatmapCellSizeM = d.exportHeatmapCellSizeM,
                exportIncludeRawSamples = d.exportIncludeRawSamples,
                sessionRetentionDays = d.sessionRetentionDays,
                photoMaxWidthPx = d.photoMaxWidthPx, photoWebpQuality = d.photoWebpQuality,
                pdfCompanyHeader = d.pdfCompanyHeader, pdfIncludePhotos = d.pdfIncludePhotos,
                pdfIncludeRawTables = d.pdfIncludeRawTables, poeHeadroomPercent = d.poeHeadroomPercent
            )
            SettingsSection.UI_LOGS -> copy(
                uiTheme = d.uiTheme, dashboardMode = d.dashboardMode,
                pinnedQuickActions = d.pinnedQuickActions,
                distanceUnit = d.distanceUnit,
                keepScreenOn = d.keepScreenOn,
                enableFloatingHud = d.enableFloatingHud,
                floatingHudOpacity = d.floatingHudOpacity,
                floatingHudFields = d.floatingHudFields,
                undoStackMaxSize = d.undoStackMaxSize, logLevel = d.logLevel,
                stealthMinBrightness = d.stealthMinBrightness,
                stealthUnlockMethod = d.stealthUnlockMethod, stealthAutoDimSec = d.stealthAutoDimSec,
                aiBackend = d.aiBackend, aiModelName = d.aiModelName,
                ollamaBaseUrl = d.ollamaBaseUrl, aiAnonymizeIdentifiers = d.aiAnonymizeIdentifiers,
                aiAutoRunTools = d.aiAutoRunTools,
                fileTransferPort = d.fileTransferPort, fileTransferRequirePin = d.fileTransferRequirePin,
                vaultLockTimeoutSec = d.vaultLockTimeoutSec, sitesCheckIntervalMin = d.sitesCheckIntervalMin,
                snmpDefaultVersion = d.snmpDefaultVersion, sshDefaultPort = d.sshDefaultPort,
                lanAgentUrl = d.lanAgentUrl, appLanguage = d.appLanguage
            )
        }
    }

    fun toIdwConfig(cellSize: Double = idwCellSizeM): IdwConfig = IdwConfig(
        cellSize = cellSize,
        power = idwPowerP,
        minDbm = heatmapMinDbm.toDouble(),
        maxDbm = heatmapMaxDbm.toDouble(),
        deadzoneThresholdDbm = deadzoneThresholdDbm.toDouble(),
        maxInterpolationRadiusM = idwMaskRadiusM
    )

    fun toApLocatorConfig(): ApLocatorConfig = ApLocatorConfig(
        txPowerAt1mDbm = referenceTxPowerDbm,
        pathLossExponentN = pathLossExponentN
    )

    fun toPdrConfig(): PdrConfig = PdrConfig(
        stepLengthMeters = stepLengthCm / 100.0,
        maxGpsAccuracyMeters = gpsMaxAccuracyM
    )

    fun toRoamingAdviceConfig(): RoamingAdviceConfig = RoamingAdviceConfig(
        deltaThresholdDbm = roamDeltaDbm,
        sustainDurationMs = roamHoldSec * 1_000L
    )

    private fun clampDouble(v: Double, min: Double, max: Double, fallback: Double): Double =
        if (v.isFinite()) v.coerceIn(min, max) else fallback

    private fun clampFloat(v: Float, min: Float, max: Float, fallback: Float): Float =
        if (v.isFinite()) v.coerceIn(min, max) else fallback

    companion object {
        const val SCHEMA_VERSION = 2
        const val DEFAULT_FILENAME_TEMPLATE = "pinglynx_{session}_{date}"
        const val DEFAULT_FLOATING_HUD_FIELDS = "SSID,RSSI,CH,PING,CELL"
        val DEFAULT_PINNED_QUICK_ACTIONS = listOf(
            QuickActionId.SMART_DIAGNOSE,
            QuickActionId.ESX_PROJECTS,
            QuickActionId.DEEP_SCAN,
            QuickActionId.SPEEDTEST,
            QuickActionId.PINGLYNX_AI
        )
        val DEFAULT_LAN_TCP_PORTS = listOf(22, 53, 80, 443, 161, 445, 554, 8080, 8443)
        private val UNSAFE_FILENAME_CHARS = Regex("[\\\\/:*?\"<>|]+")
    }
}
