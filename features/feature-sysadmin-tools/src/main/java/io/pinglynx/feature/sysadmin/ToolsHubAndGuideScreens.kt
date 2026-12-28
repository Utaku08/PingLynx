package io.pinglynx.feature.sysadmin

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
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
import com.example.wiprober.ui.theme.MonoNumericStyle
import com.example.wiprober.ui.theme.PingLynxColors
import com.example.wiprober.ui.theme.PingLynxThemeTokens

@Composable
internal fun SysadminTopBar(
    title: String,
    subtitle: String? = null,
    onBack: () -> Unit,
    trailing: @Composable RowScope.() -> Unit = {}
) {
    val cs = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onBack, modifier = Modifier.size(44.dp)) {
                Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Retour")
            }
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (!subtitle.isNullOrBlank()) {
                    Text(subtitle, style = MonoNumericStyle.copy(fontSize = 10.sp), color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            trailing()
        }
        HorizontalDivider(color = PingLynxThemeTokens.colors.hudBorder, thickness = 0.5.dp)
    }
}

@Composable
internal fun SysadminSectionCard(title: String, content: @Composable ColumnScope.() -> Unit) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(0.8.dp, PingLynxThemeTokens.colors.hudBorder),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
            content()
        }
    }
}

/** Pure Compose M3 Tools Hub displaying the 24-tool catalog across 4 searchable sections. */
@Composable
fun ToolsHubScreen(
    state: SysadminUtilitiesUiState,
    defaultHost: String = "",
    onQueryChange: (String) -> Unit,
    onSelectSection: (SysadminToolSection?) -> Unit,
    onOpenTool: (SysadminToolId, String) -> Unit,
    modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme
    val ext = PingLynxThemeTokens.colors
    val grouped = remember(state.filteredTools) { state.filteredTools.groupBy { it.section } }

    Column(modifier.fillMaxSize()) {
        OutlinedTextField(
            value = state.toolQuery,
            onValueChange = onQueryChange,
            placeholder = { Text("Rechercher un outil (SSH, SNMP, VLSM, Vault…)", maxLines = 1, overflow = TextOverflow.Ellipsis) },
            leadingIcon = { Icon(Icons.Rounded.Search, null, Modifier.size(18.dp)) },
            trailingIcon = {
                if (state.toolQuery.isNotEmpty()) IconButton({ onQueryChange("") }) { Icon(Icons.Rounded.Close, "Effacer", Modifier.size(18.dp)) }
            },
            singleLine = true,
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)
        )
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            FilterChip(
                selected = state.selectedSection == null,
                onClick = { onSelectSection(null) },
                label = { Text("Tous (${state.allTools.size})") }
            )
            SysadminToolSection.entries.forEach { sec ->
                FilterChip(
                    selected = state.selectedSection == sec,
                    onClick = { onSelectSection(if (state.selectedSection == sec) null else sec) },
                    leadingIcon = { Icon(sectionIcon(sec), null, Modifier.size(15.dp)) },
                    label = { Text(sec.label, maxLines = 1) }
                )
            }
        }
        LazyColumn(
            Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            SysadminToolSection.entries.forEach { sec ->
                val sectionItems = grouped[sec].orEmpty()
                if (sectionItems.isNotEmpty()) {
                    item(key = "hdr_${sec.name}") {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.padding(top = 6.dp, bottom = 2.dp)
                        ) {
                            Icon(sectionIcon(sec), null, tint = cs.primary, modifier = Modifier.size(16.dp))
                            Text(sec.label, style = MaterialTheme.typography.labelLarge, color = cs.primary, fontWeight = FontWeight.SemiBold)
                            Text("(${sectionItems.size})", style = MonoNumericStyle.copy(fontSize = 10.sp), color = cs.onSurfaceVariant)
                        }
                    }
                    items(sectionItems.chunked(2), key = { row -> row.joinToString("_") { it.id.name } }) { pair ->
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            pair.forEach { item ->
                                ToolHubCard(
                                    item = item,
                                    accent = sectionAccent(sec, cs.primary, ext),
                                    modifier = Modifier.weight(1f),
                                    onClick = { onOpenTool(item.id, defaultHost) }
                                )
                            }
                            if (pair.size == 1) Spacer(Modifier.weight(1f))
                        }
                    }
                }
            }
            if (state.filteredTools.isEmpty()) {
                item {
                    Box(Modifier.fillMaxWidth().padding(32.dp), Alignment.Center) {
                        Text(
                            "Aucun outil ne correspond à « ${state.toolQuery} ».",
                            style = MaterialTheme.typography.bodySmall,
                            color = cs.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }
}

/** Pure Compose M3 searchable offline guide of router default credentials & admin IPs. */
@Composable
fun RouterGuideScreen(
    state: SysadminUtilitiesUiState,
    onQueryChange: (String) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme
    val ext = PingLynxThemeTokens.colors
    var selectedCategory by remember { mutableStateOf<String?>(null) }
    val categories = remember(state.routerEntries) {
        (listOf("BE", "FR", "EU", "CH", "GLOBAL") + state.routerEntries.map { it.category }).distinct()
    }
    val visibleEntries = remember(state.routerEntries, selectedCategory) {
        if (selectedCategory == null) state.routerEntries
        else state.routerEntries.filter { it.category.equals(selectedCategory, ignoreCase = true) }
    }

    Column(modifier.fillMaxSize()) {
        SysadminTopBar(
            title = "Guide Routeurs (${visibleEntries.size})",
            subtitle = "100% offline • Proximus, VOO, Orange BE, Ubiquiti, Cisco…",
            onBack = onBack
        )
        OutlinedTextField(
            value = state.routerQuery,
            onValueChange = onQueryChange,
            placeholder = { Text("Filtrer marque, modèle ou IP…") },
            leadingIcon = { Icon(Icons.Rounded.Search, null, Modifier.size(18.dp)) },
            trailingIcon = {
                if (state.routerQuery.isNotEmpty()) IconButton({ onQueryChange("") }) { Icon(Icons.Rounded.Close, "Effacer", Modifier.size(18.dp)) }
            },
            singleLine = true,
            shape = RoundedCornerShape(10.dp),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)
        )
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            FilterChip(selectedCategory == null, { selectedCategory = null }, { Text("Toutes") })
            categories.forEach { cat ->
                FilterChip(selectedCategory == cat, { selectedCategory = if (selectedCategory == cat) null else cat }, { Text(cat) })
            }
        }
        LazyColumn(
            Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            items(visibleEntries, key = { "${it.brand}_${it.model}_${it.defaultIp}" }) { e ->
                Surface(
                    color = cs.surfaceContainer,
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(0.6.dp, ext.hudBorder),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(Modifier.padding(11.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                            Text("${e.brand} — ${e.model}", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                            Text(e.category, style = MonoNumericStyle.copy(fontSize = 9.sp), color = cs.primary)
                        }
                        Text("IP : ${e.defaultIp}", style = MonoNumericStyle.copy(fontSize = 10.sp), color = cs.primary)
                        Text("User : ${e.defaultUser}  ·  Pass : ${e.defaultPass}", style = MonoNumericStyle.copy(fontSize = 10.sp))
                        if (e.notes.isNotBlank()) {
                            Text(e.notes, style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ToolHubCard(item: SysadminToolItem, accent: Color, modifier: Modifier, onClick: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    val ext = PingLynxThemeTokens.colors
    Surface(
        color = cs.surfaceContainer,
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(0.8.dp, ext.hudBorder),
        modifier = modifier.heightIn(min = 92.dp).clip(RoundedCornerShape(12.dp)).clickable(onClick = onClick)
    ) {
        Column(Modifier.padding(11.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                Surface(color = accent.copy(alpha = 0.14f), shape = RoundedCornerShape(8.dp)) {
                    Icon(toolIcon(item.id), null, tint = accent, modifier = Modifier.padding(6.dp).size(18.dp))
                }
                item.badge?.let { b ->
                    Surface(color = cs.surfaceContainerHigh, shape = RoundedCornerShape(6.dp)) {
                        Text(b, style = MonoNumericStyle.copy(fontSize = 9.sp, fontWeight = FontWeight.Bold), color = accent, modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp))
                    }
                }
            }
            Text(item.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(item.subtitle, style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

private fun sectionIcon(section: SysadminToolSection): ImageVector = when (section) {
    SysadminToolSection.DISCOVER -> Icons.Rounded.Radar
    SysadminToolSection.DIAGNOSE -> Icons.Rounded.Troubleshoot
    SysadminToolSection.MANAGE -> Icons.Rounded.Build
    SysadminToolSection.SECURITY -> Icons.Rounded.Shield
}

private fun sectionAccent(section: SysadminToolSection, primary: Color, ext: PingLynxColors): Color = when (section) {
    SysadminToolSection.DISCOVER -> primary
    SysadminToolSection.DIAGNOSE -> ext.accentCyan
    SysadminToolSection.MANAGE -> ext.accentEmerald
    SysadminToolSection.SECURITY -> ext.statusWarn
}

private fun toolIcon(id: SysadminToolId): ImageVector = when (id) {
    SysadminToolId.PORT_SCANNER -> Icons.Rounded.Security
    SysadminToolId.UPNP_MDNS -> Icons.Rounded.CastConnected
    SysadminToolId.NETBIOS -> Icons.Rounded.Lan
    SysadminToolId.SNMP_MIB -> Icons.Rounded.Storage
    SysadminToolId.IP_GEO -> Icons.Rounded.Public
    SysadminToolId.MAC_OUI -> Icons.Rounded.Memory
    SysadminToolId.SMART_DIAGNOSE -> Icons.Rounded.AutoAwesome
    SysadminToolId.SPEEDTEST -> Icons.Rounded.Speed
    SysadminToolId.PING -> Icons.Rounded.NetworkPing
    SysadminToolId.TRACEROUTE -> Icons.Rounded.Route
    SysadminToolId.DNS_RDAP -> Icons.Rounded.Dns
    SysadminToolId.SITES_MONITOR -> Icons.Rounded.MonitorHeart
    SysadminToolId.DATA_USAGE -> Icons.Rounded.DataUsage
    SysadminToolId.SSH_TERMINAL -> Icons.Rounded.Terminal
    SysadminToolId.WOL -> Icons.Rounded.PowerSettingsNew
    SysadminToolId.WIFI_TRANSFER -> Icons.Rounded.WifiTethering
    SysadminToolId.AUTOMATIONS -> Icons.Rounded.Schedule
    SysadminToolId.VLSM_POE_RF -> Icons.Rounded.Calculate
    SysadminToolId.WIFI_QR -> Icons.Rounded.QrCode2
    SysadminToolId.PRIVACY_SHIELD -> Icons.Rounded.PrivacyTip
    SysadminToolId.RF_SECURITY_AUDIT -> Icons.Rounded.WifiProtectedSetup
    SysadminToolId.WIFI_VAULT -> Icons.Rounded.Lock
    SysadminToolId.ROUTER_GUIDE -> Icons.Rounded.Router
    SysadminToolId.PCAP_CAPTURE -> Icons.Rounded.Analytics
}
