package com.example.wiprober.ui.features.tools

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
import androidx.compose.material.icons.automirrored.rounded.ShowChart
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
import com.example.wiprober.engine.predictive.ApCatalog
import com.example.wiprober.engine.predictive.PlacedAp
import com.example.wiprober.engine.tools.*
import com.example.wiprober.ui.theme.MonoNumericStyle
import com.example.wiprober.ui.theme.PingLynxThemeTokens
import java.util.Locale

enum class ToolSection(val label: String, val icon: ImageVector) {
    DISCOVER("Découvrir", Icons.Rounded.Radar),
    DIAGNOSE("Diagnostiquer", Icons.Rounded.Troubleshoot),
    MANAGE("Gérer", Icons.Rounded.Build),
    SECURITY("Sécurité & Coffre", Icons.Rounded.Shield)
}

enum class ToolDestination {
    PORT_SCANNER, UPNP_MDNS, NETBIOS, SNMP_MIB, IP_GEO, MAC_OUI,
    SMART_DIAGNOSE, SPEEDTEST, PING, TRACEROUTE, DNS_RDAP, SITES_MONITOR, DATA_USAGE,
    SSH_TERMINAL, WOL, WIFI_TRANSFER, AUTOMATIONS, VLSM_POE_RF, WIFI_QR,
    PRIVACY_SHIELD, RF_SECURITY_AUDIT, WIFI_VAULT, ROUTER_GUIDE, PCAP_CAPTURE
}

sealed interface ToolRoute {
    data class PortScanner(val initialHost: String = "") : ToolRoute
    data object UpnpMdns : ToolRoute
    data object NetbiosLlmnr : ToolRoute
    data class SnmpMib(val initialHost: String = "") : ToolRoute
    data class IpGeo(val initialQuery: String = "") : ToolRoute
    data class MacOui(val initialMac: String = "") : ToolRoute
    data object SmartDiagnose : ToolRoute
    data object Speedtest : ToolRoute
    data class Ping(val initialHost: String = "") : ToolRoute
    data class Traceroute(val initialHost: String = "") : ToolRoute
    data class DnsRdap(val initialQuery: String = "") : ToolRoute
    data object SitesMonitor : ToolRoute
    data object DataUsage : ToolRoute
    data class SshTerminal(val initialHost: String = "") : ToolRoute
    data class Wol(val initialMac: String = "") : ToolRoute
    data object WifiTransfer : ToolRoute
    data object Automations : ToolRoute
    data object VlsmPoeRf : ToolRoute
    data object WifiQr : ToolRoute
    data object PrivacyShield : ToolRoute
    data object RfSecurityAudit : ToolRoute
    data object WifiVault : ToolRoute
    data object RouterGuide : ToolRoute
    data object PcapCapture : ToolRoute
}

fun ToolDestination.toDefaultRoute(defaultHost: String = ""): ToolRoute = when (this) {
    ToolDestination.PORT_SCANNER -> ToolRoute.PortScanner(defaultHost)
    ToolDestination.UPNP_MDNS -> ToolRoute.UpnpMdns
    ToolDestination.NETBIOS -> ToolRoute.NetbiosLlmnr
    ToolDestination.SNMP_MIB -> ToolRoute.SnmpMib(defaultHost)
    ToolDestination.IP_GEO -> ToolRoute.IpGeo()
    ToolDestination.MAC_OUI -> ToolRoute.MacOui()
    ToolDestination.SMART_DIAGNOSE -> ToolRoute.SmartDiagnose
    ToolDestination.SPEEDTEST -> ToolRoute.Speedtest
    ToolDestination.PING -> ToolRoute.Ping(defaultHost)
    ToolDestination.TRACEROUTE -> ToolRoute.Traceroute(defaultHost)
    ToolDestination.DNS_RDAP -> ToolRoute.DnsRdap()
    ToolDestination.SITES_MONITOR -> ToolRoute.SitesMonitor
    ToolDestination.DATA_USAGE -> ToolRoute.DataUsage
    ToolDestination.SSH_TERMINAL -> ToolRoute.SshTerminal(defaultHost)
    ToolDestination.WOL -> ToolRoute.Wol()
    ToolDestination.WIFI_TRANSFER -> ToolRoute.WifiTransfer
    ToolDestination.AUTOMATIONS -> ToolRoute.Automations
    ToolDestination.VLSM_POE_RF -> ToolRoute.VlsmPoeRf
    ToolDestination.WIFI_QR -> ToolRoute.WifiQr
    ToolDestination.PRIVACY_SHIELD -> ToolRoute.PrivacyShield
    ToolDestination.RF_SECURITY_AUDIT -> ToolRoute.RfSecurityAudit
    ToolDestination.WIFI_VAULT -> ToolRoute.WifiVault
    ToolDestination.ROUTER_GUIDE -> ToolRoute.RouterGuide
    ToolDestination.PCAP_CAPTURE -> ToolRoute.PcapCapture
}

