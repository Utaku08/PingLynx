package io.pinglynx.feature.speedtest

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.wiprober.data.db.SpeedtestMode
import com.example.wiprober.data.db.SpeedtestRecord
import com.example.wiprober.ui.theme.MonoNumericStyle
import com.example.wiprober.ui.theme.PingLynxThemeTokens
import java.util.Locale

/** Pure Compose M3 screen for WAN Speedtest & LAN `iperf3` (zero engine/DB instantiation). */
@Composable
fun SpeedtestScreen(
    state: SpeedtestUiState,
    onSelectMode: (SpeedtestMode) -> Unit,
    onLanHostChange: (String) -> Unit,
    onStart: () -> Unit,
    onCancel: () -> Unit,
    onShare: (SpeedtestRecord) -> Unit = {},
    onDeleteHistory: (Long) -> Unit = {},
    onOpenSettings: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme
    val ext = PingLynxThemeTokens.colors
    val p = state.progress
    val displayedError = state.lastError ?: p?.error

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .padding(bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text("Speedtest WAN & iperf3 LAN", style = MaterialTheme.typography.titleMedium)
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (state.ssid.isNotBlank()) {
                    Text(
                        state.ssid,
                        style = MonoNumericStyle.copy(fontSize = 11.sp),
                        color = cs.primary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                if (onOpenSettings != null) {
                    IconButton(onClick = onOpenSettings) {
                        Icon(Icons.Rounded.Settings, contentDescription = "Paramètres Speedtest")
                    }
                }
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(
                selected = state.mode == SpeedtestMode.WAN,
                onClick = { if (!state.isRunning) onSelectMode(SpeedtestMode.WAN) },
                label = { Text("WAN") }
            )
            FilterChip(
                selected = state.mode == SpeedtestMode.IPERF3_LAN,
                onClick = { if (!state.isRunning) onSelectMode(SpeedtestMode.IPERF3_LAN) },
                label = { Text("LAN iperf3") }
            )
        }

        if (state.mode == SpeedtestMode.IPERF3_LAN) {
            OutlinedTextField(
                value = state.lanHost,
                onValueChange = onLanHostChange,
                label = { Text("IP / hôte serveur iperf3") },
                singleLine = true,
                enabled = !state.isRunning,
                modifier = Modifier.fillMaxWidth()
            )
        }

        Surface(
            color = cs.surfaceContainer,
            shape = PingLynxThemeTokens.shapes.medium,
            border = BorderStroke(0.8.dp, ext.hudBorder),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    String.format(Locale.US, "%.1f Mbps", p?.currentMbps ?: p?.downloadMbps ?: 0.0),
                    style = MonoNumericStyle.copy(fontSize = 28.sp, fontWeight = FontWeight.Bold),
                    color = cs.primary
                )
                Text(
                    p?.phase?.label ?: "Prêt",
                    style = MaterialTheme.typography.labelSmall,
                    color = cs.onSurfaceVariant
                )
                if (state.isRunning) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                displayedError?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = ext.statusError)
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        "Ping ${String.format(Locale.US, "%.1f", p?.pingMs ?: 0.0)} ms",
                        style = MonoNumericStyle.copy(fontSize = 11.sp)
                    )
                    Text(
                        "Jitter ${String.format(Locale.US, "%.1f", p?.jitterMs ?: 0.0)} ms",
                        style = MonoNumericStyle.copy(fontSize = 11.sp)
                    )
                    Text(
                        "↓${String.format(Locale.US, "%.1f", p?.downloadMbps ?: 0.0)}",
                        style = MonoNumericStyle.copy(fontSize = 11.sp),
                        color = ext.accentCyan
                    )
                    Text(
                        "↑${String.format(Locale.US, "%.1f", p?.uploadMbps ?: 0.0)}",
                        style = MonoNumericStyle.copy(fontSize = 11.sp),
                        color = ext.accentEmerald
                    )
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Button(
                onClick = { if (state.isRunning) onCancel() else onStart() },
                modifier = Modifier.weight(1f).height(46.dp)
            ) {
                Text(if (state.isRunning) "Arrêter" else "Lancer")
            }
            p?.savedRecord?.let { rec ->
                OutlinedButton(
                    onClick = { onShare(rec) },
                    modifier = Modifier.height(46.dp)
                ) {
                    Icon(Icons.Rounded.Share, contentDescription = "Partager")
                }
            }
        }

        if (state.history.isNotEmpty()) {
            Text(
                "Historique récent",
                style = MaterialTheme.typography.labelMedium,
                color = cs.onSurfaceVariant
            )
            state.history.take(4).forEach { r ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        "${if (r.mode == SpeedtestMode.IPERF3_LAN) "LAN" else "WAN"} · ${r.targetHost.ifBlank { r.ssid }}",
                        style = MaterialTheme.typography.labelSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    Text(
                        String.format(Locale.US, "↓%.1f ↑%.1f Mbps", r.downloadMbps, r.uploadMbps),
                        style = MonoNumericStyle.copy(fontSize = 11.sp),
                        color = cs.onSurface
                    )
                    if (r.id > 0L) {
                        IconButton(onClick = { onDeleteHistory(r.id) }) {
                            Icon(
                                Icons.Rounded.DeleteOutline,
                                contentDescription = "Supprimer",
                                tint = cs.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }
    }
}
