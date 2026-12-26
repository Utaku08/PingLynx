package com.example.wiprober.mapper.ui

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.wiprober.core.diagnostics.CrashAndLogManager
import com.example.wiprober.mapper.engine.MapperSettings
import com.example.wiprober.mapper.engine.MapperSettingsRepository
import com.example.wiprober.mapper.engine.PreflightReport
import com.example.wiprober.mapper.engine.SettingsPreset
import com.example.wiprober.mapper.engine.SettingsSection
import com.example.wiprober.mapper.engine.SystemPreflightEngine
import com.example.wiprober.mapper.engine.ThrottleDisableResult
import kotlinx.coroutines.Dispatchers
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

/** Immutable UDF state for [PingLynxSettingsScreen]. */
data class SettingsUiState(
    val settings: MapperSettings = MapperSettings(),
    val preflight: PreflightReport? = null,
    val searchQuery: String = "",
    val expandedSections: Set<SettingsSection> = setOf(SettingsSection.SYSTEM_PREFLIGHT),
    val activePreset: SettingsPreset? = null,
    val visibleSections: List<SettingsSection> = SettingsSection.entries,
    val busy: Boolean = false
)

/** One-shot UI events emitted by [MapperSettingsViewModel]. */
sealed interface SettingsEvent {
    data class Toast(val message: String) : SettingsEvent
    data class ThrottleOutcome(val result: ThrottleDisableResult) : SettingsEvent
}

/**
 * UDF ViewModel managing all 9 Mapper settings categories, live search filtering,
 * presets, SAF persistent URI storage, JSON backup/restore, and crash-log export.
 */
