package io.pinglynx.feature.projects

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import com.example.wiprober.core.engine.DegradeCode
import com.example.wiprober.core.engine.EngineState
import com.example.wiprober.core.result.AppResult
import com.example.wiprober.core.result.ErrorCode
import com.example.wiprober.core.result.runSafe
import com.example.wiprober.core.system.SafeCoroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext

/**
 * UDF ViewModel for `:features:feature-projects-esx` driven strictly by pure ports.
 * Preserves schema-v3 multi-floor, immutable `base.esx`, and per-export scale preflight semantics.
 */
class ProjectsViewModel(
    private val deps: ProjectsDependencies
) : ViewModel() {

    private val scope = SafeCoroutineScope(
        tag = "ProjectsViewModel",
        dispatcher = deps.ioDispatcher,
        onError = { err ->
            val msg = err.message ?: "Erreur interne"
            _state.update {
                it.copy(
                    isLoading = false,
                    busyMessage = null,
                    errorMessage = msg,
                    degradedState = EngineState.Degraded(DegradeCode.INTERNAL_ERROR, msg, recoverable = true)
                )
            }
            _events.tryEmit(ProjectsEvent.ShowMessage(msg, isError = true))
        }
    )

    private val _state = MutableStateFlow(ProjectsUiState())
    val state: StateFlow<ProjectsUiState> = _state.asStateFlow()

    private val _events = MutableSharedFlow<ProjectsEvent>(extraBufferCapacity = 16)
    val events: SharedFlow<ProjectsEvent> = _events.asSharedFlow()

    init {
        refresh()
    }

    fun refresh() {
        scope.launchSafe {
            _state.update { it.copy(isLoading = it.projects.isEmpty(), errorMessage = null, degradedState = null) }
            when (val res = runIo { deps.store.loadCatalog() }) {
                is AppResult.Success -> _state.update {
                    it.copy(projects = res.value.projects, unavailableCount = res.value.unavailableCount, isLoading = false)
                }
                is AppResult.Failure -> failWith("Chargement des projets impossible", res, clearLoading = true)
            }
        }
    }

    fun onFloorplanPicked(sourceRef: String) {
        scope.launchSafe {
            val resolved = when (val res = runIo { deps.saf.resolveDisplayName(sourceRef) }) {
                is AppResult.Success -> res.value.takeIf { it.isNotBlank() } ?: DEFAULT_FLOORPLAN_NAME
                is AppResult.Failure -> DEFAULT_FLOORPLAN_NAME
            }
            _state.update { it.copy(pendingFloorplanSelection = PendingFloorplanSelection(sourceRef, resolved)) }
        }
    }

    fun dismissFloorplanSelection() {
        _state.update { it.copy(pendingFloorplanSelection = null) }
    }

    fun createProject(projectName: String, floorName: String) {
        val pending = _state.value.pendingFloorplanSelection ?: return
        createProject(pending.sourceRef, pending.displayName, projectName, floorName)
    }

    fun createProject(floorplanSourceRef: String, displayName: String, projectName: String, floorName: String) {
        val cleanProject = projectName.trim()
        val cleanFloor = floorName.trim()
        if (cleanProject.isEmpty() || cleanFloor.isEmpty()) {
            val msg = "Le nom du projet et de l'étage sont requis"
            _state.update { it.copy(errorMessage = msg) }
            _events.tryEmit(ProjectsEvent.ShowMessage(msg, isError = true))
            return
        }
        runMutation(
            busy = "Création du projet…",
            errorPrefix = "Création échouée",
            refreshAfter = true,
            op = { deps.store.createProject(floorplanSourceRef, displayName, cleanProject, cleanFloor) },
            onSuccess = { created ->
                _state.update { it.copy(pendingFloorplanSelection = null) }
                "Projet « ${created.title} » créé"
            }
        )
    }

    fun importEsx(sourceRef: String) {
        runMutation(
            busy = "Import et validation .esx…",
            errorPrefix = "Import .esx échoué",
            refreshAfter = true,
            op = { deps.store.importEsx(sourceRef) },
            onSuccess = { imported -> "Projet .esx « ${imported.title} » importé" }
        )
    }

    fun renameProject(projectId: String, newTitle: String) {
        val trimmed = newTitle.trim()
        if (trimmed.isEmpty()) return
        runMutation(
            busy = "Renommage…",
            errorPrefix = "Renommage échoué",
            refreshAfter = true,
            op = { deps.store.renameProject(projectId, trimmed) },
            onSuccess = { updated -> "Renommé en « ${updated.title} »" }
        )
    }

    fun deleteProject(projectId: String) {
        runMutation(
            busy = "Suppression définitive…",
            errorPrefix = "Suppression échouée",
            refreshAfter = true,
            op = { deps.store.deleteProject(projectId) },
            onSuccess = { "Projet supprimé" }
        )
    }

    fun requestExport(projectId: String) {
        scope.launchSafe {
            _state.update { it.copy(busyMessage = "Vérification des échelles…", errorMessage = null, degradedState = null) }
            when (val res = runIo { deps.store.inspectExportPreflight(projectId) }) {
                is AppResult.Success -> {
                    val p = res.value
                    _state.update { it.copy(busyMessage = null) }
                    if (p.uncalibratedFloorNames.isNotEmpty()) {
                        _state.update {
                            it.copy(pendingExportPreflight = PendingEsxExport(p.projectId, p.projectTitle, p.uncalibratedFloorNames))
                        }
                    } else {
                        _events.tryEmit(ProjectsEvent.LaunchSafCreateEsx(p.projectId, suggestedEsxFileName(p.projectTitle)))
                    }
                }
                is AppResult.Failure -> failWith("Préflight export échoué", res)
            }
        }
    }

    fun confirmUncalibratedExport() {
        val pending = _state.value.pendingExportPreflight ?: return
        _state.update { it.copy(pendingExportPreflight = null) }
        _events.tryEmit(ProjectsEvent.LaunchSafCreateEsx(pending.projectId, suggestedEsxFileName(pending.projectTitle)))
    }

    fun dismissExportPreflight() {
        _state.update { it.copy(pendingExportPreflight = null) }
    }

    fun exportToDestination(projectId: String, destinationRef: String) {
        runMutation(
            busy = "Export .esx en cours…",
            errorPrefix = "Export .esx échoué",
            refreshAfter = false,
            op = { deps.store.exportEsx(projectId, destinationRef) },
            onSuccess = { "Archive .esx exportée avec succès" }
        )
    }

    fun verifyBaseEsxIntegrity(projectId: String) {
        runMutation(
            busy = "Vérification de l'intégrité .esx…",
            errorPrefix = "Intégrité .esx invalide",
            refreshAfter = false,
            op = { deps.store.verifyBaseEsxIntegrity(projectId) },
            onSuccess = { detail -> detail.ifBlank { "Intégrité .esx vérifiée" } }
        )
    }

    fun openProjectInMapper(projectId: String) {
        scope.launchSafe {
            _state.update { it.copy(busyMessage = "Ouverture dans Mapper…", errorMessage = null, degradedState = null) }
            when (val res = runIo { deps.store.openProject(projectId) }) {
                is AppResult.Success -> {
                    _state.update { it.copy(busyMessage = null) }
                    _events.tryEmit(ProjectsEvent.OpenProjectInMapper(res.value.id))
                }
                is AppResult.Failure -> failWith("Ouverture échouée", res)
            }
        }
    }

    fun consumeFeedback() {
        _state.update { it.copy(errorMessage = null, statusMessage = null, degradedState = null) }
    }

    override fun onCleared() {
        scope.close()
        super.onCleared()
    }

    private fun <T> runMutation(
        busy: String,
        errorPrefix: String,
        refreshAfter: Boolean,
        op: suspend () -> AppResult<T>,
        onSuccess: (T) -> String
    ) {
        scope.launchSafe {
            _state.update { it.copy(busyMessage = busy, errorMessage = null, degradedState = null) }
            when (val res = runIo(op)) {
                is AppResult.Success -> {
                    val msg = onSuccess(res.value)
                    _state.update { it.copy(busyMessage = null, statusMessage = msg) }
                    _events.tryEmit(ProjectsEvent.ShowMessage(msg))
                    if (refreshAfter) reloadCatalogAfterMutation()
                }
                is AppResult.Failure -> failWith(errorPrefix, res)
            }
        }
    }

    private suspend fun reloadCatalogAfterMutation() {
        when (val res = runIo { deps.store.loadCatalog() }) {
            is AppResult.Success -> _state.update {
                it.copy(projects = res.value.projects, unavailableCount = res.value.unavailableCount, isLoading = false)
            }
            is AppResult.Failure -> failWith("Chargement des projets impossible", res, clearLoading = true)
        }
    }

    private suspend fun <T> runIo(block: suspend () -> AppResult<T>): AppResult<T> =
        when (val outer = runSafe(ErrorCode.IO_FAILURE) { withContext(deps.ioDispatcher) { block() } }) {
            is AppResult.Success -> outer.value
            is AppResult.Failure -> outer
        }

    private fun failWith(prefix: String, failure: AppResult.Failure, clearLoading: Boolean = false) {
        val msg = "$prefix : ${failure.message}"
        _state.update {
            it.copy(
                isLoading = if (clearLoading) false else it.isLoading,
                busyMessage = null,
                errorMessage = msg,
                degradedState = EngineState.Degraded(failure.code.toDegradeCode(), msg, recoverable = failure.recoverable)
            )
        }
        _events.tryEmit(ProjectsEvent.ShowMessage(msg, isError = true))
    }

    private fun ErrorCode.toDegradeCode(): DegradeCode = when (this) {
        ErrorCode.PERMISSION_DENIED -> DegradeCode.PERMISSION_DENIED
        ErrorCode.OS_TOGGLE_OFF -> DegradeCode.OS_TOGGLE_OFF
        ErrorCode.HARDWARE_UNAVAILABLE -> DegradeCode.HARDWARE_UNAVAILABLE
        ErrorCode.THROTTLED -> DegradeCode.THROTTLED
        ErrorCode.CAMERA_HAL_BUSY -> DegradeCode.CAMERA_HAL_BUSY
        ErrorCode.IO_FAILURE -> DegradeCode.IO_ERROR
        ErrorCode.UNSUPPORTED -> DegradeCode.SDK_UNSUPPORTED
        else -> DegradeCode.INTERNAL_ERROR
    }

    private fun suggestedEsxFileName(title: String): String {
        val safe = title.replace(Regex("[^A-Za-z0-9._-]+"), "_").trim('_', '.').take(48)
            .ifEmpty { "pinglynx_survey" }
        return "$safe.esx"
    }

    companion object {
        private const val DEFAULT_FLOORPLAN_NAME = "plan.png"

        fun factory(dependencies: ProjectsDependencies): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    ProjectsViewModel(dependencies) as T
            }
    }
}
