package com.example.wiprober.ui.features.tools

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.wiprober.engine.integrations.*
import com.example.wiprober.ui.theme.MonoNumericStyle
import com.example.wiprober.ui.theme.PingLynxThemeTokens
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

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
