package io.pinglynx.feature.discovery

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Lan
import androidx.compose.material.icons.rounded.NetworkPing
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Route
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.wiprober.ui.theme.MonoNumericStyle
import com.example.wiprober.ui.theme.PingLynxThemeTokens

/** Pure Compose M3 LAN `/24` Discovery screen with 9 category filters and host action dialog. */
@Composable
fun LanDiscoveryScreen(
    state: DiscoveryUiState,
    onCidrChange: (String) -> Unit,
    onSearchChange: (String) -> Unit,
    onSelectCategory: (DiscoveryFilterCategory?) -> Unit,
    onSelectTag: (String?) -> Unit,
    onStartScan: () -> Unit,
    onStopScan: () -> Unit,
    onSelectHost: (DiscoveredHostDto?) -> Unit,
    onOpenPing: (ip: String) -> Unit = {},
    onOpenTraceroute: (ip: String) -> Unit = {},
    onOpenPortScanner: (ip: String) -> Unit = {},
    onOpenWol: (mac: String) -> Unit = {},
    onOpenSsh: (ip: String) -> Unit = {},
    onOpenSnmp: (ip: String) -> Unit = {},
    onOpenMacOui: (mac: String) -> Unit = {},
    modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme
    val ext = PingLynxThemeTokens.colors
    val filtered = state.filteredHosts
    val progressFraction = remember(state.scannedCount, state.totalCount) {
        if (state.totalCount <= 0) 0f else (state.scannedCount.toFloat() / state.totalCount).coerceIn(0f, 1f)
    }

    Column(modifier.fillMaxSize().padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = state.cidr, onValueChange = onCidrChange, label = { Text("CIDR (/24)") },
                singleLine = true, enabled = !state.isScanning, modifier = Modifier.weight(1f)
            )
            Button(onClick = if (state.isScanning) onStopScan else onStartScan, modifier = Modifier.height(52.dp)) {
                Text(if (state.isScanning) "Stop" else "Scan")
            }
        }
        if (state.isScanning) {
            if (state.totalCount > 0) {
                LinearProgressIndicator(progress = { progressFraction }, modifier = Modifier.fillMaxWidth())
                Text("${state.scannedCount} / ${state.totalCount} hôtes analysés", style = MonoNumericStyle.copy(fontSize = 11.sp), color = ext.accentCyan)
            } else {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
        }
        OutlinedTextField(
            value = state.searchQuery, onValueChange = onSearchChange, singleLine = true,
            leadingIcon = { Icon(Icons.Rounded.Search, null, Modifier.size(18.dp)) },
            placeholder = { Text("Rechercher IP, nom, vendeur, MAC…") }, modifier = Modifier.fillMaxWidth()
        )
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            DiscoveryFilterCategory.entries.forEach { cat ->
                FilterChip(
                    selected = state.selectedCategory == cat, onClick = { onSelectCategory(cat) },
                    label = { Text(cat.label, style = MaterialTheme.typography.labelSmall) }
                )
            }
        }
        state.error?.let { Text(it, color = ext.statusError, style = MaterialTheme.typography.bodySmall) }
        Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
            Text("${filtered.size} / ${state.hosts.size} hôtes", style = MonoNumericStyle.copy(fontSize = 11.sp), color = cs.onSurfaceVariant)
            state.selectedTag?.let { activeTag ->
                AssistChip(onClick = { onSelectTag(null) }, label = { Text("Tag : $activeTag ×", style = MaterialTheme.typography.labelSmall) })
            }
        }
        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (filtered.isEmpty() && !state.isScanning) {
                item {
                    Surface(
                        color = cs.surfaceContainer, shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(0.8.dp, ext.hudBorder), modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(Modifier.padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Icon(Icons.Rounded.Lan, null, tint = cs.onSurfaceVariant)
                            Text(
                                if (state.hosts.isEmpty()) "Aucun hôte découvert. Lancez un scan LAN."
                                else "Aucun hôte ne correspond aux filtres actifs.",
                                style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant
                            )
                        }
                    }
                }
            }
            items(filtered, key = { it.ip }) { host -> HostSummaryCard(host) { onSelectHost(host) } }
        }
    }

    state.selectedHost?.let { host ->
        HostDetailDialog(
            host = host, onDismiss = { onSelectHost(null) },
            onSelectTag = { onSelectTag(it); onSelectHost(null) },
            onOpenPing = { onSelectHost(null); onOpenPing(host.ip) },
            onOpenTraceroute = { onSelectHost(null); onOpenTraceroute(host.ip) },
            onOpenPortScanner = { onSelectHost(null); onOpenPortScanner(host.ip) },
            onOpenWol = { onSelectHost(null); onOpenWol(host.mac.orEmpty()) },
            onOpenSsh = { onSelectHost(null); onOpenSsh(host.ip) },
            onOpenSnmp = { onSelectHost(null); onOpenSnmp(host.ip) },
            onOpenMacOui = { onSelectHost(null); onOpenMacOui(host.mac.orEmpty()) }
        )
    }
}

