package com.example.wiprober.mapper.engine.radio

import android.Manifest
import android.annotation.SuppressLint
import android.content.*
import android.content.pm.PackageManager
import android.net.*
import android.net.wifi.*
import android.os.Build
import android.os.SystemClock
import android.system.*
import androidx.core.content.ContextCompat
import com.example.wiprober.WifiBand
import com.example.wiprober.WifiRadioModel
import com.example.wiprober.core.dispatchers.*
import com.example.wiprober.core.oui.OuiLookupRepository
import com.example.wiprober.mapper.engine.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.*
import java.net.*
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

/** Normalized neighboring or serving AP observation enriched with offline OUI vendor. */
data class ScannedAp(
    val bssid: String, val ssid: String, val vendor: String?, val rssiDbm: Int,
    val frequencyMhz: Int, val band: RfBand, val channel: Int?, val channelWidthMhz: Int,
    val centerFreqMhz: Int, val generation: WifiGeneration, val security: String,
    val isConnected: Boolean, val seenAtMicros: Long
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
        1 -> WifiGeneration.LEGACY; 4 -> WifiGeneration.WIFI_4; 5 -> WifiGeneration.WIFI_5
        6 -> if (band == RfBand.GHZ_6) WifiGeneration.WIFI_6E else WifiGeneration.WIFI_6
        8 -> WifiGeneration.WIFI_7; else -> WifiGeneration.UNKNOWN
    }

    fun ipv4PrefixToMask(prefixLength: Int): String {
        val c = prefixLength.coerceIn(0, 32)
        val m = if (c == 0) 0L else (0xFFFFFFFFL shl (32 - c)) and 0xFFFFFFFFL
        return "${(m ushr 24) and 0xFF}.${(m ushr 16) and 0xFF}.${(m ushr 8) and 0xFF}.${m and 0xFF}"
    }

    fun filterAps(raw: List<ScannedAp>, s: MapperSettings): List<ScannedAp> {
        val ssidQ = s.ssidFilter.trim(); val bssidQ = s.bssidFilter.trim().uppercase()
        return raw.filter { ap ->
            ap.band in s.enabledBands && ap.rssiDbm >= s.minRssiDbm &&
                (ssidQ.isEmpty() || ap.ssid.contains(ssidQ, ignoreCase = true)) &&
                (bssidQ.isEmpty() || ap.bssid.contains(bssidQ))
        }.sortedWith(compareByDescending<ScannedAp> { it.rssiDbm }.thenBy { it.bssid })
    }

    fun buildOverlapCurves(aps: List<ScannedAp>): List<ChannelOverlapCurve> = aps.map { ap ->
        val half = ap.channelWidthMhz / 2f
        ChannelOverlapCurve(ap.bssid, ap.ssid, ap.band, ap.centerFreqMhz, ap.channelWidthMhz, ap.rssiDbm, ap.centerFreqMhz - half, ap.centerFreqMhz + half)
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
                RfBand.GHZ_2_4 -> CHANNELS_24; RfBand.GHZ_5 -> CHANNELS_5
                RfBand.GHZ_6 -> CHANNELS_6_PSC; RfBand.UNKNOWN -> emptyList()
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
            RfBand.GHZ_6 -> if (ch == 2) 5935 else 5950 + ch * 5; RfBand.UNKNOWN -> 0
        }
        var co = 0; var ov = 0; var w = 0f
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

