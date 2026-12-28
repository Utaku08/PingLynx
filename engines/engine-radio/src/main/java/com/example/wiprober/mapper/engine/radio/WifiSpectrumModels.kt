package com.example.wiprober.mapper.engine.radio

import com.example.wiprober.engine.roaming.RoamingCapabilities
import com.example.wiprober.mapper.engine.MapperSettings
import com.example.wiprober.mapper.engine.RadioFallbackReason
import com.example.wiprober.mapper.engine.RfBand
import kotlin.math.abs
import kotlin.math.roundToInt

/** Wi-Fi PHY generation label mapped from Android `wifiStandard` (`11BE = 8`). */
enum class WifiGeneration(val label: String) {
    LEGACY("Legacy"), WIFI_4("Wi-Fi 4"), WIFI_5("Wi-Fi 5"),
    WIFI_6("Wi-Fi 6"), WIFI_6E("Wi-Fi 6E"), WIFI_7("Wi-Fi 7"), UNKNOWN("Unknown")
}

/** Rolling gateway ICMP echo RTT, jitter, and packet-loss statistics. */
data class GatewayProbeStats(
    val rttMs: Double? = null, val jitterMs: Double? = null,
    val packetLossPct: Float = 0f, val sampleCount: Int = 0, val reachable: Boolean = false
)

/** Active associated Wi-Fi link snapshot including L3 addressing and gateway telemetry. */
data class ActiveWifiLink(
    val ssid: String, val bssid: String?, val vendor: String?, val rssiDbm: Int,
    val frequencyMhz: Int, val band: RfBand, val channel: Int?, val channelWidthMhz: Int?,
    val generation: WifiGeneration, val linkSpeedMbps: Int, val txLinkSpeedMbps: Int,
    val rxLinkSpeedMbps: Int, val localIp: String?, val subnetMask: String?,
    val prefixLength: Int?, val gatewayIp: String?, val dnsServers: List<String>,
    val gatewayProbe: GatewayProbeStats
)

/** Normalized neighboring or serving AP observation enriched with offline OUI vendor & 802.11r/k/v. */
data class ScannedAp(
    val bssid: String, val ssid: String, val vendor: String?, val rssiDbm: Int,
    val frequencyMhz: Int, val band: RfBand, val channel: Int?, val channelWidthMhz: Int,
    val centerFreqMhz: Int, val generation: WifiGeneration, val security: String,
    val isConnected: Boolean, val seenAtMicros: Long,
    val roamingCaps: RoamingCapabilities = RoamingCapabilities()
)

/** Spectral span curve used for 2.4 / 5 / 6 GHz channel-overlap rendering. */
data class ChannelOverlapCurve(
    val bssid: String, val ssid: String, val band: RfBand, val centerFreqMhz: Int,
    val widthMhz: Int, val rssiDbm: Int, val startFreqMhz: Float, val endFreqMhz: Float
)

/** Per-channel congestion score (`0..100`) and interference counts. */
data class ChannelCongestion(
    val band: RfBand, val channel: Int, val centerFreqMhz: Int, val isDfs: Boolean,
    val coChannelCount: Int, val overlappingCount: Int, val congestionScore: Int
)

/** Recommended cleanest channel per band (1/6/11 for 2.4 GHz; non-DFS/DFS for 5 GHz). */
data class BestChannelRecommendation(
    val band: RfBand, val recommendedChannel: Int, val congestionScore: Int,
    val bestNonDfsChannel: Int? = null, val bestDfsChannel: Int? = null
)

/** Sticky-client alert raised when a stronger same-SSID AP persists past `roamHoldSec`. */
data class StickyClientAlert(
    val currentBssid: String, val currentSsid: String, val currentRssiDbm: Int,
    val betterBssid: String, val betterRssiDbm: Int, val gainDbm: Int,
    val betterChannel: Int?, val betterBand: RfBand, val heldDurationMs: Long
)

/** Complete real-time Wi-Fi link & multi-BSSID spectrum snapshot. */
data class WifiSpectrumSnapshot(
    val timestampMs: Long, val wifiEnabled: Boolean, val hasPermission: Boolean,
    val fallbackReasons: Set<RadioFallbackReason>, val activeLink: ActiveWifiLink?,
    val accessPoints: List<ScannedAp>, val overlapCurves: List<ChannelOverlapCurve>,
    val channelCongestion: Map<RfBand, List<ChannelCongestion>>,
    val recommendations: Map<RfBand, BestChannelRecommendation>,
    val stickyClientAlert: StickyClientAlert?
)

/** Pure JVM spectrum analyzer (overlap curves, congestion scores, best-channel selection). */
object WifiSpectrumAnalyzer {
    private val NON_OVERLAP_24 = intArrayOf(1, 6, 11)
    private val CHANNELS_24 = (1..13).toList()
    private val CHANNELS_5_NON_DFS = listOf(36, 40, 44, 48, 149, 153, 157, 161, 165)
    private val CHANNELS_5_DFS = listOf(52, 56, 60, 64, 100, 104, 108, 112, 116, 120, 124, 128, 132, 136, 140, 144)
    private val DFS_5_SET = CHANNELS_5_DFS.toSet()
    private val CHANNELS_5 = (CHANNELS_5_NON_DFS + CHANNELS_5_DFS).sorted()
    private val CHANNELS_6_PSC = listOf(5, 21, 37, 53, 69, 85, 101, 117, 133, 149, 165, 181, 197, 213, 229)

