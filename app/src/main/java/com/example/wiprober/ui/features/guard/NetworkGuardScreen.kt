package com.example.wiprober.ui.features.guard

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.wiprober.data.db.AppDatabase
import com.example.wiprober.data.db.GuardEventSeverity
import com.example.wiprober.data.db.KnownDevice
import com.example.wiprober.data.db.KnownDeviceTrust
import com.example.wiprober.data.db.NetworkGuardCodecs
import com.example.wiprober.data.db.knownDeviceDao
import com.example.wiprober.data.db.networkGuardEventDao
import com.example.wiprober.engine.guard.GuardScanConfig
import com.example.wiprober.engine.guard.GuardScheduleMode
import com.example.wiprober.engine.guard.NetworkGuardWorker
import com.example.wiprober.ui.theme.MonoNumericStyle
import com.example.wiprober.ui.theme.PingLynxThemeTokens
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private enum class GuardFilter(val label: String) {
    ALL("Tous"),
    KNOWN("Connu"),
    WATCHED("Surveillé"),
    UNKNOWN("Inconnu")
}

/**
 * Network Guard dashboard integrated under the `Réseau` tab: per-SSID history selector,
 * `Connu`/`Surveillé`/`Inconnu` filters, 1-tap trust/watch toggles, rename, and schedule controls.
 */
