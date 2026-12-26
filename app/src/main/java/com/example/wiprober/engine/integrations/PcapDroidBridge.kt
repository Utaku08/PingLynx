package com.example.wiprober.engine.integrations

import android.app.Activity
import android.content.ClipData
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import com.example.wiprober.core.dispatchers.DefaultDispatcherProvider
import com.example.wiprober.core.dispatchers.DispatcherProvider
import java.io.IOException
import kotlinx.coroutines.withContext

/**
 * Availability state for the external PCAPdroid app (`com.emanuelef.remote_capture`).
 * Note: When wiring UI on Android 11+, add `<queries><package android:name="com.emanuelef.remote_capture" /></queries>`
 * to `AndroidManifest.xml` so PackageManager visibility works without `QUERY_ALL_PACKAGES`.
 */
sealed interface PcapDroidAvailability {
    data class Installed(val versionName: String, val versionCode: Long) : PcapDroidAvailability
    data class NotInstalled(val packageName: String, val fdroidUrl: String) : PcapDroidAvailability
}

/** Configuration for a PCAPdroid capture session. [toString] redacts [apiKey] to prevent log leakage. */
data class PcapCaptureConfig(
    val pcapFileName: String,
    val targetAppPackage: String? = null,
    val safOutputUri: Uri? = null,
    val tlsDecryption: Boolean = false,
    val captureInterface: String? = null,
    val apiKey: String? = null
) {
    override fun toString(): String =
        "PcapCaptureConfig(pcapFileName='$pcapFileName', targetAppPackage=$targetAppPackage, " +
            "hasSafOutputUri=${safOutputUri != null}, tlsDecryption=$tlsDecryption, " +
            "captureInterface=$captureInterface, apiKey=${if (apiKey.isNullOrEmpty()) "none" else "***REDACTED***"})"
}

sealed interface PcapIntentResult {
    data class Ready(val intent: Intent, val targetPcapName: String) : PcapIntentResult
    data class AppNotInstalled(val message: String, val fdroidUrl: String) : PcapIntentResult
    data class InvalidConfig(val reason: String) : PcapIntentResult
}

data class PcapCaptureStatus(
    val ok: Boolean,
    val running: Boolean,
    val pcapUri: Uri?,
    val bytesSent: Long,
    val bytesReceived: Long,
    val packetsSent: Long,
    val packetsReceived: Long,
    val message: String = ""
)

sealed interface PcapSafLinkResult {
    data class Linked(val destinationUri: Uri, val fileName: String, val sizeBytes: Long, val format: String) : PcapSafLinkResult
    data class InvalidPcap(val reason: String) : PcapSafLinkResult
    data class SafError(val reason: String) : PcapSafLinkResult
}

/** Pure JVM-testable validators for filenames, package filters, and PCAP/PCAPNG magic headers. */
object PcapDroidValidation {
    private const val MAX_FILENAME_LEN = 96
    private val FILENAME_CHARS = Regex("^[A-Za-z0-9._-]+$")
    private val PACKAGE_REGEX = Regex("^[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z][a-zA-Z0-9_]*)+$")
    private val IFACE_REGEX = Regex("^[a-zA-Z0-9._-]{1,32}$")

    fun sanitizePcapFileName(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || ".." in trimmed || '/' in trimmed || '\\' in trimmed) return null
        if (!FILENAME_CHARS.matches(trimmed)) return null
        val lower = trimmed.lowercase()
        val withExt = if (lower.endsWith(".pcap") || lower.endsWith(".pcapng")) trimmed else "$trimmed.pcap"
        return withExt.takeIf { it.length <= MAX_FILENAME_LEN }
    }

    fun isValidPackageFilter(pkg: String): Boolean = PACKAGE_REGEX.matches(pkg.trim())
    fun isValidInterfaceName(iface: String): Boolean = IFACE_REGEX.matches(iface.trim())

    /** Verifies 4-byte PCAP (BE/LE, us/ns) or PCAPNG Section Header Block magic bytes. */
    fun detectPcapMagicFormat(header: ByteArray, length: Int): String? {
        if (minOf(length, header.size) < 4) return null
        val b0 = header[0].toInt() and 0xFF
        val b1 = header[1].toInt() and 0xFF
        val b2 = header[2].toInt() and 0xFF
        val b3 = header[3].toInt() and 0xFF
        return when {
            (b0 == 0xA1 && b1 == 0xB2 && b2 == 0xC3 && b3 == 0xD4) ||
                (b0 == 0xD4 && b1 == 0xC3 && b2 == 0xB2 && b3 == 0xA1) -> "PCAP"
            (b0 == 0xA1 && b1 == 0xB2 && b2 == 0x3C && b3 == 0x4D) ||
                (b0 == 0x4D && b1 == 0x3C && b2 == 0xB2 && b3 == 0xA1) -> "PCAP-NS"
            b0 == 0x0A && b1 == 0x0D && b2 == 0x0D && b3 == 0x0A -> "PCAPNG"
            else -> null
        }
    }
}

