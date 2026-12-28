package io.pinglynx.feature.ai

/**
 * Formats Smart Diagnose A–F reports into offline Markdown and strips accidental secret tokens
 * (`sk-`, `Bearer `, `AIza`, `ghp_`) before display, persistence, or export.
 */
object AiMarkdownFormatter {
    private const val REDACTED = "[REDACTED]"

    private val SECRET_PATTERNS = listOf(
        Regex("(?i)\\bBearer\\s+[A-Za-z0-9._~+/=-]+"),
        Regex("\\bsk-[A-Za-z0-9_-]{8,}"),
        Regex("\\bAIza[0-9A-Za-z_-]{10,}"),
        Regex("\\bghp_[A-Za-z0-9]{10,}")
    )

    fun redactSecrets(text: String): String {
        if (text.isEmpty()) return text
        var cleaned = text
        for (pattern in SECRET_PATTERNS) {
            cleaned = cleaned.replace(pattern, REDACTED)
        }
        return cleaned
    }

    fun formatSmartDiagnoseMarkdown(
        report: AiSmartDiagnoseReport,
        redact: Boolean = true
    ): String {
        fun safe(value: String): String = if (redact) redactSecrets(value) else value

        return buildString {
            appendLine("# PingLynx Smart Diagnose")
            appendLine()
            appendLine("**${safe(report.story.headline)}**")
            appendLine()
            appendLine(safe(report.story.narrative))
            appendLine()
            appendLine("## Notes d'usage")
            report.usageGrades.forEach { card ->
                val score = card.score.coerceIn(0, 100)
                appendLine(
                    "- **${card.category.labelFr}** : ${card.grade.letter} ($score/100) — ${safe(card.bottleneck)}"
                )
            }
            appendLine()
            appendLine("## Causes profondes")
            report.rootCauses.forEach { cause ->
                appendLine(
                    "- **[${cause.severity}] ${safe(cause.title)}** : ${safe(cause.evidence)} → ${safe(cause.remediation)}"
                )
            }
            appendLine()
            appendLine("## Correctifs priorisés")
            report.prioritizedFixes.forEach { fix ->
                appendLine(
                    "${fix.priority}. **${safe(fix.title)}** (${safe(fix.effort)}, ${safe(fix.expectedGain)}) — ${safe(fix.action)}"
                )
            }
        }
    }
}
