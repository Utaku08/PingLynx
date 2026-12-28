package com.example.wiprober.engine.security

import com.example.wiprober.engine.roaming.RawIe
import com.example.wiprober.mapper.engine.WifiObservation
import java.util.Locale

data class Point2F(val x: Float, val y: Float)

enum class SecurityTier(val rank: Int) {
    OPEN(0), WEP(1), WPA1_TKIP(2), WPA2_TKIP(3), WPA2_AES(4),
    OWE(5), WPA3_TRANSITION(5), WPA3_SAE(6), WPA3_ENTERPRISE(7)
}

enum class FindingSeverity(val rank: Int) { INFO(0), LOW(1), MEDIUM(2), HIGH(3), CRITICAL(4) }

enum class RiskGrade { LOW, MODERATE, HIGH, CRITICAL }

enum class SecurityRuleId(val ruleCap: Int) {
    ROGUE_AP_UNEXPECTED_OUI(45),
    EVIL_TWIN_CRYPTO_DOWNGRADE(45),
    WEAK_CRYPTO_WEP(40),
    WEAK_CRYPTO_OPEN(35),
    WEAK_CRYPTO_WPA1(30),
    WEAK_CRYPTO_TKIP(25),
    PMF_DISABLED(16),
    WPS_ACTIVE(25),
    PERIMETER_LEAKAGE(25)
}

/** Expected baseline policy for an organization-owned SSID. */
data class KnownNetworkPolicy(
    val ssid: String,
    val allowedOuis: Set<String> = emptySet(),
    val allowedBssids: Set<String> = emptySet(),
    val expectedMinSecurity: SecurityTier = SecurityTier.WPA2_AES,
    val requirePmf: Boolean = true
) {
    companion object {
        /**
         * Parses `MapperSettings.authorizedSsidsAndOuis` (`SSID=AA:BB:CC|DD:EE:FF;SSID2=...`).
         * Ignores blank or malformed entries defensively.
         */
        fun parseFromSettingsCsv(raw: String): List<KnownNetworkPolicy> {
            if (raw.isBlank()) return emptyList()
            val out = ArrayList<KnownNetworkPolicy>()
            for (entry in raw.split(';', '\n')) {
                val trimmed = entry.trim()
                if (trimmed.isEmpty()) continue
                val eq = trimmed.indexOf('=')
                if (eq <= 0) continue
                val ssid = trimmed.substring(0, eq).trim()
                if (ssid.isEmpty()) continue
                val tokens = trimmed.substring(eq + 1)
                    .split('|', ',')
                    .map { it.trim().uppercase(Locale.ROOT).replace('-', ':') }
                    .filter { it.isNotEmpty() }
                val bssids = tokens.filter { it.length >= 17 }.toSet()
                val ouis = tokens.filter { it.length in 6..11 }.map { it.take(8) }.toSet()
                out += KnownNetworkPolicy(ssid = ssid, allowedOuis = ouis, allowedBssids = bssids)
            }
            return out
        }
    }
}

/** Passive RF observation audited for rogue APs, weak crypto, WPS, PMF, and perimeter leakage. */
data class AuditApObservation(
    val bssid: String,
    val ssid: String,
    val rssiDbm: Int,
    val frequencyMhz: Int,
    val capabilities: String = "",
    val ies: List<RawIe> = emptyList(),
    val vendor: String? = null,
    val observedX: Float? = null,
    val observedY: Float? = null
) {
    companion object {
        fun fromWifiObservation(
            obs: WifiObservation,
            capabilities: String = obs.security,
            ies: List<RawIe> = emptyList(),
            vendor: String? = null,
            observedX: Float? = null,
            observedY: Float? = null
        ): AuditApObservation = AuditApObservation(
            bssid = obs.bssid,
            ssid = obs.ssid,
            rssiDbm = obs.rssiDbm,
            frequencyMhz = obs.frequencyMhz,
            capabilities = capabilities,
            ies = ies,
            vendor = vendor,
            observedX = observedX,
            observedY = observedY
        )
    }
}

data class SecurityFinding(
    val ruleId: SecurityRuleId,
    val severity: FindingSeverity,
    val bssid: String,
    val ssid: String,
    val title: String,
    val detail: String,
    val remediation: String,
    val scoreImpact: Int
)

data class SecurityAuditReport(
    val riskScore: Int,
    val riskGrade: RiskGrade,
    val findings: List<SecurityFinding>,
    val remediations: List<String>,
    val auditedApCount: Int,
    val malformedIeCount: Int
)
