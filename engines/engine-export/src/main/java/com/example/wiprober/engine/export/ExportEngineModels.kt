package com.example.wiprober.engine.export

import com.example.wiprober.EsxSourceCompatibility
import com.example.wiprober.LocalSurveyProject
import com.example.wiprober.ProjectSummary
import com.example.wiprober.core.engine.EngineContract
import com.example.wiprober.core.result.AppResult
import com.example.wiprober.engine.mapper.PhotoPinAnchor
import com.example.wiprober.engine.mapper.SitePhotoPin
import com.example.wiprober.mapper.engine.ExportFormat
import com.example.wiprober.mapper.engine.StorageExportResult
import com.example.wiprober.mapper.engine.StructuredReportInput
import kotlinx.coroutines.flow.StateFlow

/** Preflight result listing floors missing confirmed metric scale before `.esx` export. */
data class ExportScalePreflight(
    val projectId: String,
    val uncalibratedFloorIds: List<String>,
    val uncalibratedFloorNames: List<String>,
    val assumedMetersPerPixel: Double
) {
    val requiresConsent: Boolean get() = uncalibratedFloorIds.isNotEmpty()
}

/** Outcome summary emitted when an `.esx` or offline export completes. */
data class ExportSummary(
    val format: String,
    val destinationUri: String,
    val floorCount: Int,
    val usedAssumedScale: Boolean,
    val timestampMs: Long
)

/** Immutable state emitted by M6 `:engines:engine-export` (`EngineContract<ExportState>`). */
data class ExportState(
    val projects: List<ProjectSummary> = emptyList(),
    val unavailableProjectCount: Int = 0,
    val isBusy: Boolean = false,
    val lastProgressPercent: Int = 0,
    val lastFormat: String? = null,
    val lastExport: ExportSummary? = null,
    val lastError: String? = null,
    val timestampMs: Long = 0L
)

/** Authoritative M6 `:engines:engine-export` contract (`EngineContract<ExportState>`). */
interface ExportEngine : EngineContract<ExportState> {
    val projects: StateFlow<List<ProjectSummary>>

    fun refreshProjects()
    suspend fun createEsxProject(planUri: String, name: String, floorName: String): AppResult<ProjectSummary>
    suspend fun importEsx(uri: String): AppResult<ProjectSummary>
    suspend fun openProject(projectId: String): AppResult<LocalSurveyProject>
    suspend fun renameProject(projectId: String, newName: String): AppResult<ProjectSummary>
    suspend fun deleteProject(projectId: String): AppResult<Unit>
    fun checkExportPreflight(projectId: String): AppResult<ExportScalePreflight>
    suspend fun exportEsx(projectId: String, destSafUri: String, allowAssumedScale: Boolean): AppResult<ExportSummary>
    suspend fun exportBundle(
        input: StructuredReportInput,
        templateHtml: String,
        formats: Set<ExportFormat>,
        safTreeUri: String?
    ): AppResult<StorageExportResult>
    suspend fun verifyBaseEsxIntegrity(projectId: String): AppResult<EsxSourceCompatibility>
    suspend fun addPhotoPin(
        projectId: String,
        floorId: String?,
        srcUri: String?,
        anchor: PhotoPinAnchor,
        note: String
    ): AppResult<SitePhotoPin>
}