data class ToolCatalogItem(
    val destination: ToolDestination,
    val section: ToolSection,
    val title: String,
    val subtitle: String,
    val icon: ImageVector,
    val badge: String? = null
)

object ToolsHubCatalog {
    val ITEMS: List<ToolCatalogItem> = listOf(
        // 1. Découvrir
        ToolCatalogItem(ToolDestination.PORT_SCANNER, ToolSection.DISCOVER, "Port Scanner", "TCP 3-états OPEN/CLOSED/FILTERED", Icons.Rounded.Hub),
        ToolCatalogItem(ToolDestination.UPNP_MDNS, ToolSection.DISCOVER, "UPnP / mDNS", "Découverte Bonjour, SSDP & UBNT", Icons.Rounded.Devices),
        ToolCatalogItem(ToolDestination.NETBIOS, ToolSection.DISCOVER, "NetBIOS / LLMNR", "Noms d'hôtes LAN & IPv6 EUI-64", Icons.Rounded.Dns),
        ToolCatalogItem(ToolDestination.SNMP_MIB, ToolSection.DISCOVER, "SNMP & MIB", "v1/v2c/v3 GET/WALK & MIB-II/dot11", Icons.Rounded.AccountTree, "PRO"),
        ToolCatalogItem(ToolDestination.IP_GEO, ToolSection.DISCOVER, "IP Geolocation", "ASN, FAI & pays (opt-in HTTPS)", Icons.Rounded.Public),
        ToolCatalogItem(ToolDestination.MAC_OUI, ToolSection.DISCOVER, "MAC / OUI", "Base constructeurs 100% offline", Icons.Rounded.Fingerprint),
        // 2. Diagnostiquer
        ToolCatalogItem(ToolDestination.SMART_DIAGNOSE, ToolSection.DIAGNOSE, "Smart Diagnose", "Diagnostic 4 étapes & notes A–F", Icons.Rounded.AutoAwesome, "AI"),
        ToolCatalogItem(ToolDestination.SPEEDTEST, ToolSection.DIAGNOSE, "Speedtest WAN/LAN", "Débit Internet & iperf3 local", Icons.Rounded.Speed),
        ToolCatalogItem(ToolDestination.PING, ToolSection.DIAGNOSE, "Ping", "Latence, gigue & perte de paquets", Icons.Rounded.NetworkPing),
        ToolCatalogItem(ToolDestination.TRACEROUTE, ToolSection.DIAGNOSE, "Traceroute", "Sauts TTL, IP & RTT par hop", Icons.Rounded.Route),
        ToolCatalogItem(ToolDestination.DNS_RDAP, ToolSection.DIAGNOSE, "DNS & RDAP", "A/AAAA/PTR & WHOIS HTTPS", Icons.Rounded.ManageSearch),
        ToolCatalogItem(ToolDestination.SITES_MONITOR, ToolSection.DIAGNOSE, "Sites Monitor", "HTTP(S)/TCP uptime & alertes", Icons.Rounded.MonitorHeart, "NEW"),
        ToolCatalogItem(ToolDestination.DATA_USAGE, ToolSection.DIAGNOSE, "Conso Data", "Rx/Tx Wi-Fi & Mobile par app", Icons.AutoMirrored.Rounded.ShowChart, "NEW"),
        // 3. Gérer
        ToolCatalogItem(ToolDestination.SSH_TERMINAL, ToolSection.MANAGE, "Terminal SSH/Telnet", "JSch BSD, pin SHA-256 & Keystore", Icons.Rounded.Terminal, "PRO"),
        ToolCatalogItem(ToolDestination.WOL, ToolSection.MANAGE, "Wake-on-LAN", "Paquet magique UDP broadcast", Icons.Rounded.PowerSettingsNew),
        ToolCatalogItem(ToolDestination.WIFI_TRANSFER, ToolSection.MANAGE, "Transfert Wi-Fi", "HTTP LAN, IP Wi-Fi & PIN 6 chiffres", Icons.Rounded.WifiTethering, "PIN"),
        ToolCatalogItem(ToolDestination.AUTOMATIONS, ToolSection.MANAGE, "Automations", "Deep Scan, Ping Watch & Auto-Export", Icons.Rounded.Schedule, "NEW"),
        ToolCatalogItem(ToolDestination.VLSM_POE_RF, ToolSection.MANAGE, "VLSM / PoE / RF", "Sous-réseaux IPv4/v6, PoE & Fresnel", Icons.Rounded.Calculate),
        ToolCatalogItem(ToolDestination.WIFI_QR, ToolSection.MANAGE, "Wi-Fi QR", "Générateur offline & scan CameraX", Icons.Rounded.QrCode2),
        // 4. Sécurité & Coffre
        ToolCatalogItem(ToolDestination.PRIVACY_SHIELD, ToolSection.SECURITY, "Privacy Shield", "Trackers BLE, caméras IR & EMF", Icons.Rounded.PrivacyTip),
        ToolCatalogItem(ToolDestination.RF_SECURITY_AUDIT, ToolSection.SECURITY, "Audit Sécurité RF", "Rogue AP, Evil Twin, WPA/WPS/PMF", Icons.Rounded.Security),
        ToolCatalogItem(ToolDestination.WIFI_VAULT, ToolSection.SECURITY, "Coffre Wi-Fi PIN", "AES-256-GCM Keystore & générateur", Icons.Rounded.Lock, "AES"),
        ToolCatalogItem(ToolDestination.ROUTER_GUIDE, ToolSection.SECURITY, "Guide Routeurs", "55+ identifiants BE/EU/Pro offline", Icons.Rounded.Router, "55+"),
        ToolCatalogItem(ToolDestination.PCAP_CAPTURE, ToolSection.SECURITY, "Capture PCAP", "Pont Intent vers PCAPdroid (SAF)", Icons.Rounded.BugReport)
    )
}