    fun generationFrom(wifiStandard: Int, band: RfBand): WifiGeneration = when (wifiStandard) {
        1 -> WifiGeneration.LEGACY
        4 -> WifiGeneration.WIFI_4
        5 -> WifiGeneration.WIFI_5
        6 -> if (band == RfBand.GHZ_6) WifiGeneration.WIFI_6E else WifiGeneration.WIFI_6
        8 -> WifiGeneration.WIFI_7
        else -> WifiGeneration.UNKNOWN
    }

    fun ipv4PrefixToMask(prefixLength: Int): String {
        val c = prefixLength.coerceIn(0, 32)
        val m = if (c == 0) 0L else (0xFFFFFFFFL shl (32 - c)) and 0xFFFFFFFFL
        return "${(m ushr 24) and 0xFF}.${(m ushr 16) and 0xFF}.${(m ushr 8) and 0xFF}.${m and 0xFF}"
    }

    fun filterAps(raw: List<ScannedAp>, s: MapperSettings): List<ScannedAp> {
        val ssidQ = s.ssidFilter.trim()
        val bssidQ = s.bssidFilter.trim().uppercase()
        return raw.filter { ap ->
            ap.band in s.enabledBands && ap.rssiDbm >= s.minRssiDbm &&
                (ssidQ.isEmpty() || ap.ssid.contains(ssidQ, ignoreCase = true)) &&
                (bssidQ.isEmpty() || ap.bssid.contains(bssidQ))
        }.sortedWith(compareByDescending<ScannedAp> { it.rssiDbm }.thenBy { it.bssid })
    }

    fun buildOverlapCurves(aps: List<ScannedAp>): List<ChannelOverlapCurve> = aps.map { ap ->
        val half = ap.channelWidthMhz / 2f
        ChannelOverlapCurve(
            ap.bssid, ap.ssid, ap.band, ap.centerFreqMhz, ap.channelWidthMhz,
            ap.rssiDbm, ap.centerFreqMhz - half, ap.centerFreqMhz + half
        )
    }

    fun computeCongestionAndRecommendations(
        aps: List<ScannedAp>, enabledBands: Set<RfBand>
    ): Pair<Map<RfBand, List<ChannelCongestion>>, Map<RfBand, BestChannelRecommendation>> {
        val byBand = aps.groupBy { it.band }
        val congestion = LinkedHashMap<RfBand, List<ChannelCongestion>>()
        val recs = LinkedHashMap<RfBand, BestChannelRecommendation>()
        for (band in listOf(RfBand.GHZ_2_4, RfBand.GHZ_5, RfBand.GHZ_6)) {
            if (band !in enabledBands) continue
            val bandAps = byBand[band].orEmpty()
            val cands = when (band) {
                RfBand.GHZ_2_4 -> CHANNELS_24
                RfBand.GHZ_5 -> CHANNELS_5
                RfBand.GHZ_6 -> CHANNELS_6_PSC
                RfBand.UNKNOWN -> emptyList()
            }
            val list = cands.map { scoreChannel(band, it, bandAps) }
            congestion[band] = list
            val best = when (band) {
                RfBand.GHZ_2_4 -> list.filter { it.channel in NON_OVERLAP_24 }.minByOrNull { it.congestionScore }
                    ?.let { BestChannelRecommendation(band, it.channel, it.congestionScore) }
                RfBand.GHZ_5 -> {
                    val nd = list.filter { !it.isDfs }.minByOrNull { it.congestionScore }
                    val dfs = list.filter { it.isDfs }.minByOrNull { it.congestionScore }
                    listOfNotNull(nd, dfs).minByOrNull { it.congestionScore }
                        ?.let { BestChannelRecommendation(band, it.channel, it.congestionScore, nd?.channel, dfs?.channel) }
                }
                else -> list.minByOrNull { it.congestionScore }?.let { BestChannelRecommendation(band, it.channel, it.congestionScore) }
            }
            if (best != null) recs[band] = best
        }
        return congestion to recs
    }

    private fun scoreChannel(band: RfBand, ch: Int, bandAps: List<ScannedAp>): ChannelCongestion {
        val center = when (band) {
            RfBand.GHZ_2_4 -> if (ch == 14) 2484 else 2407 + ch * 5
            RfBand.GHZ_5 -> 5000 + ch * 5
            RfBand.GHZ_6 -> if (ch == 2) 5935 else 5950 + ch * 5
            RfBand.UNKNOWN -> 0
        }
        var co = 0
        var ov = 0
        var w = 0f
        for (ap in bandAps) {
            val half = (20 + ap.channelWidthMhz) / 2f
            val f = ((half - abs(center - ap.centerFreqMhz)) / half).coerceIn(0f, 1f)
            if (f <= 0f) continue
            if (ap.channel == ch) co++ else ov++
            w += f * (((ap.rssiDbm + 100).coerceIn(0, 70)) / 70f) * 28f
        }
        return ChannelCongestion(band, ch, center, band == RfBand.GHZ_5 && ch in DFS_5_SET, co, ov, w.roundToInt().coerceIn(0, 100))
    }
}
