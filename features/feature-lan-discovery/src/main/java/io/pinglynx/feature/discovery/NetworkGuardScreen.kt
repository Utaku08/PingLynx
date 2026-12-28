package io.pinglynx.feature.discovery

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.wiprober.core.engine.EngineState
import com.example.wiprober.core.engine.RemediationAction
import com.example.wiprober.ui.theme.MonoNumericStyle
import com.example.wiprober.ui.theme.PingLynxThemeTokens
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private enum class GuardFilter(val label: String) {
    ALL("Tous"), KNOWN("Connu"), WATCHED("Surveillé"), UNKNOWN("Inconnu")
}

/** Pure Compose M3 Network Guard screen driven exclusively by [GuardUiState] and callbacks. */
@Composable
fun NetworkGuardScreen(
    state: GuardUiState,
    onRefresh: () -> Unit,
    onSetTrust: (key: String, trust: TrustStatus) -> Unit,
    onSetWatched: (key: String, watched: Boolean) -> Unit,
    onRenameDevice: (key: String, label: String) -> Unit,
    onSetSchedule: (enabled: Boolean, intervalMinutes: Int) -> Unit,
    onInspectIp: (ip: String) -> Unit = {},
    onRemediation: ((RemediationAction) -> Unit)? = null,
    onBack: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme
    val ext = PingLynxThemeTokens.colors
    var filter by remember { mutableStateOf(GuardFilter.ALL) }
    var renameTarget by remember { mutableStateOf<KnownDeviceDto?>(null) }
    var renameInput by remember { mutableStateOf("") }
    val timeFmt = remember { SimpleDateFormat("dd/MM HH:mm", Locale.getDefault()) }

    val filteredDevices = remember(state.devices, filter) {
        when (filter) {
            GuardFilter.ALL -> state.devices
            GuardFilter.KNOWN -> state.devices.filter { it.trust == TrustStatus.TRUSTED }
            GuardFilter.WATCHED -> state.devices.filter { it.watched }
            GuardFilter.UNKNOWN -> state.devices.filter { it.trust == TrustStatus.UNKNOWN }
        }
    }
    val alertDevices = remember(state.devices) { state.devices.filter { !it.isOnline || it.trust == TrustStatus.UNKNOWN }.take(8) }

    Column(modifier.fillMaxSize().background(cs.background)) {
        DiscoveryToolTopBar(title = "Network Guard", onBack = onBack)
        Column(Modifier.weight(1f).fillMaxWidth().padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            (state.engineState as? EngineState.Degraded)?.let { degraded ->
                Surface(
                    color = ext.statusWarn.copy(alpha = 0.14f), shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(0.8.dp, ext.statusWarn.copy(alpha = 0.6f)), modifier = Modifier.fillMaxWidth()
                ) {
                    Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(Icons.Rounded.WarningAmber, null, tint = ext.statusWarn, modifier = Modifier.size(18.dp))
                        Column(Modifier.weight(1f)) {
                            Text("Notifications dégradées (POST_NOTIFICATIONS)", style = MaterialTheme.typography.labelMedium, color = ext.statusWarn)
                            Text(degraded.reason, style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                        }
                        degraded.remediation?.let { act -> onRemediation?.let { h -> TextButton({ h(act) }) { Text("Corriger") } } }
                    }
                }
            }

            Surface(
                color = cs.surfaceContainer, shape = RoundedCornerShape(12.dp),
                border = BorderStroke(0.8.dp, ext.hudBorder), modifier = Modifier.fillMaxWidth()
            ) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Rounded.Shield, null, tint = if (state.isScheduled) ext.statusOk else cs.onSurfaceVariant, modifier = Modifier.size(20.dp))
                        Spacer(Modifier.width(8.dp))
                        Column(Modifier.weight(1f)) {
                            Text("Surveillance réseau", style = MaterialTheme.typography.titleSmall)
                            Text(
                                if (state.isScheduled) "Actif · toutes les ${state.scheduleIntervalMinutes} min" else "Surveillance périodique inactive",
                                style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant
                            )
                        }
                        Switch(state.isScheduled, { onSetSchedule(it, state.scheduleIntervalMinutes) })
                    }
                    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(5, 15, 30, 60).forEach { mins ->
                            FilterChip(state.scheduleIntervalMinutes == mins, { onSetSchedule(state.isScheduled, mins) }, { Text("${mins}m", style = MaterialTheme.typography.labelSmall) })
                        }
                        FilledTonalButton(onRefresh, enabled = !state.isRefreshing, modifier = Modifier.height(34.dp), contentPadding = PaddingValues(horizontal = 10.dp)) {
                            Text(if (state.isRefreshing) "Scan…" else "Scanner", style = MaterialTheme.typography.labelSmall)
                        }
                    }
                    if (state.lastScanMs > 0L) {
                        Text("Dernier scan : ${timeFmt.format(Date(state.lastScanMs))} · ${state.newDeviceCount} nouveau(x)", style = MonoNumericStyle.copy(fontSize = 10.sp), color = cs.onSurfaceVariant)
                    }
                }
            }

            state.error?.let { Text(it, color = ext.statusError, style = MaterialTheme.typography.bodySmall) }

            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                GuardFilter.entries.forEach { f ->
                    val count = when (f) {
                        GuardFilter.ALL -> state.devices.size
                        GuardFilter.KNOWN -> state.devices.count { it.trust == TrustStatus.TRUSTED }
                        GuardFilter.WATCHED -> state.devices.count { it.watched }
                        GuardFilter.UNKNOWN -> state.devices.count { it.trust == TrustStatus.UNKNOWN }
                    }
                    FilterChip(filter == f, { filter = f }, { Text("${f.label} ($count)", style = MaterialTheme.typography.labelSmall) })
                }
            }

            LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (filteredDevices.isEmpty()) {
                    item { Text("Aucun appareil enregistré pour ce filtre.", style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant, modifier = Modifier.padding(12.dp)) }
                }
                items(filteredDevices, key = { it.key }) { d ->
                    GuardDeviceCard(
                        device = d, timeFmt = timeFmt, onInspect = { onInspectIp(d.ip) },
                        onToggleTrust = { onSetTrust(d.key, if (d.trust == TrustStatus.TRUSTED) TrustStatus.UNKNOWN else TrustStatus.TRUSTED) },
                        onToggleWatch = { onSetWatched(d.key, !d.watched) },
                        onRename = { renameTarget = d; renameInput = d.label }
                    )
                }
                if (alertDevices.isNotEmpty()) {
                    item {
                        Text("Journal d'événements (${alertDevices.size})", style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp, bottom = 2.dp))
                    }
                    items(alertDevices, key = { "ev_${it.key}" }) { ev ->
                        val evColor = if (!ev.isOnline) ext.statusError else ext.statusWarn
                        Surface(
                            color = cs.surfaceContainerLow, shape = RoundedCornerShape(8.dp),
                            border = BorderStroke(0.6.dp, evColor.copy(alpha = 0.45f)), modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(Modifier.padding(horizontal = 10.dp, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Box(Modifier.size(7.dp).clip(CircleShape).background(evColor))
                                Column(Modifier.weight(1f)) {
                                    Text(if (!ev.isOnline) "Hors ligne : ${ev.label.ifBlank { ev.ip }}" else "Inconnu : ${ev.label.ifBlank { ev.ip }}", style = MaterialTheme.typography.labelMedium)
                                    Text("${ev.ip}${ev.mac?.let { " · $it" }.orEmpty()}", style = MonoNumericStyle.copy(fontSize = 10.sp), color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    renameTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { renameTarget = null }, title = { Text("Renommer l'appareil") },
            text = { OutlinedTextField(renameInput, { renameInput = it.take(64) }, singleLine = true, label = { Text(target.ip) }) },
            confirmButton = { TextButton({ val lbl = renameInput.trim(); renameTarget = null; onRenameDevice(target.key, lbl) }) { Text("Enregistrer") } },
            dismissButton = { TextButton({ renameTarget = null }) { Text("Annuler") } }
        )
    }
}

@Composable
private fun GuardDeviceCard(
    device: KnownDeviceDto, timeFmt: SimpleDateFormat,
    onInspect: () -> Unit, onToggleTrust: () -> Unit, onToggleWatch: () -> Unit, onRename: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val ext = PingLynxThemeTokens.colors
    val statusColor = when {
        !device.isOnline -> ext.statusError
        device.watched -> ext.accentCyan
        device.trust == TrustStatus.TRUSTED -> ext.statusOk
        else -> ext.statusWarn
    }
    Surface(
        color = cs.surfaceContainer, shape = RoundedCornerShape(10.dp),
        border = BorderStroke(0.8.dp, ext.hudBorder), onClick = onInspect, modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Box(Modifier.size(8.dp).clip(CircleShape).background(statusColor))
                Text(device.label.ifBlank { device.vendor }.ifBlank { device.ip }, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                Text(if (device.isOnline) "En ligne" else "Hors ligne", style = MonoNumericStyle.copy(fontSize = 10.sp), color = if (device.isOnline) ext.statusOk else ext.statusError)
            }
            Text(
                "${device.ip}${device.mac?.let { " · $it" }.orEmpty()}${if (device.lastSeenMs > 0L) " · ${timeFmt.format(Date(device.lastSeenMs))}" else ""}",
                style = MonoNumericStyle.copy(fontSize = 10.sp), color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis
            )
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                AssistChip(onToggleTrust, { Text(if (device.trust == TrustStatus.TRUSTED) "Connu" else "Marquer connu", style = MaterialTheme.typography.labelSmall) }, leadingIcon = { Icon(Icons.Rounded.CheckCircle, null, Modifier.size(16.dp)) })
                AssistChip(onToggleWatch, { Text(if (device.watched) "Surveillé" else "Surveiller", style = MaterialTheme.typography.labelSmall) }, leadingIcon = { Icon(Icons.Rounded.NotificationsActive, null, Modifier.size(16.dp)) })
                AssistChip(onRename, { Text("Renommer", style = MaterialTheme.typography.labelSmall) }, leadingIcon = { Icon(Icons.Rounded.Edit, null, Modifier.size(16.dp)) })
            }
        }
    }
}