@Composable
private fun HostSummaryCard(host: DiscoveredHostDto, onClick: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    val ext = PingLynxThemeTokens.colors
    Surface(
        color = cs.surfaceContainer, shape = RoundedCornerShape(10.dp),
        border = BorderStroke(0.8.dp, ext.hudBorder), onClick = onClick, modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                Text(host.ip, style = MonoNumericStyle.copy(fontSize = 13.sp, fontWeight = FontWeight.Bold), color = cs.onSurface)
                Text(
                    host.rttMs?.let { "%.1f ms".format(it) } ?: host.vendor.ifBlank { host.mac.orEmpty() },
                    style = MonoNumericStyle.copy(fontSize = 11.sp),
                    color = if (host.rttMs != null) ext.statusOk else cs.onSurfaceVariant,
                    maxLines = 1, overflow = TextOverflow.Ellipsis
                )
            }
            val title = listOfNotNull(
                host.hostname.ifBlank { null }, host.deviceTypeLabel.ifBlank { null },
                host.vendor.takeIf { host.rttMs != null && it.isNotBlank() }
            ).joinToString(" · ")
            if (title.isNotEmpty()) Text(title, style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val meta = listOfNotNull(
                host.mac?.takeIf { it.isNotBlank() },
                host.openPorts.takeIf { it.isNotEmpty() }?.sorted()?.joinToString(",", prefix = ":"),
                host.discoveredBy.takeIf { it.isNotEmpty() }?.joinToString("/") { it.name }
            ).joinToString(" · ")
            if (meta.isNotEmpty()) Text(meta, style = MonoNumericStyle.copy(fontSize = 10.sp), color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun HostDetailDialog(
    host: DiscoveredHostDto, onDismiss: () -> Unit, onSelectTag: (String) -> Unit,
    onOpenPing: () -> Unit, onOpenTraceroute: () -> Unit, onOpenPortScanner: () -> Unit,
    onOpenWol: () -> Unit, onOpenSsh: () -> Unit, onOpenSnmp: () -> Unit, onOpenMacOui: () -> Unit
) {
    val info = buildString {
        append("IP : ${host.ip}")
        host.mac?.takeIf { it.isNotBlank() }?.let { append("\nMAC : $it") }
        if (host.vendor.isNotBlank()) append("\nVendeur : ${host.vendor}")
        append("\nType : ${host.deviceTypeLabel.ifBlank { host.category.name }}")
        host.rttMs?.let { append("\nRTT : %.1f ms".format(it)) }
        if (host.openPorts.isNotEmpty()) append("\nPorts : ${host.openPorts.sorted().joinToString(", ")}")
    }
    AlertDialog(
        onDismissRequest = onDismiss, title = { Text(host.hostname.ifBlank { host.ip }) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(info, style = MonoNumericStyle.copy(fontSize = 11.sp), color = MaterialTheme.colorScheme.onSurface)
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    AssistChip(onOpenPing, { Text("Ping") }, leadingIcon = { Icon(Icons.Rounded.NetworkPing, null, Modifier.size(16.dp)) })
                    AssistChip(onOpenTraceroute, { Text("Traceroute") }, leadingIcon = { Icon(Icons.Rounded.Route, null, Modifier.size(16.dp)) })
                    AssistChip(onOpenPortScanner, { Text("Ports") }, leadingIcon = { Icon(Icons.Rounded.Security, null, Modifier.size(16.dp)) })
                    AssistChip(onOpenSsh, { Text("SSH") }, leadingIcon = { Icon(Icons.Rounded.Terminal, null, Modifier.size(16.dp)) })
                    AssistChip(onOpenSnmp, { Text("SNMP") })
                    if (!host.mac.isNullOrBlank()) {
                        AssistChip(onOpenWol, { Text("WOL") }, leadingIcon = { Icon(Icons.Rounded.PowerSettingsNew, null, Modifier.size(16.dp)) })
                        AssistChip(onOpenMacOui, { Text("MAC/OUI") })
                    }
                }
                if (host.serviceTags.isNotEmpty()) {
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        host.serviceTags.sorted().forEach { tag ->
                            AssistChip({ onSelectTag(tag) }, { Text(tag, style = MaterialTheme.typography.labelSmall) })
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onDismiss) { Text("Fermer") } }
    )
}