@Composable
fun NetworkGuardScreen(
    activeSsid: String,
    activeCidr: String = "",
    onInspectIp: (String) -> Unit = {},
    modifier: Modifier = Modifier
) {
    val ctx = LocalContext.current
    val db = remember { AppDatabase.getInstance(ctx) }
    val deviceDao = remember { db.knownDeviceDao() }
    val eventDao = remember { db.networkGuardEventDao() }
    val scope = rememberCoroutineScope()
    val ext = PingLynxThemeTokens.colors
    val cs = MaterialTheme.colorScheme

    val defaultSsid = remember(activeSsid, activeCidr) {
        activeSsid.trim().ifBlank { if (activeCidr.isNotBlank()) "lan:$activeCidr" else "default" }
            .let { NetworkGuardCodecs.normalizeSsid(it) }
    }
    var selectedSsid by remember(defaultSsid) { mutableStateOf(defaultSsid) }
    var filter by remember { mutableStateOf(GuardFilter.ALL) }
    var scheduleEnabled by remember { mutableStateOf(false) }
    var intervalHours by remember { mutableIntStateOf(4) }
    var renameTarget by remember { mutableStateOf<KnownDevice?>(null) }
    var renameInput by remember { mutableStateOf("") }

    val devices by deviceDao.observeBySsid(selectedSsid).collectAsState(initial = emptyList())
    val events by eventDao.observeRecent(40).collectAsState(initial = emptyList())

    val availableSsids = remember(defaultSsid, events) {
        (listOf(defaultSsid) + events.map { it.ssid }).distinct().take(6)
    }

    val filteredDevices = remember(devices, filter) {
        when (filter) {
            GuardFilter.ALL -> devices
            GuardFilter.KNOWN -> devices.filter { it.trust == KnownDeviceTrust.TRUSTED }
            GuardFilter.WATCHED -> devices.filter { it.watched }
            GuardFilter.UNKNOWN -> devices.filter { it.trust == KnownDeviceTrust.UNKNOWN }
        }
    }

    val timeFmt = remember { SimpleDateFormat("dd/MM HH:mm", Locale.getDefault()) }

    Column(modifier.fillMaxSize().padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        // Schedule card
        Surface(
            color = cs.surfaceContainer,
            shape = RoundedCornerShape(12.dp),
            border = BorderStroke(0.8.dp, ext.hudBorder),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Rounded.Shield, null, tint = if (scheduleEnabled) ext.statusOk else cs.onSurfaceVariant, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.width(8.dp))
                    Column(Modifier.weight(1f)) {
                        Text("Network Guard", style = MaterialTheme.typography.titleSmall)
                        Text(
                            if (scheduleEnabled) "Actif · toutes les ${intervalHours}h (Wi-Fi)" else "Surveillance périodique inactive",
                            style = MaterialTheme.typography.bodySmall,
                            color = cs.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = scheduleEnabled,
                        onCheckedChange = { enabled ->
                            scheduleEnabled = enabled
                            if (enabled) {
                                NetworkGuardWorker.schedulePeriodic(
                                    ctx, GuardScanConfig(schedule = GuardScheduleMode.IntervalHours(intervalHours))
                                )
                            } else {
                                NetworkGuardWorker.cancel(ctx)
                            }
                        }
                    )
                }
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    listOf(1, 2, 4, 8, 12, 24).forEach { h ->
                        FilterChip(
                            selected = intervalHours == h,
                            onClick = {
                                intervalHours = h
                                if (scheduleEnabled) {
                                    NetworkGuardWorker.schedulePeriodic(
                                        ctx, GuardScanConfig(schedule = GuardScheduleMode.IntervalHours(h))
                                    )
                                }
                            },
                            label = { Text("${h}h", style = MaterialTheme.typography.labelSmall) }
                        )
                    }
                    Spacer(Modifier.width(4.dp))
                    FilledTonalButton(
                        onClick = { NetworkGuardWorker.runOnceNow(ctx) },
                        modifier = Modifier.height(34.dp),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp)
                    ) { Text("Scanner", style = MaterialTheme.typography.labelSmall) }
                }
            }
        }

        // Per-SSID selector
        if (availableSsids.size > 1) {
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                availableSsids.forEach { ssid ->
                    FilterChip(
                        selected = selectedSsid == ssid,
                        onClick = { selectedSsid = ssid },
                        label = { Text(ssid, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelSmall) }
                    )
                }
            }
        }

        // Trust / Watch filters
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            GuardFilter.entries.forEach { f ->
                val count = when (f) {
                    GuardFilter.ALL -> devices.size
                    GuardFilter.KNOWN -> devices.count { it.trust == KnownDeviceTrust.TRUSTED }
                    GuardFilter.WATCHED -> devices.count { it.watched }
                    GuardFilter.UNKNOWN -> devices.count { it.trust == KnownDeviceTrust.UNKNOWN }
                }
                FilterChip(
                    selected = filter == f,
                    onClick = { filter = f },
                    label = { Text("${f.label} ($count)", style = MaterialTheme.typography.labelSmall) }
                )
            }
        }

        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (filteredDevices.isEmpty()) {
                item {
                    Text(
                        "Aucun appareil enregistré pour « $selectedSsid ».",
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant,
                        modifier = Modifier.padding(12.dp)
                    )
                }
            }
            items(filteredDevices, key = { "${it.ssid}|${it.mac}" }) { d ->
                val statusColor = when {
                    !d.isOnline -> ext.statusError
                    d.watched -> ext.accentCyan
                    d.trust == KnownDeviceTrust.TRUSTED -> ext.statusOk
                    else -> ext.statusWarn
                }
                Surface(
                    color = cs.surfaceContainer,
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(0.8.dp, ext.hudBorder),
                    onClick = { onInspectIp(d.lastIp) },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Box(Modifier.size(8.dp).clip(CircleShape).background(statusColor))
                            Text(
                                d.customLabel.ifBlank { d.hostname }.ifBlank { d.vendor }.ifBlank { d.lastIp },
                                style = MaterialTheme.typography.titleSmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            Text(
                                "${d.confidencePercent}%",
                                style = MonoNumericStyle.copy(fontSize = 11.sp),
                                color = cs.onSurfaceVariant
                            )
                        }
                        Text(
                            "${d.lastIp} · ${d.mac} · ${d.deviceType} · vu ${timeFmt.format(Date(d.lastSeenTs))}",
                            style = MonoNumericStyle.copy(fontSize = 10.sp),
                            color = cs.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            AssistChip(
                                onClick = {
                                    scope.launch {
                                        val nextTrust = if (d.trust == KnownDeviceTrust.TRUSTED) KnownDeviceTrust.UNKNOWN else KnownDeviceTrust.TRUSTED
                                        deviceDao.setTrust(d.ssid, d.mac, nextTrust, d.watched)
                                    }
                                },
                                leadingIcon = { Icon(Icons.Rounded.CheckCircle, null, Modifier.size(16.dp)) },
                                label = { Text(if (d.trust == KnownDeviceTrust.TRUSTED) "Connu" else "Marquer connu", style = MaterialTheme.typography.labelSmall) }
                            )
                            AssistChip(
                                onClick = {
                                    scope.launch {
                                        deviceDao.setTrust(d.ssid, d.mac, d.trust, !d.watched)
                                    }
                                },
                                leadingIcon = { Icon(Icons.Rounded.NotificationsActive, null, Modifier.size(16.dp)) },
                                label = { Text(if (d.watched) "Surveillé" else "Surveiller déconnexion", style = MaterialTheme.typography.labelSmall) }
                            )
                            AssistChip(
                                onClick = {
                                    renameTarget = d
                                    renameInput = d.customLabel.ifBlank { d.hostname }
                                },
                                leadingIcon = { Icon(Icons.Rounded.Edit, null, Modifier.size(16.dp)) },
                                label = { Text("Renommer", style = MaterialTheme.typography.labelSmall) }
                            )
                        }
                    }
                }
            }

            if (events.isNotEmpty()) {
                item {
                    Text(
                        "Événements récents",
                        style = MaterialTheme.typography.labelMedium,
                        color = cs.onSurfaceVariant,
                        modifier = Modifier.padding(top = 8.dp, bottom = 2.dp)
                    )
                }
                items(events.take(8), key = { it.id }) { ev ->
                    val evColor = when (ev.severity) {
                        GuardEventSeverity.ALERT -> ext.statusError
                        GuardEventSeverity.WARNING -> ext.statusWarn
                        GuardEventSeverity.INFO -> ext.accentCyan
                    }
                    Surface(
                        color = cs.surfaceContainerLow,
                        shape = RoundedCornerShape(8.dp),
                        border = BorderStroke(0.6.dp, evColor.copy(alpha = 0.45f)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Box(Modifier.size(7.dp).clip(CircleShape).background(evColor))
                            Column(Modifier.weight(1f)) {
                                Text(ev.title, style = MaterialTheme.typography.labelMedium, color = cs.onSurface)
                                Text(
                                    "${ev.details} · ${timeFmt.format(Date(ev.timestampMs))}",
                                    style = MonoNumericStyle.copy(fontSize = 10.sp),
                                    color = cs.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            if (!ev.acknowledged) {
                                TextButton(onClick = { scope.launch { eventDao.acknowledge(ev.id) } }) {
                                    Text("OK", style = MaterialTheme.typography.labelSmall)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    renameTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { renameTarget = null },
            title = { Text("Renommer l'appareil") },
            text = {
                OutlinedTextField(
                    value = renameInput,
                    onValueChange = { renameInput = it.take(64) },
                    singleLine = true,
                    label = { Text(target.lastIp) }
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    val label = renameInput.trim()
                    renameTarget = null
                    scope.launch { deviceDao.upsert(target.copy(customLabel = label)) }
                }) { Text("Enregistrer") }
            },
            dismissButton = {
                TextButton(onClick = { renameTarget = null }) { Text("Annuler") }
            }
        )
    }
}
