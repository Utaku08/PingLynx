package com.example.wiprober.engine.radio

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.ScanResult
import android.net.wifi.SupplicantState
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import android.system.StructTimeval
import androidx.core.content.ContextCompat
import com.example.wiprober.WifiIeDecoder
import com.example.wiprober.WifiInformationElement
import com.example.wiprober.core.dispatchers.DefaultDispatcherProvider
import com.example.wiprober.core.dispatchers.DispatcherProvider
import com.example.wiprober.core.engine.DegradeCode
import com.example.wiprober.core.engine.EngineState
import com.example.wiprober.core.oui.OuiLookupRepository
import com.example.wiprober.core.radio.WifiRadioCodec
import com.example.wiprober.core.result.AppResult
import com.example.wiprober.core.system.AccessCapability
import com.example.wiprober.core.system.AccessCheckResult
import com.example.wiprober.core.system.RuntimeAccessGuard
import com.example.wiprober.core.system.SafeCoroutineScope
import com.example.wiprober.engine.bus.BusWifiSnapshot
import com.example.wiprober.engine.bus.EngineBus
import com.example.wiprober.engine.bus.EngineEvent
import com.example.wiprober.engine.roaming.RoamingCapabilities
import com.example.wiprober.mapper.engine.MapperSettings
import com.example.wiprober.mapper.engine.RadioFallbackReason
import com.example.wiprober.mapper.engine.RfBand
import com.example.wiprober.mapper.engine.RfSpectrumMath
import com.example.wiprober.mapper.engine.WifiObservation
import com.example.wiprober.mapper.engine.radio.ActiveWifiLink
import com.example.wiprober.mapper.engine.radio.GatewayProbeStats
import com.example.wiprober.mapper.engine.radio.ScannedAp
import com.example.wiprober.mapper.engine.radio.StickyClientAlert
import com.example.wiprober.mapper.engine.radio.WifiSpectrumAnalyzer
import com.example.wiprober.mapper.engine.radio.WifiSpectrumSnapshot
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

/**
 * Single authoritative Wi-Fi active-link, multi-BSSID scanner, IE 802.11r/k/v decoder,
 * 1–5★ channel rating engine, and unified OUI enricher (`oui_compact.tsv`).
 * Every Android Wi-Fi call is routed through [RuntimeAccessGuard] + [SafeCoroutineScope].
 */