/** Real-time Wi-Fi link & spectrum engine wrapped in [callbackFlow] with [awaitClose] cleanup. */
class WifiStatusAndSpectrumEngine(
    context: Context,
    private val ouiRepo: OuiLookupRepository = OuiLookupRepository.getInstance(context),
    private val dispatchers: DispatcherProvider = DefaultDispatcherProvider
) {
    private val appContext = context.applicationContext
    private val wifiManager: WifiManager? = appContext.getSystemService(WifiManager::class.java)
    private val cm: ConnectivityManager? = appContext.getSystemService(ConnectivityManager::class.java)
    @Volatile private var activeNetwork: Network? = null
    @Volatile private var activeLinkProps: LinkProperties? = null
    @Volatile private var callbackWifiInfo: WifiInfo? = null
    private val probeHistory = ArrayDeque<Double?>(PROBE_WINDOW)
    private var stickyCandidateBssid: String? = null
    private var stickySinceMs: Long = 0L
    private var pingSeq: Int = 0

    fun observe(settingsFlow: StateFlow<MapperSettings>): Flow<WifiSpectrumSnapshot> = callbackFlow {
        val netCb = createNetworkCallback()
        val rx = object : BroadcastReceiver() { override fun onReceive(context: Context, intent: Intent) = Unit }
        val req = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build()
        var netOk = false; var rxOk = false
        try {
            cm?.let { netOk = runCatching { it.registerNetworkCallback(req, netCb); true }.getOrDefault(false) }
            val filter = IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION).apply { addAction(WifiManager.WIFI_STATE_CHANGED_ACTION) }
            rxOk = runCatching { ContextCompat.registerReceiver(appContext, rx, filter, ContextCompat.RECEIVER_EXPORTED); true }.getOrDefault(false)
            val loop = launch(dispatchers.io) {
                while (isActive) { val s = settingsFlow.value.sanitized(); trySend(captureOnce(s)); delay(s.scanIntervalMs) }
            }
            awaitClose { loop.cancel(); if (rxOk) runCatching { appContext.unregisterReceiver(rx) }; if (netOk) runCatching { cm?.unregisterNetworkCallback(netCb) } }
        } catch (t: Throwable) {
            if (rxOk) runCatching { appContext.unregisterReceiver(rx) }; if (netOk) runCatching { cm?.unregisterNetworkCallback(netCb) }; close(t)
        }
    }

    suspend fun captureOnce(settings: MapperSettings): WifiSpectrumSnapshot = withContext(dispatchers.io) {
        val s = settings.sanitized(); val nowMs = System.currentTimeMillis()
        val mgr = wifiManager ?: return@withContext emptySnapshot(nowMs, false, false, RadioFallbackReason.WIFI_UNAVAILABLE)
        val hasPerm = ContextCompat.checkSelfPermission(appContext, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val enabled = runCatching { mgr.isWifiEnabled }.getOrDefault(false)
        if (!hasPerm) return@withContext emptySnapshot(nowMs, enabled, false, RadioFallbackReason.MISSING_LOCATION_PERMISSION)
        if (!enabled) return@withContext emptySnapshot(nowMs, false, true, RadioFallbackReason.WIFI_DISABLED)
        val info = resolveWifiInfo(mgr); val props = activeLinkProps
        val gw = props?.routes?.firstOrNull { it.isDefaultRoute && it.hasGateway() }?.gateway
        val probe = if (activeNetwork != null && gw != null) probeGateway(activeNetwork, gw, props?.interfaceName) else GatewayProbeStats()
        val link = buildActiveLink(info, props, gw, probe, s)
        val filtered = WifiSpectrumAnalyzer.filterAps(readScanResults(mgr, link?.bssid, s), s)
        val (cong, recs) = WifiSpectrumAnalyzer.computeCongestionAndRecommendations(filtered, s.enabledBands)
        WifiSpectrumSnapshot(nowMs, true, true, emptySet(), link, filtered, WifiSpectrumAnalyzer.buildOverlapCurves(filtered),
            cong, recs, evaluateSticky(link, filtered, s, SystemClock.elapsedRealtime()))
    }

    private fun createNetworkCallback(): ConnectivityManager.NetworkCallback = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        object : ConnectivityManager.NetworkCallback(FLAG_INCLUDE_LOCATION_INFO) {
            override fun onAvailable(n: Network) { activeNetwork = n }
            override fun onLost(n: Network) { if (activeNetwork == n) { activeNetwork = null; activeLinkProps = null; callbackWifiInfo = null; probeHistory.clear() } }
            override fun onCapabilitiesChanged(n: Network, c: NetworkCapabilities) {
                if (activeNetwork == null || activeNetwork == n) { activeNetwork = n; callbackWifiInfo = c.transportInfo as? WifiInfo }
            }
            override fun onLinkPropertiesChanged(n: Network, lp: LinkProperties) {
                if (activeNetwork == null || activeNetwork == n) { activeNetwork = n; activeLinkProps = lp }
            }
        }
    } else {
        object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(n: Network) { activeNetwork = n }
            override fun onLost(n: Network) { if (activeNetwork == n) { activeNetwork = null; activeLinkProps = null; probeHistory.clear() } }
            override fun onLinkPropertiesChanged(n: Network, lp: LinkProperties) {
                if (activeNetwork == null || activeNetwork == n) { activeNetwork = n; activeLinkProps = lp }
            }
        }
    }

    @SuppressLint("MissingPermission") @Suppress("DEPRECATION")
    private fun resolveWifiInfo(mgr: WifiManager): WifiInfo? = callbackWifiInfo ?: runCatching { mgr.connectionInfo }.getOrNull()

    private fun buildActiveLink(info: WifiInfo?, props: LinkProperties?, gw: InetAddress?, probe: GatewayProbeStats, s: MapperSettings): ActiveWifiLink? {
        if (info == null || info.supplicantState != SupplicantState.COMPLETED || info.frequency <= 0) return null
        val bssid = WifiRadioModel.normalizeBssid(info.bssid)
        val band = WifiRadioModel.band(info.frequency).toRfBand()
        val ssid = info.ssid.orEmpty().removeSurrounding("\"").takeUnless { it == "<unknown ssid>" }.orEmpty()
        val v4 = props?.linkAddresses?.firstOrNull { it.address is Inet4Address }
        val prefix = v4?.prefixLength
        val tx = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) info.txLinkSpeedMbps else info.linkSpeed
        val rx = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) info.rxLinkSpeedMbps else info.linkSpeed
        return ActiveWifiLink(
            ssid, bssid, ouiRepo.lookupVendor(bssid, s.resolveOuiVendors), info.rssi, info.frequency, band,
            WifiRadioModel.channel(info.frequency), null, WifiSpectrumAnalyzer.generationFrom(info.wifiStandard, band),
            info.linkSpeed, tx, rx, v4?.address?.hostAddress ?: props?.linkAddresses?.firstOrNull()?.address?.hostAddress,
            prefix?.let(WifiSpectrumAnalyzer::ipv4PrefixToMask), prefix, gw?.hostAddress,
            props?.dnsServers?.mapNotNull { it.hostAddress }.orEmpty(), probe
        )
    }

    @SuppressLint("MissingPermission") @Suppress("DEPRECATION")
    private fun readScanResults(mgr: WifiManager, connectedBssid: String?, s: MapperSettings): List<ScannedAp> =
        runCatching { mgr.scanResults.orEmpty() }.getOrDefault(emptyList()).mapNotNull { r: ScanResult ->
            val bssid = WifiRadioModel.normalizeBssid(r.BSSID) ?: return@mapNotNull null
            val band = WifiRadioModel.band(r.frequency).toRfBand()
            val width = WifiRadioModel.widthMhz(r.channelWidth) ?: 20
            val center = if (width > 20 && r.centerFreq0 > 0) r.centerFreq0 else r.frequency
            ScannedAp(bssid, r.SSID.orEmpty(), ouiRepo.lookupVendor(bssid, s.resolveOuiVendors), r.level, r.frequency, band,
                WifiRadioModel.channel(r.frequency), width, center, WifiSpectrumAnalyzer.generationFrom(r.wifiStandard, band),
                WifiRadioModel.security(r.capabilities.orEmpty()).firstOrNull()?.name ?: "UNKNOWN", bssid == connectedBssid, r.timestamp)
        }

    private fun probeGateway(net: Network?, gw: InetAddress, ifaceName: String?): GatewayProbeStats {
        val network = net ?: return GatewayProbeStats()
        val sample = echoOnce(network, gw, ifaceName, ++pingSeq)
        synchronized(probeHistory) {
            if (probeHistory.size >= PROBE_WINDOW) probeHistory.removeFirst()
            probeHistory.addLast(sample)
            val valid = probeHistory.filterNotNull()
            val loss = ((probeHistory.size - valid.size) * 100f) / probeHistory.size.coerceAtLeast(1)
            val jitter = if (valid.size >= 2) valid.zipWithNext { a, b -> abs(b - a) }.average() else null
            return GatewayProbeStats(valid.average().takeIf { !it.isNaN() }, jitter, loss, probeHistory.size, sample != null)
        }
    }

    private fun echoOnce(network: Network, gw: InetAddress, ifaceName: String?, seq: Int): Double? = runCatching {
        val ipv4 = gw is Inet4Address
        val fd = Os.socket(if (ipv4) OsConstants.AF_INET else OsConstants.AF_INET6, OsConstants.SOCK_DGRAM,
            if (ipv4) OsConstants.IPPROTO_ICMP else OsConstants.IPPROTO_ICMPV6)
        try {
            network.bindSocket(fd)
            val peer = if (gw is Inet6Address && gw.isLinkLocalAddress && gw.scopeId == 0) {
                Inet6Address.getByAddress(null, gw.address, ifaceName?.let(NetworkInterface::getByName) ?: return null)
            } else gw
            Os.connect(fd, peer, 0)
            val tv = StructTimeval.fromMillis(250)
            Os.setsockoptTimeval(fd, OsConstants.SOL_SOCKET, OsConstants.SO_RCVTIMEO, tv)
            Os.setsockoptTimeval(fd, OsConstants.SOL_SOCKET, OsConstants.SO_SNDTIMEO, tv)
            val pkt = ByteArray(8).apply { this[0] = (if (ipv4) OsConstants.ICMP_ECHO else OsConstants.ICMP6_ECHO_REQUEST).toByte(); this[6] = (seq ushr 8).toByte(); this[7] = seq.toByte() }
            val t0 = SystemClock.elapsedRealtimeNanos()
            Os.write(fd, pkt, 0, pkt.size)
            val reply = ByteArray(64)
            val n = Os.read(fd, reply, 0, reply.size)
            val expect = (if (ipv4) OsConstants.ICMP_ECHOREPLY else OsConstants.ICMP6_ECHO_REPLY).toByte()
            if (n >= 8 && reply[0] == expect) (SystemClock.elapsedRealtimeNanos() - t0) / 1_000_000.0 else null
        } finally { runCatching { Os.close(fd) } }
    }.getOrNull()

    private fun evaluateSticky(active: ActiveWifiLink?, aps: List<ScannedAp>, s: MapperSettings, nowElapsed: Long): StickyClientAlert? {
        val cur = active?.bssid ?: run { stickyCandidateBssid = null; return null }
        val better = aps.filter { it.bssid != cur && it.ssid == active.ssid && active.ssid.isNotEmpty() }.maxByOrNull { it.rssiDbm }
            ?: run { stickyCandidateBssid = null; return null }
        val gain = better.rssiDbm - active.rssiDbm
        if (gain < s.roamDeltaDbm) { stickyCandidateBssid = null; return null }
        if (stickyCandidateBssid != better.bssid) { stickyCandidateBssid = better.bssid; stickySinceMs = nowElapsed }
        val held = nowElapsed - stickySinceMs
        return if (held >= s.roamHoldSec * 1_000L) StickyClientAlert(cur, active.ssid, active.rssiDbm, better.bssid, better.rssiDbm, gain, better.channel, better.band, held) else null
    }

    private fun emptySnapshot(ts: Long, enabled: Boolean, perm: Boolean, reason: RadioFallbackReason) =
        WifiSpectrumSnapshot(ts, enabled, perm, setOf(reason), null, emptyList(), emptyList(), emptyMap(), emptyMap(), null)
    private fun WifiBand.toRfBand(): RfBand = when (this) {
        WifiBand.GHZ_2_4 -> RfBand.GHZ_2_4; WifiBand.GHZ_5 -> RfBand.GHZ_5; WifiBand.GHZ_6 -> RfBand.GHZ_6; WifiBand.UNKNOWN -> RfBand.UNKNOWN
    }

    companion object { private const val PROBE_WINDOW = 10 }
}
