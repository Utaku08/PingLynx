package com.example.wiprober.ui.features.mapper

import androidx.camera.core.Preview
import androidx.compose.runtime.Immutable
import com.example.wiprober.JsonModel
import com.example.wiprober.core.engine.EngineState
import com.example.wiprober.data.db.FloorSurvey
import com.example.wiprober.data.db.SiteProject
import com.example.wiprober.engine.mapper.CompositeApHeatmap
import com.example.wiprober.engine.mapper.SitePhotoPin
import com.example.wiprober.engine.predictive.WallMaterial
import com.example.wiprober.engine.predictive.WallSegment
import com.example.wiprober.engine.roaming.RoamDropEvent
import com.example.wiprober.engine.roaming.RoamingCapabilities
import com.example.wiprober.mapper.engine.CoordinateSource
import com.example.wiprober.mapper.engine.DeadzoneCluster
import com.example.wiprober.mapper.engine.EstimatedApLocation
import com.example.wiprober.mapper.engine.ExportFormat
import com.example.wiprober.mapper.engine.GeoAnchor
import com.example.wiprober.mapper.engine.HeatmapGrid
import com.example.wiprober.mapper.engine.RfBand
import com.example.wiprober.mapper.engine.RoamingEvent
import com.example.wiprober.mapper.engine.StorageExportResult
import com.example.wiprober.mapper.engine.TrackingMode
import com.example.wiprober.mapper.engine.tracking.CameraSessionOwner
import com.example.wiprober.mapper.engine.tracking.Pose2D
import com.example.wiprober.mapper.engine.tracking.TrackingLifecycleState
import com.example.wiprober.mapper.engine.tracking.TrackingSource
import com.example.wiprober.mapper.engine.tracking.TrackingStatus

/** Quick-select scan intervals surfaced directly in the Mapper HUD bar. */
val QUICK_SCAN_INTERVALS_MS: List<Long> = listOf(500L, 1_000L, 1_500L, 2_000L, 3_000L, 5_000L)

enum class MapperRunState { IDLE, RECORDING, PAUSED }
enum class MapperBackdrop(val label: String) { CAMERA("Cam"), FLOORPLAN("Plan"), GRID("Grille") }
enum class MapperOverlayLayer(val label: String) {
    RSSI("RSSI"),
    INTERFERENCE("CCI/ACI"),
    DIFF_DB("Diff Δ"),
    ROAM_DROPS("Drops"),
    GSM("GSM")
}
enum class CompareMode(val label: String) { SIDE_BY_SIDE("Côte à côte"), OVERLAY_DIFF("Diff Δ dB") }

@JsonModel
@Immutable
data class AutoGnssOrigin(
    val anchor: GeoAnchor,
    val accuracyMeters: Float,
    val capturedAtMs: Long
)

@JsonModel
@Immutable
data class SpectrumApEntry(
    val ssid: String,
    val bssid: String,
    val ouiVendor: String?,
    val wifiStandard: String,
    val security: String,
    val band: RfBand,
    val freqMhz: Int,
    val channel: Int?,
    val widthMhz: Int?,
    val rssiDbm: Int,
    val refRssi1mDbm: Double,
    val txPowerEirpDbm: Double,
    val estimatedDistanceM: Double,
    val ie80211rkv: String,
    val scanTimestampUs: Long,
    val isFresh: Boolean,
    val coChannelCount: Int,
    val adjacentChannelCount: Int,
    val interferenceDbm: Double,
    val congestionScore: Int
)

@Immutable
data class MapperPathPoint(val xM: Double, val yM: Double, val rssiDbm: Int? = null)

@Immutable
data class ImportedFloorplan(val uriString: String, val widthPx: Int, val heightPx: Int, val metersPerPixel: Double = 0.05)

@Immutable
data class SavedSessionInfo(val sessionId: String, val label: String, val sampleCount: Long, val distanceM: Double)

@Immutable
data class SurveyComparisonState(
    val sessionA: SavedSessionInfo,
    val sessionB: SavedSessionInfo,
    val gridA: HeatmapGrid,
    val gridB: HeatmapGrid,
    val diffGrid: HeatmapGrid,
    val meanDeltaDbm: Double,
    val mode: CompareMode = CompareMode.SIDE_BY_SIDE
)

