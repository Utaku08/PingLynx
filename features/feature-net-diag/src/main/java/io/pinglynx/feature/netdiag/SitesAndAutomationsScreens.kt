package io.pinglynx.feature.netdiag

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.wiprober.engine.tools.*
import com.example.wiprober.ui.theme.MonoNumericStyle
import com.example.wiprober.ui.theme.PingLynxThemeTokens
import java.util.Locale

/** Pure Compose M3 screen for Sites Uptime Monitor (HTTP/HTTPS/TCP) and Data Usage summary. */
@Composable
fun SitesMonitorScreen(
    state: SitesMonitorUiState,
    onBack: () -> Unit,
    onAddSite: (MonitoredSite) -> Unit,
    onDeleteSite: (Long) -> Unit,
    onProbeSite: (MonitoredSite) -> Unit,
    onProbeAll: () -> Unit,
    onSchedulePeriodic: () -> Unit,
    onRefreshUsage: () -> Unit,
    onOpenUsageAccessSettings: () -> Unit,
    modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme
    val ext = PingLynxThemeTokens.colors
    var showAddDialog by remember { mutableStateOf(false) }

    Column(modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Retour") }
            Column(Modifier.weight(1f)) {
                Text(
                    if (state.showDataUsageFirst) "Conso Data & Sites Monitor" else "Sites Uptime Monitor",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold
                )
                Text("HTTP(S)/TCP WorkManager • Rx/Tx Wi-Fi & Mobile", style = MonoNumericStyle.copy(fontSize = 10.sp), color = cs.onSurfaceVariant)
            }
            IconButton(onClick = { showAddDialog = true }) { Icon(Icons.Rounded.Add, "Ajouter site") }
        }

        LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            state.lastError?.let { err -> item { Text(err, color = ext.statusError, style = MaterialTheme.typography.bodySmall) } }
            if (state.showDataUsageFirst) {
                item { DataUsageCard(state.usageSnapshot, onOpenUsageAccessSettings, onRefreshUsage) }
            }
            item {
                Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp)) {
                    Button(enabled = !state.checkingAll && state.sites.isNotEmpty(), modifier = Modifier.weight(1f), onClick = onProbeAll) {
                        Text(if (state.checkingAll) "Vérification…" else "Tester tout (${state.sites.size})")
                    }
                    OutlinedButton(onClick = onSchedulePeriodic, modifier = Modifier.weight(1f)) { Text("Activer 15 min") }
                }
            }
            items(state.sites, key = { it.id }) { site ->
                val badgeColor = when (site.lastUp) { true -> ext.statusOk; false -> ext.statusError; null -> cs.onSurfaceVariant }
                Surface(color = cs.surfaceContainer, shape = RoundedCornerShape(10.dp), border = BorderStroke(0.7.dp, ext.hudBorder), modifier = Modifier.fillMaxWidth()) {
                    Row(Modifier.padding(12.dp), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(site.label, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                                Text(site.protocol.name, style = MonoNumericStyle.copy(fontSize = 9.sp), color = cs.primary)
                            }
                            Text(site.target, style = MonoNumericStyle.copy(fontSize = 10.sp), color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(
                                buildString {
                                    append(when (site.lastUp) { true -> "UP"; false -> "DOWN"; null -> "En attente" })
                                    site.lastLatencyMs?.let { append(" · $it ms") }
                                    site.lastStatusCode?.let { append(" · HTTP $it") }
                                    site.lastError?.let { append(" · $it") }
                                },
                                style = MonoNumericStyle.copy(fontSize = 10.sp, fontWeight = FontWeight.SemiBold),
                                color = badgeColor
                            )
                        }
                        IconButton({ onProbeSite(site) }) { Icon(Icons.Rounded.Refresh, "Tester", Modifier.size(18.dp)) }
                        IconButton({ onDeleteSite(site.id) }) { Icon(Icons.Rounded.DeleteOutline, "Supprimer", Modifier.size(18.dp), tint = ext.statusError) }
                    }
                }
            }
            if (!state.showDataUsageFirst) {
                item { DataUsageCard(state.usageSnapshot, onOpenUsageAccessSettings, onRefreshUsage) }
            }
        }
    }

    if (showAddDialog) {
        var label by remember { mutableStateOf("") }
        var target by remember { mutableStateOf("https://") }
        var protocol by remember { mutableStateOf(SiteProbeProtocol.HTTPS) }
        var port by remember { mutableStateOf("443") }
        AlertDialog(
            onDismissRequest = { showAddDialog = false },
            title = { Text("Ajouter un site / port") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        SiteProbeProtocol.entries.forEach { p ->
                            FilterChip(protocol == p, {
                                protocol = p
                                port = when (p) { SiteProbeProtocol.HTTPS -> "443"; SiteProbeProtocol.HTTP -> "80"; SiteProbeProtocol.TCP -> "22" }
                            }, { Text(p.name) })
                        }
                    }
                    OutlinedTextField(label, { label = it }, label = { Text("Nom (ex: Gateway / NAS)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(target, { target = it }, label = { Text("URL ou IP/hôte") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(port, { port = it.filter(Char::isDigit) }, label = { Text("Port") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                }
            },
            confirmButton = {
                Button(enabled = label.isNotBlank() && target.isNotBlank(), onClick = {
                    onAddSite(MonitoredSite(label = label.trim(), target = target.trim(), protocol = protocol, port = port.toIntOrNull() ?: 443))
                    showAddDialog = false
                }) { Text("Enregistrer") }
            },
            dismissButton = { TextButton({ showAddDialog = false }) { Text("Annuler") } }
        )
    }
}

@Composable
internal fun DataUsageCard(snapshot: DataUsageSnapshot?, onRequestPermission: () -> Unit, onRefresh: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    val ext = PingLynxThemeTokens.colors
    fun fmtMb(bytes: Long) = String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
    NetDiagSectionCard("Conso Data (24h — Wi-Fi & Mobile)") {
        if (snapshot == null) {
            Text("Chargement des compteurs…", style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
        } else {
            Text("Wi-Fi : ↓ ${fmtMb(snapshot.wifiTotals.rxBytes)}  ↑ ${fmtMb(snapshot.wifiTotals.txBytes)}", style = MonoNumericStyle.copy(fontSize = 11.sp), color = cs.primary)
            Text("Mobile : ↓ ${fmtMb(snapshot.mobileTotals.rxBytes)}  ↑ ${fmtMb(snapshot.mobileTotals.txBytes)}", style = MonoNumericStyle.copy(fontSize = 11.sp), color = ext.statusOk)
            if (snapshot.accessStatus != UsageAccessStatus.GRANTED) {
                Text("Mode TrafficStats (compteurs globaux). Accordez l'accès d'utilisation pour le détail par application.", style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = onRequestPermission) { Text("Autoriser Usage Stats", fontSize = 11.sp) }
                    TextButton(onClick = onRefresh) { Text("Actualiser", fontSize = 11.sp) }
                }
            } else if (snapshot.topApps.isNotEmpty()) {
                Text("Top UID : ${snapshot.topApps.take(5).joinToString(" · ") { "uid${it.uid}=${fmtMb(it.wifi.totalBytes + it.mobile.totalBytes)}" }}", style = MonoNumericStyle.copy(fontSize = 10.sp), color = cs.onSurfaceVariant)
            }
        }
    }
}

/** Pure Compose M3 screen for WorkManager Automations (`Deep Scan`, `Ping Watch`, `Sites Check`, `Auto-Export`). */
@Composable
fun AutomationsScreen(
    state: AutomationsUiState,
    onBack: () -> Unit,
    onUpsertTask: (AutomationTaskConfig) -> Unit,
    onToggleTask: (AutomationTaskConfig, Boolean) -> Unit,
    onDeleteTask: (String) -> Unit,
    onRunOnceNow: (AutomationTaskConfig) -> Unit,
    modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme
    val ext = PingLynxThemeTokens.colors
    var showCreate by remember { mutableStateOf(false) }

    Column(modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Retour") }
            Column(Modifier.weight(1f)) {
                Text("Automations (WorkManager)", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                Text("Deep Scan • Ping Watch • Sites Check • Auto-Export", style = MonoNumericStyle.copy(fontSize = 10.sp), color = cs.onSurfaceVariant)
            }
            IconButton({ showCreate = true }) { Icon(Icons.Rounded.Add, "Nouvelle tâche") }
        }

        LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            state.lastError?.let { err -> item { Text(err, color = ext.statusError, style = MaterialTheme.typography.bodySmall) } }
            items(state.tasks, key = { it.id }) { task ->
                Surface(color = cs.surfaceContainer, shape = RoundedCornerShape(10.dp), border = BorderStroke(0.7.dp, ext.hudBorder), modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(11.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(task.label, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                                Text("${task.kind.name} · toutes les ${task.intervalMinutes} min · ${task.lastStatus}", style = MonoNumericStyle.copy(fontSize = 10.sp), color = cs.primary)
                            }
                            Switch(checked = task.enabled, onCheckedChange = { en -> onToggleTask(task, en) })
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton({ onRunOnceNow(task) }) { Text("Lancer", fontSize = 11.sp) }
                            TextButton({ onDeleteTask(task.id) }) { Text("Supprimer", fontSize = 11.sp, color = ext.statusError) }
                        }
                    }
                }
            }
            if (state.tasks.isEmpty()) {
                item {
                    NetDiagSectionCard("Aucune tâche planifiée") {
                        Text("Créez une automation périodique (min. 15 min) pour surveiller le LAN, un hôte critique, vos sites ou exporter un résumé JSON sans secrets.", style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                        Button({ showCreate = true }) { Text("Créer une automation") }
                    }
                }
            }
            if (state.logs.isNotEmpty()) {
                item { Text("Historique récent (${state.logs.size})", style = MaterialTheme.typography.labelLarge, color = cs.primary, modifier = Modifier.padding(top = 6.dp)) }
                items(state.logs, key = { it.id }) { log ->
                    Surface(color = cs.surfaceContainerLow, shape = RoundedCornerShape(8.dp), modifier = Modifier.fillMaxWidth()) {
                        Row(Modifier.padding(9.dp), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                            Text(log.summary, style = MonoNumericStyle.copy(fontSize = 10.sp), maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                            Text(if (log.success) "OK" else "ALERT", style = MonoNumericStyle.copy(fontSize = 9.sp, fontWeight = FontWeight.Bold), color = if (log.success) ext.statusOk else ext.statusError)
                        }
                    }
                }
            }
        }
    }

    if (showCreate) {
        var label by remember { mutableStateOf("") }
        var kind by remember { mutableStateOf(AutomationTaskKind.SITES_CHECK) }
        var host by remember { mutableStateOf("1.1.1.1") }
        var interval by remember { mutableStateOf("60") }
        AlertDialog(
            onDismissRequest = { showCreate = false },
            title = { Text("Nouvelle automation") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        AutomationTaskKind.entries.forEach { k -> FilterChip(kind == k, { kind = k }, { Text(k.name, style = MonoNumericStyle.copy(fontSize = 10.sp)) }) }
                    }
                    OutlinedTextField(label, { label = it }, label = { Text("Nom de la tâche") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(interval, { interval = it.filter(Char::isDigit) }, label = { Text("Intervalle (min, >= 15)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    if (kind == AutomationTaskKind.PING_WATCH) {
                        OutlinedTextField(host, { host = it }, label = { Text("Hôte / IP cible") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    }
                }
            },
            confirmButton = {
                Button(enabled = label.isNotBlank(), onClick = {
                    onUpsertTask(
                        AutomationTaskConfig(
                            label = label.trim(),
                            kind = kind,
                            intervalMinutes = (interval.toLongOrNull() ?: 60L).coerceAtLeast(15L),
                            targetHost = if (kind == AutomationTaskKind.PING_WATCH) host.trim() else ""
                        )
                    )
                    showCreate = false
                }) { Text("Planifier") }
            },
            dismissButton = { TextButton({ showCreate = false }) { Text("Annuler") } }
        )
    }
}
