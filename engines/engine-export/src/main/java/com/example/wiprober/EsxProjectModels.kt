package com.example.wiprober

import com.google.gson.Gson
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

@JsonModel
enum class ProjectSourceType { NEW, IMPORTED_ESX }

@JsonModel
data class ProjectSummary(
    val id: String,
    val title: String,
    val floorName: String,
    val floorCount: Int,
    val lastOpenedAt: Long,
    val mapFile: File
)

@JsonModel
data class ProjectCatalog(
    val projects: List<ProjectSummary>,
    val unavailableProjectCount: Int
)

data class ProjectFloorSummary(
    val id: String,
    val name: String,
    val mapFile: File
)

data class LocalSurveyFloor(
    val id: String,
    val name: String,
    val mapFile: File,
    val mapInfo: MapInfo,
    val metersPerUnit: Double?,
    val scanPoints: List<ScanPoint>,
    val continuousScanSessions: List<ContinuousScanSession>,
    val notes: List<AppNote>
)

data class LocalSurveyProject(
    val id: String,
    val title: String,
    val sourceType: ProjectSourceType,
    val activeFloorId: String,
    val floors: List<ProjectFloorSummary>,
    val activeFloor: LocalSurveyFloor
)

data class ProjectSnapshot(
    val mapInfo: MapInfo,
    val metersPerUnit: Double?,
    val scanPoints: List<ScanPoint>,
    val continuousScanSessions: List<ContinuousScanSession>,
    val notes: List<AppNote>
)

data class ProjectExportSnapshot(
    val id: String,
    val title: String,
    val sourceArchive: File?,
    val floors: List<FloorExportSnapshot>,
    val sourceCompatibility: EsxSourceCompatibility? = null
)

data class FloorExportSnapshot(
    val id: String,
    val name: String,
    val mapFile: File,
    val esxFloorPlanId: String,
    val esxImageId: String,
    val importedFromSource: Boolean,
    val sourceMetersPerUnit: Double?,
    val survey: ProjectSnapshot
)

@JsonModel
data class ImageInfo(val width: Int, val height: Int, val extension: String)

@JsonModel
data class ProjectManifest(
    val schemaVersion: Int = EsxWorkspaceSupport.PROJECT_SCHEMA_VERSION,
    val id: String,
    val title: String,
    val sourceType: ProjectSourceType,
    val baseEsxRelativePath: String? = null,
    val sourceCompatibility: EsxSourceCompatibility? = null,
    val activeFloorId: String,
    val floors: List<FloorManifest>,
    val createdAt: Long,
    val updatedAt: Long,
    val lastOpenedAt: Long
) {
    fun floor(floorId: String): FloorManifest =
        floors.firstOrNull { it.id == floorId }
            ?: throw IllegalArgumentException("Project active floor does not exist")
}

@JsonModel
data class FloorManifest(
    val id: String,
    val name: String,
    val mapFileName: String,
    val mapRelativePath: String,
    val surveyRelativePath: String,
    val mapWidth: Int,
    val mapHeight: Int,
    val esxFloorPlanId: String,
    val esxImageId: String,
    val sourceFloorPlanId: String? = null,
    val sourceMetersPerUnit: Double? = null
)

@JsonModel
data class SchemaTwoProjectManifest(
    val schemaVersion: Int = EsxWorkspaceSupport.PREVIOUS_PROJECT_SCHEMA_VERSION,
    val id: String,
    val title: String,
    val sourceType: ProjectSourceType,
    val activeFloorId: String,
    val floors: List<SchemaTwoFloorManifest>,
    val createdAt: Long,
    val updatedAt: Long,
    val lastOpenedAt: Long
)

@JsonModel
data class SchemaTwoFloorManifest(
    val id: String,
    val name: String,
    val mapFileName: String,
    val mapRelativePath: String,
    val surveyRelativePath: String,
    val mapWidth: Int,
    val mapHeight: Int
)

@JsonModel
data class LegacyProjectManifest(
    val schemaVersion: Int = EsxWorkspaceSupport.LEGACY_PROJECT_SCHEMA_VERSION,
    val id: String,
    val title: String,
    val floorName: String,
    val sourceType: ProjectSourceType,
    val mapFileName: String,
    val mapRelativePath: String,
    val mapWidth: Int,
    val mapHeight: Int,
    val createdAt: Long,
    val updatedAt: Long,
    val lastOpenedAt: Long
)

@JsonModel
data class StoredSurvey(
    val originalPixelCoordinates: Boolean = false,
    val metersPerUnit: Double? = null,
    val scanPoints: List<ScanPoint> = emptyList(),
    val continuousScanSessions: List<ContinuousScanSession> = emptyList(),
    val notes: List<StoredNote> = emptyList()
)

