package io.pinglynx.feature.privacy

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.wiprober.ui.theme.MonoNumericStyle
import com.example.wiprober.ui.theme.PingLynxThemeTokens

/**
 * Pure Compose Material 3 passive Wi-Fi RF security audit screen with band filter chips
 * and actionable remediation recommendations.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RfSecurityAuditScreen(
    report: PrivacyRfAuditReport?,
    selectedBand: PrivacyAuditBand,
    isAuditing: Boolean,
    error: String?,
    onSelectBand: (PrivacyAuditBand) -> Unit,
    onRunAudit: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    val ext = PingLynxThemeTokens.colors
    val cs = MaterialTheme.colorScheme
    val visibleFindings = report?.findings.orEmpty().filter { finding ->
        selectedBand == PrivacyAuditBand.ALL || finding.band == selectedBand
    }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        topBar = {
            TopAppBar(
                title = { Text("Audit Sécurité RF", style = MaterialTheme.typography.titleMedium) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Retour")
                    }
                },
                actions = {
                    IconButton(onClick = onRunAudit, enabled = !isAuditing) {
                        Icon(Icons.Rounded.Refresh, contentDescription = "Lancer l'audit")
                    }
                }
            )
        }
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(innerPadding),
            contentPadding = PaddingValues(12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (isAuditing) {
                item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
            }

            if (!error.isNullOrBlank()) {
                item {
                    Surface(
                        color = ext.statusError.copy(alpha = 0.14f),
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(0.8.dp, ext.statusError.copy(alpha = 0.65f)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = error,
                            style = MaterialTheme.typography.bodySmall,
                            color = ext.statusError,
                            modifier = Modifier.padding(10.dp)
                        )
                    }
                }
            }

            item {
                RfAuditSummaryCard(report = report)
            }

            item {
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    PrivacyAuditBand.entries.forEach { band ->
                        val count = report?.summaryByBand?.get(band)
                        val label = if (count != null && band != PrivacyAuditBand.ALL) {
                            "${band.label} ($count)"
                        } else {
                            band.label
                        }
                        FilterChip(
                            selected = selectedBand == band,
                            onClick = { onSelectBand(band) },
                            label = { Text(label, style = MaterialTheme.typography.labelSmall) }
                        )
                    }
                }
            }

            if (!isAuditing && visibleFindings.isEmpty()) {
                item {
                    Text(
                        text = if (report == null) {
                            "Lancez l'audit passif pour analyser la posture sécurité Wi-Fi."
                        } else {
                            "Aucune anomalie détectée pour la bande ${selectedBand.label}."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant,
                        modifier = Modifier.padding(8.dp)
                    )
                }
            }

            items(visibleFindings, key = { it.id }) { finding ->
                RfAuditFindingCard(finding = finding)
            }
        }
    }
}

@Composable
private fun RfAuditSummaryCard(report: PrivacyRfAuditReport?) {
    val ext = PingLynxThemeTokens.colors
    val cs = MaterialTheme.colorScheme
    val score = report?.riskScore ?: 0
    val accent = when {
        report == null -> ext.accentCyan
        score >= 60 -> ext.statusError
        score >= 30 -> ext.statusWarn
        else -> ext.statusOk
    }

    Surface(
        color = cs.surfaceContainer,
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(0.9.dp, accent.copy(alpha = 0.65f)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("Score de risque RF", style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant)
                Text(
                    text = if (report != null) "${report.riskScore}/100 · Note ${report.grade}" else "Non évalué",
                    style = MonoNumericStyle.copy(fontSize = 18.sp, fontWeight = FontWeight.Bold),
                    color = accent
                )
            }
            Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = "${report?.evaluatedApCount ?: 0} AP",
                    style = MonoNumericStyle.copy(fontSize = 13.sp, fontWeight = FontWeight.SemiBold),
                    color = cs.onSurface
                )
                Text(
                    text = "${report?.findings?.size ?: 0} finding(s)",
                    style = MaterialTheme.typography.labelSmall,
                    color = cs.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun RfAuditFindingCard(finding: PrivacyRfAuditFinding) {
    val ext = PingLynxThemeTokens.colors
    val cs = MaterialTheme.colorScheme
    val severityColor = when (finding.severity) {
        PrivacyAuditSeverity.CRITICAL, PrivacyAuditSeverity.HIGH -> ext.statusError
        PrivacyAuditSeverity.MEDIUM -> ext.statusWarn
        PrivacyAuditSeverity.LOW -> ext.accentCyan
        PrivacyAuditSeverity.INFO -> ext.statusOk
    }

    Surface(
        color = cs.surfaceContainer,
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(0.8.dp, severityColor.copy(alpha = 0.55f)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                BadgePill(finding.severity.name, severityColor)
                Text(
                    finding.band.label,
                    style = MonoNumericStyle.copy(fontSize = 10.sp),
                    color = cs.onSurfaceVariant
                )
            }
            Text(finding.title, style = MaterialTheme.typography.titleSmall)
            Text(
                "${finding.ssid.ifBlank { "<masqué>" }} · ${finding.bssid}",
                style = MonoNumericStyle.copy(fontSize = 10.sp),
                color = ext.accentCyan
            )
            Text(finding.description, style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
            if (finding.remediation.isNotBlank()) {
                Text(
                    "Recommandation : ${finding.remediation}",
                    style = MaterialTheme.typography.bodySmall,
                    color = cs.onSurface
                )
            }
        }
    }
}
