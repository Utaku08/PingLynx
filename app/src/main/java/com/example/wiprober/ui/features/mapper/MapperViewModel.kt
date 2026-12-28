package com.example.wiprober.ui.features.mapper

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import androidx.camera.core.Preview
import androidx.compose.runtime.Immutable
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.wiprober.core.oui.OuiLookupRepository
import com.example.wiprober.core.radio.WifiRadioCodec
import com.example.wiprober.data.db.AppDatabase
import com.example.wiprober.data.db.FloorSurvey
import com.example.wiprober.data.db.SiteProject
import com.example.wiprober.data.db.SurveyIndexRecord
import com.example.wiprober.engine.mapper.*
import com.example.wiprober.engine.predictive.*
import com.example.wiprober.engine.roaming.*
import com.example.wiprober.mapper.engine.*
import com.example.wiprober.mapper.engine.tracking.ArCoreAvailability
import com.example.wiprober.mapper.engine.tracking.ArCoreOptionalProvider
import com.example.wiprober.mapper.engine.tracking.CameraSessionOwner
import com.example.wiprober.mapper.engine.tracking.Pose2D
import com.example.wiprober.mapper.engine.tracking.TrackingDiagnostics
import com.example.wiprober.mapper.engine.tracking.TrackingLifecycleState
import com.example.wiprober.mapper.engine.tracking.TrackingOrchestrator
import com.example.wiprober.mapper.engine.tracking.TrackingSource
import com.example.wiprober.mapper.engine.tracking.TrackingStatus
import java.io.File
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class MapperRunState { IDLE, RECORDING, PAUSED }
enum class MapperBackdrop(val label: String) { CAMERA("Cam"), FLOORPLAN("Plan"), GRID("Grille") }
enum class MapperOverlayLayer(val label: String) { RSSI("RSSI"), DIFF_DB("Diff Δ"), ROAM_DROPS("Drops"), GSM("GSM") }
enum class CompareMode(val label: String) { SIDE_BY_SIDE("Côte à côte"), OVERLAY_DIFF("Diff Δ dB") }

@Immutable
data class MapperPathPoint(val xM: Double, val yM: Double, val rssiDbm: Int? = null)
@Immutable
data class ImportedFloorplan(val uriString: String, val widthPx: Int, val heightPx: Int, val metersPerPixel: Double = 0.05)
@Immutable
data class SavedSessionInfo(val sessionId: String, val label: String, val sampleCount: Long, val distanceM: Double)
private data class UndoEntry(val record: SessionSampleRecord, val wifiAdded: Int)

@Immutable
data class SurveyComparisonState(
    val sessionA: SavedSessionInfo, val sessionB: SavedSessionInfo,
    val gridA: HeatmapGrid, val gridB: HeatmapGrid, val diffGrid: HeatmapGrid,
    val meanDeltaDbm: Double, val mode: CompareMode = CompareMode.SIDE_BY_SIDE
)

@Immutable
data class MapperUiState(
    val runState: MapperRunState = MapperRunState.IDLE,
    val backdrop: MapperBackdrop = MapperBackdrop.GRID,
    val activeLayer: MapperOverlayLayer = MapperOverlayLayer.RSSI,
    val trackingSource: TrackingSource = TrackingSource.PDR,
    val trackingLifecycleState: TrackingLifecycleState = TrackingLifecycleState.IDLE,
    val cameraOwner: CameraSessionOwner = CameraSessionOwner.NONE,
    val trackingStatus: TrackingStatus = TrackingStatus(),
    val pose: Pose2D = Pose2D(),
    val distanceM: Double = 0.0,
    val steps: Int = 0,
    val sampleCount: Long = 0L,
    val undoCount: Int = 0,
    val liveWifiDbm: Int? = null, val liveWifiSsid: String? = null, val liveWifiBssid: String? = null,
    val liveGsmRsrpDbm: Int? = null, val liveGsmLabel: String? = null,
    val liveApVendors: Map<String, String> = emptyMap(),
    val isFreshScan: Boolean = true,
    val isOsScanThrottled: Boolean = false,
    val heatmapGrid: HeatmapGrid? = null, val compositeHeatmap: CompositeApHeatmap? = null,
    val mergeSelectedSessionIds: Set<String> = emptySet(),
    val path: List<MapperPathPoint> = emptyList(), val estimatedAps: List<EstimatedApLocation> = emptyList(),
    val deadzones: List<DeadzoneCluster> = emptyList(), val anchors: List<GeoAnchor> = emptyList(),
    val geoRmseM: Double? = null, val floorplan: ImportedFloorplan? = null,
    val projects: List<SiteProject> = emptyList(), val activeProject: SiteProject? = null,
    val floors: List<FloorSurvey> = emptyList(), val activeFloor: FloorSurvey? = null,
    val photoPins: List<SitePhotoPin> = emptyList(),
    val roamingActive: Boolean = false, val voipMos: Double = 4.5,
    val roamDropCount: Int = 0, val roamDropEvents: List<RoamDropEvent> = emptyList(),
    val roamingCaps: RoamingCapabilities = RoamingCapabilities(),
    val savedSessions: List<SavedSessionInfo> = emptyList(), val comparison: SurveyComparisonState? = null,
    val selectedExportFormats: Set<ExportFormat> = setOf(ExportFormat.HTML, ExportFormat.JSON, ExportFormat.MARKDOWN),
    val safTreeUri: String? = null, val isExporting: Boolean = false, val exportMessage: String? = null,
    val lastExportResult: StorageExportResult? = null, val toastMessage: String? = null,
    val predictiveSim: PredictiveSimState = PredictiveSimState()
) {
    val trackingBadge: String get() = when (trackingSource) {
        TrackingSource.ARCORE -> "AR"; TrackingSource.NATIVE_VIO -> "VIO"; TrackingSource.PDR -> "PDR"; TrackingSource.GPS -> "GPS"
    }
    val siteFloorLabel: String get() = when {
        activeProject != null && activeFloor != null -> "${activeProject.siteName} / ${activeFloor.floorName}"
        activeProject != null -> activeProject.siteName
        else -> "Site / Étage"
    }
}

