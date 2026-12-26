package com.example.wiprober.ui.features.projects

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.wiprober.EsxExportService
import com.example.wiprober.EsxImportService
import com.example.wiprober.FloorScalePolicy
import com.example.wiprober.LocalSurveyProject
import com.example.wiprober.ProjectRepository
import com.example.wiprober.ProjectSourceType
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Immutable card snapshot rendered by [EsxProjectsScreen]. */
data class EsxProjectCardModel(
    val id: String,
    val title: String,
    val activeFloorName: String,
    val floorCount: Int,
    val apCount: Int,
    val measurementCount: Int,
    val coveragePct: Int?,
    val sourceType: ProjectSourceType,
    val isCalibrated: Boolean,
    val lastOpenedAt: Long
)

/** Explicit per-export confirmation payload when one or more floors lack a confirmed scale. */
data class PendingEsxExport(
    val projectId: String,
    val projectTitle: String,
    val uncalibratedFloorNames: List<String>
)

/** Immutable UDF state for the Compose Survey & `.esx` Projects hub. */
data class EsxProjectsUiState(
    val projects: List<EsxProjectCardModel> = emptyList(),
    val unavailableCount: Int = 0,
    val isLoading: Boolean = true,
    val busyMessage: String? = null,
    val errorMessage: String? = null,
    val statusMessage: String? = null,
    val pendingExportPreflight: PendingEsxExport? = null
)

/**
 * ViewModel backing [EsxProjectsScreen] while preserving 100% of the schema-v3
 * [ProjectRepository], [EsxImportService], [EsxExportService], and [FloorScalePolicy] contracts.
 */
