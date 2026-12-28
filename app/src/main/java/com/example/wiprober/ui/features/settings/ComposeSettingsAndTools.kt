package com.example.wiprober.ui.features.settings

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.wiprober.core.diagnostics.CrashAndLogManager
import com.example.wiprober.core.system.safeStartActivity
import com.example.wiprober.data.db.AppDatabase
import com.example.wiprober.data.db.SpeedtestMode
import com.example.wiprober.engine.network.SpeedtestEngine
import com.example.wiprober.engine.network.SpeedtestParsers
import com.example.wiprober.engine.network.SpeedtestPhase
import com.example.wiprober.engine.network.SpeedtestProgress
import com.example.wiprober.mapper.engine.*
import com.example.wiprober.mapper.ui.SettingsUiState
import com.example.wiprober.ui.features.analyzer.AnalyzerUiState
import com.example.wiprober.ui.features.dashboard.StatusDashboardUiState
import com.example.wiprober.ui.theme.MonoNumericStyle
import com.example.wiprober.ui.theme.PingLynxThemeTokens
import java.util.Locale
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * 100% Compose M3 dark industrial Settings screen covering all 9 [SettingsSection] categories.
 * Keeps `FeatureFlags.STEALTH_SCAN_ENABLED = false` with zero Stealth UI controls.
 */
