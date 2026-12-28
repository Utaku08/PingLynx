package io.pinglynx.feature.privacy

import com.example.wiprober.core.engine.EngineState
import com.example.wiprober.core.result.AppResult
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/** Five-tab navigation model for `:features:feature-privacy-shield`. */
enum class PrivacyTab(val label: String) {
    CAMERAS("Caméras"),
    TRACKERS("Trackers BLE"),
    RADAR("Radar"),
    EMF("EMF µT"),
    IR_CAMERA("IR / Optique")
}

/** Detected local camera protocol category (pure JVM). */
enum class PrivacyCameraProtocol {
    ONVIF,
    RTSP,
    HIKVISION_SDK,
    DAHUA_P2P,
    XIONGMAI_P2P,
    TUTK_P2P,
    RTMP,
    HTTP_CAM
}

/** Consumer Bluetooth tracker protocol family (pure JVM). */
enum class PrivacyTrackerBrand(val displayName: String) {
    APPLE_AIRTAG("Apple AirTag"),
    APPLE_FIND_MY_ACCESSORY("Apple Find My Accessory"),
    SAMSUNG_SMARTTAG("Samsung SmartTag"),
    TILE("Tile Tracker"),
    GOOGLE_FIND_MY("Google Find My Device"),
    DULT_TRACKER("DULT Unwanted Tracker"),
    UNKNOWN_BLE_TRACKER("Unknown BLE Tracker")
}

/** Hot/cold proximity band derived from a `0..100` score. */
enum class PrivacyProximityZone(val label: String) {
    BURNING_HOT("Burning Hot"),
    HOT("Hot"),
    WARM("Warm"),
    COOL("Cool"),
    COLD("Cold")
}

/** Relative movement trend from smoothed RSSI deltas. */
enum class PrivacyProximityTrend {
    APPROACHING,
    STEADY,
    RECEDING
}

/** Multi-location stalking persistence risk level. */
enum class PrivacyStalkingRisk {
    NONE,
    LOW,
    ELEVATED,
    HIGH
}

/** 3-axis magnetometer alert severity. */
enum class PrivacyEmfAlertLevel {
    NORMAL,
    ELEVATED,
    SPIKE_WARNING,
    STRONG_ANOMALY
}

/** Severity classification for detected infrared glint/LED hotspots. */
enum class PrivacyIrHotspotSeverity {
    LOW,
    MEDIUM,
    HIGH
}

/** Severity of an RF Wi-Fi security audit finding. */
enum class PrivacyAuditSeverity {
    INFO,
    LOW,
    MEDIUM,
    HIGH,
    CRITICAL
}

/** Band filter for passive Wi-Fi RF security audit views. */
enum class PrivacyAuditBand(val label: String) {
    ALL("Toutes"),
    BAND_2_4_GHZ("2.4 GHz"),
    BAND_5_GHZ("5 GHz"),
    BAND_6_GHZ("6 GHz")
}

/** Immutable camera candidate emitted during a local RFC1918 sweep. */
data class PrivacyCameraCandidate(
    val ip: String,
    val protocols: Set<PrivacyCameraProtocol>,
    val openCameraPorts: Set<Int>,
    val serverBanner: String = "",
    val onvifXAddr: String = "",
    val confidencePercent: Int,
    val evidenceTags: List<String> = emptyList()
)

/** Snapshot of an ongoing or completed local camera sweep. */
data class PrivacyCameraSweepProgress(
    val scannedHosts: Int,
    val totalHosts: Int,
    val candidates: List<PrivacyCameraCandidate>,
    val isComplete: Boolean,
    val error: String? = null
)

/** Immutable BLE tracker model enriched with proximity and persistence metadata. */
data class PrivacyBleTracker(
    val trackerKey: String,
    val brand: PrivacyTrackerBrand,
    val vendorName: String,
    val macAddress: String,
    val rssiDbm: Int,
    val smoothedRssiDbm: Double,
    val proximityScore: Int,
    val proximityZone: PrivacyProximityZone,
    val trend: PrivacyProximityTrend,
    val estimatedDistanceMeters: Double,
    val isSeparatedFromOwner: Boolean,
    val payloadHint: String,
    val lastSeenMs: Long,
    val seenCount: Int,
    val stalkingRisk: PrivacyStalkingRisk = PrivacyStalkingRisk.NONE,
    val distinctLocations: Int = 0,
    val stalkingReason: String = ""
)

/** Immutable 3-axis magnetometer sample in microtesla (µT). */
data class PrivacyEmfReading(
    val bxUt: Float,
    val byUt: Float,
    val bzUt: Float,
    val magnitudeUt: Float,
    val baselineUt: Float,
    val deltaUt: Float,
    val peakDeltaUt: Float,
    val zScore: Float,
    val alertLevel: PrivacyEmfAlertLevel,
    val timestampMs: Long
)

/** Normalized infrared hotspot coordinate (`0..1`) within an analyzed frame. */
data class PrivacyIrHotspot(
    val xRatio: Float,
    val yRatio: Float,
    val peakLuma: Int,
    val radiusRatio: Float,
    val severity: PrivacyIrHotspotSeverity
)

/**
 * Pure JVM IR inspection frame backed by [argbPixels] for zero-copy rendering performance.
 * Overrides [equals] and [hashCode] using content equality/hashing for Compose/StateFlow safety.
 */
