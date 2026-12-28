package io.pinglynx.feature.discovery

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.wiprober.ui.theme.MonoNumericStyle
import com.example.wiprober.ui.theme.PingLynxThemeTokens

private enum class PortScanPreset(val label: String, val ports: List<Int>) {
    INFRA("Infra", listOf(21, 22, 23, 53, 80, 123, 139, 161, 443, 445, 554, 631, 3389, 8080, 8443)),
    LOW("1..256", (1..256).toList()),
    STD("1..1024", (1..1024).toList()),
    CUSTOM("Perso", emptyList())
}

/** Pure Compose M3 3-state TCP Port Scanner screen. */
@Composable
fun PortScannerToolScreen(
    state: DiscoveryToolsUiState, initialIp: String = "",
    onStartScan: (ip: String, ports: List<Int>) -> Unit,
    onStopScan: () -> Unit, onBack: () -> Unit = {}, modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme; val ext = PingLynxThemeTokens.colors
    var targetIp by remember(initialIp) { mutableStateOf(state.portScanTarget.ifBlank { initialIp.ifBlank { "192.168.1.1" } }) }
    var preset by remember { mutableStateOf(PortScanPreset.INFRA) }
    var minPort by remember { mutableStateOf("1") }
    var maxPort by remember { mutableStateOf("1024") }
    val progress = remember(state.portScanScanned, state.portScanTotal) {
        if (state.portScanTotal <= 0) 0f else (state.portScanScanned.toFloat() / state.portScanTotal).coerceIn(0f, 1f)
    }

    Column(modifier.fillMaxSize().background(cs.background)) {
        DiscoveryToolTopBar("Port Scanner TCP (3-états)", onBack = { onStopScan(); onBack() })
        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item {
                DiscoveryToolSectionCard("Cible & Plage") {
                    OutlinedTextField(targetIp, { targetIp = it }, label = { Text("Adresse IPv4") }, singleLine = true, enabled = !state.isPortScanning, modifier = Modifier.fillMaxWidth())
                    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        PortScanPreset.entries.forEach { p -> FilterChip(preset == p, { if (!state.isPortScanning) preset = p }, { Text(p.label) }) }
                    }
                    if (preset == PortScanPreset.CUSTOM) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(minPort, { minPort = it.filter(Char::isDigit).take(5) }, label = { Text("Port min") }, singleLine = true, enabled = !state.isPortScanning, modifier = Modifier.weight(1f))
                            OutlinedTextField(maxPort, { maxPort = it.filter(Char::isDigit).take(5) }, label = { Text("Port max") }, singleLine = true, enabled = !state.isPortScanning, modifier = Modifier.weight(1f))
                        }
                    }
                    Button(
                        onClick = {
                            if (state.isPortScanning) onStopScan() else {
                                val ports = if (preset == PortScanPreset.CUSTOM) {
                                    val lo = (minPort.toIntOrNull() ?: 1).coerceIn(1, 65535)
                                    val hi = (maxPort.toIntOrNull() ?: lo).coerceIn(lo, 65535)
                                    (lo..hi).toList()
                                } else preset.ports
                                onStartScan(targetIp.trim(), ports)
                            }
                        },
                        modifier = Modifier.fillMaxWidth().height(46.dp)
                    ) { Text(if (state.isPortScanning) "Arrêter" else "Scanner") }
                }
            }
            if (state.isPortScanning || state.portScanComplete || state.portScanError != null || state.openPorts.isNotEmpty()) {
                item {
                    val closed = (state.portScanScanned - state.openPorts.size).coerceAtLeast(0)
                    DiscoveryToolSectionCard("Résumé · ${state.portScanTarget.ifBlank { targetIp }}") {
                        if (state.isPortScanning && state.portScanTotal > 0) LinearProgressIndicator({ progress }, Modifier.fillMaxWidth())
                        state.portScanError?.let { Text(it, color = ext.statusError, style = MaterialTheme.typography.bodySmall) }
                        Text("${state.portScanScanned}/${state.portScanTotal} · OPEN ${state.openPorts.size} · CLOSED/FILTERED $closed", style = MonoNumericStyle.copy(fontSize = 11.sp), color = if (state.openPorts.isNotEmpty()) ext.statusOk else cs.onSurfaceVariant)
                    }
                }
            }
            items(state.openPorts, key = { it.port }) { port ->
                DiscoveryToolSectionCard(":${port.port}  ${port.serviceName}") {
                    Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween) {
                        Text("OPEN", style = MonoNumericStyle.copy(fontSize = 11.sp, fontWeight = FontWeight.Bold), color = ext.statusOk)
                        Text("${port.latencyMs} ms", style = MonoNumericStyle.copy(fontSize = 11.sp), color = cs.onSurfaceVariant)
                    }
                    if (port.banner.isNotBlank()) Text(port.banner, style = MonoNumericStyle.copy(fontSize = 10.sp), color = cs.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

/** Pure Compose M3 opt-in IP Geolocation & RDAP summary screen. */
@Composable
fun IpGeoToolScreen(
    state: DiscoveryToolsUiState, initialQuery: String = "",
    onQueryChange: (String) -> Unit, onOptInChange: (Boolean) -> Unit,
    onLookup: () -> Unit, onBack: () -> Unit = {}, modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme; val ext = PingLynxThemeTokens.colors
    LaunchedEffect(initialQuery) { if (initialQuery.isNotBlank() && state.ipGeoQuery.isBlank()) onQueryChange(initialQuery) }
    Column(modifier.fillMaxSize().background(cs.background)) {
        DiscoveryToolTopBar("IP Geolocation / RDAP (Opt-in)", onBack = onBack)
        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item {
                DiscoveryToolSectionCard("IP publique ou domaine") {
                    OutlinedTextField(state.ipGeoQuery, onQueryChange, label = { Text("IP publique ou ASN (ex: 1.1.1.1)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf("1.1.1.1", "8.8.8.8", "9.9.9.9", "AS15169").forEach { s -> AssistChip({ onQueryChange(s) }, { Text(s) }) }
                    }
                    Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                        Text("Autoriser requête externe RDAP/Geo (opt-in)", style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                        Switch(state.ipGeoOptIn, onOptInChange)
                    }
                    Text("Hors ligne par défaut. Les requêtes réseau exigent un opt-in explicite.", style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant)
                    Button(onLookup, enabled = !state.isIpGeoLoading && state.ipGeoQuery.isNotBlank(), modifier = Modifier.fillMaxWidth().height(46.dp)) {
                        Text(if (state.isIpGeoLoading) "Analyse…" else "Rechercher")
                    }
                    state.ipGeoError?.let { Text(it, color = ext.statusWarn, style = MaterialTheme.typography.bodySmall) }
                }
            }
            state.ipGeoResult?.let { item { IpGeoRdapCard(it) } }
        }
    }
}

@Composable
private fun IpGeoRdapCard(r: IpGeoDto) {
    val cs = MaterialTheme.colorScheme; val ext = PingLynxThemeTokens.colors
    DiscoveryToolSectionCard("RDAP / Geo · ${r.ip}") {
        Text("Requête : ${r.query}", style = MonoNumericStyle.copy(fontSize = 11.sp), color = cs.onSurfaceVariant)
        val loc = listOf(r.city, r.country).filter { it.isNotBlank() }.joinToString(", ")
        if (loc.isNotBlank()) Text("Localisation : $loc", style = MonoNumericStyle.copy(fontSize = 11.sp), color = cs.primary)
        if (r.isp.isNotBlank()) Text("ISP : ${r.isp}", style = MonoNumericStyle.copy(fontSize = 11.sp))
        if (r.asn.isNotBlank()) Text("ASN : ${r.asn}", style = MonoNumericStyle.copy(fontSize = 11.sp), color = ext.statusOk)
        if (r.timezone.isNotBlank()) Text("Fuseau : ${r.timezone}", style = MonoNumericStyle.copy(fontSize = 10.sp), color = cs.onSurfaceVariant)
        if (r.lat != null && r.lon != null) Text("Coordonnées : %.4f, %.4f".format(r.lat, r.lon), style = MonoNumericStyle.copy(fontSize = 10.sp), color = cs.onSurfaceVariant)
    }
}

/** Pure Compose M3 Wake-on-LAN (Magic Packet) screen. */
@Composable
fun WolToolScreen(
    state: DiscoveryToolsUiState, knownHosts: List<DiscoveredHostDto> = emptyList(), initialMac: String = "",
    onTargetChange: (mac: String, broadcastIp: String, port: Int) -> Unit,
    onSend: () -> Unit, onBack: () -> Unit = {}, modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme; val ext = PingLynxThemeTokens.colors
    val hostsWithMac = remember(knownHosts) { knownHosts.filter { !it.mac.isNullOrBlank() } }
    LaunchedEffect(initialMac) { if (initialMac.isNotBlank() && state.wolMac.isBlank()) onTargetChange(initialMac, state.wolBroadcast, state.wolPort) }
    Column(modifier.fillMaxSize().background(cs.background)) {
        DiscoveryToolTopBar("Wake-on-LAN (Magic Packet)", onBack = onBack)
        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (hostsWithMac.isNotEmpty()) {
                item {
                    DiscoveryToolSectionCard("Hôtes LAN connus") {
                        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            hostsWithMac.take(12).forEach { h ->
                                AssistChip({ onTargetChange(h.mac.orEmpty(), state.wolBroadcast, state.wolPort) }, { Text(h.hostname.ifBlank { h.ip }) })
                            }
                        }
                    }
                }
            }
            item {
                DiscoveryToolSectionCard("Envoyer Magic Packet") {
                    OutlinedTextField(state.wolMac, { onTargetChange(it, state.wolBroadcast, state.wolPort) }, label = { Text("Adresse MAC (ex: AA:BB:CC:DD:EE:FF)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(state.wolBroadcast, { onTargetChange(state.wolMac, it, state.wolPort) }, label = { Text("IP broadcast IPv4") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(9, 7).forEach { p -> FilterChip(state.wolPort == p, { onTargetChange(state.wolMac, state.wolBroadcast, p) }, { Text("UDP/$p") }) }
                    }
                    Button(onSend, enabled = !state.isWolSending && state.wolMac.isNotBlank(), modifier = Modifier.fillMaxWidth().height(46.dp)) {
                        Text(if (state.isWolSending) "Envoi…" else "Réveiller l'hôte")
                    }
                    state.wolError?.let { Text(it, color = ext.statusError, style = MaterialTheme.typography.bodySmall) }
                    state.wolResult?.let { Text(it.summary.ifBlank { "Paquet magique envoyé à ${it.mac} (${it.broadcastIp}:${it.port})" }, style = MaterialTheme.typography.bodySmall, color = ext.statusOk) }
                }
            }
        }
    }
}