private enum class CalcTab(val label: String) { VLSM("VLSM/IP"), POE("Budget PoE"), RF("RF/dBm") }

/**
 * Unified searchable PingLynx Tools Hub (Tab 4 `Outils`) organized in 4 calm M3 sections.
 * Dispatches all 24 tools through compile-time exhaustive [ToolRoute] via [onOpenToolRoute].
 */
@Composable
fun ToolsHubScreen(
    defaultHost: String = "",
    onOpenToolRoute: (ToolRoute) -> Unit,
    modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme
    val ext = PingLynxThemeTokens.colors
    var query by remember { mutableStateOf("") }
    var selectedSection by remember { mutableStateOf<ToolSection?>(null) }

    val filtered = remember(query, selectedSection) {
        val q = query.trim().lowercase()
        ToolsHubCatalog.ITEMS.filter { item ->
            (selectedSection == null || item.section == selectedSection) &&
                (q.isEmpty() || item.title.lowercase().contains(q) || item.subtitle.lowercase().contains(q) || item.section.label.lowercase().contains(q))
        }
    }
    val grouped = remember(filtered) { filtered.groupBy { it.section } }

    Column(modifier.fillMaxSize()) {
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            placeholder = { Text("Rechercher un outil (SSH, SNMP, VLSM, Vault…)", maxLines = 1, overflow = TextOverflow.Ellipsis) },
            leadingIcon = { Icon(Icons.Rounded.Search, null, Modifier.size(18.dp)) },
            trailingIcon = {
                if (query.isNotEmpty()) IconButton({ query = "" }) { Icon(Icons.Rounded.Close, "Effacer", Modifier.size(18.dp)) }
            },
            singleLine = true,
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)
        )
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            FilterChip(selectedSection == null, { selectedSection = null }, { Text("Tous (${ToolsHubCatalog.ITEMS.size})") })
            ToolSection.entries.forEach { sec ->
                FilterChip(
                    selected = selectedSection == sec,
                    onClick = { selectedSection = if (selectedSection == sec) null else sec },
                    leadingIcon = { Icon(sec.icon, null, Modifier.size(15.dp)) },
                    label = { Text(sec.label, maxLines = 1) }
                )
            }
        }
        LazyColumn(
            Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            ToolSection.entries.forEach { sec ->
                val sectionItems = grouped[sec].orEmpty()
                if (sectionItems.isNotEmpty()) {
                    item(key = "hdr_${sec.name}") {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.padding(top = 6.dp, bottom = 2.dp)
                        ) {
                            Icon(sec.icon, null, tint = cs.primary, modifier = Modifier.size(16.dp))
                            Text(sec.label, style = MaterialTheme.typography.labelLarge, color = cs.primary, fontWeight = FontWeight.SemiBold)
                            Text("(${sectionItems.size})", style = MonoNumericStyle.copy(fontSize = 10.sp), color = cs.onSurfaceVariant)
                        }
                    }
                    items(sectionItems.chunked(2), key = { row -> row.joinToString("_") { it.destination.name } }) { pair ->
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            pair.forEach { item ->
                                ToolHubCard(
                                    item = item,
                                    accent = sectionAccent(sec, cs.primary, ext),
                                    modifier = Modifier.weight(1f),
                                    onClick = { onOpenToolRoute(item.destination.toDefaultRoute(defaultHost)) }
                                )
                            }
                            if (pair.size == 1) Spacer(Modifier.weight(1f))
                        }
                    }
                }
            }
            if (filtered.isEmpty()) {
                item {
                    Box(Modifier.fillMaxWidth().padding(32.dp), Alignment.Center) {
                        Text("Aucun outil ne correspond à « $query ».", style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                    }
                }
            }
        }
    }
}

