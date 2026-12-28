package com.example.wiprober.engine.export

import android.content.Context
import android.net.Uri
import com.example.wiprober.EsxArchiveReader
import com.example.wiprober.EsxExportService
import com.example.wiprober.EsxImportService
import com.example.wiprober.EsxProjectStore
import com.example.wiprober.EsxSourceCompatibility
import com.example.wiprober.FloorScalePolicy
import com.example.wiprober.LocalSurveyProject
import com.example.wiprober.ProjectSummary
import com.example.wiprober.core.dispatchers.DefaultDispatcherProvider
import com.example.wiprober.core.dispatchers.DispatcherProvider
import com.example.wiprober.core.engine.EngineState
import com.example.wiprober.core.result.AppResult
import com.example.wiprober.core.result.ErrorCode
import com.example.wiprober.core.result.runSafe
import com.example.wiprober.core.system.SafeCoroutineScope
import com.example.wiprober.engine.bus.EngineBus
import com.example.wiprober.engine.bus.EngineEvent
import com.example.wiprober.engine.bus.EngineId
import com.example.wiprober.engine.mapper.PhotoPinAnchor
import com.example.wiprober.engine.mapper.PhotoPinManager
import com.example.wiprober.engine.mapper.SitePhotoPin
import com.example.wiprober.mapper.engine.ExportFormat
import com.example.wiprober.mapper.engine.StorageExportManager
import com.example.wiprober.mapper.engine.StorageExportResult
import com.example.wiprober.mapper.engine.StructuredReportInput
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext

/**
 * Default M6 `:engines:engine-export` orchestrator (`EngineContract<ExportState>`).
 * Coordinates immutable `.esx` overlay/export, multi-floor `.zip`, SAF bundles, native PDF,
 * WebP photo pins, and `FloorScalePolicy` preflight without blocking MainThread.
 */
