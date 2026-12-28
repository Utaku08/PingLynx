package io.pinglynx.feature.analyzer

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.wiprober.core.engine.EngineState
import com.example.wiprober.mapper.engine.RfBand
import com.example.wiprober.mapper.engine.radio.BleDeviceRecord
import com.example.wiprober.mapper.engine.radio.CellRecord
import com.example.wiprober.mapper.engine.radio.ScannedAp
import java.util.Locale

private val ScreenCardBg = Color(0xFF141B24)
private val ScreenCardBorder = Color(0xFF24303F)
private val ScreenOk = Color(0xFF34D399)
private val ScreenWarn = Color(0xFFFBBF24)
private val ScreenErr = Color(0xFFF87171)
private val ScreenCyan = Color(0xFF22D3EE)
private val ScreenTextPrimary = Color(0xFFE2E8F0)
private val ScreenTextMuted = Color(0xFF94A3B8)

/** Pure Compose M3 screen for the 4-tab Analyzer feature (Wi-Fi, Spectre, Cellulaire, BLE). */
@Composable
fun AnalyzerScreen(
    state: AnalyzerUiState,
    callbacks: AnalyzerNavigationCallbacks = AnalyzerNavigationCallbacks(),
    unifiLabels: Map<String, String> = emptyMap(),
    onTabSelected: (AnalyzerTab) -> Unit = {},
    onToggleBand: (RfBand) -> Unit = {},
    onSpectrumBandSelected: (RfBand) -> Unit = {},
    onCycleSort: () -> Unit = {},
    onRefresh: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    Column(modifier = modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 10.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            AnalyzerTab.entries.forEach { tab ->
                FilterChip(selected = state.activeTab == tab, onClick = { onTabSelected(tab) }, label = { Text(tab.label) })
            }
        }

        if (state.activeTab == AnalyzerTab.WIFI || state.activeTab == AnalyzerTab.SPECTRUM) {
            BandFilterRow(state.activeTab, state.selectedBands, state.spectrumBand, state.sortMode.label, onToggleBand, onSpectrumBandSelected, onCycleSort)
        }

        state.tabDegraded[state.activeTab]?.let { degraded ->
            TabDegradedBanner(degraded, onRefresh, Modifier.padding(horizontal = 10.dp, vertical = 4.dp))
        }

        when (state.activeTab) {
            AnalyzerTab.WIFI -> WifiTabContent(state.sortedAps, state.securitySummary, unifiLabels, Modifier.weight(1f))
            AnalyzerTab.SPECTRUM -> SpectrumTabContent(state, Modifier.weight(1f))
            AnalyzerTab.CELLULAR -> CellularTabContent(state, callbacks, Modifier.weight(1f))
            AnalyzerTab.BLE -> BleTabContent(
                state.bleSnapshot?.devices.orEmpty(),
                state.bleSnapshot?.availability?.name ?: "DISABLED_BY_SETTINGS",
                Modifier.weight(1f)
            )
        }
    }
}

@Composable
private fun BandFilterRow(
    activeTab: AnalyzerTab,
    selectedBands: Set<RfBand>,
    spectrumBand: RfBand,
    sortLabel: String,
    onToggleBand: (RfBand) -> Unit,
    onSpectrumBandSelected: (RfBand) -> Unit,
    onCycleSort: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        listOf(RfBand.GHZ_2_4 to "2.4G", RfBand.GHZ_5 to "5G", RfBand.GHZ_6 to "6G").forEach { (band, label) ->
            val selected = if (activeTab == AnalyzerTab.SPECTRUM) spectrumBand == band else band in selectedBands
            FilterChip(
                selected = selected,
                onClick = { if (activeTab == AnalyzerTab.SPECTRUM) onSpectrumBandSelected(band) else onToggleBand(band) },
                label = { Text(label, style = MaterialTheme.typography.labelSmall) }
            )
        }
        Spacer(modifier = Modifier.weight(1f))
        if (activeTab == AnalyzerTab.WIFI) {
            TextButton(onClick = onCycleSort) { Text(sortLabel, style = MaterialTheme.typography.labelSmall) }
        }
    }
}

