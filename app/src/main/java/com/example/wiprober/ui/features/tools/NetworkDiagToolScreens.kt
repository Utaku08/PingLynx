package com.example.wiprober.ui.features.tools

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.wiprober.engine.network.*
import com.example.wiprober.mapper.engine.MapperSettings
import com.example.wiprober.ui.theme.MonoNumericStyle
import com.example.wiprober.ui.theme.PingLynxThemeTokens
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class PortPreset(val label: String, val range: IntRange?, val includeCommon: Boolean) {
    INFRA("Infra (15)", null, true),
    LOW("1..256", 1..256, true),
    STD("1..1024", 1..1024, false),
    CUSTOM("Perso", null, false)
}

@Composable
fun PortScannerToolScreen(
    initialHost: String = "",
    settings: MapperSettings = MapperSettings(),
    onBack: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme; val ext = PingLynxThemeTokens.colors
    val engine = remember { PortScannerEngine() }
    val scope = rememberCoroutineScope()
    var host by remember(initialHost) { mutableStateOf(initialHost.ifBlank { "192.168.1.1" }) }
    var preset by remember { mutableStateOf(PortPreset.INFRA) }
    var minPort by remember { mutableStateOf("1") }
    var maxPort by remember { mutableStateOf("1024") }
    var progress by remember { mutableStateOf<PortScanProgress?>(null) }
    var activeJob by remember { mutableStateOf<Job?>(null) }
    val running = activeJob?.isActive == true

    DisposableEffect(Unit) { onDispose { activeJob?.cancel() } }

    Column(modifier.fillMaxSize().background(cs.background)) {
        ToolTopBar("Port Scanner TCP (3-états)", onBack = { activeJob?.cancel(); onBack() })
        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item {
                ToolSectionCard("Cible & Plage") {
                    OutlinedTextField(host, { host = it }, label = { Text("IP ou hôte") }, singleLine = true, enabled = !running, modifier = Modifier.fillMaxWidth())
                    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        PortPreset.entries.forEach { p -> FilterChip(preset == p, { if (!running) preset = p }, { Text(p.label) }) }
                    }
                    if (preset == PortPreset.CUSTOM) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(minPort, { minPort = it.filter(Char::isDigit).take(5) }, label = { Text("Port min") }, singleLine = true, enabled = !running, modifier = Modifier.weight(1f))
                            OutlinedTextField(maxPort, { maxPort = it.filter(Char::isDigit).take(5) }, label = { Text("Port max") }, singleLine = true, enabled = !running, modifier = Modifier.weight(1f))
                        }
                    }
                    Button(
                        onClick = {
                            if (running) {
                                activeJob?.cancel(); activeJob = null
                            } else {
                                val custom = if (preset == PortPreset.CUSTOM) {
                                    val lo = (minPort.toIntOrNull() ?: 1).coerceIn(1, 65535)
                                    val hi = (maxPort.toIntOrNull() ?: lo).coerceIn(lo, 65535)
                                    lo..hi
                                } else preset.range
                                activeJob = scope.launch {
                                    engine.scan(host.trim(), settings, customRange = custom, includeCommonPorts = preset.includeCommon).collect { p ->
                                        progress = p
                                        if (p.isComplete) activeJob = null
                                    }
                                }
                            }
                        },
                        modifier = Modifier.fillMaxWidth().height(46.dp)
                    ) { Text(if (running) "Arrêter" else "Scanner") }
                }
            }
            progress?.let { p ->
                item {
                    ToolSectionCard("Résumé · ${p.host}") {
                        if (running && p.totalCount > 0) LinearProgressIndicator({ p.scannedCount.toFloat() / p.totalCount.coerceAtLeast(1) }, Modifier.fillMaxWidth())
                        p.error?.let { Text(it, color = ext.statusError, style = MaterialTheme.typography.bodySmall) }
                        Text(
                            "${p.scannedCount}/${p.totalCount} · OPEN ${p.openPorts.size} · CLOSED ${p.closedCount} · FILTERED ${p.filteredCount} · ${p.elapsedMs}ms",
                            style = MonoNumericStyle.copy(fontSize = 11.sp),
                            color = if (p.openPorts.isNotEmpty()) ext.statusOk else cs.onSurfaceVariant
                        )
                    }
                }
                items(p.openPorts, key = { it.port }) { port ->
                    ToolSectionCard(":${port.port}  ${port.serviceName}") {
                        Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween) {
                            Text(port.status.name, style = MonoNumericStyle.copy(fontSize = 11.sp, fontWeight = FontWeight.Bold), color = ext.statusOk)
                            Text("${port.latencyMs} ms", style = MonoNumericStyle.copy(fontSize = 11.sp), color = cs.onSurfaceVariant)
                        }
                        val meta = listOfNotNull(port.banner.ifBlank { null }, port.httpTitle.ifBlank { null }, port.tlsCommonName.takeIf { it.isNotBlank() }?.let { "CN=$it" })
                        if (meta.isNotEmpty()) Text(meta.joinToString(" · "), style = MonoNumericStyle.copy(fontSize = 10.sp), color = cs.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
}

@Composable
fun PingToolScreen(
    initialHost: String = "",
    onBack: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme; val ext = PingLynxThemeTokens.colors
    val engine = remember { NetToolsEngine() }
    val scope = rememberCoroutineScope()
    var host by remember(initialHost) { mutableStateOf(initialHost.ifBlank { "1.1.1.1" }) }
    var count by remember { mutableIntStateOf(4) }
    var progress by remember { mutableStateOf<PingProgress?>(null) }
    var activeJob by remember { mutableStateOf<Job?>(null) }
    val running = activeJob?.isActive == true

    DisposableEffect(Unit) { onDispose { activeJob?.cancel() } }

    Column(modifier.fillMaxSize().background(cs.background)) {
        ToolTopBar("Ping ICMP / RTT", onBack = { activeJob?.cancel(); onBack() })
        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item {
                ToolSectionCard("Paramètres Ping") {
                    OutlinedTextField(host, { host = it }, label = { Text("IP ou domaine") }, singleLine = true, enabled = !running, modifier = Modifier.fillMaxWidth())
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(4, 10, 20).forEach { n -> FilterChip(count == n, { if (!running) count = n }, { Text("$n paquets") }) }
                    }
                    Button(
                        onClick = {
                            if (running) {
                                activeJob?.cancel(); activeJob = null
                            } else {
                                activeJob = scope.launch {
                                    engine.ping(host.trim(), count = count).collect { p ->
                                        progress = p
                                        if (p.isComplete) activeJob = null
                                    }
                                }
                            }
                        },
                        modifier = Modifier.fillMaxWidth().height(46.dp)
                    ) { Text(if (running) "Arrêter" else "Lancer Ping") }
                }
            }
            progress?.let { p ->
                item {
                    ToolSectionCard("Statistiques${p.resolvedIp?.let { " · $it" }.orEmpty()}") {
                        if (running) LinearProgressIndicator(Modifier.fillMaxWidth())
                        p.error?.let { Text(it, color = ext.statusError, style = MaterialTheme.typography.bodySmall) }
                        val st = p.stats
                        Text(
                            String.format(
                                Locale.US, "Loss %.0f%% (%d/%d) · Min %.1f · Avg %.1f · Max %.1f · Mdev %.1f ms",
                                st.lossPercent, st.received, st.sent, st.minMs ?: 0.0, st.avgMs ?: 0.0, st.maxMs ?: 0.0, st.mdevMs ?: 0.0
                            ),
                            style = MonoNumericStyle.copy(fontSize = 11.sp),
                            color = if (st.lossPercent == 0.0 && st.received > 0) ext.statusOk else ext.statusWarn
                        )
                    }
                }
                items(p.samples, key = { it.seq }) { s ->
                    val txt = if (s.reachable) {
                        String.format(Locale.US, "seq=%d  %s  time=%.1f ms  ttl=%s", s.seq, s.ip, s.rttMs ?: 0.0, s.ttl?.toString() ?: "-")
                    } else "seq=%d  timeout".format(s.seq)
                    ToolSectionCard(txt) {
                        Text(if (s.reachable) "OK" else "PERDU", style = MonoNumericStyle.copy(fontSize = 10.sp), color = if (s.reachable) ext.statusOk else ext.statusError)
                    }
                }
            }
        }
    }
}

