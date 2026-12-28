package com.example.wiprober.ui.features.settings

import android.content.Intent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Share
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
import com.example.wiprober.data.db.AppDatabase
import com.example.wiprober.data.db.SpeedtestMode
import com.example.wiprober.engine.network.SpeedtestEngine
import com.example.wiprober.engine.network.SpeedtestParsers
import com.example.wiprober.engine.network.SpeedtestPhase
import com.example.wiprober.engine.network.SpeedtestProgress
import com.example.wiprober.mapper.engine.MapperSettings
import com.example.wiprober.mapper.engine.PreflightReport
import com.example.wiprober.ui.features.analyzer.AnalyzerUiState
import com.example.wiprober.ui.features.dashboard.StatusDashboardUiState
import com.example.wiprober.ui.theme.MonoNumericStyle
import com.example.wiprober.ui.theme.PingLynxThemeTokens
import java.util.Locale
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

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
