package com.example.wiprober.ui.features.tools

import androidx.compose.animation.AnimatedVisibility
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
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.wiprober.engine.tools.*
import com.example.wiprober.ui.theme.MonoNumericStyle
import com.example.wiprober.ui.theme.PingLynxThemeTokens
import kotlinx.coroutines.launch

/**
 * SNMP v1/v2c/v3 MIB Browser screen with offline MIB-II/`dot11` dictionary picker
 * and expandable OID walk results table.
 */
@Composable
fun SnmpMibScreen(
    initialHost: String = "",
    onBack: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme
    val ext = PingLynxThemeTokens.colors
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current
    val engine = remember { SnmpMibBrowserEngine() }

    var host by remember { mutableStateOf(initialHost) }
    var port by remember { mutableStateOf("161") }
    var version by remember { mutableStateOf(SnmpVersion.V2C) }
    var community by remember { mutableStateOf("public") }
    var v3User by remember { mutableStateOf("") }
    var v3AuthPass by remember { mutableStateOf("") }
    var v3PrivPass by remember { mutableStateOf("") }
    var oidInput by remember { mutableStateOf("1.3.6.1.2.1.1") }
    var mibCategory by remember { mutableStateOf<MibCategory?>(MibCategory.SYSTEM) }

    var running by remember { mutableStateOf(false) }
    var statusText by remember { mutableStateOf<String?>(null) }
    val results = remember { mutableStateListOf<SnmpVarBind>() }
    var expandedOid by remember { mutableStateOf<String?>(null) }

    fun buildTarget(): SnmpTarget = SnmpTarget(
        host = host.trim(),
        port = port.toIntOrNull() ?: 161,
        version = version,
        community = community,
        v3Username = v3User.trim(),
        v3SecurityLevel = when {
            version != SnmpVersion.V3 -> SnmpSecurityLevel.NO_AUTH_NO_PRIV
            v3PrivPass.isNotEmpty() -> SnmpSecurityLevel.AUTH_PRIV
            v3AuthPass.isNotEmpty() -> SnmpSecurityLevel.AUTH_NO_PRIV
            else -> SnmpSecurityLevel.NO_AUTH_NO_PRIV
        },
        v3AuthPassword = v3AuthPass,
        v3PrivProtocol = if (v3PrivPass.isNotEmpty()) SnmpPrivProtocol.AES128 else SnmpPrivProtocol.NONE,
        v3PrivPassword = v3PrivPass
    )

    Column(modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Retour") }
            Column(Modifier.weight(1f)) {
                Text("SNMP & MIB Browser", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                Text("${SnmpMibDictionary.ENTRIES.size} OIDs MIB-II / dot11 offline", style = MonoNumericStyle.copy(fontSize = 10.sp), color = cs.onSurfaceVariant)
            }
            if (running) CircularProgressIndicator(Modifier.size(18.dp).padding(end = 8.dp), strokeWidth = 2.dp)
        }

        LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item {
                ToolSectionCard("Cible SNMP") {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        SnmpVersion.entries.forEach { v -> FilterChip(version == v, { version = v }, { Text(v.name) }) }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        OutlinedTextField(host, { host = it }, label = { Text("IP / Hôte") }, singleLine = true, modifier = Modifier.weight(2f))
                        OutlinedTextField(port, { port = it.filter(Char::isDigit) }, label = { Text("Port") }, singleLine = true, modifier = Modifier.weight(0.8f))
                    }
                    if (version != SnmpVersion.V3) {
                        OutlinedTextField(community, { community = it }, label = { Text("Community") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    } else {
                        OutlinedTextField(v3User, { v3User = it }, label = { Text("USM Username") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            OutlinedTextField(v3AuthPass, { v3AuthPass = it }, label = { Text("Auth (SHA-256)") }, singleLine = true, visualTransformation = PasswordVisualTransformation(), modifier = Modifier.weight(1f))
                            OutlinedTextField(v3PrivPass, { v3PrivPass = it }, label = { Text("Priv (AES-128)") }, singleLine = true, visualTransformation = PasswordVisualTransformation(), modifier = Modifier.weight(1f))
                        }
                    }
                    OutlinedTextField(oidInput, { oidInput = it }, label = { Text("OID personnalisé ou racine WALK") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            enabled = !running && host.isNotBlank(),
                            modifier = Modifier.weight(1f),
                            onClick = {
                                running = true; statusText = null; results.clear()
                                scope.launch {
                                    val res = engine.get(buildTarget(), listOf(oidInput))
                                    results.addAll(res.varBinds)
                                    statusText = res.errorMessage ?: "GET OK · ${res.varBinds.size} entrée(s) · ${res.latencyMs} ms"
                                    running = false
                                }
                            }
                        ) { Text("GET") }
                        Button(
                            enabled = !running && host.isNotBlank(),
                            modifier = Modifier.weight(1f),
                            onClick = {
                                running = true; statusText = "WALK en cours…"; results.clear()
                                scope.launch {
                                    engine.walk(buildTarget(), oidInput, maxEntries = 128).collect { vb -> results.add(vb) }
                                    statusText = "WALK terminé · ${results.size} OID(s)"
                                    running = false
                                }
                            }
                        ) { Text("WALK") }
                    }
                    statusText?.let { st ->
                        Text(st, style = MonoNumericStyle.copy(fontSize = 11.sp), color = if (results.isNotEmpty()) ext.statusOk else ext.statusWarn)
                    }
                }
            }

            item {
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    MibCategory.entries.forEach { cat ->
                        FilterChip(mibCategory == cat, { mibCategory = if (mibCategory == cat) null else cat }, { Text(cat.name) })
                    }
                }
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    SnmpMibDictionary.search("", mibCategory).take(12).forEach { entry ->
                        AssistChip(onClick = { oidInput = entry.oid }, label = { Text(entry.name, style = MonoNumericStyle.copy(fontSize = 10.sp)) })
                    }
                }
            }

            items(results, key = { it.oid }) { vb ->
                val isOpen = expandedOid == vb.oid
                Surface(
                    color = cs.surfaceContainer,
                    shape = RoundedCornerShape(8.dp),
                    border = BorderStroke(0.6.dp, ext.hudBorder),
                    modifier = Modifier.fillMaxWidth().clickable { expandedOid = if (isOpen) null else vb.oid }
                ) {
                    Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                            Text(vb.name, style = MonoNumericStyle.copy(fontSize = 12.sp, fontWeight = FontWeight.Bold), color = cs.primary, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                            Text(vb.valueType.name, style = MonoNumericStyle.copy(fontSize = 9.sp), color = cs.onSurfaceVariant)
                        }
                        Text(vb.displayValue, style = MonoNumericStyle.copy(fontSize = 11.sp), maxLines = if (isOpen) 10 else 1, overflow = TextOverflow.Ellipsis)
                        AnimatedVisibility(isOpen) {
                            Row(Modifier.fillMaxWidth().padding(top = 4.dp), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                                Text("OID: ${vb.oid}", style = MonoNumericStyle.copy(fontSize = 10.sp), color = cs.onSurfaceVariant, modifier = Modifier.weight(1f))
                                TextButton({ clipboard.setText(AnnotatedString("${vb.name} (${vb.oid}) = ${vb.displayValue}")) }) {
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
