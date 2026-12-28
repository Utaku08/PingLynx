package io.pinglynx.feature.netdiag

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.wiprober.engine.network.DnsRecordType
import com.example.wiprober.engine.network.RdapLookupResult
import com.example.wiprober.engine.network.RdapStatus
import com.example.wiprober.ui.theme.MonoNumericStyle
import com.example.wiprober.ui.theme.PingLynxThemeTokens

/** Pure Compose M3 screen for DNS wire queries (UDP/TCP) and opt-in online RDAP lookups. */
@Composable
fun DnsRdapScreen(
    state: DnsRdapUiState,
    onQueryChange: (String) -> Unit,
    onModeChange: (DnsRdapMode) -> Unit,
    onRecordTypeChange: (DnsRecordType) -> Unit,
    onForceTcpChange: (Boolean) -> Unit,
    onAllowOnlineRdapChange: (Boolean) -> Unit,
    onRunQuery: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme
    val ext = PingLynxThemeTokens.colors

    Column(modifier.fillMaxSize().background(cs.background)) {
        NetDiagTopBar(title = "DNS & RDAP", onBack = onBack)
        LazyColumn(
            modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    DnsRdapMode.entries.forEach { m ->
                        FilterChip(
                            selected = state.mode == m,
                            onClick = { onModeChange(m) },
                            label = { Text(m.label) }
                        )
                    }
                }
            }
            item {
                NetDiagSectionCard(
                    if (state.mode == DnsRdapMode.DNS) "Requête DNS (UDP/TCP)" else "Requête RDAP (HTTPS opt-in)"
                ) {
                    OutlinedTextField(
                        value = state.query,
                        onValueChange = onQueryChange,
                        label = {
                            Text(
                                if (state.mode == DnsRdapMode.DNS) "Domaine ou IP (PTR)" else "Domaine, IP publique ou AS"
                            )
                        },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    if (state.mode == DnsRdapMode.DNS) {
                        if (state.defaultDns.isNotBlank()) {
                            Text(
                                "Serveur DNS par défaut : ${state.defaultDns}",
                                style = MonoNumericStyle.copy(fontSize = 10.sp),
                                color = cs.onSurfaceVariant
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            DnsRecordType.entries.forEach { t ->
                                FilterChip(
                                    selected = state.recordType == t,
                                    onClick = { onRecordTypeChange(t) },
                                    label = { Text(t.name) }
                                )
                            }
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("Forcer TCP", style = MaterialTheme.typography.bodySmall)
                            Switch(checked = state.forceTcp, onCheckedChange = onForceTcpChange)
                        }
                    } else {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                "Autoriser HTTPS rdap.org",
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.weight(1f)
                            )
                            Switch(
                                checked = state.allowOnlineRdap,
                                onCheckedChange = onAllowOnlineRdapChange
                            )
                        }
                    }
                    Button(
                        enabled = !state.busy && state.query.isNotBlank(),
                        onClick = onRunQuery,
                        modifier = Modifier.fillMaxWidth().height(46.dp)
                    ) {
                        Text(if (state.busy) "Requête…" else "Exécuter")
                    }
                    state.lastError?.let { err ->
                        Text(err, color = ext.statusError, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            if (state.mode == DnsRdapMode.DNS) {
                state.dnsResult?.let { res ->
                    item {
                        NetDiagSectionCard("${res.recordType.name} · ${res.rcodeName} (${res.transport.name}, ${res.elapsedMs}ms)") {
                            Text(
                                "Serveur : ${res.dnsServer.ifBlank { "-" }}",
                                style = MonoNumericStyle.copy(fontSize = 10.sp),
                                color = cs.onSurfaceVariant
                            )
                            res.error?.let {
                                Text(it, color = ext.statusError, style = MaterialTheme.typography.bodySmall)
                            }
                            if (res.answers.isEmpty() && res.error == null) {
                                Text(
                                    "Aucune réponse.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = cs.onSurfaceVariant
                                )
                            }
                            res.answers.forEach { a ->
                                HorizontalDivider(color = ext.hudBorder, thickness = 0.5.dp)
                                Text(
                                    "${a.type.name} · TTL ${a.ttlSeconds}s",
                                    style = MonoNumericStyle.copy(fontSize = 10.sp),
                                    color = cs.primary
                                )
                                Text(a.value, style = MonoNumericStyle.copy(fontSize = 11.sp))
                            }
                        }
                    }
                }
            } else {
                state.rdapResult?.let { r -> item { RdapSummaryCard(r) } }
            }
        }
    }
}

@Composable
internal fun RdapSummaryCard(r: RdapLookupResult) {
    val cs = MaterialTheme.colorScheme
    val ext = PingLynxThemeTokens.colors
    NetDiagSectionCard("RDAP · ${r.status.name} (${r.elapsedMs}ms)") {
        r.error?.let {
            Text(
                it,
                color = if (r.status == RdapStatus.OK) ext.statusOk else ext.statusWarn,
                style = MaterialTheme.typography.bodySmall
            )
        }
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
