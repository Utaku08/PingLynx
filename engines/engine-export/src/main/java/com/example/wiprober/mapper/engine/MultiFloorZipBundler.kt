package com.example.wiprober.mapper.engine

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import com.example.wiprober.engine.export.AuditPdfExporter
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import java.io.BufferedOutputStream
import java.io.File
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Streaming multi-floor project `.zip` bundler (SAF + pure-JVM local directory writer).
 * Enforces entry count, per-entry, photo, and total archive byte caps with path sanitization.
 */
class MultiFloorZipBundler(
    private val structuredExporter: StructuredReportExporter = StructuredReportExporter(),
    private val mapExporter: InteractiveMapExporter = InteractiveMapExporter(),
    private val auditPdfExporter: AuditPdfExporter = AuditPdfExporter(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val gson: Gson = GsonBuilder().disableHtmlEscaping().setPrettyPrinting().create()
) {
    suspend fun exportToSafOrLocal(
        context: Context,
        fallbackDir: File,
        input: MultiFloorProjectZipInput,
        safTreeUri: String? = null,
        onProgress: (ExportProgress) -> Unit = {}
    ): MultiFloorZipExportResult = withContext(ioDispatcher) {
        val fileName = projectZipFileName(input)
        val parsedTree = safTreeUri?.takeIf { it.isNotBlank() }?.let { runCatching { Uri.parse(it) }.getOrNull() }
        if (parsedTree != null) {
            runCatching {
                val resolver = context.contentResolver
                val rootDocUri = DocumentsContract.buildDocumentUriUsingTree(parsedTree, DocumentsContract.getTreeDocumentId(parsedTree))
                val docUri = DocumentsContract.createDocument(resolver, rootDocUri, "application/zip", fileName)
                    ?: error("SAF createDocument failed")
                val (s, bytes) = resolver.openOutputStream(docUri, "w")?.let { raw ->
                    CountingOutputStream(BufferedOutputStream(raw, 16 * 1024)).use { out ->
                        writeStream(out, input, onProgress).also { out.flush() } to out.bytesWritten
                    }
                } ?: error("Unable to open SAF output stream for $fileName")
                val label = Uri.decode(parsedTree.toString()).substringAfterLast(':').ifBlank { "SAF" }
                MultiFloorZipExportResult(fileName, input.project.siteName, s.floors, s.photos, s.pdfs, bytes, true, label, docUri, null, s.skipped)
            }.getOrNull()?.let { return@withContext it }
        }
        exportToLocalDir(fallbackDir, input, onProgress)
    }

    suspend fun exportToLocalDir(
        outputRootDir: File,
        input: MultiFloorProjectZipInput,
        onProgress: (ExportProgress) -> Unit = {}
    ): MultiFloorZipExportResult = withContext(ioDispatcher) {
        if (!outputRootDir.exists() && !outputRootDir.mkdirs()) {
            error("Unable to create export directory: ${outputRootDir.name}")
        }
        val fileName = projectZipFileName(input)
        val target = File(outputRootDir, fileName)
        val tmp = File(outputRootDir, "$fileName.tmp")
        val (s, bytes) = CountingOutputStream(BufferedOutputStream(tmp.outputStream(), 16 * 1024)).use { out ->
            writeStream(out, input, onProgress).also { out.flush() } to out.bytesWritten
        }
        if (target.exists() && !target.delete()) { tmp.delete(); error("Unable to replace ${target.name}") }
        if (!tmp.renameTo(target)) { tmp.delete(); error("Unable to commit ${target.name}") }
        MultiFloorZipExportResult(fileName, input.project.siteName, s.floors, s.photos, s.pdfs, bytes, false, outputRootDir.absolutePath, null, target, s.skipped)
    }

    private suspend fun writeStream(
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
                    val mapInput = MapExportInput(
                        sessionId = repIn.sessionId, samples = repIn.samples, anchors = repIn.anchors, summary = repIn.summary,
                        idwConfig = repIn.idwConfig, locatorConfig = repIn.locatorConfig, generatedAtMs = repIn.generatedAtMs,
                        settings = repIn.settings, roamingEvents = repIn.roamingEvents, preflight = repIn.preflight,
                        vendorLookup = repIn.vendorLookup, precomputedStructured = structured, photoPins = slice.photoPins
                    )
                    if (!slice.templateHtml.isNullOrBlank()) {
                        val mapRes = mapExporter.export(mapInput, slice.templateHtml)
                        if (putBytes("$dir/map.geojson", mapRes.geoJson.toByteArray(StandardCharsets.UTF_8))) filesWritten += "$dir/map.geojson"
                        if (putBytes("$dir/map.html", mapRes.html.toByteArray(StandardCharsets.UTF_8))) filesWritten += "$dir/map.html"
                    } else {
                        val geoJson = mapExporter.buildGeoJson(mapInput)
                        if (putBytes("$dir/map.geojson", geoJson.toByteArray(StandardCharsets.UTF_8))) filesWritten += "$dir/map.geojson"
                    }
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

    companion object {
        private val UNSAFE_SEG = Regex("[^A-Za-z0-9._-]+")
        private const val MAX_MULTI_FLOOR_ZIP_BYTES = 128L * 1024L * 1024L
        private const val MAX_ZIP_ENTRY_BYTES = 25L * 1024L * 1024L
        private const val MAX_PHOTO_ENTRY_BYTES = 512L * 1024L
        private const val MAX_ZIP_ENTRIES = 2_000

        fun sanitizeSegment(raw: String): String = raw.replace(UNSAFE_SEG, "_").replace("..", "_").trim('_', '.')
        fun sanitizeZipPath(raw: String): String =
            raw.replace('\\', '/').trimStart('/').split('/').filter { it.isNotBlank() && it != "." && it != ".." }
                .joinToString("/") { sanitizeSegment(it) }
    }
}
