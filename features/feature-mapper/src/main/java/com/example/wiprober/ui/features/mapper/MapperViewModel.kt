package com.example.wiprober.ui.features.mapper

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import androidx.camera.core.Preview
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.wiprober.core.engine.EngineState
import com.example.wiprober.core.oui.OuiLookupRepository
import com.example.wiprober.core.radio.WifiRadioCodec
import com.example.wiprober.core.system.SafeCoroutineScope
import com.example.wiprober.data.db.AppDatabase
import com.example.wiprober.data.db.FloorSurvey
import com.example.wiprober.data.db.SiteProject
import com.example.wiprober.data.db.SurveyIndexRecord
import com.example.wiprober.engine.export.AuditPdfInput
import com.example.wiprober.engine.mapper.*
import com.example.wiprober.engine.predictive.*
import com.example.wiprober.engine.roaming.*
import com.example.wiprober.mapper.engine.*
import com.example.wiprober.mapper.engine.tracking.*
import java.io.File
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import kotlin.math.hypot
import kotlin.math.max
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class UndoEntry(val record: SessionSampleRecord, val wifiAdded: Int)

/**
 * Isolated F7a `:features:feature-mapper` ViewModel with SafeCoroutineScope,
 * full Wi-Fi spectrum & CCI/ACI interference scoring, auto-GNSS origin + affine GPS,
 * multi-source wall detection (floorplan / ARCore vertical / RF drop / manual), and export v2.0.
 */
