package com.example.wiprober.engine.mapper

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import com.example.wiprober.JsonModel
import com.example.wiprober.MillisClock
import com.example.wiprober.SystemMillisClock
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import kotlin.math.max
import kotlin.math.roundToInt

/** Spatial + RF anchor recorded with a site photo or text note pin. */
data class PhotoPinAnchor(
    val localX: Double,
    val localY: Double,
    val lat: Double? = null,
    val lon: Double? = null,
    val currentBssid: String? = null,
    val rssi: Int? = null
)

/** Persisted geotagged photo or text note pin linked to a project/floor. */
@JsonModel
data class SitePhotoPin(
    val id: String,
    val projectId: String,
    val floorId: String? = null,
    val photoPath: String? = null,
    val photoSizeBytes: Long = 0L,
    val widthPx: Int = 0,
    val heightPx: Int = 0,
    val note: String = "",
    val localX: Double,
    val localY: Double,
    val lat: Double? = null,
    val lon: Double? = null,
    val currentBssid: String? = null,
    val rssi: Int? = null,
    val createdAtMs: Long
)

/** Pure JVM-testable sizing and safe-path helpers for [PhotoPinManager]. */
object PhotoScaleMath {
    fun computeSampleSize(srcW: Int, srcH: Int, maxDim: Int = PhotoPinManager.MAX_DIMENSION_PX): Int {
        if (srcW <= 0 || srcH <= 0 || maxDim <= 0) return 1
        var sample = 1
        var w = srcW
        var h = srcH
        while (max(w, h) / 2 >= maxDim) {
            w /= 2
            h /= 2
            sample *= 2
        }
        return sample
    }

    fun computeTargetSize(srcW: Int, srcH: Int, maxDim: Int = PhotoPinManager.MAX_DIMENSION_PX): Pair<Int, Int> {
        if (srcW <= 0 || srcH <= 0) return 1 to 1
        val largest = max(srcW, srcH)
        if (largest <= maxDim) return srcW to srcH
        val scale = maxDim.toDouble() / largest.toDouble()
        return max(1, (srcW * scale).roundToInt()) to max(1, (srcH * scale).roundToInt())
    }

    fun sanitizeSegment(raw: String): String {
        val cleaned = raw.trim().replace(Regex("[^A-Za-z0-9._-]"), "_").trim('_')
        return cleaned.ifEmpty { "default" }.take(64)
    }
}

/**
 * 1-tap geotagged site photo & text note manager.
 * Compresses photos off MainThread on [ioDispatcher] to WebP (`<= 1280px`, q78, strictly `< 150 KB`)
 * and stores them atomically alongside `pins.json` under `<rootDir>/<projectId>/photo_pins/`.
 */