/** Pure JVM policy guaranteeing Diff Δ never stays locked without an active comparison. */
internal object MapperLayerResetPolicy {
    fun onCloseComparison(): MapperOverlayLayer = MapperOverlayLayer.RSSI

    fun onSelectLayer(requested: MapperOverlayLayer, hasComparison: Boolean): MapperOverlayLayer =
        if (requested == MapperOverlayLayer.DIFF_DB && !hasComparison) MapperOverlayLayer.RSSI else requested

    fun onStartSurvey(current: MapperOverlayLayer, hasComparison: Boolean, fromIdle: Boolean): MapperOverlayLayer =
        if (fromIdle || (current == MapperOverlayLayer.DIFF_DB && !hasComparison)) MapperOverlayLayer.RSSI else current
}

/** UDF ViewModel for Mapper Pro UX (multi-floor, Pause/Resume, Undo, PhotoPins, Roaming MOS, AP-on-a-Stick). */
class MapperViewModel(
    private val appContext: Context,
    private val settingsRepo: MapperSettingsRepository,
    private val tracking: TrackingOrchestrator,
    private val radioEngine: RadioSnapshotEngine,
    private val idwEngine: IdwHeatmapEngine = IdwHeatmapEngine(),
    private val apLocator: ApLocatorEngine = ApLocatorEngine(),
    private val exportManager: StorageExportManager = StorageExportManager(),
    private val photoPinManager: PhotoPinManager = PhotoPinManager(appContext),
    private val roamingEngine: RoamingStressEngine = RoamingStressEngine(linkSource = AndroidConnectionSnapshotSource(appContext)),
    private val apMerger: ApOnStickMerger = ApOnStickMerger(idwEngine),
    private val apCatalog: ApCatalog = ApCatalog(),
    private val wallEngine: WallAttenuationEngine = WallAttenuationEngine()
) : ViewModel() {
    val apCatalogProfiles: StateFlow<List<ApProfile>> get() = apCatalog.profiles
    private var simJob: Job? = null
    private val sessionStore = SurveySessionStore(File(appContext.filesDir, "mapper_sessions"))
    private val _state = MutableStateFlow(MapperUiState())
    val state: StateFlow<MapperUiState> = _state.asStateFlow()

    private var currentSettings = MapperSettings()
    private var activeSessionId: String? = null
    private var sessionCreatedAtMs = 0L
    private var recordJob: Job? = null
    private val recordedSamples = ArrayList<SessionSampleRecord>(256)
    private val wifiSamples = ArrayList<PositionedWifiSample>(512)
    private val recordedRoamingEvents = ArrayList<RoamingEvent>(16)
    private var lastConnectedWifiObs: WifiObservation? = null
    private var lastProcessedScanMicros = 0L
    private var lastFreshScanWallMs = 0L
    private val ouiRepo by lazy { runCatching { OuiLookupRepository.getInstance(appContext) }.getOrNull() }
    private val undoStack = ArrayDeque<UndoEntry>()
    private var currentTransform: GeoAffineTransform? = null
    private var probedArAvailability: ArCoreAvailability = ArCoreAvailability.CHECKING
    private var latestDiagnostics: TrackingDiagnostics = TrackingDiagnostics()

    init {
        viewModelScope.launch {
            currentSettings = settingsRepo.load()
            val canonical = currentSettings.trackingMode.canonical()
            latestDiagnostics = latestDiagnostics.copy(requestedMode = canonical)
            val initialBackdrop = if (canonical == TrackingMode.AUTO_AR_VIO_PDR || canonical == TrackingMode.NATIVE_VIO) {
                MapperBackdrop.CAMERA
            } else MapperBackdrop.GRID
            _state.update {
                it.copy(
                    backdrop = initialBackdrop,
                    safTreeUri = currentSettings.safTreeUri,
                    selectedExportFormats = currentSettings.enabledExportFormats.ifEmpty { setOf(ExportFormat.HTML, ExportFormat.JSON, ExportFormat.MARKDOWN) },
                    trackingStatus = TrackingStatus.fromDiagnostics(latestDiagnostics, probedArAvailability)
                )
            }
            refreshSavedSessions(); loadProjects(); refreshArCoreAvailability()
            launch { settingsRepo.settings.collect { s -> currentSettings = s; tracking.updateSettings(s) } }
            launch { tracking.pose.collect { p -> _state.update { it.copy(pose = p, distanceM = p.distanceM, steps = p.stepCount) } } }
            launch { tracking.cameraOwner.collect { owner -> _state.update { it.copy(cameraOwner = owner) } } }
            launch { tracking.lifecycleState.collect { ls -> _state.update { it.copy(trackingLifecycleState = ls) } } }
            launch {
                tracking.diagnostics.collect { d ->
                    latestDiagnostics = d
                    _state.update { it.copy(trackingSource = d.activeSource, trackingStatus = TrackingStatus.fromDiagnostics(d, probedArAvailability)) }
                }
            }
            launch {
                roamingEngine.state.collect { rs ->
                    _state.update { it.copy(roamingActive = rs.running, voipMos = rs.voipMos, roamDropCount = rs.events.size, roamDropEvents = rs.events, roamingCaps = rs.capabilities) }
                }
            }
            launch { pollRadioHud() }
        }
    }

    private fun refreshArCoreAvailability() = viewModelScope.launch {
        probedArAvailability = ArCoreOptionalProvider.probeAvailability(appContext)
        _state.update { it.copy(trackingStatus = TrackingStatus.fromDiagnostics(latestDiagnostics, probedArAvailability)) }
    }

    fun selectTrackingMode(mode: TrackingMode) {
        val canonical = mode.canonical()
        val nextSettings = currentSettings.copy(trackingMode = canonical)
        currentSettings = nextSettings
        tracking.updateSettings(nextSettings)
        val nextBackdrop = when {
            (canonical == TrackingMode.AUTO_AR_VIO_PDR || canonical == TrackingMode.NATIVE_VIO) && _state.value.backdrop == MapperBackdrop.GRID -> MapperBackdrop.CAMERA
            canonical == TrackingMode.PDR_ONLY && _state.value.backdrop == MapperBackdrop.CAMERA -> if (_state.value.floorplan != null) MapperBackdrop.FLOORPLAN else MapperBackdrop.GRID
            else -> _state.value.backdrop
        }
        val diag = latestDiagnostics.copy(requestedMode = canonical)
        latestDiagnostics = diag
        _state.update { it.copy(backdrop = nextBackdrop, trackingStatus = TrackingStatus.fromDiagnostics(diag, probedArAvailability)) }
        viewModelScope.launch { runCatching { settingsRepo.update { it.copy(trackingMode = canonical) } } }
    }

    fun onCameraPermissionChanged(granted: Boolean) = viewModelScope.launch {
        probedArAvailability = ArCoreOptionalProvider.probeAvailability(appContext)
        _state.update { it.copy(trackingStatus = TrackingStatus.fromDiagnostics(latestDiagnostics, probedArAvailability)) }
        if (granted && _state.value.runState == MapperRunState.RECORDING) tracking.startTracking(currentSettings)
    }

    fun attachCameraLifecycle(owner: LifecycleOwner?) = tracking.attachCameraLifecycle(owner)
    fun bindPreviewSurface(provider: Preview.SurfaceProvider?) = tracking.bindPreviewSurface(provider)
    fun selectBackdrop(backdrop: MapperBackdrop) = _state.update { it.copy(backdrop = backdrop) }
    fun selectLayer(layer: MapperOverlayLayer) {
        val resolved = MapperLayerResetPolicy.onSelectLayer(layer, _state.value.comparison != null)
        if (layer == MapperOverlayLayer.DIFF_DB && resolved == MapperOverlayLayer.RSSI) {
            _state.update { it.copy(activeLayer = resolved, toastMessage = "Sélectionnez 2 sessions via Diff Avant/Après") }
            return
        }
        _state.update { it.copy(activeLayer = resolved) }
    }
    fun consumeToast() = _state.update { it.copy(toastMessage = null) }
    fun setCompareMode(mode: CompareMode) = _state.update { st -> st.copy(comparison = st.comparison?.copy(mode = mode)) }
    fun closeComparison() = _state.update { it.copy(comparison = null, activeLayer = MapperLayerResetPolicy.onCloseComparison()) }
    fun startSurvey() = startOrResume()
    fun clearCompositeHeatmap() = _state.update { it.copy(compositeHeatmap = null) }
    fun updateSafTreeUri(uri: String?) = _state.update { it.copy(safTreeUri = uri) }
    fun toggleExportFormat(format: ExportFormat) = _state.update { st ->
        val cur = st.selectedExportFormats
        st.copy(selectedExportFormats = if (format in cur && cur.size > 1) cur - format else cur + format)
    }

    fun loadProjects() = viewModelScope.launch(Dispatchers.IO) {
        val db = AppDatabase.getInstance(appContext)
        val projects = db.siteProjectDao().getAll()
        val active = _state.value.activeProject?.let { cur -> projects.firstOrNull { it.id == cur.id } } ?: projects.firstOrNull()
        val floors = active?.let { db.floorSurveyDao().getByProject(it.id) } ?: emptyList()
        val activeFloor = _state.value.activeFloor?.let { cur -> floors.firstOrNull { it.id == cur.id } } ?: floors.firstOrNull()
        _state.update { it.copy(projects = projects, activeProject = active, floors = floors, activeFloor = activeFloor) }
        if (active != null) reloadPhotoPins(active.id.toString(), activeFloor?.id?.toString())
    }

    fun createProject(client: String, siteName: String) = viewModelScope.launch(Dispatchers.IO) {
        val name = siteName.trim().ifEmpty { return@launch }
        val db = AppDatabase.getInstance(appContext)
        val id = db.siteProjectDao().insert(SiteProject(client = client.trim(), siteName = name))
        if (id >= 0L) {
            val proj = SiteProject(id = id, client = client.trim(), siteName = name)
            _state.update { it.copy(activeProject = proj, floors = emptyList(), activeFloor = null, toastMessage = "Projet « $name » créé") }
            loadProjects()
        }
    }

    fun selectProject(project: SiteProject) = viewModelScope.launch(Dispatchers.IO) {
        val floors = AppDatabase.getInstance(appContext).floorSurveyDao().getByProject(project.id)
        val first = floors.firstOrNull()
        _state.update { it.copy(activeProject = project, floors = floors, activeFloor = first) }
        reloadPhotoPins(project.id.toString(), first?.id?.toString())
    }

    fun createFloor(floorName: String, levelIndex: Int, isBaseline: Boolean = false) = viewModelScope.launch(Dispatchers.IO) {
        val proj = _state.value.activeProject ?: run { _state.update { it.copy(toastMessage = "Créez d'abord un site") }; return@launch }
        val name = floorName.trim().ifEmpty { return@launch }
        val id = AppDatabase.getInstance(appContext).floorSurveyDao().insert(
            FloorSurvey(projectId = proj.id, floorName = name, levelIndex = levelIndex, floorplanUri = _state.value.floorplan?.uriString, scaleMetersPerPx = _state.value.floorplan?.metersPerPixel, isBaseline = isBaseline)
        )
        if (id >= 0L) {
            val floors = AppDatabase.getInstance(appContext).floorSurveyDao().getByProject(proj.id)
            val created = floors.firstOrNull { it.id == id }
            _state.update { it.copy(floors = floors, activeFloor = created, toastMessage = "Étage « $name » ajouté") }
            reloadPhotoPins(proj.id.toString(), id.toString())
        }
    }

    fun selectFloor(floor: FloorSurvey) {
        _state.update { it.copy(activeFloor = floor) }
        _state.value.activeProject?.let { p -> viewModelScope.launch(Dispatchers.IO) { reloadPhotoPins(p.id.toString(), floor.id.toString()) } }
    }

    fun startOrResume() {
        val st = _state.value
        if (st.runState == MapperRunState.RECORDING) return
        if (st.runState == MapperRunState.IDLE) {
            val id = "srv_${System.currentTimeMillis()}"
            activeSessionId = id; sessionCreatedAtMs = System.currentTimeMillis()
            recordedSamples.clear(); wifiSamples.clear(); recordedRoamingEvents.clear(); undoStack.clear()
            lastConnectedWifiObs = null; lastProcessedScanMicros = 0L; lastFreshScanWallMs = 0L; currentTransform = null
            idwEngine.resetLive(); tracking.reset()
            _state.update {
                it.copy(
                    runState = MapperRunState.RECORDING,
                    activeLayer = MapperLayerResetPolicy.onStartSurvey(it.activeLayer, hasComparison = false, fromIdle = true),
                    sampleCount = 0L, undoCount = 0, distanceM = 0.0, steps = 0,
                    heatmapGrid = null, compositeHeatmap = null, path = emptyList(), estimatedAps = emptyList(),
                    deadzones = emptyList(), anchors = emptyList(), geoRmseM = null, comparison = null,
                    isFreshScan = true, isOsScanThrottled = false
                )
            }
            viewModelScope.launch { runCatching { sessionStore.createSession(id, sessionCreatedAtMs) } }
        } else {
            // Resume preserves pose, path, undo stack, and recorded samples seamlessly.
            _state.update {
                val safeLayer = MapperLayerResetPolicy.onStartSurvey(it.activeLayer, it.comparison != null, fromIdle = false)
                it.copy(runState = MapperRunState.RECORDING, activeLayer = safeLayer, toastMessage = "Reprise de la marche")
            }
        }
        tracking.startTracking(currentSettings)
        recordJob?.cancel()
        recordJob = viewModelScope.launch {
            while (isActive) { captureAndRecordSample(); delay(currentSettings.scanIntervalMs.coerceIn(500L, 10_000L)) }
        }
    }

    fun pause() {
        if (_state.value.runState != MapperRunState.RECORDING) return
        recordJob?.cancel(); recordJob = null; tracking.stopTracking()
        _state.update { it.copy(runState = MapperRunState.PAUSED, toastMessage = "En pause — position conservée") }
    }

    fun stopSession() {
        recordJob?.cancel(); recordJob = null; tracking.stopTracking()
        val id = activeSessionId; val snap = _state.value
        _state.update { it.copy(runState = MapperRunState.IDLE) }
        if (id != null && snap.sampleCount > 0L) {
            viewModelScope.launch {
                val summary = SessionSummary(id, sessionCreatedAtMs, System.currentTimeMillis(), snap.sampleCount, snap.steps, snap.distanceM, snap.anchors, snap.estimatedAps, emptyList())
                runCatching { sessionStore.writeSummary(summary) }
                refreshSavedSessions()
            }
        }
    }

    /** Undoes the last [count] recorded points and rebuilds IDW + AP positions off MainThread. */
    fun undoLastPoints(count: Int = 1) {
        val n = count.coerceAtLeast(1).coerceAtMost(undoStack.size)
        if (n == 0) { _state.update { it.copy(toastMessage = "Aucun point à annuler") }; return }
        repeat(n) {
            val entry = undoStack.removeLast()
            if (recordedSamples.isNotEmpty()) recordedSamples.removeAt(recordedSamples.lastIndex)
            repeat(entry.wifiAdded) { if (wifiSamples.isNotEmpty()) wifiSamples.removeAt(wifiSamples.lastIndex) }
        }
        val pathCopy = recordedSamples.map { r -> MapperPathPoint(r.localX, r.localY, primaryDbm(r.sample)) }
        val heatCopy = recordedSamples.mapNotNull { r -> primaryDbm(r.sample)?.let { HeatmapSample(r.localX, r.localY, it.toDouble()) } }
        val wifiCopy = wifiSamples.toList(); val uCnt = undoStack.size
        viewModelScope.launch(Dispatchers.Default) {
            val grid = if (heatCopy.isNotEmpty()) idwEngine.compute(heatCopy, IdwConfig.fromSettings(currentSettings)) else null
            val aps = if (wifiCopy.isNotEmpty()) apLocator.estimateApPositions(wifiCopy, currentSettings, currentTransform) else emptyList()
            _state.update { it.copy(sampleCount = recordedSamples.size.toLong(), undoCount = uCnt, path = pathCopy, heatmapGrid = grid, deadzones = grid?.deadzones ?: emptyList(), estimatedAps = aps, toastMessage = "$n point(s) annulé(s)") }
        }
    }

    /** Replaces the last recorded point with a fresh RF capture at its original pose. */
    fun remeasureLastPoint() {
        val last = undoStack.peekLast()?.record ?: run { _state.update { it.copy(toastMessage = "Aucun point à remesurer") }; return }
        undoLastPoints(1)
        viewModelScope.launch { captureAndRecordSample(overridePose = Pose2D(xM = last.localX, yM = last.localY, yawRad = last.headingRad)) }
    }

    fun addTextNotePin(note: String) = viewModelScope.launch(Dispatchers.IO) {
        val projId = activeProjectDirId(); val floorId = _state.value.activeFloor?.id?.toString()
        photoPinManager.addTextNotePin(projId, currentPinAnchor(), note, floorId)
            .onSuccess { reloadPhotoPins(projId, floorId); _state.update { it.copy(toastMessage = "Note géolocalisée ajoutée") } }
            .onFailure { e -> _state.update { it.copy(toastMessage = "Erreur note: ${e.message}") } }
    }

    fun capturePhotoPin(sourceUri: Uri, note: String = "") = viewModelScope.launch(Dispatchers.IO) {
        val projId = activeProjectDirId(); val floorId = _state.value.activeFloor?.id?.toString()
        photoPinManager.capturePhotoPin(projId, sourceUri, currentPinAnchor(), note, floorId)
            .onSuccess { pin -> reloadPhotoPins(projId, floorId); _state.update { it.copy(toastMessage = "Photo WebP (${pin.photoSizeBytes / 1024} Ko) épinglée") } }
            .onFailure { e -> _state.update { it.copy(toastMessage = "Erreur photo: ${e.message}") } }
    }

    fun toggleRoamingStress() {
        if (_state.value.roamingActive) { roamingEngine.stop(); _state.update { it.copy(toastMessage = "Stress roaming arrêté") }; return }
        val gw = AndroidConnectionSnapshotSource.resolveDefaultGatewayIp(appContext)
        if (gw.isNullOrBlank()) { _state.update { it.copy(toastMessage = "Passerelle Wi-Fi introuvable") }; return }
        roamingEngine.start(viewModelScope, gw) {
            val st = _state.value
            val geo = currentTransform?.localToGeo(st.pose.xM, st.pose.yM)
            GeoPositionSnapshot(st.pose.xM, st.pose.yM, geo?.latitude, geo?.longitude)
        }
        _state.update { it.copy(toastMessage = "Probe 5 Hz actif ($gw)") }
    }

    fun toggleMergeSession(sessionId: String) = _state.update { st ->
        val next = if (sessionId in st.mergeSelectedSessionIds) st.mergeSelectedSessionIds - sessionId else st.mergeSelectedSessionIds + sessionId
        st.copy(mergeSelectedSessionIds = next)
    }

    fun mergeSelectedApSurveys() {
        val ids = _state.value.mergeSelectedSessionIds.toList()
        if (ids.size < 2) { _state.update { it.copy(toastMessage = "Sélectionnez au moins 2 scans AP") }; return }
        viewModelScope.launch(Dispatchers.Default) {
            val surveys = ids.mapIndexedNotNull { idx, id ->
                val list = ArrayList<HeatmapSample>()
                sessionStore.forEachSample(id) { r -> primaryDbm(r.sample)?.let { list += HeatmapSample(r.localX, r.localY, it.toDouble()) } }
                if (list.isEmpty()) null else ApOnStickSurvey(id, "AP-${idx + 1}", list)
            }
            if (surveys.size < 2) { _state.update { it.copy(toastMessage = "Scans sélectionnés vides") }; return@launch }
            val merged = apMerger.merge(surveys, IdwConfig.fromSettings(currentSettings))
            _state.update {
                it.copy(
                    compositeHeatmap = merged, heatmapGrid = merged.compositeGrid, activeLayer = MapperOverlayLayer.RSSI,
                    toastMessage = "Fusion %d AP · Couv. %.0f%% · Chevauchement %.0f%%".format(Locale.US, surveys.size, merged.coveragePct, merged.overlapCoveragePct)
                )
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun captureCurrentGpsAnchor() {
        val lm = appContext.getSystemService(LocationManager::class.java)
        val loc = runCatching { lm?.getLastKnownLocation(LocationManager.GPS_PROVIDER) ?: lm?.getLastKnownLocation(LocationManager.NETWORK_PROVIDER) }.getOrNull()
        if (loc == null) { _state.update { it.copy(toastMessage = "Aucun fix GPS récent disponible") }; return }
        tracking.ingestGpsFix(loc.latitude, loc.longitude, loc.accuracy, loc.time)
        addGpsAnchor(loc.latitude, loc.longitude)
    }

    fun addGpsAnchor(latitude: Double, longitude: Double) {
        if (!latitude.isFinite() || !longitude.isFinite() || latitude !in -89.9..89.9 || longitude !in -180.0..180.0) { _state.update { it.copy(toastMessage = "Coordonnées GPS invalides") }; return }
        val pose = _state.value.pose
        val next = (_state.value.anchors + GeoAnchor(pose.xM, pose.yM, latitude, longitude)).takeLast(3)
        val fit = if (next.size >= 2) GeoAffineTransform.fitValidated(next, currentSettings) else null
        currentTransform = fit?.getOrNull()
        val aps = apLocator.estimateApPositions(wifiSamples.toList(), currentSettings, currentTransform)
        val msg = when { next.size < 2 -> "Ancre ${next.size}/3 posée"; fit?.isSuccess == true -> "Calibration GPS OK (RMSE %.1fm)".format(Locale.US, currentTransform?.rmseMeters ?: 0.0); else -> "Erreur ancrage: ${fit?.exceptionOrNull()?.message ?: "colinéaire"}" }
        _state.update { it.copy(anchors = next, geoRmseM = currentTransform?.rmseMeters, estimatedAps = aps, toastMessage = msg) }
    }

    fun clearAnchors() { currentTransform = null; _state.update { it.copy(anchors = emptyList(), geoRmseM = null, toastMessage = "Ancres GPS effacées") } }

    fun importFloorplan(uri: Uri, metersPerPixel: Double = 0.05) = viewModelScope.launch(Dispatchers.IO) {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        runCatching { appContext.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) } }
        if (opts.outWidth <= 0 || opts.outHeight <= 0) { _state.update { it.copy(toastMessage = "Dimensions du plan illisibles") }; return@launch }
        _state.update { it.copy(floorplan = ImportedFloorplan(uri.toString(), opts.outWidth, opts.outHeight, metersPerPixel.coerceIn(0.005, 1.0)), backdrop = MapperBackdrop.FLOORPLAN, toastMessage = "Plan importé (${opts.outWidth}×${opts.outHeight}px)") }
    }

    fun updateFloorplanScale(metersPerPixel: Double) = _state.update { st -> st.copy(floorplan = st.floorplan?.copy(metersPerPixel = metersPerPixel.coerceIn(0.005, 1.0))) }

    fun refreshSavedSessions() = viewModelScope.launch(Dispatchers.IO) {
        val fmt = SimpleDateFormat("dd/MM HH:mm", Locale.FRANCE)
        val list = sessionStore.listSessionIds().reversed().take(24).mapNotNull { id -> sessionStore.readSummary(id)?.let { s -> SavedSessionInfo(id, fmt.format(Date(s.createdAtMs)), s.sampleCount, s.totalDistanceMeters) } }
        _state.update { it.copy(savedSessions = list) }
    }

    fun compareSessions(sessionIdA: String, sessionIdB: String) = viewModelScope.launch(Dispatchers.Default) {
        val recsA = ArrayList<HeatmapSample>(); val recsB = ArrayList<HeatmapSample>()
        sessionStore.forEachSample(sessionIdA) { r -> primaryDbm(r.sample)?.let { recsA += HeatmapSample(r.localX, r.localY, it.toDouble()) } }
        sessionStore.forEachSample(sessionIdB) { r -> primaryDbm(r.sample)?.let { recsB += HeatmapSample(r.localX, r.localY, it.toDouble()) } }
        if (recsA.isEmpty() || recsB.isEmpty()) { _state.update { it.copy(toastMessage = "Session sans mesures RF") }; return@launch }
        val all = recsA + recsB; val pad = 2.0
        val bounds = HeatmapBounds(all.minOf { it.x } - pad, all.minOf { it.y } - pad, all.maxOf { it.x } + pad, all.maxOf { it.y } + pad)
        val cfg = IdwConfig.fromSettings(currentSettings)
        val gA = idwEngine.compute(recsA, cfg, bounds); val gB = idwEngine.compute(recsB, cfg, bounds)
        val diffGrid = idwEngine.computeDeltaGrid(gA, gB, 30f)
        var sum = 0.0; var cnt = 0
        for (d in diffGrid.rssiDbm) if (d.isFinite()) { sum += d; cnt++ }
        val infoA = _state.value.savedSessions.firstOrNull { it.sessionId == sessionIdA } ?: SavedSessionInfo(sessionIdA, sessionIdA, recsA.size.toLong(), 0.0)
        val infoB = _state.value.savedSessions.firstOrNull { it.sessionId == sessionIdB } ?: SavedSessionInfo(sessionIdB, sessionIdB, recsB.size.toLong(), 0.0)
        _state.update { it.copy(activeLayer = MapperOverlayLayer.DIFF_DB, comparison = SurveyComparisonState(infoA, infoB, gA, gB, diffGrid, if (cnt > 0) sum / cnt else 0.0, CompareMode.OVERLAY_DIFF)) }
    }

    fun exportActiveSession(preflight: PreflightReport?) {
        val id = activeSessionId ?: _state.value.savedSessions.firstOrNull()?.sessionId ?: run { _state.update { it.copy(exportMessage = "Aucune session à exporter") }; return }
        viewModelScope.launch {
            _state.update { it.copy(isExporting = true, exportMessage = "Préparation de l'export…") }
            val samples = if (id == activeSessionId && recordedSamples.isNotEmpty()) recordedSamples.toList() else ArrayList<SessionSampleRecord>().also { dst -> sessionStore.forEachSample(id) { dst += it } }
            val templateHtml = withContext(Dispatchers.IO) { runCatching { appContext.assets.open("report_template.html").bufferedReader().use { it.readText() } }.getOrDefault("<html><body><h1>PingLynx</h1></body></html>") }
            val st = _state.value
            val summary = SessionSummary(id, sessionCreatedAtMs.takeIf { it > 0L } ?: System.currentTimeMillis(), System.currentTimeMillis(), samples.size.toLong(), st.steps, st.distanceM, st.anchors, st.estimatedAps, emptyList())
            runCatching {
                exportManager.exportBundle(appContext, StructuredReportInput(id, samples, st.anchors, summary, currentSettings, preflight, roamingEvents = recordedRoamingEvents.toList(), deviceModel = Build.MODEL), templateHtml, st.selectedExportFormats, st.safTreeUri) { p -> _state.update { it.copy(exportMessage = "${p.completed}/${p.total} · ${p.format}") } }
            }.onSuccess { out ->
                runCatching { AppDatabase.getInstance(appContext).surveyIndexDao().insert(SurveyIndexRecord(siteName = id, startTs = summary.createdAtMs, distanceM = st.distanceM, apCount = st.estimatedAps.size, deadzoneCount = st.deadzones.size, exportDir = out.destinationLabel)) }
                _state.update { it.copy(isExporting = false, lastExportResult = out, exportMessage = "Exporté (${out.artifacts.size} fichiers) → ${out.destinationLabel}") }
            }.onFailure { err -> _state.update { it.copy(isExporting = false, exportMessage = "Erreur export: ${err.message}") } }
        }
    }

    fun createShareIntent(): Intent? = _state.value.lastExportResult?.let { exportManager.createShareIntent(appContext, it) }

    fun setSimMode(mode: PredictiveSimMode) { _state.update { it.copy(predictiveSim = it.predictiveSim.copy(mode = mode)) }; if (mode != PredictiveSimMode.REAL) recomputePredictiveSim() }
    fun setSimBand(band: RfBand) { _state.update { it.copy(predictiveSim = it.predictiveSim.copy(band = band)) }; recomputePredictiveSim() }
    fun selectSimProfile(id: String) = _state.update { it.copy(predictiveSim = it.predictiveSim.copy(selectedProfileId = id)) }
    fun selectSimWallMaterial(m: WallMaterial) = _state.update { it.copy(predictiveSim = it.predictiveSim.copy(selectedWallMaterial = m)) }
    fun selectSimTool(t: SimEditTool) = _state.update { it.copy(predictiveSim = it.predictiveSim.copy(tool = t)) }
    fun selectVirtualAp(id: String?) = _state.update { it.copy(predictiveSim = it.predictiveSim.copy(selectedApId = id)) }
    fun setSimPathLossN(n: Float) { _state.update { it.copy(predictiveSim = it.predictiveSim.copy(pathLossN = n.coerceIn(20f, 45f))) }; recomputePredictiveSim() }
    fun addVirtualAp(xM: Float, yM: Float) {
        val sim = _state.value.predictiveSim; val ap = PlacedAp("vap_${System.currentTimeMillis()}_${sim.virtualAps.size}", apCatalog.findById(sim.selectedProfileId) ?: ApCatalog.U7_LR, xM, yM, band = sim.band)
        _state.update { it.copy(predictiveSim = sim.copy(mode = if (sim.mode == PredictiveSimMode.REAL) PredictiveSimMode.SIMULATED else sim.mode, virtualAps = sim.virtualAps + ap, selectedApId = ap.id)) }; recomputePredictiveSim()
    }
    fun moveVirtualAp(id: String, xM: Float, yM: Float) { _state.update { st -> st.copy(predictiveSim = st.predictiveSim.copy(virtualAps = st.predictiveSim.virtualAps.map { if (it.id == id) it.copy(x = xM, y = yM) else it })) }; recomputePredictiveSim() }
    fun rotateVirtualAp(id: String, az: Float) { val a = ((az % 360f) + 360f) % 360f; _state.update { st -> st.copy(predictiveSim = st.predictiveSim.copy(virtualAps = st.predictiveSim.virtualAps.map { if (it.id == id) it.copy(azimuthDeg = a) else it })) }; recomputePredictiveSim() }
    fun removeVirtualAp(id: String) { _state.update { st -> val s = st.predictiveSim; val n = s.virtualAps.filterNot { it.id == id }; st.copy(predictiveSim = s.copy(virtualAps = n, selectedApId = if (s.selectedApId == id) n.lastOrNull()?.id else s.selectedApId)) }; recomputePredictiveSim() }
    fun addSimWall(w: WallSegment) { _state.update { st -> st.copy(predictiveSim = st.predictiveSim.copy(walls = st.predictiveSim.walls + w)) }; recomputePredictiveSim() }
    fun removeLastSimWall() { _state.update { st -> val w = st.predictiveSim.walls; if (w.isEmpty()) st else st.copy(predictiveSim = st.predictiveSim.copy(walls = w.dropLast(1))) }; recomputePredictiveSim() }
    fun clearSimWalls() { _state.update { st -> st.copy(predictiveSim = st.predictiveSim.copy(walls = emptyList())) }; recomputePredictiveSim() }
    private fun recomputePredictiveSim() {
        simJob?.cancel(); val st = _state.value; val sim = st.predictiveSim
        if (sim.virtualAps.isEmpty()) { _state.update { it.copy(predictiveSim = it.predictiveSim.copy(simResult = null, combinedGrid = null)) }; return }
        val bounds = st.heatmapGrid?.takeIf { it.cols > 0 && it.rows > 0 }?.let { HeatmapBounds(it.originX, it.originY, it.originX + it.cols * it.cellSize, it.originY + it.rows * it.cellSize) }
            ?: run { val xs = sim.virtualAps.map { it.x.toDouble() } + sim.walls.flatMap { listOf(it.x1.toDouble(), it.x2.toDouble()) }; val ys = sim.virtualAps.map { it.y.toDouble() } + sim.walls.flatMap { listOf(it.y1.toDouble(), it.y2.toDouble()) }; HeatmapBounds((xs.minOrNull() ?: 0.0) - 8.0, (ys.minOrNull() ?: 0.0) - 8.0, (xs.maxOrNull() ?: 0.0) + 8.0, (ys.maxOrNull() ?: 0.0) + 8.0) }
        val cfg = PredictiveConfig(pathLossN5 = sim.pathLossN, pathLossN24 = (sim.pathLossN - 2f).coerceAtLeast(20f), pathLossN6 = sim.pathLossN + 1f)
        simJob = viewModelScope.launch(Dispatchers.Default) { val res = wallEngine.solve(bounds, sim.virtualAps, sim.walls, cfg); _state.update { it.copy(predictiveSim = it.predictiveSim.copy(simResult = res, combinedGrid = mergeRealAndSimGrids(st.heatmapGrid, res.grid, cfg.minDbm, cfg.maxDbm))) } }
    }

    private suspend fun pollRadioHud() {
        while (viewModelScope.isActive) { if (_state.value.runState != MapperRunState.RECORDING) updateHudFromSample(radioEngine.capture()); delay(2_000L) }
    }

    private suspend fun captureAndRecordSample(overridePose: Pose2D? = null) {
        val sample = radioEngine.capture(); updateHudFromSample(sample)
        val pose = overridePose ?: _state.value.pose; val id = activeSessionId ?: return
        val seq = recordedSamples.size.toLong() + 1L
        val record = SessionSampleRecord(seq, pose.xM, pose.yM, pose.yawRad, sample)
        recordedSamples.add(record); sessionStore.enqueueSample(id, record)
        val connected = sample.wifi.firstOrNull { it.isConnected }
        val prevConnected = lastConnectedWifiObs
        if (connected != null && prevConnected != null && !prevConnected.bssid.equals(connected.bssid, ignoreCase = true)) {
            recordedRoamingEvents += RoamingEvent(
                timestampMs = sample.timestampMs,
                fromBssid = prevConnected.bssid,
                toBssid = connected.bssid,
                ssid = connected.ssid.ifBlank { prevConnected.ssid },
                latencyMs = (sample.timestampMs - lastFreshScanWallMs).coerceAtLeast(0L),
                dropped = false,
                fromRssiDbm = prevConnected.rssiDbm,
                toRssiDbm = connected.rssiDbm
            )
        }
        if (connected != null) lastConnectedWifiObs = connected
        for (obs in sample.wifi) wifiSamples.add(PositionedWifiSample(pose.xM, pose.yM, obs))
        if (undoStack.size >= 128) undoStack.removeFirst()
        undoStack.addLast(UndoEntry(record, sample.wifi.size))
        val dbm = primaryDbm(sample)
        val grid = dbm?.let { idwEngine.pushLiveSample(HeatmapSample(pose.xM, pose.yM, it.toDouble()), currentSettings) }
        val aps = if (seq % 3L == 0L || _state.value.estimatedAps.isEmpty()) withContext(Dispatchers.Default) { apLocator.estimateApPositions(wifiSamples.toList(), currentSettings, currentTransform) } else _state.value.estimatedAps
        _state.update { cur -> cur.copy(sampleCount = seq, undoCount = undoStack.size, path = cur.path + MapperPathPoint(pose.xM, pose.yM, dbm), heatmapGrid = grid ?: cur.heatmapGrid, deadzones = grid?.deadzones ?: cur.deadzones, estimatedAps = aps) }
    }

    private fun updateHudFromSample(sample: RfSample) {
        val nowMs = sample.timestampMs.takeIf { it > 0L } ?: System.currentTimeMillis()
        val maxTsMicros = sample.wifi.maxOfOrNull { it.seenAtMicros } ?: 0L
        val fresh = if (maxTsMicros > 0L) maxTsMicros > lastProcessedScanMicros else sample.isFreshScan
        if (fresh) {
            if (maxTsMicros > 0L) lastProcessedScanMicros = maxTsMicros
            lastFreshScanWallMs = nowMs
        } else if (lastFreshScanWallMs == 0L) {
            lastFreshScanWallMs = nowMs
        }
        val throttleWindowMs = maxOf(2L * currentSettings.scanIntervalMs, 6_000L)
        val throttled = sample.isOsScanThrottled || (!fresh && (nowMs - lastFreshScanWallMs) > throttleWindowMs)
        val wifi = sample.wifi.firstOrNull { it.isConnected } ?: sample.wifi.firstOrNull()
        val cell = sample.cells.firstOrNull { it.isRegistered } ?: sample.cells.firstOrNull()
        val vendors = if (currentSettings.resolveOuiVendors && ouiRepo != null) {
            val map = HashMap<String, String>(sample.wifi.size)
            for (obs in sample.wifi) {
                val b = WifiRadioCodec.normalizeBssid(obs.bssid) ?: continue
                ouiRepo?.lookupVendor(b, true)?.let { map[b] = it }
            }
            map
        } else emptyMap()
        _state.update {
            it.copy(
                liveWifiDbm = wifi?.rssiDbm, liveWifiSsid = wifi?.ssid?.ifBlank { null }, liveWifiBssid = wifi?.bssid,
                liveGsmRsrpDbm = cell?.primarySignalDbm, liveGsmLabel = cell?.let { c -> "${c.tech.name.take(3)} ${c.operator.take(8)}" },
                liveApVendors = if (vendors.isNotEmpty()) it.liveApVendors + vendors else it.liveApVendors,
                isFreshScan = fresh, isOsScanThrottled = throttled
            )
        }
    }

    private suspend fun reloadPhotoPins(projectId: String, floorId: String?) {
        val pins = photoPinManager.listPins(projectId, floorId)
        _state.update { it.copy(photoPins = pins) }
    }

    private fun activeProjectDirId(): String = _state.value.activeProject?.id?.toString() ?: activeSessionId ?: "default_site"

    private fun currentPinAnchor(): PhotoPinAnchor {
        val st = _state.value; val geo = currentTransform?.localToGeo(st.pose.xM, st.pose.yM)
        return PhotoPinAnchor(st.pose.xM, st.pose.yM, geo?.latitude, geo?.longitude, st.liveWifiBssid, st.liveWifiDbm)
    }

    private fun primaryDbm(sample: RfSample): Int? =
        (sample.wifi.firstOrNull { it.isConnected } ?: sample.wifi.firstOrNull())?.rssiDbm
            ?: (sample.cells.firstOrNull { it.isRegistered } ?: sample.cells.firstOrNull())?.primarySignalDbm

    override fun onCleared() { simJob?.cancel(); recordJob?.cancel(); roamingEngine.stop(); tracking.stopTracking(); sessionStore.close(); super.onCleared() }

    class Factory(private val context: Context) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            val app = context.applicationContext
            return MapperViewModel(app, MapperSettingsRepository(app), TrackingOrchestrator.create(app), RadioSnapshotEngine(app)) as T
        }
    }
}