@Composable
fun TracerouteToolScreen(
    initialHost: String = "",
    onBack: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme; val ext = PingLynxThemeTokens.colors
    val engine = remember { NetToolsEngine() }
    val scope = rememberCoroutineScope()
    var host by remember(initialHost) { mutableStateOf(initialHost.ifBlank { "1.1.1.1" }) }
    var maxHops by remember { mutableIntStateOf(20) }
    var hops by remember { mutableStateOf<List<TracerouteHop>>(emptyList()) }
    var activeJob by remember { mutableStateOf<Job?>(null) }
    val running = activeJob?.isActive == true

    DisposableEffect(Unit) { onDispose { activeJob?.cancel() } }

    Column(modifier.fillMaxSize().background(cs.background)) {
        ToolTopBar("Traceroute TTL", onBack = { activeJob?.cancel(); onBack() })
        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item {
                ToolSectionCard("Paramètres Traceroute") {
                    OutlinedTextField(host, { host = it }, label = { Text("IP ou domaine cible") }, singleLine = true, enabled = !running, modifier = Modifier.fillMaxWidth())
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(12, 20, 30).forEach { n -> FilterChip(maxHops == n, { if (!running) maxHops = n }, { Text("$n sauts") }) }
                    }
                    Button(
                        onClick = {
                            if (running) {
                                activeJob?.cancel(); activeJob = null
                            } else {
                                hops = emptyList()
                                activeJob = scope.launch {
                                    engine.traceroute(host.trim(), maxHops = maxHops).collect { hop ->
                                        hops = hops + hop
                                    }
                                    activeJob = null
                                }
                            }
                        },
                        modifier = Modifier.fillMaxWidth().height(46.dp)
                    ) { Text(if (running) "Arrêter" else "Lancer Traceroute") }
                    if (running) LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            }
            items(hops, key = { it.ttl }) { hop ->
                val title = if (hop.timedOut) "${hop.ttl}  * * *" else String.format(
                    Locale.US, "%2d  %s  %.1f ms", hop.ttl, hop.ip ?: "?", hop.rttMs ?: 0.0
                )
                ToolSectionCard(title) {
                    val sub = when {
                        hop.reachedTarget -> "Cible atteinte${hop.hostname?.let { " · $it" }.orEmpty()}"
                        hop.timedOut -> "Délai dépassé"
                        else -> hop.hostname ?: "Relais intermédiaire"
                    }
                    Text(
                        sub,
                        style = MonoNumericStyle.copy(fontSize = 10.sp),
                        color = if (hop.reachedTarget) ext.statusOk else if (hop.timedOut) ext.statusWarn else cs.onSurfaceVariant
                    )
                }
            }
        }
    }
}

