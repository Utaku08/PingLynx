package com.example.wiprober.ui.features.tools

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.wiprober.core.oui.OuiLookupRepository
import com.example.wiprober.engine.integrations.*
import com.example.wiprober.engine.network.*
import com.example.wiprober.mapper.engine.LanDiscoveryProtocol
import com.example.wiprober.mapper.engine.MapperSettings
import com.example.wiprober.mapper.engine.RfBand
import com.example.wiprober.mapper.engine.radio.ScannedAp
import com.example.wiprober.ui.features.analyzer.AnalyzerSecurityBridge
import com.example.wiprober.ui.features.analyzer.ChannelStarBadgesRow
import com.example.wiprober.ui.features.analyzer.SecurityAuditCard
import com.example.wiprober.ui.theme.MonoNumericStyle
import com.example.wiprober.ui.theme.PingLynxThemeTokens
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun UpnpMdnsToolScreen(
    defaultCidr: String = "192.168.1.0/24",
    settings: MapperSettings = MapperSettings(),
    onBack: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val ctx = LocalContext.current; val cs = MaterialTheme.colorScheme; val ext = PingLynxThemeTokens.colors
    val engine = remember(ctx) { LanDiscoveryEngine(ctx) }
    val scope = rememberCoroutineScope()
    var cidr by remember(defaultCidr) { mutableStateOf(defaultCidr) }
    var useUpnp by remember { mutableStateOf(true) }
    var useMdns by remember { mutableStateOf(true) }
    var useUbnt by remember { mutableStateOf(true) }
    var progress by remember { mutableStateOf<LanDiscoveryProgress?>(null) }
    var activeJob by remember { mutableStateOf<Job?>(null) }
    val running = activeJob?.isActive == true

    DisposableEffect(Unit) { onDispose { activeJob?.cancel() } }

    Column(modifier.fillMaxSize().background(cs.background)) {
        ToolTopBar("UPnP / mDNS / UBNT", onBack = { activeJob?.cancel(); onBack() })
        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item {
                ToolSectionCard("Protocoles de découverte") {
                    OutlinedTextField(cidr, { cidr = it }, label = { Text("CIDR LAN") }, singleLine = true, enabled = !running, modifier = Modifier.fillMaxWidth())
                    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        FilterChip(useUpnp, { if (!running) useUpnp = !useUpnp }, { Text("UPnP/SSDP") })
                        FilterChip(useMdns, { if (!running) useMdns = !useMdns }, { Text("mDNS/Bonjour") })
                        FilterChip(useUbnt, { if (!running) useUbnt = !useUbnt }, { Text("UBNT") })
                    }
                    Button(
                        enabled = useUpnp || useMdns || useUbnt || running,
                        onClick = {
                            if (running) {
                                activeJob?.cancel(); activeJob = null
                            } else {
                                val protos = buildSet {
                                    if (useUpnp) add(LanDiscoveryProtocol.UPNP)
                                    if (useMdns) add(LanDiscoveryProtocol.MDNS)
                                    if (useUbnt) add(LanDiscoveryProtocol.UBNT)
                                }
                                activeJob = scope.launch {
                                    engine.discover(settings.copy(lanProtocols = protos), cidr.trim()).collect { p ->
                                        progress = p
                                        if (p.isComplete) activeJob = null
                                    }
                                }
                            }
                        },
                        modifier = Modifier.fillMaxWidth().height(46.dp)
                    ) { Text(if (running) "Arrêter" else "Découvrir") }
                    progress?.let { p ->
                        if (running && p.totalCount > 0) LinearProgressIndicator({ p.scannedCount.toFloat() / p.totalCount.coerceAtLeast(1) }, Modifier.fillMaxWidth())
                        p.error?.let { Text(it, color = ext.statusError, style = MaterialTheme.typography.bodySmall) }
                        Text("${p.hosts.size} équipement(s) · ${p.elapsedMs}ms", style = MonoNumericStyle.copy(fontSize = 11.sp), color = ext.statusOk)
                    }
                }
            }
            val hosts = progress?.hosts.orEmpty()
            items(hosts, key = { it.ip }) { h ->
                ToolSectionCard(h.hostname.ifBlank { h.ip }) {
                    Text(
                        "${h.ip}${h.vendor.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()}",
                        style = MonoNumericStyle.copy(fontSize = 11.sp),
                        color = cs.primary
                    )
                    val meta = listOfNotNull(
                        h.discoveredBy.takeIf { it.isNotEmpty() }?.joinToString(",") { it.name },
                        h.serviceTags.takeIf { it.isNotEmpty() }?.joinToString(" · ")
                    )
                    if (meta.isNotEmpty()) Text(meta.joinToString(" | "), style = MonoNumericStyle.copy(fontSize = 10.sp), color = cs.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

@Composable
fun NetbiosLlmnrToolScreen(
    defaultCidr: String = "192.168.1.0/24",
    defaultTargetIp: String = "",
    settings: MapperSettings = MapperSettings(),
    onBack: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val ctx = LocalContext.current; val cs = MaterialTheme.colorScheme; val ext = PingLynxThemeTokens.colors
    val engine = remember(ctx) { LanDiscoveryEngine(ctx) }
    val scope = rememberCoroutineScope()
    var targetIp by remember(defaultTargetIp) { mutableStateOf(defaultTargetIp.ifBlank { "192.168.1.1" }) }
    var llmnrResult by remember { mutableStateOf<String?>(null) }
    var llmnrBusy by remember { mutableStateOf(false) }
    var cidr by remember(defaultCidr) { mutableStateOf(defaultCidr) }
    var nbProgress by remember { mutableStateOf<LanDiscoveryProgress?>(null) }
    var nbJob by remember { mutableStateOf<Job?>(null) }
    val nbRunning = nbJob?.isActive == true
    var ipv6List by remember { mutableStateOf<List<Ipv6NeighborInfo>>(emptyList()) }
    var ipv6Busy by remember { mutableStateOf(false) }

    DisposableEffect(Unit) { onDispose { nbJob?.cancel() } }

    Column(modifier.fillMaxSize().background(cs.background)) {
        ToolTopBar("NetBIOS / LLMNR / IPv6", onBack = { nbJob?.cancel(); onBack() })
        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item {
                ToolSectionCard("Sonde PTR LLMNR") {
                    OutlinedTextField(targetIp, { targetIp = it }, label = { Text("IPv4 cible") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    Button(
                        enabled = !llmnrBusy && targetIp.isNotBlank(),
                        onClick = {
                            llmnrBusy = true
                            scope.launch {
                                val res = withContext(Dispatchers.IO) { LanProtocolProbes.probeLlmnrPtr(targetIp.trim()) }
                                llmnrResult = res?.let { "${it.ip} → ${it.hostname}" } ?: "Aucune réponse LLMNR pour ${targetIp.trim()}"
                                llmnrBusy = false
                            }
                        },
                        modifier = Modifier.fillMaxWidth().height(44.dp)
                    ) { Text(if (llmnrBusy) "Sonde…" else "Sonder LLMNR") }
                    llmnrResult?.let { Text(it, style = MonoNumericStyle.copy(fontSize = 11.sp), color = cs.primary) }
                }
            }
            item {
                ToolSectionCard("Balayage NetBIOS LAN") {
                    OutlinedTextField(cidr, { cidr = it }, label = { Text("CIDR LAN") }, singleLine = true, enabled = !nbRunning, modifier = Modifier.fillMaxWidth())
                    Button(
                        onClick = {
                            if (nbRunning) {
                                nbJob?.cancel(); nbJob = null
                            } else {
                                nbJob = scope.launch {
                                    val protos = setOf(LanDiscoveryProtocol.NETBIOS, LanDiscoveryProtocol.MDNS)
                                    engine.discover(settings.copy(lanProtocols = protos), cidr.trim()).collect { p ->
                                        nbProgress = p
                                        if (p.isComplete) nbJob = null
                                    }
                                }
                            }
                        },
                        modifier = Modifier.fillMaxWidth().height(44.dp)
                    ) { Text(if (nbRunning) "Arrêter" else "Scanner NetBIOS") }
                    nbProgress?.let { p ->
                        if (nbRunning && p.totalCount > 0) LinearProgressIndicator({ p.scannedCount.toFloat() / p.totalCount.coerceAtLeast(1) }, Modifier.fillMaxWidth())
                        Text("${p.hosts.size} hôte(s) · ${p.elapsedMs}ms", style = MonoNumericStyle.copy(fontSize = 11.sp), color = ext.statusOk)
                    }
                }
            }
            items(nbProgress?.hosts.orEmpty(), key = { "nb_${it.ip}" }) { h ->
                ToolSectionCard(h.hostname.ifBlank { h.ip }) {
                    Text("${h.ip}${h.mac?.let { " · $it" }.orEmpty()}${h.vendor.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()}", style = MonoNumericStyle.copy(fontSize = 10.sp), color = cs.onSurfaceVariant)
                }
            }
            item {
                ToolSectionCard("Voisins IPv6 & EUI-64") {
                    Button(
                        enabled = !ipv6Busy,
                        onClick = {
                            ipv6Busy = true
                            scope.launch {
                                ipv6List = withContext(Dispatchers.IO) { LanProtocolProbes.discoverIpv6Neighbors() }
                                ipv6Busy = false
                            }
                        },
                        modifier = Modifier.fillMaxWidth().height(44.dp)
                    ) { Text(if (ipv6Busy) "Découverte…" else "Découvrir voisins IPv6") }
                    if (ipv6List.isNotEmpty()) Text("${ipv6List.size} adresse(s) détectée(s)", style = MonoNumericStyle.copy(fontSize = 11.sp), color = ext.statusOk)
                }
            }
            items(ipv6List, key = { it.ipv6Address }) { n ->
                ToolSectionCard(n.ipv6Address) {
                    val info = listOfNotNull(
                        n.scopeInterface.ifBlank { null },
                        n.derivedMac?.let { "EUI-64 $it" },
                        n.hostname.ifBlank { null },
                        if (n.isLocal) "local" else "voisin"
                    )
                    Text(info.joinToString(" · "), style = MonoNumericStyle.copy(fontSize = 10.sp), color = cs.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
fun MacOuiToolScreen(
    initialMac: String = "",
    onBack: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val ctx = LocalContext.current; val cs = MaterialTheme.colorScheme; val ext = PingLynxThemeTokens.colors
    var repo by remember { mutableStateOf<OuiLookupRepository?>(null) }
    var macInput by remember(initialMac) { mutableStateOf(initialMac) }

    LaunchedEffect(Unit) {
        repo = withContext(Dispatchers.IO) { OuiLookupRepository.getInstance(ctx) }
    }

    val lookup = remember(repo, macInput) { repo?.lookup(macInput.trim(), enabled = true) }

    Column(modifier.fillMaxSize().background(cs.background)) {
        ToolTopBar("MAC / OUI (100% Offline)", onBack = onBack)
        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item {
                ToolSectionCard("Base IEEE OUI locale") {
                    Text(
                        repo?.let { "${it.entryCount} préfixes · ${it.vendorCount} constructeurs" } ?: "Chargement de la base offline…",
                        style = MonoNumericStyle.copy(fontSize = 11.sp),
                        color = ext.statusOk
                    )
                    OutlinedTextField(macInput, { macInput = it }, label = { Text("Adresse MAC ou préfixe OUI (6 hex)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf("DC:A6:32", "F0:9F:C2", "02:00:00:00:00:01").forEach { sample ->
                            AssistChip({ macInput = sample }, { Text(sample) })
                        }
                    }
                }
            }
            if (macInput.isNotBlank()) {
                item {
                    ToolSectionCard("Résultat OUI") {
                        if (lookup == null) {
                            Text("Format MAC/OUI invalide (attendu : min 6 caractères hex).", color = ext.statusWarn, style = MaterialTheme.typography.bodySmall)
                        } else {
                            Text("OUI : ${lookup.ouiHex}", style = MonoNumericStyle.copy(fontSize = 12.sp, fontWeight = FontWeight.Bold), color = cs.primary)
                            Text("Constructeur : ${lookup.vendor ?: "Inconnu"}", style = MaterialTheme.typography.titleSmall, color = if (lookup.vendor != null) ext.statusOk else cs.onSurfaceVariant)
                            Text(
                                "Type : ${if (lookup.isMulticast) "Multicast" else "Unicast"} · Administration : ${if (lookup.isLocallyAdministered) "Locale / Aléatoire (LAA)" else "Universelle (IEEE)"}",
                                style = MonoNumericStyle.copy(fontSize = 10.sp),
                                color = cs.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun RfSecurityAuditToolScreen(
    aps: List<ScannedAp> = emptyList(),
    spectrumBand: RfBand = RfBand.GHZ_2_4,
    onSelectBand: (RfBand) -> Unit = {},
    onBack: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme
    val auditReport = remember(aps) { AnalyzerSecurityBridge.auditScannedAps(aps) }
    val bandReport = remember(aps, spectrumBand) { AnalyzerSecurityBridge.rateSpectrumBand(spectrumBand, aps) }

    Column(modifier.fillMaxSize().background(cs.background)) {
        ToolTopBar("Audit Sécurité RF", onBack = onBack)
        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            item {
                Text("${aps.size} point(s) d'accès analysé(s) passivement", style = MonoNumericStyle.copy(fontSize = 11.sp), color = cs.onSurfaceVariant)
            }
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(RfBand.GHZ_2_4 to "2.4 GHz", RfBand.GHZ_5 to "5 GHz", RfBand.GHZ_6 to "6 GHz").forEach { (b, lbl) ->
                        FilterChip(spectrumBand == b, { onSelectBand(b) }, { Text(lbl) })
                    }
                }
            }
            item { ChannelStarBadgesRow(bandReport) }
            item { SecurityAuditCard(auditReport) }
        }
    }
}

@Composable
fun PcapCaptureToolScreen(
    safTreeUri: String? = null,
    onLaunchIntent: (Intent) -> Unit = {},
    onBack: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val ctx = LocalContext.current; val cs = MaterialTheme.colorScheme; val ext = PingLynxThemeTokens.colors
    val bridge = remember { PcapDroidBridge() }
    var refreshTick by remember { mutableIntStateOf(0) }
    var availability by remember { mutableStateOf<PcapDroidAvailability?>(null) }
    var fileName by remember { mutableStateOf("pinglynx_capture.pcap") }
    var appFilter by remember { mutableStateOf("") }
    var iface by remember { mutableStateOf("") }
    var tlsDecrypt by remember { mutableStateOf(false) }
    var feedback by remember { mutableStateOf<String?>(null) }
    var lastStatus by remember { mutableStateOf<PcapCaptureStatus?>(null) }

    LaunchedEffect(refreshTick) {
        availability = withContext(Dispatchers.IO) { bridge.checkAvailability(ctx) }
    }

    val pcapLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        lastStatus = bridge.parseActivityResult(res.resultCode, res.data)
    }

    fun dispatch(result: PcapIntentResult) {
        when (result) {
            is PcapIntentResult.Ready -> {
                feedback = null
                runCatching { pcapLauncher.launch(result.intent) }
                    .onFailure { feedback = "Impossible de lancer PCAPdroid : ${it.message}" }
            }
            is PcapIntentResult.AppNotInstalled -> feedback = result.message
            is PcapIntentResult.InvalidConfig -> feedback = result.reason
        }
    }

    Column(modifier.fillMaxSize().background(cs.background)) {
        ToolTopBar(
            title = "Capture PCAP (PCAPdroid)",
            onBack = onBack,
            trailing = { IconButton({ refreshTick++ }) { Icon(Icons.Rounded.Refresh, "Re-vérifier") } }
        )
        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item {
                ToolSectionCard("Pont Intent PCAPdroid (zéro GPL)") {
                    when (val a = availability) {
                        null -> Text("Vérification…", style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                        is PcapDroidAvailability.Installed -> Text(
                            "Installé : v${a.versionName} (${a.versionCode})",
                            style = MonoNumericStyle.copy(fontSize = 11.sp),
                            color = ext.statusOk
                        )
                        is PcapDroidAvailability.NotInstalled -> {
                            Text("PCAPdroid (${a.packageName}) n'est pas installé.", style = MaterialTheme.typography.bodySmall, color = ext.statusWarn)
                            OutlinedButton(
                                onClick = { onLaunchIntent(Intent(Intent.ACTION_VIEW, Uri.parse(a.fdroidUrl))) },
                                modifier = Modifier.fillMaxWidth()
                            ) { Text("Installer depuis F-Droid") }
                        }
                    }
                    Text("Destination SAF : ${safTreeUri ?: "Documents/PingLynx"}", style = MonoNumericStyle.copy(fontSize = 10.sp), color = cs.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
            item {
                ToolSectionCard("Configuration de capture") {
                    OutlinedTextField(fileName, { fileName = it }, label = { Text("Nom du fichier .pcap/.pcapng") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(appFilter, { appFilter = it }, label = { Text("Filtre package app (optionnel)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(iface, { iface = it }, label = { Text("Interface (ex: wlan0, optionnel)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                        Text("Déchiffrement TLS", style = MaterialTheme.typography.bodySmall)
                        Switch(tlsDecrypt, { tlsDecrypt = it })
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Button(
                            onClick = {
                                val cfg = PcapCaptureConfig(
                                    pcapFileName = fileName,
                                    targetAppPackage = appFilter.ifBlank { null },
                                    tlsDecryption = tlsDecrypt,
                                    captureInterface = iface.ifBlank { null }
                                )
                                dispatch(bridge.prepareStartCaptureIntent(ctx, cfg))
                            },
                            modifier = Modifier.weight(1f)
                        ) { Text("Démarrer") }
                        OutlinedButton(onClick = { dispatch(bridge.prepareStatusIntent(ctx)) }, modifier = Modifier.weight(1f)) { Text("Statut") }
                        OutlinedButton(onClick = { dispatch(bridge.prepareStopCaptureIntent(ctx)) }, modifier = Modifier.weight(1f)) { Text("Arrêter") }
                    }
                    feedback?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = ext.statusError) }
                }
            }
            lastStatus?.let { st ->
                item {
                    ToolSectionCard("Dernier statut · ${if (st.running) "ACTIF" else "INACTIF"}") {
                        Text("TX : ${st.packetsSent} pkts (${st.bytesSent} B) · RX : ${st.packetsReceived} pkts (${st.bytesReceived} B)", style = MonoNumericStyle.copy(fontSize = 11.sp))
                        if (st.message.isNotBlank()) Text(st.message, style = MaterialTheme.typography.bodySmall, color = if (st.ok) ext.statusOk else ext.statusWarn)
                        st.pcapUri?.let { Text("URI : $it", style = MonoNumericStyle.copy(fontSize = 10.sp), color = cs.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis) }
                    }
                }
            }
        }
    }
}
