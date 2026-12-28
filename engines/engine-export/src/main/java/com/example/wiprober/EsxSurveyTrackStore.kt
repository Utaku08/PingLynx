package com.example.wiprober

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import com.example.wiprober.engine.mapper.PhotoPinAnchor
import com.example.wiprober.engine.mapper.PhotoPinManager
import com.example.wiprober.engine.mapper.SitePhotoPin
import com.google.gson.Gson
import java.io.File

/**
 * Owns survey measurement persistence, bounded survey validation, note media copying,
 * orphan-media pruning, binary track serialization bridges, and photo pin bindings.
 */
class EsxSurveyTrackStore(
    private val context: Context,
    private val gson: Gson,
    private val newId: () -> String
) {
    fun readFloor(projectDirectory: File, floor: FloorManifest): LocalSurveyFloor {
        val surveyFile = EsxWorkspaceSupport.resolveProjectFile(projectDirectory, floor.surveyRelativePath)
        require(surveyFile.isFile && surveyFile.length() <= EsxWorkspaceSupport.MAX_SURVEY_JSON_BYTES) {
            "Project survey data is missing or too large"
        }
        val survey = validateSurvey(
            projectDirectory,
            gson.readJson(
                surveyFile,
                StoredSurvey::class.java,
                EsxWorkspaceSupport.MAX_SURVEY_JSON_BYTES,
                "Project survey data is missing or too large"
            )
        )
        val mapFile = EsxWorkspaceSupport.resolveProjectFile(projectDirectory, floor.mapRelativePath)
        require(mapFile.isFile) { "Project map is missing" }
        val loaded = LocalSurveyFloor(
            id = floor.id,
            name = floor.name,
            mapFile = mapFile,
            mapInfo = MapInfo(
                floor.mapFileName,
                floor.mapWidth,
                floor.mapHeight,
                FloorPlanImage.orientation(mapFile)
            ),
            metersPerUnit = survey.metersPerUnit,
            scanPoints = survey.scanPoints,
            continuousScanSessions = survey.continuousScanSessions,
            notes = survey.notes.map { note -> note.toAppNote(projectDirectory) }
        )
        return if (survey.originalPixelCoordinates) loaded
        else loaded.restoreOriginalPixels(floor.sourceMetersPerUnit)
    }

    fun saveFloorSurvey(
        projectDirectory: File,
        floor: FloorManifest,
        snapshot: ProjectSnapshot
    ) {
        val storedNotes = snapshot.notes.map { note ->
            StoredNote(
                id = note.id,
                text = note.text,
                photoRelativePath = persistNotePhoto(projectDirectory, floor.id, note),
                photoWidth = note.photoWidth,
                photoHeight = note.photoHeight,
                photoId = note.photoId,
                x = note.x,
                y = note.y,
                pictureNoteId = note.pictureNoteId,
                photoFormat = note.photoFormat,
                importedFromEsx = note.importedFromEsx
            )
        }
        val storedSurvey = validateSurvey(
            projectDirectory,
            StoredSurvey(
                originalPixelCoordinates = true,
                metersPerUnit = snapshot.metersPerUnit,
                scanPoints = snapshot.scanPoints,
                continuousScanSessions = snapshot.continuousScanSessions,
                notes = storedNotes
            )
        )
        EsxWorkspaceSupport.writeJsonAtomically(
            gson,
            EsxWorkspaceSupport.resolveProjectFile(projectDirectory, floor.surveyRelativePath),
            storedSurvey,
            newId
        )
        pruneUnreferencedFloorMedia(projectDirectory, floor.id, storedNotes)
    }

    fun validateSurvey(projectDirectory: File, survey: StoredSurvey): StoredSurvey {
        require(survey.scanPoints.size <= EsxWorkspaceSupport.MAX_SCAN_POINTS) {
            "Project contains too many Stop-and-Go points"
        }
        require(survey.continuousScanSessions.size <= EsxWorkspaceSupport.MAX_CONTINUOUS_SESSIONS) {
            "Project contains too many Continuous sessions"
        }
        require(survey.notes.size <= EsxWorkspaceSupport.MAX_NOTES) {
            "Project contains too many notes"
        }
        val waypointCount = survey.continuousScanSessions.sumOf { it.waypoints.size.toLong() }
        val scanResultCount = survey.continuousScanSessions.sumOf { it.scanResults.size.toLong() }
        val networkCount = survey.scanPoints.sumOf { it.wifiNetworks.size.toLong() } +
            survey.continuousScanSessions.sumOf { session ->
                session.scanResults.sumOf { it.wifiNetworks.size.toLong() }
            }
        require(waypointCount <= EsxWorkspaceSupport.MAX_ROUTE_POINTS) {
            "Project contains too many route points"
        }
        require(scanResultCount <= EsxWorkspaceSupport.MAX_SCAN_RESULTS) {
            "Project contains too many scan results"
        }
        require(networkCount <= EsxWorkspaceSupport.MAX_NETWORK_OBSERVATIONS) {
            "Project contains too many Wi-Fi observations"
        }
        survey.notes.mapNotNull(StoredNote::photoRelativePath).forEach { relativePath ->
            val photo = EsxWorkspaceSupport.resolveProjectFile(projectDirectory, relativePath)
            require(photo.isFile && photo.length() in 1..EsxWorkspaceSupport.MAX_PHOTO_BYTES) {
                "A note photo is missing or too large"
            }
        }
        return survey
    }

    fun serializeBinaryTrack(measurements: List<BinaryDataSerializer.MeasurementEntry>): ByteArray =
        BinaryDataSerializer.serialize(measurements)

    internal fun readBinaryTrack(bytes: ByteArray): List<BinaryTrackReader.Value> =
        BinaryTrackReader.readStrict(bytes)

    suspend fun bindPhotoPin(
        photoPinManager: PhotoPinManager,
        projectId: String,
        floorId: String?,
        sourceUri: Uri?,
        anchor: PhotoPinAnchor,
        note: String
    ): Result<SitePhotoPin> = if (sourceUri != null) {
        photoPinManager.capturePhotoPin(projectId, sourceUri, anchor, note, floorId)
    } else {
        photoPinManager.addTextNotePin(projectId, anchor, note, floorId)
    }

    suspend fun listPhotoPins(
        photoPinManager: PhotoPinManager,
        projectId: String,
        floorId: String? = null
    ): List<SitePhotoPin> = photoPinManager.listPins(projectId, floorId)

    private fun persistNotePhoto(projectDirectory: File, floorId: String, note: AppNote): String? {
        val uri = note.photoUri?.let(Uri::parse) ?: return null
        if (uri.scheme == ContentResolver.SCHEME_FILE) {
            val localFile = uri.path?.let(::File)
            if (localFile != null && localFile.isFile && EsxWorkspaceSupport.isInside(projectDirectory, localFile)) {
                return localFile.relativeTo(projectDirectory).path
            }
        }
        val photoId = note.photoId ?: return null
        val mediaDirectory = File(
            projectDirectory,
            "${EsxWorkspaceSupport.FLOORS_DIRECTORY}/$floorId/${EsxWorkspaceSupport.MEDIA_DIRECTORY}"
        ).apply { mkdirs() }
        val destination = File(mediaDirectory, "image-$photoId")
        if (!destination.isFile) {
            val input = requireNotNull(context.contentResolver.openInputStream(uri)) {
                "Cannot read a note photo"
            }
            input.use {
                BoundedIo.copyToFile(it, destination, EsxWorkspaceSupport.MAX_PHOTO_BYTES, "A note photo is too large")
            }
        }
        return destination.relativeTo(projectDirectory).path
    }

    private fun pruneUnreferencedFloorMedia(
        projectDirectory: File,
        floorId: String,
        notes: List<StoredNote>
    ) {
        val mediaDirectory = File(
            projectDirectory,
            "${EsxWorkspaceSupport.FLOORS_DIRECTORY}/$floorId/${EsxWorkspaceSupport.MEDIA_DIRECTORY}"
        )
        if (!mediaDirectory.isDirectory) return
        val referencedFiles = notes.mapNotNull(StoredNote::photoRelativePath)
            .map { EsxWorkspaceSupport.resolveProjectFile(projectDirectory, it).canonicalFile }
            .toSet()
        mediaDirectory.listFiles().orEmpty()
            .filter(File::isFile)
            .filterNot { it.canonicalFile in referencedFiles }
            .forEach(File::delete)
        if (mediaDirectory.listFiles().isNullOrEmpty()) mediaDirectory.delete()
    }

    private fun StoredNote.toAppNote(projectDirectory: File) = AppNote(
        id = id,
        text = text,
        photoUri = photoRelativePath?.let {
            Uri.fromFile(EsxWorkspaceSupport.resolveProjectFile(projectDirectory, it)).toString()
        },
        photoWidth = photoWidth,
        photoHeight = photoHeight,
        photoId = photoId,
        x = x,
        y = y,
        pictureNoteId = pictureNoteId,
        photoFormat = photoFormat,
        importedFromEsx = importedFromEsx
    )
}