class MapperViewModel(
    private val appContext: Context,
    private val settingsRepo: MapperSettingsRepository,
    private val tracking: TrackingOrchestrator,
    private val radioEngine: RadioSnapshotEngine,
    private val idwEngine: IdwHeatmapEngine = IdwHeatmapEngine(),
    private val interferenceIdwEngine: IdwHeatmapEngine = IdwHeatmapEngine(),
    private val apLocator: ApLocatorEngine = ApLocatorEngine(),
    private val exportManager: StorageExportManager = StorageExportManager(),
    private val photoPinManager: PhotoPinManager = PhotoPinManager(appContext),
    private val roamingEngine: RoamingStressEngine = RoamingStressEngine(linkSource = AndroidConnectionSnapshotSource(appContext)),
    private val apMerger: ApOnStickMerger = ApOnStickMerger(idwEngine),
    private val apCatalog: ApCatalog = ApCatalog(),
    private val wallEngine: WallAttenuationEngine = WallAttenuationEngine(),
    private val securityEvaluator: SecurityAuditEvaluator? = null
) : ViewModel() {

    val apCatalogProfiles: StateFlow<List<ApProfile>> get() = apCatalog.profiles
    private val _errors = MutableSharedFlow<Throwable>(extraBufferCapacity = 8)
    val errors: SharedFlow<Throwable> = _errors.asSharedFlow()
    private val safeScope = SafeCoroutineScope("MapperViewModel", Dispatchers.Default, onError = { _errors.tryEmit(it) })

    private val sessionStore = SurveySessionStore(File(appContext.filesDir, "mapper_sessions"))
    private val _state = MutableStateFlow(MapperUiState())
    val state: StateFlow<MapperUiState> = _state.asStateFlow()

    private var simJob: Job? = null
    private var recordJob: Job? = null
    private var currentSettings = MapperSettings()
    private var activeSessionId: String? = null
    private var sessionCreatedAtMs = 0L
    private val recordedSamples = ArrayList<SessionSampleRecord>(256)
    private val wifiSamples = ArrayList<PositionedWifiSample>(512)
    private val recordedRoamingEvents = ArrayList<RoamingEvent>(16)
    private val undoStack = ArrayDeque<UndoEntry>()
    private var lastConnectedWifiObs: WifiObservation? = null
    private var lastConnectedTsMs = 0L
    private var lastRfDropPose: Triple<Double, Double, Int>? = null
    private var lastProcessedScanMicros = 0L
    private var lastFreshScanWallMs = 0L
    private var currentTransform: GeoAffineTransform? = null
    private var probedArAvailability: ArCoreAvailability = ArCoreAvailability.CHECKING
    private var latestDiagnostics: TrackingDiagnostics = TrackingDiagnostics()
    private val ouiRepo by lazy { runCatching { OuiLookupRepository.getInstance(appContext) }.getOrNull() }

    init {
        safeScope.launchSafe {
            currentSettings = settingsRepo.load().sanitized()
            val canonical = currentSettings.trackingMode.canonical()
            latestDiagnostics = latestDiagnostics.copy(requestedMode = canonical)
            val initialBackdrop = if (canonical == TrackingMode.AUTO_AR_VIO_PDR || canonical == TrackingMode.NATIVE_VIO) {
                MapperBackdrop.CAMERA
            } else MapperBackdrop.GRID
            _state.update {
                it.copy(
                    backdrop = initialBackdrop,
                    scanIntervalMs = currentSettings.scanIntervalMs,
                    safTreeUri = currentSettings.safTreeUri,
                    selectedExportFormats = currentSettings.enabledExportFormats.ifEmpty { setOf(ExportFormat.HTML, ExportFormat.JSON, ExportFormat.MARKDOWN) },
                    trackingStatus = TrackingStatus.fromDiagnostics(latestDiagnostics, probedArAvailability)
                )
            }
            captureAutoGnssOriginIfAvailable()
            refreshSavedSessions(); loadProjects(); refreshArCoreAvailability()
            viewModelScope.launch { settingsRepo.settings.collect { s -> currentSettings = s.sanitized(); tracking.updateSettings(currentSettings); _state.update { it.copy(scanIntervalMs = currentSettings.scanIntervalMs) } } }
            viewModelScope.launch { tracking.pose.collect { p -> _state.update { it.copy(pose = p, distanceM = RfSpectrumMath.round2(p.distanceM), steps = p.stepCount) } } }
            viewModelScope.launch { tracking.cameraOwner.collect { owner -> _state.update { it.copy(cameraOwner = owner) } } }
            viewModelScope.launch { tracking.lifecycleState.collect { ls -> _state.update { it.copy(trackingLifecycleState = ls) } } }
            viewModelScope.launch { tracking.diagnostics.collect { d -> latestDiagnostics = d; _state.update { it.copy(trackingSource = d.activeSource, trackingStatus = TrackingStatus.fromDiagnostics(d, probedArAvailability)) } } }
            viewModelScope.launch { roamingEngine.state.collect { rs -> _state.update { it.copy(roamingActive = rs.running, voipMos = rs.voipMos, roamDropCount = rs.events.size, roamDropEvents = rs.events, roamingCaps = rs.capabilities) } } }
            viewModelScope.launch { pollRadioHud() }
        }
    }

    private fun refreshArCoreAvailability() = safeScope.launchSafe {
        probedArAvailability = ArCoreOptionalProvider.probeAvailability(appContext)
        _state.update { it.copy(trackingStatus = TrackingStatus.fromDiagnostics(latestDiagnostics, probedArAvailability)) }
    }

    fun retryEngine() {
        _state.update { it.copy(engineState = EngineState.Running) }
        if (_state.value.runState == MapperRunState.RECORDING) tracking.startTracking(currentSettings)
        refreshArCoreAvailability()
    }

    fun setScanIntervalMs(intervalMs: Long) {
        val clamped = intervalMs.coerceIn(500L, 10_000L)
        currentSettings = currentSettings.copy(scanIntervalMs = clamped)
        _state.update { it.copy(scanIntervalMs = clamped, toastMessage = "Intervalle de scan : ${clamped} ms") }
        safeScope.launchSafe { runCatching { settingsRepo.update { it.copy(scanIntervalMs = clamped) } } }
    }

    fun selectTrackingMode(mode: TrackingMode) {
        val canonical = mode.canonical()
        val nextSettings = currentSettings.copy(trackingMode = canonical)
        currentSettings = nextSettings; tracking.updateSettings(nextSettings)
        val nextBackdrop = when {
            (canonical == TrackingMode.AUTO_AR_VIO_PDR || canonical == TrackingMode.NATIVE_VIO) && _state.value.backdrop == MapperBackdrop.GRID -> MapperBackdrop.CAMERA
            canonical == TrackingMode.PDR_ONLY && _state.value.backdrop == MapperBackdrop.CAMERA -> if (_state.value.floorplan != null) MapperBackdrop.FLOORPLAN else MapperBackdrop.GRID
            else -> _state.value.backdrop
        }
        latestDiagnostics = latestDiagnostics.copy(requestedMode = canonical)
        _state.update { it.copy(backdrop = nextBackdrop, trackingStatus = TrackingStatus.fromDiagnostics(latestDiagnostics, probedArAvailability)) }
        safeScope.launchSafe { runCatching { settingsRepo.update { it.copy(trackingMode = canonical) } } }
    }

    fun onCameraPermissionChanged(granted: Boolean) = safeScope.launchSafe {
        probedArAvailability = ArCoreOptionalProvider.probeAvailability(appContext)
        _state.update { it.copy(trackingStatus = TrackingStatus.fromDiagnostics(latestDiagnostics, probedArAvailability)) }
        if (granted && _state.value.runState == MapperRunState.RECORDING) tracking.startTracking(currentSettings)
    }

    fun attachCameraLifecycle(owner: LifecycleOwner?) = tracking.attachCameraLifecycle(owner)
    fun bindPreviewSurface(provider: Preview.SurfaceProvider?) = tracking.bindPreviewSurface(provider)
    fun selectBackdrop(backdrop: MapperBackdrop) = _state.update { it.copy(backdrop = backdrop) }
    fun selectPhotoPin(pin: SitePhotoPin?) = _state.update { it.copy(selectedPhotoPin = pin) }
    fun consumeToast() = _state.update { it.copy(toastMessage = null) }
    fun setCompareMode(mode: CompareMode) = _state.update { st -> st.copy(comparison = st.comparison?.copy(mode = mode)) }
    fun closeComparison() = _state.update { it.copy(comparison = null, activeLayer = MapperLayerResetPolicy.onCloseComparison()) }
    fun clearCompositeHeatmap() = _state.update { it.copy(compositeHeatmap = null) }
    fun updateSafTreeUri(uri: String?) = _state.update { it.copy(safTreeUri = uri) }
    fun toggleWallDrawMode() = _state.update { it.copy(wallDrawMode = !it.wallDrawMode) }
    fun selectWallMaterial(material: WallMaterial) = _state.update { it.copy(selectedWallMaterial = material, predictiveSim = it.predictiveSim.copy(selectedWallMaterial = material)) }
    fun selectLayer(layer: MapperOverlayLayer) {
        val resolved = MapperLayerResetPolicy.onSelectLayer(layer, _state.value.comparison != null)
        val msg = if (layer == MapperOverlayLayer.DIFF_DB && resolved == MapperOverlayLayer.RSSI) "Sélectionnez 2 sessions via Diff Avant/Après" else null
        _state.update { it.copy(activeLayer = resolved, toastMessage = msg ?: it.toastMessage) }
    }
    fun toggleExportFormat(format: ExportFormat) = _state.update { st ->
        val cur = st.selectedExportFormats
        st.copy(selectedExportFormats = if (format in cur && cur.size > 1) cur - format else cur + format)
    }

    fun loadProjects() = safeScope.launchSafe(Dispatchers.IO) {
        val db = AppDatabase.getInstance(appContext)
        val projects = db.siteProjectDao().getAll()
        val active = _state.value.activeProject?.let { cur -> projects.firstOrNull { it.id == cur.id } } ?: projects.firstOrNull()
        val floors = active?.let { db.floorSurveyDao().getByProject(it.id) } ?: emptyList()
        val activeFloor = _state.value.activeFloor?.let { cur -> floors.firstOrNull { it.id == cur.id } } ?: floors.firstOrNull()
        _state.update { it.copy(projects = projects, activeProject = active, floors = floors, activeFloor = activeFloor) }
        if (active != null) reloadPhotoPins(active.id.toString(), activeFloor?.id?.toString())
    }

    fun createProject(client: String, siteName: String) = safeScope.launchSafe(Dispatchers.IO) {
        val name = siteName.trim().ifEmpty { return@launchSafe }
        val id = AppDatabase.getInstance(appContext).siteProjectDao().insert(SiteProject(client = client.trim(), siteName = name))
        if (id >= 0L) {
            _state.update { it.copy(activeProject = SiteProject(id, client.trim(), name), floors = emptyList(), activeFloor = null, toastMessage = "Projet « $name » créé") }
            loadProjects()
        }
    }

    fun selectProject(project: SiteProject) = safeScope.launchSafe(Dispatchers.IO) {
        val floors = AppDatabase.getInstance(appContext).floorSurveyDao().getByProject(project.id)
        val first = floors.firstOrNull()
        _state.update { it.copy(activeProject = project, floors = floors, activeFloor = first) }
        reloadPhotoPins(project.id.toString(), first?.id?.toString())
    }

    fun createFloor(floorName: String, levelIndex: Int, isBaseline: Boolean = false) = safeScope.launchSafe(Dispatchers.IO) {
        val proj = _state.value.activeProject ?: run { _state.update { it.copy(toastMessage = "Créez d'abord un site") }; return@launchSafe }
        val name = floorName.trim().ifEmpty { return@launchSafe }
        val id = AppDatabase.getInstance(appContext).floorSurveyDao().insert(FloorSurvey(projectId = proj.id, floorName = name, levelIndex = levelIndex, floorplanUri = _state.value.floorplan?.uriString, scaleMetersPerPx = _state.value.floorplan?.metersPerPixel, isBaseline = isBaseline))
        if (id >= 0L) {
            val floors = AppDatabase.getInstance(appContext).floorSurveyDao().getByProject(proj.id)
            _state.update { it.copy(floors = floors, activeFloor = floors.firstOrNull { f -> f.id == id }, toastMessage = "Étage « $name » ajouté") }
            reloadPhotoPins(proj.id.toString(), id.toString())
        }
    }

    fun selectFloor(floor: FloorSurvey) {
        _state.update { it.copy(activeFloor = floor) }
        _state.value.activeProject?.let { p -> safeScope.launchSafe(Dispatchers.IO) { reloadPhotoPins(p.id.toString(), floor.id.toString()) } }
    }

    fun startOrResume() {
        val st = _state.value
        if (st.runState == MapperRunState.RECORDING) return
        if (st.runState == MapperRunState.IDLE) {
            val id = "srv_${System.currentTimeMillis()}"
            activeSessionId = id; sessionCreatedAtMs = System.currentTimeMillis()
            recordedSamples.clear(); wifiSamples.clear(); recordedRoamingEvents.clear(); undoStack.clear()
            lastConnectedWifiObs = null; lastConnectedTsMs = 0L; lastRfDropPose = null
            lastProcessedScanMicros = 0L; lastFreshScanWallMs = 0L; currentTransform = null
            idwEngine.resetLive(); interferenceIdwEngine.resetLive(); tracking.reset()
            captureAutoGnssOriginIfAvailable()
            _state.update {
                it.copy(
                    runState = MapperRunState.RECORDING,
                    activeLayer = MapperLayerResetPolicy.onStartSurvey(it.activeLayer, hasComparison = false, fromIdle = true),
                    sampleCount = 0L, undoCount = 0, distanceM = 0.0, steps = 0,
                    heatmapGrid = null, interferenceGrid = null, compositeHeatmap = null,
                    path = emptyList(), estimatedAps = emptyList(), deadzones = emptyList(),
                    anchors = emptyList(), geoRmseM = null, comparison = null, roamingEvents = emptyList(),
                    isFreshScan = true, isOsScanThrottled = false
                )
            }
            safeScope.launchSafe(Dispatchers.IO) { runCatching { sessionStore.createSession(id, sessionCreatedAtMs) } }
        } else {
            _state.update { it.copy(runState = MapperRunState.RECORDING, activeLayer = MapperLayerResetPolicy.onStartSurvey(it.activeLayer, it.comparison != null, false), toastMessage = "Reprise de la marche") }
        }
        tracking.startTracking(currentSettings)
        recordJob?.cancel()
        recordJob = safeScope.launchSafe {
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
            safeScope.launchSafe(Dispatchers.IO) {
                runCatching { sessionStore.writeSummary(SessionSummary(id, sessionCreatedAtMs, System.currentTimeMillis(), snap.sampleCount, snap.steps, snap.distanceM, snap.anchors, snap.estimatedAps, emptyList())) }
                refreshSavedSessions()
            }
        }
    }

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
        safeScope.launchSafe(Dispatchers.Default) {
            val grid = if (heatCopy.isNotEmpty()) idwEngine.compute(heatCopy, IdwConfig.fromSettings(currentSettings)) else null
            val aps = if (wifiCopy.isNotEmpty()) locateAndProjectAps(wifiCopy) else emptyList()
            _state.update { it.copy(sampleCount = recordedSamples.size.toLong(), undoCount = uCnt, path = pathCopy, heatmapGrid = grid, deadzones = grid?.deadzones ?: emptyList(), estimatedAps = aps, toastMessage = "$n point(s) annulé(s)") }
        }
    }

    fun remeasureLastPoint() {
        val last = undoStack.peekLast()?.record ?: run { _state.update { it.copy(toastMessage = "Aucun point à remesurer") }; return }
        undoLastPoints(1)
        safeScope.launchSafe { captureAndRecordSample(overridePose = Pose2D(xM = last.localX, yM = last.localY, yawRad = last.headingRad)) }
    }

    fun addTextNotePin(note: String) = safeScope.launchSafe(Dispatchers.IO) {
        val projId = activeProjectDirId(); val floorId = _state.value.activeFloor?.id?.toString()
        photoPinManager.addTextNotePin(projId, currentPinAnchor(), note, floorId)
            .onSuccess { reloadPhotoPins(projId, floorId); _state.update { it.copy(toastMessage = "Note géolocalisée ajoutée") } }
            .onFailure { e -> _state.update { it.copy(toastMessage = "Erreur note: ${e.message}") } }
    }

    fun capturePhotoPin(sourceUri: Uri, note: String = "") = safeScope.launchSafe(Dispatchers.IO) {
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
            val st = _state.value; val geo = projectLocal(st.pose.xM, st.pose.yM)
            GeoPositionSnapshot(st.pose.xM, st.pose.yM, geo?.latitude, geo?.longitude)
        }
        _state.update { it.copy(toastMessage = "Probe 5 Hz actif ($gw)") }
    }

    fun addManualWall(wall: WallSegment) {
        val tagged = wall.copy(source = WallSource.MANUAL)
        _state.update { st -> val w = st.detectedWalls + tagged; st.copy(detectedWalls = w, predictiveSim = st.predictiveSim.copy(walls = w)) }
        recomputePredictiveSim()
    }

    fun undoLastWall() {
        _state.update { st -> val w = st.detectedWalls.dropLast(1); st.copy(detectedWalls = w, predictiveSim = st.predictiveSim.copy(walls = w)) }
        recomputePredictiveSim()
    }

    fun clearWalls() {
        _state.update { st -> st.copy(detectedWalls = emptyList(), predictiveSim = st.predictiveSim.copy(walls = emptyList())) }
        recomputePredictiveSim()
    }

    fun extractWallsFromFloorplan() = safeScope.launchSafe(Dispatchers.IO) {
        val fp = _state.value.floorplan ?: run { _state.update { it.copy(toastMessage = "Importez d'abord un plan") }; return@launchSafe }
        val uri = runCatching { Uri.parse(fp.uriString) }.getOrNull() ?: return@launchSafe
        val bmp = runCatching {
            val b = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            appContext.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, b) }
            var sample = 1; while (max(b.outWidth, b.outHeight) / sample > 512) sample *= 2
            appContext.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample }) }
        }.getOrNull() ?: run { _state.update { it.copy(toastMessage = "Plan illisible pour extraction murs") }; return@launchSafe }
        val w = bmp.width; val h = bmp.height; val px = IntArray(w * h); bmp.getPixels(px, 0, w, 0, 0, w, h); bmp.recycle()
        val luma = WallAttenuationEngine.argbToLuma(px, w, h)
        val mpp = (fp.metersPerPixel * (fp.widthPx.toDouble() / w.coerceAtLeast(1))).toFloat().coerceAtLeast(0.01f)
        val extracted = WallAttenuationEngine.extractWallsFromGrayscale(luma, w, h, mpp)
        val shiftX = (w * mpp) * 0.5f; val shiftY = (h * mpp) * 0.5f
        val centered = extracted.map { s -> s.copy(x1 = s.x1 - shiftX, y1 = shiftY - s.y1, x2 = s.x2 - shiftX, y2 = shiftY - s.y2, source = WallSource.AUTO_PLAN) }
        _state.update { st ->
            val merged = (st.detectedWalls.filterNot { it.source == WallSource.AUTO_PLAN } + centered).take(180)
            st.copy(detectedWalls = merged, predictiveSim = st.predictiveSim.copy(walls = merged), toastMessage = "${centered.size} mur(s) extrait(s) du plan")
        }
        recomputePredictiveSim()
    }

    @SuppressLint("MissingPermission")
    fun captureAutoGnssOriginIfAvailable() {
        val lm = appContext.getSystemService(LocationManager::class.java) ?: return
        val loc = runCatching { lm.getLastKnownLocation(LocationManager.GPS_PROVIDER) ?: lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER) }.getOrNull() ?: return
        if (!loc.latitude.isFinite() || !loc.longitude.isFinite() || loc.accuracy > 50f) return
        val p = _state.value.pose
        val origin = AutoGnssOrigin(GeoAnchor(p.xM, p.yM, RfSpectrumMath.round6(loc.latitude), RfSpectrumMath.round6(loc.longitude)), loc.accuracy, loc.time)
        _state.update { st -> st.copy(autoGnssOrigin = origin, coordinateSource = if (currentTransform != null) CoordinateSource.AFFINE_GPS else CoordinateSource.AUTO_GNSS_ORIGIN) }
    }

    @SuppressLint("MissingPermission")
    fun captureCurrentGpsAnchor() {
        val lm = appContext.getSystemService(LocationManager::class.java)
        val loc = runCatching { lm?.getLastKnownLocation(LocationManager.GPS_PROVIDER) ?: lm?.getLastKnownLocation(LocationManager.NETWORK_PROVIDER) }.getOrNull()
        if (loc == null) { _state.update { it.copy(toastMessage = "Aucun fix GPS récent disponible") }; return }
        tracking.ingestGpsFix(loc.latitude, loc.longitude, loc.accuracy, loc.time)
        val p = _state.value.pose
        _state.update { it.copy(autoGnssOrigin = AutoGnssOrigin(GeoAnchor(p.xM, p.yM, RfSpectrumMath.round6(loc.latitude), RfSpectrumMath.round6(loc.longitude)), loc.accuracy, loc.time)) }
        addGpsAnchor(loc.latitude, loc.longitude)
    }

    fun addGpsAnchor(latitude: Double, longitude: Double) {
        if (!latitude.isFinite() || !longitude.isFinite() || latitude !in -89.9..89.9 || longitude !in -180.0..180.0) { _state.update { it.copy(toastMessage = "Coordonnées GPS invalides") }; return }
        val pose = _state.value.pose
        val next = (_state.value.anchors + GeoAnchor(pose.xM, pose.yM, RfSpectrumMath.round6(latitude), RfSpectrumMath.round6(longitude))).takeLast(3)
        val fit = if (next.size >= 2) GeoAffineTransform.fitValidated(next, currentSettings) else null
        currentTransform = fit?.getOrNull()
        val src = when { currentTransform != null -> CoordinateSource.AFFINE_GPS; _state.value.autoGnssOrigin != null -> CoordinateSource.AUTO_GNSS_ORIGIN; else -> CoordinateSource.LOCAL_METRIC }
        val aps = locateAndProjectAps(wifiSamples.toList())
        val msg = when { next.size < 2 -> "Ancre ${next.size}/3 posée"; fit?.isSuccess == true -> "Calibration GPS OK (RMSE %.1fm)".format(Locale.US, currentTransform?.rmseMeters ?: 0.0); else -> "Erreur ancrage: ${fit?.exceptionOrNull()?.message ?: "colinéaire"}" }
        _state.update { it.copy(anchors = next, geoRmseM = currentTransform?.rmseMeters, coordinateSource = src, estimatedAps = aps, toastMessage = msg) }
    }

    fun clearAnchors() {
        currentTransform = null
        val src = if (_state.value.autoGnssOrigin != null) CoordinateSource.AUTO_GNSS_ORIGIN else CoordinateSource.LOCAL_METRIC
        _state.update { it.copy(anchors = emptyList(), geoRmseM = null, coordinateSource = src, toastMessage = "Ancres GPS effacées") }
    }

    fun importFloorplan(uri: Uri, metersPerPixel: Double = 0.05) = safeScope.launchSafe(Dispatchers.IO) {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        runCatching { appContext.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) } }
        if (opts.outWidth <= 0 || opts.outHeight <= 0) { _state.update { it.copy(toastMessage = "Dimensions du plan illisibles") }; return@launchSafe }
        _state.update { it.copy(floorplan = ImportedFloorplan(uri.toString(), opts.outWidth, opts.outHeight, metersPerPixel.coerceIn(0.005, 1.0)), backdrop = MapperBackdrop.FLOORPLAN, toastMessage = "Plan importé (${opts.outWidth}×${opts.outHeight}px)") }
    }

    fun updateFloorplanScale(metersPerPixel: Double) = _state.update { st -> st.copy(floorplan = st.floorplan?.copy(metersPerPixel = metersPerPixel.coerceIn(0.005, 1.0))) }

    fun toggleMergeSession(sessionId: String) = _state.update { st ->
        val next = if (sessionId in st.mergeSelectedSessionIds) st.mergeSelectedSessionIds - sessionId else st.mergeSelectedSessionIds + sessionId
        st.copy(mergeSelectedSessionIds = next)
    }

    fun mergeSelectedApSurveys() {
        val ids = _state.value.mergeSelectedSessionIds.toList()
        if (ids.size < 2) { _state.update { it.copy(toastMessage = "Sélectionnez au moins 2 scans AP") }; return }
        safeScope.launchSafe(Dispatchers.Default) {
            val surveys = ids.mapIndexedNotNull { idx, id ->
                val list = ArrayList<HeatmapSample>()
                sessionStore.forEachSample(id) { r -> primaryDbm(r.sample)?.let { list += HeatmapSample(r.localX, r.localY, it.toDouble()) } }
                if (list.isEmpty()) null else ApOnStickSurvey(id, "AP-${idx + 1}", list)
            }
            if (surveys.size < 2) { _state.update { it.copy(toastMessage = "Scans sélectionnés vides") }; return@launchSafe }
            val merged = apMerger.merge(surveys, IdwConfig.fromSettings(currentSettings))
            _state.update { it.copy(compositeHeatmap = merged, heatmapGrid = merged.compositeGrid, activeLayer = MapperOverlayLayer.RSSI, toastMessage = "Fusion %d AP · Couv. %.0f%%".format(Locale.US, surveys.size, merged.coveragePct)) }
        }
    }

    fun refreshSavedSessions() = safeScope.launchSafe(Dispatchers.IO) {
        val fmt = SimpleDateFormat("dd/MM HH:mm", Locale.FRANCE)
        val list = sessionStore.listSessionIds().reversed().take(24).mapNotNull { id -> sessionStore.readSummary(id)?.let { s -> SavedSessionInfo(id, fmt.format(Date(s.createdAtMs)), s.sampleCount, s.totalDistanceMeters) } }
        _state.update { it.copy(savedSessions = list) }
    }

    fun compareSessions(sessionIdA: String, sessionIdB: String) = safeScope.launchSafe(Dispatchers.Default) {
        val recsA = ArrayList<HeatmapSample>(); val recsB = ArrayList<HeatmapSample>()
        sessionStore.forEachSample(sessionIdA) { r -> primaryDbm(r.sample)?.let { recsA += HeatmapSample(r.localX, r.localY, it.toDouble()) } }
        sessionStore.forEachSample(sessionIdB) { r -> primaryDbm(r.sample)?.let { recsB += HeatmapSample(r.localX, r.localY, it.toDouble()) } }
        if (recsA.isEmpty() || recsB.isEmpty()) { _state.update { it.copy(toastMessage = "Session sans mesures RF") }; return@launchSafe }
        val all = recsA + recsB; val pad = 2.0
        val bounds = HeatmapBounds(all.minOf { it.x } - pad, all.minOf { it.y } - pad, all.maxOf { it.x } + pad, all.maxOf { it.y } + pad)
        val cfg = IdwConfig.fromSettings(currentSettings)
        val gA = idwEngine.compute(recsA, cfg, bounds); val gB = idwEngine.compute(recsB, cfg, bounds)
        val diffGrid = idwEngine.computeDeltaGrid(gA, gB, 30f)
        var sum = 0.0; var cnt = 0; for (d in diffGrid.rssiDbm) if (d.isFinite()) { sum += d; cnt++ }
        val infoA = _state.value.savedSessions.firstOrNull { it.sessionId == sessionIdA } ?: SavedSessionInfo(sessionIdA, sessionIdA, recsA.size.toLong(), 0.0)
        val infoB = _state.value.savedSessions.firstOrNull { it.sessionId == sessionIdB } ?: SavedSessionInfo(sessionIdB, sessionIdB, recsB.size.toLong(), 0.0)
        _state.update { it.copy(activeLayer = MapperOverlayLayer.DIFF_DB, comparison = SurveyComparisonState(infoA, infoB, gA, gB, diffGrid, if (cnt > 0) RfSpectrumMath.round2(sum / cnt) else 0.0, CompareMode.OVERLAY_DIFF)) }
    }

    fun exportActiveSession(preflight: PreflightReport?) = exportBundleSelection(null, preflight)

    fun exportBundleSelection(selection: ExportBundleSelection?, preflight: PreflightReport?) {
        val id = activeSessionId ?: _state.value.savedSessions.firstOrNull()?.sessionId ?: run { _state.update { it.copy(exportMessage = "Aucune session à exporter") }; return }
        safeScope.launchSafe(Dispatchers.IO) {
            _state.update { it.copy(isExporting = true, exportMessage = "Préparation de l'export v2.0…") }
            val samples = if (id == activeSessionId && recordedSamples.isNotEmpty()) recordedSamples.toList() else ArrayList<SessionSampleRecord>().also { dst -> sessionStore.forEachSample(id) { dst += it } }
            val templateHtml = runCatching { appContext.assets.open("report_template.html").bufferedReader().use { it.readText() } }.getOrDefault("<html><body><h1>PingLynx</h1></body></html>")
            val st = _state.value
            val formats = selection?.structuredFormats?.takeIf { it.isNotEmpty() } ?: st.selectedExportFormats
            val summary = SessionSummary(id, sessionCreatedAtMs.takeIf { it > 0L } ?: System.currentTimeMillis(), System.currentTimeMillis(), samples.size.toLong(), st.steps, RfSpectrumMath.round2(st.distanceM), st.anchors, st.estimatedAps, emptyList())
            val reportInput = StructuredReportInput(
                sessionId = id, samples = samples, anchors = st.anchors, summary = summary, settings = currentSettings,
                preflight = preflight, roamingEvents = recordedRoamingEvents.toList(), deviceModel = Build.MODEL,
                detectedWalls = st.detectedWalls, photoPins = st.photoPins, autoGnssOrigin = st.autoGnssOrigin?.anchor,
                securityEvaluator = securityEvaluator, deltaGrid = st.comparison?.diffGrid, roamDropEvents = st.roamDropEvents,
                placedVirtualAps = st.predictiveSim.virtualAps
            )
            runCatching {
                val out = exportManager.exportBundle(appContext, reportInput, templateHtml, formats, st.safTreeUri) { p -> _state.update { it.copy(exportMessage = "${p.completed}/${p.total} · ${p.format}") } }
                if (selection?.includePdf == true) {
                    val interfMap = RfSpectrumMath.computeApInterference(samples.flatMap { it.sample.wifi })
                    val metaMap = samples.flatMap { it.sample.wifi }.associate { w ->
                        (WifiRadioCodec.normalizeBssid(w.bssid) ?: w.bssid) to (w.wifiStandard to w.security)
                    }
                    exportManager.exportAuditPdf(appContext, AuditPdfInput(
                        projectName = st.activeProject?.siteName ?: id, clientName = st.activeProject?.client.orEmpty(),
                        floorName = st.activeFloor?.floorName ?: "Étage 1", sessionId = id, deviceModel = Build.MODEL,
                        samples = samples, heatmapGrid = st.heatmapGrid, deltaGrid = st.comparison?.diffGrid,
                        locatedAps = st.estimatedAps, placedVirtualAps = st.predictiveSim.virtualAps,
                        predictiveResult = st.predictiveSim.simResult, photoPins = st.photoPins,
                        roamingEvents = recordedRoamingEvents.toList(), palette = currentSettings.heatmapPalette,
                        vendorLookup = { mac -> ouiRepo?.lookupVendor(mac, true) },
                        detectedWalls = st.detectedWalls, apInterference = interfMap, apSpectrumMeta = metaMap
                    ), st.safTreeUri)
                }
                out
            }.onSuccess { out ->
                runCatching { AppDatabase.getInstance(appContext).surveyIndexDao().insert(SurveyIndexRecord(siteName = id, startTs = summary.createdAtMs, distanceM = st.distanceM, apCount = st.estimatedAps.size, deadzoneCount = st.deadzones.size, exportDir = out.destinationLabel)) }
                _state.update { it.copy(isExporting = false, lastExportResult = out, exportMessage = "Export v2.0 (${out.artifacts.size} fichiers) → ${out.destinationLabel}") }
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
    fun addVirtualAp(xM: Float, yM: Float) {
        val sim = _state.value.predictiveSim; val ap = PlacedAp("vap_${System.currentTimeMillis()}_${sim.virtualAps.size}", apCatalog.findById(sim.selectedProfileId) ?: ApCatalog.U7_LR, xM, yM, band = sim.band)
        _state.update { it.copy(predictiveSim = sim.copy(mode = if (sim.mode == PredictiveSimMode.REAL) PredictiveSimMode.SIMULATED else sim.mode, virtualAps = sim.virtualAps + ap, selectedApId = ap.id)) }; recomputePredictiveSim()
    }
    fun moveVirtualAp(id: String, xM: Float, yM: Float) { _state.update { st -> st.copy(predictiveSim = st.predictiveSim.copy(virtualAps = st.predictiveSim.virtualAps.map { if (it.id == id) it.copy(x = xM, y = yM) else it })) }; recomputePredictiveSim() }
    fun rotateVirtualAp(id: String, az: Float) { val a = ((az % 360f) + 360f) % 360f; _state.update { st -> st.copy(predictiveSim = st.predictiveSim.copy(virtualAps = st.predictiveSim.virtualAps.map { if (it.id == id) it.copy(azimuthDeg = a) else it })) }; recomputePredictiveSim() }
    fun removeVirtualAp(id: String) { _state.update { st -> val s = st.predictiveSim; val n = s.virtualAps.filterNot { it.id == id }; st.copy(predictiveSim = s.copy(virtualAps = n, selectedApId = if (s.selectedApId == id) n.lastOrNull()?.id else s.selectedApId)) }; recomputePredictiveSim() }

    private fun recomputePredictiveSim() {
        simJob?.cancel(); val st = _state.value; val sim = st.predictiveSim
        if (sim.virtualAps.isEmpty()) { _state.update { it.copy(predictiveSim = it.predictiveSim.copy(simResult = null, combinedGrid = null)) }; return }
        val bounds = st.heatmapGrid?.takeIf { it.cols > 0 && it.rows > 0 }?.let { HeatmapBounds(it.originX, it.originY, it.originX + it.cols * it.cellSize, it.originY + it.rows * it.cellSize) }
            ?: HeatmapBounds(-12.0, -12.0, 12.0, 12.0)
        val cfg = PredictiveConfig(pathLossN5 = sim.pathLossN, pathLossN24 = (sim.pathLossN - 2f).coerceAtLeast(20f), pathLossN6 = sim.pathLossN + 1f)
        simJob = safeScope.launchSafe(Dispatchers.Default) { val res = wallEngine.solve(bounds, sim.virtualAps, sim.walls, cfg); _state.update { it.copy(predictiveSim = it.predictiveSim.copy(simResult = res, combinedGrid = mergeRealAndSimGrids(st.heatmapGrid, res.grid, cfg.minDbm, cfg.maxDbm))) } }
    }

    private suspend fun pollRadioHud() {
        while (viewModelScope.isActive) { if (_state.value.runState != MapperRunState.RECORDING) updateHudFromSample(radioEngine.capture(currentSettings)); delay(currentSettings.scanIntervalMs.coerceIn(1_000L, 5_000L)) }
    }

    private suspend fun captureAndRecordSample(overridePose: Pose2D? = null) {
        val sample = radioEngine.capture(currentSettings); updateHudFromSample(sample)
        val pose = overridePose ?: _state.value.pose; val id = activeSessionId ?: return
        val seq = recordedSamples.size.toLong() + 1L
        val record = SessionSampleRecord(seq, pose.xM, pose.yM, pose.yawRad, sample)
        recordedSamples.add(record); sessionStore.enqueueSample(id, record)

        val connected = sample.wifi.firstOrNull { it.isConnected }
        val prevConn = lastConnectedWifiObs
        if (connected != null && prevConn != null && !prevConn.bssid.equals(connected.bssid, ignoreCase = true)) {
            recordedRoamingEvents += RoamingEvent(sample.timestampMs, prevConn.bssid, connected.bssid, connected.ssid.ifBlank { prevConn.ssid }, (sample.timestampMs - lastConnectedTsMs).coerceAtLeast(0L), false, prevConn.rssiDbm, connected.rssiDbm)
        }
        if (connected != null) { lastConnectedWifiObs = connected; lastConnectedTsMs = sample.timestampMs }

        val dbm = primaryDbm(sample)
        dbm?.let { curRssi ->
            lastRfDropPose?.let { (px, py, pr) ->
                WallAttenuationEngine.detectRfDropWall(px, py, pr, pose.xM, pose.yM, curRssi)?.let { mergeDetectedWalls(listOf(it)) }
            }
            lastRfDropPose = Triple(pose.xM, pose.yM, curRssi)
        }
        if (_state.value.trackingSource == TrackingSource.ARCORE) {
            val arWalls = ArCoreLiveSurfaceBridge.latestVerticalWalls.get().map { WallSegment(it.x1, it.y1, it.x2, it.y2, WallMaterial.BETON, source = WallSource.ARCORE) }
            if (arWalls.isNotEmpty()) mergeDetectedWalls(arWalls)
        }

        for (obs in sample.wifi) wifiSamples.add(PositionedWifiSample(pose.xM, pose.yM, obs))
        if (undoStack.size >= 128) undoStack.removeFirst()
        undoStack.addLast(UndoEntry(record, sample.wifi.size))
        val grid = dbm?.let { idwEngine.pushLiveSample(HeatmapSample(pose.xM, pose.yM, it.toDouble()), currentSettings) }
        val maxCong = _state.value.liveSpectrum.maxOfOrNull { it.congestionScore }?.toDouble()
        val interfGrid = maxCong?.let { interferenceIdwEngine.pushLiveSample(HeatmapSample(pose.xM, pose.yM, -90.0 + it * 0.6), currentSettings) }
        val aps = if (seq % 3L == 0L || _state.value.estimatedAps.isEmpty()) withContext(Dispatchers.Default) { locateAndProjectAps(wifiSamples.toList()) } else _state.value.estimatedAps
        _state.update { cur -> cur.copy(sampleCount = seq, undoCount = undoStack.size, path = cur.path + MapperPathPoint(pose.xM, pose.yM, dbm), heatmapGrid = grid ?: cur.heatmapGrid, interferenceGrid = interfGrid ?: cur.interferenceGrid, deadzones = grid?.deadzones ?: cur.deadzones, estimatedAps = aps, roamingEvents = recordedRoamingEvents.toList()) }
    }

    private fun mergeDetectedWalls(incoming: List<WallSegment>) {
        _state.update { st ->
            val current = st.detectedWalls.toMutableList()
            for (nw in incoming) {
                if (current.size >= 200) break
                val dup = current.any { hypot((it.x1 + it.x2 - nw.x1 - nw.x2) * 0.5f, (it.y1 + it.y2 - nw.y1 - nw.y2) * 0.5f) < 0.6f }
                if (!dup) current += nw
            }
            if (current.size == st.detectedWalls.size) st else st.copy(detectedWalls = current, predictiveSim = st.predictiveSim.copy(walls = current))
        }
    }

    private fun updateHudFromSample(sample: RfSample) {
        val nowMs = sample.timestampMs.takeIf { it > 0L } ?: System.currentTimeMillis()
        val maxTsMicros = sample.wifi.maxOfOrNull { it.seenAtMicros } ?: 0L
        val fresh = if (maxTsMicros > 0L) maxTsMicros > lastProcessedScanMicros else sample.isFreshScan
        if (fresh) { if (maxTsMicros > 0L) lastProcessedScanMicros = maxTsMicros; lastFreshScanWallMs = nowMs } else if (lastFreshScanWallMs == 0L) lastFreshScanWallMs = nowMs
        val throttled = sample.isOsScanThrottled || (!fresh && (nowMs - lastFreshScanWallMs) > maxOf(2L * currentSettings.scanIntervalMs, 6_000L))
        val wifi = sample.wifi.firstOrNull { it.isConnected } ?: sample.wifi.firstOrNull()
        val cell = sample.cells.firstOrNull { it.isRegistered }
        val interf = RfSpectrumMath.computeApInterference(sample.wifi)
        val vendors = HashMap<String, String>(sample.wifi.size)
        val spectrum = sample.wifi.mapNotNull { obs ->
            val b = WifiRadioCodec.normalizeBssid(obs.bssid) ?: return@mapNotNull null
            val v = obs.vendor ?: if (currentSettings.resolveOuiVendors) ouiRepo?.lookupVendor(b, true) else null
            if (v != null) vendors[b] = v
            val m = interf[b]
            SpectrumApEntry(
                ssid = obs.ssid, bssid = b, ouiVendor = v, wifiStandard = obs.wifiStandard.ifBlank { "Wi-Fi" },
                security = obs.security.ifBlank { "UNKNOWN" }, band = obs.band, freqMhz = obs.frequencyMhz,
                channel = WifiRadioCodec.channel(obs.frequencyMhz), widthMhz = obs.channelWidthMhz, rssiDbm = obs.rssiDbm,
                refRssi1mDbm = currentSettings.referenceTxPowerDbm, txPowerEirpDbm = RfSpectrumMath.nominalTxPowerEirpDbm(obs.band),
                estimatedDistanceM = RfSpectrumMath.round2(apLocator.estimateRangeMeters(obs.rssiDbm.toDouble(), currentSettings.referenceTxPowerDbm, currentSettings.pathLossExponentN)),
                ie80211rkv = obs.ie80211rkv, scanTimestampUs = obs.seenAtMicros, isFresh = fresh,
                coChannelCount = m?.coChannelCount ?: 0, adjacentChannelCount = m?.adjacentChannelCount ?: 0,
                interferenceDbm = m?.interferenceDbm ?: -95.0, congestionScore = m?.congestionScore ?: 0
            )
        }
        _state.update {
            it.copy(
                liveWifiDbm = wifi?.rssiDbm, liveWifiSsid = wifi?.ssid?.ifBlank { null }, liveWifiBssid = wifi?.bssid,
                liveGsmRsrpDbm = cell?.primarySignalDbm, liveGsmLabel = cell?.let { c -> "${c.tech.name.take(3)} ${c.operator.take(8)}" },
                liveApVendors = if (vendors.isNotEmpty()) it.liveApVendors + vendors else it.liveApVendors,
                liveSpectrum = spectrum, isFreshScan = fresh, isOsScanThrottled = throttled
            )
        }
    }

    private fun locateAndProjectAps(samples: List<PositionedWifiSample>): List<EstimatedApLocation> {
        val raw = apLocator.estimateApPositions(samples, currentSettings, currentTransform) { mac -> ouiRepo?.lookupVendor(mac, true) }
        val origin = _state.value.autoGnssOrigin?.anchor ?: return raw
        if (currentTransform != null) return raw
        return raw.map { ap -> ap.copy(geoPoint = RfSpectrumMath.projectFromOrigin(ap.localX, ap.localY, origin)) }
    }

    private fun projectLocal(x: Double, y: Double): GeoPoint? =
        currentTransform?.localToGeo(x, y)?.let { GeoPoint(RfSpectrumMath.round6(it.latitude), RfSpectrumMath.round6(it.longitude)) }
            ?: _state.value.autoGnssOrigin?.anchor?.let { RfSpectrumMath.projectFromOrigin(x, y, it) }

    private suspend fun reloadPhotoPins(projectId: String, floorId: String?) = _state.update { it.copy(photoPins = photoPinManager.listPins(projectId, floorId)) }
    private fun activeProjectDirId(): String = _state.value.activeProject?.id?.toString() ?: activeSessionId ?: "default_site"
    private fun currentPinAnchor(): PhotoPinAnchor {
        val st = _state.value; val geo = projectLocal(st.pose.xM, st.pose.yM)
        return PhotoPinAnchor(RfSpectrumMath.round2(st.pose.xM), RfSpectrumMath.round2(st.pose.yM), geo?.latitude, geo?.longitude, st.liveWifiBssid, st.liveWifiDbm)
    }
    private fun primaryDbm(sample: RfSample): Int? =
        (sample.wifi.firstOrNull { it.isConnected } ?: sample.wifi.firstOrNull())?.rssiDbm
            ?: sample.cells.firstOrNull { it.isRegistered }?.primarySignalDbm

    override fun onCleared() { simJob?.cancel(); recordJob?.cancel(); roamingEngine.stop(); tracking.stopTracking(); safeScope.close(); sessionStore.close(); super.onCleared() }

    class Factory(
        private val context: Context,
        private val securityEvaluator: SecurityAuditEvaluator? = null
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            val app = context.applicationContext
            return MapperViewModel(
                appContext = app,
                settingsRepo = MapperSettingsRepository(app),
                tracking = TrackingOrchestrator.create(app),
                radioEngine = RadioSnapshotEngine(app),
                securityEvaluator = securityEvaluator
            ) as T
        }
    }
}