private enum class DnsRdapMode(val label: String) { DNS("DNS"), RDAP("RDAP / WHOIS") }

@Composable
fun DnsRdapToolScreen(
    initialQuery: String = "",
    defaultDns: String = "",
    onBack: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val ctx = LocalContext.current; val cs = MaterialTheme.colorScheme; val ext = PingLynxThemeTokens.colors
    val engine = remember(ctx) { DnsRdapEngine(ctx) }
    val scope = rememberCoroutineScope()
    var mode by remember { mutableStateOf(DnsRdapMode.DNS) }
    var query by remember(initialQuery) { mutableStateOf(initialQuery.ifBlank { "example.com" }) }
    var dnsServer by remember(defaultDns) { mutableStateOf(defaultDns) }
    var recordType by remember { mutableStateOf(DnsRecordType.A) }
    var forceTcp by remember { mutableStateOf(false) }
    var allowOnlineRdap by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var dnsResult by remember { mutableStateOf<DnsQueryResult?>(null) }
    var rdapResult by remember { mutableStateOf<RdapLookupResult?>(null) }

    LaunchedEffect(Unit) {
        if (dnsServer.isBlank()) {
            dnsServer = withContext(Dispatchers.IO) { engine.resolveSystemDnsServers().firstOrNull().orEmpty() }
        }
    }

    Column(modifier.fillMaxSize().background(cs.background)) {
        ToolTopBar("DNS & RDAP", onBack = onBack)
        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    DnsRdapMode.entries.forEach { m -> FilterChip(mode == m, { mode = m }, { Text(m.label) }) }
                }
            }
            item {
                ToolSectionCard(if (mode == DnsRdapMode.DNS) "Requête DNS (UDP/TCP)" else "Requête RDAP (HTTPS opt-in)") {
                    OutlinedTextField(query, { query = it }, label = { Text(if (mode == DnsRdapMode.DNS) "Domaine ou IP (PTR)" else "Domaine, IP publique ou AS") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    if (mode == DnsRdapMode.DNS) {
                        OutlinedTextField(dnsServer, { dnsServer = it }, label = { Text("Serveur DNS (optionnel)") }, placeholder = { Text("1.1.1.1") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            DnsRecordType.entries.forEach { t -> FilterChip(recordType == t, { recordType = t }, { Text(t.name) }) }
                        }
                        Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                            Text("Forcer TCP", style = MaterialTheme.typography.bodySmall)
                            Switch(forceTcp, { forceTcp = it })
                        }
                    } else {
                        Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                            Text("Autoriser HTTPS rdap.org", style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                            Switch(allowOnlineRdap, { allowOnlineRdap = it })
                        }
                    }
                    Button(
                        enabled = !busy && query.isNotBlank(),
                        onClick = {
                            busy = true
                            scope.launch {
                                if (mode == DnsRdapMode.DNS) {
                                    dnsResult = engine.query(query.trim(), recordType, dnsServer.trim().ifBlank { null }, forceTcp = forceTcp)
                                } else {
                                    rdapResult = engine.lookupRdap(query.trim(), allowOnlineLookup = allowOnlineRdap)
                                }
                                busy = false
                            }
                        },
                        modifier = Modifier.fillMaxWidth().height(46.dp)
                    ) { Text(if (busy) "Requête…" else "Exécuter") }
                }
            }
            if (mode == DnsRdapMode.DNS) {
                dnsResult?.let { res ->
                    item {
                        ToolSectionCard("${res.recordType.name} · ${res.rcodeName} (${res.transport.name}, ${res.elapsedMs}ms)") {
                            Text("Serveur : ${res.dnsServer.ifBlank { "-" }}", style = MonoNumericStyle.copy(fontSize = 10.sp), color = cs.onSurfaceVariant)
                            res.error?.let { Text(it, color = ext.statusError, style = MaterialTheme.typography.bodySmall) }
                            if (res.answers.isEmpty() && res.error == null) Text("Aucune réponse.", style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                            res.answers.forEach { a ->
                                HorizontalDivider(color = ext.hudBorder, thickness = 0.5.dp)
                                Text("${a.type.name} · TTL ${a.ttlSeconds}s", style = MonoNumericStyle.copy(fontSize = 10.sp), color = cs.primary)
                                Text(a.value, style = MonoNumericStyle.copy(fontSize = 11.sp))
                            }
                        }
                    }
                }
            } else {
                rdapResult?.let { r -> item { RdapSummaryCard(r) } }
            }
        }
    }
}

