package com.example.wiprober

import android.graphics.BitmapFactory
import com.google.gson.Gson
import java.io.File
import java.io.InputStream

/**
 * Owns floor-plan image staging, EXIF normalization, bounded image metadata decoding,
 * scale calibration policy checks, and ESX floor/image UUID allocation.
 */
class EsxFloorManager(
    private val gson: Gson,
    private val newId: () -> String,
    private val trackStore: EsxSurveyTrackStore
) {
    fun createEmptyFloorInWorkspace(
        workspace: File,
        floorId: String,
        floorName: String,
        displayName: String,
        mapInput: InputStream
    ): FloorManifest {
        val floorDirectory = File(workspace, "${EsxWorkspaceSupport.FLOORS_DIRECTORY}/$floorId").apply { mkdirs() }
        return createEmptyFloorInDirectory(
            floorDirectory = floorDirectory,
            floorId = floorId,
            floorName = floorName,
            displayName = displayName,
            mapInput = mapInput,
            relativeDirectory = "${EsxWorkspaceSupport.FLOORS_DIRECTORY}/$floorId"
        )
    }

    fun createEmptyFloorInDirectory(
        floorDirectory: File,
        floorId: String,
        floorName: String,
        displayName: String,
        mapInput: InputStream,
        relativeDirectory: String
    ): FloorManifest {
        val mapDirectory = File(floorDirectory, EsxWorkspaceSupport.MAP_DIRECTORY).apply { mkdirs() }
        val temporaryMap = File(mapDirectory, "floor-plan.upload")
        mapInput.use {
            BoundedIo.copyToFile(it, temporaryMap, EsxWorkspaceSupport.MAX_MAP_BYTES, "The floor plan is too large")
        }
        val original = readImageInfo(temporaryMap)
        val prepared = FloorPlanImage.normalizeUpload(temporaryMap, original.extension, original.width, original.height)
        require(prepared.length() in 1..EsxWorkspaceSupport.MAX_MAP_BYTES) { "The floor plan is too large" }
        val imageInfo = if (prepared == temporaryMap) original else readImageInfo(prepared)
        val mapFile = File(mapDirectory, "floor-plan.${imageInfo.extension}")
        EsxWorkspaceSupport.moveReplacing(prepared, mapFile)
        if (prepared != temporaryMap) check(temporaryMap.delete()) { "Cannot remove the staged image" }
        val surveyFile = File(floorDirectory, EsxWorkspaceSupport.SURVEY_FILE)
        EsxWorkspaceSupport.writeJsonAtomically(gson, surveyFile, StoredSurvey(originalPixelCoordinates = true), newId)
        val cleanDisplayName = EsxWorkspaceSupport.sanitizeDisplayName(displayName, "Floor plan.${imageInfo.extension}")
        return FloorManifest(
            id = floorId,
            name = floorName,
            mapFileName = ensureExtension(cleanDisplayName, imageInfo.extension),
            mapRelativePath = "$relativeDirectory/${EsxWorkspaceSupport.MAP_DIRECTORY}/${mapFile.name}",
            surveyRelativePath = "$relativeDirectory/${EsxWorkspaceSupport.SURVEY_FILE}",
            mapWidth = imageInfo.width,
            mapHeight = imageInfo.height,
            esxFloorPlanId = localEsxFloorPlanId(floorId),
            esxImageId = localEsxImageId(floorId)
        )
    }

    fun copyImportedFloor(
        workspace: File,
        floorId: String,
        imported: ImportedEsxProject
    ): FloorManifest {
        val floorDirectory = File(workspace, "${EsxWorkspaceSupport.FLOORS_DIRECTORY}/$floorId").apply { mkdirs() }
        val mapDirectory = File(floorDirectory, EsxWorkspaceSupport.MAP_DIRECTORY).apply { mkdirs() }
        val temporaryMap = File(mapDirectory, "floor-plan.import")
        imported.mapFile.inputStream().use {
            BoundedIo.copyToFile(it, temporaryMap, EsxWorkspaceSupport.MAX_MAP_BYTES, "The floor plan is too large")
        }
        val imageInfo = readImageInfo(temporaryMap)
        val mapFile = File(mapDirectory, "floor-plan.${imageInfo.extension}")
        EsxWorkspaceSupport.moveReplacing(temporaryMap, mapFile)

        val storedNotes = imported.notes.map { note ->
            val relativePhotoPath = note.photoFile?.let { photo ->
                val mediaDirectory = File(floorDirectory, EsxWorkspaceSupport.MEDIA_DIRECTORY).apply { mkdirs() }
                val target = File(mediaDirectory, "image-${note.photoId ?: note.id}")
                photo.inputStream().use {
                    BoundedIo.copyToFile(it, target, EsxWorkspaceSupport.MAX_PHOTO_BYTES, "A note photo is too large")
                }
                target.relativeTo(workspace).path
            }
            StoredNote(
                id = note.id,
                text = note.text,
                photoRelativePath = relativePhotoPath,
                photoWidth = note.photoWidth,
                photoHeight = note.photoHeight,
                photoId = note.photoId,
                x = note.x,
                y = note.y,
                pictureNoteId = note.pictureNoteId,
                photoFormat = note.photoFormat,
                importedFromEsx = true
            )
        }
        val surveyFile = File(floorDirectory, EsxWorkspaceSupport.SURVEY_FILE)
        val storedSurvey = trackStore.validateSurvey(
            workspace,
            StoredSurvey(
                originalPixelCoordinates = true,
                metersPerUnit = imported.metersPerUnit,
                scanPoints = imported.scanPoints,
                continuousScanSessions = imported.continuousScanSessions,
                notes = storedNotes
            )
        )
        EsxWorkspaceSupport.writeJsonAtomically(gson, surveyFile, storedSurvey, newId)
        val floorName = EsxWorkspaceSupport.sanitizeDisplayName(imported.floorName, "Floor plan")
        return FloorManifest(
            id = floorId,
            name = floorName,
            mapFileName = ensureExtension(floorName, imageInfo.extension),
            mapRelativePath = mapFile.relativeTo(workspace).path,
            surveyRelativePath = surveyFile.relativeTo(workspace).path,
            mapWidth = imageInfo.width,
            mapHeight = imageInfo.height,
            esxFloorPlanId = imported.sourceFloorPlanId,
            esxImageId = imported.sourceImageId,
            sourceFloorPlanId = imported.sourceFloorPlanId,
            sourceMetersPerUnit = imported.metersPerUnit
        )
    }

    fun validateFloors(projectDirectory: File, floors: List<FloorManifest>) {
        require(floors.isNotEmpty()) { "Project has no floor plans" }
        require(floors.size <= EsxWorkspaceSupport.MAX_FLOORS) { "The project contains too many floor plans" }
        require(floors.map(FloorManifest::id).distinct().size == floors.size) { "Project contains duplicate floor IDs" }
        require(floors.all { it.esxFloorPlanId.isNotBlank() && it.esxImageId.isNotBlank() }) {
            "Project contains invalid ESX floor identities"
        }
        require(floors.all { EsxIdFactory.isUuid(it.esxFloorPlanId) && EsxIdFactory.isUuid(it.esxImageId) }) {
            "Project contains non-UUID ESX floor identities"
        }
        require(floors.map(FloorManifest::esxFloorPlanId).distinct().size == floors.size) {
            "Project contains duplicate ESX floor IDs"
        }
        require(floors.map(FloorManifest::esxImageId).distinct().size == floors.size) {
            "Project contains duplicate ESX image IDs"
        }
        floors.forEach { floor ->
            require(
                floor.mapWidth in 1..EsxWorkspaceSupport.MAX_IMAGE_DIMENSION &&
                    floor.mapHeight in 1..EsxWorkspaceSupport.MAX_IMAGE_DIMENSION
            ) { "Project contains invalid floor-plan dimensions" }
            require(floor.mapWidth.toLong() * floor.mapHeight.toLong() <= EsxWorkspaceSupport.MAX_IMAGE_PIXELS) {
                "Project floor plan contains too many pixels"
            }
            val map = EsxWorkspaceSupport.resolveProjectFile(projectDirectory, floor.mapRelativePath)
            require(map.isFile && map.length() in 1..EsxWorkspaceSupport.MAX_MAP_BYTES) {
                "Project map is missing or too large"
            }
            val survey = EsxWorkspaceSupport.resolveProjectFile(projectDirectory, floor.surveyRelativePath)
            require(survey.isFile && survey.length() in 1..EsxWorkspaceSupport.MAX_SURVEY_JSON_BYTES) {
                "Project survey data is missing or too large"
            }
        }
    }

    fun checkScalePreflight(snapshot: ProjectExportSnapshot): List<FloorExportSnapshot> =
        FloorScalePolicy.uncalibratedFloors(snapshot)

    fun readImageInfo(file: File): ImageInfo {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, options)
        require(options.outWidth > 0 && options.outHeight > 0 && !options.outMimeType.isNullOrBlank()) {
            "The selected floor plan is not a supported image"
        }
        require(
            options.outWidth <= EsxWorkspaceSupport.MAX_IMAGE_DIMENSION &&
                options.outHeight <= EsxWorkspaceSupport.MAX_IMAGE_DIMENSION
        ) { "The floor plan dimensions are too large" }
        require(options.outWidth.toLong() * options.outHeight.toLong() <= EsxWorkspaceSupport.MAX_IMAGE_PIXELS) {
            "The floor plan contains too many pixels"
        }
        return ImageInfo(options.outWidth, options.outHeight, extensionForMime(options.outMimeType))
    }

    fun nextFloorId(manifest: ProjectManifest): String {
        var index = manifest.floors.size + 1
        while (manifest.floors.any { it.id == "floor-$index" }) index++
        return "floor-$index"
    }

    fun localEsxFloorPlanId(floorId: String): String =
        EsxIdFactory.create("floor-plan:$floorId", newId())

    fun localEsxImageId(floorId: String): String =
        EsxIdFactory.create("floor-image:$floorId", newId())

    fun repairLocalEsxId(scope: String, value: String): String =
        value.takeIf(EsxIdFactory::isUuid) ?: EsxIdFactory.create(scope, value)

    fun extensionForMime(mimeType: String): String = when (mimeType.lowercase()) {
        "image/png" -> "png"
        "image/jpeg" -> "jpg"
        "image/webp" -> "webp"
        "image/heif", "image/heic" -> "heic"
        else -> throw IllegalArgumentException("Unsupported floor plan image format: $mimeType")
    }

    fun ensureExtension(fileName: String, extension: String): String {
        val baseName = fileName.substringBeforeLast('.').ifBlank { "Floor plan" }
        return "$baseName.$extension"
    }
}
