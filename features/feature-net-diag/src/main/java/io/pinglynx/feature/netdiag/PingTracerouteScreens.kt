package io.pinglynx.feature.netdiag

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.wiprober.ui.theme.MonoNumericStyle
import com.example.wiprober.ui.theme.PingLynxThemeTokens
import java.util.Locale

@Composable
internal fun NetDiagTopBar(
    title: String,
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 6.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        IconButton(onClick = onBack) {
            Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Retour")
        }
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.Bold,
            color = cs.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
    }
}

@Composable
internal fun NetDiagSectionCard(
    title: String,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val ext = PingLynxThemeTokens.colors
    Surface(
        color = cs.surfaceContainer,
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(0.7.dp, ext.hudBorder),
        modifier = modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                color = cs.onSurface
            )
            content()
        }
    }
}

/** Pure Compose M3 screen for ICMP/TCP Ping probes. */
@Composable
fun PingScreen(
    state: PingUiState,
    onHostChange: (String) -> Unit,
    onCountChange: (Int) -> Unit,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme
    val ext = PingLynxThemeTokens.colors

    Column(modifier.fillMaxSize().background(cs.background)) {
        NetDiagTopBar(title = "Ping ICMP / RTT", onBack = onBack)
        LazyColumn(
            modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            item {
                NetDiagSectionCard("Paramètres Ping") {
                    OutlinedTextField(
                        value = state.host,
                        onValueChange = onHostChange,
                        label = { Text("IP ou domaine") },
                        singleLine = true,
                        enabled = !state.isRunning,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(4, 10, 20).forEach { n ->
                            FilterChip(
                                selected = state.count == n,
                                onClick = { if (!state.isRunning) onCountChange(n) },
                                label = { Text("$n paquets") }
                            )
                        }
                    }
                    Button(
                        onClick = { if (state.isRunning) onStop() else onStart() },
                        modifier = Modifier.fillMaxWidth().height(46.dp)
                    ) {
                        Text(if (state.isRunning) "Arrêter" else "Lancer Ping")
                    }
                    state.lastError?.let { err ->
                        Text(err, color = ext.statusError, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            state.progress?.let { p ->
                item {
                    NetDiagSectionCard("Statistiques${p.resolvedIp?.let { " · $it" }.orEmpty()}") {
                        if (state.isRunning) LinearProgressIndicator(Modifier.fillMaxWidth())
                        p.error?.let {
                            Text(it, color = ext.statusError, style = MaterialTheme.typography.bodySmall)
                        }
                        val st = p.stats
                        Text(
                            String.format(
                                Locale.US,
                                "Loss %.0f%% (%d/%d) · Min %.1f · Avg %.1f · Max %.1f · Mdev %.1f ms",
                                st.lossPercent,
                                st.received,
                                st.sent,
                                st.minMs ?: 0.0,
                                st.avgMs ?: 0.0,
                                st.maxMs ?: 0.0,
                                st.mdevMs ?: 0.0
                            ),
                            style = MonoNumericStyle.copy(fontSize = 11.sp),
                            color = if (st.lossPercent == 0.0 && st.received > 0) ext.statusOk else ext.statusWarn
                        )
                    }
                }
                items(p.samples, key = { it.seq }) { s ->
                    val txt = if (s.reachable) {
                        String.format(
                            Locale.US,
                            "seq=%d  %s  time=%.1f ms  ttl=%s",
                            s.seq,
                            s.ip,
                            s.rttMs ?: 0.0,
                            s.ttl?.toString() ?: "-"
                        )
                    } else {
                        String.format(Locale.US, "seq=%d  timeout", s.seq)
                    }
                    NetDiagSectionCard(txt) {
                        Text(
                            if (s.reachable) "OK" else "PERDU",
                            style = MonoNumericStyle.copy(fontSize = 10.sp),
                            color = if (s.reachable) ext.statusOk else ext.statusError
                        )
                    }
                }
            }
        }
    }
}

/** Pure Compose M3 screen for TTL Traceroute diagnostics. */
@Composable
fun TracerouteScreen(
    state: TracerouteUiState,
    onHostChange: (String) -> Unit,
    onMaxHopsChange: (Int) -> Unit,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme
    val ext = PingLynxThemeTokens.colors

    Column(modifier.fillMaxSize().background(cs.background)) {
        NetDiagTopBar(title = "Traceroute TTL", onBack = onBack)
        LazyColumn(
            modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            item {
                NetDiagSectionCard("Paramètres Traceroute") {
                    OutlinedTextField(
                        value = state.host,
                        onValueChange = onHostChange,
                        label = { Text("IP ou domaine cible") },
                        singleLine = true,
                        enabled = !state.isRunning,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(12, 20, 30).forEach { n ->
                            FilterChip(
                                selected = state.maxHops == n,
                                onClick = { if (!state.isRunning) onMaxHopsChange(n) },
                                label = { Text("$n sauts") }
                            )
                        }
                    }
                    Button(
                        onClick = { if (state.isRunning) onStop() else onStart() },
                        modifier = Modifier.fillMaxWidth().height(46.dp)
                    ) {
                        Text(if (state.isRunning) "Arrêter" else "Lancer Traceroute")
                    }
                    if (state.isRunning) LinearProgressIndicator(Modifier.fillMaxWidth())
                    state.lastError?.let { err ->
                        Text(err, color = ext.statusError, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            items(state.hops, key = { it.ttl }) { hop ->
                val title = if (hop.timedOut) {
                    "${hop.ttl}  * * *"
                } else {
                    String.format(Locale.US, "%2d  %s  %.1f ms", hop.ttl, hop.ip ?: "?", hop.rttMs ?: 0.0)
                }
                NetDiagSectionCard(title) {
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
