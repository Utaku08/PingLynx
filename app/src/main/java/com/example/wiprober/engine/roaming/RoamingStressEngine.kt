package com.example.wiprober.engine.roaming

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.ScanResult
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import com.example.wiprober.MillisClock
import com.example.wiprober.SystemMillisClock
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.ConnectException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import kotlin.math.abs

/** Passive 802.11r/k/v fast-roaming capability flags decoded from beacon/probe IEs. */
data class RoamingCapabilities(val dot11r: Boolean = false, val dot11k: Boolean = false, val dot11v: Boolean = false)

/** Raw 802.11 Information Element container for JVM-testable capability decoding. */
data class RawIe(val id: Int, val bytes: ByteArray) {
    override fun equals(other: Any?): Boolean = this === other || (other is RawIe && id == other.id && bytes.contentEquals(other.bytes))
    override fun hashCode(): Int = 31 * id + bytes.contentHashCode()
}

/** Position snapshot attached to emitted [RoamDropEvent] markers. */
data class GeoPositionSnapshot(val localX: Double = 0.0, val localY: Double = 0.0, val lat: Double? = null, val lon: Double? = null)

/** Current associated Wi-Fi link observed alongside a probe tick. */
data class ActiveWifiLink(val bssid: String, val ssid: String, val rssiDbm: Int, val frequencyMhz: Int = 0, val capabilities: RoamingCapabilities = RoamingCapabilities())

enum class RoamEventKind { SEAMLESS_HANDOFF, HANDOFF, LINK_DROP }

/** Geotagged roaming handoff or packet-loss drop marker. */
data class RoamDropEvent(
    val timestampMs: Long, val fromBssid: String, val toBssid: String, val ssid: String,
    val outageDurationMs: Long, val droppedPackets: Int, val mosAtEvent: Double,
    val rssiBeforeDbm: Int, val rssiAfterDbm: Int, val capabilities: RoamingCapabilities,
    val kind: RoamEventKind, val localX: Double, val localY: Double, val lat: Double? = null, val lon: Double? = null
)

/** Immutable live telemetry snapshot from [RoamingStressEngine]. */
data class RoamingStressState(
    val running: Boolean = false, val gatewayIp: String? = null, val currentBssid: String? = null,
    val currentSsid: String = "", val currentRssiDbm: Int? = null, val capabilities: RoamingCapabilities = RoamingCapabilities(),
    val probesSent: Long = 0L, val probesLost: Long = 0L, val packetLossPct: Double = 0.0,
    val lastRttMs: Double? = null, val avgRttMs: Double = 0.0, val jitterMs: Double = 0.0,
    val voipMos: Double = 4.5, val lastHandoffOutageMs: Long = 0L, val events: List<RoamDropEvent> = emptyList()
)

/** Pure-Kotlin ITU-T G.107 E-Model MOS estimator and defensive 802.11r/k/v IE decoder. */
object RoamingStressMath {
    private const val IE_RSN = 48
    private const val IE_MDE = 54
    private const val IE_FTE = 55
    private const val IE_RM_CAPS = 70
    private const val IE_EXT_CAPS = 127

    fun computeVoipMos(oneWayDelayMs: Double, jitterMs: Double, packetLossPct: Double): Double {
        val d = oneWayDelayMs.coerceAtLeast(0.0) + 2.0 * jitterMs.coerceAtLeast(0.0) + 10.0
        val id = 0.024 * d + if (d > 177.3) 0.11 * (d - 177.3) else 0.0
        val ppl = packetLossPct.coerceIn(0.0, 100.0)
        val ieEff = 95.0 * ppl / (ppl + 10.0)
        val r = (93.2 - id - ieEff).coerceIn(0.0, 100.0)
        return when {
            r <= 0.0 -> 1.0
            r >= 100.0 -> 4.5
            else -> (1.0 + 0.035 * r + r * (r - 60.0) * (100.0 - r) * 7.0e-6).coerceIn(1.0, 4.5)
        }
    }

