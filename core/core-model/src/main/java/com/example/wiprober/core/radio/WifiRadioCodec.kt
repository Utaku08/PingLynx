package com.example.wiprober.core.radio

import com.example.wiprober.mapper.engine.RfBand
import java.util.Locale

/** Pure-JVM Wi-Fi security classification shared across radio, analyzer, and export modules. */
enum class WifiSecurityLevel {
    OPEN,
    WEP,
    WPA_PERSONAL,
    WPA_ENTERPRISE,
    WPA2_PERSONAL,
    WPA2_ENTERPRISE,
    WPA3_PERSONAL,
    WPA3_ENTERPRISE,
    OWE,
    OWE_TRANSITION,
    UNKNOWN
}

/**
 * Pure-JVM Wi-Fi frequency/channel/BSSID/security codec (zero Android SDK imports).
 * Replaces duplicated channel/band/BSSID/security math across legacy readers.
 */
object WifiRadioCodec {
    private val BSSID_REGEX = Regex("[0-9a-fA-F]{2}(:[0-9a-fA-F]{2}){5}")
    private val CAP_TAG_REGEX = Regex("\\[([^]]+)]")

    fun normalizeBssid(value: String?): String? = value?.takeIf {
        it.matches(BSSID_REGEX) &&
            it != "00:00:00:00:00:00" &&
            it != "02:00:00:00:00:00"
    }?.uppercase(Locale.ROOT)

    fun band(frequencyMhz: Int): RfBand = when (frequencyMhz) {
        in 2400..2500 -> RfBand.GHZ_2_4
        in 4900..5895 -> RfBand.GHZ_5
        in 5925..7125 -> RfBand.GHZ_6
        else -> RfBand.UNKNOWN
    }

    fun channel(frequencyMhz: Int): Int? = when {
        frequencyMhz == 2484 -> 14
        frequencyMhz in 2412..2472 && (frequencyMhz - 2407) % 5 == 0 -> (frequencyMhz - 2407) / 5
        frequencyMhz in 4910..4980 && frequencyMhz % 5 == 0 -> (frequencyMhz - 4000) / 5
        frequencyMhz in 5005..5895 && frequencyMhz % 5 == 0 -> (frequencyMhz - 5000) / 5
        frequencyMhz == 5935 -> 2
        frequencyMhz in 5955..7115 && (frequencyMhz - 5950) % 5 == 0 -> (frequencyMhz - 5950) / 5
        else -> null
    }

    fun widthMhz(code: Int): Int? = when (code) {
        0 -> 20
        1 -> 40
        2 -> 80
        3 -> 160
        4 -> 160
        5 -> 320
        else -> null
    }

    fun security(capabilities: String): Set<WifiSecurityLevel> {
        val caps = capabilities.uppercase(Locale.ROOT)
        val result = linkedSetOf<WifiSecurityLevel>()
        val tags = CAP_TAG_REGEX.findAll(caps).map { it.groupValues[1] }.toList()
        // EAP/SHA256 alone is not WPA3. Match Android's PMF/cipher conditions.
        val enterprisePmfCapable = "RSN" in caps && "EAP/SHA256" in caps &&
            "WEP" !in caps && "TKIP" !in caps && "MFPC" in tags
        val enterpriseWpa3Only = enterprisePmfCapable && "EAP/SHA1" !in caps && "MFPR" in tags
        val enterpriseTransition = enterprisePmfCapable && "EAP/SHA1" in caps && "MFPR" !in tags
        for (tag in tags) {
            val wpaOrRsn = tag.startsWith("WPA-") || tag.startsWith("WPA2-") ||
                tag.startsWith("WPA3-") || tag.startsWith("RSN-")
            if ("WEP" in tag) result += WifiSecurityLevel.WEP
            if ("OWE_TRANSITION" in tag) result += WifiSecurityLevel.OWE_TRANSITION
            else if ("OWE" in tag) result += WifiSecurityLevel.OWE
            if ("SAE" in tag) result += WifiSecurityLevel.WPA3_PERSONAL
            if (wpaOrRsn && "PSK" in tag) {
                result += if (tag.startsWith("WPA-")) WifiSecurityLevel.WPA_PERSONAL
                else WifiSecurityLevel.WPA2_PERSONAL
            }
            if (wpaOrRsn && ("EAP" in tag || "SUITE_B" in tag)) {
                result += when {
                    tag.startsWith("WPA-") -> WifiSecurityLevel.WPA_ENTERPRISE
                    "SUITE_B" in tag || tag.startsWith("WPA3-") || enterpriseWpa3Only ->
                        WifiSecurityLevel.WPA3_ENTERPRISE
                    else -> WifiSecurityLevel.WPA2_ENTERPRISE
                }
            }
        }
        if (enterpriseTransition) result += WifiSecurityLevel.WPA3_ENTERPRISE
        if (result.isEmpty()) {
            result += if (tags.isNotEmpty() && tags.all { it == "ESS" || it == "IBSS" || it == "WPS" }) {
                WifiSecurityLevel.OPEN
            } else {
                WifiSecurityLevel.UNKNOWN
            }
        }
        return result
    }
}
