package com.example.wiprober.ui.features.dashboard

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.wiprober.WifiRadioModel
import com.example.wiprober.engine.integrations.UnifiApEnrichment
import com.example.wiprober.mapper.engine.DashboardMode
import com.example.wiprober.mapper.engine.QuickActionId
import com.example.wiprober.ui.theme.MonoNumericStyle
import com.example.wiprober.ui.theme.PingLynxThemeTokens
import com.example.wiprober.ui.theme.RfColorRamp
import java.util.Locale

/**
 * 100% Compose M3 dual dashboard (`SIMPLE` / `PRO`) featuring:
 * - Persisted Simple / Pro toggle
 * - Live Router Stability % meter (rolling RTT / jitter / loss / RSSI variance)
 * - Customizable & reorderable Quick Actions strip
 */
@Composable
fun StatusDashboardScreen(
    state: StatusDashboardUiState,
    unifiEnrichments: Map<String, UnifiApEnrichment> = emptyMap(),
    onSetMode: (DashboardMode) -> Unit,
    onRefresh: () -> Unit,
    onQuickAction: (QuickActionId) -> Unit,
    onTogglePinAction: (QuickActionId) -> Unit,
    onMoveAction: (QuickActionId, Int) -> Unit,
    modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme
    val ext = PingLynxThemeTokens.colors
    val link = state.snapshot?.activeLink
    val isPro = state.dashboardMode == DashboardMode.PRO
    var showCustomize by remember { mutableStateOf(false) }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        // Dual Simple / Pro mode toggle + refresh
        item {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FilterChip(
                    selected = !isPro,
                    onClick = { onSetMode(DashboardMode.SIMPLE) },
                    leadingIcon = { Icon(Icons.Rounded.Dashboard, null, Modifier.size(16.dp)) },
                    label = { Text("Simple") }
                )
                FilterChip(
                    selected = isPro,
                    onClick = { onSetMode(DashboardMode.PRO) },
                    leadingIcon = { Icon(Icons.Rounded.Tune, null, Modifier.size(16.dp)) },
                    label = { Text("Pro") }
                )
                Spacer(Modifier.weight(1f))
                IconButton(onClick = onRefresh, modifier = Modifier.size(40.dp)) {
                    Icon(Icons.Rounded.Refresh, contentDescription = "Actualiser")
                }
            }
        }

        state.statusMessage?.let { msg ->
            item {
                DashboardCard {
                    Text(msg, color = ext.statusWarn, style = MaterialTheme.typography.bodySmall)
                }
            }
        }

        // Active Wi-Fi KPI card
        item {
            DashboardCard {
                Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            link?.ssid?.ifBlank { "Wi-Fi" } ?: "Non connecté",
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (link != null) {
                            Text(
                                "${RfColorRamp.qualityLabel(link.rssiDbm)} · ${link.generation.label}",
                                style = MaterialTheme.typography.labelSmall,
                                color = cs.onSurfaceVariant
                            )
                        }
                    }
                    Text(
                        link?.let { "${it.rssiDbm} dBm" } ?: "-- dBm",
                        style = MonoNumericStyle.copy(fontSize = 22.sp, fontWeight = FontWeight.Bold),
                        color = link?.let { RfColorRamp.dbmToColor(it.rssiDbm.toDouble(), ext.heatmapPalette) } ?: cs.onSurfaceVariant
                    )
                }
                if (link != null) {
                    LinearProgressIndicator(
                        progress = { RfColorRamp.normalize(link.rssiDbm.toDouble()) },
                        modifier = Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(4.dp)),
                        color = RfColorRamp.dbmToColor(link.rssiDbm.toDouble(), ext.heatmapPalette),
                        trackColor = cs.surfaceContainerHigh
                    )
                    Text(
                        "Canal ${link.channel ?: "-"} (${link.channelWidthMhz ?: "-"} MHz) · ${link.txLinkSpeedMbps}/${link.rxLinkSpeedMbps} Mbps",
                        style = MonoNumericStyle.copy(fontSize = 11.sp),
                        color = cs.onSurfaceVariant
                    )
                    if (isPro) {
                        Text(
                            "BSSID ${link.bssid ?: "-"}${link.vendor?.let { " · $it" }.orEmpty()}",
                            style = MonoNumericStyle.copy(fontSize = 11.sp),
                            color = cs.onSurfaceVariant
                        )
                        link.bssid?.let { WifiRadioModel.normalizeBssid(it) }?.let { unifiEnrichments[it] }?.let { u ->
                            val label = listOfNotNull(
                                u.apName.ifBlank { null },
                                u.uplinkPort?.let { "P$it" },
                                u.poeWatts?.let { String.format(Locale.US, "%.1fW", it) },
                                (u.vapClientCount ?: u.apTotalClients)?.let { "${it}c" }
                            ).joinToString(" · ")
                            if (label.isNotBlank()) {
                                Text(label, style = MonoNumericStyle.copy(fontSize = 10.sp), color = ext.accentCyan)
                            }
                        }
                    }
                }
            }
        }

        // Live Router Stability % meter
        item {
            val st = state.stability
            val stColor = when {
                st.scorePct >= 88 -> ext.statusOk
                st.scorePct >= 72 -> ext.accentCyan
                st.scorePct >= 50 -> ext.statusWarn
                else -> ext.statusError
            }
            DashboardCard {
                Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                    Column {
                        Text("Stabilité Routeur", style = MaterialTheme.typography.titleSmall)
                        Text(st.label, style = MaterialTheme.typography.labelSmall, color = stColor)
                    }
                    Text(
                        if (link != null) "${st.scorePct}%" else "--%",
                        style = MonoNumericStyle.copy(fontSize = 24.sp, fontWeight = FontWeight.Bold),
                        color = if (link != null) stColor else cs.onSurfaceVariant
                    )
                }
                LinearProgressIndicator(
                    progress = { if (link != null) (st.scorePct / 100f).coerceIn(0f, 1f) else 0f },
                    modifier = Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(4.dp)),
                    color = stColor,
                    trackColor = cs.surfaceContainerHigh
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    StabilityStat("RTT", st.avgRttMs?.let { String.format(Locale.US, "%.1fms", it) } ?: "—")
                    StabilityStat("Jitter", st.jitterMs?.let { String.format(Locale.US, "%.1fms", it) } ?: "—")
                    StabilityStat("σ RSSI", st.rssiStdDevDb?.let { String.format(Locale.US, "%.1fdB", it) } ?: "—")
                    StabilityStat("Perte", String.format(Locale.US, "%.0f%%", st.lossPct))
                }
            }
        }

        // Pro network & gateway details
        if (link != null && isPro) {
            item {
                DashboardCard {
                    Text("Réseau & Passerelle", style = MaterialTheme.typography.titleSmall)
                    Text("IP ${link.localIp ?: "-"}/${link.prefixLength ?: "-"} · GW ${link.gatewayIp ?: "-"}", style = MonoNumericStyle.copy(fontSize = 12.sp))
                    Text("DNS ${link.dnsServers.joinToString(", ").ifEmpty { "-" }}", style = MonoNumericStyle.copy(fontSize = 11.sp), color = cs.onSurfaceVariant)
                    val probe = link.gatewayProbe
                    Text(
                        "Probe RTT ${probe.rttMs?.let { "%.1f ms".format(Locale.US, it) } ?: "-"} · Jitter ${probe.jitterMs?.let { "%.1f ms".format(Locale.US, it) } ?: "-"} · Loss %.0f%%".format(Locale.US, probe.packetLossPct),
                        style = MonoNumericStyle.copy(fontSize = 11.sp),
                        color = if (probe.reachable) ext.statusOk else ext.statusWarn
                    )
                }
            }
        }

        state.snapshot?.stickyClientAlert?.let { alert ->
            item {
                DashboardCard {
                    Text(
                        "Client collant: ${alert.betterBssid} (+${alert.gainDbm} dB, ch ${alert.betterChannel ?: "-"})",
                        style = MaterialTheme.typography.bodySmall,
                        color = ext.statusWarn
                    )
                }
            }
        }

        // Customizable Quick Actions strip
        item {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                    Text("Actions rapides", style = MaterialTheme.typography.titleSmall)
                    TextButton(onClick = { showCustomize = true }) {
                        Icon(Icons.Rounded.Edit, null, Modifier.size(14.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Personnaliser", style = MaterialTheme.typography.labelSmall)
                    }
                }
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    state.pinnedQuickActions.forEach { action ->
                        Surface(
                            color = cs.surfaceContainer,
                            shape = PingLynxThemeTokens.shapes.medium,
                            border = BorderStroke(0.8.dp, ext.hudBorder),
                            modifier = Modifier.clickable { onQuickAction(action) }
                        ) {
                            Row(
                                Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Icon(actionIcon(action), null, tint = ext.accentCyan, modifier = Modifier.size(18.dp))
                                Text(action.label, style = MaterialTheme.typography.labelMedium, maxLines = 1)
                            }
                        }
                    }
                }
            }
        }
    }

    if (showCustomize) {
        CustomizeQuickActionsDialog(
            pinned = state.pinnedQuickActions,
            onTogglePin = onTogglePinAction,
            onMove = onMoveAction,
            onDismiss = { showCustomize = false }
        )
    }
}

