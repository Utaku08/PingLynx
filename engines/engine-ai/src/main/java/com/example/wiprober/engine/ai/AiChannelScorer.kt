package com.example.wiprober.engine.ai

import com.example.wiprober.JsonModel
import com.example.wiprober.core.radio.WifiRadioCodec
import com.example.wiprober.core.radio.WifiSecurityLevel
import com.example.wiprober.engine.security.FindingSeverity
import com.example.wiprober.engine.security.KnownNetworkPolicy
import com.example.wiprober.engine.security.RiskGrade
import com.example.wiprober.engine.security.SecurityAuditReport
import com.example.wiprober.engine.security.SecurityFinding
import com.example.wiprober.engine.security.SecurityRuleId
import com.example.wiprober.mapper.engine.RfBand
import com.example.wiprober.mapper.engine.WifiObservation
import java.util.Locale
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt

@JsonModel
data class AiChannelRating(
    val band: RfBand,
    val channel: Int,
    val centerFreqMhz: Int,
    val isDfs: Boolean,
    val coChannelCount: Int,
    val adjacentChannelCount: Int,
    val qualityScore: Float,
    val stars: Int
)

@JsonModel
data class AiBandChannelReport(
    val band: RfBand,
    val ratings: List<AiChannelRating>,
    val bestChannel: AiChannelRating?,
    val bestNonDfsChannel: AiChannelRating?
)

/** Pure-JVM channel congestion scorer reading directly from `WifiObservation` lists (zero M1 import). */
object AiChannelScorer {
    private val CHANNELS_24 = (1..13).toList()
    private val NON_OVERLAP_24 = setOf(1, 6, 11)
    private val CHANNELS_5_NON_DFS = listOf(36, 40, 44, 48, 149, 153, 157, 161, 165)
    private val CHANNELS_5_DFS = listOf(52, 56, 60, 64, 100, 104, 108, 112, 116, 120, 124, 128, 132, 136, 140, 144)
    private val DFS_5_SET = CHANNELS_5_DFS.toSet()
    private val CHANNELS_5 = (CHANNELS_5_NON_DFS + CHANNELS_5_DFS).sorted()
    private val CHANNELS_6_PSC = listOf(5, 21, 37, 53, 69, 85, 101, 117, 133, 149, 165, 181, 197, 213, 229)

    fun rateBand(
        band: RfBand,
        observations: List<WifiObservation>,
        targetWidthMhz: Int = 20,
        excludeBssid: String? = null
    ): AiBandChannelReport {
        val candidates = when (band) {
            RfBand.GHZ_2_4 -> CHANNELS_24
            RfBand.GHZ_5 -> CHANNELS_5
            RfBand.GHZ_6 -> CHANNELS_6_PSC
            RfBand.UNKNOWN -> emptyList()
        }
        val excluded = WifiRadioCodec.normalizeBssid(excludeBssid)
        val bandObs = observations.filter { obs ->
            obs.band == band && (excluded == null || WifiRadioCodec.normalizeBssid(obs.bssid) != excluded)
        }
        val halfTarget = targetWidthMhz.coerceAtLeast(20) / 2.0
        val ratings = candidates.map { ch ->
            val center = centerFreq(band, ch)
            var co = 0
            var adj = 0
            var penalty = 0.0
            for (ap in bandObs) {
                val apHalf = (ap.channelWidthMhz ?: 20).coerceAtLeast(20) / 2.0
                val dist = abs(center - ap.frequencyMhz)
                val overlapSpan = halfTarget + apHalf
                if (dist >= overlapSpan) continue
                val apCh = WifiRadioCodec.channel(ap.frequencyMhz)
                val rssiWeight = exp((ap.rssiDbm.coerceIn(-95, -25) + 95) / 28.0)
                if (apCh == ch) {
                    co++
                    penalty += 10.5 * rssiWeight
                } else {
                    adj++
                    val factor = (1.0 - dist / overlapSpan).coerceIn(0.1, 1.0)
                    penalty += 7.5 * factor * rssiWeight
                }
            }
            if (band == RfBand.GHZ_2_4 && ch !in NON_OVERLAP_24) penalty += 14.0
            val score = (100.0 - penalty).coerceIn(0.0, 100.0).toFloat()
            val stars = when {
                score >= 82f -> 5
                score >= 66f -> 4
                score >= 48f -> 3
                score >= 30f -> 2
                else -> 1
            }
            AiChannelRating(band, ch, center, band == RfBand.GHZ_5 && ch in DFS_5_SET, co, adj, score, stars)
        }
        val best = ratings.maxByOrNull { it.qualityScore }
        val bestNonDfs = ratings.filter { !it.isDfs }.maxByOrNull { it.qualityScore }
        return AiBandChannelReport(band, ratings, best, bestNonDfs)
    }

    fun rateAllBands(
        observations: List<WifiObservation>,
        enabledBands: Set<RfBand> = setOf(RfBand.GHZ_2_4, RfBand.GHZ_5, RfBand.GHZ_6),
        excludeBssid: String? = null
    ): Map<RfBand, AiBandChannelReport> = buildMap {
        for (band in listOf(RfBand.GHZ_2_4, RfBand.GHZ_5, RfBand.GHZ_6)) {
            if (band in enabledBands) put(band, rateBand(band, observations, excludeBssid = excludeBssid))
        }
    }

    private fun centerFreq(band: RfBand, ch: Int): Int = when (band) {
        RfBand.GHZ_2_4 -> if (ch == 14) 2484 else 2407 + ch * 5
        RfBand.GHZ_5 -> 5000 + ch * 5
        RfBand.GHZ_6 -> if (ch == 2) 5935 else 5950 + ch * 5
        RfBand.UNKNOWN -> 0
    }
}

