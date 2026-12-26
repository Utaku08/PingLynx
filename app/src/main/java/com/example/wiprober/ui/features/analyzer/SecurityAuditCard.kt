package com.example.wiprober.ui.features.analyzer

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.wiprober.engine.radio.BandChannelReport
import com.example.wiprober.engine.radio.ChannelApObservation
import com.example.wiprober.engine.radio.ChannelRatingEngine
import com.example.wiprober.engine.security.*
import com.example.wiprober.mapper.engine.RfBand
import com.example.wiprober.mapper.engine.radio.ScannedAp
import com.example.wiprober.ui.theme.MonoNumericStyle
import com.example.wiprober.ui.theme.PingLynxThemeTokens
import java.util.Locale
import kotlin.math.roundToInt

data class SecurityCategoryCounts(
    val rogueOrEvilTwin: Int,
    val weakCrypto: Int,
    val wpsOrPmf: Int,
    val leakage: Int
)

/** Shared pure-Kotlin bridge used by both Compose M3 and legacy [AnalyzerScreen]. */
object AnalyzerSecurityBridge {
    private val auditor = WifiSecurityAuditor()

    fun rateSpectrumBand(band: RfBand, aps: List<ScannedAp>): BandChannelReport {
        val obs = aps.map { ChannelApObservation.fromScannedAp(it) }
        return ChannelRatingEngine.rateBand(band, obs)
    }

    fun auditScannedAps(
        aps: List<ScannedAp>,
        policies: List<KnownNetworkPolicy> = emptyList(),
        perimeter: List<Point2F> = emptyList()
    ): SecurityAuditReport {
        val obs = aps.map { AuditApObservation.fromScannedAp(it) }
        return auditor.audit(obs, knownPolicies = policies, perimeterPolygon = perimeter)
    }

    fun formatStars(stars: Float): String {
        val full = stars.roundToInt().coerceIn(0, 5)
        val filled = "★".repeat(full)
        val empty = "☆".repeat(5 - full)
        return "$filled$empty ${String.format(Locale.US, "%.1f", stars)}"
    }

    fun countCategories(report: SecurityAuditReport): SecurityCategoryCounts {
        var rogue = 0; var crypto = 0; var wpsPmf = 0; var leak = 0
        for (f in report.findings) {
            when (f.ruleId) {
                SecurityRuleId.ROGUE_AP_UNEXPECTED_OUI, SecurityRuleId.EVIL_TWIN_CRYPTO_DOWNGRADE -> rogue++
                SecurityRuleId.WEAK_CRYPTO_WEP, SecurityRuleId.WEAK_CRYPTO_OPEN,
                SecurityRuleId.WEAK_CRYPTO_WPA1, SecurityRuleId.WEAK_CRYPTO_TKIP -> crypto++
                SecurityRuleId.WPS_ACTIVE, SecurityRuleId.PMF_DISABLED -> wpsPmf++
                SecurityRuleId.PERIMETER_LEAKAGE -> leak++
            }
        }
        return SecurityCategoryCounts(rogue, crypto, wpsPmf, leak)
    }
}

/** Horizontal strip of 1–5★ channel quality badges for Spectrum view. */
@Composable
fun ChannelStarBadgesRow(report: BandChannelReport?, modifier: Modifier = Modifier) {
    val ratings = report?.ratings ?: return
    if (ratings.isEmpty()) return
    val display = if (report.band == RfBand.GHZ_2_4) {
        ratings.filter { it.isNonOverlapping24 }.ifEmpty { ratings.take(6) }
    } else {
        ratings.sortedByDescending { it.qualityScore }.take(8)
    }
    val ext = PingLynxThemeTokens.colors
    Row(
        modifier = modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        display.forEach { r ->
            val col = when {
                r.stars >= 4.0f -> ext.statusOk
                r.stars >= 2.5f -> ext.statusWarn
                else -> ext.statusError
            }
            Surface(
                color = col.copy(alpha = 0.14f),
                shape = RoundedCornerShape(8.dp),
                border = BorderStroke(0.8.dp, col.copy(alpha = 0.65f))
            ) {
                Text(
                    text = "Ch ${r.channel} · ★${String.format(Locale.US, "%.1f", r.stars)}",
                    style = MonoNumericStyle.copy(fontSize = 10.sp, fontWeight = FontWeight.Bold),
                    color = col,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    maxLines = 1
                )
            }
        }
    }
}