@Composable
private fun TabDegradedBanner(degraded: EngineState.Degraded, onRetry: () -> Unit, modifier: Modifier = Modifier) {
    Surface(
        color = ScreenWarn.copy(alpha = 0.14f),
        shape = RoundedCornerShape(8.dp),
        border = BorderStroke(1.dp, ScreenWarn.copy(alpha = 0.55f)),
        modifier = modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(degraded.code.name, color = ScreenWarn, fontSize = 11.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
                Text(degraded.reason, color = ScreenTextPrimary, fontSize = 11.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            if (degraded.recoverable) {
                TextButton(onClick = onRetry) { Text("Réessayer", style = MaterialTheme.typography.labelSmall, color = ScreenWarn) }
            }
        }
    }
}

@Composable
private fun WifiTabContent(
    aps: List<ScannedAp>,
    securitySummary: AnalyzerSecuritySummary?,
    unifiLabels: Map<String, String>,
    modifier: Modifier = Modifier
) {
    LazyColumn(modifier.fillMaxWidth(), contentPadding = PaddingValues(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (securitySummary != null) {
            item(key = "security-audit") { AnalyzerSecurityAuditCard(summary = securitySummary) }
        }
        if (aps.isEmpty()) {
            item(key = "empty-wifi") {
                Text("Aucun AP détecté.", style = MaterialTheme.typography.bodySmall, color = ScreenTextMuted, modifier = Modifier.padding(12.dp))
            }
        }
        items(aps, key = { it.bssid }) { ap -> ApCard(ap, unifiLabels[ap.bssid.uppercase(Locale.US)]) }
    }
}

@Composable
private fun ApCard(ap: ScannedAp, unifiLabel: String?) {
    val rssiColor = when {
        ap.rssiDbm >= -60 -> ScreenOk
        ap.rssiDbm >= -75 -> ScreenWarn
        else -> ScreenErr
    }
    AnalyzerInfoCard {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(
                ap.ssid.ifBlank { "<caché>" },
                style = MaterialTheme.typography.titleSmall,
                color = ScreenTextPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Text("${ap.rssiDbm} dBm", fontFamily = FontFamily.Monospace, fontSize = 12.sp, fontWeight = FontWeight.Bold, color = rssiColor)
        }
        Text(
            "${ap.bssid} · ch ${ap.channel ?: "-"} · ${ap.channelWidthMhz}MHz · ${ap.vendor ?: ap.security}",
            fontFamily = FontFamily.Monospace,
            fontSize = 10.sp,
            color = ScreenTextMuted,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        if (!unifiLabel.isNullOrBlank()) {
            Text(
                "UniFi · $unifiLabel",
                fontFamily = FontFamily.Monospace,
                fontSize = 10.sp,
                fontWeight = FontWeight.SemiBold,
                color = ScreenCyan,
                modifier = Modifier.clip(RoundedCornerShape(6.dp)).background(ScreenCyan.copy(alpha = 0.14f)).padding(horizontal = 6.dp, vertical = 2.dp)
            )
        }
    }
}

@Composable
private fun SpectrumTabContent(state: AnalyzerUiState, modifier: Modifier = Modifier) {
    LazyColumn(modifier.fillMaxWidth(), contentPadding = PaddingValues(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        state.recommendation?.let { rec ->
            item(key = "spec-rec") {
                Text(
                    "Meilleur canal: ${rec.recommendedChannel} (congestion ${rec.congestionScore}/100)",
                    style = MaterialTheme.typography.labelMedium,
                    color = ScreenOk,
                    modifier = Modifier.padding(horizontal = 2.dp)
                )
            }
        }
        if (state.channelReport != null) {
            item(key = "spec-stars") { ChannelStarBadgesRow(report = state.channelReport) }
        }
        item(key = "spec-canvas") {
            AnalyzerInfoCard {
                SpectrumChannelCanvas(state.spectrumBand, state.wifiSnapshot?.overlapCurves.orEmpty(), Modifier.fillMaxWidth().height(240.dp))
            }
        }
        if (state.rssiSeries.isNotEmpty()) {
            item(key = "spec-timeseries") {
                AnalyzerInfoCard {
                    Text("Historique RSSI", style = MaterialTheme.typography.labelSmall, color = ScreenTextMuted)
                    RssiTimeSeriesCanvas(state.rssiSeries, Modifier.fillMaxWidth().height(170.dp))
                }
            }
        }
    }
}

@Composable
private fun CellularTabContent(state: AnalyzerUiState, callbacks: AnalyzerNavigationCallbacks, modifier: Modifier = Modifier) {
    val cells = state.cellularSnapshot?.let { it.servingCells + it.neighborCells }.orEmpty()
    LazyColumn(modifier.fillMaxWidth(), contentPadding = PaddingValues(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        item(key = "cellular-panel") {
            CellularDetailPanel(
                snapshot = state.cellularSnapshot,
                floatingHudRunning = state.floatingHudRunning,
                overlayPermissionGranted = state.overlayPermissionGranted,
                onToggleFloatingHud = callbacks.onToggleFloatingHud,
                onOpenOverlaySettings = callbacks.onOpenOverlaySettings
            )
        }
        if (cells.isEmpty()) {
            item(key = "empty-cell") {
                Text(
                    "Cellulaire: ${state.cellularSnapshot?.availability?.name ?: "indisponible"}",
                    style = MaterialTheme.typography.bodySmall,
                    color = ScreenTextMuted,
                    modifier = Modifier.padding(8.dp)
                )
            }
        }
        items(cells) { cell: CellRecord ->
            AnalyzerInfoCard {
                Text(
                    "${cell.tech.name}${if (cell.isServing) " · SERVING" else ""} · ${cell.operator} · ${cell.primarySignalDbm ?: "--"} dBm · PCI ${cell.pci ?: "-"}",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    color = ScreenTextPrimary
                )
            }
        }
    }
}

@Composable
private fun BleTabContent(devices: List<BleDeviceRecord>, availabilityName: String, modifier: Modifier = Modifier) {
    LazyColumn(modifier.fillMaxWidth(), contentPadding = PaddingValues(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (devices.isEmpty()) {
            item(key = "empty-ble") {
                Text("BLE: $availabilityName", style = MaterialTheme.typography.bodySmall, color = ScreenTextMuted, modifier = Modifier.padding(12.dp))
            }
        }
        items(devices, key = { it.macAddress }) { dev ->
            AnalyzerInfoCard {
                Text(
                    "${dev.name ?: dev.vendor ?: dev.macAddress} · ${dev.rssiDbm} dBm · ~%.1fm".format(Locale.US, dev.estimatedDistanceMeters),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    color = ScreenTextPrimary
                )
            }
        }
    }
}

@Composable
private fun AnalyzerInfoCard(content: @Composable () -> Unit) {
    Surface(
        color = ScreenCardBg,
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.dp, ScreenCardBorder),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) { content() }
    }
}
