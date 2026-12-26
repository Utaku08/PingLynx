package com.example.wiprober.ui.features.ai

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.wiprober.engine.ai.DiagnoseSeverity
import com.example.wiprober.engine.ai.DiagnoseStage
import com.example.wiprober.engine.ai.RootCauseFinding
import com.example.wiprober.engine.ai.SmartDiagnoseReport
import com.example.wiprober.engine.ai.UsageGrade
import com.example.wiprober.engine.ai.UsageGradeAssessment
import com.example.wiprober.ui.theme.MonoNumericStyle
import com.example.wiprober.ui.theme.PingLynxThemeTokens

/**
 * Full-screen offline Smart Diagnose report with animated 4-stage pipeline,
 * Network Story card, A–F usage grade pills, root-cause accordion, AI handoff, and Markdown export.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SmartDiagnoseScreen(
    report: SmartDiagnoseReport?,
    isScanning: Boolean,
    activeStage: DiagnoseStage? = null,
    onBack: () -> Unit,
    onRunDiagnose: () -> Unit,
    onAskAi: (SmartDiagnoseReport?) -> Unit,
    onExportMarkdown: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme
    val ext = PingLynxThemeTokens.colors
    var expandedId by remember { mutableStateOf<String?>(null) }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        topBar = {
            TopAppBar(
                title = { Text("Smart Diagnose", style = MaterialTheme.typography.titleMedium) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Retour")
                    }
                },
                actions = {
                    IconButton(onClick = onRunDiagnose, enabled = !isScanning) {
                        Icon(Icons.Rounded.Refresh, contentDescription = "Relancer le diagnostic")
                    }
                }
            )
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item("pipeline") {
                StageScanBanner(isScanning = isScanning, activeStage = activeStage, completed = report != null)
            }
            if (report != null) {
                item("story") { NetworkStoryCard(report) }
                item("grades") { UsageGradesRow(report.usageGrades) }
                item("actions") {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { onAskAi(report) }, modifier = Modifier.weight(1f).height(46.dp)) {
                            Icon(Icons.Rounded.AutoAwesome, null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.size(6.dp))
                            Text("Demander à PingLynx AI", maxLines = 1, style = MaterialTheme.typography.labelMedium)
                        }
                        OutlinedButton(
                            onClick = { onExportMarkdown(formatSmartDiagnoseMarkdown(report)) },
                            modifier = Modifier.height(46.dp)
                        ) {
                            Icon(Icons.Rounded.Description, null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.size(6.dp))
                            Text("Exporter (.md)", maxLines = 1, style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
                item("causes_header") {
                    Text(
                        "Causes profondes (${report.rootCauses.size})",
                        style = MaterialTheme.typography.titleSmall,
                        color = cs.onSurface
                    )
                }
                if (report.rootCauses.isEmpty()) {
                    item("no_causes") {
                        Surface(
                            color = ext.statusOk.copy(alpha = 0.12f),
                            shape = RoundedCornerShape(10.dp),
                            border = BorderStroke(0.8.dp, ext.statusOk.copy(alpha = 0.55f)),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Aucun goulot critique détecté sur les 4 étapes.", Modifier.padding(12.dp), style = MaterialTheme.typography.bodySmall, color = ext.statusOk)
                        }
                    }
                } else {
                    items(report.rootCauses, key = { it.id }) { cause ->
                        RootCauseAccordionCard(
                            cause = cause,
                            expanded = expandedId == cause.id,
                            onToggle = { expandedId = if (expandedId == cause.id) null else cause.id }
                        )
                    }
                }
                if (report.prioritizedFixes.isNotEmpty()) {
                    item("fixes_header") {
                        Text("Correctifs priorisés", style = MaterialTheme.typography.titleSmall, color = cs.onSurface)
                    }
                    items(report.prioritizedFixes, key = { "fix_${it.priority}" }) { fix ->
                        Surface(
                            color = cs.surfaceContainer,
                            shape = RoundedCornerShape(10.dp),
                            border = BorderStroke(0.6.dp, ext.hudBorder),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text("${fix.priority}. ${fix.title}", style = MaterialTheme.typography.labelLarge, color = cs.primary)
                                Text(fix.action, style = MaterialTheme.typography.bodySmall, color = cs.onSurface)
                                Text("${fix.effort.name} · ${fix.expectedGain}", style = MonoNumericStyle.copy(fontSize = 11.sp), color = cs.onSurfaceVariant)
                            }
                        }
                    }
                }
            } else if (!isScanning) {
                item("empty") {
                    Surface(
                        color = cs.surfaceContainer,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(Modifier.padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text("Lancez un diagnostic 100% hors-ligne en 4 étapes.", style = MaterialTheme.typography.bodyMedium)
                            Button(onClick = onRunDiagnose) { Text("Lancer Smart Diagnose") }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StageScanBanner(isScanning: Boolean, activeStage: DiagnoseStage?, completed: Boolean) {
    val ext = PingLynxThemeTokens.colors
    val cs = MaterialTheme.colorScheme
    val pulse by rememberInfiniteTransition(label = "diag_pulse").animateFloat(
        initialValue = 0.45f, targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(650), RepeatMode.Reverse), label = "diag_alpha"
    )
    Surface(
        color = cs.surfaceContainerLow,
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(0.8.dp, ext.hudBorder),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                DiagnoseStage.entries.forEach { stage ->
                    val isCurrent = isScanning && activeStage == stage
                    val isDone = completed && !isScanning || (activeStage != null && stage.ordinal < activeStage.ordinal)
                    val tint = when { isDone -> ext.statusOk; isCurrent -> ext.accentCyan; else -> cs.onSurfaceVariant }
                    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.alpha(if (isCurrent) pulse else 1f)) {
                        if (isDone) Icon(Icons.Rounded.CheckCircle, null, tint = tint, modifier = Modifier.size(16.dp))
                        else Box(Modifier.size(10.dp).clip(CircleShape).background(tint))
                        Spacer(Modifier.height(2.dp))
                        Text(stageLabel(stage), style = MonoNumericStyle.copy(fontSize = 10.sp), color = tint)
                    }
                }
            }
            if (isScanning) LinearProgressIndicator(Modifier.fillMaxWidth())
        }
    }
}

@Composable
private fun NetworkStoryCard(report: SmartDiagnoseReport) {
    val ext = PingLynxThemeTokens.colors
    val cs = MaterialTheme.colorScheme
    val gColor = gradeColor(report.story.overallGrade, ext.statusOk, ext.statusWarn, ext.statusError)
    Surface(
        color = cs.surfaceContainer,
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, gColor.copy(alpha = 0.55f)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Box(
                    Modifier.size(44.dp).clip(CircleShape).background(gColor.copy(alpha = 0.16f)),
                    contentAlignment = Alignment.Center
                ) {
                    Text(report.story.overallGrade.letter, style = MonoNumericStyle.copy(fontSize = 20.sp, fontWeight = FontWeight.Bold), color = gColor)
                }
                Column(Modifier.weight(1f)) {
                    Text("Network Story", style = MaterialTheme.typography.labelSmall, color = ext.accentCyan)
                    Text(report.story.headline, style = MaterialTheme.typography.titleSmall, color = cs.onSurface)
                }
            }
            Text(report.story.narrative, style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
        }
    }
}

@Composable
private fun UsageGradesRow(grades: List<UsageGradeAssessment>) {
    val ext = PingLynxThemeTokens.colors
    val cs = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        grades.forEach { item ->
            val c = gradeColor(item.grade, ext.statusOk, ext.statusWarn, ext.statusError)
            Surface(
                color = c.copy(alpha = 0.12f),
                shape = RoundedCornerShape(10.dp),
                border = BorderStroke(0.8.dp, c.copy(alpha = 0.6f)),
                modifier = Modifier.weight(1f)
            ) {
                Column(Modifier.padding(vertical = 8.dp, horizontal = 4.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(item.grade.letter, style = MonoNumericStyle.copy(fontSize = 18.sp, fontWeight = FontWeight.Bold), color = c)
                    Text(item.category.labelFr.substringBefore("/"), style = MaterialTheme.typography.labelSmall, color = cs.onSurface, maxLines = 1)
                    Text("${item.score}", style = MonoNumericStyle.copy(fontSize = 10.sp), color = cs.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun RootCauseAccordionCard(cause: RootCauseFinding, expanded: Boolean, onToggle: () -> Unit) {
    val ext = PingLynxThemeTokens.colors
    val cs = MaterialTheme.colorScheme
    val c = when (cause.severity) {
        DiagnoseSeverity.CRITICAL, DiagnoseSeverity.HIGH -> ext.statusError
        DiagnoseSeverity.MEDIUM -> ext.statusWarn
        else -> ext.accentCyan
    }
    Surface(
        color = cs.surfaceContainer,
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(0.8.dp, c.copy(alpha = 0.55f)),
        modifier = Modifier.fillMaxWidth().clickable(onClick = onToggle)
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(cause.severity.name, style = MonoNumericStyle.copy(fontSize = 10.sp, fontWeight = FontWeight.Bold), color = c)
                Text(cause.title, style = MaterialTheme.typography.titleSmall, color = cs.onSurface, modifier = Modifier.weight(1f))
                Icon(if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, null, tint = cs.onSurfaceVariant)
            }
            AnimatedVisibility(visible = expanded) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.padding(top = 4.dp)) {
                    Text("Preuve : ${cause.evidence}", style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                    Text("Action : ${cause.remediation}", style = MaterialTheme.typography.bodySmall, color = ext.accentEmerald)
                }
            }
        }
    }
}

private fun stageLabel(stage: DiagnoseStage): String = when (stage) {
    DiagnoseStage.WIFI_LINK -> "Wi-Fi"
    DiagnoseStage.GATEWAY -> "GW"
    DiagnoseStage.WAN_DNS -> "WAN/DNS"
    DiagnoseStage.SECURITY -> "Sécurité"
}

private fun gradeColor(grade: UsageGrade, ok: Color, warn: Color, err: Color): Color = when (grade) {
    UsageGrade.A, UsageGrade.B -> ok
    UsageGrade.C, UsageGrade.D -> warn
    UsageGrade.E, UsageGrade.F -> err
}

fun formatSmartDiagnoseMarkdown(report: SmartDiagnoseReport): String = buildString {
    appendLine("# PingLynx Smart Diagnose")
    appendLine()
    appendLine("**${report.story.headline}**")
    appendLine()
    appendLine(report.story.narrative)
    appendLine()
    appendLine("## Notes d'usage")
    report.usageGrades.forEach { appendLine("- **${it.category.labelFr}** : ${it.grade.letter} (${it.score}/100) — ${it.bottleneck}") }
    appendLine()
    appendLine("## Causes profondes")
    report.rootCauses.forEach { appendLine("- **[${it.severity}] ${it.title}** : ${it.evidence} → ${it.remediation}") }
    appendLine()
    appendLine("## Correctifs priorisés")
    report.prioritizedFixes.forEach { appendLine("${it.priority}. **${it.title}** (${it.effort}, ${it.expectedGain}) — ${it.action}") }
}