/** Compact passive RF Security Audit card (Risk Score 0–100, categories, findings, remediations). */
@Composable
fun SecurityAuditCard(report: SecurityAuditReport?, modifier: Modifier = Modifier) {
    val cs = MaterialTheme.colorScheme
    val ext = PingLynxThemeTokens.colors
    Surface(
        color = cs.surfaceContainer,
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(0.8.dp, ext.hudBorder),
        modifier = modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (report == null || report.auditedApCount == 0) {
                Text("Audit Sécurité RF", style = MaterialTheme.typography.titleSmall, color = cs.onSurface)
                Text("En attente de points d'accès pour l'analyse passive.", style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                return@Column
            }
            val gradeColor = when (report.riskGrade) {
                RiskGrade.LOW -> ext.statusOk
                RiskGrade.MODERATE -> ext.statusWarn
                RiskGrade.HIGH -> Color(0xFFFB923C)
                RiskGrade.CRITICAL -> ext.statusError
            }
            Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                Text("Audit Sécurité RF", style = MaterialTheme.typography.titleSmall, color = cs.onSurface)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "${report.riskScore}/100",
                        style = MonoNumericStyle.copy(fontSize = 13.sp, fontWeight = FontWeight.Bold),
                        color = gradeColor
                    )
                    Text(
                        report.riskGrade.name,
                        style = MonoNumericStyle.copy(fontSize = 10.sp, fontWeight = FontWeight.Bold),
                        color = gradeColor,
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(gradeColor.copy(alpha = 0.16f))
                            .padding(horizontal = 6.dp, vertical = 2.dp)
                    )
                }
            }
            val counts = AnalyzerSecurityBridge.countCategories(report)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                CategoryPill("Rogue/ET", counts.rogueOrEvilTwin, ext.statusError, Modifier.weight(1f))
                CategoryPill("Crypto", counts.weakCrypto, Color(0xFFFB923C), Modifier.weight(1f))
                CategoryPill("WPS/PMF", counts.wpsOrPmf, ext.statusWarn, Modifier.weight(1f))
                CategoryPill("Fuite RF", counts.leakage, cs.primary, Modifier.weight(1f))
            }
            if (report.findings.isEmpty()) {
                Text("Aucune anomalie critique détectée sur ${report.auditedApCount} AP.", style = MaterialTheme.typography.bodySmall, color = ext.statusOk)
            } else {
                report.findings.take(6).forEach { f ->
                    val sCol = when (f.severity) {
                        FindingSeverity.CRITICAL -> ext.statusError
                        FindingSeverity.HIGH -> Color(0xFFFB923C)
                        FindingSeverity.MEDIUM -> ext.statusWarn
                        FindingSeverity.LOW, FindingSeverity.INFO -> cs.primary
                    }
                    Column(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(6.dp)).background(cs.surfaceContainerHigh).padding(horizontal = 8.dp, vertical = 6.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween) {
                            Text(f.title, style = MaterialTheme.typography.labelMedium, color = sCol, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                            Text(f.severity.name, style = MonoNumericStyle.copy(fontSize = 9.sp, fontWeight = FontWeight.Bold), color = sCol)
                        }
                        Text(f.detail, style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.sp), color = cs.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
                if (report.remediations.isNotEmpty()) {
                    Text("Remédiations prioritaires", style = MaterialTheme.typography.labelSmall, color = cs.primary)
                    report.remediations.take(4).forEach { rem ->
                        Text("• $rem", style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.sp), color = cs.onSurfaceVariant)
                    }
                }
            }
        }
    }
}

@Composable
private fun CategoryPill(label: String, count: Int, activeColor: Color, modifier: Modifier = Modifier) {
    val cs = MaterialTheme.colorScheme
    val col = if (count > 0) activeColor else cs.onSurfaceVariant
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(6.dp))
            .background(if (count > 0) activeColor.copy(alpha = 0.14f) else cs.surfaceContainerHigh)
            .padding(vertical = 5.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text("$count", style = MonoNumericStyle.copy(fontSize = 12.sp, fontWeight = FontWeight.Bold), color = col)
        Text(label, style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.sp), color = col, maxLines = 1)
    }
}
