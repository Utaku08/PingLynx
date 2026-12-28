package io.pinglynx.feature.discovery

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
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

@Composable
internal fun DiscoveryToolTopBar(title: String, onBack: () -> Unit, modifier: Modifier = Modifier) {
    val cs = MaterialTheme.colorScheme
    Surface(color = cs.surfaceContainerLow, tonalElevation = 1.dp, modifier = modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Retour") }
            Text(title, style = MaterialTheme.typography.titleMedium, color = cs.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
internal fun DiscoveryToolSectionCard(title: String, modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    val cs = MaterialTheme.colorScheme
    Surface(
        color = cs.surfaceContainer, shape = RoundedCornerShape(12.dp),
        border = BorderStroke(0.8.dp, PingLynxThemeTokens.colors.hudBorder), modifier = modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.labelLarge, color = cs.onSurface)
            content()
        }
    }
}

/** Pure Compose M3 UPnP / mDNS service discovery screen. */
@Composable
fun UpnpMdnsToolScreen(
    state: DiscoveryToolsUiState, onStartScan: (timeoutMs: Long) -> Unit,
    onStopScan: () -> Unit, onBack: () -> Unit = {}, modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme; val ext = PingLynxThemeTokens.colors
    var timeoutMs by remember { mutableLongStateOf(3_000L) }
    Column(modifier.fillMaxSize().background(cs.background)) {
        DiscoveryToolTopBar("UPnP / mDNS", onBack = { onStopScan(); onBack() })
        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item {
                DiscoveryToolSectionCard("Découverte de services locaux") {
                    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(2_000L to "2s", 3_000L to "3s", 6_000L to "6s", 10_000L to "10s").forEach { (ms, lbl) ->
                            FilterChip(timeoutMs == ms, { if (!state.isUpnpScanning) timeoutMs = ms }, { Text(lbl) })
                        }
                    }
                    Button({ if (state.isUpnpScanning) onStopScan() else onStartScan(timeoutMs) }, Modifier.fillMaxWidth().height(46.dp)) {
                        Text(if (state.isUpnpScanning) "Arrêter" else "Découvrir")
                    }
                    if (state.isUpnpScanning) LinearProgressIndicator(Modifier.fillMaxWidth())
                    state.upnpError?.let { Text(it, color = ext.statusError, style = MaterialTheme.typography.bodySmall) }
                    Text("${state.upnpRecords.size} service(s) détecté(s)", style = MonoNumericStyle.copy(fontSize = 11.sp), color = if (state.upnpRecords.isNotEmpty()) ext.statusOk else cs.onSurfaceVariant)
                }
            }
            itemsIndexed(state.upnpRecords, key = { idx, r -> "${r.protocol}_${r.ip}_${r.port}_${r.name}_$idx" }) { _, rec -> ServiceRecordCard(rec) }
        }
    }
}

/** Pure Compose M3 NetBIOS / LLMNR discovery screen. */
@Composable
fun NetbiosLlmnrToolScreen(
    state: DiscoveryToolsUiState, defaultCidr: String = "192.168.1.0/24",
    onStartScan: (cidr: String?) -> Unit, onStopScan: () -> Unit, onBack: () -> Unit = {}, modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme; val ext = PingLynxThemeTokens.colors
    var cidr by remember(defaultCidr) { mutableStateOf(defaultCidr) }
    Column(modifier.fillMaxSize().background(cs.background)) {
        DiscoveryToolTopBar("NetBIOS / LLMNR", onBack = { onStopScan(); onBack() })
        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item {
                DiscoveryToolSectionCard("Balayage NetBIOS & LLMNR") {
                    OutlinedTextField(cidr, { cidr = it }, label = { Text("CIDR LAN (optionnel)") }, singleLine = true, enabled = !state.isNetbiosScanning, modifier = Modifier.fillMaxWidth())
                    Button({ if (state.isNetbiosScanning) onStopScan() else onStartScan(cidr.trim().ifBlank { null }) }, Modifier.fillMaxWidth().height(46.dp)) {
                        Text(if (state.isNetbiosScanning) "Arrêter" else "Scanner")
                    }
                    if (state.isNetbiosScanning) LinearProgressIndicator(Modifier.fillMaxWidth())
                    state.netbiosError?.let { Text(it, color = ext.statusError, style = MaterialTheme.typography.bodySmall) }
                    Text("${state.netbiosRecords.size} enregistrement(s)", style = MonoNumericStyle.copy(fontSize = 11.sp), color = if (state.netbiosRecords.isNotEmpty()) ext.statusOk else cs.onSurfaceVariant)
                }
            }
            itemsIndexed(state.netbiosRecords, key = { idx, r -> "${r.protocol}_${r.ip}_${r.name}_$idx" }) { _, rec -> ServiceRecordCard(rec) }
        }
    }
}

