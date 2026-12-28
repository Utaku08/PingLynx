package io.pinglynx.feature.analyzer

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.wiprober.engine.radio.BandChannelReport
import com.example.wiprober.engine.radio.ChannelRating
import com.example.wiprober.mapper.engine.RfBand
import java.util.Locale
import kotlin.math.roundToInt

private val AuditCardBg = Color(0xFF141B24)
private val AuditBorder = Color(0xFF24303F)
private val AuditSurfaceHigh = Color(0xFF1C2633)
private val AuditOk = Color(0xFF34D399)
private val AuditWarn = Color(0xFFFBBF24)
private val AuditHigh = Color(0xFFFB923C)
private val AuditErr = Color(0xFFF87171)
private val AuditTextPrimary = Color(0xFFE2E8F0)
private val AuditTextMuted = Color(0xFF94A3B8)

enum class ChannelQualityTier { GOOD, WARN, POOR }

enum class SecurityRiskTier(val label: String) {
    LOW("LOW"),
    MODERATE("MODERATE"),
    HIGH("HIGH"),
    CRITICAL("CRITICAL")
}

/** Pure JVM rating & risk formatting helpers without any M5 dependency. */
object ChannelRatingHelpers {
    fun formatStars(stars: Float): String {
        val full = stars.roundToInt().coerceIn(0, 5)
        val filled = "★".repeat(full)
        val empty = "☆".repeat(5 - full)
        return "$filled$empty ${String.format(Locale.US, "%.1f", stars.coerceIn(0f, 5f))}"
    }

    fun selectDisplayRatings(report: BandChannelReport): List<ChannelRating> {
        val ratings = report.ratings
        if (ratings.isEmpty()) return emptyList()
        return if (report.band == RfBand.GHZ_2_4) {
            ratings.filter { it.isNonOverlapping24 }.ifEmpty { ratings.take(6) }
        } else {
            ratings.sortedByDescending { it.qualityScore }.take(8)
        }
    }

    fun qualityTier(stars: Float): ChannelQualityTier = when {
        stars >= 4.0f -> ChannelQualityTier.GOOD
        stars >= 2.5f -> ChannelQualityTier.WARN
        else -> ChannelQualityTier.POOR
    }

    fun riskTier(riskScore: Int): SecurityRiskTier = when {
        riskScore >= 70 -> SecurityRiskTier.CRITICAL
        riskScore >= 45 -> SecurityRiskTier.HIGH
        riskScore >= 20 -> SecurityRiskTier.MODERATE
        else -> SecurityRiskTier.LOW
    }
}

/** Horizontal strip of 1–5★ channel quality badges for the Spectrum tab. */
@Composable
fun ChannelStarBadgesRow(report: BandChannelReport?, modifier: Modifier = Modifier) {
    if (report == null) return
    val display = ChannelRatingHelpers.selectDisplayRatings(report)
    if (display.isEmpty()) return
    Row(
        modifier = modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        display.forEach { rating ->
            val col = when (ChannelRatingHelpers.qualityTier(rating.stars)) {
                ChannelQualityTier.GOOD -> AuditOk
                ChannelQualityTier.WARN -> AuditWarn
                ChannelQualityTier.POOR -> AuditErr
            }
            Surface(
                color = col.copy(alpha = 0.14f),
                shape = RoundedCornerShape(8.dp),
                border = BorderStroke(0.8.dp, col.copy(alpha = 0.65f))
            ) {
                Text(
                    text = "Ch ${rating.channel} · ★${String.format(Locale.US, "%.1f", rating.stars)}",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    color = col,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    maxLines = 1
                )
            }
        }
    }
}

/**
 * Passive RF Security Audit summary card consuming only [AnalyzerSecuritySummary?].
 * Zero direct dependency on M5 (`com.example.wiprober.engine.security`).
 */
@Composable
fun AnalyzerSecurityAuditCard(summary: AnalyzerSecuritySummary?, modifier: Modifier = Modifier) {
    Surface(
        color = AuditCardBg,
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(0.8.dp, AuditBorder),
        modifier = modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (summary == null || summary.totalAps == 0) {
                Text("Audit Sécurité RF", style = MaterialTheme.typography.titleSmall, color = AuditTextPrimary)
                Text(
                    "En attente de points d'accès pour l'analyse passive.",
                    style = MaterialTheme.typography.bodySmall,
                    color = AuditTextMuted
                )
                return@Column
            }

            val tier = ChannelRatingHelpers.riskTier(summary.riskScore)
            val gradeColor = when (tier) {
                SecurityRiskTier.LOW -> AuditOk
                SecurityRiskTier.MODERATE -> AuditWarn
                SecurityRiskTier.HIGH -> AuditHigh
                SecurityRiskTier.CRITICAL -> AuditErr
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Audit Sécurité RF", style = MaterialTheme.typography.titleSmall, color = AuditTextPrimary)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "${summary.riskScore}/100",
                        fontFamily = FontFamily.Monospace,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        color = gradeColor
                    )
                    Text(
                        text = tier.label,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        color = gradeColor,
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(gradeColor.copy(alpha = 0.16f))
                            .padding(horizontal = 6.dp, vertical = 2.dp)
                    )
                }
            }

            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                SummaryPill("Open/WEP", summary.openCount + summary.wepCount, AuditErr, Modifier.weight(1f))
                SummaryPill("WPA2", summary.wpa2Count, AuditWarn, Modifier.weight(1f))
                SummaryPill("WPA3", summary.wpa3Count, AuditOk, Modifier.weight(1f))
                SummaryPill("Ent.", summary.enterpriseCount, Color(0xFF22D3EE), Modifier.weight(1f))
            }

            if (summary.headline.isNotBlank()) {
                Text(
                    text = summary.headline,
                    style = MaterialTheme.typography.bodySmall,
                    color = AuditTextPrimary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }

            if (summary.findings.isEmpty()) {
                Text(
                    text = "Aucune anomalie critique détectée sur ${summary.totalAps} AP.",
                    style = MaterialTheme.typography.bodySmall,
                    color = AuditOk
                )
            } else {
                summary.findings.take(6).forEach { finding ->
                    Text(
                        text = "• $finding",
                        style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.sp),
                        color = AuditTextMuted,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(6.dp))
                            .background(AuditSurfaceHigh)
                            .padding(horizontal = 8.dp, vertical = 5.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun SummaryPill(label: String, count: Int, activeColor: Color, modifier: Modifier = Modifier) {
    val col = if (count > 0) activeColor else AuditTextMuted
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(6.dp))
            .background(if (count > 0) activeColor.copy(alpha = 0.14f) else AuditSurfaceHigh)
            .padding(vertical = 5.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text("$count", fontFamily = FontFamily.Monospace, fontSize = 12.sp, fontWeight = FontWeight.Bold, color = col)
        Text(label, style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.sp), color = col, maxLines = 1)
    }
}
