package com.example.wiprober.engine.security

import com.example.wiprober.core.oui.OuiLookupRepository
import com.example.wiprober.mapper.engine.MapperSettings
import com.example.wiprober.mapper.engine.RfGridView
import java.util.Locale

private data class ParsedSecurity(
    val tier: SecurityTier,
    val hasRsn: Boolean,
    val hasWpa1: Boolean,
    val usesTkip: Boolean,
    val usesWep: Boolean,
    val mfpc: Boolean,
    val mfpr: Boolean,
    val wpsActive: Boolean,
    val wpsLocked: Boolean?,
    val wpsFromIe: Boolean,
    val malformed: Boolean
)

/** Passive Wi-Fi RF security auditor computing a 0–100 Risk Score and prioritized remediations. */
class WifiSecurityAuditor(private val ouiRepo: OuiLookupRepository? = null) {

    fun audit(
        observations: List<AuditApObservation>,
        settings: MapperSettings,
        perimeterPolygon: List<Point2F> = emptyList(),
        heatmapGrid: RfGridView? = null
    ): SecurityAuditReport = audit(
        observations = observations,
        knownPolicies = KnownNetworkPolicy.parseFromSettingsCsv(settings.authorizedSsidsAndOuis),
        perimeterPolygon = perimeterPolygon,
        leakageThresholdDbm = settings.leakageThresholdDbm.toFloat(),
        heatmapGrid = heatmapGrid
    )