@JsonModel
data class StoredNote(
    val id: String,
    val text: String,
    val photoRelativePath: String?,
    val photoWidth: Int?,
    val photoHeight: Int?,
    val photoId: String?,
    val x: Float,
    val y: Float,
    val pictureNoteId: String,
    val photoFormat: String?,
    val importedFromEsx: Boolean = false
)

/** Shared workspace constants, path-confinement guards, and atomic I/O helpers for M6 stores. */
internal object EsxWorkspaceSupport {
    const val PROJECT_SCHEMA_VERSION = 3
    const val PREVIOUS_PROJECT_SCHEMA_VERSION = 2
    const val LEGACY_PROJECT_SCHEMA_VERSION = 1
    const val PROJECTS_DIRECTORY = "projects"
    const val STAGING_PREFIX = ".staging-"
    const val DELETING_PREFIX = ".deleting-"
    const val FLOOR_STAGING_PREFIX = ".floor-staging-"
    const val MANIFEST_FILE = "manifest.json"
    const val BASE_ESX_FILE = "base.esx"
    const val SURVEY_FILE = "survey.json"
    const val LEGACY_SURVEY_FILE = "survey.json"
    const val FLOORS_DIRECTORY = "floors"
    const val FIRST_FLOOR_ID = "floor-1"
    const val MAP_DIRECTORY = "map"
    const val MEDIA_DIRECTORY = "media"
    const val MAX_FLOORS = 100
    const val MAX_MANIFEST_BYTES = 256L * 1024L
    const val MAX_SURVEY_JSON_BYTES = 128L * 1024L * 1024L
    const val MAX_MAP_BYTES = 150L * 1024L * 1024L
    const val MAX_PHOTO_BYTES = 50L * 1024L * 1024L
    const val MAX_BASE_ESX_BYTES = 350L * 1024L * 1024L
    const val MAX_IMAGE_DIMENSION = 30_000
    const val MAX_IMAGE_PIXELS = 120_000_000L
    const val MAX_SCAN_POINTS = 100_000
    const val MAX_CONTINUOUS_SESSIONS = 10_000
    const val MAX_NOTES = 50_000
    const val MAX_ROUTE_POINTS = 1_000_000L
    const val MAX_SCAN_RESULTS = 1_000_000L
    const val MAX_NETWORK_OBSERVATIONS = 5_000_000L
    val PROJECT_ID_PATTERN = Regex("[A-Za-z0-9_-]{1,100}")
    val storageLock = Any()

    fun resolveProjectFile(projectDirectory: File, relativePath: String): File {
        require(relativePath.isNotBlank()) { "Project file path is empty" }
        val file = File(projectDirectory, relativePath)
        require(isInside(projectDirectory, file)) { "Project file escapes its workspace" }
        return file
    }

    fun isInside(directory: File, file: File): Boolean {
        val rootPath = directory.canonicalFile.toPath()
        val filePath = file.canonicalFile.toPath()
        return filePath.startsWith(rootPath) && filePath != rootPath
    }