@Composable
private fun CustomizeQuickActionsDialog(
    pinned: List<QuickActionId>,
    onTogglePin: (QuickActionId) -> Unit,
    onMove: (QuickActionId, Int) -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Personnaliser les actions") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                pinned.forEachIndexed { idx, action ->
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Icon(actionIcon(action), null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(action.label, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                        IconButton(onClick = { onMove(action, -1) }, enabled = idx > 0, modifier = Modifier.size(32.dp)) {
                            Icon(Icons.Rounded.ArrowUpward, contentDescription = "Monter", modifier = Modifier.size(16.dp))
                        }
                        IconButton(onClick = { onMove(action, 1) }, enabled = idx < pinned.lastIndex, modifier = Modifier.size(32.dp)) {
                            Icon(Icons.Rounded.ArrowDownward, contentDescription = "Descendre", modifier = Modifier.size(16.dp))
                        }
                        IconButton(onClick = { onTogglePin(action) }, enabled = pinned.size > 1, modifier = Modifier.size(32.dp)) {
                            Icon(Icons.Rounded.Close, contentDescription = "Retirer", modifier = Modifier.size(16.dp))
                        }
                    }
                }
                val unpinned = QuickActionId.entries.filterNot { it in pinned }
                if (unpinned.isNotEmpty()) {
                    HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                    Text("Disponibles", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    unpinned.forEach { action ->
                        Row(
                            Modifier.fillMaxWidth().clickable { onTogglePin(action) }.padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(Icons.Rounded.Add, null, tint = PingLynxThemeTokens.colors.accentEmerald, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(action.label, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Terminer") } }
    )
}

@Composable
private fun StabilityStat(label: String, value: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(value, style = MonoNumericStyle.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold))
        Text(label, style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp), color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun DashboardCard(content: @Composable ColumnScope.() -> Unit) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = PingLynxThemeTokens.shapes.medium,
        border = BorderStroke(0.8.dp, PingLynxThemeTokens.colors.hudBorder),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp), content = content)
    }
}

private fun actionIcon(action: QuickActionId): ImageVector = when (action) {
    QuickActionId.SMART_DIAGNOSE -> Icons.Rounded.HealthAndSafety
    QuickActionId.ESX_PROJECTS -> Icons.Rounded.FolderOpen
    QuickActionId.DEEP_SCAN -> Icons.Rounded.Radar
    QuickActionId.SPEEDTEST -> Icons.Rounded.Speed
    QuickActionId.PRIVACY_SHIELD -> Icons.Rounded.Shield
    QuickActionId.PINGLYNX_AI -> Icons.Rounded.AutoAwesome
}