class MapperSettingsViewModel(
    private val settingsRepo: MapperSettingsRepository,
    private val preflightEngine: SystemPreflightEngine,
    private val logsDirProvider: () -> File
) : ViewModel() {

    private val _state = MutableStateFlow(SettingsUiState())
    val state: StateFlow<SettingsUiState> = _state.asStateFlow()

    private val _events = MutableSharedFlow<SettingsEvent>(extraBufferCapacity = 8)
    val events: SharedFlow<SettingsEvent> = _events.asSharedFlow()

    init {
        viewModelScope.launch {
            settingsRepo.load()
            settingsRepo.settings.collect { loaded ->
                _state.update { it.copy(settings = loaded) }
            }
        }
        viewModelScope.launch {
            preflightEngine.report.collect { report ->
                _state.update { it.copy(preflight = report) }
            }
        }
        refreshPreflight()
    }

    fun refreshPreflight() {
        viewModelScope.launch {
            try {
                preflightEngine.refresh()
            } catch (error: Throwable) {
                CrashAndLogManager.w(TAG, "Preflight refresh failed", error)
            }
        }
    }

    fun disableWifiThrottlingOneClick() {
        viewModelScope.launch {
            _state.update { it.copy(busy = true) }
            try {
                val outcome = preflightEngine.disableWifiThrottlingOneClick()
                _events.tryEmit(SettingsEvent.ThrottleOutcome(outcome))
            } catch (error: Throwable) {
                CrashAndLogManager.w(TAG, "1-click throttle disable failed", error)
                _events.tryEmit(SettingsEvent.Toast("Échec : ${error.message ?: "erreur"}"))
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
        viewModelScope.launch {
            try {
                settingsRepo.update(transform)
                _state.update { it.copy(activePreset = null) }
            } catch (error: Throwable) {
                CrashAndLogManager.w(TAG, "Failed to update settings", error)
                _events.tryEmit(SettingsEvent.Toast("Sauvegarde échouée"))
            }
        }
    }

    fun applyPreset(preset: SettingsPreset) {
        viewModelScope.launch {
            try {
                settingsRepo.applyPreset(preset)
                _state.update { it.copy(activePreset = preset) }
                _events.tryEmit(SettingsEvent.Toast("Préréglage appliqué : ${presetLabel(preset)}"))
            } catch (error: Throwable) {
                CrashAndLogManager.w(TAG, "Failed to apply preset $preset", error)
                _events.tryEmit(SettingsEvent.Toast("Impossible d'appliquer le préréglage"))
            }
        }
    }

    fun resetAll() {
        viewModelScope.launch {
            try {
                settingsRepo.reset()
                _state.update { it.copy(activePreset = null) }
                _events.tryEmit(SettingsEvent.Toast("Paramètres réinitialisés"))
            } catch (error: Throwable) {
                CrashAndLogManager.w(TAG, "Failed to reset settings", error)
                _events.tryEmit(SettingsEvent.Toast("Réinitialisation échouée"))
            }
        }
    }

    fun resetSection(section: SettingsSection) {
        viewModelScope.launch {
            try {
                settingsRepo.resetSection(section)
                _events.tryEmit(SettingsEvent.Toast("Section réinitialisée"))
            } catch (error: Throwable) {
                CrashAndLogManager.w(TAG, "Failed to reset section $section", error)
                _events.tryEmit(SettingsEvent.Toast("Réinitialisation échouée"))
            }
        }
    }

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
        viewModelScope.launch {
            _state.update { it.copy(busy = true) }
            try {
                val json = settingsRepo.exportBackupJson()
                withContext(Dispatchers.IO) {
                    contentResolver.openOutputStream(uri, "w")?.use { out ->
                        out.write(json.toByteArray(StandardCharsets.UTF_8))
                        out.flush()
                    } ?: error("Flux d'écriture indisponible")
                }
                _events.tryEmit(SettingsEvent.Toast("Sauvegarde JSON exportée"))
            } catch (error: Throwable) {
                CrashAndLogManager.w(TAG, "Failed to export settings backup", error)
                _events.tryEmit(SettingsEvent.Toast("Export JSON échoué"))
            } finally {
                _state.update { it.copy(busy = false) }
            }
        }
    }

    fun importBackupFromUri(contentResolver: ContentResolver, uri: Uri) {
        viewModelScope.launch {
            _state.update { it.copy(busy = true) }
            try {
                val json = withContext(Dispatchers.IO) {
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
            } catch (error: Throwable) {
                CrashAndLogManager.w(TAG, "Failed to import settings backup", error)
                _events.tryEmit(SettingsEvent.Toast("Restauration JSON échouée"))
            } finally {
                _state.update { it.copy(busy = false) }
            }
        }
    }

    fun exportCrashLogsToUri(contentResolver: ContentResolver, uri: Uri) {
        viewModelScope.launch {
            _state.update { it.copy(busy = true) }
            try {
                val bundle = withContext(Dispatchers.IO) { buildCrashLogBundle(logsDirProvider()) }
                withContext(Dispatchers.IO) {
                    contentResolver.openOutputStream(uri, "w")?.use { out ->
                        out.write(bundle.toByteArray(StandardCharsets.UTF_8))
                        out.flush()
                    } ?: error("Flux d'écriture indisponible")
                }
                _events.tryEmit(SettingsEvent.Toast("Journaux exportés"))
            } catch (error: Throwable) {
                CrashAndLogManager.w(TAG, "Failed to export crash logs", error)
                _events.tryEmit(SettingsEvent.Toast("Export des journaux échoué"))
            } finally {
                _state.update { it.copy(busy = false) }
            }
        }
    }

    private fun buildCrashLogBundle(dir: File): String {
        val sb = StringBuilder("=== PingLynx Diagnostics Bundle ===\n")
        if (!dir.isDirectory) return sb.append("Aucun journal disponible.\n").toString()
        val files = dir.listFiles()
            ?.filter { it.isFile && (it.name == CrashAndLogManager.LOG_FILE_NAME || it.name == CrashAndLogManager.BACKUP_LOG_FILE_NAME || it.name.startsWith(CrashAndLogManager.CRASH_PREFIX)) }
            ?.sortedByDescending { it.lastModified() }
            .orEmpty()
        if (files.isEmpty()) return sb.append("Aucun journal trouvé.\n").toString()
        files.forEach { file ->
            sb.append("\n--- ").append(file.name).append(" ---\n")
            runCatching { sb.append(file.readText(StandardCharsets.UTF_8)) }
                .onFailure { sb.append("[erreur lecture: ").append(it.message).append("]\n") }
        }
        return sb.toString()
    }

    private fun presetLabel(preset: SettingsPreset): String = when (preset) {
        SettingsPreset.METAL_WAREHOUSE -> "Entrepôt Métal"
        SettingsPreset.OFFICE -> "Bureau"
        SettingsPreset.OUTDOOR -> "Extérieur"
        SettingsPreset.QUICK_DIAG -> "Diag Rapide"
    }

    class Factory(context: Context) : ViewModelProvider.Factory {
        private val appContext = context.applicationContext
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T =
            MapperSettingsViewModel(
                settingsRepo = MapperSettingsRepository(appContext),
                preflightEngine = SystemPreflightEngine(appContext),
                logsDirProvider = { File(appContext.filesDir, CrashAndLogManager.LOG_DIR_NAME) }
            ) as T
    }

    companion object {
        private const val TAG = "MapperSettingsVM"

        val SECTION_KEYWORDS: Map<SettingsSection, List<String>> = mapOf(
            SettingsSection.SYSTEM_PREFLIGHT to listOf("système", "system", "préflight", "preflight", "dev", "throttling", "batterie", "battery", "adb", "diagnostic"),
            SettingsSection.WIFI_SPECTRUM to listOf("wi-fi", "wifi", "spectre", "spectrum", "bande", "2.4", "5", "6", "ssid", "bssid", "rssi", "oui", "intervalle"),
            SettingsSection.CELLULAR_BLE to listOf("cellulaire", "cellular", "gsm", "lte", "5g", "ble", "bluetooth", "beacon", "voisin", "neighbor"),
            SettingsSection.TRACKING to listOf("tracking", "position", "arcore", "vio", "pdr", "gps", "pas", "step", "résolution", "fps", "gyro", "métal", "metal", "affine"),
            SettingsSection.RF_HEATMAP to listOf("rf", "heatmap", "zone morte", "deadzone", "idw", "palette", "path-loss", "tx", "txpower", "cluster", "dbm"),
            SettingsSection.ROAMING_ALERTS to listOf("roaming", "alerte", "alert", "delta", "hold", "son", "sound", "vibration", "root", "shizuku", "switch"),
            SettingsSection.LAN_SPEEDTEST to listOf("lan", "cidr", "timeout", "tcp", "port", "arp", "mdns", "upnp", "netbios", "snmp", "ubnt", "speedtest", "iperf3", "iperf"),
            SettingsSection.STORAGE_EXPORT to listOf("stockage", "storage", "export", "saf", "dossier", "html", "json", "markdown", "md", "geojson", "esx", "zip", "rétention", "retention"),
            SettingsSection.UI_LOGS to listOf("ui", "thème", "theme", "sombre", "clair", "unité", "unit", "mètre", "feet", "écran", "screen", "log", "crash", "journal")
        )
    }
}
