package com.example.wiprober.ui.projects

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.example.wiprober.EsxArchiveReader
import com.example.wiprober.EsxExportService
import com.example.wiprober.EsxImportService
import com.example.wiprober.FloorScalePolicy
import com.example.wiprober.LocalSurveyProject
import com.example.wiprober.ProjectExportSnapshot
import com.example.wiprober.ProjectRepository
import com.example.wiprober.ProjectSummary
import com.example.wiprober.core.result.AppResult
import com.example.wiprober.core.result.ErrorCode
import com.example.wiprober.core.result.runSafe
import io.pinglynx.feature.projects.ExportPreflightResult
import io.pinglynx.feature.projects.ProjectCardModel
import io.pinglynx.feature.projects.ProjectOrigin
import io.pinglynx.feature.projects.ProjectsCatalogSnapshot
import io.pinglynx.feature.projects.ProjectsDependencies
import io.pinglynx.feature.projects.ProjectsSafPort
import io.pinglynx.feature.projects.ProjectsStorePort
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Thin `:app` adapters bridging M6 storage/ESX services (`ProjectRepository`,
 * `EsxImportService`, `EsxExportService`, `FloorScalePolicy`) to `:features:feature-projects-esx`.
 */
object ProjectsAppAdapters {

    private const val COVERAGE_THRESHOLD_DBM = -67
    private const val DEFAULT_FLOORPLAN_NAME = "plan.png"

    fun createDependencies(context: Context): ProjectsDependencies {
        val app = context.applicationContext
        val repo = ProjectRepository(app)
        val importService = EsxImportService(app, repo)
        val exportService = EsxExportService(app)

        val store = object : ProjectsStorePort {
            override suspend fun loadCatalog(): AppResult<ProjectsCatalogSnapshot> = io {
                val catalog = repo.listRecentProjectCatalog()
                ProjectsCatalogSnapshot(
                    projects = catalog.projects.map { buildCardModel(repo, it) },
                    unavailableCount = catalog.unavailableProjectCount
                )
            }

            override suspend fun createProject(
                floorplanSourceRef: String,
                displayName: String,
                projectName: String,
                floorName: String
            ): AppResult<ProjectCardModel> = io {
                val stream = app.contentResolver.openInputStream(Uri.parse(floorplanSourceRef))
                    ?: error("Plan d'étage illisible")
                val created = stream.use { repo.createNewProject(it, displayName, projectName, floorName) }
                buildCardModel(repo, created)
            }

            override suspend fun importEsx(sourceRef: String): AppResult<ProjectCardModel> = io {
                val imported = importService.prepare(Uri.parse(sourceRef)).use(importService::commit)
                buildCardModel(repo, imported)
            }

            override suspend fun renameProject(projectId: String, newTitle: String): AppResult<ProjectCardModel> = io {
                buildCardModel(repo, repo.renameProject(projectId, newTitle.trim()))
            }

            override suspend fun deleteProject(projectId: String): AppResult<Unit> = io {
                repo.deleteProject(projectId)
            }

            override suspend fun inspectExportPreflight(projectId: String): AppResult<ExportPreflightResult> = io {
                val snap = repo.snapshotProject(projectId)
                ExportPreflightResult(
                    projectId = projectId,
                    projectTitle = snap.title,
                    uncalibratedFloorNames = FloorScalePolicy.uncalibratedFloors(snap).map { it.name }
                )
            }

            override suspend fun exportEsx(projectId: String, destinationRef: String): AppResult<Unit> = io {
                exportService.export(Uri.parse(destinationRef), repo.snapshotProject(projectId))
            }

            override suspend fun verifyBaseEsxIntegrity(projectId: String): AppResult<String> = io {
                val snap = repo.snapshotProject(projectId)
                val archive = requireNotNull(snap.sourceArchive) { "Ce projet n'a pas d'archive source base.esx" }
                val actual = EsxArchiveReader(archive).use(EsxArchiveReader::compatibilityInventory)
                snap.sourceCompatibility?.let { expected ->
                    require(actual == expected) { "Archive base.esx non conforme à l'inventaire persisté" }
                }
                "Archive base.esx intacte"
            }

            override suspend fun openProject(projectId: String): AppResult<ProjectCardModel> = io {
                val opened = repo.openProject(projectId)
                toCardModel(
                    repo.snapshotProject(opened.id),
                    activeFloorName = opened.activeFloor.name,
                    lastOpenedAt = System.currentTimeMillis()
                )
            }
        }

        val saf = object : ProjectsSafPort {
            override suspend fun resolveDisplayName(sourceRef: String): AppResult<String> = io {
                app.contentResolver.query(
                    Uri.parse(sourceRef),
                    arrayOf(OpenableColumns.DISPLAY_NAME),
                    null, null, null
                )?.use { if (it.moveToFirst()) it.getString(0) else null }
                    ?.takeIf { it.isNotBlank() } ?: DEFAULT_FLOORPLAN_NAME
            }
        }

        return ProjectsDependencies(store = store, saf = saf, ioDispatcher = Dispatchers.IO)
    }