@Composable
fun IpGeoToolScreen(
    initialQuery: String = "",
    onBack: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val ctx = LocalContext.current; val cs = MaterialTheme.colorScheme
    val engine = remember(ctx) { DnsRdapEngine(ctx) }
    val scope = rememberCoroutineScope()
    var query by remember(initialQuery) { mutableStateOf(initialQuery.ifBlank { "1.1.1.1" }) }
    var onlineOptIn by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<RdapLookupResult?>(null) }

    Column(modifier.fillMaxSize().background(cs.background)) {
        ToolTopBar("IP Geolocation / ASN (Opt-in)", onBack = onBack)
        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item {
                ToolSectionCard("IP publique ou ASN") {
                    OutlinedTextField(query, { query = it }, label = { Text("IP publique ou AS (ex: 1.1.1.1)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf("1.1.1.1", "8.8.8.8", "9.9.9.9", "AS15169").forEach { q -> AssistChip({ query = q }, { Text(q) }) }
                    }
                    Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                        Text("Autoriser requête HTTPS rdap.org", style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                        Switch(onlineOptIn, { onlineOptIn = it })
                    }
                    Text("Hors ligne par défaut. Les adresses RFC1918/privées sont bloquées.", style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant)
                    Button(
                        enabled = !busy && query.isNotBlank(),
                        onClick = {
                            busy = true
                            scope.launch {
                                result = engine.lookupRdap(query.trim(), allowOnlineLookup = onlineOptIn)
                                busy = false
                            }
                        },
                        modifier = Modifier.fillMaxWidth().height(46.dp)
                    ) { Text(if (busy) "Analyse…" else "Rechercher") }
                }
            }
            result?.let { r -> item { RdapSummaryCard(r) } }
        }
    }
}

