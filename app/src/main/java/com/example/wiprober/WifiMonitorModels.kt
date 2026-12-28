package com.example.wiprober

import com.example.wiprober.core.radio.WifiRadioCodec
import com.example.wiprober.core.radio.WifiSecurityLevel
import com.example.wiprober.mapper.engine.RfBand
import java.util.Locale

internal enum class WifiBand {
    GHZ_2_4, GHZ_5, GHZ_6, UNKNOWN;

    companion object {
        val descending = listOf(GHZ_6, GHZ_5, GHZ_2_4)
        val supported = descending.toSet()
    }
}
internal enum class WifiSecurity { OPEN, WEP, WPA_PERSONAL, WPA_ENTERPRISE, WPA2_PERSONAL,
    WPA2_ENTERPRISE, WPA3_PERSONAL, WPA3_ENTERPRISE, OWE, OWE_TRANSITION, UNKNOWN }

internal data class WifiNetworkSnapshot(
    val bssid: String,
    val ssid: String,
    val rssi: Int,
    val frequencyMhz: Int,
    val widthCode: Int,
    val center0Mhz: Int = 0,
    val center1Mhz: Int = 0,
    val standard: Int = 0,
    val capabilities: String = "",
    val seenAtMicros: Long = 0,
    val passpoint: Boolean = false,
    val responder80211mc: Boolean = false,
    val responder80211az: Boolean? = null,
    val twtResponder: Boolean? = null,
    val secureHeLtf: Boolean? = null,
    val rangingFrameProtection: Boolean? = null,
    val ssidBytes: List<Int> = emptyList(),
    val venue: String = "",
    val operator: String = "",
    val mldAddress: String? = null,
    val mloLinkId: Int? = null,
    val affiliatedLinks: List<String> = emptyList(),
    val securityTypes: List<Int> = emptyList(),
    val informationElements: List<WifiInformationElement> = emptyList(),
    val informationElementsTruncated: Boolean = false,
    val vendor: String? = null
) {
    val band get() = WifiRadioModel.band(frequencyMhz)
    val channel get() = WifiRadioModel.channel(frequencyMhz)
    val security get() = WifiRadioModel.security(capabilities)
}

internal data class WifiConnectionSnapshot(
    val ssid: String, val bssid: String, val rssi: Int, val frequencyMhz: Int,
    val standard: Int, val linkMbps: Int, val txMbps: Int, val rxMbps: Int,
    val mldAddress: String? = null
)

internal data class WifiSignalSample(val elapsedMillis: Long, val bssid: String?, val rssi: Int?)
internal data class WifiChannelSpan(val startMhz: Float, val endMhz: Float)

internal data class WifiMonitorFilter(
    val ssid: String = "", val bands: Set<WifiBand> = WifiBand.supported,
    val channel: Int? = null, val minimumRssi: Int? = null
) {
    val isActive get() = this != WifiMonitorFilter()
    fun apply(networks: List<WifiNetworkSnapshot>): List<WifiNetworkSnapshot> = networks.filter {
        it.ssid.contains(ssid.trim(), ignoreCase = true) &&
            it.band in bands &&
            (channel == null || it.channel == channel) &&
            (minimumRssi == null || it.rssi >= minimumRssi)
    }.sortedWith(compareByDescending<WifiNetworkSnapshot> { it.rssi }.thenBy { it.bssid })
}

internal sealed interface WifiTableRow {
    data class Section(val band: WifiBand, val count: Int) : WifiTableRow
    data class Network(val snapshot: WifiNetworkSnapshot, val showBand: Boolean) : WifiTableRow
}

/** Keeps the RSSI order of the filtered results within each selected band. */
internal fun wifiTableRows(networks: List<WifiNetworkSnapshot>, split: Boolean): List<WifiTableRow> {
    if (!split) return networks.map { WifiTableRow.Network(it, showBand = true) }
    val groups = networks.groupBy { it.band }
    return buildList {
        for (band in WifiBand.descending) {
            val group = groups[band] ?: continue
            add(WifiTableRow.Section(band, group.size))
            group.mapTo(this) { WifiTableRow.Network(it, showBand = false) }
        }
    }
}

/** Public ScanResult constants represented as integers to keep this boundary JVM-testable. */
internal object WifiRadioModel {
    fun normalizeBssid(value: String?): String? = WifiRadioCodec.normalizeBssid(value)

    fun band(frequency: Int): WifiBand = when (WifiRadioCodec.band(frequency)) {
        RfBand.GHZ_2_4 -> WifiBand.GHZ_2_4
        RfBand.GHZ_5 -> WifiBand.GHZ_5
        RfBand.GHZ_6 -> WifiBand.GHZ_6
        RfBand.UNKNOWN -> WifiBand.UNKNOWN
    }

    fun channel(frequency: Int): Int? = WifiRadioCodec.channel(frequency)

    fun widthMhz(code: Int): Int? = WifiRadioCodec.widthMhz(code)

    fun spans(network: WifiNetworkSnapshot): List<WifiChannelSpan> {
        if (network.band == WifiBand.UNKNOWN) return emptyList()
        val width = widthMhz(network.widthCode) ?: return emptyList()
        fun span(center: Int, mhz: Int) = WifiChannelSpan(center - mhz / 2f, center + mhz / 2f)
        if (network.widthCode == 4) {
            if (network.center0Mhz <= 0 || network.center1Mhz <= 0) return emptyList()
            return listOf(span(network.center0Mhz, 80), span(network.center1Mhz, 80))
        }
        val center = if (width == 20) network.frequencyMhz else network.center0Mhz
        return if (center > 0 && band(center) == network.band) listOf(span(center, width)) else emptyList()
    }

    fun security(capabilities: String): Set<WifiSecurity> =
        WifiRadioCodec.security(capabilities).mapTo(linkedSetOf()) { level ->
            when (level) {
                WifiSecurityLevel.OPEN -> WifiSecurity.OPEN
                WifiSecurityLevel.WEP -> WifiSecurity.WEP
                WifiSecurityLevel.WPA_PERSONAL -> WifiSecurity.WPA_PERSONAL
                WifiSecurityLevel.WPA_ENTERPRISE -> WifiSecurity.WPA_ENTERPRISE
                WifiSecurityLevel.WPA2_PERSONAL -> WifiSecurity.WPA2_PERSONAL
                WifiSecurityLevel.WPA2_ENTERPRISE -> WifiSecurity.WPA2_ENTERPRISE
                WifiSecurityLevel.WPA3_PERSONAL -> WifiSecurity.WPA3_PERSONAL
                WifiSecurityLevel.WPA3_ENTERPRISE -> WifiSecurity.WPA3_ENTERPRISE
                WifiSecurityLevel.OWE -> WifiSecurity.OWE
                WifiSecurityLevel.OWE_TRANSITION -> WifiSecurity.OWE_TRANSITION
                WifiSecurityLevel.UNKNOWN -> WifiSecurity.UNKNOWN
            }
        }
}

/** Monotonic deadline survives pause/resume and rotation without a burst of requests. */
internal object WifiMonitorCadence {
    const val INTERVAL_MILLIS = 4_000L
    fun nextDeadline(startedAt: Long, finishedAt: Long, failed: Boolean): Long =
        maxOf(startedAt + INTERVAL_MILLIS, finishedAt + if (failed) 10_000L else 1_000L)
}
