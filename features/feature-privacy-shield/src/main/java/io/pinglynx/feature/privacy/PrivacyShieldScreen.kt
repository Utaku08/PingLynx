package io.pinglynx.feature.privacy

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.PrivacyTip
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.wiprober.core.engine.EngineState
import com.example.wiprober.core.engine.RemediationAction
import com.example.wiprober.ui.theme.MonoNumericStyle
import com.example.wiprober.ui.theme.PingLynxThemeTokens

/**
 * Pure Compose Material 3 5-tab Privacy Shield suite:
 * Cameras sweep, BLE trackers, proximity radar, EMF detector, and IR inspection.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PrivacyShieldScreen(
    state: PrivacyUiState,
    navigation: PrivacyNavigationCallbacks = PrivacyNavigationCallbacks(),
    onSelectTab: (PrivacyTab) -> Unit,
    onUpdateCidr: (String) -> Unit,
    onStartCameraSweep: () -> Unit,
    onStopCameraSweep: () -> Unit,
    onStartBleWatch: () -> Unit,
    onStopBleWatch: () -> Unit,
    onSelectTracker: (String) -> Unit,
    onStartEmf: () -> Unit,
    onStopEmf: () -> Unit,
    onZeroEmfBaseline: () -> Unit,
    onResetEmfPeak: () -> Unit,
    onStartIr: () -> Unit,
    onStopIr: () -> Unit,
    onToggleChecklistItem: (Int) -> Unit,
    onRemediation: ((RemediationAction) -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val ext = PingLynxThemeTokens.colors
    Scaffold(
        modifier = modifier.fillMaxSize(),
        topBar = {
            TopAppBar(
                title = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Rounded.PrivacyTip, contentDescription = null, tint = ext.accentCyan)
                        Spacer(Modifier.width(8.dp))
                        Text("Privacy Shield", style = MaterialTheme.typography.titleMedium)
                    }
                },
                navigationIcon = {
                    IconButton(onClick = navigation.onBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Retour")
                    }
                },
                actions = {
                    IconButton(onClick = navigation.onOpenRfAudit) {
                        Icon(Icons.Rounded.Security, contentDescription = "Audit Sécurité RF", tint = ext.accentCyan)
                    }
                }
            )
        }
    ) { innerPadding ->
        Column(Modifier.fillMaxSize().padding(innerPadding)) {
            ScrollableTabRow(
                selectedTabIndex = state.activeTab.ordinal,
                edgePadding = 8.dp
            ) {
                PrivacyTab.entries.forEach { tab ->
                    Tab(
                        selected = state.activeTab == tab,
                        onClick = { onSelectTab(tab) },
                        text = { Text(tab.label, style = MaterialTheme.typography.labelMedium, maxLines = 1) }
                    )
                }
            }

            when (state.activeTab) {
                PrivacyTab.CAMERAS -> CamerasSweepTab(state.activeCidr, state.isSweepingCameras, state.cameraProgress, state.cameraError, onUpdateCidr, onStartCameraSweep, onStopCameraSweep)
                PrivacyTab.TRACKERS -> BleTrackersTab(state.bleTrackers, state.isBleWatching, state.bleDegraded, onStartBleWatch, onStopBleWatch, onSelectTracker, onRemediation)
                PrivacyTab.RADAR -> ProximityRadarCanvas(state.selectedTracker, state.bleDegraded, onStartBleWatch, onRemediation, modifier = Modifier.weight(1f))
                PrivacyTab.EMF -> EmfDetectorTab(state.emfReading, state.emfHistoryUt, state.isEmfActive, state.emfDegraded, onStartEmf, onStopEmf, onZeroEmfBaseline, onResetEmfPeak, onRemediation)
                PrivacyTab.IR_CAMERA -> IrInspectionTab(state.irFrame, state.isIrActive, state.irDegraded, state.checkedChecklistIndices, onStartIr, onStopIr, onToggleChecklistItem, onRemediation)
            }
        }
    }
}

@Composable
internal fun CamerasSweepTab(
    cidr: String,
    isSweeping: Boolean,
    progress: PrivacyCameraSweepProgress?,
    error: String?,
    onUpdateCidr: (String) -> Unit,
    onStart: () -> Unit,
    onStop: () -> Unit
) {
    val ext = PingLynxThemeTokens.colors
    val cs = MaterialTheme.colorScheme
    val candidates = progress?.candidates.orEmpty()

    Column(Modifier.fillMaxSize().padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(cidr, onUpdateCidr, label = { Text("Sous-réseau local (RFC1918)") }, singleLine = true, modifier = Modifier.weight(1f))
            Button(onClick = if (isSweeping) onStop else onStart, modifier = Modifier.height(52.dp)) {
                Text(if (isSweeping) "Stop" else "Sweep")
            }
        }
        if (isSweeping) {
            if (progress != null && progress.totalHosts > 0) {
                LinearProgressIndicator(
                    progress = { (progress.scannedHosts.toFloat() / progress.totalHosts.toFloat()).coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth()
                )
                Text(
                    "${progress.scannedHosts}/${progress.totalHosts} hôtes analysés",
                    style = MonoNumericStyle.copy(fontSize = 11.sp),
                    color = cs.onSurfaceVariant
                )
            } else {
                LinearProgressIndicator(Modifier.fillMaxWidth())
            }
        }
        val displayedError = error ?: progress?.error
        if (!displayedError.isNullOrBlank()) {
            Text(displayedError, style = MaterialTheme.typography.bodySmall, color = cs.error)
        }
        LazyColumn(
            modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            if (!isSweeping && candidates.isEmpty()) {
                item {
                    Text(
                        "Sweep local lecture seule : ONVIF WS-Discovery, RTSP (554/8554) et ports P2P/SDK.",
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant,
                        modifier = Modifier.padding(8.dp)
                    )
                }
            }
            items(candidates, key = { it.ip }) { cam ->
                Surface(
                    color = cs.surfaceContainer,
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(0.8.dp, ext.statusWarn.copy(alpha = 0.6f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(cam.ip, style = MonoNumericStyle.copy(fontSize = 13.sp, fontWeight = FontWeight.Bold))
                            Text("${cam.confidencePercent}%", style = MonoNumericStyle.copy(fontSize = 12.sp), color = ext.statusWarn)
                        }
                        Text(cam.protocols.joinToString(" · ") { it.name }, style = MaterialTheme.typography.labelSmall, color = ext.accentCyan)
                        val detail = (cam.evidenceTags + listOfNotNull(cam.serverBanner.ifBlank { null })).joinToString(" · ")
                        if (detail.isNotBlank()) {
                            Text(detail, style = MonoNumericStyle.copy(fontSize = 10.sp), color = cs.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun BleTrackersTab(
    trackers: List<PrivacyBleTracker>,
    isWatching: Boolean,
    degraded: EngineState.Degraded?,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onSelectTracker: (String) -> Unit,
    onRemediation: ((RemediationAction) -> Unit)?
) {
    val ext = PingLynxThemeTokens.colors
    val cs = MaterialTheme.colorScheme

    Column(Modifier.fillMaxSize().padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
            Text(
                if (isWatching) "Veille BLE active (${trackers.size})" else "Veille BLE en pause",
                style = MaterialTheme.typography.titleSmall
            )
            Button(onClick = if (isWatching) onStop else onStart) { Text(if (isWatching) "Arrêter" else "Scanner") }
        }
        if (degraded != null) PrivacyDegradedCard(degraded, onStart, onRemediation)
        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (trackers.isEmpty() && degraded == null) {
                item {
                    Text(
                        "Aucun tracker BLE détecté (AirTag, SmartTag, Tile, Google Find My, DULT).",
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant,
                        modifier = Modifier.padding(10.dp)
                    )
                }
            }
            items(trackers, key = { it.trackerKey }) { tracker ->
                val riskColor = when (tracker.stalkingRisk) {
                    PrivacyStalkingRisk.HIGH -> ext.statusError
                    PrivacyStalkingRisk.ELEVATED -> ext.statusWarn
                    PrivacyStalkingRisk.LOW -> ext.accentCyan
                    PrivacyStalkingRisk.NONE -> ext.statusOk
                }
                Surface(
                    color = cs.surfaceContainer,
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(0.8.dp, ext.hudBorder),
                    onClick = { onSelectTracker(tracker.trackerKey) },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(tracker.brand.displayName, style = MaterialTheme.typography.titleSmall)
                            Text(
                                "${tracker.proximityScore}% · ${tracker.rssiDbm} dBm",
                                style = MonoNumericStyle.copy(fontSize = 11.sp, fontWeight = FontWeight.Bold),
                                color = privacyZoneColor(tracker.proximityZone)
                            )
                        }
                        Text("${tracker.macAddress} · ${tracker.payloadHint}", style = MonoNumericStyle.copy(fontSize = 10.sp), color = cs.onSurfaceVariant)
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            if (tracker.isSeparatedFromOwner) BadgePill("Séparé", ext.statusWarn)
                            if (tracker.distinctLocations >= 2) BadgePill("${tracker.distinctLocations} lieux · ${tracker.stalkingRisk.name}", riskColor)
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun PrivacyDegradedCard(
    degraded: EngineState.Degraded,
    onRetry: () -> Unit,
    onRemediation: ((RemediationAction) -> Unit)?,
    modifier: Modifier = Modifier
) {
    val ext = PingLynxThemeTokens.colors
    val cs = MaterialTheme.colorScheme
    Surface(
        color = ext.statusWarn.copy(alpha = 0.12f),
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(0.8.dp, ext.statusWarn.copy(alpha = 0.65f)),
        modifier = modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Icon(Icons.Rounded.WarningAmber, contentDescription = null, tint = ext.statusWarn)
                Text(degraded.code.name, style = MaterialTheme.typography.labelMedium, color = ext.statusWarn)
            }
            Text(degraded.reason, style = MaterialTheme.typography.bodySmall, color = cs.onSurface)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val action = degraded.remediation
                if (action != null && onRemediation != null) {
                    Button(onClick = { onRemediation(action) }) { Text(privacyRemediationLabel(action)) }
                }
                if (degraded.recoverable) {
                    OutlinedButton(onClick = onRetry) { Text("Réessayer") }
                }
            }
        }
    }
}

@Composable
internal fun BadgePill(text: String, color: Color) {
    Surface(
        color = color.copy(alpha = 0.16f),
        shape = RoundedCornerShape(8.dp),
        border = BorderStroke(0.6.dp, color.copy(alpha = 0.65f))
    ) {
        Text(
            text = text,
            style = MonoNumericStyle.copy(fontSize = 10.sp, fontWeight = FontWeight.SemiBold),
            color = color,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
        )
    }
}

private fun privacyRemediationLabel(action: RemediationAction): String = when (action) {
    is RemediationAction.RequestPermissions -> "Autoriser"
    RemediationAction.OpenWifiSettings -> "Activer Wi-Fi"
    RemediationAction.OpenLocationSettings -> "Activer position"
    RemediationAction.OpenBluetoothSettings -> "Activer Bluetooth"
    RemediationAction.OpenDeveloperOptions -> "Options dev"
    RemediationAction.OpenDeviceInfoSettings -> "Mode dev"
    RemediationAction.OpenAppSettings -> "Paramètres app"
    RemediationAction.OpenUsageAccessSettings -> "Accès usage"
    RemediationAction.OpenOverlaySettings -> "Superposition"
    RemediationAction.OpenBatterySettings -> "Batterie"
}
