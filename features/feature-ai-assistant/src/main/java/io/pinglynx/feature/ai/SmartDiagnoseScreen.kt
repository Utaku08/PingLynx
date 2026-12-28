package io.pinglynx.feature.ai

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
import androidx.compose.material.icons.rounded.Stop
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
import androidx.compose.material3.TextButton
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
import com.example.wiprober.ui.theme.MonoNumericStyle
import com.example.wiprober.ui.theme.PingLynxThemeTokens

private val DIAGNOSE_STAGE_LABELS = listOf("Wi-Fi", "GW", "WAN/DNS", "Sécurité")

/** Pure Compose M3 Smart Diagnose report with stage banner, A–F grades, root-cause accordion, and Markdown export. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SmartDiagnoseScreen(
    state: AiAssistantUiState,
    onBack: () -> Unit,
    onRunDiagnose: () -> Unit,
    onStop: () -> Unit,
    onExportMarkdown: () -> Unit,
    onAskAi: () -> Unit,
    onOpenRecommendedTool: (AiRecommendedTool) -> Unit,
    modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme
    val ext = PingLynxThemeTokens.colors
    val report = state.lastDiagnoseReport
    var expandedKey by remember { mutableStateOf<String?>(null) }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        topBar = {
            TopAppBar(
                title = { Text("Smart Diagnose", style = MaterialTheme.typography.titleMedium) },
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Retour") }
                },
                actions = {
                    if (state.isRunning) {
                        IconButton(onClick = onStop) { Icon(Icons.Rounded.Stop, contentDescription = "Arrêter le diagnostic", tint = ext.statusError) }
                    } else {
                        IconButton(onClick = onRunDiagnose) { Icon(Icons.Rounded.Refresh, contentDescription = "Relancer le diagnostic") }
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
                StageScanBanner(state.isRunning, state.diagnoseStepIndex, state.diagnoseTotalSteps, state.phaseLabel, report != null)
            }
            state.statusBanner?.let { banner ->
                item("status_banner") { InlineBanner(banner, ext.statusOk) }
            }
            state.errorMessage?.let { err ->
                item("error_banner") { InlineBanner(err, ext.statusError) }
            }
            if (report != null) {
                item("story") { NetworkStoryCard(report) }
                item("grades") { UsageGradesRow(report.usageGrades) }
                item("actions") {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = onAskAi, modifier = Modifier.weight(1f).height(46.dp)) {
                            Icon(Icons.Rounded.AutoAwesome, null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.size(6.dp))
                            Text("Demander à PingLynx AI", maxLines = 1, style = MaterialTheme.typography.labelMedium)
                        }
                        OutlinedButton(onClick = onExportMarkdown, modifier = Modifier.height(46.dp)) {
                            Icon(Icons.Rounded.Description, null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.size(6.dp))
                            Text("Exporter (.md)", maxLines = 1, style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
                item("causes_header") {
                    Text("Causes profondes (${report.rootCauses.size})", style = MaterialTheme.typography.titleSmall, color = cs.onSurface)
                }
                if (report.rootCauses.isEmpty()) {
                    item("no_causes") { InlineBanner("Aucun goulot critique détecté sur les 4 étapes.", ext.statusOk) }
                } else {
                    items(report.rootCauses.withIndex().toList(), key = { (idx, cause) -> "cause_${idx}_${cause.title}" }) { (idx, cause) ->
                        val itemKey = "cause_${idx}_${cause.title}"
                        RootCauseAccordionCard(
                            cause = cause,
                            expanded = expandedKey == itemKey,
                            onToggle = { expandedKey = if (expandedKey == itemKey) null else itemKey },
                            onOpenTool = onOpenRecommendedTool
                        )
                    }
                }
                if (report.prioritizedFixes.isNotEmpty()) {
                    item("fixes_header") { Text("Correctifs priorisés", style = MaterialTheme.typography.titleSmall, color = cs.onSurface) }
                    items(report.prioritizedFixes, key = { "fix_${it.priority}_${it.title}" }) { fix ->
                        PrioritizedFixCard(fix, onOpenRecommendedTool)
                    }
                }
            } else if (!state.isRunning) {
                item("empty") {
                    Surface(color = cs.surfaceContainer, shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth()) {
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
private fun InlineBanner(text: String, color: Color) {
    Surface(
        color = color.copy(alpha = 0.12f),
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(0.8.dp, color.copy(alpha = 0.55f)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Text(text, Modifier.padding(10.dp), style = MaterialTheme.typography.bodySmall, color = color)
    }
}

@Composable
private fun StageScanBanner(isRunning: Boolean, stepIndex: Int, totalSteps: Int, phaseLabel: String, completed: Boolean) {
    val ext = PingLynxThemeTokens.colors
    val cs = MaterialTheme.colorScheme
    val pulse by rememberInfiniteTransition(label = "diag_pulse").animateFloat(
        initialValue = 0.45f, targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(650), RepeatMode.Reverse), label = "diag_alpha"
    )
    Surface(color = cs.surfaceContainerLow, shape = RoundedCornerShape(12.dp), border = BorderStroke(0.8.dp, ext.hudBorder), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                DIAGNOSE_STAGE_LABELS.forEachIndexed { idx, label ->
                    val stageNum = idx + 1
                    val isCurrent = isRunning && (stepIndex == stageNum || (stepIndex == 0 && idx == 0))
                    val isDone = (completed && !isRunning) || (isRunning && stepIndex > stageNum)
                    val tint = when { isDone -> ext.statusOk; isCurrent -> ext.accentCyan; else -> cs.onSurfaceVariant }
                    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.alpha(if (isCurrent) pulse else 1f)) {
                        if (isDone) Icon(Icons.Rounded.CheckCircle, null, tint = tint, modifier = Modifier.size(16.dp))
                        else Box(Modifier.size(10.dp).clip(CircleShape).background(tint))
                        Spacer(Modifier.height(2.dp))
                        Text(label, style = MonoNumericStyle.copy(fontSize = 10.sp), color = tint)
                    }
                }
            }
            if (isRunning) {
                if (totalSteps > 0 && stepIndex > 0) {
                    LinearProgressIndicator(progress = { (stepIndex.toFloat() / totalSteps.toFloat()).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                } else {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                if (phaseLabel.isNotBlank()) Text(phaseLabel, style = MonoNumericStyle.copy(fontSize = 11.sp), color = ext.accentCyan)
            }
        }
    }
}

@Composable
private fun NetworkStoryCard(report: AiSmartDiagnoseReport) {
    val ext = PingLynxThemeTokens.colors
    val cs = MaterialTheme.colorScheme
    val overallGrade = report.usageGrades.maxByOrNull { it.grade.ordinal }?.grade ?: AiUsageGrade.A
    val gColor = gradeColor(overallGrade, ext.statusOk, ext.statusWarn, ext.statusError)
    Surface(color = cs.surfaceContainer, shape = RoundedCornerShape(14.dp), border = BorderStroke(1.dp, gColor.copy(alpha = 0.55f)), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Box(Modifier.size(44.dp).clip(CircleShape).background(gColor.copy(alpha = 0.16f)), contentAlignment = Alignment.Center) {
                    Text(overallGrade.letter, style = MonoNumericStyle.copy(fontSize = 20.sp, fontWeight = FontWeight.Bold), color = gColor)
                }
                Column(Modifier.weight(1f)) {
                    Text(if (report.fellBackToLocal) "Network Story · Fallback Offline" else "Network Story", style = MaterialTheme.typography.labelSmall, color = ext.accentCyan)
                    Text(report.story.headline, style = MaterialTheme.typography.titleSmall, color = cs.onSurface)
                }
            }
            Text(report.story.narrative, style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
        }
    }
}

@Composable
private fun UsageGradesRow(grades: List<AiUsageGradeCard>) {
    val ext = PingLynxThemeTokens.colors
    val cs = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        grades.forEach { item ->
            val c = gradeColor(item.grade, ext.statusOk, ext.statusWarn, ext.statusError)
            Surface(color = c.copy(alpha = 0.12f), shape = RoundedCornerShape(10.dp), border = BorderStroke(0.8.dp, c.copy(alpha = 0.6f)), modifier = Modifier.weight(1f)) {
                Column(Modifier.padding(vertical = 8.dp, horizontal = 4.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(item.grade.letter, style = MonoNumericStyle.copy(fontSize = 18.sp, fontWeight = FontWeight.Bold), color = c)
                    Text(item.category.labelFr.substringBefore(" "), style = MaterialTheme.typography.labelSmall, color = cs.onSurface, maxLines = 1)
                    Text("${item.score}", style = MonoNumericStyle.copy(fontSize = 10.sp), color = cs.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun RootCauseAccordionCard(cause: AiRootCauseItem, expanded: Boolean, onToggle: () -> Unit, onOpenTool: (AiRecommendedTool) -> Unit) {
    val ext = PingLynxThemeTokens.colors
    val cs = MaterialTheme.colorScheme
    val c = when (cause.severity) {
        AiRootCauseSeverity.CRITICAL, AiRootCauseSeverity.HIGH -> ext.statusError
        AiRootCauseSeverity.MEDIUM -> ext.statusWarn
        AiRootCauseSeverity.LOW, AiRootCauseSeverity.INFO -> ext.accentCyan
    }
    Surface(color = cs.surfaceContainer, shape = RoundedCornerShape(10.dp), border = BorderStroke(0.8.dp, c.copy(alpha = 0.55f)), modifier = Modifier.fillMaxWidth().clickable(onClick = onToggle)) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(cause.severity.name, style = MonoNumericStyle.copy(fontSize = 10.sp, fontWeight = FontWeight.Bold), color = c)
                Text(cause.title, style = MaterialTheme.typography.titleSmall, color = cs.onSurface, modifier = Modifier.weight(1f))
                Icon(if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, null, tint = cs.onSurfaceVariant)
            }
            AnimatedVisibility(visible = expanded) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(top = 4.dp)) {
                    Text("Preuve : ${cause.evidence}", style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                    Text("Action : ${cause.remediation}", style = MaterialTheme.typography.bodySmall, color = ext.accentEmerald)
                    cause.recommendedTool?.let { tool ->
                        OutlinedButton(onClick = { onOpenTool(tool) }, contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)) {
                            Text(recommendedToolLabel(tool), style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PrioritizedFixCard(fix: AiPrioritizedFix, onOpenTool: (AiRecommendedTool) -> Unit) {
    val cs = MaterialTheme.colorScheme
    val ext = PingLynxThemeTokens.colors
    Surface(color = cs.surfaceContainer, shape = RoundedCornerShape(10.dp), border = BorderStroke(0.6.dp, ext.hudBorder), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("${fix.priority}. ${fix.title}", style = MaterialTheme.typography.labelLarge, color = cs.primary)
            Text(fix.action, style = MaterialTheme.typography.bodySmall, color = cs.onSurface)
            Text("${fix.effort} · ${fix.expectedGain}", style = MonoNumericStyle.copy(fontSize = 11.sp), color = cs.onSurfaceVariant)
            fix.recommendedTool?.let { tool ->
                TextButton(onClick = { onOpenTool(tool) }, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)) {
                    Text(recommendedToolLabel(tool), style = MaterialTheme.typography.labelSmall)
                }
            }
        }
    }
}

private fun gradeColor(grade: AiUsageGrade, ok: Color, warn: Color, err: Color): Color = when (grade) {
    AiUsageGrade.A, AiUsageGrade.B -> ok; AiUsageGrade.C, AiUsageGrade.D -> warn; AiUsageGrade.E, AiUsageGrade.F -> err
}

internal fun recommendedToolLabel(tool: AiRecommendedTool): String = when (tool) {
    AiRecommendedTool.DEEP_SCAN -> "Deep Scan"
    AiRecommendedTool.SPEEDTEST -> "Speedtest"
    AiRecommendedTool.NET_DIAG -> "Net Diag"
    AiRecommendedTool.ANALYZER -> "Analyzer"
    AiRecommendedTool.LAN_DISCOVERY -> "LAN Discovery"
    AiRecommendedTool.PRIVACY_SHIELD -> "Privacy Shield"
    AiRecommendedTool.SYSADMIN_TOOLS -> "Outils Sysadmin"
    AiRecommendedTool.SETTINGS_AI -> "Réglages IA"
}
