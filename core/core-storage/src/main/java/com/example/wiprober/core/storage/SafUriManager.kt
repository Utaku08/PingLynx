package com.example.wiprober.core.storage

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import com.example.wiprober.core.diagnostics.CrashAndLogManager
import com.example.wiprober.core.result.AppResult
import com.example.wiprober.core.result.ErrorCode
import com.example.wiprober.core.result.runSafe
import java.io.File
import java.io.OutputStream

/**
 * Storage Access Framework (SAF) persistable URI helper with zero `!!` and safe fallback
 * to app-owned `Documents/PingLynx/` when no tree URI is configured.
 */
object SafUriManager {
    private const val TAG = "SafUriManager"
    private const val DEFAULT_DIR_NAME = "PingLynx"
    private const val PERSIST_FLAGS =
        Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
    private val UNSAFE_SEGMENT = Regex("[^A-Za-z0-9._-]+")

    fun buildOpenDocumentTreeIntent(initialUri: Uri? = null): Intent =
        Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(PERSIST_FLAGS or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
            if (initialUri != null) putExtra(DocumentsContract.EXTRA_INITIAL_URI, initialUri)
        }

    fun persistTreePermission(context: Context, treeUri: Uri): AppResult<Uri> = try {
        context.applicationContext.contentResolver.takePersistableUriPermission(treeUri, PERSIST_FLAGS)
        AppResult.Success(treeUri)
    } catch (security: SecurityException) {
        CrashAndLogManager.w(TAG, "Failed to persist SAF tree permission", security)
        AppResult.Failure(ErrorCode.SECURITY_EXCEPTION, security.message ?: "SAF permission denied", security)
    } catch (error: Throwable) {
        AppResult.Failure(ErrorCode.IO_FAILURE, error.message ?: "Unable to persist SAF URI", error)
    }

    fun releaseTreePermission(context: Context, treeUri: Uri): AppResult<Unit> =
        runSafe(ErrorCode.IO_FAILURE) {
            context.applicationContext.contentResolver.releasePersistableUriPermission(treeUri, PERSIST_FLAGS)
        }

    fun hasPersistedWriteAccess(context: Context, treeUriString: String?): Boolean {
        if (treeUriString.isNullOrBlank()) return false
        return runCatching {
            val target = Uri.parse(treeUriString)
            context.applicationContext.contentResolver.persistedUriPermissions.any { perm ->
                perm.uri == target && perm.isWritePermission
            }
        }.getOrDefault(false)
    }

    /** Creates (and optionally creates a sanitized subdirectory for) a SAF document URI. */
    fun createDocument(
        context: Context,
        treeUri: Uri,
        subDirName: String?,
        fileName: String,
        mimeType: String
    ): AppResult<Uri> = runSafe(ErrorCode.IO_FAILURE) {
        val resolver = context.applicationContext.contentResolver
        val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
        val rootDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootDocId)
        val parentUri = if (!subDirName.isNullOrBlank()) {
            val safeDir = sanitizeSegment(subDirName)
            DocumentsContract.createDocument(
                resolver,
                rootDocUri,
                DocumentsContract.Document.MIME_TYPE_DIR,
                safeDir
            ) ?: error("Unable to create SAF directory '$safeDir'")
        } else {
            rootDocUri
        }
        val safeName = sanitizeSegment(fileName).ifEmpty { "export.bin" }
        DocumentsContract.createDocument(resolver, parentUri, mimeType, safeName)
            ?: error("Unable to create SAF document '$safeName'")
    }

    /** Streams bytes into a SAF document URI on a caller-supplied background thread. */
    fun writeStream(
        context: Context,
        documentUri: Uri,
        writer: (OutputStream) -> Unit
    ): AppResult<Long> = runSafe(ErrorCode.IO_FAILURE) {
        val resolver = context.applicationContext.contentResolver
        val rawOut = resolver.openOutputStream(documentUri, "w")
            ?: error("Unable to open OutputStream for $documentUri")
        var totalBytes = 0L
        rawOut.use { delegate ->
            val counting = object : OutputStream() {
                override fun write(b: Int) {
                    delegate.write(b)
                    totalBytes++
                }
                override fun write(b: ByteArray, off: Int, len: Int) {
                    delegate.write(b, off, len)
                    totalBytes += len
                }
                override fun flush() = delegate.flush()
            }
            writer(counting)
            counting.flush()
        }
        totalBytes
    }

    /** App-owned fallback export directory (`Documents/PingLynx/`). */
    fun fallbackAppDocumentsDir(context: Context): File {
        val appContext = context.applicationContext
        val base = appContext.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS)
            ?: File(appContext.filesDir, "Documents")
        return File(base, DEFAULT_DIR_NAME)
    }

    private fun sanitizeSegment(raw: String): String =
        raw.replace(UNSAFE_SEGMENT, "_").replace("..", "_").trim('_', '.')
}