    fun audit(
        observations: List<AuditApObservation>,
        knownPolicies: List<KnownNetworkPolicy> = emptyList(),
        perimeterPolygon: List<Point2F> = emptyList(),
        leakageThresholdDbm: Float = -72f,
        heatmapGrid: RfGridView? = null
    ): SecurityAuditReport {
        val policyBySsid = knownPolicies.associateBy { it.ssid }
        val findings = ArrayList<SecurityFinding>(observations.size)
        val parsed = ArrayList<Pair<AuditApObservation, ParsedSecurity>>(observations.size)
        val strongestBySsid = HashMap<String, SecurityTier>()
        var malformedCount = 0

        for (i in observations.indices) {
            val obs = observations[i]
            val sec = parseSecurity(obs)
            if (sec.malformed) malformedCount++
            parsed += obs to sec
            if (obs.ssid.isNotBlank()) {
                val prev = strongestBySsid[obs.ssid]
                if (prev == null || sec.tier.rank > prev.rank) strongestBySsid[obs.ssid] = sec.tier
            }
        }

        val hasPerimeter = perimeterPolygon.size >= 3
        for ((obs, sec) in parsed) {
            val bssid = normalizeMac(obs.bssid)
            val oui = bssid.take(8)
            val policy = policyBySsid[obs.ssid]
            val vendor = obs.vendor ?: ouiRepo?.lookupVendor(bssid)

            if (policy != null) {
                val allowedBssids = policy.allowedBssids.map(::normalizeMac).toSet()
                val allowedOuis = policy.allowedOuis.map(::normalizeOui).toSet()
                val bssidOk = allowedBssids.isEmpty() || bssid in allowedBssids
                val ouiOk = allowedOuis.isEmpty() || oui in allowedOuis
                if (!bssidOk || !ouiOk) {
                    findings += SecurityFinding(
                        SecurityRuleId.ROGUE_AP_UNEXPECTED_OUI, FindingSeverity.CRITICAL, bssid, obs.ssid,
                        "Rogue AP / OUI inattendu",
                        "SSID '${obs.ssid}' diffusé par $bssid (${vendor ?: "OUI inconnu"}), hors liste autorisée.",
                        "Localiser physiquement l'AP $bssid et bloquer le port switch correspondant (802.1X / Rogue AP containment).",
                        35
                    )
                }
                if (sec.tier.rank < policy.expectedMinSecurity.rank) {
                    findings += SecurityFinding(
                        SecurityRuleId.EVIL_TWIN_CRYPTO_DOWNGRADE, FindingSeverity.CRITICAL, bssid, obs.ssid,
                        "Evil Twin / downgrade chiffrement",
                        "SSID '${obs.ssid}' attendu >= ${policy.expectedMinSecurity}, observé en ${sec.tier}.",
                        "Désactiver tout profil legacy sur '${obs.ssid}' et investiguer un éventuel Evil Twin sur $bssid.",
                        35
                    )
                }
            } else if (obs.ssid.isNotBlank()) {
                val strongest = strongestBySsid[obs.ssid]
                if (strongest != null && strongest.rank >= SecurityTier.WPA2_AES.rank && sec.tier.rank <= SecurityTier.WPA1_TKIP.rank) {
                    findings += SecurityFinding(
                        SecurityRuleId.EVIL_TWIN_CRYPTO_DOWNGRADE, FindingSeverity.CRITICAL, bssid, obs.ssid,
                        "Suspicion Evil Twin (downgrade)",
                        "SSID '${obs.ssid}' détecté à la fois en $strongest et en ${sec.tier} ($bssid).",
                        "Vérifier l'appartenance de $bssid et activer la détection WIDS/Evil Twin.",
                        35
                    )
                }
            }

            val capsUpper = obs.capabilities.uppercase(Locale.ROOT)
            val hasDetailedCaps = capsUpper.contains('[') || obs.ies.isNotEmpty()
            val isSummarySecureOnly = !hasDetailedCaps && (
                capsUpper == "WPA2" || capsUpper == "WPA3" || capsUpper == "WPA2_WPA3" ||
                    capsUpper == "UNKNOWN" || capsUpper.isBlank()
                )
            when {
                sec.usesWep || sec.tier == SecurityTier.WEP -> findings += SecurityFinding(
                    SecurityRuleId.WEAK_CRYPTO_WEP, FindingSeverity.CRITICAL, bssid, obs.ssid,
                    "Chiffrement WEP obsolète",
                    "$bssid (${obs.ssid.ifEmpty { "<hidden>" }}) utilise WEP (cassable en quelques minutes).",
                    "Migrer immédiatement vers WPA2-AES ou WPA3-SAE.", 30
                )
                sec.tier == SecurityTier.OPEN && !isSummarySecureOnly -> findings += SecurityFinding(
                    SecurityRuleId.WEAK_CRYPTO_OPEN, FindingSeverity.HIGH, bssid, obs.ssid,
                    "Réseau ouvert (OPEN)",
                    "$bssid (${obs.ssid.ifEmpty { "<hidden>" }}) n'applique aucun chiffrement L2.",
                    "Activer OWE (Enhanced Open) ou WPA2/WPA3-SAE.", 25
                )
                sec.hasWpa1 || sec.tier == SecurityTier.WPA1_TKIP -> findings += SecurityFinding(
                    SecurityRuleId.WEAK_CRYPTO_WPA1, FindingSeverity.HIGH, bssid, obs.ssid,
                    "WPA1 obsolète",
                    "$bssid (${obs.ssid.ifEmpty { "<hidden>" }}) annonce WPA1.",
                    "Désactiver WPA1 et imposer WPA2-CCMP/GCMP ou WPA3.", 20
                )
            }

            if (sec.usesTkip && sec.tier != SecurityTier.WPA1_TKIP) {
                findings += SecurityFinding(
                    SecurityRuleId.WEAK_CRYPTO_TKIP, FindingSeverity.MEDIUM, bssid, obs.ssid,
                    "Cipher TKIP déprécié",
                    "$bssid (${obs.ssid.ifEmpty { "<hidden>" }}) accepte encore TKIP.",
                    "Forcer AES-CCMP/GCMP uniquement (désactiver TKIP).", 15
                )
            }

            if (sec.wpsActive) {
                val impact = when {
                    !sec.wpsFromIe -> 15
                    sec.wpsLocked == true -> 10
                    else -> 18
                }
                val severity = if (sec.wpsLocked == true) FindingSeverity.MEDIUM else FindingSeverity.HIGH
                findings += SecurityFinding(
                    SecurityRuleId.WPS_ACTIVE, severity, bssid, obs.ssid,
                    "WPS actif",
                    "$bssid (${obs.ssid.ifEmpty { "<hidden>" }}) expose l'IE WPS${if (sec.wpsLocked == true) " (verrouillé)" else ""}.",
                    "Désactiver complètement WPS sur le point d'accès.", impact
                )
            }

            val missingPmf = hasDetailedCaps && (
                (sec.hasRsn && !sec.mfpc && !sec.mfpr) || (policy != null && policy.requirePmf && !sec.mfpr)
                )
            if (missingPmf && sec.tier.rank >= SecurityTier.WPA2_AES.rank) {
                findings += SecurityFinding(
                    SecurityRuleId.PMF_DISABLED, FindingSeverity.LOW, bssid, obs.ssid,
                    "PMF (802.11w) désactivé",
                    "$bssid (${obs.ssid.ifEmpty { "<hidden>" }}) n'exige pas la protection des trames de gestion.",
                    "Activer PMF (802.11w) en mode Optional (WPA2) ou Required (WPA3).", 8
                )
            }

            val ox = obs.observedX
            val oy = obs.observedY
            if (hasPerimeter && ox != null && oy != null && obs.rssiDbm > leakageThresholdDbm) {
                if (!isPointInPolygon(ox, oy, perimeterPolygon)) {
                    val impact = if (obs.rssiDbm > -65) 20 else 12
                    findings += SecurityFinding(
                        SecurityRuleId.PERIMETER_LEAKAGE, FindingSeverity.MEDIUM, bssid, obs.ssid,
                        "Fuite RF hors périmètre",
                        "$bssid (${obs.ssid.ifEmpty { "<hidden>" }}) mesuré à ${obs.rssiDbm} dBm hors polygone (> ${leakageThresholdDbm.toInt()} dBm).",
                        "Réduire la puissance Tx, orienter les antennes vers l'intérieur ou augmenter la densité d'AP à faible puissance.",
                        impact
                    )
                }
            }
        }

        if (hasPerimeter && heatmapGrid != null && heatmapGrid.cols > 0 && heatmapGrid.rows > 0) {
            var leakedCells = 0
            for (r in 0 until heatmapGrid.rows) {
                val y = heatmapGrid.cellCenterY(r).toFloat()
                for (c in 0 until heatmapGrid.cols) {
                    val v = heatmapGrid.rssiFloatAt(c, r)
                    if (v.isFinite() && v > leakageThresholdDbm &&
                        !isPointInPolygon(heatmapGrid.cellCenterX(c).toFloat(), y, perimeterPolygon)
                    ) {
                        leakedCells++
                    }
                }
            }
            if (leakedCells > 0) {
                findings += SecurityFinding(
                    SecurityRuleId.PERIMETER_LEAKAGE, FindingSeverity.MEDIUM, "GRID", "*",
                    "Fuite RF sur carte prédictive/mesurée",
                    "$leakedCells cellule(s) hors périmètre dépassent ${leakageThresholdDbm.toInt()} dBm.",
                    "Ajuster la puissance EIRP ou le placement/azimut des AP périphériques.", 15
                )
            }
        }

        val perRule = HashMap<SecurityRuleId, Int>()
        for (f in findings) {
            val prev = perRule[f.ruleId] ?: 0
            perRule[f.ruleId] = (prev + f.scoreImpact).coerceAtMost(f.ruleId.ruleCap)
        }
        val riskScore = perRule.values.sum().coerceIn(0, 100)
        val sorted = findings.sortedWith(
            compareByDescending<SecurityFinding> { it.severity.rank }.thenByDescending { it.scoreImpact }
        )
        val grade = when (riskScore) {
            in 0..24 -> RiskGrade.LOW
            in 25..49 -> RiskGrade.MODERATE
            in 50..74 -> RiskGrade.HIGH
            else -> RiskGrade.CRITICAL
        }
        return SecurityAuditReport(
            riskScore = riskScore,
            riskGrade = grade,
            findings = sorted,
            remediations = sorted.map { it.remediation }.distinct(),
            auditedApCount = observations.size,
            malformedIeCount = malformedCount
        )
    }