class DefaultExportEngine(
    private val context: Context,
    private val engineBus: EngineBus,
    val projectStore: EsxProjectStore = EsxProjectStore(context),
    val importService: EsxImportService = EsxImportService(context, projectStore),
    val exportService: EsxExportService = EsxExportService(context),
    val storageExportManager: StorageExportManager = StorageExportManager(),
    val photoPinManager: PhotoPinManager = PhotoPinManager(context),
    private val dispatchers: DispatcherProvider = DefaultDispatcherProvider,
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) : ExportEngine {

    override val id: String = EngineId.M6_EXPORT.key

    private val _state = MutableStateFlow<EngineState>(EngineState.Idle)
    override val state: StateFlow<EngineState> = _state.asStateFlow()

    private val _data = MutableStateFlow(ExportState())
    override val data: StateFlow<ExportState> = _data.asStateFlow()

    private val _projects = MutableStateFlow<List<ProjectSummary>>(emptyList())
    override val projects: StateFlow<List<ProjectSummary>> = _projects.asStateFlow()

    private var scope: SafeCoroutineScope? = null

    override suspend fun start() {
        updateState(EngineState.Starting)
        scope = SafeCoroutineScope("DefaultExportEngine", dispatchers.io)
        refreshProjects()
        updateState(EngineState.Running)
    }

    override suspend fun stop() {
        scope?.close()
        scope = null
        updateState(EngineState.Stopped)
    }

    override fun refreshProjects() {
        val active = scope
        if (active != null) {
            active.launchSafe { loadCatalog() }
        } else {
            runCatching {
                val catalog = projectStore.listRecentProjectCatalog()
                _projects.value = catalog.projects
                _data.update { it.copy(projects = catalog.projects, unavailableProjectCount = catalog.unavailableProjectCount, timestampMs = clockMs()) }
            }
        }
    }

    override suspend fun createEsxProject(planUri: String, name: String, floorName: String): AppResult<ProjectSummary> =
        withContext(dispatchers.io) {
            setBusy(true, "esx-create")
            runSafe(ErrorCode.IO_FAILURE) {
                val uri = Uri.parse(planUri)
                val input = requireNotNull(context.contentResolver.openInputStream(uri)) { "Cannot open selected floor plan" }
                val summary = input.use { projectStore.createNewProject(it, name, name, floorName) }
                loadCatalog()
                summary
            }.also { setBusy(false, null) }
        }

    override suspend fun importEsx(uri: String): AppResult<ProjectSummary> = withContext(dispatchers.io) {
        setBusy(true, "esx-import")
        runSafe(ErrorCode.IO_FAILURE) {
            importService.prepare(Uri.parse(uri)).use { prepared ->
                importService.commit(prepared).also { loadCatalog() }
            }
        }.also { setBusy(false, null) }
    }

    override suspend fun openProject(projectId: String): AppResult<LocalSurveyProject> = withContext(dispatchers.io) {
        runSafe(ErrorCode.IO_FAILURE) { projectStore.openProject(projectId) }
    }

    override suspend fun renameProject(projectId: String, newName: String): AppResult<ProjectSummary> =
        withContext(dispatchers.io) {
            runSafe(ErrorCode.IO_FAILURE) {
                projectStore.renameProject(projectId, newName).also { loadCatalog() }
            }
        }

    override suspend fun deleteProject(projectId: String): AppResult<Unit> = withContext(dispatchers.io) {
        runSafe(ErrorCode.IO_FAILURE) {
            projectStore.deleteProject(projectId)
            loadCatalog()
        }
    }

    override fun checkExportPreflight(projectId: String): AppResult<ExportScalePreflight> =
        runSafe(ErrorCode.IO_FAILURE) {
            val snap = projectStore.snapshotProject(projectId)
            val uncalibrated = projectStore.floorManager.checkScalePreflight(snap)
            ExportScalePreflight(
                projectId = projectId,
                uncalibratedFloorIds = uncalibrated.map { it.id },
                uncalibratedFloorNames = uncalibrated.map { it.name },
                assumedMetersPerPixel = FloorScalePolicy.ASSUMED_METERS_PER_PIXEL
            )
        }

    override suspend fun exportEsx(
        projectId: String,
        destSafUri: String,
        allowAssumedScale: Boolean
    ): AppResult<ExportSummary> = withContext(dispatchers.io) {
        setBusy(true, "esx")
        runSafe(ErrorCode.IO_FAILURE) {
            val snapshot = projectStore.snapshotProject(projectId)
            val uncalibrated = projectStore.floorManager.checkScalePreflight(snapshot)
            require(allowAssumedScale || uncalibrated.isEmpty()) {
                "Uncalibrated floor(s) require explicit assumed-scale consent"
            }
            exportService.export(Uri.parse(destSafUri), snapshot)
            val summary = ExportSummary("esx", destSafUri, snapshot.floors.size, uncalibrated.isNotEmpty(), clockMs())
            _data.update { it.copy(lastExport = summary, lastError = null, timestampMs = summary.timestampMs) }
            engineBus.tryEmitEvent(EngineEvent.ExportCompleted("esx", 0L, summary.timestampMs))
            summary
        }.also { res ->
            if (res is AppResult.Failure) _data.update { it.copy(lastError = res.message, timestampMs = clockMs()) }
            setBusy(false, null)
        }
    }

    override suspend fun exportBundle(
        input: StructuredReportInput,
        templateHtml: String,
        formats: Set<ExportFormat>,
        safTreeUri: String?
    ): AppResult<StorageExportResult> = withContext(dispatchers.io) {
        setBusy(true, "bundle")
        runSafe(ErrorCode.IO_FAILURE) {
            val result = storageExportManager.exportBundle(context, input, templateHtml, formats, safTreeUri) { p ->
                val pct = if (p.total > 0) ((p.completed * 100) / p.total).coerceIn(0, 100) else 0
                _data.update { it.copy(lastProgressPercent = pct, lastFormat = p.format, timestampMs = clockMs()) }
            }
            val totalBytes = result.artifacts.sumOf { it.sizeBytes }
            val summary = ExportSummary(formats.joinToString(",") { it.key }, result.destinationLabel, 1, false, clockMs())
            _data.update { it.copy(lastExport = summary, lastProgressPercent = 100, lastError = null, timestampMs = summary.timestampMs) }
            engineBus.tryEmitEvent(EngineEvent.ExportCompleted("bundle", totalBytes, summary.timestampMs))
            result
        }.also { res ->
            if (res is AppResult.Failure) _data.update { it.copy(lastError = res.message, timestampMs = clockMs()) }
            setBusy(false, null)
        }
    }

    override suspend fun verifyBaseEsxIntegrity(projectId: String): AppResult<EsxSourceCompatibility> =
        withContext(dispatchers.io) {
            runSafe(ErrorCode.IO_FAILURE) {
                val snap = projectStore.snapshotProject(projectId)
                val archive = requireNotNull(snap.sourceArchive) { "Project has no immutable base.esx source archive" }
                val actual = EsxArchiveReader(archive).use(EsxArchiveReader::compatibilityInventory)
                snap.sourceCompatibility?.let { expected ->
                    require(actual == expected) { "base.esx no longer matches persisted compatibility inventory" }
                }
                actual
            }
        }

    override suspend fun addPhotoPin(
        projectId: String,
        floorId: String?,
        srcUri: String?,
        anchor: PhotoPinAnchor,
        note: String
    ): AppResult<SitePhotoPin> = withContext(dispatchers.io) {
        val result = projectStore.trackStore.bindPhotoPin(
            photoPinManager, projectId, floorId, srcUri?.let(Uri::parse), anchor, note
        )
        result.fold(
            onSuccess = { AppResult.Success(it) },
            onFailure = { AppResult.Failure(ErrorCode.IO_FAILURE, it.message ?: "Photo pin failed", it) }
        )
    }

    private fun loadCatalog() {
        val catalog = projectStore.listRecentProjectCatalog()
        _projects.value = catalog.projects
        _data.update { it.copy(projects = catalog.projects, unavailableProjectCount = catalog.unavailableProjectCount, timestampMs = clockMs()) }
    }

    private fun setBusy(busy: Boolean, format: String?) {
        _data.update { it.copy(isBusy = busy, lastFormat = format ?: it.lastFormat, timestampMs = clockMs()) }
    }

    private fun updateState(next: EngineState) {
        _state.value = next
        engineBus.tryEmitEvent(EngineEvent.EngineStateChanged(id, next, clockMs()))
    }
}