    fun moveReplacing(source: File, destination: File) {
        destination.parentFile?.mkdirs()
        try {
            Files.move(source.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(source.toPath(), destination.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    fun writeJsonAtomically(gson: Gson, destination: File, value: Any, newId: () -> String) {
        destination.parentFile?.mkdirs()
        val temporary = File(destination.parentFile, ".${destination.name}.${newId()}.tmp")
        try {
            gson.writeJson(temporary, value)
            val limit = if (destination.name == MANIFEST_FILE) MAX_MANIFEST_BYTES else MAX_SURVEY_JSON_BYTES
            require(temporary.length() in 1..limit) { "Project JSON data is too large" }
            moveReplacing(temporary, destination)
        } finally {
            temporary.delete()
        }
    }

    fun sanitizeDisplayName(value: String, fallback: String): String {
        val cleaned = value.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_").trim().take(120)
        return cleaned.ifBlank { fallback }
    }

    fun readManifest(
        dir: File,
        gson: Gson,
        floorManager: EsxFloorManager,
        newId: () -> String
    ): ProjectManifest {
        val file = File(dir, MANIFEST_FILE)
        require(file.isFile && file.length() <= MAX_MANIFEST_BYTES) { "Project manifest is missing or too large" }
        val json = file.reader().use { com.google.gson.JsonParser.parseReader(it).asJsonObject }
        return when (json.get("schemaVersion")?.asInt ?: LEGACY_PROJECT_SCHEMA_VERSION) {
            PROJECT_SCHEMA_VERSION -> readCurrentManifest(dir, json, gson, floorManager, newId)
            PREVIOUS_PROJECT_SCHEMA_VERSION -> migrateV2(dir, gson.fromJson(json, SchemaTwoProjectManifest::class.java), gson, floorManager, newId)
            LEGACY_PROJECT_SCHEMA_VERSION -> migrateV1(dir, gson.fromJson(json, LegacyProjectManifest::class.java), gson, floorManager, newId)
            else -> throw IllegalArgumentException("Unsupported project schema version")
        }
    }

    private fun readCurrentManifest(
        dir: File,
        json: com.google.gson.JsonObject,
        gson: Gson,
        floorManager: EsxFloorManager,
        newId: () -> String
    ): ProjectManifest {
        val parsed = gson.fromJson(json, ProjectManifest::class.java)
        val repairedCompat = parsed.sourceCompatibility ?: parsed.baseEsxRelativePath?.let {
            EsxArchiveReader(resolveProjectFile(dir, it)).use(EsxArchiveReader::compatibilityInventory)
        }
        val repaired = parsed.copy(
            sourceCompatibility = repairedCompat,
            floors = parsed.floors.map { f ->
                if (f.sourceFloorPlanId != null) f else f.copy(
                    esxFloorPlanId = floorManager.repairLocalEsxId("legacy-floor-plan:${f.id}", f.esxFloorPlanId),
                    esxImageId = floorManager.repairLocalEsxId("legacy-floor-image:${f.id}", f.esxImageId)
                )
            }
        )
        validateManifest(dir, repaired, floorManager)
        if (repaired != parsed) writeJsonAtomically(gson, File(dir, MANIFEST_FILE), repaired, newId)
        return repaired
    }

    private fun migrateV2(
        dir: File,
        prev: SchemaTwoProjectManifest,
        gson: Gson,
        floorManager: EsxFloorManager,
        newId: () -> String
    ): ProjectManifest {
        require(prev.id == dir.name) { "Project identity does not match its directory" }
        val migrated = ProjectManifest(
            id = prev.id, title = prev.title, sourceType = prev.sourceType, activeFloorId = prev.activeFloorId,
            floors = prev.floors.map { f ->
                FloorManifest(
                    f.id, f.name, f.mapFileName, f.mapRelativePath, f.surveyRelativePath, f.mapWidth, f.mapHeight,
                    floorManager.localEsxFloorPlanId(f.id), floorManager.localEsxImageId(f.id)
                )
            },
            createdAt = prev.createdAt, updatedAt = prev.updatedAt, lastOpenedAt = prev.lastOpenedAt
        )
        validateManifest(dir, migrated, floorManager)
        writeJsonAtomically(gson, File(dir, MANIFEST_FILE), migrated, newId)
        return migrated
    }

    private fun migrateV1(
        dir: File,
        legacy: LegacyProjectManifest,
        gson: Gson,
        floorManager: EsxFloorManager,
        newId: () -> String
    ): ProjectManifest {
        require(legacy.id == dir.name) { "Project identity does not match its directory" }
        val surveyFile = File(dir, LEGACY_SURVEY_FILE)
        val floor = FloorManifest(
            FIRST_FLOOR_ID, legacy.floorName, legacy.mapFileName, legacy.mapRelativePath,
            surveyFile.relativeTo(dir).path, legacy.mapWidth, legacy.mapHeight,
            floorManager.localEsxFloorPlanId(FIRST_FLOOR_ID),
            floorManager.localEsxImageId(FIRST_FLOOR_ID)
        )
        val migrated = ProjectManifest(
            id = legacy.id, title = legacy.title, sourceType = legacy.sourceType, activeFloorId = floor.id,
            floors = listOf(floor), createdAt = legacy.createdAt, updatedAt = legacy.updatedAt, lastOpenedAt = legacy.lastOpenedAt
        )
        validateManifest(dir, migrated, floorManager)
        writeJsonAtomically(gson, File(dir, MANIFEST_FILE), migrated, newId)
        return migrated
    }

    private fun validateManifest(dir: File, manifest: ProjectManifest, floorManager: EsxFloorManager) {
        require(manifest.schemaVersion == PROJECT_SCHEMA_VERSION) { "Unsupported project schema version" }
        require(PROJECT_ID_PATTERN.matches(manifest.id) && manifest.id == dir.name) { "Invalid project ID" }
        floorManager.validateFloors(dir, manifest.floors)
        if (manifest.baseEsxRelativePath != null) {
            require(manifest.sourceType == ProjectSourceType.IMPORTED_ESX) { "Only imported projects may have a source ESX archive" }
            val base = resolveProjectFile(dir, manifest.baseEsxRelativePath)
            require(base.isFile && base.length() <= MAX_BASE_ESX_BYTES) { "The imported ESX source archive is missing or too large" }
        }
        if (manifest.sourceCompatibility != null) {
            require(manifest.baseEsxRelativePath != null && manifest.sourceType == ProjectSourceType.IMPORTED_ESX) {
                "ESX source metadata requires an imported source archive"
            }
            manifest.sourceCompatibility.validate()
        }
        manifest.floor(manifest.activeFloorId)
    }
}
