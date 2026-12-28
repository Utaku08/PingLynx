package io.pinglynx.feature.projects

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.example.wiprober.core.engine.EngineState
import com.example.wiprober.core.result.AppResult
import com.example.wiprober.core.ui.SafeFeatureHost
import kotlinx.coroutines.CoroutineDispatcher

/** Origin of a local multi-floor survey project. */
enum class ProjectOrigin {
    NEW,
    IMPORTED_ESX
}

/** Immutable card snapshot rendered by the Projects & `.esx` hub. */
data class ProjectCardModel(
    val id: String,
    val title: String,
    val activeFloorName: String,
    val floorCount: Int,
    val apCount: Int,
    val measurementCount: Int,
    val coveragePct: Int?,
    val origin: ProjectOrigin,
    val isCalibrated: Boolean,
    val lastOpenedAt: Long
)

/** Explicit per-export confirmation payload when one or more floors lack a confirmed scale. */
data class PendingEsxExport(
    val projectId: String,
    val projectTitle: String,
    val uncalibratedFloorNames: List<String>
)

/** Floorplan picked through SAF awaiting project/floor naming confirmation. */
data class PendingFloorplanSelection(
    val sourceRef: String,
    val displayName: String
)

/** Catalog snapshot returned by [ProjectsStorePort.loadCatalog]. */
data class ProjectsCatalogSnapshot(
    val projects: List<ProjectCardModel>,
    val unavailableCount: Int = 0
)

/** Export scale preflight result returned by [ProjectsStorePort.inspectExportPreflight]. */
data class ExportPreflightResult(
    val projectId: String,
    val projectTitle: String,
    val uncalibratedFloorNames: List<String>
)

/** Immutable UDF state for `:features:feature-projects-esx`. */
data class ProjectsUiState(
    val projects: List<ProjectCardModel> = emptyList(),
    val unavailableCount: Int = 0,
    val isLoading: Boolean = true,
    val busyMessage: String? = null,
    val errorMessage: String? = null,
    val statusMessage: String? = null,
    val degradedState: EngineState.Degraded? = null,
    val pendingExportPreflight: PendingEsxExport? = null,
    val pendingFloorplanSelection: PendingFloorplanSelection? = null
)

/** One-shot events emitted by [ProjectsViewModel] to its host. */
sealed interface ProjectsEvent {
    data class LaunchSafCreateEsx(
        val projectId: String,
        val suggestedFileName: String
    ) : ProjectsEvent

    data class OpenProjectInMapper(
        val projectId: String
    ) : ProjectsEvent

    data class ShowMessage(
        val message: String,
        val isError: Boolean = false
    ) : ProjectsEvent
}

/** Pure storage/ESX port implemented by `:app` without leaking `:core:core-storage` or `:engines:engine-export`. */
interface ProjectsStorePort {
    suspend fun loadCatalog(): AppResult<ProjectsCatalogSnapshot>

    suspend fun createProject(
        floorplanSourceRef: String,
        displayName: String,
        projectName: String,
        floorName: String
    ): AppResult<ProjectCardModel>

    suspend fun importEsx(sourceRef: String): AppResult<ProjectCardModel>

    suspend fun renameProject(projectId: String, newTitle: String): AppResult<ProjectCardModel>

    suspend fun deleteProject(projectId: String): AppResult<Unit>

    suspend fun inspectExportPreflight(projectId: String): AppResult<ExportPreflightResult>

    suspend fun exportEsx(projectId: String, destinationRef: String): AppResult<Unit>

    suspend fun verifyBaseEsxIntegrity(projectId: String): AppResult<String>

    suspend fun openProject(projectId: String): AppResult<ProjectCardModel>
}

/** Pure SAF metadata port avoiding Android `Context` or `Uri` inside the feature module. */
interface ProjectsSafPort {
    suspend fun resolveDisplayName(sourceRef: String): AppResult<String>
}

/** Dependency container injected by `:app` into [ProjectsViewModel.factory]. */
data class ProjectsDependencies(
    val store: ProjectsStorePort,
    val saf: ProjectsSafPort,
    val ioDispatcher: CoroutineDispatcher
)

/** Typed cross-feature navigation callbacks owned by `:app`. */
data class ProjectsNavigationCallbacks(
    val onOpenProjectInMapper: (projectId: String) -> Unit = {}
)

/** Pure Compose M3 route wrapped in [SafeFeatureHost] for the Projects & `.esx` hub. */
@Composable
fun ProjectsRoute(
    state: ProjectsUiState,
    onBack: () -> Unit,
    onRefresh: () -> Unit,
    onPickNewFloorplan: () -> Unit,
    onConfirmCreateProject: (projectName: String, floorName: String) -> Unit,
    onDismissCreateProject: () -> Unit,
    onPickImportEsx: () -> Unit,
    onOpenProject: (projectId: String) -> Unit,
    onRequestExportEsx: (projectId: String) -> Unit,
    onConfirmUncalibratedExport: () -> Unit,
    onDismissExportPreflight: () -> Unit,
    onVerifyIntegrity: (projectId: String) -> Unit,
    onRenameProject: (projectId: String, newTitle: String) -> Unit,
    onDeleteProject: (projectId: String) -> Unit,
    onDismissFeedback: () -> Unit,
    modifier: Modifier = Modifier
) {
    SafeFeatureHost(
        featureId = "feature-projects-esx",
        engineState = state.degradedState ?: EngineState.Running,
        onRetry = onRefresh,
        modifier = modifier
    ) {
        ProjectsScreen(
            state = state,
            onBack = onBack,
            onRefresh = onRefresh,
            onPickNewFloorplan = onPickNewFloorplan,
            onConfirmCreateProject = onConfirmCreateProject,
            onDismissCreateProject = onDismissCreateProject,
            onPickImportEsx = onPickImportEsx,
            onOpenProject = onOpenProject,
            onRequestExportEsx = onRequestExportEsx,
            onConfirmUncalibratedExport = onConfirmUncalibratedExport,
            onDismissExportPreflight = onDismissExportPreflight,
            onVerifyIntegrity = onVerifyIntegrity,
            onRenameProject = onRenameProject,
            onDeleteProject = onDeleteProject,
            onDismissFeedback = onDismissFeedback
        )
    }
}
