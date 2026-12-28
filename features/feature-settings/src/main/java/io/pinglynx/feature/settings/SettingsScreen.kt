package io.pinglynx.feature.settings

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.example.wiprober.engine.ai.AiApiKeyStore
import com.example.wiprober.mapper.engine.MapperSettings
import com.example.wiprober.mapper.engine.SettingsPreset
import com.example.wiprober.mapper.engine.SettingsSection
import com.example.wiprober.ui.theme.PingLynxThemeTokens

/**
 * 100% Compose M3 Settings screen covering all [SettingsSection] categories plus
 * [ArCoreStatusCard], [AiSettingsSectionCard], and [ProToolsSettingsSectionCard].
 */
@Composable
fun SettingsScreen(
    state: SettingsUiState,
    apiKeyStore: AiApiKeyStore,
    callbacks: SettingsNavigationCallbacks,
    onSearchChange: (String) -> Unit,
    onToggleSection: (SettingsSection) -> Unit,
    onApplyPreset: (SettingsPreset) -> Unit,
    onUpdateSettings: ((MapperSettings) -> MapperSettings) -> Unit,
    onResetSection: (SettingsSection) -> Unit,
    onResetAll: () -> Unit,
    onRefreshPreflight: () -> Unit,
    onDisableThrottle: () -> Unit,
    onCopyAdbCommand: ((String) -> Unit)? = null
) {
    val cs = MaterialTheme.colorScheme
    val ext = PingLynxThemeTokens.colors
    var showResetConfirm by remember { mutableStateOf(false) }
    val activityPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { onRefreshPreflight() }

    val showAdvancedCards = state.searchQuery.trim().isEmpty() ||
        state.searchQuery.lowercase().let { q ->
            listOf("ia", "ai", "ollama", "gemini", "openai", "byok", "pro", "snmp", "ssh", "vault", "coffre", "langue", "transfert", "arcore")
                .any { it.contains(q) || q.contains(it) }
        }

    Column(Modifier.fillMaxSize().background(cs.background)) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = callbacks.onBack, modifier = Modifier.size(44.dp)) {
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
            placeholder = { Text("Rechercher (Wi-Fi, SAF, iperf3, IA, ARCore…)") },
            leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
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

        if (state.busy) {
            LinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp))
        }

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
                            Modifier.fillMaxWidth()
                                .clickable { onToggleSection(section) }
                                .padding(horizontal = 12.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(sectionTitle(section), style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                            Icon(
                                if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                                contentDescription = null,
                                tint = cs.onSurfaceVariant
                            )
                        }
                        if (expanded) {
                            HorizontalDivider(color = ext.hudBorder, thickness = 0.5.dp)
                            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                SettingsSectionBody(
                                    section = section,
                                    state = state,
                                    callbacks = callbacks,
                                    onUpdateSettings = onUpdateSettings,
                                    onRefreshPreflight = onRefreshPreflight,
                                    onDisableThrottle = onDisableThrottle,
                                    onRequestActivityRecognition = {
                                        activityPermLauncher.launch(Manifest.permission.ACTIVITY_RECOGNITION)
                                    },
                                    onCopyAdbCommand = onCopyAdbCommand
                                )
                                TextButton(onClick = { onResetSection(section) }, modifier = Modifier.align(Alignment.End)) {
                                    Text("Réinitialiser la section", style = MaterialTheme.typography.labelSmall)
                                }
                            }
                        }
                    }
                }
            }

            if (showAdvancedCards) {
                item(key = "card_arcore_status") {
                    ArCoreStatusCard(status = state.arCoreStatus)
                }
                item(key = "card_ai_settings") {
                    AiSettingsSectionCard(
                        settings = state.settings,
                        apiKeyStore = apiKeyStore,
                        onUpdateSettings = onUpdateSettings
                    )
                }
                item(key = "card_pro_tools_settings") {
                    ProToolsSettingsSectionCard(
                        settings = state.settings,
                        onUpdateSettings = onUpdateSettings
                    )
                }
            }
        }
    }

    if (showResetConfirm) {
        AlertDialog(
            onDismissRequest = { showResetConfirm = false },
            title = { Text("Tout réinitialiser ?") },
            text = { Text("Restaure les valeurs par défaut des paramètres.") },
            confirmButton = {
                Button(
                    colors = ButtonDefaults.buttonColors(containerColor = ext.statusError),
                    onClick = { showResetConfirm = false; onResetAll() }
                ) { Text("Réinitialiser") }
            },
            dismissButton = {
                TextButton(onClick = { showResetConfirm = false }) { Text("Annuler") }
            }
        )
    }
}

internal fun sectionTitle(section: SettingsSection): String = when (section) {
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
