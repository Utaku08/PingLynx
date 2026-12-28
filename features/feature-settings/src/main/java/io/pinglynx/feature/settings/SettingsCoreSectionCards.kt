package io.pinglynx.feature.settings

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.wiprober.core.diagnostics.CrashAndLogManager
import com.example.wiprober.core.system.safeStartActivity
import com.example.wiprober.mapper.engine.HeatmapPalette
import com.example.wiprober.mapper.engine.MapperSettings
import com.example.wiprober.mapper.engine.RfBand
import com.example.wiprober.mapper.engine.SettingsSection
import com.example.wiprober.mapper.engine.SystemPreflightEngine
import com.example.wiprober.mapper.engine.TrackingMode
import com.example.wiprober.mapper.engine.UiThemeMode
import com.example.wiprober.ui.theme.MonoNumericStyle
import com.example.wiprober.ui.theme.PingLynxThemeTokens
import java.io.File

@Composable
internal fun SettingsSectionBody(
    section: SettingsSection,
    state: SettingsUiState,
    callbacks: SettingsNavigationCallbacks,
    onUpdateSettings: ((MapperSettings) -> MapperSettings) -> Unit,
    onRefreshPreflight: () -> Unit,
    onDisableThrottle: () -> Unit,
    onRequestActivityRecognition: () -> Unit,
    onCopyAdbCommand: ((String) -> Unit)?
) {
    val cs = MaterialTheme.colorScheme
    val ext = PingLynxThemeTokens.colors
    val ctx = LocalContext.current
    val s = state.settings
    var purgeFeedback by remember { mutableStateOf<String?>(null) }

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
            if (pf != null && !pf.snapshot.writeSecureSettingsGranted && onCopyAdbCommand != null) {
                OutlinedButton(
                    onClick = { onCopyAdbCommand(SystemPreflightEngine.adbGrantWriteSecureSettingsCommand(ctx)) },
                    modifier = Modifier.fillMaxWidth()
                ) { Text("Copier commande ADB") }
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
                    onClick = onRequestActivityRecognition,
                    modifier = Modifier.fillMaxWidth()
                ) { Text("Autoriser reconnaissance d'activité (pas)") }
            }
            FilledTonalButton(
                onClick = callbacks.onOpenEngineHarness,
                modifier = Modifier.fillMaxWidth().height(44.dp)
            ) {
                Text("Banc d'Essai Moteurs (M0–M7)")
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
                    FilterChip(
                        selected = sel,
                        onClick = {
                            onUpdateSettings { cur ->
                                val next = if (sel && cur.enabledBands.size > 1) cur.enabledBands - b else cur.enabledBands + b
                                cur.copy(enabledBands = next)
                            }
                        },
                        label = { Text(lbl) }
                    )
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
                    FilterChip(
                        selected = s.heatmapPalette == pal,
                        onClick = { onUpdateSettings { it.copy(heatmapPalette = pal) } },
                        label = { Text(pal.name.lowercase().replaceFirstChar { c -> c.uppercase() }) }
                    )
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
            OutlinedButton(onClick = callbacks.onPickSafFolder, modifier = Modifier.fillMaxWidth()) { Text("Choisir dossier SAF") }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = callbacks.onExportBackupJson, modifier = Modifier.weight(1f)) { Text("Backup JSON") }
                OutlinedButton(onClick = callbacks.onImportBackupJson, modifier = Modifier.weight(1f)) { Text("Restaurer") }
            }
            SettingSwitch("Export auto à l'arrêt", s.autoExportOnStop) { v -> onUpdateSettings { it.copy(autoExportOnStop = v) } }
        }

        SettingsSection.UI_LOGS -> {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                UiThemeMode.entries.forEach { mode ->
                    FilterChip(
                        selected = s.uiTheme == mode,
                        onClick = { onUpdateSettings { it.copy(uiTheme = mode) } },
                        label = { Text(mode.name.lowercase().replaceFirstChar { c -> c.uppercase() }) }
                    )
                }
            }
            OutlinedButton(onClick = callbacks.onExportCrashLogs, modifier = Modifier.fillMaxWidth()) { Text("Exporter journaux diagnostics") }
            OutlinedButton(
                onClick = {
                    val dir = File(ctx.filesDir, CrashAndLogManager.LOG_DIR_NAME)
                    val removed = CrashAndLogManager.purgeOldCrashFiles(dir, currentVersionCode = null)
                    purgeFeedback = "$removed ancien(s) crash(s) purgé(s)."
                },
                modifier = Modifier.fillMaxWidth()
            ) { Text("Purger anciens crashs") }
            purgeFeedback?.let { Text(it, style = MaterialTheme.typography.labelSmall, color = ext.statusOk) }
        }
    }
}

@Composable
internal fun SettingSwitch(label: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(label, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