    private fun parseSecurity(obs: AuditApObservation): ParsedSecurity {
        val caps = obs.capabilities.uppercase(Locale.ROOT)
        var hasRsn = false; var hasWpa1 = false; var usesTkip = false; var usesWep = false
        var hasSae = false; var hasOwe = false; var hasEnt = false
        var mfpc = false; var mfpr = false
        var wpsActive = caps.contains("[WPS]") || caps.contains("WPS")
        var wpsLocked: Boolean? = null; var wpsFromIe = false; var malformed = false

        for (i in obs.ies.indices) {
            val ie = obs.ies[i]; val b = ie.bytes
            when (ie.id) {
                IE_RSN -> {
                    hasRsn = true
                    if (b.size < 8) { malformed = true; continue }
                    val grpType = b[5].toInt() and 0xFF
                    if (grpType == 1 || grpType == 5) usesWep = true
                    if (grpType == 2) usesTkip = true
                    var off = 8
                    val pwCount = u16Le(b, 6)
                    if (pwCount < 0 || off + pwCount * 4 > b.size) { malformed = true; continue }
                    for (p in 0 until pwCount) {
                        val t = b[off + p * 4 + 3].toInt() and 0xFF
                        if (t == 1 || t == 5) usesWep = true
                        if (t == 2) usesTkip = true
                    }
                    off += pwCount * 4
                    if (off + 2 > b.size) continue
                    val akmCount = u16Le(b, off); off += 2
                    if (akmCount < 0 || off + akmCount * 4 > b.size) { malformed = true; continue }
                    for (a in 0 until akmCount) {
                        when (b[off + a * 4 + 3].toInt() and 0xFF) {
                            1, 3, 5, 12 -> hasEnt = true
                            8, 24 -> hasSae = true
                            18 -> hasOwe = true
                        }
                    }
                    off += akmCount * 4
                    if (off + 2 <= b.size) {
                        val rsnCaps = u16Le(b, off)
                        mfpr = (rsnCaps and 0x0040) != 0
                        mfpc = (rsnCaps and 0x0080) != 0
                    }
                }
                IE_VENDOR -> {
                    if (b.size >= 4 && (b[0].toInt() and 0xFF) == 0x00 &&
                        (b[1].toInt() and 0xFF) == 0x50 && (b[2].toInt() and 0xFF) == 0xF2
                    ) {
                        when (b[3].toInt() and 0xFF) {
                            1 -> {
                                hasWpa1 = true
                                if (b.size >= 10 && (b[9].toInt() and 0xFF) == 2) usesTkip = true
                            }
                            4 -> {
                                wpsActive = true; wpsFromIe = true
                                var off = 4
                                while (off + 4 <= b.size) {
                                    val t = u16Be(b, off); val len = u16Be(b, off + 2); off += 4
                                    if (off + len > b.size) { malformed = true; break }
                                    if (t == 0x1057 && len == 1) wpsLocked = (b[off].toInt() and 0xFF) != 0
                                    off += len
                                }
                            }
                        }
                    }
                }
            }
        }

        if (caps.contains("WEP")) usesWep = true
        if (caps.contains("TKIP")) usesTkip = true
        if (caps.contains("WPA3") || caps.contains("SAE")) hasSae = true
        if (caps.contains("OWE")) hasOwe = true
        if (caps.contains("EAP") || caps.contains("ENTERPRISE")) hasEnt = true
        if (caps.contains("MFPR")) mfpr = true
        if (caps.contains("MFPC")) mfpc = true
        if (caps.contains("WPA2") || caps.contains("RSN")) hasRsn = true
        if (Regex("\\[WPA-(?!2)").containsMatchIn(caps)) hasWpa1 = true

        val tier = when {
            usesWep -> SecurityTier.WEP
            hasSae && hasEnt -> SecurityTier.WPA3_ENTERPRISE
            hasSae && hasRsn && caps.contains("PSK") -> SecurityTier.WPA3_TRANSITION
            hasSae -> SecurityTier.WPA3_SAE
            hasOwe -> SecurityTier.OWE
            hasRsn && usesTkip -> SecurityTier.WPA2_TKIP
            hasRsn -> SecurityTier.WPA2_AES
            hasWpa1 -> SecurityTier.WPA1_TKIP
            else -> SecurityTier.OPEN
        }
        return ParsedSecurity(tier, hasRsn, hasWpa1, usesTkip, usesWep, mfpc, mfpr, wpsActive, wpsLocked, wpsFromIe, malformed)
    }

    companion object {
        private const val IE_RSN = 48
        private const val IE_VENDOR = 221

        /** Standard even-odd ray-casting point-in-polygon check. */
        fun isPointInPolygon(x: Float, y: Float, polygon: List<Point2F>): Boolean {
            if (polygon.size < 3) return false
            var inside = false
            var j = polygon.size - 1
            for (i in polygon.indices) {
                val pi = polygon[i]; val pj = polygon[j]
                val intersects = (pi.y > y) != (pj.y > y) &&
                    x < (pj.x - pi.x) * (y - pi.y) / ((pj.y - pi.y).takeIf { it != 0f } ?: 1e-6f) + pi.x
                if (intersects) inside = !inside
                j = i
            }
            return inside
        }

        private fun normalizeMac(mac: String): String = mac.trim().uppercase(Locale.ROOT).replace('-', ':')
        private fun normalizeOui(oui: String): String = normalizeMac(oui).take(8)
        private fun u16Le(b: ByteArray, o: Int): Int = (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8)
        private fun u16Be(b: ByteArray, o: Int): Int = ((b[o].toInt() and 0xFF) shl 8) or (b[o + 1].toInt() and 0xFF)
    }
}
