package com.example.wiprober.engine.tools

import com.example.wiprober.engine.predictive.ApCatalog
import com.example.wiprober.engine.predictive.ApProfile
import com.example.wiprober.engine.predictive.PlacedAp
import com.example.wiprober.engine.predictive.PoeStandard
import kotlin.math.ceil
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToLong
import kotlin.math.sqrt

// ── RF Link Budget Calculator (dBm<->mW, FSPL, 1st Fresnel Zone) ───────────

data class RfLinkBudgetInput(
    val txPowerDbm: Double, val txAntennaGainDbi: Double = 0.0, val txCableLossDb: Double = 0.0,
    val rxAntennaGainDbi: Double = 0.0, val rxCableLossDb: Double = 0.0, val rxSensitivityDbm: Double = -75.0,
    val distanceMeters: Double, val frequencyMhz: Double, val extraLossDb: Double = 0.0
)

data class RfLinkBudgetResult(
    val eirpDbm: Double, val eirpMw: Double, val fsplDb: Double, val totalPathLossDb: Double,
    val receivedRssiDbm: Double, val receivedPowerMw: Double, val fadeMarginDb: Double,
    val linkViable: Boolean, val fresnel1MidpointMeters: Double, val fresnel60PctClearanceMeters: Double
)

object RfLinkBudgetCalculator {
    private const val SPEED_OF_LIGHT_MPS = 299_792_458.0

    fun dbmToMw(dbm: Double): Double { require(dbm.isFinite()) { "dbm must be finite" }; return 10.0.pow(dbm / 10.0) }
    fun mwToDbm(mw: Double): Double { require(mw.isFinite() && mw > 0.0) { "mw must be finite and > 0" }; return 10.0 * log10(mw) }
    fun fsplDb(distanceMeters: Double, frequencyMhz: Double): Double {
        require(distanceMeters.isFinite() && distanceMeters > 0.0 && frequencyMhz.isFinite() && frequencyMhz > 0.0) { "distanceMeters and frequencyMhz must be > 0" }
        return 20.0 * log10((4.0 * Math.PI * distanceMeters * frequencyMhz * 1_000_000.0) / SPEED_OF_LIGHT_MPS)
    }
    fun fresnelZone1RadiusMeters(d1Meters: Double, d2Meters: Double, frequencyMhz: Double): Double {
        require(d1Meters.isFinite() && d1Meters >= 0.0 && d2Meters.isFinite() && d2Meters >= 0.0 && (d1Meters + d2Meters) > 0.0) { "Invalid Fresnel distances" }
        require(frequencyMhz.isFinite() && frequencyMhz > 0.0) { "frequencyMhz must be > 0" }
        return sqrt(((SPEED_OF_LIGHT_MPS / (frequencyMhz * 1_000_000.0)) * d1Meters * d2Meters) / (d1Meters + d2Meters))
    }
    fun fresnelZone1MidpointMeters(totalDistanceMeters: Double, frequencyMhz: Double): Double {
        require(totalDistanceMeters.isFinite() && totalDistanceMeters > 0.0) { "totalDistanceMeters must be > 0" }
        val half = totalDistanceMeters / 2.0
        return fresnelZone1RadiusMeters(half, half, frequencyMhz)
    }
    fun computeLinkBudget(input: RfLinkBudgetInput): RfLinkBudgetResult {
        val eirpDbm = input.txPowerDbm + input.txAntennaGainDbi - input.txCableLossDb
        val fspl = fsplDb(input.distanceMeters, input.frequencyMhz)
        val totalLoss = fspl + input.extraLossDb
        val rxDbm = eirpDbm - totalLoss + input.rxAntennaGainDbi - input.rxCableLossDb
        val margin = rxDbm - input.rxSensitivityDbm
        val f1 = fresnelZone1MidpointMeters(input.distanceMeters, input.frequencyMhz)
        return RfLinkBudgetResult(eirpDbm, dbmToMw(eirpDbm), fspl, totalLoss, rxDbm, dbmToMw(rxDbm), margin, margin >= 0.0, f1, f1 * 0.6)
    }
    fun round1(v: Double): Double = (v * 10.0).roundToLong() / 10.0
}

