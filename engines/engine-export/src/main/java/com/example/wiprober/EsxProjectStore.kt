package com.example.wiprober

import android.content.Context
import android.net.Uri
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import java.io.File
import java.io.InputStream
import java.util.UUID

/** Back-compat alias preserving every existing `ProjectRepository` caller and instrumented test. */
typealias ProjectRepository = EsxProjectStore

/**
 * Owns project CRUD, catalog listing, schema v1/v2 -> v3 migration & repair, atomic deletion,
 * immutable export snapshots, and SAF `.esx` import/export orchestration.
 * Delegates floor management to [EsxFloorManager] and survey/media persistence to [EsxSurveyTrackStore].
 */
class EsxProjectStore(
    private val context: Context,
    private val gson: Gson = GsonBuilder().setPrettyPrinting().create(),
    private val now: () -> Long = System::currentTimeMillis,
    private val newId: () -> String = { UUID.randomUUID().toString() },
    private val projectsRoot: File = File(context.filesDir, EsxWorkspaceSupport.PROJECTS_DIRECTORY)
) {
    val trackStore: EsxSurveyTrackStore = EsxSurveyTrackStore(context, gson, newId)
    val floorManager: EsxFloorManager = EsxFloorManager(gson, newId, trackStore)

    fun listRecentProjects(): List<ProjectSummary> = listRecentProjectCatalog().projects

    fun listRecentProjectCatalog(): ProjectCatalog = synchronized(EsxWorkspaceSupport.storageLock) {
        ensureProjectsRoot()
        var unavailableProjectCount = 0
        val projects = projectsRoot.listFiles().orEmpty()
            .asSequence()
            .filter {
                it.isDirectory &&
                    !it.name.startsWith(EsxWorkspaceSupport.STAGING_PREFIX) &&
                    !it.name.startsWith(EsxWorkspaceSupport.DELETING_PREFIX)
            }
            .mapNotNull { directory ->
                runCatching {
                    val manifest = readManifest(directory)
                    val activeFloor = manifest.floor(manifest.activeFloorId)
                    ProjectSummary(
                        id = manifest.id,
                        title = manifest.title,
                        floorName = activeFloor.name,
                        floorCount = manifest.floors.size,
                        lastOpenedAt = manifest.lastOpenedAt,
                        mapFile = EsxWorkspaceSupport.resolveProjectFile(directory, activeFloor.mapRelativePath).also {
                            require(it.isFile) { "Project map is missing" }
                        }
                    )
                }.getOrElse { unavailableProjectCount++; null }
            }
            .sortedByDescending(ProjectSummary::lastOpenedAt)
            .toList()
        ProjectCatalog(projects, unavailableProjectCount)
    }

    /** Atomically hides the project first; interrupted recursive cleanup resumes on next access. */
    fun deleteProject(projectId: String): Unit = synchronized(EsxWorkspaceSupport.storageLock) {
        ensureProjectsRoot()
        val directory = projectDirectory(projectId)
        val deletingDirectory = File(projectsRoot, "${EsxWorkspaceSupport.DELETING_PREFIX}$projectId-${System.nanoTime()}")
        require(!deletingDirectory.exists()) { "Cannot prepare project deletion" }
        EsxWorkspaceSupport.moveReplacing(directory, deletingDirectory)
        deletingDirectory.deleteRecursively()
        Unit
    }

    fun renameProject(projectId: String, newTitle: String): ProjectSummary = synchronized(EsxWorkspaceSupport.storageLock) {
        val directory = projectDirectory(projectId)
        val manifest = readManifest(directory)
        val cleanTitle = EsxWorkspaceSupport.sanitizeDisplayName(newTitle, manifest.title)
        val updated = manifest.copy(title = cleanTitle, updatedAt = now())
        EsxWorkspaceSupport.writeJsonAtomically(gson, File(directory, EsxWorkspaceSupport.MANIFEST_FILE), updated, newId)
        val activeFloor = updated.floor(updated.activeFloorId)
        ProjectSummary(
            id = updated.id,
            title = updated.title,
            floorName = activeFloor.name,
            floorCount = updated.floors.size,
            lastOpenedAt = updated.lastOpenedAt,
            mapFile = EsxWorkspaceSupport.resolveProjectFile(directory, activeFloor.mapRelativePath)
        )
    }

    fun createNewProject(
        mapInput: InputStream,
        displayName: String,
        projectName: String? = null,
        floorName: String? = null
    ): ProjectSummary = synchronized(EsxWorkspaceSupport.storageLock) {
        val projectId = newId()
        val staging = createStagingDirectory(projectId)
        var committed = false
        try {
            val cleanDisplay = EsxWorkspaceSupport.sanitizeDisplayName(displayName, "Floor plan")
            val defaultName = cleanDisplay.substringBeforeLast('.').ifBlank { "PingLynx project" }
            val cleanProject = EsxWorkspaceSupport.sanitizeDisplayName(projectName.orEmpty(), defaultName)
            val cleanFloor = EsxWorkspaceSupport.sanitizeDisplayName(floorName.orEmpty(), defaultName)
            val floor = floorManager.createEmptyFloorInWorkspace(staging, EsxWorkspaceSupport.FIRST_FLOOR_ID, cleanFloor, cleanDisplay, mapInput)
            val ts = now()
            val manifest = ProjectManifest(
                id = projectId, title = cleanProject, sourceType = ProjectSourceType.NEW,
                activeFloorId = floor.id, floors = listOf(floor), createdAt = ts, updatedAt = ts, lastOpenedAt = ts
            )
            EsxWorkspaceSupport.writeJsonAtomically(gson, File(staging, EsxWorkspaceSupport.MANIFEST_FILE), manifest, newId)
            val dir = commitStagingDirectory(staging, projectId)
            committed = true
            ProjectSummary(projectId, manifest.title, floor.name, 1, ts, EsxWorkspaceSupport.resolveProjectFile(dir, floor.mapRelativePath))
        } finally {
            if (!committed) staging.deleteRecursively()
        }
    }

    fun importProject(imported: ImportedEsxProject, sourceArchive: File? = null): ProjectSummary =
        importProject(listOf(imported), sourceArchive)

    fun importProject(importedFloors: List<ImportedEsxProject>, sourceArchive: File? = null): ProjectSummary =
        synchronized(EsxWorkspaceSupport.storageLock) {
            require(importedFloors.isNotEmpty()) { "The ESX project does not contain usable floor plans" }
            require(importedFloors.size <= EsxWorkspaceSupport.MAX_FLOORS) { "The ESX project contains too many floor plans" }
            val compat = importedFloors.mapNotNull(ImportedEsxProject::sourceCompatibility).distinct()
                .also { require(it.size <= 1) { "Imported floors have inconsistent ESX source metadata" } }
                .singleOrNull()
            val projectId = newId()
            val staging = createStagingDirectory(projectId)
            var committed = false
            try {
                val floors = importedFloors.mapIndexed { idx, imp -> floorManager.copyImportedFloor(staging, "floor-${idx + 1}", imp) }
                val basePath = sourceArchive?.let { archive ->
                    require(archive.isFile) { "The imported ESX source archive is missing" }
                    val dst = File(staging, EsxWorkspaceSupport.BASE_ESX_FILE)
                    archive.inputStream().use { BoundedIo.copyToFile(it, dst, EsxWorkspaceSupport.MAX_BASE_ESX_BYTES, "The ESX project is too large") }
                    EsxWorkspaceSupport.BASE_ESX_FILE
                }
                val ts = now()
                val manifest = ProjectManifest(
                    id = projectId,
                    title = EsxWorkspaceSupport.sanitizeDisplayName(importedFloors.first().projectName, "Imported ESX project"),
                    sourceType = ProjectSourceType.IMPORTED_ESX,
                    baseEsxRelativePath = basePath,
                    sourceCompatibility = compat.takeIf { basePath != null },
                    activeFloorId = floors.first().id, floors = floors, createdAt = ts, updatedAt = ts, lastOpenedAt = ts
                )
                EsxWorkspaceSupport.writeJsonAtomically(gson, File(staging, EsxWorkspaceSupport.MANIFEST_FILE), manifest, newId)
                val dir = commitStagingDirectory(staging, projectId)
                committed = true
                ProjectSummary(projectId, manifest.title, floors.first().name, floors.size, ts, EsxWorkspaceSupport.resolveProjectFile(dir, floors.first().mapRelativePath))
            } finally {
                if (!committed) staging.deleteRecursively()
            }
        }

    fun addFloor(projectId: String, mapInput: InputStream, displayName: String, floorName: String): LocalSurveyProject =
        synchronized(EsxWorkspaceSupport.storageLock) {
            val dir = projectDirectory(projectId)
            val manifest = readManifest(dir)
            require(manifest.floors.size < EsxWorkspaceSupport.MAX_FLOORS) { "The project contains too many floor plans" }
            val floorId = floorManager.nextFloorId(manifest)
            val tmpFloor = File(dir, "${EsxWorkspaceSupport.FLOOR_STAGING_PREFIX}$floorId")
            require(!tmpFloor.exists() && tmpFloor.mkdirs()) { "Cannot create a floor workspace" }
            var dest: File? = null
            var committed = false
            try {
                val floor = floorManager.createEmptyFloorInDirectory(
                    tmpFloor, floorId, EsxWorkspaceSupport.sanitizeDisplayName(floorName, "Floor ${manifest.floors.size + 1}"),
                    displayName, mapInput, "${EsxWorkspaceSupport.FLOORS_DIRECTORY}/$floorId"
                )
                dest = File(dir, "${EsxWorkspaceSupport.FLOORS_DIRECTORY}/$floorId")
                require(!dest.exists()) { "A floor with this ID already exists" }
                EsxWorkspaceSupport.moveReplacing(tmpFloor, dest)
                val ts = now()
                EsxWorkspaceSupport.writeJsonAtomically(
                    gson, File(dir, EsxWorkspaceSupport.MANIFEST_FILE),
                    manifest.copy(activeFloorId = floorId, floors = manifest.floors + floor, updatedAt = ts, lastOpenedAt = ts),
                    newId
                )
                committed = true
                openProjectLocked(dir, projectId, floorId, touchManifest = false)
            } catch (error: Throwable) {
                tmpFloor.deleteRecursively()
                if (!committed) dest?.deleteRecursively()
                throw error
            }
        }

    fun openProject(projectId: String, floorId: String? = null): LocalSurveyProject =
        synchronized(EsxWorkspaceSupport.storageLock) {
            openProjectLocked(projectDirectory(projectId), projectId, floorId, touchManifest = true)
        }

    fun saveProject(projectId: String, snapshot: ProjectSnapshot) = synchronized(EsxWorkspaceSupport.storageLock) {
        val dir = projectDirectory(projectId)
        val manifest = readManifest(dir)
        saveFloorLocked(dir, manifest, manifest.activeFloorId, snapshot)
    }

    fun saveProject(projectId: String, floorId: String, snapshot: ProjectSnapshot) = synchronized(EsxWorkspaceSupport.storageLock) {
        val dir = projectDirectory(projectId)
        saveFloorLocked(dir, readManifest(dir), floorId, snapshot)
    }

    fun snapshotProject(projectId: String): ProjectExportSnapshot = synchronized(EsxWorkspaceSupport.storageLock) {
        val dir = projectDirectory(projectId)
        val manifest = readManifest(dir)
        ProjectExportSnapshot(
            id = manifest.id,
            title = manifest.title,
            sourceArchive = manifest.baseEsxRelativePath?.let { rel ->
                EsxWorkspaceSupport.resolveProjectFile(dir, rel).also { require(it.isFile) { "The imported ESX source archive is missing" } }
            },
            sourceCompatibility = manifest.sourceCompatibility,
            floors = manifest.floors.map { floor ->
                val loaded = trackStore.readFloor(dir, floor)
                FloorExportSnapshot(
                    id = loaded.id, name = loaded.name, mapFile = loaded.mapFile,
                    esxFloorPlanId = floor.esxFloorPlanId, esxImageId = floor.esxImageId,
                    importedFromSource = floor.sourceFloorPlanId != null, sourceMetersPerUnit = floor.sourceMetersPerUnit,
                    survey = ProjectSnapshot(loaded.mapInfo, loaded.metersPerUnit, loaded.scanPoints, loaded.continuousScanSessions, loaded.notes)
                )
            }
        )
    }

    fun importFromSafUri(uri: Uri): ProjectSummary {
        val importService = EsxImportService(context, this)
        return importService.prepare(uri).use { importService.commit(it) }
    }

    fun exportToSafUri(projectId: String, destinationUri: Uri, allowAssumedScale: Boolean = false) {
        val snapshot = snapshotProject(projectId)
        if (!allowAssumedScale) {
            val uncalibrated = floorManager.checkScalePreflight(snapshot)
            require(uncalibrated.isEmpty()) { "Uncalibrated floor(s) require explicit assumed-scale consent" }
        }
        EsxExportService(context).export(destinationUri, snapshot)
    }

    private fun openProjectLocked(dir: File, projectId: String, requestedFloorId: String?, touchManifest: Boolean): LocalSurveyProject {
        val manifest = readManifest(dir)
        require(manifest.id == projectId) { "Project identity does not match its directory" }
        val activeFloorId = requestedFloorId ?: manifest.activeFloorId
        val activeFloor = trackStore.readFloor(dir, manifest.floor(activeFloorId))
        val effective = if (touchManifest) {
            manifest.copy(activeFloorId = activeFloorId, lastOpenedAt = now()).also {
                EsxWorkspaceSupport.writeJsonAtomically(gson, File(dir, EsxWorkspaceSupport.MANIFEST_FILE), it, newId)
            }
        } else manifest
        return LocalSurveyProject(
            id = effective.id, title = effective.title, sourceType = effective.sourceType, activeFloorId = activeFloorId,
            floors = effective.floors.map { ProjectFloorSummary(it.id, it.name, EsxWorkspaceSupport.resolveProjectFile(dir, it.mapRelativePath)) },
            activeFloor = activeFloor
        )
    }

    private fun saveFloorLocked(dir: File, manifest: ProjectManifest, floorId: String, snapshot: ProjectSnapshot) {
        val floor = manifest.floor(floorId)
        trackStore.saveFloorSurvey(dir, floor, snapshot)
        val ts = now()
        val updatedFloor = floor.copy(mapFileName = snapshot.mapInfo.fileName, mapWidth = snapshot.mapInfo.width, mapHeight = snapshot.mapInfo.height)
        EsxWorkspaceSupport.writeJsonAtomically(
            gson, File(dir, EsxWorkspaceSupport.MANIFEST_FILE),
            manifest.copy(activeFloorId = floorId, floors = manifest.floors.map { if (it.id == floorId) updatedFloor else it }, updatedAt = ts, lastOpenedAt = ts),
            newId
        )
    }

    private fun readManifest(dir: File): ProjectManifest =
        EsxWorkspaceSupport.readManifest(dir, gson, floorManager, newId)

    private fun createStagingDirectory(projectId: String): File {
        ensureProjectsRoot()
        return File(projectsRoot, "${EsxWorkspaceSupport.STAGING_PREFIX}$projectId").also {
            require(!it.exists() && it.mkdirs()) { "Cannot create a project workspace" }
        }
    }

    private fun commitStagingDirectory(staging: File, projectId: String): File {
        val dst = File(projectsRoot, projectId)
        require(!dst.exists()) { "A project with this ID already exists" }
        EsxWorkspaceSupport.moveReplacing(staging, dst)
        return dst
    }

    private fun projectDirectory(projectId: String): File {
        require(EsxWorkspaceSupport.PROJECT_ID_PATTERN.matches(projectId)) { "Invalid project ID" }
        return File(projectsRoot, projectId).also { require(it.isDirectory) { "Project not found" } }
    }

    private fun ensureProjectsRoot() {
        require(projectsRoot.mkdirs() || projectsRoot.isDirectory) { "Cannot create the projects directory" }
        projectsRoot.listFiles().orEmpty()
            .filter { it.isDirectory && (it.name.startsWith(EsxWorkspaceSupport.STAGING_PREFIX) || it.name.startsWith(EsxWorkspaceSupport.DELETING_PREFIX)) }
            .forEach(File::deleteRecursively)
        projectsRoot.listFiles().orEmpty().filter(File::isDirectory)
            .flatMap { it.listFiles().orEmpty().asIterable() }
            .filter { it.isDirectory && it.name.startsWith(EsxWorkspaceSupport.FLOOR_STAGING_PREFIX) }
            .forEach(File::deleteRecursively)
    }
}
