package com.example.wiprober.mapper.engine

import android.content.Context
import com.example.wiprober.core.diagnostics.CrashAndLogManager
import com.example.wiprober.engine.ai.LlmBackend
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Persistence boundary allowing JVM unit tests to swap in an in-memory store. */
interface MapperSettingsStore {
    suspend fun read(): MapperSettings?
    suspend fun write(settings: MapperSettings)
}

/**
 * Versioned, forward/backward-compatible Gson codec for [MapperSettings] persistence and backup.
 * Tolerates unknown, missing, or mistyped fields by falling back to defaults.
 */
internal class SettingsJsonCodec(
    private val gson: Gson = GsonBuilder().disableHtmlEscaping().create()
) {
    private val prettyGson: Gson = GsonBuilder().disableHtmlEscaping().setPrettyPrinting().create()

    fun encodePersisted(settings: MapperSettings): String = gson.toJson(settings.sanitized())

    fun encodeBackup(settings: MapperSettings, exportedAtMs: Long): String {
        val envelope = JsonObject().apply {
            addProperty("schemaVersion", MapperSettings.SCHEMA_VERSION)
            addProperty("exportedAtMs", exportedAtMs)
            add("settings", gson.toJsonTree(settings.sanitized()))
        }
        return prettyGson.toJson(envelope)
    }

    fun decode(json: String): MapperSettings? {
        if (json.isBlank()) return null
        return try {
            val parsed = JsonParser.parseString(json)
            if (!parsed.isJsonObject) return null
            val root = parsed.asJsonObject
            val src = if (root.has("settings") && root.get("settings").isJsonObject) {
                root.getAsJsonObject("settings")
            } else {
                root
            }
            val defaults = MapperSettings()
            val merged = gson.toJsonTree(defaults).asJsonObject
            mergePrimitives(merged, src)
            mergeEnumField(merged, src, "bleScanMode", BleScanMode.entries)
            mergeEnumField(merged, src, "trackingMode", TrackingMode.entries)
            mergeEnumField(merged, src, "vioResolution", VioResolution.entries)
            mergeEnumField(merged, src, "heatmapPalette", HeatmapPalette.entries)
            mergeEnumField(merged, src, "uiTheme", UiThemeMode.entries)
            mergeEnumField(merged, src, "dashboardMode", DashboardMode.entries)
            mergeEnumField(merged, src, "distanceUnit", DistanceUnit.entries)
            mergeEnumField(merged, src, "logLevel", AppLogLevel.entries)
            mergeEnumField(merged, src, "stealthUnlockMethod", StealthUnlockMethod.entries)
            mergeEnumField(merged, src, "aiBackend", LlmBackend.entries)
            mergeEnumField(merged, src, "appLanguage", AppLanguage.entries)
            mergeEnumSet(merged, src, "enabledBands", RfBand.entries) { it.name }
            mergeEnumSet(merged, src, "enabledExportFormats", ExportFormat.entries) { it.key }
            mergeEnumSet(merged, src, "lanProtocols", LanDiscoveryProtocol.entries) { it.name }
            mergeEnumSet(merged, src, "pinnedQuickActions", QuickActionId.entries) { it.name }
            mergeIntList(merged, src, "lanTcpPorts")
            gson.fromJson(merged, MapperSettings::class.java)?.sanitized()
        } catch (_: Throwable) {
            null
        }
    }

    private fun mergePrimitives(target: JsonObject, src: JsonObject) {
        if (src.has("safTreeUri")) {
            val v = src.get("safTreeUri")
            if (v.isJsonNull) target.add("safTreeUri", v)
            else if (v.isJsonPrimitive && v.asJsonPrimitive.isString) target.addProperty("safTreeUri", v.asString)
        }
        BOOL_KEYS.forEach { k ->
            val p = primitive(src, k)
            if (p != null && p.isBoolean) target.addProperty(k, p.asBoolean)
        }
        INT_KEYS.forEach { k ->
            val p = primitive(src, k)
            if (p != null && p.isNumber) runCatching { p.asInt }.getOrNull()?.let { target.addProperty(k, it) }
        }
        LONG_KEYS.forEach { k ->
            val p = primitive(src, k)
            if (p != null && p.isNumber) runCatching { p.asLong }.getOrNull()?.let { target.addProperty(k, it) }
        }
        DOUBLE_KEYS.forEach { k ->
            val p = primitive(src, k)
            if (p != null && p.isNumber) runCatching { p.asDouble }.getOrNull()?.let {
                if (it.isFinite()) target.addProperty(k, it)
            }
        }
        STRING_KEYS.forEach { k ->
            val p = primitive(src, k)
            if (p != null && p.isString) target.addProperty(k, p.asString)
        }
    }

    private fun <E : Enum<E>> mergeEnumField(target: JsonObject, src: JsonObject, key: String, entries: List<E>) {
        val raw = primitive(src, key)?.takeIf { it.isString }?.asString?.trim() ?: return
        entries.firstOrNull { it.name.equals(raw, ignoreCase = true) }?.let { target.addProperty(key, it.name) }
    }

    private fun <E : Enum<E>> mergeEnumSet(
        target: JsonObject, src: JsonObject, key: String, entries: List<E>, altKey: (E) -> String
    ) {
        val arr = src.get(key)?.takeIf { it.isJsonArray }?.asJsonArray ?: return
        val matched = JsonArray()
        arr.mapNotNull { el ->
            val token = el.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString?.trim() ?: return@mapNotNull null
            entries.firstOrNull { it.name.equals(token, ignoreCase = true) || altKey(it).equals(token, ignoreCase = true) }?.name
        }.distinct().forEach { matched.add(it) }
        if (matched.size() > 0) target.add(key, matched)
    }

    private fun mergeIntList(target: JsonObject, src: JsonObject, key: String) {
        val arr = src.get(key)?.takeIf { it.isJsonArray }?.asJsonArray ?: return
        val out = JsonArray()
        arr.mapNotNull { el ->
            el.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.let { runCatching { it.asInt }.getOrNull() }
        }.filter { it in 1..65535 }.distinct().forEach { out.add(it) }
        if (out.size() > 0) target.add(key, out)
    }

    private fun primitive(obj: JsonObject, key: String): JsonPrimitive? =
        obj.get(key)?.takeIf { it.isJsonPrimitive }?.asJsonPrimitive

    private companion object {
        val BOOL_KEYS = listOf(
            "autoPreflightOnLaunch", "preferOneClickThrottleDisable", "warnBatteryOptimization",
            "resolveOuiVendors", "enableGsm", "includeNeighborCells", "enableBleScan",
            "antiMetalGyroOnly", "etsiPowerEnforcement", "roamAlertSound", "roamAlertVibrate",
            "enableRootSwitch", "snmpEnabled", "enableIpv6Discovery", "enableBannerGrab",
            "enablePcapDroidBridge", "unifiTrustLocalCert", "enableFloatingHud",
            "autoExportOnStop", "exportIncludeRawSamples", "pdfIncludePhotos",
            "pdfIncludeRawTables", "keepScreenOn", "guardEnabled", "guardNotifyUnknown",
            "guardNotifyOffline", "radarHapticsEnabled", "radarAudioEnabled",
            "aiAnonymizeIdentifiers", "aiAutoRunTools", "fileTransferRequirePin"
        )
        val INT_KEYS = listOf(
            "minRssiDbm", "spectrumGraphHz", "bleMinRssiDbm", "vioTargetFps", "stepLengthCm",
            "deadzoneThresholdDbm", "heatmapMinDbm", "heatmapMaxDbm", "targetCoverageDbm",
            "leakageThresholdDbm", "roamDeltaDbm", "roamHoldSec", "roamStressProbeHz",
            "lanTimeoutMs", "lanConcurrency", "iperf3Port", "iperf3DurationSec", "iperf3Streams",
            "sessionRetentionDays", "photoMaxWidthPx", "photoWebpQuality", "undoStackMaxSize",
            "stealthAutoDimSec", "guardIntervalHours", "bleTrackerAlertThreshold",
            "fileTransferPort", "vaultLockTimeoutSec", "sitesCheckIntervalMin",
            "snmpDefaultVersion", "sshDefaultPort"
        )
        val LONG_KEYS = listOf("scanIntervalMs", "cellularPollIntervalMs")
        val DOUBLE_KEYS = listOf(
            "gpsMaxAccuracyM", "affineRmseToleranceM", "idwCellSizeM", "idwPowerP",
            "idwMaskRadiusM", "pathLossExponentN", "referenceTxPowerDbm", "apClusterRadiusM",
            "defaultWallAttenuationDb", "roamMosAlertThreshold", "poeHeadroomPercent",
            "floatingHudOpacity", "exportHeatmapCellSizeM", "stealthMinBrightness",
            "emfBaselineMicroTesla", "emfAlertDeltaUt"
        )
        val STRING_KEYS = listOf(
            "ssidFilter", "bssidFilter", "authorizedSsidsAndOuis", "customApProfilesJson",
            "lanCidr", "snmpCommunity", "customDnsServer", "unifiControllerUrl",
            "unifiSiteName", "floatingHudFields", "speedtestUrl", "iperf3Host",
            "filenameTemplate", "pdfCompanyHeader", "aiModelName", "ollamaBaseUrl", "lanAgentUrl"
        )
    }
}

