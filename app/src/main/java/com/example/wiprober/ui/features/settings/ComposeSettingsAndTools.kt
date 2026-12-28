package com.example.wiprober.ui.features.settings

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.example.wiprober.mapper.engine.PreflightReport
import com.example.wiprober.ui.features.analyzer.AnalyzerUiState
import io.pinglynx.feature.dashboard.StatusDashboardUiState
import com.example.wiprober.ui.theme.PingLynxThemeTokens
import java.util.Locale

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