private fun sectionAccent(section: ToolSection, primary: Color, ext: com.example.wiprober.ui.theme.PingLynxColors): Color = when (section) {
    ToolSection.DISCOVER -> primary
    ToolSection.DIAGNOSE -> ext.accentCyan
    ToolSection.MANAGE -> ext.accentEmerald
    ToolSection.SECURITY -> ext.statusWarn
}

@Composable
private fun ToolHubCard(item: ToolCatalogItem, accent: Color, modifier: Modifier, onClick: () -> Unit) {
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
                    Icon(item.icon, null, tint = accent, modifier = Modifier.padding(6.dp).size(18.dp))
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

@Composable
internal fun ToolTopBar(
    title: String,
    onBack: () -> Unit,
    trailing: @Composable RowScope.() -> Unit = {}
) {
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onBack, modifier = Modifier.size(44.dp)) {
                Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Retour")
            }
            Text(
                title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            trailing()
        }
        HorizontalDivider(color = PingLynxThemeTokens.colors.hudBorder, thickness = 0.5.dp)
    }
}

@Composable
internal fun InlineCalculatorsView(
    placedVirtualAps: List<PlacedAp>,
    apCatalog: ApCatalog,
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    var tab by remember { mutableStateOf(CalcTab.VLSM) }
    Column(modifier.fillMaxSize()) {
        ToolTopBar("Calculateurs VLSM / PoE / RF", onBack = onBack)
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            CalcTab.entries.forEach { t -> FilterChip(tab == t, { tab = t }, { Text(t.label) }) }
        }
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            when (tab) {
                CalcTab.VLSM -> item { VlsmInlineCard() }
                CalcTab.POE -> item { PoeInlineCard(placedVirtualAps, apCatalog) }
                CalcTab.RF -> item { RfInlineCard() }
            }
        }
    }
}