data class PrivacyIrFrame(
    val width: Int,
    val height: Int,
    val argbPixels: IntArray,
    val hotspotCount: Int,
    val peakLuma: Int,
    val hotspots: List<PrivacyIrHotspot> = emptyList(),
    val timestampMs: Long = 0L
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PrivacyIrFrame) return false
        return width == other.width &&
            height == other.height &&
            hotspotCount == other.hotspotCount &&
            peakLuma == other.peakLuma &&
            hotspots == other.hotspots &&
            timestampMs == other.timestampMs &&
            argbPixels.contentEquals(other.argbPixels)
    }

    override fun hashCode(): Int {
        var result = width
        result = 31 * result + height
        result = 31 * result + argbPixels.contentHashCode()
        result = 31 * result + hotspotCount
        result = 31 * result + peakLuma
        result = 31 * result + hotspots.hashCode()
        result = 31 * result + timestampMs.hashCode()
        return result
    }
}

/** Single passive Wi-Fi RF security audit finding. */
data class PrivacyRfAuditFinding(
    val id: String,
    val severity: PrivacyAuditSeverity,
    val band: PrivacyAuditBand,
    val bssid: String,
    val ssid: String,
    val title: String,
    val description: String,
    val remediation: String,
    val riskWeight: Int
)

/** Aggregated passive Wi-Fi RF security audit report (`0..100` risk score). */
data class PrivacyRfAuditReport(
    val riskScore: Int,
    val grade: String,
    val evaluatedApCount: Int,
    val findings: List<PrivacyRfAuditFinding>,
    val summaryByBand: Map<PrivacyAuditBand, Int> = emptyMap(),
    val timestampMs: Long = 0L
)

/** Pure JVM port for local RFC1918 IP/P2P camera discovery sweeps. */
interface CameraSweepPort {
    fun sweep(cidr: String): Flow<PrivacyCameraSweepProgress>
}

/** Pure JVM port for BLE unwanted-tracker scanning and proximity estimation. */
interface BleTrackerPort {
    val degraded: StateFlow<EngineState.Degraded?>
    fun observeTrackers(): Flow<List<PrivacyBleTracker>>
    fun start(): AppResult<Unit>
    fun stop()
}

/** Pure JVM port for 3-axis magnetometer EMF spike detection. */
interface EmfSensorPort {
    val degraded: StateFlow<EngineState.Degraded?>
    fun observeReadings(): Flow<PrivacyEmfReading>
    fun zeroBaseline()
    fun resetPeak()
    fun stop()
}

/** Pure JVM port for IR/optical camera hotspot analysis. */
interface IrCameraPort {
    val degraded: StateFlow<EngineState.Degraded?>
    fun observeFrames(): Flow<PrivacyIrFrame>
    suspend fun start(): AppResult<Unit>
    suspend fun stop()
}

/** Pure JVM port for passive Wi-Fi RF security auditing. */
interface RfSecurityAuditPort {
    suspend fun runAudit(band: PrivacyAuditBand = PrivacyAuditBand.ALL): AppResult<PrivacyRfAuditReport>
}

/** Dependency container injected by `:app` into [PrivacyViewModel.factory]. */
data class PrivacyDependencies(
    val cameraSweep: CameraSweepPort,
    val bleTracker: BleTrackerPort,
    val emfSensor: EmfSensorPort,
    val irCamera: IrCameraPort,
    val rfAudit: RfSecurityAuditPort,
    val ioDispatcher: CoroutineDispatcher
)

/** Typed cross-feature navigation callbacks owned by `:app`. */
data class PrivacyNavigationCallbacks(
    val onBack: () -> Unit = {},
    val onOpenRfAudit: () -> Unit = {}
)

/** Immutable UDF screen state for `:features:feature-privacy-shield`. */
data class PrivacyUiState(
    val activeTab: PrivacyTab = PrivacyTab.CAMERAS,
    val activeCidr: String = "",
    val isSweepingCameras: Boolean = false,
    val cameraProgress: PrivacyCameraSweepProgress? = null,
    val cameraError: String? = null,
    val bleTrackers: List<PrivacyBleTracker> = emptyList(),
    val selectedTrackerKey: String? = null,
    val bleDegraded: EngineState.Degraded? = null,
    val isBleWatching: Boolean = false,
    val emfReading: PrivacyEmfReading? = null,
    val emfHistoryUt: List<Float> = emptyList(),
    val emfDegraded: EngineState.Degraded? = null,
    val isEmfActive: Boolean = false,
    val irFrame: PrivacyIrFrame? = null,
    val irDegraded: EngineState.Degraded? = null,
    val isIrActive: Boolean = false,
    val checkedChecklistIndices: Set<Int> = emptySet(),
    val rfAuditReport: PrivacyRfAuditReport? = null,
    val rfAuditBand: PrivacyAuditBand = PrivacyAuditBand.ALL,
    val isAuditingRf: Boolean = false,
    val rfAuditError: String? = null
) {
    /** Currently selected BLE tracker for the proximity radar, defaulting to the first item. */
    val selectedTracker: PrivacyBleTracker?
        get() = bleTrackers.firstOrNull { it.trackerKey == selectedTrackerKey } ?: bleTrackers.firstOrNull()
}