@Composable
private fun RdapSummaryCard(r: RdapLookupResult) {
    val cs = MaterialTheme.colorScheme; val ext = PingLynxThemeTokens.colors
    ToolSectionCard("RDAP · ${r.status.name} (${r.elapsedMs}ms)") {
        r.error?.let { Text(it, color = if (r.status == RdapStatus.OK) ext.statusOk else ext.statusWarn, style = MaterialTheme.typography.bodySmall) }
        if (r.country.isNotBlank()) Text("Pays : ${r.country}", style = MonoNumericStyle.copy(fontSize = 11.sp), color = cs.primary)
        if (r.name.isNotBlank()) Text("Réseau / Nom : ${r.name}", style = MonoNumericStyle.copy(fontSize = 11.sp))
        if (r.handle.isNotBlank()) Text("Handle : ${r.handle}", style = MonoNumericStyle.copy(fontSize = 10.sp), color = cs.onSurfaceVariant)
        if (r.cidr.isNotBlank()) Text("CIDR : ${r.cidr}", style = MonoNumericStyle.copy(fontSize = 11.sp), color = ext.statusOk)
        if (r.nameservers.isNotEmpty()) Text("NS : ${r.nameservers.joinToString(", ")}", style = MonoNumericStyle.copy(fontSize = 10.sp), color = cs.onSurfaceVariant)
        r.entities.take(5).forEach { e ->
            Text("• ${e.organization.ifBlank { e.handle }} (${e.roles.joinToString(",")})", style = MaterialTheme.typography.bodySmall)
        }
        r.events.entries.take(4).forEach { (k, v) ->
            Text("$k : $v", style = MonoNumericStyle.copy(fontSize = 10.sp), color = cs.onSurfaceVariant)
        }
    }
}

@Composable
fun WolToolScreen(
    initialMac: String = "",
    defaultBroadcast: String = "255.255.255.255",
    knownHosts: List<DiscoveredLanHost> = emptyList(),
    onBack: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme; val ext = PingLynxThemeTokens.colors
    val engine = remember { NetToolsEngine() }
    val scope = rememberCoroutineScope()
    var mac by remember(initialMac) { mutableStateOf(initialMac) }
    var broadcastIp by remember(defaultBroadcast) { mutableStateOf(defaultBroadcast.ifBlank { "255.255.255.255" }) }
    var port by remember { mutableIntStateOf(9) }
    var statusMsg by remember { mutableStateOf<Pair<Boolean, String>?>(null) }
    var sending by remember { mutableStateOf(false) }
    val hostsWithMac = remember(knownHosts) { knownHosts.filter { !it.mac.isNullOrBlank() } }

    Column(modifier.fillMaxSize().background(cs.background)) {
        ToolTopBar("Wake-on-LAN (Magic Packet)", onBack = onBack)
        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (hostsWithMac.isNotEmpty()) {
                item {
                    ToolSectionCard("Hôtes LAN connus") {
                        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            hostsWithMac.take(12).forEach { h ->
                                AssistChip({ mac = h.mac.orEmpty() }, { Text(h.hostname.ifBlank { h.ip }) })
                            }
                        }
                    }
                }
            }
            item {
                ToolSectionCard("Envoyer Magic Packet") {
                    OutlinedTextField(mac, { mac = it }, label = { Text("Adresse MAC (ex: AA:BB:CC:DD:EE:FF)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(broadcastIp, { broadcastIp = it }, label = { Text("IP broadcast IPv4") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(9, 7).forEach { p -> FilterChip(port == p, { port = p }, { Text("UDP/$p") }) }
                    }
                    Button(
                        enabled = !sending && mac.isNotBlank(),
                        onClick = {
                            sending = true
                            scope.launch {
                                val res = engine.sendWakeOnLan(mac.trim(), broadcastIp.trim(), port)
                                statusMsg = if (res.isSuccess) true to "Paquet magique envoyé à ${mac.trim().uppercase()} ($broadcastIp:$port)"
                                else false to (res.failureOrNull()?.message ?: "Échec WOL")
                                sending = false
                            }
                        },
                        modifier = Modifier.fillMaxWidth().height(46.dp)
                    ) { Text(if (sending) "Envoi…" else "Réveiller l'hôte") }
                    statusMsg?.let { (ok, msg) -> Text(msg, style = MaterialTheme.typography.bodySmall, color = if (ok) ext.statusOk else ext.statusError) }
                }
            }
        }
    }
}