@Composable
private fun VlsmInlineCard() {
    val ext = PingLynxThemeTokens.colors; val cs = MaterialTheme.colorScheme
    var isIpv6 by remember { mutableStateOf(false) }
    var baseCidr by remember { mutableStateOf("192.168.10.0/24") }
    var allow31 by remember { mutableStateOf(false) }
    var rows by remember { mutableStateOf(listOf("LAN" to "50", "Wi-Fi" to "100", "Mgmt" to "14")) }
    ToolSectionCard("Sous-réseaux VLSM (IPv4 / IPv6)") {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            FilterChip(!isIpv6, { isIpv6 = false; baseCidr = "192.168.10.0/24"; rows = listOf("LAN" to "50", "Wi-Fi" to "100", "Mgmt" to "14") }, { Text("IPv4") })
            FilterChip(isIpv6, { isIpv6 = true; baseCidr = "2001:db8:cafe::/48"; rows = listOf("Users" to "56", "Corp" to "60", "IoT" to "64") }, { Text("IPv6") })
        }
        OutlinedTextField(baseCidr, { baseCidr = it }, label = { Text(if (isIpv6) "Préfixe base IPv6" else "CIDR base IPv4") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        if (!isIpv6) Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
            Text("Autoriser /31 (P2P)", style = MaterialTheme.typography.bodySmall); Switch(allow31, { allow31 = it })
        }
        rows.forEachIndexed { idx, (name, value) ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedTextField(name, { n -> rows = rows.toMutableList().also { it[idx] = n to value } }, label = { Text("Nom") }, singleLine = true, modifier = Modifier.weight(1.2f))
                OutlinedTextField(value, { v -> rows = rows.toMutableList().also { it[idx] = name to v } }, label = { Text(if (isIpv6) "/préf" else "Hôtes") }, singleLine = true, modifier = Modifier.weight(0.9f))
                IconButton({ if (rows.size > 1) rows = rows.toMutableList().also { it.removeAt(idx) } }) { Icon(Icons.Rounded.DeleteOutline, "Supprimer") }
            }
        }
        TextButton({ rows = rows + ("VLAN${rows.size + 1}" to if (isIpv6) "64" else "10") }) { Icon(Icons.Rounded.Add, null, Modifier.size(16.dp)); Spacer(Modifier.width(4.dp)); Text("Ajouter") }
    }
    Spacer(Modifier.height(6.dp))
    if (!isIpv6) {
        val reqs = rows.mapNotNull { (n, h) -> h.toIntOrNull()?.takeIf { it >= 1 && n.isNotBlank() }?.let { Ipv4SubnetRequest(n, it) } }
        val res = remember(baseCidr, reqs, allow31) { VlsmCalculator.allocateIpv4(baseCidr, reqs, allow31) }
        ToolSectionCard("Allocations IPv4") {
            res.onFailure { Text(it.message ?: "Entrée invalide", color = cs.error, style = MaterialTheme.typography.bodySmall) }
            res.onSuccess { r ->
                Text(String.format(Locale.US, "Utilisation : %.1f %% • Libres : %d bloc(s)", r.utilizationPct, r.freeBlocks.size), style = MonoNumericStyle.copy(fontSize = 11.sp), color = ext.statusOk)
                LinearProgressIndicator({ (r.utilizationPct / 100.0).toFloat().coerceIn(0f, 1f) }, Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)))
                r.allocations.forEach { a ->
                    HorizontalDivider(color = ext.hudBorder, thickness = 0.5.dp)
                    Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween) { Text(a.name, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold); Text(a.cidr, style = MonoNumericStyle.copy(fontSize = 12.sp), color = cs.primary) }
                    Text("${a.firstHost} – ${a.lastHost} · ${a.usableHosts} utiles", style = MonoNumericStyle.copy(fontSize = 10.sp), color = cs.onSurfaceVariant)
                }
            }
        }
    } else {
        val reqs = rows.mapNotNull { (n, p) -> p.toIntOrNull()?.takeIf { it in 1..128 && n.isNotBlank() }?.let { Ipv6SubnetRequest(n, it) } }
        val res = remember(baseCidr, reqs) { VlsmCalculator.allocateIpv6(baseCidr, reqs) }
        ToolSectionCard("Allocations IPv6") {
            res.onFailure { Text(it.message ?: "Entrée invalide", color = cs.error, style = MaterialTheme.typography.bodySmall) }
            res.onSuccess { r ->
                Text(String.format(Locale.US, "Utilisation : %.2f %%", r.utilizationPct), style = MonoNumericStyle.copy(fontSize = 11.sp), color = ext.statusOk)
                r.allocations.forEach { a -> Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween) { Text(a.name, fontWeight = FontWeight.Bold); Text(a.cidr, style = MonoNumericStyle.copy(fontSize = 11.sp), color = cs.primary) } }
            }
        }
    }
}

