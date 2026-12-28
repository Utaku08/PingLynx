package io.pinglynx.feature.settings

import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.wiprober.core.diagnostics.CrashAndLogManager
import com.example.wiprober.core.engine.DegradeCode
import com.example.wiprober.core.engine.EngineState
import com.example.wiprober.mapper.engine.MapperSettings
import com.example.wiprober.mapper.engine.MapperSettingsRepository
import com.example.wiprober.mapper.engine.SettingsPreset
import com.example.wiprober.mapper.engine.SettingsSection
import com.example.wiprober.mapper.engine.SystemPreflightEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.charset.StandardCharsets

/**
 * UDF ViewModel managing all settings categories, live search filtering, presets,
 * SAF persistent URI storage, secret-free JSON backup/restore, and crash-log export.
 */
class SettingsViewModel(
    private val settingsRepo: MapperSettingsRepository,
    private val preflightEngine: SystemPreflightEngine,
    private val logsDirProvider: () -> File,
    arCoreStatus: ArCoreAvailabilityUi = ArCoreAvailabilityUi(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    externalScope: CoroutineScope? = null
) : ViewModel() {

    private val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
        if (throwable is CancellationException) return@CoroutineExceptionHandler
        CrashAndLogManager.w(TAG, "Unhandled settings coroutine error", throwable)
        _state.update {
            it.copy(
                busy = false,
                degradedState = EngineState.Degraded(
                    code = DegradeCode.INTERNAL_ERROR,
                    reason = throwable.message ?: "Erreur interne des paramètres"
                )
            )
        }
    }

    private val scope: CoroutineScope = externalScope
        ?: CoroutineScope(viewModelScope.coroutineContext + SupervisorJob() + exceptionHandler)

    private val _state = MutableStateFlow(SettingsUiState(arCoreStatus = arCoreStatus))
    val state: StateFlow<SettingsUiState> = _state.asStateFlow()

    private val _events = MutableSharedFlow<SettingsEvent>(extraBufferCapacity = 8)
    val events: SharedFlow<SettingsEvent> = _events.asSharedFlow()

    init {
        scope.launch {
            runSafe("load") {
                settingsRepo.load()
                settingsRepo.settings.collect { loaded ->
                    _state.update { it.copy(settings = loaded) }
                }
            }
        }
        scope.launch {
            runSafe("preflightCollect") {
                preflightEngine.report.collect { report ->
                    _state.update { it.copy(preflight = report) }
                }
            }
        }
        refreshPreflight()
    }

    fun updateArCoreStatus(status: ArCoreAvailabilityUi) {
        _state.update { it.copy(arCoreStatus = status) }
    }

    fun refreshPreflight() {
        scope.launch {
            runSafe("refreshPreflight") {
                preflightEngine.refresh()
            }
        }
    }

    fun disableWifiThrottlingOneClick() {
        scope.launch {
            _state.update { it.copy(busy = true) }
            try {
                runSafe("disableThrottle") {
                    val outcome = preflightEngine.disableWifiThrottlingOneClick()
                    _events.tryEmit(SettingsEvent.ThrottleOutcome(outcome))
                }
            } finally {
                _state.update { it.copy(busy = false) }
            }
        }
    }

    fun setSearchQuery(query: String) {
        val trimmed = query.trim()
        val matches = if (trimmed.isEmpty()) {
            SettingsSection.entries
        } else {
            val q = trimmed.lowercase()
            SettingsSection.entries.filter { section ->
                SECTION_KEYWORDS[section].orEmpty().any { it.contains(q) }
            }
        }
        _state.update { cur ->
            cur.copy(
                searchQuery = query,
                visibleSections = matches,
                expandedSections = if (trimmed.isNotEmpty()) matches.toSet() else cur.expandedSections
            )
        }
    }

    fun toggleSection(section: SettingsSection) {
        _state.update { cur ->
            val next = cur.expandedSections.toMutableSet()
            if (!next.add(section)) next.remove(section)
            cur.copy(expandedSections = next)
        }
    }

    fun updateSettings(transform: (MapperSettings) -> MapperSettings) {
        scope.launch {
            runSafe("updateSettings", "Sauvegarde échouée") {
                settingsRepo.update(transform)
                _state.update { it.copy(activePreset = null) }
            }
        }
    }

    fun applyPreset(preset: SettingsPreset) {
        scope.launch {
            runSafe("applyPreset", "Impossible d'appliquer le préréglage") {
                settingsRepo.applyPreset(preset)
                _state.update { it.copy(activePreset = preset) }
                _events.tryEmit(SettingsEvent.Toast("Préréglage appliqué : ${presetLabel(preset)}"))
            }
        }
    }

    fun resetAll() {
        scope.launch {
            runSafe("resetAll", "Réinitialisation échouée") {
                settingsRepo.reset()
                _state.update { it.copy(activePreset = null) }
                _events.tryEmit(SettingsEvent.Toast("Paramètres réinitialisés"))
            }
        }
    }

    fun resetSection(section: SettingsSection) {
        scope.launch {
            runSafe("resetSection", "Réinitialisation échouée") {
                settingsRepo.resetSection(section)
                _events.tryEmit(SettingsEvent.Toast("Section réinitialisée"))
            }
        }
    }

    suspend fun exportBackupJson(): String = settingsRepo.exportBackupJson()

    fun persistSafTreeUri(contentResolver: ContentResolver, uri: Uri) {
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        try {
            contentResolver.takePersistableUriPermission(uri, flags)
        } catch (error: Throwable) {
            CrashAndLogManager.w(TAG, "Failed to persist SAF permission", error)
            _events.tryEmit(SettingsEvent.Toast("Permission SAF non persistée"))
        }
        updateSettings { it.copy(safTreeUri = uri.toString()) }
    }

    fun exportBackupToUri(contentResolver: ContentResolver, uri: Uri) {
        scope.launch {
            _state.update { it.copy(busy = true) }
            try {
                runSafe("exportBackup", "Export JSON échoué") {
                    val json = settingsRepo.exportBackupJson()
                    withContext(ioDispatcher) {
                        contentResolver.openOutputStream(uri, "w")?.use { out ->
                            out.write(json.toByteArray(StandardCharsets.UTF_8))
                            out.flush()
                        } ?: error("Flux d'écriture indisponible")
                    }
                    _events.tryEmit(SettingsEvent.Toast("Sauvegarde JSON exportée"))
                }
            } finally {
                _state.update { it.copy(busy = false) }
            }
        }
    }

    fun importBackupFromUri(contentResolver: ContentResolver, uri: Uri) {
        scope.launch {
            _state.update { it.copy(busy = true) }
            try {
                runSafe("importBackup", "Restauration JSON échouée") {
                    val json = withContext(ioDispatcher) {
                        contentResolver.openInputStream(uri)?.use { input ->
                            input.readBytes().toString(StandardCharsets.UTF_8)
                        } ?: error("Flux de lecture indisponible")
                    }
                    val result = settingsRepo.importBackupJson(json)
                    if (result.isSuccess) {
                        _state.update { it.copy(activePreset = null) }
                        _events.tryEmit(SettingsEvent.Toast("Configuration restaurée"))
                    } else {
                        _events.tryEmit(SettingsEvent.Toast("Fichier JSON invalide"))
                    }
                }
            } finally {
                _state.update { it.copy(busy = false) }
            }
        }
    }

    fun exportCrashLogsToUri(contentResolver: ContentResolver, uri: Uri) {
        scope.launch {
            _state.update { it.copy(busy = true) }
            try {
                runSafe("exportCrashLogs", "Export des journaux échoué") {
                    val bundle = withContext(ioDispatcher) {
                        CrashAndLogManager.buildDiagnosticsBundle(logsDirProvider())
                    }
                    withContext(ioDispatcher) {
                        contentResolver.openOutputStream(uri, "w")?.use { out ->
                            out.write(bundle.toByteArray(StandardCharsets.UTF_8))
                            out.flush()
                        } ?: error("Flux d'écriture indisponible")
                    }
                    _events.tryEmit(SettingsEvent.Toast("Journaux exportés"))
                }
            } finally {
                _state.update { it.copy(busy = false) }
            }
        }
    }

    private suspend inline fun runSafe(
        op: String,
        toastOnError: String? = null,
        block: () -> Unit
    ) {
        try {
            block()
        } catch (ce: CancellationException) {
            throw ce
        } catch (error: Throwable) {
            CrashAndLogManager.w(TAG, "$op failed", error)
            toastOnError?.let { _events.tryEmit(SettingsEvent.Toast(it)) }
        }
    }

    private fun presetLabel(preset: SettingsPreset): String = when (preset) {
        SettingsPreset.METAL_WAREHOUSE -> "Entrepôt Métal"
        SettingsPreset.OFFICE -> "Bureau"
        SettingsPreset.OUTDOOR -> "Extérieur"
        SettingsPreset.QUICK_DIAG -> "Diag Rapide"
    }

    class Factory(private val dependencies: SettingsDependencies) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T =
            SettingsViewModel(
                settingsRepo = dependencies.settingsRepo,
                preflightEngine = dependencies.preflightEngine,
                logsDirProvider = dependencies.logsDirProvider,
                arCoreStatus = dependencies.arCoreStatus
            ) as T
    }

    companion object {
        private const val TAG = "SettingsVM"

        val SECTION_KEYWORDS: Map<SettingsSection, List<String>> = mapOf(
            SettingsSection.SYSTEM_PREFLIGHT to listOf(
                "système", "system", "préflight", "preflight", "dev", "throttling",
                "batterie", "battery", "adb", "diagnostic", "arcore", "harness"
            ),
            SettingsSection.WIFI_SPECTRUM to listOf(
                "wi-fi", "wifi", "spectre", "spectrum", "bande", "2.4", "5", "6",
                "ssid", "bssid", "rssi", "oui", "intervalle"
            ),
            SettingsSection.CELLULAR_BLE to listOf(
                "cellulaire", "cellular", "gsm", "lte", "5g", "ble", "bluetooth",
                "beacon", "voisin", "neighbor", "privacy", "radar", "emf"
            ),
            SettingsSection.TRACKING to listOf(
                "tracking", "position", "arcore", "vio", "pdr", "gps", "pas",
                "step", "résolution", "fps", "gyro", "métal", "metal", "affine"
            ),
            SettingsSection.RF_HEATMAP to listOf(
                "rf", "heatmap", "zone morte", "deadzone", "idw", "palette",
                "path-loss", "tx", "txpower", "cluster", "dbm"
            ),
            SettingsSection.ROAMING_ALERTS to listOf(
                "roaming", "alerte", "alert", "delta", "hold", "son",
                "sound", "vibration", "root", "shizuku", "switch"
            ),
            SettingsSection.LAN_SPEEDTEST to listOf(
                "lan", "cidr", "timeout", "tcp", "port", "arp", "mdns", "upnp",
                "netbios", "snmp", "ubnt", "speedtest", "iperf3", "iperf", "guard", "ssh"
            ),
            SettingsSection.STORAGE_EXPORT to listOf(
                "stockage", "storage", "export", "saf", "dossier", "html", "json",
                "markdown", "md", "geojson", "esx", "zip", "backup", "transfert", "vault", "coffre"
            ),
            SettingsSection.UI_LOGS to listOf(
                "ui", "thème", "theme", "sombre", "clair", "unité", "unit", "mètre",
                "feet", "écran", "screen", "log", "crash", "journal", "langue", "language",
                "ia", "ai", "ollama", "gemini", "openai", "byok"
            )
        )
    }
}