class WifiRadioEngine(
    context: Context,
    private val ouiRepo: OuiLookupRepository = OuiLookupRepository.getInstance(context),
    private val accessGuard: RuntimeAccessGuard = RuntimeAccessGuard(context),
    private val engineBus: EngineBus? = null,
    private val dispatchers: DispatcherProvider = DefaultDispatcherProvider
) {
    private val appContext = context.applicationContext
    private val wifiManager: WifiManager? = appContext.getSystemService(WifiManager::class.java)
    private val cm: ConnectivityManager? = appContext.getSystemService(ConnectivityManager::class.java)

    private val _engineState = MutableStateFlow<EngineState>(EngineState.Idle)
    val engineState: StateFlow<EngineState> = _engineState.asStateFlow()

    private val _channelRatings = MutableStateFlow<Map<RfBand, BandChannelReport>>(emptyMap())
    val channelRatings: StateFlow<Map<RfBand, BandChannelReport>> = _channelRatings.asStateFlow()

    private val _lastScanFresh = MutableStateFlow(true)
    val lastScanFresh: StateFlow<Boolean> = _lastScanFresh.asStateFlow()

    private val _isOsScanThrottled = MutableStateFlow(false)
    val isOsScanThrottled: StateFlow<Boolean> = _isOsScanThrottled.asStateFlow()

    private val networkCallbackRegistered = AtomicBoolean(false)
    @Volatile private var lastScanTriggerMs: Long = 0L
    @Volatile private var lastProcessedScanTimestampMicros: Long = 0L
    @Volatile private var lastFreshScanWallMs: Long = 0L
    @Volatile private var activeNetwork: Network? = null
    @Volatile private var activeLinkProps: LinkProperties? = null
    @Volatile private var callbackWifiInfo: WifiInfo? = null
    private val probeHistory = ArrayDeque<Double?>(PROBE_WINDOW)
    private var stickyCandidateBssid: String? = null
    private var stickySinceMs: Long = 0L
    private var pingSeq: Int = 0

    fun observe(settingsFlow: StateFlow<MapperSettings>): Flow<WifiSpectrumSnapshot> = callbackFlow {
        val netCb = createNetworkCallback()
        val rx = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) = Unit
        }
        val req = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        var netOk = false
        var rxOk = false
        val safeScope = SafeCoroutineScope("WifiRadioEngine", dispatchers.io)
        try {
            cm?.let { netOk = runCatching { it.registerNetworkCallback(req, netCb); true }.getOrDefault(false) }
            val filter = IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION).apply {
                addAction(WifiManager.WIFI_STATE_CHANGED_ACTION)
            }
            rxOk = runCatching {
                ContextCompat.registerReceiver(appContext, rx, filter, ContextCompat.RECEIVER_EXPORTED)
                true
            }.getOrDefault(false)
            safeScope.launchSafe {
                while (isActive) {
                    val s = settingsFlow.value.sanitized()
                    trySend(captureOnce(s))
                    delay(s.scanIntervalMs)
                }
            }
            awaitClose {
                safeScope.close()
                if (rxOk) runCatching { appContext.unregisterReceiver(rx) }
                if (netOk) runCatching { cm?.unregisterNetworkCallback(netCb) }
            }
        } catch (t: Throwable) {
            safeScope.close()
            if (rxOk) runCatching { appContext.unregisterReceiver(rx) }
            if (netOk) runCatching { cm?.unregisterNetworkCallback(netCb) }
            _engineState.value = EngineState.Degraded(DegradeCode.INTERNAL_ERROR, t.message ?: "Wi-Fi observer error")
            close(t)
        }
    }

    suspend fun captureOnce(settings: MapperSettings = MapperSettings()): WifiSpectrumSnapshot =
        withContext(dispatchers.io) {
            val s = settings.sanitized()
            val nowMs = System.currentTimeMillis()
            val mgr = wifiManager ?: run {
                _engineState.value = EngineState.Degraded(
                    DegradeCode.HARDWARE_UNAVAILABLE, "Wi-Fi service unavailable", recoverable = false
                )
                return@withContext emptySnapshot(nowMs, false, false, RadioFallbackReason.WIFI_UNAVAILABLE).also(::publishToBus)
            }

            when (val check = accessGuard.check(AccessCapability.WIFI_SCAN)) {
                is AccessCheckResult.Denied -> {
                    _engineState.value = check.degraded
                    val hasPerm = check.degraded.code != DegradeCode.PERMISSION_DENIED
                    val enabled = runCatching { mgr.isWifiEnabled }.getOrDefault(false)
                    return@withContext emptySnapshot(nowMs, enabled, hasPerm, check.degraded.toFallbackReason()).also(::publishToBus)
                }
                AccessCheckResult.Granted -> Unit
            }

            val readResult = accessGuard.guard(AccessCapability.WIFI_SCAN) {
                ensureNetworkCallbackRegistered()
                triggerRateLimitedScan(mgr, nowMs, s.scanIntervalMs)
                val info = resolveWifiInfo(mgr)
                val props = activeLinkProps
                val gw = selectPreferredGatewayAddress(
                    props?.routes?.filter { it.isDefaultRoute && it.hasGateway() }?.map { it.gateway }.orEmpty()
                )
                val probe = if (activeNetwork != null && gw != null) {
                    probeGateway(activeNetwork, gw, props?.interfaceName)
                } else GatewayProbeStats()
                val link = buildActiveLink(info, props, gw, probe, s)
                val scannedAps = readScanResults(mgr, link?.bssid, s)
                val maxTsMicros = scannedAps.maxOfOrNull { it.seenAtMicros } ?: 0L
                val isFresh = maxTsMicros > lastProcessedScanTimestampMicros
                if (isFresh) {
                    lastProcessedScanTimestampMicros = maxTsMicros
                    lastFreshScanWallMs = nowMs
                } else if (lastFreshScanWallMs == 0L) {
                    lastFreshScanWallMs = nowMs
                }
                val throttleWindowMs = maxOf(2L * s.scanIntervalMs, 6_000L)
                _lastScanFresh.value = isFresh
                _isOsScanThrottled.value = !isFresh && (nowMs - lastFreshScanWallMs) > throttleWindowMs
                val rawAps = injectLiveConnectedRssi(scannedAps, link)
                val filtered = WifiSpectrumAnalyzer.filterAps(rawAps, s)
                val (cong, recs) = WifiSpectrumAnalyzer.computeCongestionAndRecommendations(filtered, s.enabledBands)
                val ratings = ChannelRatingEngine.rateAllBands(
                    filtered.map(ChannelApObservation::fromScannedAp),
                    enabledBands = s.enabledBands,
                    excludeBssid = link?.bssid
                )
                _channelRatings.value = ratings
                WifiSpectrumSnapshot(
                    nowMs, true, true, emptySet(), link, filtered,
                    WifiSpectrumAnalyzer.buildOverlapCurves(filtered),
                    cong, recs, evaluateSticky(link, filtered, s, SystemClock.elapsedRealtime())
                )
            }

            when (readResult) {
                is AppResult.Success -> {
                    val snap = readResult.value
                    _engineState.value = EngineState.Running
                    publishToBus(snap)
                    snap
                }
                is AppResult.Failure -> {
                    _engineState.value = EngineState.Degraded(
                        DegradeCode.PERMISSION_DENIED, readResult.message, recoverable = readResult.recoverable
                    )
                    emptySnapshot(nowMs, true, false, RadioFallbackReason.SECURITY_EXCEPTION).also(::publishToBus)
                }
            }
        }

    fun isScanThrottleEnabled(): Boolean = runCatching { wifiManager?.isScanThrottleEnabled == true }.getOrDefault(true)

    fun lookupVendor(mac: String?, enabled: Boolean = true): String? = ouiRepo.lookupVendor(mac, enabled)

    fun toWifiObservations(snapshot: WifiSpectrumSnapshot): List<WifiObservation> {
        val linkSpeed = snapshot.activeLink?.linkSpeedMbps?.takeIf { it > 0 }
        return snapshot.accessPoints.map { ap ->
            WifiObservation(
                bssid = ap.bssid, ssid = ap.ssid, rssiDbm = ap.rssiDbm,
                frequencyMhz = ap.frequencyMhz, band = ap.band, channelWidthMhz = ap.channelWidthMhz,
                linkSpeedMbps = if (ap.isConnected) linkSpeed else null,
                isConnected = ap.isConnected, seenAtMicros = ap.seenAtMicros,
                security = ap.security,
                wifiStandard = ap.generation.label,
                ie80211rkv = RfSpectrumMath.formatIeRkv(ap.roamingCaps.dot11r, ap.roamingCaps.dot11k, ap.roamingCaps.dot11v),
                vendor = ap.vendor,
                centerFreqMhz = ap.centerFreqMhz
            )
        }
    }

    private fun publishToBus(snap: WifiSpectrumSnapshot) {
        val bus = engineBus ?: return
        val link = snap.activeLink
        bus.publishWifi(
            BusWifiSnapshot(
                connectedSsid = link?.ssid.orEmpty(),
                connectedBssid = link?.bssid.orEmpty(),
                connectedRssiDbm = link?.rssiDbm,
                connectedFrequencyMhz = link?.frequencyMhz,
                observations = toWifiObservations(snap),
                timestampMs = snap.timestampMs,
                wifiEnabled = snap.wifiEnabled,
                hasPermission = snap.hasPermission,
                connectedChannel = link?.channel,
                connectedChannelWidthMhz = link?.channelWidthMhz,
                connectedGeneration = link?.generation?.label.orEmpty(),
                txLinkSpeedMbps = link?.txLinkSpeedMbps,
                rxLinkSpeedMbps = link?.rxLinkSpeedMbps,
                localIp = link?.localIp,
                gatewayIp = link?.gatewayIp,
                dnsServers = link?.dnsServers.orEmpty(),
                gatewayRttMs = link?.gatewayProbe?.rttMs,
                gatewayJitterMs = link?.gatewayProbe?.jitterMs,
                gatewayLossPct = link?.gatewayProbe?.packetLossPct?.toDouble(),
                stickyClientGainDbm = snap.stickyClientAlert?.gainDbm,
                degradedReason = snap.fallbackReasons.firstOrNull()?.name
            )
        )
        bus.tryEmitEvent(EngineEvent.RfSampleCaptured(snap.accessPoints.size, 0, snap.timestampMs))
    }

    private fun createNetworkCallback(): ConnectivityManager.NetworkCallback =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            object : ConnectivityManager.NetworkCallback(FLAG_INCLUDE_LOCATION_INFO) {
                override fun onAvailable(n: Network) { activeNetwork = n }
                override fun onLost(n: Network) {
                    if (activeNetwork == n) {
                        activeNetwork = null; activeLinkProps = null; callbackWifiInfo = null; probeHistory.clear()
                    }
                }
                override fun onCapabilitiesChanged(n: Network, c: NetworkCapabilities) {
                    if (activeNetwork == null || activeNetwork == n) {
                        activeNetwork = n; callbackWifiInfo = c.transportInfo as? WifiInfo
                    }
                }
                override fun onLinkPropertiesChanged(n: Network, lp: LinkProperties) {
                    if (activeNetwork == null || activeNetwork == n) { activeNetwork = n; activeLinkProps = lp }
                }
            }
        } else {
            object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(n: Network) { activeNetwork = n }
                override fun onLost(n: Network) {
                    if (activeNetwork == n) { activeNetwork = null; activeLinkProps = null; probeHistory.clear() }
                }
                override fun onLinkPropertiesChanged(n: Network, lp: LinkProperties) {
                    if (activeNetwork == null || activeNetwork == n) { activeNetwork = n; activeLinkProps = lp }
                }
            }
        }

    private fun ensureNetworkCallbackRegistered() {
        if (!networkCallbackRegistered.compareAndSet(false, true)) return
        val cb = createNetworkCallback()
        val req = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        val ok = runCatching { cm?.registerNetworkCallback(req, cb) != null }.getOrDefault(false)
        if (!ok) networkCallbackRegistered.set(false)
    }

    @Suppress("DEPRECATION")
    private fun triggerRateLimitedScan(mgr: WifiManager, nowMs: Long, intervalMs: Long) {
        if (!hasFineLocation()) return
        if (!runCatching { mgr.isWifiEnabled }.getOrDefault(false)) return
        if (nowMs - lastScanTriggerMs < intervalMs) return
        lastScanTriggerMs = nowMs
        runCatching { mgr.startScan() }
    }

    private fun injectLiveConnectedRssi(aps: List<ScannedAp>, link: ActiveWifiLink?): List<ScannedAp> {
        val bssid = link?.bssid ?: return aps
        if (link.rssiDbm !in -120..-1) return aps
        val nowMicros = SystemClock.elapsedRealtimeNanos() / 1_000L
        val idx = aps.indexOfFirst { it.bssid.equals(bssid, ignoreCase = true) }
        if (idx < 0) return aps
        val cur = aps[idx]
        val updated = cur.copy(
            rssiDbm = link.rssiDbm,
            isConnected = true,
            seenAtMicros = maxOf(cur.seenAtMicros, nowMicros)
        )
        return aps.toMutableList().apply { set(idx, updated) }
    }

    @Suppress("DEPRECATION")
    private fun resolveWifiInfo(mgr: WifiManager): WifiInfo? {
        callbackWifiInfo?.let { return it }
        if (!hasFineLocation()) return null
        return runCatching { mgr.connectionInfo }.getOrNull()
    }

    private fun buildActiveLink(
        info: WifiInfo?, props: LinkProperties?, gw: InetAddress?, probe: GatewayProbeStats, s: MapperSettings
    ): ActiveWifiLink? {
        if (info == null || info.supplicantState != SupplicantState.COMPLETED || info.frequency <= 0) return null
        val bssid = WifiRadioCodec.normalizeBssid(info.bssid)
        val band = WifiRadioCodec.band(info.frequency)
        val ssid = info.ssid.orEmpty().removeSurrounding("\"").takeUnless { it == "<unknown ssid>" }.orEmpty()
        val v4 = props?.linkAddresses?.firstOrNull { it.address is Inet4Address }
        val prefix = v4?.prefixLength
        val tx = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) info.txLinkSpeedMbps else info.linkSpeed
        val rx = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) info.rxLinkSpeedMbps else info.linkSpeed
        return ActiveWifiLink(
            ssid, bssid, ouiRepo.lookupVendor(bssid, s.resolveOuiVendors), info.rssi, info.frequency, band,
            WifiRadioCodec.channel(info.frequency), null, WifiSpectrumAnalyzer.generationFrom(info.wifiStandard, band),
            info.linkSpeed, tx, rx, v4?.address?.hostAddress ?: props?.linkAddresses?.firstOrNull()?.address?.hostAddress,
            prefix?.let(WifiSpectrumAnalyzer::ipv4PrefixToMask), prefix, gw?.hostAddress,
            props?.dnsServers?.mapNotNull { it.hostAddress }.orEmpty(), probe
        )
    }

    @Suppress("DEPRECATION")
    private fun readScanResults(mgr: WifiManager, connectedBssid: String?, s: MapperSettings): List<ScannedAp> {
        if (!hasFineLocation()) return emptyList()
        val results = try { mgr.scanResults.orEmpty() } catch (_: SecurityException) { emptyList() }
        return results.mapNotNull { r: ScanResult ->
            val bssid = WifiRadioCodec.normalizeBssid(r.BSSID) ?: return@mapNotNull null
            val band = WifiRadioCodec.band(r.frequency)
            val width = WifiRadioCodec.widthMhz(r.channelWidth) ?: 20
            val center = if (width > 20 && r.centerFreq0 > 0) r.centerFreq0 else r.frequency
            val caps = decodeScanResultRoamingCaps(r)
            val rawCaps = r.capabilities.orEmpty()
            val securityLabel = rawCaps.ifBlank { WifiRadioCodec.security(rawCaps).firstOrNull()?.name ?: "UNKNOWN" }
            ScannedAp(
                bssid, r.SSID.orEmpty(), ouiRepo.lookupVendor(bssid, s.resolveOuiVendors), r.level, r.frequency, band,
                WifiRadioCodec.channel(r.frequency), width, center, WifiSpectrumAnalyzer.generationFrom(r.wifiStandard, band),
                securityLabel,
                bssid == connectedBssid, r.timestamp, caps
            )
        }
    }

    private fun decodeScanResultRoamingCaps(r: ScanResult): RoamingCapabilities = runCatching {
        val ies = r.informationElements.orEmpty().map { el ->
            val dup = el.bytes.duplicate()
            val arr = ByteArray(dup.remaining())
            dup.get(arr)
            WifiInformationElement(el.id, el.idExt, List(arr.size) { idx -> arr[idx].toInt() and 0xFF })
        }
        WifiIeDecoder.decodeRoamingCapabilities(ies)
    }.getOrDefault(RoamingCapabilities())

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
        val fd = Os.socket(
            if (ipv4) OsConstants.AF_INET else OsConstants.AF_INET6, OsConstants.SOCK_DGRAM,
            if (ipv4) OsConstants.IPPROTO_ICMP else OsConstants.IPPROTO_ICMPV6
        )
        try {
            network.bindSocket(fd)
            val peer = if (gw is Inet6Address && gw.isLinkLocalAddress && gw.scopeId == 0) {
                Inet6Address.getByAddress(null, gw.address, ifaceName?.let(NetworkInterface::getByName) ?: return null)
            } else gw
            Os.connect(fd, peer, 0)
            val tv = StructTimeval.fromMillis(250)
            Os.setsockoptTimeval(fd, OsConstants.SOL_SOCKET, OsConstants.SO_RCVTIMEO, tv)
            Os.setsockoptTimeval(fd, OsConstants.SOL_SOCKET, OsConstants.SO_SNDTIMEO, tv)
            val pkt = ByteArray(8).apply {
                this[0] = (if (ipv4) OsConstants.ICMP_ECHO else OsConstants.ICMP6_ECHO_REQUEST).toByte()
                this[6] = (seq ushr 8).toByte()
                this[7] = seq.toByte()
            }
            val t0 = SystemClock.elapsedRealtimeNanos()
            Os.write(fd, pkt, 0, pkt.size)
            val reply = ByteArray(64)
            val n = Os.read(fd, reply, 0, reply.size)
            val expect = (if (ipv4) OsConstants.ICMP_ECHOREPLY else OsConstants.ICMP6_ECHO_REPLY).toByte()
            if (n >= 8 && reply[0] == expect) (SystemClock.elapsedRealtimeNanos() - t0) / 1_000_000.0 else null
        } finally { runCatching { Os.close(fd) } }
    }.getOrNull()

    private fun evaluateSticky(
        active: ActiveWifiLink?, aps: List<ScannedAp>, s: MapperSettings, nowElapsed: Long
    ): StickyClientAlert? {
        val cur = active?.bssid ?: run { stickyCandidateBssid = null; return null }
        val better = aps.filter { it.bssid != cur && it.ssid == active.ssid && active.ssid.isNotEmpty() }
            .maxByOrNull { it.rssiDbm } ?: run { stickyCandidateBssid = null; return null }
        val gain = better.rssiDbm - active.rssiDbm
        if (gain < s.roamDeltaDbm) { stickyCandidateBssid = null; return null }
        if (stickyCandidateBssid != better.bssid) { stickyCandidateBssid = better.bssid; stickySinceMs = nowElapsed }
        val held = nowElapsed - stickySinceMs
        return if (held >= s.roamHoldSec * 1_000L) {
            StickyClientAlert(cur, active.ssid, active.rssiDbm, better.bssid, better.rssiDbm, gain, better.channel, better.band, held)
        } else null
    }

    private fun hasFineLocation(): Boolean =
        ContextCompat.checkSelfPermission(appContext, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun EngineState.Degraded.toFallbackReason(): RadioFallbackReason = when (code) {
        DegradeCode.HARDWARE_UNAVAILABLE -> RadioFallbackReason.WIFI_UNAVAILABLE
        DegradeCode.PERMISSION_DENIED -> RadioFallbackReason.MISSING_LOCATION_PERMISSION
        DegradeCode.OS_TOGGLE_OFF -> RadioFallbackReason.WIFI_DISABLED
        else -> RadioFallbackReason.SECURITY_EXCEPTION
    }

    private fun emptySnapshot(ts: Long, enabled: Boolean, perm: Boolean, reason: RadioFallbackReason) =
        WifiSpectrumSnapshot(ts, enabled, perm, setOf(reason), null, emptyList(), emptyList(), emptyMap(), emptyMap(), null)

    companion object {
        private const val PROBE_WINDOW = 10

        /** Prioritises non-any-local IPv4 default gateway; skips unscoped IPv6 link-local addresses. */
        internal fun selectPreferredGatewayAddress(candidates: Iterable<InetAddress?>): InetAddress? {
            val valid = candidates.filterNotNull().filterNot { it.isAnyLocalAddress }
            valid.firstOrNull { it is Inet4Address }?.let { return it }
            return valid.firstOrNull { addr ->
                addr !is Inet6Address || !addr.isLinkLocalAddress || addr.scopeId != 0
            }
        }
    }
}