@Composable
fun PingLynxSettingsScreen(
    state: SettingsUiState,
    onBack: () -> Unit,
    onSearchChange: (String) -> Unit,
    onToggleSection: (SettingsSection) -> Unit,
    onApplyPreset: (SettingsPreset) -> Unit,
    onUpdateSettings: ((MapperSettings) -> MapperSettings) -> Unit,
    onResetSection: (SettingsSection) -> Unit,
    onResetAll: () -> Unit,
    onPickSafFolder: () -> Unit,
    onExportBackupJson: () -> Unit,
    onImportBackupJson: () -> Unit,
    onExportCrashLogs: () -> Unit,
    onRefreshPreflight: () -> Unit,
    onDisableThrottle: () -> Unit,
    onOpenEngineHarness: (() -> Unit)? = null
) {
    val cs = MaterialTheme.colorScheme
    val ext = PingLynxThemeTokens.colors
    val ctx = LocalContext.current
    val s = state.settings
    var showResetConfirm by remember { mutableStateOf(false) }
    var purgeFeedback by remember { mutableStateOf<String?>(null) }
    val activityPermLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        onRefreshPreflight()
    }

    Column(Modifier.fillMaxSize().background(cs.background)) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onBack, modifier = Modifier.size(44.dp)) {
                Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Retour")
            }
            Text("Paramètres PingLynx", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            IconButton(onClick = { showResetConfirm = true }, modifier = Modifier.size(44.dp)) {
                Icon(Icons.Rounded.RestartAlt, contentDescription = "Tout réinitialiser")
            }
        }
        HorizontalDivider(color = ext.hudBorder, thickness = 0.6.dp)

        OutlinedTextField(
            value = state.searchQuery,
            onValueChange = onSearchChange,
            placeholder = { Text("Rechercher (Wi-Fi, SAF, iperf3, palette…)") },
            leadingIcon = { Icon(Icons.Rounded.Search, null) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)
        )

        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            listOf(
                SettingsPreset.METAL_WAREHOUSE to "Entrepôt Métal",
                SettingsPreset.OFFICE to "Bureau",
                SettingsPreset.OUTDOOR to "Extérieur",
                SettingsPreset.QUICK_DIAG to "Diag Rapide"
            ).forEach { (preset, label) ->
                FilterChip(
                    selected = state.activePreset == preset,
                    onClick = { onApplyPreset(preset) },
                    label = { Text(label, maxLines = 1) }
                )
            }
        }

        if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp))

        LazyColumn(
            Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            items(state.visibleSections, key = { it.name }) { section ->
                val expanded = section in state.expandedSections
                Surface(
                    color = cs.surfaceContainer,
                    shape = PingLynxThemeTokens.shapes.medium,
                    border = BorderStroke(0.8.dp, ext.hudBorder),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column {
                        Row(
                            Modifier.fillMaxWidth().clickable { onToggleSection(section) }.padding(horizontal = 12.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(sectionTitle(section), style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                            Icon(if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, contentDescription = null, tint = cs.onSurfaceVariant)
                        }
                        if (expanded) {
                            HorizontalDivider(color = ext.hudBorder, thickness = 0.5.dp)
                            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                when (section) {
                                    SettingsSection.SYSTEM_PREFLIGHT -> {
                                        val pf = state.preflight
                                        Text(
                                            pf?.let { "${it.blockingCount} bloquant(s) · ${it.warningCount} alerte(s)" } ?: "Préflight non exécuté",
                                            style = MonoNumericStyle.copy(fontSize = 12.sp),
                                            color = if ((pf?.blockingCount ?: 0) > 0) ext.statusError else ext.statusOk
                                        )
                                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            OutlinedButton(onClick = onRefreshPreflight, modifier = Modifier.weight(1f)) { Text("Re-vérifier") }
                                            Button(onClick = onDisableThrottle, modifier = Modifier.weight(1f)) { Text("Anti-bridage") }
                                        }
                                        if (pf != null && !pf.snapshot.ignoringBatteryOptimizations) {
                                            OutlinedButton(
                                                onClick = {
                                                    val primary = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                                                        .setData(Uri.parse("package:${ctx.packageName}"))
                                                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                                    val fallback = SystemPreflightEngine.batteryOptimizationSettingsIntent()
                                                    ctx.safeStartActivity(primary, fallback)
                                                },
                                                modifier = Modifier.fillMaxWidth()
                                            ) { Text("Exemption batterie (1 clic)") }
                                        }
                                        if (pf != null && !pf.snapshot.activityRecognitionGranted) {
                                            OutlinedButton(
                                                onClick = { activityPermLauncher.launch(Manifest.permission.ACTIVITY_RECOGNITION) },
                                                modifier = Modifier.fillMaxWidth()
                                            ) { Text("Autoriser reconnaissance d'activité (pas)") }
                                        }
                                        if (onOpenEngineHarness != null) {
                                            FilledTonalButton(
                                                onClick = onOpenEngineHarness,
                                                modifier = Modifier.fillMaxWidth().height(44.dp)
                                            ) {
                                                Text("Banc d'Essai Moteurs (M0–M7)")
                                            }
                                        }
                                    }
                                    SettingsSection.WIFI_SPECTRUM -> {
                                        SettingSwitch("Résolution vendeur OUI offline", s.resolveOuiVendors) { v -> onUpdateSettings { it.copy(resolveOuiVendors = v) } }
                                        SettingSwitch("Regroupement bornes multi-BSSID", s.groupMultiBssidAps) { v -> onUpdateSettings { it.copy(groupMultiBssidAps = v) } }
                                        Text("Intervalle de scan : ${s.scanIntervalMs} ms", style = MonoNumericStyle.copy(fontSize = 11.sp))
                                        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                            listOf(500L, 1_000L, 1_500L, 2_000L, 3_000L, 5_000L).forEach { interval ->
                                                FilterChip(
                                                    selected = s.scanIntervalMs == interval,
                                                    onClick = { onUpdateSettings { it.copy(scanIntervalMs = interval) } },
                                                    label = { Text("$interval ms", maxLines = 1) }
                                                )
                                            }
                                        }
                                        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                            listOf(RfBand.GHZ_2_4 to "2.4 GHz", RfBand.GHZ_5 to "5 GHz", RfBand.GHZ_6 to "6 GHz").forEach { (b, lbl) ->
                                                val sel = b in s.enabledBands
                                                FilterChip(sel, {
                                                    onUpdateSettings { cur ->
                                                        val next = if (sel && cur.enabledBands.size > 1) cur.enabledBands - b else cur.enabledBands + b
                                                        cur.copy(enabledBands = next)
                                                    }
                                                }, { Text(lbl) })
                                            }
                                        }
                                    }
                                    SettingsSection.CELLULAR_BLE -> {
                                        SettingSwitch("Scan cellulaire (GSM/LTE/5G)", s.enableGsm) { v -> onUpdateSettings { it.copy(enableGsm = v) } }
                                        SettingSwitch("Scan BLE beacons", s.enableBleScan) { v -> onUpdateSettings { it.copy(enableBleScan = v) } }
                                        HorizontalDivider(color = ext.hudBorder, thickness = 0.5.dp)
                                        Text("Privacy Shield", style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant)
                                        Text("Seuil alerte multi-lieux BLE : ${s.bleTrackerAlertThreshold} lieux", style = MonoNumericStyle.copy(fontSize = 11.sp))
                                        Slider(
                                            value = s.bleTrackerAlertThreshold.toFloat(),
                                            onValueChange = { v -> onUpdateSettings { it.copy(bleTrackerAlertThreshold = v.toInt()) } },
                                            valueRange = 2f..6f,
                                            steps = 3
                                        )
                                        SettingSwitch("Haptique Radar Proximité", s.radarHapticsEnabled) { v -> onUpdateSettings { it.copy(radarHapticsEnabled = v) } }
                                        SettingSwitch("Bip audio Radar Proximité", s.radarAudioEnabled) { v -> onUpdateSettings { it.copy(radarAudioEnabled = v) } }
                                        Text("Baseline EMF : ${s.emfBaselineMicroTesla.toInt()} µT · Alerte Δ ${s.emfAlertDeltaUt.toInt()} µT", style = MonoNumericStyle.copy(fontSize = 11.sp))
                                        Slider(
                                            value = s.emfAlertDeltaUt,
                                            onValueChange = { v -> onUpdateSettings { it.copy(emfAlertDeltaUt = v) } },
                                            valueRange = 15f..120f
                                        )
                                    }
                                    SettingsSection.TRACKING -> {
                                        SettingSwitch("Garder l'écran allumé", s.keepScreenOn) { v -> onUpdateSettings { it.copy(keepScreenOn = v) } }
                                        SettingSwitch("Compensation anti-métal PDR", s.antiMetalGyroOnly) { v -> onUpdateSettings { it.copy(antiMetalGyroOnly = v) } }
                                        Text("Longueur de pas : ${s.stepLengthCm} cm", style = MonoNumericStyle.copy(fontSize = 11.sp))
                                        Slider(
                                            value = s.stepLengthCm.toFloat(),
                                            onValueChange = { v -> onUpdateSettings { it.copy(stepLengthCm = v.toInt().coerceIn(50, 100)) } },
                                            valueRange = 50f..100f
                                        )
                                        Text("Mode de tracking par défaut", style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant)
                                        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                            listOf(
                                                TrackingMode.AUTO_AR_VIO_PDR to "AUTO (AR/VIO/PDR)",
                                                TrackingMode.AUTO_AR_PDR to "ARCore Live",
                                                TrackingMode.NATIVE_VIO to "VIO Caméra",
                                                TrackingMode.PDR_ONLY to "PDR"
                                            ).forEach { (mode, label) ->
                                                FilterChip(
                                                    selected = s.trackingMode == mode,
                                                    onClick = { onUpdateSettings { it.copy(trackingMode = mode) } },
                                                    label = { Text(label, maxLines = 1) }
                                                )
                                            }
                                        }
                                    }
                                    SettingsSection.RF_HEATMAP -> {
                                        Text("Palette Heatmap RF", style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant)
                                        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                            HeatmapPalette.entries.forEach { pal ->
                                                FilterChip(s.heatmapPalette == pal, { onUpdateSettings { it.copy(heatmapPalette = pal) } }, { Text(pal.name.lowercase().replaceFirstChar { c -> c.uppercase() }) })
                                            }
                                        }
                                        Text("Seuil zone morte : ${s.deadzoneThresholdDbm} dBm", style = MonoNumericStyle.copy(fontSize = 11.sp))
                                        Slider(
                                            value = s.deadzoneThresholdDbm.toFloat(),
                                            onValueChange = { v -> onUpdateSettings { it.copy(deadzoneThresholdDbm = v.toInt()) } },
                                            valueRange = -90f..-60f
                                        )
                                    }
                                    SettingsSection.ROAMING_ALERTS -> {
                                        SettingSwitch("Alerte sonore roaming", s.roamAlertSound) { v -> onUpdateSettings { it.copy(roamAlertSound = v) } }
                                        SettingSwitch("Vibration sur drop", s.roamAlertVibrate) { v -> onUpdateSettings { it.copy(roamAlertVibrate = v) } }
                                    }
                                    SettingsSection.LAN_SPEEDTEST -> {
                                        var host by remember(s.iperf3Host) { mutableStateOf(s.iperf3Host) }
                                        OutlinedTextField(
                                            value = host,
                                            onValueChange = { host = it; onUpdateSettings { cur -> cur.copy(iperf3Host = it.trim()) } },
                                            label = { Text("Serveur iperf3 LAN") },
                                            singleLine = true,
                                            modifier = Modifier.fillMaxWidth()
                                        )
                                        Text("Modèle export : ${s.filenameTemplate}", style = MonoNumericStyle.copy(fontSize = 11.sp), color = cs.onSurfaceVariant)
                                        HorizontalDivider(color = ext.hudBorder, thickness = 0.5.dp)
                                        Text("Network Guard", style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant)
                                        SettingSwitch("Activer surveillance périodique", s.guardEnabled) { v -> onUpdateSettings { it.copy(guardEnabled = v) } }
                                        Text("Intervalle Guard : ${s.guardIntervalHours} h", style = MonoNumericStyle.copy(fontSize = 11.sp))
                                        Slider(
                                            value = s.guardIntervalHours.toFloat(),
                                            onValueChange = { v -> onUpdateSettings { it.copy(guardIntervalHours = v.toInt()) } },
                                            valueRange = 1f..24f
                                        )
                                        SettingSwitch("Alerte nouvel appareil inconnu", s.guardNotifyUnknown) { v -> onUpdateSettings { it.copy(guardNotifyUnknown = v) } }
                                        SettingSwitch("Alerte appareil surveillé hors ligne", s.guardNotifyOffline) { v -> onUpdateSettings { it.copy(guardNotifyOffline = v) } }
                                    }
                                    SettingsSection.STORAGE_EXPORT -> {
                                        Text(
                                            "Dossier SAF : ${s.safTreeUri ?: "Documents/PingLynx (défaut)"}",
                                            style = MonoNumericStyle.copy(fontSize = 11.sp),
                                            color = cs.onSurfaceVariant,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        OutlinedButton(onClick = onPickSafFolder, modifier = Modifier.fillMaxWidth()) { Text("Choisir dossier SAF") }
                                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            OutlinedButton(onClick = onExportBackupJson, modifier = Modifier.weight(1f)) { Text("Backup JSON") }
                                            OutlinedButton(onClick = onImportBackupJson, modifier = Modifier.weight(1f)) { Text("Restaurer") }
                                        }
                                        SettingSwitch("Export auto à l'arrêt", s.autoExportOnStop) { v -> onUpdateSettings { it.copy(autoExportOnStop = v) } }
                                    }
                                    SettingsSection.UI_LOGS -> {
                                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                            UiThemeMode.entries.forEach { mode ->
                                                FilterChip(s.uiTheme == mode, { onUpdateSettings { it.copy(uiTheme = mode) } }, { Text(mode.name.lowercase().replaceFirstChar { c -> c.uppercase() }) })
                                            }
                                        }
                                        OutlinedButton(onClick = onExportCrashLogs, modifier = Modifier.fillMaxWidth()) { Text("Exporter journaux diagnostics") }
                                        OutlinedButton(
                                            onClick = {
                                                val dir = java.io.File(ctx.filesDir, CrashAndLogManager.LOG_DIR_NAME)
                                                val removed = CrashAndLogManager.purgeOldCrashFiles(dir, currentVersionCode = null)
                                                purgeFeedback = "$removed ancien(s) crash(s) purgé(s)."
                                            },
                                            modifier = Modifier.fillMaxWidth()
                                        ) { Text("Purger anciens crashs") }
                                        purgeFeedback?.let { Text(it, style = MaterialTheme.typography.labelSmall, color = ext.statusOk) }
                                    }
                                }
                                TextButton(onClick = { onResetSection(section) }, modifier = Modifier.align(Alignment.End)) {
                                    Text("Réinitialiser la section", style = MaterialTheme.typography.labelSmall)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showResetConfirm) {
        AlertDialog(
            onDismissRequest = { showResetConfirm = false },
            title = { Text("Tout réinitialiser ?") },
            text = { Text("Restaure les valeurs par défaut des 9 sections de paramètres.") },
            confirmButton = {
                Button(colors = ButtonDefaults.buttonColors(containerColor = ext.statusError), onClick = { showResetConfirm = false; onResetAll() }) { Text("Réinitialiser") }
            },
            dismissButton = { TextButton(onClick = { showResetConfirm = false }) { Text("Annuler") } }
        )
    }
}