/**
 * Zero-dependency atomic JSON Preferences store using temp-file + fsync + `Files.move(REPLACE_EXISTING)`
 * on [ioDispatcher]. Defers `fileProvider()` so `filesDir` is never touched on the MainThread.
 */
class AtomicFileSettingsStore(
    private val fileProvider: () -> File,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    gson: Gson = GsonBuilder().disableHtmlEscaping().create()
) : MapperSettingsStore {

    constructor(
        file: File,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        gson: Gson = GsonBuilder().disableHtmlEscaping().create()
    ) : this({ file }, ioDispatcher, gson)

    private val codec = SettingsJsonCodec(gson)

    override suspend fun read(): MapperSettings? = withContext(ioDispatcher) {
        val file = fileProvider()
        if (!file.exists()) return@withContext null
        try {
            codec.decode(file.readText(StandardCharsets.UTF_8))
        } catch (error: Throwable) {
            CrashAndLogManager.w(TAG, "Failed to read settings file ${file.name}", error)
            null
        }
    }

    override suspend fun write(settings: MapperSettings): Unit = withContext(ioDispatcher) {
        val file = fileProvider()
        val parent = file.parentFile ?: File(".")
        if (!parent.exists() && !parent.mkdirs()) error("Unable to create settings directory: ${parent.name}")
        val tmp = File(parent, "${file.name}.tmp")
        try {
            FileOutputStream(tmp, false).use { fos ->
                OutputStreamWriter(fos, StandardCharsets.UTF_8).use { writer ->
                    writer.write(codec.encodePersisted(settings))
                    writer.flush()
                }
                runCatching { fos.fd.sync() }
            }
            try {
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } catch (error: Throwable) {
            runCatching { if (tmp.exists()) tmp.delete() }
            throw error
        }
    }

    private companion object { const val TAG = "AtomicFileSettingsStore" }
}

/**
 * Thread-safe Preferences repository exposing live [StateFlow] updates,
 * 1-click presets, targeted section reset, and JSON backup/restore on [ioDispatcher].
 */
class MapperSettingsRepository(
    private val store: MapperSettingsStore,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) {
    constructor(
        context: Context,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO
    ) : this(
        AtomicFileSettingsStore({ File(context.applicationContext.filesDir, SETTINGS_FILE) }, ioDispatcher),
        ioDispatcher
    )

    private val codec = SettingsJsonCodec()
    private val mutex = Mutex()
    private var loaded = false
    private val _settings = MutableStateFlow(MapperSettings())
    val settings: StateFlow<MapperSettings> = _settings.asStateFlow()

    suspend fun load(): MapperSettings = mutex.withLock {
        if (!loaded) {
            withContext(ioDispatcher) { store.read() }?.let { _settings.value = it.sanitized() }
            loaded = true
        }
        _settings.value
    }

    suspend fun update(transform: (MapperSettings) -> MapperSettings): MapperSettings = mutex.withLock {
        if (!loaded) {
            withContext(ioDispatcher) { store.read() }?.let { _settings.value = it.sanitized() }
            loaded = true
        }
        val next = transform(_settings.value).sanitized()
        withContext(ioDispatcher) { store.write(next) }
        _settings.value = next
        next
    }

    suspend fun reset(): MapperSettings = update { MapperSettings() }

    suspend fun resetSection(section: SettingsSection): MapperSettings = update { it.resetSection(section) }

    suspend fun setSafTreeUri(uri: String?): MapperSettings = update { it.copy(safTreeUri = uri) }

    suspend fun setPathLossPreset(preset: PathLossEnvironment): MapperSettings =
        update { it.copy(pathLossExponentN = preset.exponent) }

    suspend fun applyPreset(preset: SettingsPreset): MapperSettings = update { cur ->
        when (preset) {
            SettingsPreset.METAL_WAREHOUSE -> cur.copy(
                scanIntervalMs = 1_200L, trackingMode = TrackingMode.AUTO_AR_VIO_PDR,
                antiMetalGyroOnly = true, deadzoneThresholdDbm = -75,
                pathLossExponentN = PathLossEnvironment.METAL_WAREHOUSE.exponent,
                idwCellSizeM = 1.0, roamDeltaDbm = 8, roamHoldSec = 3
            )
            SettingsPreset.OFFICE -> cur.copy(
                scanIntervalMs = 1_500L, trackingMode = TrackingMode.AUTO_AR_VIO_PDR,
                antiMetalGyroOnly = false, deadzoneThresholdDbm = -70,
                pathLossExponentN = PathLossEnvironment.CONCRETE_INDOOR.exponent,
                idwCellSizeM = 0.75, roamDeltaDbm = 6, roamHoldSec = 2
            )
            SettingsPreset.OUTDOOR -> cur.copy(
                scanIntervalMs = 2_000L, trackingMode = TrackingMode.GPS,
                antiMetalGyroOnly = false, deadzoneThresholdDbm = -80,
                pathLossExponentN = PathLossEnvironment.OPEN_SPACE.exponent,
                gpsMaxAccuracyM = 6.0f, idwCellSizeM = 2.0
            )
            SettingsPreset.QUICK_DIAG -> cur.copy(
                scanIntervalMs = 1_000L, trackingMode = TrackingMode.PDR_ONLY,
                enableBleScan = true, bleScanMode = BleScanMode.LOW_LATENCY,
                spectrumGraphHz = 10, lanTimeoutMs = 400, lanConcurrency = 48
            )
        }
    }

    suspend fun exportBackupJson(exportedAtMs: Long = System.currentTimeMillis()): String {
        val snapshot = load()
        return withContext(ioDispatcher) { codec.encodeBackup(snapshot, exportedAtMs) }
    }

    suspend fun importBackupJson(json: String): Result<MapperSettings> = withContext(ioDispatcher) {
        val decoded = codec.decode(json)
            ?: return@withContext Result.failure(IllegalArgumentException("Invalid settings backup JSON"))
        runCatching { update { decoded } }
    }

    companion object {
        const val SETTINGS_FILE = "mapper_settings.json"
    }
}