// ── Wi-Fi QR Encoder / Parser (ZXing WIFI: schema) ─────────────────────────

enum class WifiQrAuthType(val token: String) { WPA("WPA"), SAE("SAE"), WEP("WEP"), NOPASS("nopass") }

data class WifiQrConfig(
    val ssid: String, val authType: WifiQrAuthType = WifiQrAuthType.WPA,
    val password: String = "", val hidden: Boolean = false
) {
    override fun toString(): String = "WifiQrConfig(ssid='$ssid', authType=$authType, password=***, hidden=$hidden)"
}

object WifiQrCodec {
    fun encode(config: WifiQrConfig): String {
        require(config.ssid.isNotBlank()) { "SSID must not be blank" }
        require(config.ssid.toByteArray(Charsets.UTF_8).size <= 32) { "SSID exceeds 32 UTF-8 bytes" }
        require(!hasControlChars(config.ssid) && !hasControlChars(config.password)) { "Control chars not allowed" }
        if (config.authType != WifiQrAuthType.NOPASS) require(config.password.isNotEmpty()) { "Password required for ${config.authType}" }
        return buildString {
            append("WIFI:T:").append(config.authType.token).append(";S:").append(escape(config.ssid)).append(';')
            if (config.authType != WifiQrAuthType.NOPASS) append("P:").append(escape(config.password)).append(';')
            if (config.hidden) append("H:true;")
            append(';')
        }
    }

    fun parse(payload: String): WifiQrConfig? {
        val trimmed = payload.trim()
        if (!trimmed.startsWith("WIFI:", ignoreCase = true)) return null
        val body = trimmed.substring(5).removeSuffix(";;").removeSuffix(";")
        if (body.isEmpty()) return null
        val fields = LinkedHashMap<String, String>(); val token = StringBuilder(); var escaped = false
        for (ch in body) {
            if (escaped) { token.append('\\').append(ch); escaped = false }
            else when (ch) {
                '\\' -> escaped = true
                ';' -> { putField(fields, token.toString()); token.setLength(0) }
                else -> token.append(ch)
            }
        }
        if (escaped) return null
        if (token.isNotEmpty()) putField(fields, token.toString())
        val ssid = fields["S"] ?: return null
        if (ssid.isBlank() || hasControlChars(ssid)) return null
        val auth = when (fields["T"]?.uppercase()) {
            null, "", "NOPASS" -> WifiQrAuthType.NOPASS
            "WPA", "WPA2", "WPA/WPA2" -> WifiQrAuthType.WPA
            "SAE", "WPA3" -> WifiQrAuthType.SAE
            "WEP" -> WifiQrAuthType.WEP
            else -> return null
        }
        val password = fields["P"].orEmpty()
        if (hasControlChars(password) || (auth != WifiQrAuthType.NOPASS && password.isEmpty())) return null
        return WifiQrConfig(ssid, auth, password, fields["H"]?.equals("true", ignoreCase = true) == true)
    }

    private fun putField(map: MutableMap<String, String>, raw: String) {
        var esc = false; var sep = -1
        for (i in raw.indices) {
            if (esc) { esc = false; continue }
            if (raw[i] == '\\') esc = true else if (raw[i] == ':') { sep = i; break }
        }
        if (sep > 0) map[raw.substring(0, sep).uppercase()] = unescape(raw.substring(sep + 1))
    }

    private fun escape(raw: String): String = buildString(raw.length + 4) {
        for (ch in raw) { if (ch == '\\' || ch == ';' || ch == ',' || ch == '"' || ch == ':') append('\\'); append(ch) }
    }

    private fun unescape(raw: String): String = buildString(raw.length) {
        var esc = false
        for (ch in raw) { if (esc) { append(ch); esc = false } else if (ch == '\\') esc = true else append(ch) }
        if (esc) append('\\')
    }

    private fun hasControlChars(s: String): Boolean = s.any { it.code < 0x20 || it.code == 0x7F }
}