    fun decodeCapabilities(ies: List<RawIe>): RoamingCapabilities {
        var r = false; var k = false; var v = false
        for (i in ies.indices) {
            val ie = ies[i]; val b = ie.bytes
            when (ie.id) {
                IE_MDE -> if (b.size >= 3) r = true
                IE_FTE -> if (b.isNotEmpty()) r = true
                IE_RSN -> if (hasFtAkm(b)) r = true
                IE_RM_CAPS -> if (b.size >= 5) {
                    for (j in 0 until 5) if (b[j].toInt() != 0) { k = true; break }
                }
                IE_EXT_CAPS -> if (b.size >= 3 && (b[2].toInt() and 0x08) != 0) v = true
            }
        }
        return RoamingCapabilities(dot11r = r, dot11k = k, dot11v = v)
    }

    fun decodeScanResultCapabilities(scanResult: ScanResult): RoamingCapabilities = runCatching {
        val raw = scanResult.informationElements.map { el ->
            val dup = el.bytes.duplicate()
            val arr = ByteArray(dup.remaining())
            dup.get(arr)
            RawIe(el.id, arr)
        }
        decodeCapabilities(raw)
    }.getOrDefault(RoamingCapabilities())

    private fun hasFtAkm(b: ByteArray): Boolean {
        if (b.size < 14) return false
        val pairwiseCount = (b[6].toInt() and 0xFF) or ((b[7].toInt() and 0xFF) shl 8)
        var offset = 8 + pairwiseCount * 4
        if (offset + 2 > b.size) return false
        val akmCount = (b[offset].toInt() and 0xFF) or ((b[offset + 1].toInt() and 0xFF) shl 8)
        offset += 2
        if (offset + akmCount * 4 > b.size) return false
        for (i in 0 until akmCount) {
            val o0 = b[offset].toInt() and 0xFF
            val o1 = b[offset + 1].toInt() and 0xFF
            val o2 = b[offset + 2].toInt() and 0xFF
            val t = b[offset + 3].toInt() and 0xFF
            if (o0 == 0x00 && o1 == 0x0F && o2 == 0xAC && (t == 3 || t == 4 || t == 9 || t == 13)) return true
            offset += 4
        }
        return false
    }
}

fun interface GatewayProbe { suspend fun probeMs(host: String, timeoutMs: Int): Double? }

fun interface ConnectionSnapshotSource { fun readCurrent(): ActiveWifiLink? }

/** Lightweight gateway ICMP/TCP-echo probe with cached [InetAddress] resolution on [ioDispatcher]. */
class DefaultGatewayProbe(
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) : GatewayProbe {
    @Volatile private var cachedHost: String? = null
    @Volatile private var cachedAddress: InetAddress? = null

    override suspend fun probeMs(host: String, timeoutMs: Int): Double? = withContext(ioDispatcher) {
        val addr = resolveCached(host) ?: return@withContext null
        val budget = timeoutMs.coerceIn(40, 2_000)
        val t0 = System.nanoTime()
        val icmpOk = runCatching { addr.isReachable(budget) }.getOrDefault(false)
        if (icmpOk) return@withContext (System.nanoTime() - t0) / 1_000_000.0
        val remaining = (budget - ((System.nanoTime() - t0) / 1_000_000L).toInt()).coerceAtLeast(30)
        tcpProbeMs(addr, 7, remaining) ?: tcpProbeMs(addr, 80, remaining.coerceAtLeast(30))
    }

    private fun resolveCached(host: String): InetAddress? {
        if (host.isBlank()) return null
        if (host == cachedHost && cachedAddress != null) return cachedAddress
        return runCatching { InetAddress.getByName(host) }.getOrNull()?.also {
            cachedHost = host; cachedAddress = it
        }
    }

    private fun tcpProbeMs(addr: InetAddress, port: Int, timeoutMs: Int): Double? {
        val t0 = System.nanoTime()
        return try {
            Socket().use { s -> s.tcpNoDelay = true; s.connect(InetSocketAddress(addr, port), timeoutMs) }
            (System.nanoTime() - t0) / 1_000_000.0
        } catch (_: ConnectException) {
            // Immediate TCP RST from the gateway still proves L3/L2 reachability and yields exact RTT.
            (System.nanoTime() - t0) / 1_000_000.0
        } catch (_: SocketTimeoutException) {
            null
        } catch (_: IOException) {
            null
        }
    }
}

/** Passive Android Wi-Fi link reader using cached scan results (never calls `startScan()`). */
class AndroidConnectionSnapshotSource(context: Context) : ConnectionSnapshotSource {
    private val appContext = context.applicationContext