@Immutable
data class MapperUiState(
    val runState: MapperRunState = MapperRunState.IDLE,
    val backdrop: MapperBackdrop = MapperBackdrop.GRID,
    val activeLayer: MapperOverlayLayer = MapperOverlayLayer.RSSI,
    val engineState: EngineState = EngineState.Running,
    val trackingSource: TrackingSource = TrackingSource.PDR,
    val trackingLifecycleState: TrackingLifecycleState = TrackingLifecycleState.IDLE,
    val cameraOwner: CameraSessionOwner = CameraSessionOwner.NONE,
    val trackingStatus: TrackingStatus = TrackingStatus(),
    val pose: Pose2D = Pose2D(),
    val distanceM: Double = 0.0,
    val steps: Int = 0,
    val sampleCount: Long = 0L,
    val undoCount: Int = 0,
    val scanIntervalMs: Long = 1_500L,
    val liveWifiDbm: Int? = null,
    val liveWifiSsid: String? = null,
    val liveWifiBssid: String? = null,
    val liveGsmRsrpDbm: Int? = null,
    val liveGsmLabel: String? = null,
    val liveApVendors: Map<String, String> = emptyMap(),
    val liveSpectrum: List<SpectrumApEntry> = emptyList(),
    val isFreshScan: Boolean = true,
    val isOsScanThrottled: Boolean = false,
    val heatmapGrid: HeatmapGrid? = null,
    val interferenceGrid: HeatmapGrid? = null,
    val compositeHeatmap: CompositeApHeatmap? = null,
    val mergeSelectedSessionIds: Set<String> = emptySet(),
    val path: List<MapperPathPoint> = emptyList(),
    val estimatedAps: List<EstimatedApLocation> = emptyList(),
    val deadzones: List<DeadzoneCluster> = emptyList(),
    val anchors: List<GeoAnchor> = emptyList(),
    val autoGnssOrigin: AutoGnssOrigin? = null,
    val coordinateSource: CoordinateSource = CoordinateSource.LOCAL_METRIC,
    val geoRmseM: Double? = null,
    val floorplan: ImportedFloorplan? = null,
    val detectedWalls: List<WallSegment> = emptyList(),
    val wallDrawMode: Boolean = false,
    val selectedWallMaterial: WallMaterial = WallMaterial.BETON,
    val projects: List<SiteProject> = emptyList(),
    val activeProject: SiteProject? = null,
    val floors: List<FloorSurvey> = emptyList(),
    val activeFloor: FloorSurvey? = null,
    val photoPins: List<SitePhotoPin> = emptyList(),
    val selectedPhotoPin: SitePhotoPin? = null,
    val roamingActive: Boolean = false,
    val voipMos: Double = 4.5,
    val roamDropCount: Int = 0,
    val roamDropEvents: List<RoamDropEvent> = emptyList(),
    val roamingEvents: List<RoamingEvent> = emptyList(),
    val roamingCaps: RoamingCapabilities = RoamingCapabilities(),
    val savedSessions: List<SavedSessionInfo> = emptyList(),
    val comparison: SurveyComparisonState? = null,
    val selectedExportFormats: Set<ExportFormat> = setOf(ExportFormat.HTML, ExportFormat.JSON, ExportFormat.MARKDOWN),
    val safTreeUri: String? = null,
    val isExporting: Boolean = false,
    val exportMessage: String? = null,
    val lastExportResult: StorageExportResult? = null,
    val toastMessage: String? = null,
    val predictiveSim: PredictiveSimState = PredictiveSimState()
) {
    val trackingBadge: String get() = when (trackingSource) {
        TrackingSource.ARCORE -> "AR"
        TrackingSource.NATIVE_VIO -> "VIO"
        TrackingSource.PDR -> "PDR"
        TrackingSource.GPS -> "GPS"
    }
    val siteFloorLabel: String get() = when {
        activeProject != null && activeFloor != null -> "${activeProject.siteName} / ${activeFloor.floorName}"
        activeProject != null -> activeProject.siteName
        else -> "Site / Étage"
    }
}