class EsxProjectsViewModel(
    private val appContext: Context
) : ViewModel() {

    private val repo = ProjectRepository(appContext)
    private val importService = EsxImportService(appContext, repo)
    private val exportService = EsxExportService(appContext)

    private val _state = MutableStateFlow(EsxProjectsUiState())
    val state: StateFlow<EsxProjectsUiState> = _state.asStateFlow()

    init {
        refresh()
    }

    fun refresh() {
        viewModelScope.launch {
            _state.update { it.copy(isLoading = it.projects.isEmpty(), errorMessage = null) }
            runCatching {
                withContext(Dispatchers.IO) {
                    val catalog = repo.listRecentProjectCatalog()
                    val cards = catalog.projects.map { summary ->
                        val snap = runCatching { repo.snapshotProject(summary.id) }.getOrNull()
                        if (snap == null) {
                            EsxProjectCardModel(
                                id = summary.id,
                                title = summary.title,
                                activeFloorName = summary.floorName,
                                floorCount = summary.floorCount,
                                apCount = 0,
                                measurementCount = 0,
                                coveragePct = null,
                                sourceType = ProjectSourceType.NEW,
                                isCalibrated = false,
                                lastOpenedAt = summary.lastOpenedAt
                            )
                        } else {
                            val bssids = HashSet<String>()
                            var measurements = 0
                            var covered = 0
                            for (floor in snap.floors) {
                                for (pt in floor.survey.scanPoints) {
                                    measurements++
                                    var best = Int.MIN_VALUE
                                    for (net in pt.wifiNetworks) {
                                        if (net.bssid.isNotBlank()) bssids.add(net.bssid.lowercase(Locale.ROOT))
                                        if (net.level > best) best = net.level
                                    }
                                    if (best >= COVERAGE_THRESHOLD_DBM) covered++
                                }
                                for (route in floor.survey.continuousScanSessions) {
                                    for (sr in route.scanResults) {
                                        measurements++
                                        var best = Int.MIN_VALUE
                                        for (net in sr.wifiNetworks) {
                                            if (net.bssid.isNotBlank()) bssids.add(net.bssid.lowercase(Locale.ROOT))
                                            if (net.level > best) best = net.level
                                        }
                                        if (best >= COVERAGE_THRESHOLD_DBM) covered++
                                    }
                                }
                            }
                            EsxProjectCardModel(
                                id = summary.id,
                                title = summary.title,
                                activeFloorName = summary.floorName,
                                floorCount = summary.floorCount,
                                apCount = bssids.size,
                                measurementCount = measurements,
                                coveragePct = if (measurements > 0) (covered * 100) / measurements else null,
                                sourceType = if (snap.sourceArchive != null) ProjectSourceType.IMPORTED_ESX else ProjectSourceType.NEW,
                                isCalibrated = FloorScalePolicy.uncalibratedFloors(snap).isEmpty(),
                                lastOpenedAt = summary.lastOpenedAt
                            )
                        }
                    }
                    cards to catalog.unavailableProjectCount
                }
            }.onSuccess { (cards, unavailable) ->
                _state.update {
                    it.copy(
                        projects = cards,
                        unavailableCount = unavailable,
                        isLoading = false
                    )
                }
            }.onFailure { err ->
                _state.update {
                    it.copy(
                        isLoading = false,
                        errorMessage = "Chargement des projets impossible : ${err.message ?: "erreur"}"
                    )
                }
            }
        }
    }

    fun createProject(floorplanUri: Uri, displayName: String, projectName: String, floorName: String) {
        viewModelScope.launch {
            _state.update { it.copy(busyMessage = "Création du projet…", errorMessage = null) }
            runCatching {
                withContext(Dispatchers.IO) {
                    val stream = appContext.contentResolver.openInputStream(floorplanUri)
                        ?: error("Plan d'étage illisible")
                    stream.use {
                        repo.createNewProject(it, displayName, projectName, floorName)
                    }
                }
            }.onSuccess { created ->
                _state.update { it.copy(busyMessage = null, statusMessage = "Projet « ${created.title} » créé") }
                refresh()
            }.onFailure { err ->
                _state.update { it.copy(busyMessage = null, errorMessage = "Création échouée : ${err.message ?: "erreur"}") }
            }
        }
    }

    fun importEsxUri(uri: Uri) {
        viewModelScope.launch {
            _state.update { it.copy(busyMessage = "Import et validation .esx…", errorMessage = null) }
            runCatching {
                withContext(Dispatchers.IO) {
                    importService.prepare(uri).use { prepared ->
                        importService.commit(prepared)
                    }
                }
            }.onSuccess { imported ->
                _state.update { it.copy(busyMessage = null, statusMessage = "Projet .esx « ${imported.title} » importé") }
                refresh()
            }.onFailure { err ->
                _state.update { it.copy(busyMessage = null, errorMessage = "Import .esx échoué : ${err.message ?: "archive invalide"}") }
            }
        }
    }

    fun renameProject(projectId: String, newTitle: String) {
        val trimmed = newTitle.trim()
        if (trimmed.isEmpty()) return
        viewModelScope.launch {
            _state.update { it.copy(busyMessage = "Renommage…", errorMessage = null) }
            runCatching {
                withContext(Dispatchers.IO) { repo.renameProject(projectId, trimmed) }
            }.onSuccess { updated ->
                _state.update { it.copy(busyMessage = null, statusMessage = "Renommé en « ${updated.title} »") }
                refresh()
            }.onFailure { err ->
                _state.update { it.copy(busyMessage = null, errorMessage = "Renommage échoué : ${err.message ?: "erreur"}") }
            }
        }
    }

    fun deleteProject(projectId: String) {
        viewModelScope.launch {
            _state.update { it.copy(busyMessage = "Suppression définitive…", errorMessage = null) }
            runCatching {
                withContext(Dispatchers.IO) { repo.deleteProject(projectId) }
            }.onSuccess {
                _state.update { it.copy(busyMessage = null, statusMessage = "Projet supprimé") }
                refresh()
            }.onFailure { err ->
                _state.update { it.copy(busyMessage = null, errorMessage = "Suppression échouée : ${err.message ?: "erreur"}") }
            }
        }
    }

    fun requestExport(projectId: String, onLaunchSafCreate: (suggestedName: String, projectId: String) -> Unit) {
        viewModelScope.launch {
            _state.update { it.copy(busyMessage = "Vérification des échelles…", errorMessage = null) }
            runCatching {
                withContext(Dispatchers.IO) { repo.snapshotProject(projectId) }
            }.onSuccess { snap ->
                val uncalibrated = FloorScalePolicy.uncalibratedFloors(snap)
                _state.update { it.copy(busyMessage = null) }
                if (uncalibrated.isNotEmpty()) {
                    _state.update {
                        it.copy(
                            pendingExportPreflight = PendingEsxExport(
                                projectId = projectId,
                                projectTitle = snap.title,
                                uncalibratedFloorNames = uncalibrated.map { f -> f.name }
                            )
                        )
                    }
                } else {
                    onLaunchSafCreate(suggestedEsxFileName(snap.title), projectId)
                }
            }.onFailure { err ->
                _state.update { it.copy(busyMessage = null, errorMessage = "Préflight export échoué : ${err.message ?: "erreur"}") }
            }
        }
    }

    fun confirmUncalibratedExport(onLaunchSafCreate: (suggestedName: String, projectId: String) -> Unit) {
        val pending = _state.value.pendingExportPreflight ?: return
        _state.update { it.copy(pendingExportPreflight = null) }
        onLaunchSafCreate(suggestedEsxFileName(pending.projectTitle), pending.projectId)
    }

    fun dismissExportPreflight() {
        _state.update { it.copy(pendingExportPreflight = null) }
    }

    fun exportToSafUri(projectId: String, destinationUri: Uri) {
        viewModelScope.launch {
            _state.update { it.copy(busyMessage = "Export .esx en cours…", errorMessage = null) }
            runCatching {
                withContext(Dispatchers.IO) {
                    val snap = repo.snapshotProject(projectId)
                    exportService.export(destinationUri, snap)
                }
            }.onSuccess {
                _state.update { it.copy(busyMessage = null, statusMessage = "Archive .esx exportée avec succès") }
            }.onFailure { err ->
                _state.update { it.copy(busyMessage = null, errorMessage = "Export .esx échoué : ${err.message ?: "erreur"}") }
            }
        }
    }

    fun openProjectForMapper(projectId: String, onOpened: (LocalSurveyProject) -> Unit) {
        viewModelScope.launch {
            _state.update { it.copy(busyMessage = "Ouverture dans Mapper…", errorMessage = null) }
            runCatching {
                withContext(Dispatchers.IO) { repo.openProject(projectId) }
            }.onSuccess { opened ->
                _state.update { it.copy(busyMessage = null) }
                onOpened(opened)
            }.onFailure { err ->
                _state.update { it.copy(busyMessage = null, errorMessage = "Ouverture échouée : ${err.message ?: "erreur"}") }
            }
        }
    }

    fun resolveDisplayName(uri: Uri): String = runCatching {
        appContext.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull()?.takeIf { it.isNotBlank() } ?: "plan.png"

    fun consumeFeedback() {
        _state.update { it.copy(errorMessage = null, statusMessage = null) }
    }

    private fun suggestedEsxFileName(title: String): String {
        val safe = title.replace(Regex("[^A-Za-z0-9._-]+"), "_").trim('_', '.').take(48).ifEmpty { "pinglynx_survey" }
        return "$safe.esx"
    }

    class Factory(context: Context) : ViewModelProvider.Factory {
        private val appContext = context.applicationContext
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T =
            EsxProjectsViewModel(appContext) as T
    }

    companion object {
        private const val COVERAGE_THRESHOLD_DBM = -67
    }
}