    @SuppressLint("MissingPermission")
    override fun readCurrent(): ActiveWifiLink? {
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return null
        val wm = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return null
        val info: WifiInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return null
            caps.transportInfo as? WifiInfo ?: return null
        } else {
            @Suppress("DEPRECATION")
            wm.connectionInfo ?: return null
        }
        val bssid = info.bssid?.takeIf { it.isNotBlank() && it != "02:00:00:00:00:00" } ?: return null
        val ssid = info.ssid?.removePrefix("\"")?.removeSuffix("\"")?.takeIf { it != "<unknown ssid>" }.orEmpty()
        val srCaps = runCatching {
            wm.scanResults.firstOrNull { it.BSSID.equals(bssid, ignoreCase = true) }
                ?.let(RoamingStressMath::decodeScanResultCapabilities)
        }.getOrNull() ?: RoamingCapabilities()
        return ActiveWifiLink(bssid, ssid, info.rssi, info.frequency, srCaps)
    }

    companion object {
        fun resolveDefaultGatewayIp(context: Context): String? {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return null
            val lp = cm.getLinkProperties(cm.activeNetwork) ?: return null
            return lp.routes.firstOrNull { it.isDefaultRoute && it.gateway is Inet4Address }?.gateway?.hostAddress
        }
    }
}