/**
 * Pure Android Intent bridge for PCAPdroid (`com.emanuelef.remote_capture.CaptureService` / `CaptureCtrl`).
 * ZERO GPL code copied; communicates strictly via explicit Android Intents and SAF `content://` URIs.
 */
class PcapDroidBridge(
    private val dispatchers: DispatcherProvider = DefaultDispatcherProvider
) {
    fun checkAvailability(context: Context): PcapDroidAvailability {
        val pm = context.packageManager
        val info = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(PCAPDROID_PACKAGE, PackageManager.PackageInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(PCAPDROID_PACKAGE, 0)
            }
        } catch (_: PackageManager.NameNotFoundException) {
            return PcapDroidAvailability.NotInstalled(PCAPDROID_PACKAGE, FDROID_URL)
        }
        val probeIntent = Intent().setComponent(ComponentName(PCAPDROID_PACKAGE, CAPTURE_CTRL_ACTIVITY))
        val resolved = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.resolveActivity(probeIntent, PackageManager.ResolveInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            pm.resolveActivity(probeIntent, 0)
        }
        if (resolved == null) return PcapDroidAvailability.NotInstalled(PCAPDROID_PACKAGE, FDROID_URL)
        val versionCode = info.longVersionCode
        return PcapDroidAvailability.Installed(info.versionName.orEmpty(), versionCode)
    }

    fun prepareStartCaptureIntent(context: Context, config: PcapCaptureConfig): PcapIntentResult {
        if (checkAvailability(context) is PcapDroidAvailability.NotInstalled) {
            return PcapIntentResult.AppNotInstalled("PCAPdroid ($PCAPDROID_PACKAGE) is not installed", FDROID_URL)
        }
        val safeName = PcapDroidValidation.sanitizePcapFileName(config.pcapFileName)
            ?: return PcapIntentResult.InvalidConfig("Invalid PCAP file name")
        val targetPkg = config.targetAppPackage?.trim()?.takeIf { it.isNotEmpty() }
        if (targetPkg != null && !PcapDroidValidation.isValidPackageFilter(targetPkg)) {
            return PcapIntentResult.InvalidConfig("Invalid target package filter")
        }
        val iface = config.captureInterface?.trim()?.takeIf { it.isNotEmpty() }
        if (iface != null && !PcapDroidValidation.isValidInterfaceName(iface)) {
            return PcapIntentResult.InvalidConfig("Invalid capture interface name")
        }
        val outputUri = config.safOutputUri
        if (outputUri != null && !outputUri.scheme.equals("content", ignoreCase = true)) {
            return PcapIntentResult.InvalidConfig("PCAP output URI must use SAF content:// scheme")
        }

        val intent = Intent().apply {
            component = ComponentName(PCAPDROID_PACKAGE, CAPTURE_CTRL_ACTIVITY)
            putExtra(EXTRA_ACTION, ACTION_START)
            putExtra(EXTRA_PCAP_DUMP_MODE, DUMP_MODE_PCAP_FILE)
            putExtra(EXTRA_PCAP_NAME, safeName)
            if (outputUri != null) {
                putExtra(EXTRA_PCAP_URI, outputUri.toString())
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                clipData = ClipData.newRawUri(safeName, outputUri)
            }
            if (targetPkg != null) putExtra(EXTRA_APP_FILTER, targetPkg)
            if (config.tlsDecryption) putExtra(EXTRA_TLS_DECRYPTION, true)
            if (iface != null) putExtra(EXTRA_CAPTURE_INTERFACE, iface)
            if (!config.apiKey.isNullOrEmpty()) putExtra(EXTRA_API_KEY, config.apiKey)
        }
        return PcapIntentResult.Ready(intent, safeName)
    }

    fun prepareStopCaptureIntent(context: Context, apiKey: String? = null): PcapIntentResult {
        if (checkAvailability(context) is PcapDroidAvailability.NotInstalled) {
            return PcapIntentResult.AppNotInstalled("PCAPdroid ($PCAPDROID_PACKAGE) is not installed", FDROID_URL)
        }
        val intent = Intent().apply {
            component = ComponentName(PCAPDROID_PACKAGE, CAPTURE_CTRL_ACTIVITY)
            putExtra(EXTRA_ACTION, ACTION_STOP)
            if (!apiKey.isNullOrEmpty()) putExtra(EXTRA_API_KEY, apiKey)
        }
        return PcapIntentResult.Ready(intent, "")
    }

    fun prepareStatusIntent(context: Context): PcapIntentResult {
        if (checkAvailability(context) is PcapDroidAvailability.NotInstalled) {
            return PcapIntentResult.AppNotInstalled("PCAPdroid ($PCAPDROID_PACKAGE) is not installed", FDROID_URL)
        }
        val intent = Intent().apply {
            component = ComponentName(PCAPDROID_PACKAGE, CAPTURE_CTRL_ACTIVITY)
            putExtra(EXTRA_ACTION, ACTION_GET_STATUS)
        }
        return PcapIntentResult.Ready(intent, "")
    }

    fun parseActivityResult(resultCode: Int, data: Intent?): PcapCaptureStatus {
        val ok = resultCode == Activity.RESULT_OK
        if (data == null) {
            return PcapCaptureStatus(ok, false, null, 0L, 0L, 0L, 0L, if (ok) "OK" else "Cancelled")
        }
        val rawUri = data.getStringExtra(EXTRA_PCAP_URI)?.takeIf { it.isNotBlank() }
        val safeUri = rawUri?.let { runCatching { Uri.parse(it) }.getOrNull() }
            ?.takeIf { it.scheme.equals("content", ignoreCase = true) }
        return PcapCaptureStatus(
            ok = ok,
            running = data.getBooleanExtra("running", false),
            pcapUri = safeUri,
            bytesSent = data.getLongExtra("bytes_sent", 0L).coerceAtLeast(0L),
            bytesReceived = data.getLongExtra("bytes_rcvd", 0L).coerceAtLeast(0L),
            packetsSent = data.getLongExtra("pkts_sent", 0L).coerceAtLeast(0L),
            packetsReceived = data.getLongExtra("pkts_rcvd", 0L).coerceAtLeast(0L),
            message = data.getStringExtra("error")?.take(160).orEmpty().ifEmpty { if (ok) "OK" else "Capture request rejected" }
        )
    }

    /** Creates an empty `.pcap` SAF document inside `<bundleName>` under [safTreeUri] for PCAPdroid to write into. */
    suspend fun createSafPcapSlot(
        context: Context, safTreeUri: Uri, bundleName: String, pcapFileName: String
    ): Uri? = withContext(dispatchers.io) {
        val safeName = PcapDroidValidation.sanitizePcapFileName(pcapFileName) ?: return@withContext null
        val safeBundle = bundleName.trim().filter { it.isLetterOrDigit() || it in "-_." }.take(64).ifEmpty { return@withContext null }
        runCatching {
            val resolver = context.contentResolver
            val rootDocId = DocumentsContract.getTreeDocumentId(safTreeUri)
            val rootUri = DocumentsContract.buildDocumentUriUsingTree(safTreeUri, rootDocId)
            val bundleUri = findOrCreateDirectory(context, safTreeUri, rootUri, safeBundle) ?: return@runCatching null
            DocumentsContract.createDocument(resolver, bundleUri, PCAP_MIME_TYPE, safeName)
        }.getOrNull()
    }

    /** Streams and validates a completed PCAP/PCAPNG file into the target SAF export bundle (`<= 256 MiB`). */
    suspend fun linkPcapToSafBundle(
        context: Context, sourcePcapUri: Uri, safTreeUri: Uri, bundleName: String, targetFileName: String
    ): PcapSafLinkResult = withContext(dispatchers.io) {
        if (!sourcePcapUri.scheme.equals("content", ignoreCase = true) ||
            !safTreeUri.scheme.equals("content", ignoreCase = true)
        ) {
            return@withContext PcapSafLinkResult.SafError("Both source and destination URIs must use content://")
        }
        val safeName = PcapDroidValidation.sanitizePcapFileName(targetFileName)
            ?: return@withContext PcapSafLinkResult.InvalidPcap("Invalid target PCAP filename")
        val resolver = context.contentResolver
        try {
            resolver.openInputStream(sourcePcapUri)?.use { input ->
                val header = ByteArray(4)
                val headerRead = input.read(header)
                val format = PcapDroidValidation.detectPcapMagicFormat(header, headerRead)
                    ?: return@withContext PcapSafLinkResult.InvalidPcap("Unrecognized PCAP/PCAPNG magic header")
                val destUri = createSafPcapSlot(context, safTreeUri, bundleName, safeName)
                    ?: return@withContext PcapSafLinkResult.SafError("Unable to create SAF document in bundle")
                var total = 0L
                resolver.openOutputStream(destUri, "w")?.use { output ->
                    output.write(header, 0, headerRead); total += headerRead
                    val buf = ByteArray(8192)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        total += n
                        if (total > MAX_PCAP_LINK_BYTES) {
                            runCatching { DocumentsContract.deleteDocument(resolver, destUri) }
                            return@withContext PcapSafLinkResult.InvalidPcap("PCAP exceeds 256 MiB safety limit")
                        }
                        output.write(buf, 0, n)
                    }
                    output.flush()
                } ?: return@withContext PcapSafLinkResult.SafError("Unable to open destination SAF stream")
                PcapSafLinkResult.Linked(destUri, safeName, total, format)
            } ?: PcapSafLinkResult.SafError("Unable to open source PCAP stream")
        } catch (e: IOException) {
            PcapSafLinkResult.SafError(e.message ?: "SAF copy failed")
        } catch (_: SecurityException) {
            PcapSafLinkResult.SafError("SAF URI permission denied")
        }
    }

    private fun findOrCreateDirectory(context: Context, treeUri: Uri, parentUri: Uri, dirName: String): Uri? {
        val resolver = context.contentResolver
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, DocumentsContract.getDocumentId(parentUri))
        val projection = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE)
        resolver.query(childrenUri, projection, null, null, null)?.use { c ->
            while (c.moveToNext()) {
                val id = c.getString(0); val name = c.getString(1); val mime = c.getString(2)
                if (name == dirName && mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                    return DocumentsContract.buildDocumentUriUsingTree(treeUri, id)
                }
            }
        }
        return DocumentsContract.createDocument(resolver, parentUri, DocumentsContract.Document.MIME_TYPE_DIR, dirName)
    }

    companion object {
        const val PCAPDROID_PACKAGE = "com.emanuelef.remote_capture"
        const val CAPTURE_CTRL_ACTIVITY = "com.emanuelef.remote_capture.activities.CaptureCtrl"
        const val CAPTURE_SERVICE_CLASS = "com.emanuelef.remote_capture.CaptureService"
        const val FDROID_URL = "https://f-droid.org/packages/com.emanuelef.remote_capture/"
        const val PCAP_MIME_TYPE = "application/vnd.tcpdump.pcap"
        const val MAX_PCAP_LINK_BYTES = 256L * 1024L * 1024L

        private const val EXTRA_ACTION = "action"
        private const val ACTION_START = "start"
        private const val ACTION_STOP = "stop"
        private const val ACTION_GET_STATUS = "get_status"
        private const val EXTRA_PCAP_DUMP_MODE = "pcap_dump_mode"
        private const val DUMP_MODE_PCAP_FILE = "pcap_file"
        private const val EXTRA_PCAP_NAME = "pcap_name"
        private const val EXTRA_PCAP_URI = "pcap_uri"
        private const val EXTRA_APP_FILTER = "app_filter"
        private const val EXTRA_TLS_DECRYPTION = "tls_decryption"
        private const val EXTRA_CAPTURE_INTERFACE = "capture_interface"
        private const val EXTRA_API_KEY = "api_key"
    }
}