/** Pure Compose M3 offline MAC / OUI lookup screen. */
@Composable
fun MacOuiToolScreen(
    state: DiscoveryToolsUiState, initialMac: String = "",
    onQueryChange: (String) -> Unit, onLookup: () -> Unit, onBack: () -> Unit = {}, modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme; val ext = PingLynxThemeTokens.colors
    LaunchedEffect(initialMac) { if (initialMac.isNotBlank() && state.ouiQuery.isBlank()) onQueryChange(initialMac) }
    Column(modifier.fillMaxSize().background(cs.background)) {
        DiscoveryToolTopBar("MAC / OUI (Offline)", onBack = onBack)
        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item {
                DiscoveryToolSectionCard("Recherche constructeur IEEE OUI") {
                    OutlinedTextField(state.ouiQuery, onQueryChange, label = { Text("Adresse MAC (ex: DC:A6:32:00:00:01)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf("DC:A6:32:00:00:01", "F0:9F:C2:00:00:01", "02:00:00:00:00:01").forEach { sample ->
                            AssistChip({ onQueryChange(sample) }, { Text(sample.take(8)) })
                        }
                    }
                    Button(onClick = onLookup, enabled = !state.isOuiLoading && state.ouiQuery.isNotBlank(), modifier = Modifier.fillMaxWidth().height(46.dp)) {
                        Text(if (state.isOuiLoading) "Recherche…" else "Rechercher")
                    }
                    state.ouiError?.let { Text(it, color = ext.statusError, style = MaterialTheme.typography.bodySmall) }
                }
            }
            state.ouiResult?.let { res ->
                item {
                    val firstOctet = res.mac.substringBefore(':').toIntOrNull(16) ?: 0
                    val cast = if ((firstOctet and 0x01) != 0) "Multicast" else "Unicast"
                    val admin = if ((firstOctet and 0x02) != 0) "Locale (LAA)" else "Universelle (IEEE)"
                    DiscoveryToolSectionCard("Résultat OUI") {
                        Text("OUI : ${res.prefix}", style = MonoNumericStyle.copy(fontSize = 12.sp, fontWeight = FontWeight.Bold), color = cs.primary)
                        Text("Constructeur : ${res.vendor.ifBlank { "Inconnu" }}", style = MaterialTheme.typography.titleSmall, color = if (res.vendor.isNotBlank()) ext.statusOk else cs.onSurfaceVariant)
                        if (res.country.isNotBlank()) Text("Pays : ${res.country}", style = MonoNumericStyle.copy(fontSize = 11.sp), color = cs.onSurfaceVariant)
                        Text("Type : $cast · Admin : $admin", style = MonoNumericStyle.copy(fontSize = 10.sp), color = cs.onSurfaceVariant)
                    }
                }
            }
        }
    }
}

@Composable
private fun ServiceRecordCard(rec: ServiceRecordDto) {
    val cs = MaterialTheme.colorScheme
    DiscoveryToolSectionCard(rec.name.ifBlank { rec.ip }) {
        Text("${rec.protocol} · ${rec.ip}${rec.port?.let { ":$it" }.orEmpty()}", style = MonoNumericStyle.copy(fontSize = 11.sp), color = cs.primary)
        if (rec.details.isNotBlank()) Text(rec.details, style = MonoNumericStyle.copy(fontSize = 10.sp), color = cs.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}