/** 5 Hz gateway roaming stress probe & BSSID transition tracker with zero-alloc sliding window. */
class RoamingStressEngine(
    private val probe: GatewayProbe = DefaultGatewayProbe(),
    private val linkSource: ConnectionSnapshotSource,
    private val clock: MillisClock = SystemMillisClock,
    private val windowSize: Int = DEFAULT_WINDOW_SIZE,
    private val maxEvents: Int = 100
) {
    private val _state = MutableStateFlow(RoamingStressState())
    val state: StateFlow<RoamingStressState> = _state.asStateFlow()

    private val _roamEvents = MutableSharedFlow<RoamDropEvent>(extraBufferCapacity = 32)
    val roamEvents: SharedFlow<RoamDropEvent> = _roamEvents.asSharedFlow()

    private val winRtt = DoubleArray(windowSize.coerceAtLeast(5))
    private val winOk = BooleanArray(windowSize.coerceAtLeast(5))
    private var winPos = 0; private var winCount = 0
    private var sent = 0L; private var lost = 0L
    private var prevRttMs = Double.NaN; private var jitterMs = 0.0
    private var lastBssid: String? = null; private var lastSsid = ""; private var lastRssi = -100
    private var lastCaps = RoamingCapabilities()
    private var outageStartMs: Long? = null; private var outageFromBssid: String? = null
    private var outageFromRssi = -100; private var outageLostCount = 0
    private var lastOutageMs = 0L
    private val eventLog = ArrayList<RoamDropEvent>()
    private var job: Job? = null

    fun start(scope: CoroutineScope, gatewayIp: String, positionProvider: () -> GeoPositionSnapshot = { GeoPositionSnapshot() }) {
        stop()
        reset()
        _state.value = _state.value.copy(running = true, gatewayIp = gatewayIp)
        job = scope.launch(Dispatchers.IO) {
            while (isActive) {
                val tickStart = clock.now()
                val rtt = probe.probeMs(gatewayIp, PROBE_TIMEOUT_MS)
                recordTick(clock.now(), rtt, linkSource.readCurrent(), positionProvider())
                val waitMs = (PROBE_INTERVAL_MS - (clock.now() - tickStart)).coerceAtLeast(10L)
                delay(waitMs)
            }
        }
    }

    fun stop() {
        job?.cancel(); job = null
        _state.value = _state.value.copy(running = false)
    }

    fun reset() {
        winPos = 0; winCount = 0; sent = 0L; lost = 0L
        prevRttMs = Double.NaN; jitterMs = 0.0
        lastBssid = null; lastSsid = ""; lastRssi = -100; lastCaps = RoamingCapabilities()
        outageStartMs = null; outageFromBssid = null; outageLostCount = 0; lastOutageMs = 0L
        eventLog.clear()
        _state.value = RoamingStressState()
    }

    /** Records a single 5 Hz probe sample + link snapshot (public for deterministic JVM testing). */
    fun recordTick(nowMs: Long, rttMs: Double?, link: ActiveWifiLink?, pos: GeoPositionSnapshot): RoamingStressState {
        val ok = rttMs != null && rttMs.isFinite() && rttMs >= 0.0
        sent++; if (!ok) lost++
        winOk[winPos] = ok; winRtt[winPos] = if (ok && rttMs != null) rttMs else Double.NaN
        winPos = (winPos + 1) % winOk.size; if (winCount < winOk.size) winCount++

        var okSum = 0.0; var okCnt = 0; var lossCnt = 0
        for (i in 0 until winCount) {
            if (winOk[i]) { okSum += winRtt[i]; okCnt++ } else lossCnt++
        }
        val avgRtt = if (okCnt > 0) okSum / okCnt else 0.0
        val lossPct = if (winCount > 0) lossCnt * 100.0 / winCount else 0.0
        if (ok && rttMs != null) {
            if (prevRttMs.isFinite()) jitterMs += (abs(rttMs - prevRttMs) - jitterMs) / 16.0
            prevRttMs = rttMs
        }
        val mos = RoamingStressMath.computeVoipMos(avgRtt * 0.5, jitterMs, lossPct)

        val prevBssid = lastBssid
        if (link != null) {
            val changed = prevBssid != null && !prevBssid.equals(link.bssid, ignoreCase = true)
            if (changed) {
                val startMs = outageStartMs ?: nowMs
                val duration = (nowMs - startMs).coerceAtLeast(0L)
                val kind = if (duration <= SEAMLESS_THRESHOLD_MS && outageLostCount <= 1) RoamEventKind.SEAMLESS_HANDOFF else RoamEventKind.HANDOFF
                emitEvent(RoamDropEvent(nowMs, prevBssid, link.bssid, link.ssid, duration, outageLostCount, mos, lastRssi, link.rssiDbm, link.capabilities, kind, pos.localX, pos.localY, pos.lat, pos.lon))
                lastOutageMs = duration; outageStartMs = null; outageFromBssid = null; outageLostCount = 0
            } else if (ok) {
                val startMs = outageStartMs
                if (startMs != null) {
                    val duration = (nowMs - startMs).coerceAtLeast(0L)
                    if (outageLostCount >= 2) {
                        emitEvent(RoamDropEvent(nowMs, outageFromBssid ?: link.bssid, link.bssid, link.ssid, duration, outageLostCount, mos, outageFromRssi, link.rssiDbm, link.capabilities, RoamEventKind.LINK_DROP, pos.localX, pos.localY, pos.lat, pos.lon))
                    }
                    lastOutageMs = duration; outageStartMs = null; outageFromBssid = null; outageLostCount = 0
                }
            } else if (!ok) {
                if (outageStartMs == null) { outageStartMs = nowMs; outageFromBssid = link.bssid; outageFromRssi = link.rssiDbm }
                outageLostCount++
            }
            lastBssid = link.bssid; lastSsid = link.ssid; lastRssi = link.rssiDbm; lastCaps = link.capabilities
        } else if (!ok) {
            if (outageStartMs == null) { outageStartMs = nowMs; outageFromBssid = prevBssid; outageFromRssi = lastRssi }
            outageLostCount++
        }

        return RoamingStressState(
            running = job?.isActive == true, gatewayIp = _state.value.gatewayIp,
            currentBssid = lastBssid, currentSsid = lastSsid, currentRssiDbm = if (lastBssid != null) lastRssi else null,
            capabilities = lastCaps, probesSent = sent, probesLost = lost, packetLossPct = lossPct,
            lastRttMs = rttMs, avgRttMs = avgRtt, jitterMs = jitterMs, voipMos = mos,
            lastHandoffOutageMs = lastOutageMs, events = eventLog.toList()
        ).also { _state.value = it }
    }

    private fun emitEvent(ev: RoamDropEvent) {
        if (eventLog.size >= maxEvents) eventLog.removeAt(0)
        eventLog.add(ev)
        _roamEvents.tryEmit(ev)
    }

    companion object {
        const val PROBE_INTERVAL_MS = 200L // 5 Hz
        const val PROBE_TIMEOUT_MS = 180
        const val DEFAULT_WINDOW_SIZE = 25 // 5 s sliding window at 5 Hz
        const val SEAMLESS_THRESHOLD_MS = 150L
    }
}
