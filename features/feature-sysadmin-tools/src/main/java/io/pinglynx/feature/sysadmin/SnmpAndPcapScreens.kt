package io.pinglynx.feature.sysadmin

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.wiprober.ui.theme.MonoNumericStyle
import com.example.wiprober.ui.theme.PingLynxThemeTokens

private val COMMON_MIB_PRESETS = listOf(
    "sysDescr" to "1.3.6.1.2.1.1.1.0",
    "sysUpTime" to "1.3.6.1.2.1.1.3.0",
    "sysName" to "1.3.6.1.2.1.1.5.0",
    "system" to "1.3.6.1.2.1.1",
    "interfaces" to "1.3.6.1.2.1.2",
    "ipAddrTable" to "1.3.6.1.2.1.4.20",
    "dot11" to "1.2.840.10036"
)

/** Pure Compose M3 SNMP v1/v2c/v3 GET/WALK browser with quick MIB search presets. */
@Composable
fun SnmpMibScreen(
    state: SysadminSessionUiState,
    initialHost: String = "",
    onGet: (SnmpRequest) -> Unit,
    onWalk: (SnmpRequest) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme
    val ext = PingLynxThemeTokens.colors
    val clipboard = LocalClipboardManager.current

    var host by remember(initialHost) { mutableStateOf(initialHost) }
    var port by remember { mutableStateOf("161") }
    var version by remember { mutableStateOf(SnmpVersion.V2C) }
    var community by remember { mutableStateOf("public") }
    var v3User by remember { mutableStateOf("") }
    var oidInput by remember { mutableStateOf("1.3.6.1.2.1.1") }
    var mibSearch by remember { mutableStateOf("") }
    var expandedOid by remember { mutableStateOf<String?>(null) }

    val filteredPresets = remember(mibSearch) {
        val q = mibSearch.trim().lowercase()
        if (q.isEmpty()) COMMON_MIB_PRESETS
        else COMMON_MIB_PRESETS.filter { it.first.lowercase().contains(q) || it.second.contains(q) }
    }

    fun buildRequest(): SnmpRequest = SnmpRequest(
        host = host.trim(),
        port = port.toIntOrNull() ?: 161,
        version = version,
        community = community.trim().ifEmpty { "public" },
        oid = oidInput.trim(),
        v3User = v3User.trim()
    )

    Column(modifier.fillMaxSize()) {
        SysadminTopBar(
            title = "SNMP & MIB Browser",
            subtitle = "v1 / v2c / v3 • GET & WALK • MIB-II / dot11",
            onBack = onBack,
            trailing = {
                if (state.snmpLoading) {
                    CircularProgressIndicator(Modifier.size(18.dp).padding(end = 8.dp), strokeWidth = 2.dp)
                }
            }
        )
        LazyColumn(
            Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            item {
                SysadminSectionCard("Cible SNMP") {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        SnmpVersion.entries.forEach { v ->
                            FilterChip(version == v, { version = v }, { Text(v.name) })
                        }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        OutlinedTextField(host, { host = it }, label = { Text("IP / Hôte") }, singleLine = true, modifier = Modifier.weight(2f))
                        OutlinedTextField(port, { port = it.filter(Char::isDigit).take(5) }, label = { Text("Port") }, singleLine = true, modifier = Modifier.weight(0.8f))
                    }
                    if (version != SnmpVersion.V3) {
                        OutlinedTextField(community, { community = it }, label = { Text("Community") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    } else {
                        OutlinedTextField(v3User, { v3User = it }, label = { Text("USM Username (v3)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    }
                    OutlinedTextField(oidInput, { oidInput = it }, label = { Text("OID ou racine WALK") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            enabled = !state.snmpLoading && host.isNotBlank() && oidInput.isNotBlank(),
                            modifier = Modifier.weight(1f),
                            onClick = { onGet(buildRequest()) }
                        ) { Text("GET") }
                        Button(
                            enabled = !state.snmpLoading && host.isNotBlank() && oidInput.isNotBlank(),
                            modifier = Modifier.weight(1f),
                            onClick = { onWalk(buildRequest()) }
                        ) { Text("WALK") }
                    }
                    state.snmpError?.let { err ->
                        Text(err, style = MonoNumericStyle.copy(fontSize = 11.sp), color = ext.statusError)
                    }
                }
            }
            item {
                OutlinedTextField(
                    value = mibSearch,
                    onValueChange = { mibSearch = it },
                    placeholder = { Text("Rechercher un OID MIB (ex: sysName, dot11…)") },
                    leadingIcon = { Icon(Icons.Rounded.Search, null, Modifier.size(16.dp)) },
                    singleLine = true,
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth()
                )
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(top = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    filteredPresets.forEach { (label, oid) ->
                        AssistChip(
                            onClick = { oidInput = oid },
                            label = { Text(label, style = MonoNumericStyle.copy(fontSize = 10.sp)) }
                        )
                    }
                }
            }
            if (state.snmpResults.isNotEmpty()) {
                item {
                    Text(
                        "Résultats (${state.snmpResults.size})",
                        style = MaterialTheme.typography.labelLarge,
                        color = ext.statusOk
                    )
                }
            }
            items(state.snmpResults, key = { it.oid }) { vb ->
                val isOpen = expandedOid == vb.oid
                Surface(
                    color = cs.surfaceContainer,
                    shape = RoundedCornerShape(8.dp),
                    border = BorderStroke(0.6.dp, ext.hudBorder),
                    modifier = Modifier.fillMaxWidth().clickable { expandedOid = if (isOpen) null else vb.oid }
                ) {
                    Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                            Text(
                                text = vb.symbol.ifBlank { vb.oid },
                                style = MonoNumericStyle.copy(fontSize = 12.sp, fontWeight = FontWeight.Bold),
                                color = cs.primary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            Text(vb.type, style = MonoNumericStyle.copy(fontSize = 9.sp), color = cs.onSurfaceVariant)
                        }
                        Text(vb.value, style = MonoNumericStyle.copy(fontSize = 11.sp), maxLines = if (isOpen) 10 else 1, overflow = TextOverflow.Ellipsis)
                        AnimatedVisibility(isOpen) {
                            Row(
                                Modifier.fillMaxWidth().padding(top = 4.dp),
                                Arrangement.SpaceBetween,
                                Alignment.CenterVertically
                            ) {
                                Text("OID: ${vb.oid}", style = MonoNumericStyle.copy(fontSize = 10.sp), color = cs.onSurfaceVariant, modifier = Modifier.weight(1f))
                                TextButton(onClick = { clipboard.setText(AnnotatedString("${vb.symbol.ifBlank { vb.oid }} (${vb.oid}) = ${vb.value}")) }) {
                                    Text("Copier", fontSize = 11.sp)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Pure Compose M3 PCAPdroid bridge screen; zero raw Intent construction or Context access. */
@Composable
fun PcapCaptureScreen(
    state: SysadminUtilitiesUiState,
    safDestinationLabel: String = "Documents/PingLynx",
    onRefresh: () -> Unit,
    onLaunchCapture: (String) -> Unit,
    onInstallClick: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme
    val ext = PingLynxThemeTokens.colors
    var targetFilter by remember { mutableStateOf("") }

    Column(modifier.fillMaxSize().background(cs.background)) {
        SysadminTopBar(
            title = "Capture PCAP (PCAPdroid)",
            subtitle = "Pont externe via port (zéro GPL)",
            onBack = onBack,
            trailing = {
                IconButton(onClick = onRefresh) { Icon(Icons.Rounded.Refresh, "Re-vérifier") }
            }
        )
        LazyColumn(
            Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            item {
                SysadminSectionCard("Disponibilité PCAPdroid") {
                    val status = state.pcapStatus
                    if (status.installed) {
                        Text(
                            text = "Installé : ${status.packageName}" + (status.versionName?.let { " (v$it)" } ?: ""),
                            style = MonoNumericStyle.copy(fontSize = 11.sp),
                            color = ext.statusOk
                        )
                    } else {
                        Text(
                            text = "PCAPdroid (${status.packageName}) n'est pas installé.",
                            style = MaterialTheme.typography.bodySmall,
                            color = ext.statusWarn
                        )
                        OutlinedButton(onClick = onInstallClick, modifier = Modifier.fillMaxWidth()) {
                            Text("Installer PCAPdroid (F-Droid)")
                        }
                    }
                    Text(
                        text = "Destination SAF : $safDestinationLabel",
                        style = MonoNumericStyle.copy(fontSize = 10.sp),
                        color = cs.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            item {
                SysadminSectionCard("Configuration de capture") {
                    OutlinedTextField(
                        value = targetFilter,
                        onValueChange = { targetFilter = it },
                        label = { Text("Filtre package app / hôte (optionnel)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Button(
                        enabled = state.pcapStatus.installed,
                        onClick = { onLaunchCapture(targetFilter.trim()) },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Démarrer la capture")
                    }
                    if (state.pcapLaunched) {
                        Text("Capture demandée via PCAPdroid.", style = MonoNumericStyle.copy(fontSize = 11.sp), color = ext.statusOk)
                    }
                    state.message?.let { msg ->
                        Text(msg, style = MaterialTheme.typography.bodySmall, color = ext.statusError)
                    }
                }
            }
        }
    }
}
