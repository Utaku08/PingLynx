package com.example.wiprober.mapper.engine

import android.net.Uri
import com.example.wiprober.data.db.FloorSurvey
import com.example.wiprober.data.db.SiteProject
import com.example.wiprober.engine.export.AuditPdfInput
import com.example.wiprober.engine.mapper.SitePhotoPin
import java.io.File

/** Progress update emitted during multi-format SAF/local export. */
data class ExportProgress(val completed: Int, val total: Int, val format: String, val message: String)

/** Single exported artifact descriptor (SAF `Uri` or local `File`). */
data class ExportArtifact(val format: ExportFormat, val fileName: String, val mimeType: String, val uri: Uri?, val localFile: File?, val sizeBytes: Long)

/** Result of writing a timestamped multi-format export bundle. */
data class StorageExportResult(val bundleName: String, val usedSaf: Boolean, val destinationLabel: String, val artifacts: List<ExportArtifact>, val shareUris: List<Uri>)

/** Streaming event emitted by [StorageExportManager.exportBundleFlow]. */
sealed interface ExportStreamEvent {
    data class Progress(val progress: ExportProgress) : ExportStreamEvent
    data class Completed(val result: StorageExportResult) : ExportStreamEvent
    data class Failed(val error: Throwable) : ExportStreamEvent
}

/** Result of writing a standalone native Android `PdfDocument` audit report. */
data class PdfExportResult(
    val fileName: String, val mimeType: String, val pageCount: Int, val sizeBytes: Long,
    val usedSaf: Boolean, val destinationLabel: String, val uri: Uri?, val localFile: File?
)

/** Per-floor bundle payload included inside a multi-floor project `.zip` archive. */
data class FloorExportSlice(
    val floor: FloorSurvey, val reportInput: StructuredReportInput? = null, val templateHtml: String? = null,
    val pdfInput: AuditPdfInput? = null, val photoPins: List<SitePhotoPin> = emptyList(), val floorplanFile: File? = null
)

/** Complete multi-floor project export request (no credentials/secrets allowed). */
data class MultiFloorProjectZipInput(
    val project: SiteProject, val floors: List<FloorExportSlice>, val generatedAtMs: Long = System.currentTimeMillis(),
    val includePerFloorPdf: Boolean = false, val projectSummaryPdfInput: AuditPdfInput? = null
)

/** Result of streaming a multi-floor project `.zip` archive to SAF or local storage. */
data class MultiFloorZipExportResult(
    val fileName: String, val projectName: String, val floorCount: Int, val photoCount: Int, val pdfCount: Int,
    val sizeBytes: Long, val usedSaf: Boolean, val destinationLabel: String, val uri: Uri?, val localFile: File?,
    val skippedEntries: List<String> = emptyList()
)
