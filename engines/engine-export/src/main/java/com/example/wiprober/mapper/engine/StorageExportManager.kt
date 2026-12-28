package com.example.wiprober.mapper.engine

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import androidx.core.content.FileProvider
import com.example.wiprober.core.oui.OuiLookupRepository
import com.example.wiprober.engine.export.AuditPdfExporter
import com.example.wiprober.engine.export.AuditPdfInput
import com.google.gson.GsonBuilder
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext

/**
 * Unified SAF (`DocumentsContract` tree URI) + app `Documents/PingLynx/` export writer.
 * Runs 100% on [ioDispatcher], enriches OUI vendors offline, writes ONLY selected [ExportFormat]s,
 * streams progress via [Flow], and delegates multi-floor `.zip` bundling to [MultiFloorZipBundler].
 */
class StorageExportManager(
    private val structuredExporter: StructuredReportExporter = StructuredReportExporter(),
    private val mapExporter: InteractiveMapExporter = InteractiveMapExporter(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val auditPdfExporter: AuditPdfExporter = AuditPdfExporter(),
    private val zipBundler: MultiFloorZipBundler = MultiFloorZipBundler(structuredExporter, mapExporter, auditPdfExporter, ioDispatcher)
) {
    private val gson = GsonBuilder().disableHtmlEscaping().setPrettyPrinting().create()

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

    suspend fun autoExportOnStopIfEnabled(
        context: Context,
        input: StructuredReportInput,
        templateHtml: String,
        onProgress: (ExportProgress) -> Unit = {}
    ): StorageExportResult? {
        if (!input.settings.autoExportOnStop || input.samples.isEmpty()) return null
        return exportBundle(context, input, templateHtml, input.settings.enabledExportFormats, input.settings.safTreeUri, onProgress)
    }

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
            runCatching { writeToSafTree(context, parsedTree, bundleName, payloads, onProgress) }.getOrNull()?.let { return@withContext it }
        }
        writeToLocalDir(fallbackDocsDir(context), bundleName, payloads, onProgress)
    }

    suspend fun exportToLocalDirectory(
        outputRootDir: File,
        input: StructuredReportInput,
        templateHtml: String,
        formats: Set<ExportFormat> = input.settings.enabledExportFormats,
        onProgress: (ExportProgress) -> Unit = {}
    ): StorageExportResult = withContext(ioDispatcher) {
        val activeFormats = formats.ifEmpty { setOf(ExportFormat.JSON) }
        val bundleName = formatBundleName(input.settings.filenameTemplate, input.sessionId, input.generatedAtMs)
        writeToLocalDir(outputRootDir, bundleName, buildPayloads(input, templateHtml, activeFormats, bundleName), onProgress)
    }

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

    suspend fun exportMultiFloorProjectZip(
        context: Context, input: MultiFloorProjectZipInput, safTreeUri: String? = null, onProgress: (ExportProgress) -> Unit = {}
    ): MultiFloorZipExportResult = zipBundler.exportToSafOrLocal(context, fallbackDocsDir(context), input, safTreeUri, onProgress)

    suspend fun exportMultiFloorProjectZipToLocalDir(
        outputRootDir: File, input: MultiFloorProjectZipInput, onProgress: (ExportProgress) -> Unit = {}
    ): MultiFloorZipExportResult = zipBundler.exportToLocalDir(outputRootDir, input, onProgress)

    fun createShareIntent(context: Context, result: StorageExportResult, title: String = "Partager rapport PingLynx"): Intent? {
        val uris = ArrayList<Uri>()
        if (result.usedSaf) uris.addAll(result.shareUris) else {
            val stageDir = File(context.cacheDir, "exports/${MultiFloorZipBundler.sanitizeSegment(result.bundleName)}").apply { mkdirs() }
            for (artifact in result.artifacts) {
                val src = artifact.localFile?.takeIf { it.isFile } ?: continue
                val staged = File(stageDir, src.name); src.copyTo(staged, overwrite = true)
                uris += FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", staged)
            }
        }
        if (uris.isEmpty()) return null
        val baseIntent = if (uris.size == 1) {
            Intent(Intent.ACTION_SEND).apply {
                type = result.artifacts.first().mimeType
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

    fun createShareIntentForArtifact(
        context: Context, uri: Uri?, localFile: File?, mimeType: String, bundleName: String, title: String = "Partager rapport PingLynx"
    ): Intent? {
        val shareUri = uri ?: localFile?.takeIf { it.isFile }?.let { src ->
            val staged = File(File(context.cacheDir, "exports/${MultiFloorZipBundler.sanitizeSegment(bundleName)}").apply { mkdirs() }, src.name)
            src.copyTo(staged, overwrite = true)
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", staged)
        } ?: return null
        return Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
            type = mimeType; putExtra(Intent.EXTRA_STREAM, shareUri); addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }, title).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    private fun enrichWithOfflineOui(context: Context, input: StructuredReportInput): StructuredReportInput {
        if (input.vendorLookup != null || !input.settings.resolveOuiVendors) return input
        val repo = runCatching { OuiLookupRepository.getInstance(context) }.getOrNull() ?: return input
        return input.copy(vendorLookup = { mac -> repo.lookupVendor(mac, true) })
    }

    private data class PayloadEntry(val format: ExportFormat, val fileName: String, val mimeType: String, val bytes: ByteArray)

    private fun buildPayloads(input: StructuredReportInput, templateHtml: String, formats: Set<ExportFormat>, bundleName: String): List<PayloadEntry> {
        val needZip = ExportFormat.ZIP in formats; val needEsx = ExportFormat.ESX in formats
        val structured = if (needZip || needEsx || ExportFormat.JSON in formats || ExportFormat.MARKDOWN in formats) structuredExporter.export(input) else null
        val mapResult = if (needZip || needEsx || ExportFormat.HTML in formats || ExportFormat.GEOJSON in formats) {
            mapExporter.export(MapExportInput(
                sessionId = input.sessionId, samples = input.samples, anchors = input.anchors, summary = input.summary,
                idwConfig = input.idwConfig, locatorConfig = input.locatorConfig, generatedAtMs = input.generatedAtMs,
                settings = input.settings, roamingEvents = input.roamingEvents, preflight = input.preflight,
                vendorLookup = input.vendorLookup, precomputedStructured = structured,
                photoPins = input.photoPins, roamDropEvents = input.roamDropEvents, deltaGrid = input.deltaGrid,
                securityReport = input.securityReport, placedVirtualAps = input.placedVirtualAps,
                detectedWalls = input.detectedWalls, autoGnssOrigin = input.autoGnssOrigin
            ), templateHtml)
        } else null
        val list = mutableListOf<PayloadEntry>()
        if (ExportFormat.HTML in formats && mapResult != null) list += PayloadEntry(ExportFormat.HTML, "$bundleName.html", "text/html", mapResult.html.toByteArray(StandardCharsets.UTF_8))
        if (ExportFormat.JSON in formats && structured != null) list += PayloadEntry(ExportFormat.JSON, "$bundleName.json", "application/json", structured.json.toByteArray(StandardCharsets.UTF_8))
        if (ExportFormat.MARKDOWN in formats && structured != null) list += PayloadEntry(ExportFormat.MARKDOWN, "$bundleName.md", "text/markdown", structured.markdown.toByteArray(StandardCharsets.UTF_8))
        if (ExportFormat.GEOJSON in formats && mapResult != null) list += PayloadEntry(ExportFormat.GEOJSON, "$bundleName.geojson", "application/geo+json", mapResult.geoJson.toByteArray(StandardCharsets.UTF_8))
        if (needEsx && structured != null) {
            val esxProject = gson.toJson(mapOf("schemaVersion" to "1.8.0", "generator" to "PingLynx", "sessionId" to input.sessionId, "generatedAtMs" to input.generatedAtMs, "anchored" to structured.anchored, "anchors" to input.anchors))
            list += PayloadEntry(ExportFormat.ESX, "$bundleName.esx", "application/vnd.ekahau.esx", createZipBytes(listOf("project.json" to esxProject.toByteArray(StandardCharsets.UTF_8), "survey-summary.json" to structured.json.toByteArray(StandardCharsets.UTF_8))))
        }
        if (needZip && structured != null && mapResult != null) {
            list += PayloadEntry(ExportFormat.ZIP, "$bundleName.zip", "application/zip", createZipBytes(listOf("$bundleName.html" to mapResult.html.toByteArray(StandardCharsets.UTF_8), "$bundleName.json" to structured.json.toByteArray(StandardCharsets.UTF_8), "$bundleName.md" to structured.markdown.toByteArray(StandardCharsets.UTF_8), "$bundleName.geojson" to mapResult.geoJson.toByteArray(StandardCharsets.UTF_8))))
        }
        return list
    }

    private fun writeToSafTree(context: Context, treeUri: Uri, bundleName: String, payloads: List<PayloadEntry>, onProgress: (ExportProgress) -> Unit): StorageExportResult {
        val resolver = context.contentResolver
        val rootDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, DocumentsContract.getTreeDocumentId(treeUri))
        val targetParentUri = runCatching { DocumentsContract.createDocument(resolver, rootDocUri, DocumentsContract.Document.MIME_TYPE_DIR, bundleName) }.getOrNull() ?: rootDocUri
        val artifacts = mutableListOf<ExportArtifact>(); val shareUris = mutableListOf<Uri>()
        payloads.forEachIndexed { idx, p ->
            onProgress(ExportProgress(idx, payloads.size, p.format.key, "Écriture ${p.fileName}…"))
            val docUri = DocumentsContract.createDocument(resolver, targetParentUri, p.mimeType, p.fileName) ?: error("SAF createDocument returned null for ${p.fileName}")
            resolver.openOutputStream(docUri, "w")?.let { raw -> BufferedOutputStream(raw, 16 * 1024).use { it.write(p.bytes); it.flush() } } ?: error("Unable to open SAF output stream for ${p.fileName}")
            artifacts += ExportArtifact(p.format, p.fileName, p.mimeType, docUri, null, p.bytes.size.toLong())
            shareUris += docUri
        }
        onProgress(ExportProgress(payloads.size, payloads.size, "done", "Export SAF terminé"))
        return StorageExportResult(bundleName, true, Uri.decode(treeUri.toString()).substringAfterLast(':').ifBlank { "SAF" }, artifacts, shareUris)
    }

    private fun writeToLocalDir(rootDir: File, bundleName: String, payloads: List<PayloadEntry>, onProgress: (ExportProgress) -> Unit): StorageExportResult {
        val bundleDir = File(rootDir, bundleName)
        if (!bundleDir.exists() && !bundleDir.mkdirs()) error("Unable to create export directory: ${bundleDir.name}")
        val artifacts = mutableListOf<ExportArtifact>()
        payloads.forEachIndexed { idx, p ->
            onProgress(ExportProgress(idx, payloads.size, p.format.key, "Écriture ${p.fileName}…"))
            val target = File(bundleDir, p.fileName); val tmp = File(bundleDir, "${p.fileName}.tmp")
            BufferedOutputStream(tmp.outputStream(), 16 * 1024).use { it.write(p.bytes); it.flush() }
            if (target.exists() && !target.delete()) { tmp.delete(); error("Unable to replace ${target.name}") }
            if (!tmp.renameTo(target)) { tmp.delete(); error("Unable to commit ${target.name}") }
            artifacts += ExportArtifact(p.format, p.fileName, p.mimeType, null, target, p.bytes.size.toLong())
        }
        onProgress(ExportProgress(payloads.size, payloads.size, "done", "Export local terminé"))
        return StorageExportResult(bundleName, false, bundleDir.absolutePath, artifacts, emptyList())
    }

    private fun fallbackDocsDir(context: Context): File =
        File(context.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS) ?: File(context.filesDir, "Documents"), "PingLynx")

    private fun createZipBytes(entries: List<Pair<String, ByteArray>>): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos -> for ((name, bytes) in entries) { zos.putNextEntry(ZipEntry(name)); zos.write(bytes); zos.closeEntry() } }
        return baos.toByteArray()
    }

    companion object {
        fun formatBundleName(template: String, sessionId: String, timestampMs: Long): String {
            val dateStr = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ROOT).format(Date(timestampMs))
            val shortSession = MultiFloorZipBundler.sanitizeSegment(sessionId.take(24)).ifEmpty { "survey" }
            val raw = template.replace("{session}", shortSession).replace("{date}", dateStr)
            return MultiFloorZipBundler.sanitizeSegment(raw).take(64).ifEmpty { "pinglynx_${shortSession}_$dateStr" }
        }
    }
}