/** Pure JVM policy guaranteeing Diff Δ never stays locked without an active comparison. */
object MapperLayerResetPolicy {
    fun onCloseComparison(): MapperOverlayLayer = MapperOverlayLayer.RSSI

    fun onSelectLayer(requested: MapperOverlayLayer, hasComparison: Boolean): MapperOverlayLayer =
        if (requested == MapperOverlayLayer.DIFF_DB && !hasComparison) MapperOverlayLayer.RSSI else requested

    fun onStartSurvey(current: MapperOverlayLayer, hasComparison: Boolean, fromIdle: Boolean): MapperOverlayLayer =
        if (fromIdle || (current == MapperOverlayLayer.DIFF_DB && !hasComparison)) MapperOverlayLayer.RSSI else current
}

/** Explicit non-empty callback contract passed into [MapperScreen] (zero default `{}` lambdas). */
data class MapperCallbacks(
    val onStartOrResume: () -> Unit,
    val onPause: () -> Unit,
    val onStop: () -> Unit,
    val onSelectBackdrop: (MapperBackdrop) -> Unit,
    val onSelectTrackingMode: (TrackingMode) -> Unit,
    val onCameraPermissionChanged: (Boolean) -> Unit,
    val onBindPreviewSurface: (Preview.SurfaceProvider?) -> Unit,
    val onSelectScanInterval: (Long) -> Unit,
    val onSelectLayer: (MapperOverlayLayer) -> Unit,
    val onUndoLastPoint: () -> Unit,
    val onRemeasureLastPoint: () -> Unit,
    val onToggleRoamingStress: () -> Unit,
    val onCaptureGpsAnchor: () -> Unit,
    val onAddManualGpsAnchor: (Double, Double) -> Unit,
    val onClearAnchors: () -> Unit,
    val onRequestFloorplanImport: () -> Unit,
    val onUpdateFloorplanScale: (Double) -> Unit,
    val onExtractFloorplanWalls: () -> Unit,
    val onToggleWallDrawMode: () -> Unit,
    val onSelectWallMaterial: (WallMaterial) -> Unit,
    val onAddManualWall: (WallSegment) -> Unit,
    val onUndoWall: () -> Unit,
    val onClearWalls: () -> Unit,
    val onSelectProject: (SiteProject) -> Unit,
    val onCreateProject: (String, String) -> Unit,
    val onSelectFloor: (FloorSurvey) -> Unit,
    val onCreateFloor: (String, Int, Boolean) -> Unit,
    val onAddTextNotePin: (String) -> Unit,
    val onRequestPhotoPin: (String) -> Unit,
    val onSelectPhotoPin: (SitePhotoPin?) -> Unit,
    val onRefreshSessions: () -> Unit,
    val onCompareSessions: (String, String) -> Unit,
    val onSetCompareMode: (CompareMode) -> Unit,
    val onCloseComparison: () -> Unit,
    val onToggleMergeSession: (String) -> Unit,
    val onMergeApSurveys: () -> Unit,
    val onClearCompositeHeatmap: () -> Unit,
    val onToggleExportFormat: (ExportFormat) -> Unit,
    val onRequestSafFolder: () -> Unit,
    val onConfirmExport: () -> Unit,
    val onShareLastExport: () -> Unit,
    val onConsumeToast: () -> Unit,
    val onRetryEngine: () -> Unit,
    val onOpenEsxProjects: () -> Unit,
    val onOpenExportBundle: () -> Unit,
    val onSetSimMode: (PredictiveSimMode) -> Unit,
    val onSetSimBand: (RfBand) -> Unit,
    val onSelectSimProfile: (String) -> Unit,
    val onSelectSimWallMaterial: (WallMaterial) -> Unit,
    val onSelectSimTool: (SimEditTool) -> Unit,
    val onSelectVirtualAp: (String?) -> Unit,
    val onAddVirtualAp: (Float, Float) -> Unit,
    val onMoveVirtualAp: (String, Float, Float) -> Unit,
    val onRotateVirtualAp: (String, Float) -> Unit,
    val onRemoveVirtualAp: (String) -> Unit,
    val onUndoSimWall: () -> Unit
)