@Composable
private fun PoeInlineCard(placedVirtualAps: List<PlacedAp>, catalog: ApCatalog) {
    val ext = PingLynxThemeTokens.colors; val cs = MaterialTheme.colorScheme
    val profiles by catalog.profiles.collectAsState()
    var useSimBom by remember(placedVirtualAps) { mutableStateOf(placedVirtualAps.isNotEmpty()) }
    var headroomPct by remember { mutableFloatStateOf(20f) }
    var manualQty by remember { mutableStateOf(mapOf("u7-pro" to 2, "u7-lr" to 1)) }
    val plan = remember(useSimBom, placedVirtualAps, manualQty, headroomPct) {
        if (useSimBom && placedVirtualAps.isNotEmpty()) PoeBudgetPlanner.fromPlacedAps(placedVirtualAps, headroomPct)
        else PoeBudgetPlanner.fromCatalogQuantities(catalog, manualQty, headroomPct)
    }
    ToolSectionCard("Budget PoE") {
        Text("Réserve : ${headroomPct.toInt()} %", style = MonoNumericStyle.copy(fontSize = 11.sp))
        Slider(headroomPct, { headroomPct = it }, valueRange = 0f..50f, steps = 9)
        if (!useSimBom) profiles.forEach { p ->
            val q = manualQty[p.id] ?: 0
            Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) { Text(p.name, style = MaterialTheme.typography.bodyMedium); Text("${p.poeStandard.label} · ${p.maxPoeWatts} W", style = MonoNumericStyle.copy(fontSize = 10.sp), color = cs.onSurfaceVariant) }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton({ manualQty = manualQty + (p.id to (q - 1).coerceAtLeast(0)) }) { Icon(Icons.Rounded.Remove, "Moins") }
                    Text("$q", style = MonoNumericStyle.copy(fontSize = 13.sp, fontWeight = FontWeight.Bold))
                    IconButton({ manualQty = manualQty + (p.id to q + 1) }) { Icon(Icons.Rounded.Add, "Plus") }
                }
            }
        }
        HorizontalDivider(color = ext.hudBorder, thickness = 0.5.dp)
        Text(String.format(Locale.US, "Ports : %d | Conso : %.1f W | Requis : %.1f W", plan.totalPorts, plan.totalDrawWatts, plan.requiredBudgetWatts), style = MonoNumericStyle.copy(fontSize = 12.sp, fontWeight = FontWeight.Bold), color = cs.primary)
        plan.recommendedSwitch?.let { sw -> Text(String.format(Locale.US, "Switch : %d× %s (%.0f %%)", sw.switchCount, sw.spec.modelLabel, sw.loadPercent), style = MaterialTheme.typography.bodySmall, color = ext.statusOk) }
    }
}

@Composable
private fun RfInlineCard() {
    val ext = PingLynxThemeTokens.colors; val cs = MaterialTheme.colorScheme
    var txDbm by remember { mutableStateOf("20") }; var txGain by remember { mutableStateOf("4") }; var rxGain by remember { mutableStateOf("2") }
    var distM by remember { mutableStateOf("50") }; var freqMhz by remember { mutableStateOf("5180") }; var extraLoss by remember { mutableStateOf("0") }
    val linkRes = remember(txDbm, txGain, rxGain, distM, freqMhz, extraLoss) {
        runCatching { RfLinkBudgetCalculator.computeLinkBudget(RfLinkBudgetInput(txDbm.toDouble(), txGain.toDouble(), 1.0, rxGain.toDouble(), 0.0, -75.0, distM.toDouble(), freqMhz.toDouble(), extraLoss.toDouble())) }.getOrNull()
    }
    ToolSectionCard("Bilan de Liaison RF & Zone de Fresnel") {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            OutlinedTextField(txDbm, { txDbm = it }, label = { Text("Tx dBm") }, singleLine = true, modifier = Modifier.weight(1f))
            OutlinedTextField(txGain, { txGain = it }, label = { Text("G.Tx") }, singleLine = true, modifier = Modifier.weight(1f))
            OutlinedTextField(rxGain, { rxGain = it }, label = { Text("G.Rx") }, singleLine = true, modifier = Modifier.weight(1f))
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            OutlinedTextField(distM, { distM = it }, label = { Text("Dist (m)") }, singleLine = true, modifier = Modifier.weight(1f))
            OutlinedTextField(freqMhz, { freqMhz = it }, label = { Text("MHz") }, singleLine = true, modifier = Modifier.weight(1f))
            OutlinedTextField(extraLoss, { extraLoss = it }, label = { Text("Murs dB") }, singleLine = true, modifier = Modifier.weight(1f))
        }
        linkRes?.let { r ->
            Text(String.format(Locale.US, "EIRP : %.1f dBm · FSPL : %.1f dB · RX : %.1f dBm", r.eirpDbm, r.fsplDb, r.receivedRssiDbm), style = MonoNumericStyle.copy(fontSize = 11.sp))
            Text(String.format(Locale.US, "Marge : %+.1f dB (%s) · Fresnel 60%% : %.2f m", r.fadeMarginDb, if (r.linkViable) "VIABLE" else "KO", r.fresnel60PctClearanceMeters), style = MonoNumericStyle.copy(fontSize = 12.sp, fontWeight = FontWeight.Bold), color = if (r.linkViable) ext.statusOk else ext.statusError)
        }
    }
}

@Composable
internal fun ToolSectionCard(title: String, content: @Composable ColumnScope.() -> Unit) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(0.8.dp, PingLynxThemeTokens.colors.hudBorder),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            content()
        }
    }
}
