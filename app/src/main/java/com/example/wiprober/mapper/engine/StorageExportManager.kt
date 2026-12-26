package com.example.wiprober.mapper.engine

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import androidx.core.content.FileProvider
import com.example.wiprober.core.oui.OuiLookupRepository
import com.example.wiprober.data.db.FloorSurvey
import com.example.wiprober.data.db.SiteProject
import com.example.wiprober.engine.export.AuditPdfExporter
import com.example.wiprober.engine.export.AuditPdfInput
import com.example.wiprober.engine.mapper.SitePhotoPin
import com.google.gson.GsonBuilder
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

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

/**
 * Unified SAF (`DocumentsContract` tree URI) + app `Documents/PingLynx/` export writer.
 * Runs 100% on [ioDispatcher], enriches OUI vendors offline, writes ONLY selected [ExportFormat]s,
 * streams progress via [Flow], and supports `autoExportOnStop`, native PDF, Multi-Floor `.zip`, & Share Sheet.
 */
class StorageExportManager(
    private val structuredExporter: StructuredReportExporter = StructuredReportExporter(),
    private val mapExporter: InteractiveMapExporter = InteractiveMapExporter(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val auditPdfExporter: AuditPdfExporter = AuditPdfExporter()
) {
    private val gson = GsonBuilder().disableHtmlEscaping().setPrettyPrinting().create()

    /** Streams progress events while writing the export bundle on [ioDispatcher]. */
    fun exportBundleFlow(
        context: Context,
        input: StructuredReportInput,
        templateHtml: String,
        formats: Set<ExportFormat> = input.settings.enabledExportFormats,
        safTreeUri: String? = input.settings.safTreeUri
    ): Flow<ExportStreamEvent> = channelFlow {
        val outcome = runCatching {
            exportBundle(context, input, templateHtml, formats, safTreeUri) { progress ->
                trySend(ExportStreamEvent.Progress(progress))
            }
        }
        outcome.onSuccess { send(ExportStreamEvent.Completed(it)) }
            .onFailure { send(ExportStreamEvent.Failed(it)) }
    }.flowOn(ioDispatcher)

    /** Triggers automatic export when `settings.autoExportOnStop` is enabled and samples exist. */
    suspend fun autoExportOnStopIfEnabled(
        context: Context,
        input: StructuredReportInput,
        templateHtml: String,
        onProgress: (ExportProgress) -> Unit = {}
    ): StorageExportResult? {
        if (!input.settings.autoExportOnStop || input.samples.isEmpty()) return null
        return exportBundle(context, input, templateHtml, input.settings.enabledExportFormats, input.settings.safTreeUri, onProgress)
    }

    /** Exports to user-selected SAF tree URI or falls back to `Documents/PingLynx/<bundle>`. */
    suspend fun exportBundle(
        context: Context,
        input: StructuredReportInput,
        templateHtml: String,
        formats: Set<ExportFormat> = input.settings.enabledExportFormats,
        safTreeUri: String? = input.settings.safTreeUri,
        onProgress: (ExportProgress) -> Unit = {}
    ): StorageExportResult = withContext(ioDispatcher) {
        val enriched = enrichWithOfflineOui(context, input)
        val activeFormats = formats.ifEmpty { setOf(ExportFormat.JSON) }
        val bundleName = formatBundleName(enriched.settings.filenameTemplate, enriched.sessionId, enriched.generatedAtMs)
        val payloads = buildPayloads(enriched, templateHtml, activeFormats, bundleName)

        val parsedTree = safTreeUri?.takeIf { it.isNotBlank() }?.let { runCatching { Uri.parse(it) }.getOrNull() }
        if (parsedTree != null) {
            val safResult = runCatching {
                writeToSafTree(context, parsedTree, bundleName, payloads, onProgress)
            }.getOrNull()
            if (safResult != null) return@withContext safResult
        }

        writeToLocalDir(fallbackDocsDir(context), bundleName, payloads, onProgress)
    }

    /** Pure JVM-testable local directory exporter (also used for unit tests). */
    suspend fun exportToLocalDirectory(
        outputRootDir: File,
        input: StructuredReportInput,
        templateHtml: String,
        formats: Set<ExportFormat> = input.settings.enabledExportFormats,
        onProgress: (ExportProgress) -> Unit = {}
    ): StorageExportResult = withContext(ioDispatcher) {
        val activeFormats = formats.ifEmpty { setOf(ExportFormat.JSON) }
        val bundleName = formatBundleName(input.settings.filenameTemplate, input.sessionId, input.generatedAtMs)
        val payloads = buildPayloads(input, templateHtml, activeFormats, bundleName)
        writeToLocalDir(outputRootDir, bundleName, payloads, onProgress)
    }

    /** Builds an Android Share Sheet intent for all artifacts written by [exportBundle]. */
    fun createShareIntent(
        context: Context,
        result: StorageExportResult,
        title: String = "Partager rapport PingLynx"
    ): Intent? {
        val uris = ArrayList<Uri>()
        if (result.usedSaf) {
            uris.addAll(result.shareUris)
        } else {
            val stageDir = File(context.cacheDir, "exports/${sanitizeSegment(result.bundleName)}")
            stageDir.mkdirs()
            for (artifact in result.artifacts) {
                val src = artifact.localFile ?: continue
                if (!src.isFile) continue
                val staged = File(stageDir, src.name)
                src.copyTo(staged, overwrite = true)
                uris += FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", staged)
            }
        }
        if (uris.isEmpty()) return null
        val mime = if (result.artifacts.size == 1) result.artifacts.first().mimeType else "*/*"
        val baseIntent = if (uris.size == 1) {
            Intent(Intent.ACTION_SEND).apply {
                type = mime
                putExtra(Intent.EXTRA_STREAM, uris.first())
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                type = "*/*"
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
        return Intent.createChooser(baseIntent, title).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    private fun enrichWithOfflineOui(context: Context, input: StructuredReportInput): StructuredReportInput {
        if (input.vendorLookup != null || !input.settings.resolveOuiVendors) return input
        val repo = runCatching { OuiLookupRepository.getInstance(context) }.getOrNull() ?: return input
        return input.copy(vendorLookup = { mac -> repo.lookupVendor(mac, true) })
    }

    private data class PayloadEntry(val format: ExportFormat, val fileName: String, val mimeType: String, val bytes: ByteArray)

    private fun buildPayloads(
        input: StructuredReportInput,
        templateHtml: String,
        formats: Set<ExportFormat>,
        bundleName: String
    ): List<PayloadEntry> {
        val needZip = ExportFormat.ZIP in formats
        val needEsx = ExportFormat.ESX in formats
        val needStructured = needZip || needEsx || ExportFormat.JSON in formats || ExportFormat.MARKDOWN in formats
        val needMap = needZip || needEsx || ExportFormat.HTML in formats || ExportFormat.GEOJSON in formats

        val structured = if (needStructured) structuredExporter.export(input) else null
        val mapResult = if (needMap) {
            mapExporter.export(
                MapExportInput(
                    sessionId = input.sessionId, samples = input.samples, anchors = input.anchors,
                    summary = input.summary, idwConfig = input.idwConfig, locatorConfig = input.locatorConfig,
                    generatedAtMs = input.generatedAtMs, settings = input.settings, roamingEvents = input.roamingEvents,
                    preflight = input.preflight, vendorLookup = input.vendorLookup, precomputedStructured = structured
                ),
                templateHtml
            )
        } else null

        val list = mutableListOf<PayloadEntry>()
        if (ExportFormat.HTML in formats && mapResult != null) {
            list += PayloadEntry(ExportFormat.HTML, "$bundleName.html", "text/html", mapResult.html.toByteArray(StandardCharsets.UTF_8))
        }
        if (ExportFormat.JSON in formats && structured != null) {
            list += PayloadEntry(ExportFormat.JSON, "$bundleName.json", "application/json", structured.json.toByteArray(StandardCharsets.UTF_8))
        }
        if (ExportFormat.MARKDOWN in formats && structured != null) {
            list += PayloadEntry(ExportFormat.MARKDOWN, "$bundleName.md", "text/markdown", structured.markdown.toByteArray(StandardCharsets.UTF_8))
        }
        if (ExportFormat.GEOJSON in formats && mapResult != null) {
            list += PayloadEntry(ExportFormat.GEOJSON, "$bundleName.geojson", "application/geo+json", mapResult.geoJson.toByteArray(StandardCharsets.UTF_8))
        }
        if (needEsx && structured != null) {
            val esxProject = gson.toJson(mapOf(
                "schemaVersion" to "1.8.0", "generator" to "PingLynx", "sessionId" to input.sessionId,
                "generatedAtMs" to input.generatedAtMs, "anchored" to structured.anchored, "anchors" to input.anchors
            ))
            val esxBytes = createZipBytes(listOf(
                "project.json" to esxProject.toByteArray(StandardCharsets.UTF_8),
                "survey-summary.json" to structured.json.toByteArray(StandardCharsets.UTF_8)
            ))
            list += PayloadEntry(ExportFormat.ESX, "$bundleName.esx", "application/vnd.ekahau.esx", esxBytes)
        }
        if (needZip && structured != null && mapResult != null) {
            val zipBytes = createZipBytes(listOf(
                "$bundleName.html" to mapResult.html.toByteArray(StandardCharsets.UTF_8),
                "$bundleName.json" to structured.json.toByteArray(StandardCharsets.UTF_8),
                "$bundleName.md" to structured.markdown.toByteArray(StandardCharsets.UTF_8),
                "$bundleName.geojson" to mapResult.geoJson.toByteArray(StandardCharsets.UTF_8)
            ))
            list += PayloadEntry(ExportFormat.ZIP, "$bundleName.zip", "application/zip", zipBytes)
        }
        return list
    }

    private fun writeToSafTree(
        context: Context,
        treeUri: Uri,
        bundleName: String,
        payloads: List<PayloadEntry>,
        onProgress: (ExportProgress) -> Unit
    ): StorageExportResult {
        val resolver = context.contentResolver
        val treeDocId = DocumentsContract.getTreeDocumentId(treeUri)
        val rootDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, treeDocId)
        val targetParentUri = runCatching {
            DocumentsContract.createDocument(resolver, rootDocUri, DocumentsContract.Document.MIME_TYPE_DIR, bundleName)
        }.getOrNull() ?: rootDocUri
        val artifacts = mutableListOf<ExportArtifact>()
        val shareUris = mutableListOf<Uri>()
        payloads.forEachIndexed { idx, p ->
            onProgress(ExportProgress(idx, payloads.size, p.format.key, "Écriture ${p.fileName}…"))
            val docUri = DocumentsContract.createDocument(resolver, targetParentUri, p.mimeType, p.fileName)
                ?: error("SAF createDocument returned null for ${p.fileName}")
            resolver.openOutputStream(docUri, "w")?.let { raw ->
                BufferedOutputStream(raw, 16 * 1024).use { out -> out.write(p.bytes); out.flush() }
            } ?: error("Unable to open SAF output stream for ${p.fileName}")
            artifacts += ExportArtifact(p.format, p.fileName, p.mimeType, docUri, null, p.bytes.size.toLong())
            shareUris += docUri
        }
        onProgress(ExportProgress(payloads.size, payloads.size, "done", "Export SAF terminé"))
        return StorageExportResult(
            bundleName = bundleName, usedSaf = true,
            destinationLabel = Uri.decode(treeUri.toString()).substringAfterLast(':').ifBlank { "SAF" },
            artifacts = artifacts, shareUris = shareUris
        )
    }

    private fun writeToLocalDir(
        rootDir: File,
        bundleName: String,
        payloads: List<PayloadEntry>,
        onProgress: (ExportProgress) -> Unit
    ): StorageExportResult {
        val bundleDir = File(rootDir, bundleName)
        if (!bundleDir.exists() && !bundleDir.mkdirs()) error("Unable to create export directory: ${bundleDir.name}")
        val artifacts = mutableListOf<ExportArtifact>()
        payloads.forEachIndexed { idx, p ->
            onProgress(ExportProgress(idx, payloads.size, p.format.key, "Écriture ${p.fileName}…"))
            val target = File(bundleDir, p.fileName)
            val tmp = File(bundleDir, "${p.fileName}.tmp")
            BufferedOutputStream(tmp.outputStream(), 16 * 1024).use { out -> out.write(p.bytes); out.flush() }
            if (target.exists() && !target.delete()) { tmp.delete(); error("Unable to replace ${target.name}") }
            if (!tmp.renameTo(target)) { tmp.delete(); error("Unable to commit ${target.name}") }
            artifacts += ExportArtifact(p.format, p.fileName, p.mimeType, null, target, p.bytes.size.toLong())
        }
        onProgress(ExportProgress(payloads.size, payloads.size, "done", "Export local terminé"))
        return StorageExportResult(bundleName, false, bundleDir.absolutePath, artifacts, emptyList())
    }

    /** Exports a native Android `PdfDocument` audit report via SAF or `Documents/PingLynx/`. */
    suspend fun exportAuditPdf(
        context: Context, input: AuditPdfInput, safTreeUri: String? = null,
        filenameTemplate: String = "pinglynx_{session}_{date}", onProgress: (ExportProgress) -> Unit = {}
    ): PdfExportResult = withContext(ioDispatcher) {
        val bundleName = formatBundleName(filenameTemplate, input.sessionId, input.generatedAtMs)
        val fileName = "$bundleName.pdf"; onProgress(ExportProgress(0, 2, "pdf", "Rendu $fileName…"))
        val pdfOut = auditPdfExporter.exportToBytes(input)
        val entry = listOf(PayloadEntry(ExportFormat.ZIP, fileName, "application/pdf", pdfOut.bytes))
        val parsedTree = safTreeUri?.takeIf { it.isNotBlank() }?.let { runCatching { Uri.parse(it) }.getOrNull() }
        if (parsedTree != null) {
            runCatching { writeToSafTree(context, parsedTree, bundleName, entry, onProgress) }.getOrNull()?.let { saf ->
                return@withContext PdfExportResult(fileName, "application/pdf", pdfOut.pageCount, pdfOut.bytes.size.toLong(), true, saf.destinationLabel, saf.artifacts.firstOrNull()?.uri, null)
            }
        }
        val local = writeToLocalDir(fallbackDocsDir(context), bundleName, entry, onProgress)
        PdfExportResult(fileName, "application/pdf", pdfOut.pageCount, pdfOut.bytes.size.toLong(), false, local.destinationLabel, null, local.artifacts.firstOrNull()?.localFile)
    }

    /** Streams a multi-floor project `.zip` archive to SAF or local fallback storage. */
    suspend fun exportMultiFloorProjectZip(
        context: Context, input: MultiFloorProjectZipInput, safTreeUri: String? = null, onProgress: (ExportProgress) -> Unit = {}
    ): MultiFloorZipExportResult = withContext(ioDispatcher) {
        val fileName = projectZipFileName(input)
        val parsedTree = safTreeUri?.takeIf { it.isNotBlank() }?.let { runCatching { Uri.parse(it) }.getOrNull() }
        if (parsedTree != null) {
            runCatching {
                val resolver = context.contentResolver
                val rootDocUri = DocumentsContract.buildDocumentUriUsingTree(parsedTree, DocumentsContract.getTreeDocumentId(parsedTree))
                val docUri = DocumentsContract.createDocument(resolver, rootDocUri, "application/zip", fileName) ?: error("SAF createDocument failed")
                val (s, bytes) = resolver.openOutputStream(docUri, "w")?.let { raw ->
                    CountingOutputStream(BufferedOutputStream(raw, 16 * 1024)).use { out ->
                        writeMultiFloorZipToStream(out, input, onProgress).also { out.flush() } to out.bytesWritten
                    }
                } ?: error("Unable to open SAF output stream for $fileName")
                val label = Uri.decode(parsedTree.toString()).substringAfterLast(':').ifBlank { "SAF" }
                MultiFloorZipExportResult(fileName, input.project.siteName, s.floors, s.photos, s.pdfs, bytes, true, label, docUri, null, s.skipped)
            }.getOrNull()?.let { return@withContext it }
        }
        exportMultiFloorProjectZipToLocalDir(fallbackDocsDir(context), input, onProgress)
    }

    /** Pure JVM-testable streaming multi-floor `.zip` writer (zero Android Context required). */
    suspend fun exportMultiFloorProjectZipToLocalDir(
        outputRootDir: File, input: MultiFloorProjectZipInput, onProgress: (ExportProgress) -> Unit = {}
    ): MultiFloorZipExportResult = withContext(ioDispatcher) {
        if (!outputRootDir.exists() && !outputRootDir.mkdirs()) error("Unable to create export directory: ${outputRootDir.name}")
        val fileName = projectZipFileName(input); val target = File(outputRootDir, fileName); val tmp = File(outputRootDir, "$fileName.tmp")
        val (s, bytes) = CountingOutputStream(BufferedOutputStream(tmp.outputStream(), 16 * 1024)).use { out ->
            writeMultiFloorZipToStream(out, input, onProgress).also { out.flush() } to out.bytesWritten
        }
        if (target.exists() && !target.delete()) { tmp.delete(); error("Unable to replace ${target.name}") }
        if (!tmp.renameTo(target)) { tmp.delete(); error("Unable to commit ${target.name}") }
        MultiFloorZipExportResult(fileName, input.project.siteName, s.floors, s.photos, s.pdfs, bytes, false, outputRootDir.absolutePath, null, target, s.skipped)
    }

    /** Builds a Share Sheet intent for a single exported PDF or multi-floor ZIP artifact. */
    fun createShareIntentForArtifact(
        context: Context, uri: Uri?, localFile: File?, mimeType: String, bundleName: String, title: String = "Partager rapport PingLynx"
    ): Intent? {
        val shareUri = uri ?: localFile?.takeIf { it.isFile }?.let { src ->
            val staged = File(File(context.cacheDir, "exports/${sanitizeSegment(bundleName)}").apply { mkdirs() }, src.name)
            src.copyTo(staged, overwrite = true); FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", staged)
        } ?: return null
        return Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
            type = mimeType; putExtra(Intent.EXTRA_STREAM, shareUri); addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }, title).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    private fun fallbackDocsDir(context: Context): File =
        File(context.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS) ?: File(context.filesDir, "Documents"), "PingLynx")

    private fun projectZipFileName(input: MultiFloorProjectZipInput): String {
        val dateStr = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ROOT).format(Date(input.generatedAtMs))
        return "${sanitizeSegment(input.project.siteName.ifBlank { "project" }).take(40).ifEmpty { "project" }}_${dateStr}.zip"
    }

    private data class ZipStats(val floors: Int, val photos: Int, val pdfs: Int, val skipped: List<String>)
    private class CountingOutputStream(private val delegate: OutputStream) : OutputStream() {
        var bytesWritten = 0L; private set
        override fun write(b: Int) { delegate.write(b); bytesWritten++ }
        override fun write(b: ByteArray, off: Int, len: Int) { delegate.write(b, off, len); bytesWritten += len }
        override fun flush() = delegate.flush()
        override fun close() = delegate.close()
    }

    private suspend fun writeMultiFloorZipToStream(
        out: OutputStream,
        input: MultiFloorProjectZipInput,
        onProgress: (ExportProgress) -> Unit
    ): ZipStats {
        val used = HashSet<String>(); val skipped = ArrayList<String>()
        var totalRawBytes = 0L; var photos = 0; var pdfs = 0
        val totalSteps = input.floors.size + 1
        val manifestFloors = ArrayList<Map<String, Any?>>()
        ZipOutputStream(out).use { zos ->
            fun putBytes(rawPath: String, bytes: ByteArray, cap: Long = MAX_ZIP_ENTRY_BYTES): Boolean {
                val safe = sanitizeZipPath(rawPath)
                if (safe.isEmpty() || !used.add(safe) || used.size > MAX_ZIP_ENTRIES) { skipped += rawPath; return false }
                if (bytes.size > cap || totalRawBytes + bytes.size > MAX_MULTI_FLOOR_ZIP_BYTES) { skipped += safe; return false }
                zos.putNextEntry(ZipEntry(safe)); zos.write(bytes); zos.closeEntry(); totalRawBytes += bytes.size; return true
            }
            input.projectSummaryPdfInput?.let { pdfIn ->
                val bytes = runCatching { auditPdfExporter.exportToBytes(pdfIn).bytes }.getOrNull()
                if (bytes != null && putBytes("project-audit.pdf", bytes)) pdfs++
            }
            input.floors.forEachIndexed { idx, slice ->
                onProgress(ExportProgress(idx, totalSteps, "zip", "Étage ${slice.floor.floorName}…"))
                val dir = "floors/${"%02d".format(Locale.ROOT, idx)}_${sanitizeSegment(slice.floor.floorName).take(32).ifEmpty { "floor" }}"
                val filesWritten = ArrayList<String>()
                slice.reportInput?.let { repIn ->
                    val structured = structuredExporter.export(repIn)
                    if (putBytes("$dir/survey.json", structured.json.toByteArray(StandardCharsets.UTF_8))) filesWritten += "$dir/survey.json"
                    if (putBytes("$dir/report.md", structured.markdown.toByteArray(StandardCharsets.UTF_8))) filesWritten += "$dir/report.md"
                    val mapRes = mapExporter.export(MapExportInput(
                        sessionId = repIn.sessionId, samples = repIn.samples, anchors = repIn.anchors, summary = repIn.summary,
                        idwConfig = repIn.idwConfig, locatorConfig = repIn.locatorConfig, generatedAtMs = repIn.generatedAtMs,
                        settings = repIn.settings, roamingEvents = repIn.roamingEvents, preflight = repIn.preflight,
                        vendorLookup = repIn.vendorLookup, precomputedStructured = structured, photoPins = slice.photoPins
                    ), slice.templateHtml.orEmpty())
                    if (putBytes("$dir/map.geojson", mapRes.geoJson.toByteArray(StandardCharsets.UTF_8))) filesWritten += "$dir/map.geojson"
                    if (!slice.templateHtml.isNullOrBlank() && putBytes("$dir/map.html", mapRes.html.toByteArray(StandardCharsets.UTF_8))) filesWritten += "$dir/map.html"
                }
                if (input.includePerFloorPdf && slice.pdfInput != null) {
                    val pdfBytes = runCatching { auditPdfExporter.exportToBytes(slice.pdfInput).bytes }.getOrNull()
                    if (pdfBytes != null && putBytes("$dir/audit.pdf", pdfBytes)) { pdfs++; filesWritten += "$dir/audit.pdf" }
                }
                slice.floorplanFile?.takeIf { it.isFile && it.length() <= MAX_ZIP_ENTRY_BYTES }?.let { fp ->
                    val ext = sanitizeSegment(fp.extension.lowercase(Locale.ROOT)).take(8).ifEmpty { "png" }
                    if (putBytes("$dir/floorplan.$ext", fp.readBytes())) filesWritten += "$dir/floorplan.$ext"
                }
                if (slice.photoPins.isNotEmpty()) {
                    putBytes("$dir/photos/pins.json", gson.toJson(slice.photoPins).toByteArray(StandardCharsets.UTF_8))
                    for (pin in slice.photoPins) {
                        val pFile = pin.photoPath?.let { File(it) } ?: continue
                        if (!pFile.isFile || pFile.length() > MAX_PHOTO_ENTRY_BYTES) { skipped += pFile.name; continue }
                        if (putBytes("$dir/photos/${sanitizeSegment(pin.id)}.webp", pFile.readBytes(), MAX_PHOTO_ENTRY_BYTES)) photos++
                    }
                }
                manifestFloors += mapOf("id" to slice.floor.id, "name" to slice.floor.floorName, "levelIndex" to slice.floor.levelIndex,
                    "isBaseline" to slice.floor.isBaseline, "scaleMetersPerPx" to slice.floor.scaleMetersPerPx, "files" to filesWritten)
            }
            val manifest = mapOf("schemaVersion" to "3.0", "generator" to "PingLynx", "generatedAtMs" to input.generatedAtMs,
                "project" to mapOf("id" to input.project.id, "client" to input.project.client, "siteName" to input.project.siteName),
                "floorCount" to input.floors.size, "photoCount" to photos, "pdfCount" to pdfs, "floors" to manifestFloors)
            putBytes("project-manifest.json", gson.toJson(manifest).toByteArray(StandardCharsets.UTF_8))
        }
        onProgress(ExportProgress(totalSteps, totalSteps, "done", "Archive multi-étages terminée"))
        return ZipStats(input.floors.size, photos, pdfs, skipped)
    }

    private fun createZipBytes(entries: List<Pair<String, ByteArray>>): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            for ((name, bytes) in entries) { zos.putNextEntry(ZipEntry(name)); zos.write(bytes); zos.closeEntry() }
        }
        return baos.toByteArray()
    }

    companion object {
        private val UNSAFE_SEG = Regex("[^A-Za-z0-9._-]+")
        private const val MAX_MULTI_FLOOR_ZIP_BYTES = 128L * 1024L * 1024L
        private const val MAX_ZIP_ENTRY_BYTES = 25L * 1024L * 1024L
        private const val MAX_PHOTO_ENTRY_BYTES = 512L * 1024L
        private const val MAX_ZIP_ENTRIES = 2_000

        fun formatBundleName(template: String, sessionId: String, timestampMs: Long): String {
            val dateStr = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ROOT).format(Date(timestampMs))
            val shortSession = sanitizeSegment(sessionId.take(24)).ifEmpty { "survey" }
            val raw = template.replace("{session}", shortSession).replace("{date}", dateStr)
            return sanitizeSegment(raw).take(64).ifEmpty { "pinglynx_${shortSession}_$dateStr" }
        }

        private fun sanitizeSegment(raw: String): String = raw.replace(UNSAFE_SEG, "_").replace("..", "_").trim('_', '.')
        private fun sanitizeZipPath(raw: String): String =
            raw.replace('\\', '/').trimStart('/').split('/').filter { it.isNotBlank() && it != "." && it != ".." }
                .joinToString("/") { sanitizeSegment(it) }
    }
}