@Composable
private fun SettingSwitch(label: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

private fun sectionTitle(section: SettingsSection): String = when (section) {
    SettingsSection.SYSTEM_PREFLIGHT -> "Système & Préflight"
    SettingsSection.WIFI_SPECTRUM -> "Wi-Fi & Spectre"
    SettingsSection.CELLULAR_BLE -> "Cellulaire & BLE"
    SettingsSection.TRACKING -> "Tracking & Capteurs"
    SettingsSection.RF_HEATMAP -> "Heatmap RF & Palettes"
    SettingsSection.ROAMING_ALERTS -> "Roaming & Alertes"
    SettingsSection.LAN_SPEEDTEST -> "LAN & Speedtest iperf3"
    SettingsSection.STORAGE_EXPORT -> "Stockage SAF & Exports"
    SettingsSection.UI_LOGS -> "Interface & Journaux"
}

/** 100% Compose M3 WAN / LAN `iperf3` Speedtest modal sheet replacing legacy XML SpeedtestSheet. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PingLynxSpeedtestSheet(
    settings: MapperSettings,
    ssid: String,
    bssid: String,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val cs = MaterialTheme.colorScheme
    val ext = PingLynxThemeTokens.colors
    val engine = remember(context) { SpeedtestEngine(context) }
    val dao = remember(context) { AppDatabase.getInstance(context).speedtestDao() }
    val recent by dao.observeRecent(6).collectAsStateWithLifecycle(initialValue = emptyList())
    val scope = rememberCoroutineScope()

    var mode by remember { mutableStateOf(SpeedtestMode.WAN) }
    var lanHost by remember(settings.iperf3Host) { mutableStateOf(settings.iperf3Host) }
    var progress by remember { mutableStateOf<SpeedtestProgress?>(null) }
    var activeJob by remember { mutableStateOf<Job?>(null) }
    val running = activeJob?.isActive == true

    DisposableEffect(Unit) { onDispose { activeJob?.cancel() } }

    ModalBottomSheet(onDismissRequest = { activeJob?.cancel(); onDismiss() }) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Text("Speedtest WAN & iperf3 LAN", style = MaterialTheme.typography.titleMedium)
                if (ssid.isNotBlank()) Text(ssid, style = MonoNumericStyle.copy(fontSize = 11.sp), color = cs.primary)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(mode == SpeedtestMode.WAN, { if (!running) mode = SpeedtestMode.WAN }, { Text("WAN") })
                FilterChip(mode == SpeedtestMode.IPERF3_LAN, { if (!running) mode = SpeedtestMode.IPERF3_LAN }, { Text("LAN iperf3") })
            }
            if (mode == SpeedtestMode.IPERF3_LAN) {
                OutlinedTextField(lanHost, { lanHost = it }, label = { Text("IP / hôte serveur iperf3") }, singleLine = true, enabled = !running, modifier = Modifier.fillMaxWidth())
            }
            val p = progress
            Surface(color = cs.surfaceContainer, shape = PingLynxThemeTokens.shapes.medium, border = BorderStroke(0.8.dp, ext.hudBorder), modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        String.format(Locale.US, "%.1f Mbps", p?.currentMbps ?: p?.downloadMbps ?: 0.0),
                        style = MonoNumericStyle.copy(fontSize = 28.sp, fontWeight = FontWeight.Bold),
                        color = cs.primary
                    )
                    Text(p?.phase?.label ?: "Prêt", style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant)
                    if (running) LinearProgressIndicator(Modifier.fillMaxWidth())
                    p?.error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = ext.statusError) }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("Ping ${String.format(Locale.US, "%.1f", p?.pingMs ?: 0.0)} ms", style = MonoNumericStyle.copy(fontSize = 11.sp))
                        Text("Jitter ${String.format(Locale.US, "%.1f", p?.jitterMs ?: 0.0)} ms", style = MonoNumericStyle.copy(fontSize = 11.sp))
                        Text("↓${String.format(Locale.US, "%.1f", p?.downloadMbps ?: 0.0)}", style = MonoNumericStyle.copy(fontSize = 11.sp), color = ext.accentCyan)
                        Text("↑${String.format(Locale.US, "%.1f", p?.uploadMbps ?: 0.0)}", style = MonoNumericStyle.copy(fontSize = 11.sp), color = ext.accentEmerald)
                    }
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = {
                        if (running) {
                            activeJob?.cancel(); activeJob = null
                        } else {
                            activeJob = scope.launch {
                                engine.run(mode, settings, ssid, bssid, lanHost.ifBlank { null }).collect { ev ->
                                    progress = ev
                                    if (ev.phase == SpeedtestPhase.DONE || ev.phase == SpeedtestPhase.FAILED) activeJob = null
                                }
                            }
                        }
                    },
                    modifier = Modifier.weight(1f).height(46.dp)
                ) { Text(if (running) "Arrêter" else "Lancer") }
                p?.savedRecord?.let { rec ->
                    OutlinedButton(
                        onClick = {
                            val share = Intent.createChooser(
                                Intent(Intent.ACTION_SEND).apply {
                                    type = "text/plain"
                                    putExtra(Intent.EXTRA_TEXT, SpeedtestParsers.formatShareText(rec))
                                },
                                "Partager Speedtest PingLynx"
                            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            runCatching { context.startActivity(share) }
                        },
                        modifier = Modifier.height(46.dp)
                    ) { Icon(Icons.Rounded.Share, contentDescription = "Partager") }
                }
            }
            if (recent.isNotEmpty()) {
                Text("Historique récent", style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant)
                recent.take(4).forEach { r ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("${if (r.mode == SpeedtestMode.IPERF3_LAN) "LAN" else "WAN"} · ${r.targetHost.ifBlank { r.ssid }}", style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                        Text(String.format(Locale.US, "↓%.1f ↑%.1f Mbps", r.downloadMbps, r.uploadMbps), style = MonoNumericStyle.copy(fontSize = 11.sp), color = cs.onSurface)
                    }
                }
            }
        }
    }
}

/** 100% offline rule-based Smart Diagnose sheet reachable from TopBar `PingLynx AI`. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PingLynxAiSheet(
    statusState: StatusDashboardUiState,
    analyzerState: AnalyzerUiState,
    preflightReport: PreflightReport,
    onDismiss: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val ext = PingLynxThemeTokens.colors
    val insights = remember(statusState, analyzerState, preflightReport) {
        buildList {
            val link = statusState.snapshot?.activeLink
            if (link == null) {
                add(Triple("Hors ligne Wi-Fi", "Connectez-vous à un SSID pour analyser le lien actif.", ext.statusWarn))
            } else {
                val c = when { link.rssiDbm >= -60 -> ext.statusOk; link.rssiDbm >= -72 -> ext.statusWarn; else -> ext.statusError }
                add(Triple("Lien ${link.ssid} (${link.rssiDbm} dBm)", "Canal ${link.channel ?: "-"} (${link.channelWidthMhz ?: "-"} MHz) · Débit ${link.txLinkSpeedMbps}/${link.rxLinkSpeedMbps} Mbps.", c))
                if (link.gatewayProbe.packetLossPct > 0.0 || (link.gatewayProbe.rttMs ?: 0.0) > 25.0) {
                    add(Triple("Passerelle dégradée", "RTT ${link.gatewayProbe.rttMs?.let { "%.1f ms".format(Locale.US, it) } ?: "-"} · Perte ${"%.0f%%".format(Locale.US, link.gatewayProbe.packetLossPct)}.", ext.statusWarn))
                }
            }
            statusState.snapshot?.stickyClientAlert?.let { alert ->
                add(Triple("Client collant détecté", "Meilleur BSSID ${alert.betterBssid} (+${alert.gainDbm} dB, ch ${alert.betterChannel ?: "-"}).", ext.statusWarn))
            }
            analyzerState.recommendation?.let { rec ->
                add(Triple("Canal recommandé : ${rec.recommendedChannel}", "Score de congestion estimé ${rec.congestionScore}/100 sur la bande analysée.", ext.accentCyan))
            }
            if (preflightReport.snapshot.wifiScanThrottleEnabled) {
                add(Triple("Bridage scan Wi-Fi actif", "Désactivez le bridage dans Préflight pour des relevés rapides.", ext.statusError))
            }
            if (preflightReport.missingPermissions.isNotEmpty()) {
                add(Triple("${preflightReport.missingPermissions.size} permission(s) manquante(s)", "Complétez Préflight pour activer RF/BLE/Cellulaire.", ext.statusWarn))
            }
        }
    }

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(Icons.Rounded.AutoAwesome, null, tint = ext.accentCyan)
                Text("PingLynx AI — Diagnostic Offline", style = MaterialTheme.typography.titleMedium)
            }
            insights.forEach { (title, body, color) ->
                Surface(
                    color = color.copy(alpha = 0.10f),
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(0.8.dp, color.copy(alpha = 0.55f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(title, style = MaterialTheme.typography.titleSmall, color = color)
                        Text(body, style = MaterialTheme.typography.bodySmall, color = cs.onSurface)
                    }
                }
            }
        }
    }
}