class PhotoPinManager(
    private val appContext: Context,
    private val rootDir: File = File(appContext.filesDir, "site_projects"),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clock: MillisClock = SystemMillisClock
) {
    private val indexMutex = Mutex()
    private val gson: Gson = GsonBuilder().create()
    private val listType = object : TypeToken<List<SitePhotoPin>>() {}.type

    suspend fun capturePhotoPin(
        projectId: String,
        sourceBytes: ByteArray,
        anchor: PhotoPinAnchor,
        note: String = "",
        floorId: String? = null
    ): Result<SitePhotoPin> = withContext(ioDispatcher) {
        runCatching {
            require(sourceBytes.isNotEmpty()) { "Empty photo bytes" }
            require(sourceBytes.size <= MAX_SOURCE_BYTES) { "Source photo exceeds 25 MB limit" }
            val (encoded, w, h) = compressBytesToWebp(sourceBytes)
            persistPin(projectId, floorId, encoded, w, h, anchor, note)
        }
    }

    suspend fun capturePhotoPin(
        projectId: String,
        sourceUri: Uri,
        anchor: PhotoPinAnchor,
        note: String = "",
        floorId: String? = null
    ): Result<SitePhotoPin> = withContext(ioDispatcher) {
        runCatching {
            val bytes = readBoundedUriBytes(sourceUri)
            val (encoded, w, h) = compressBytesToWebp(bytes)
            persistPin(projectId, floorId, encoded, w, h, anchor, note)
        }
    }

    suspend fun capturePhotoPin(
        projectId: String,
        bitmap: Bitmap,
        anchor: PhotoPinAnchor,
        note: String = "",
        floorId: String? = null
    ): Result<SitePhotoPin> = withContext(ioDispatcher) {
        runCatching {
            val (encoded, w, h) = compressBitmapToWebp(bitmap, recycleInput = false)
            persistPin(projectId, floorId, encoded, w, h, anchor, note)
        }
    }

    suspend fun addTextNotePin(
        projectId: String,
        anchor: PhotoPinAnchor,
        note: String,
        floorId: String? = null
    ): Result<SitePhotoPin> = withContext(ioDispatcher) {
        runCatching {
            require(note.isNotBlank()) { "Note text cannot be blank" }
            persistPin(projectId, floorId, null, 0, 0, anchor, note)
        }
    }

    suspend fun listPins(projectId: String, floorId: String? = null): List<SitePhotoPin> =
        withContext(ioDispatcher) {
            indexMutex.withLock {
                val all = readIndexLocked(pinsDir(projectId))
                if (floorId == null) all else all.filter { it.floorId == floorId }
            }
        }

    suspend fun deletePin(projectId: String, pinId: String): Boolean = withContext(ioDispatcher) {
        indexMutex.withLock {
            val dir = pinsDir(projectId)
            val current = readIndexLocked(dir)
            val target = current.firstOrNull { it.id == pinId } ?: return@withLock false
            target.photoPath?.let { path -> runCatching { File(path).delete() } }
            writeIndexLocked(dir, current.filterNot { it.id == pinId })
            true
        }
    }

    private suspend fun persistPin(
        projectId: String,
        floorId: String?,
        webpBytes: ByteArray?,
        widthPx: Int,
        heightPx: Int,
        anchor: PhotoPinAnchor,
        note: String
    ): SitePhotoPin {
        require(anchor.localX.isFinite() && anchor.localY.isFinite()) { "Anchor coordinates must be finite" }
        val safeProject = PhotoScaleMath.sanitizeSegment(projectId)
        val dir = pinsDir(safeProject).apply { mkdirs() }
        val pinId = UUID.randomUUID().toString()
        val photoFile = if (webpBytes != null) {
            File(dir, "$pinId.webp").also { writeAtomic(it, webpBytes) }
        } else null
        val pin = SitePhotoPin(
            id = pinId,
            projectId = safeProject,
            floorId = floorId?.trim()?.takeIf { it.isNotEmpty() }?.take(64),
            photoPath = photoFile?.absolutePath,
            photoSizeBytes = webpBytes?.size?.toLong() ?: 0L,
            widthPx = widthPx,
            heightPx = heightPx,
            note = note.trim().take(1_000),
            localX = anchor.localX,
            localY = anchor.localY,
            lat = anchor.lat?.takeIf { it.isFinite() },
            lon = anchor.lon?.takeIf { it.isFinite() },
            currentBssid = anchor.currentBssid?.trim()?.takeIf { it.isNotEmpty() }?.take(32),
            rssi = anchor.rssi,
            createdAtMs = clock.now()
        )
        indexMutex.withLock {
            val updated = readIndexLocked(dir) + pin
            writeIndexLocked(dir, updated)
        }
        return pin
    }

    private fun compressBytesToWebp(sourceBytes: ByteArray): Triple<ByteArray, Int, Int> {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(sourceBytes, 0, sourceBytes.size, bounds)
        require(bounds.outWidth > 0 && bounds.outHeight > 0) { "Invalid image dimensions" }
        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = PhotoScaleMath.computeSampleSize(bounds.outWidth, bounds.outHeight, MAX_DIMENSION_PX)
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = BitmapFactory.decodeByteArray(sourceBytes, 0, sourceBytes.size, decodeOpts)
            ?: throw IOException("Unable to decode image bytes")
        val rotated = applyExifRotation(decoded, readExifDegrees(sourceBytes))
        return compressBitmapToWebp(rotated, recycleInput = true)
    }

    private fun compressBitmapToWebp(input: Bitmap, recycleInput: Boolean): Triple<ByteArray, Int, Int> {
        val (tw, th) = PhotoScaleMath.computeTargetSize(input.width, input.height, MAX_DIMENSION_PX)
        var working = if (tw != input.width || th != input.height) {
            Bitmap.createScaledBitmap(input, tw, th, true).also {
                if (recycleInput && it !== input) input.recycle()
            }
        } else input
        var shouldRecycleWorking = recycleInput || working !== input
        val baos = ByteArrayOutputStream(64 * 1024)
        var quality = DEFAULT_WEBP_QUALITY
        var bytes: ByteArray
        try {
            while (true) {
                baos.reset()
                working.compress(Bitmap.CompressFormat.WEBP_LOSSY, quality, baos)
                bytes = baos.toByteArray()
                if (bytes.size < MAX_PHOTO_BYTES) return Triple(bytes, working.width, working.height)
                if (quality > MIN_WEBP_QUALITY) {
                    quality = (quality - 10).coerceAtLeast(MIN_WEBP_QUALITY)
                    continue
                }
                val nw = max(1, (working.width * 0.8f).roundToInt())
                val nh = max(1, (working.height * 0.8f).roundToInt())
                if (nw <= 320 && nh <= 320) return Triple(bytes, working.width, working.height)
                val next = Bitmap.createScaledBitmap(working, nw, nh, true)
                if (shouldRecycleWorking && next !== working) working.recycle()
                working = next
                shouldRecycleWorking = true
                quality = 68
            }
        } finally {
            if (shouldRecycleWorking && !working.isRecycled) working.recycle()
        }
    }

    private fun readExifDegrees(bytes: ByteArray): Int = runCatching {
        val exif = ExifInterface(ByteArrayInputStream(bytes))
        when (exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90
            ExifInterface.ORIENTATION_ROTATE_180 -> 180
            ExifInterface.ORIENTATION_ROTATE_270 -> 270
            else -> 0
        }
    }.getOrDefault(0)

    private fun applyExifRotation(src: Bitmap, degrees: Int): Bitmap {
        if (degrees == 0) return src
        val matrix = Matrix().apply { postRotate(degrees.toFloat()) }
        val rotated = Bitmap.createBitmap(src, 0, 0, src.width, src.height, matrix, true)
        if (rotated !== src) src.recycle()
        return rotated
    }

    private fun readBoundedUriBytes(uri: Uri): ByteArray {
        val stream = appContext.contentResolver.openInputStream(uri)
            ?: throw IOException("Unable to open URI stream")
        stream.use { input ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            var total = 0
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                total += read
                require(total <= MAX_SOURCE_BYTES) { "Source photo exceeds 25 MB limit" }
                out.write(buf, 0, read)
            }
            return out.toByteArray()
        }
    }

    private fun pinsDir(projectId: String): File =
        File(File(rootDir, PhotoScaleMath.sanitizeSegment(projectId)), "photo_pins")

    private fun readIndexLocked(dir: File): List<SitePhotoPin> {
        val index = File(dir, INDEX_FILE)
        if (!index.isFile) return emptyList()
        return runCatching {
            val text = index.readText(StandardCharsets.UTF_8)
            gson.fromJson<List<SitePhotoPin>>(text, listType) ?: emptyList()
        }.getOrDefault(emptyList())
    }

    private fun writeIndexLocked(dir: File, pins: List<SitePhotoPin>) {
        dir.mkdirs()
        writeAtomic(File(dir, INDEX_FILE), gson.toJson(pins).toByteArray(StandardCharsets.UTF_8))
    }

    private fun writeAtomic(target: File, data: ByteArray) {
        val tmp = File(target.parentFile, "${target.name}.tmp")
        tmp.writeBytes(data)
        try {
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    companion object {
        const val MAX_DIMENSION_PX = 1280
        const val DEFAULT_WEBP_QUALITY = 78
        const val MIN_WEBP_QUALITY = 38
        const val MAX_PHOTO_BYTES = 150_000
        const val MAX_SOURCE_BYTES = 25 * 1024 * 1024
        private const val INDEX_FILE = "pins.json"
    }
}