    /** Loads the persisted [LocalSurveyProject] off MainThread when opening in Mapper. */
    suspend fun loadProjectForMapper(context: Context, projectId: String): AppResult<LocalSurveyProject> = io {
        ProjectRepository(context.applicationContext).openProject(projectId)
    }

    private suspend fun <T> io(block: () -> T): AppResult<T> =
        withContext(Dispatchers.IO) { runSafe(ErrorCode.IO_FAILURE) { block() } }

    private fun buildCardModel(repo: ProjectRepository, summary: ProjectSummary): ProjectCardModel {
        val snap = runCatching { repo.snapshotProject(summary.id) }.getOrNull()
            ?: return ProjectCardModel(
                id = summary.id,
                title = summary.title,
                activeFloorName = summary.floorName,
                floorCount = summary.floorCount,
                apCount = 0,
                measurementCount = 0,
                coveragePct = null,
                origin = ProjectOrigin.NEW,
                isCalibrated = false,
                lastOpenedAt = summary.lastOpenedAt
            )
        return toCardModel(snap, summary.floorName, summary.lastOpenedAt)
    }

    private fun toCardModel(
        snap: ProjectExportSnapshot,
        activeFloorName: String,
        lastOpenedAt: Long
    ): ProjectCardModel {
        val bssids = HashSet<String>()
        var measurements = 0
        var covered = 0
        fun tally(networks: List<com.example.wiprober.WifiNetworkInfo>) {
            measurements++
            var best = Int.MIN_VALUE
            for (net in networks) {
                if (net.bssid.isNotBlank()) bssids.add(net.bssid.lowercase(Locale.ROOT))
                if (net.level > best) best = net.level
            }
            if (best >= COVERAGE_THRESHOLD_DBM) covered++
        }
        for (floor in snap.floors) {
            floor.survey.scanPoints.forEach { tally(it.wifiNetworks) }
            floor.survey.continuousScanSessions.forEach { route ->
                route.scanResults.forEach { tally(it.wifiNetworks) }
            }
        }
        return ProjectCardModel(
            id = snap.id,
            title = snap.title,
            activeFloorName = activeFloorName.ifBlank { snap.floors.firstOrNull()?.name.orEmpty() },
            floorCount = snap.floors.size,
            apCount = bssids.size,
            measurementCount = measurements,
            coveragePct = if (measurements > 0) (covered * 100) / measurements else null,
            origin = if (snap.sourceArchive != null) ProjectOrigin.IMPORTED_ESX else ProjectOrigin.NEW,
            isCalibrated = FloorScalePolicy.uncalibratedFloors(snap).isEmpty(),
            lastOpenedAt = lastOpenedAt
        )
    }
}