/**
 * Pure-JVM passive security fallback used ONLY when M5 `BusSecuritySummary` has not been published yet.
 * Reuses `WifiRadioCodec.security` from `:core:core-model` (zero sibling engine imports).
 */
object AiPassiveSecurityFallback {
    fun audit(
        observations: List<WifiObservation>,
        policies: List<KnownNetworkPolicy> = emptyList()
    ): SecurityAuditReport {
        val findings = ArrayList<SecurityFinding>()
        val bySsid = observations.filter { it.ssid.isNotBlank() }.groupBy { it.ssid }
        for (obs in observations) {
            val caps = obs.security.uppercase(Locale.ROOT)
            if (caps.isBlank()) continue
            val levels = WifiRadioCodec.security(caps)
            when {
                WifiSecurityLevel.WEP in levels -> findings += SecurityFinding(
                    SecurityRuleId.WEAK_CRYPTO_WEP, FindingSeverity.CRITICAL, obs.bssid, obs.ssid,
                    "Chiffrement WEP obsolète", "BSSID ${obs.bssid} expose WEP cassable en secondes.",
                    "Migrez immédiatement vers WPA2-AES ou WPA3-SAE.", 40
                )
                WifiSecurityLevel.OPEN in levels && WifiSecurityLevel.OWE !in levels -> findings += SecurityFinding(
                    SecurityRuleId.WEAK_CRYPTO_OPEN, FindingSeverity.HIGH, obs.bssid, obs.ssid,
                    "Réseau Wi-Fi ouvert", "Trafic radio non chiffré sur '${obs.ssid}'.",
                    "Activez WPA2-AES/WPA3-SAE ou OWE (Enhanced Open).", 35
                )
                WifiSecurityLevel.WPA_PERSONAL in levels || WifiSecurityLevel.WPA_ENTERPRISE in levels -> findings += SecurityFinding(
                    SecurityRuleId.WEAK_CRYPTO_WPA1, FindingSeverity.HIGH, obs.bssid, obs.ssid,
                    "WPA1 hérité détecté", "Protocole obsolète exposé aux attaques de downgrade.",
                    "Désactivez WPA1 et imposez WPA2-AES / WPA3-SAE.", 30
                )
            }
            if ("TKIP" in caps) {
                findings += SecurityFinding(
                    SecurityRuleId.WEAK_CRYPTO_TKIP, FindingSeverity.MEDIUM, obs.bssid, obs.ssid,
                    "Cipher TKIP actif", "TKIP dégrade la sécurité et les débits PHY.",
                    "Configurez le chiffrement en CCMP/AES uniquement.", 25
                )
            }
            if ("[WPS]" in caps) {
                findings += SecurityFinding(
                    SecurityRuleId.WPS_ACTIVE, FindingSeverity.MEDIUM, obs.bssid, obs.ssid,
                    "WPS activé", "Surface d'attaque PIN brute-force sur '${obs.ssid}'.",
                    "Désactivez WPS dans la configuration du point d'accès.", 25
                )
            }
            if (policies.any { it.ssid.equals(obs.ssid, ignoreCase = true) && it.requirePmf } && "MFPC" !in caps && "MFPR" !in caps) {
                findings += SecurityFinding(
                    SecurityRuleId.PMF_DISABLED, FindingSeverity.LOW, obs.bssid, obs.ssid,
                    "PMF (802.11w) désactivé", "Trames de gestion vulnérables à la désauthentification.",
                    "Activez PMF (optionnel ou obligatoire).", 16
                )
            }
        }
        for ((ssid, group) in bySsid) {
            if (group.size < 2) continue
            val tiers = group.map { WifiRadioCodec.security(it.security) }
            val hasStrong = tiers.any { WifiSecurityLevel.WPA3_PERSONAL in it || WifiSecurityLevel.WPA2_PERSONAL in it }
            val hasWeak = tiers.any { WifiSecurityLevel.OPEN in it || WifiSecurityLevel.WEP in it }
            if (hasStrong && hasWeak) {
                val weak = group.first { WifiSecurityLevel.OPEN in WifiRadioCodec.security(it.security) || WifiSecurityLevel.WEP in WifiRadioCodec.security(it.security) }
                findings += SecurityFinding(
                    SecurityRuleId.EVIL_TWIN_CRYPTO_DOWNGRADE, FindingSeverity.CRITICAL, weak.bssid, ssid,
                    "Suspicion Evil Twin / downgrade", "Le SSID '$ssid' mêle chiffrement fort et ouvert/WEP.",
                    "Vérifiez l'authenticité du BSSID ${weak.bssid}.", 45
                )
            }
        }
        val cappedScore = findings.groupBy { it.ruleId }.entries.sumOf { (rule, list) ->
            list.sumOf { it.scoreImpact }.coerceAtMost(rule.ruleCap)
        }.coerceIn(0, 100)
        val grade = when {
            cappedScore >= 75 -> RiskGrade.CRITICAL
            cappedScore >= 50 -> RiskGrade.HIGH
            cappedScore >= 25 -> RiskGrade.MODERATE
            else -> RiskGrade.LOW
        }
        val sorted = findings.sortedByDescending { it.severity.rank }
        return SecurityAuditReport(
            riskScore = cappedScore,
            riskGrade = grade,
            findings = sorted,
            remediations = sorted.map { it.remediation }.distinct().take(6),
            auditedApCount = observations.size,
            malformedIeCount = 0
        )
    }
}
