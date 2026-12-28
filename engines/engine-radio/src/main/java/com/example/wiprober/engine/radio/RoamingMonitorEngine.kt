package com.example.wiprober.engine.radio

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.example.wiprober.MillisClock
import com.example.wiprober.SystemMillisClock
import com.example.wiprober.core.dispatchers.DefaultDispatcherProvider
import com.example.wiprober.core.dispatchers.DispatcherProvider
import com.example.wiprober.core.engine.DegradeCode
import com.example.wiprober.core.engine.EngineState
import com.example.wiprober.core.result.AppResult
import com.example.wiprober.core.result.ErrorCode
import com.example.wiprober.core.system.AccessCapability
import com.example.wiprober.core.system.AccessCheckResult
import com.example.wiprober.core.system.RuntimeAccessGuard
import com.example.wiprober.core.system.SafeCoroutineScope
import com.example.wiprober.engine.bus.EngineBus
import com.example.wiprober.engine.bus.EngineEvent
import com.example.wiprober.engine.roaming.ActiveWifiLink as RoamingActiveWifiLink
import com.example.wiprober.engine.roaming.ConnectionSnapshotSource
import com.example.wiprober.engine.roaming.DefaultGatewayProbe
import com.example.wiprober.engine.roaming.GatewayProbe
import com.example.wiprober.engine.roaming.GeoPositionSnapshot
import com.example.wiprober.engine.roaming.RoamDropEvent
import com.example.wiprober.engine.roaming.RoamEventKind
import com.example.wiprober.engine.roaming.RoamingCapabilities
import com.example.wiprober.engine.roaming.RoamingStressMath
import com.example.wiprober.engine.roaming.RoamingStressState
import com.example.wiprober.mapper.engine.RfSample
import com.example.wiprober.mapper.engine.RoamingAdviceConfig
import com.example.wiprober.mapper.engine.RoamingAdvisorEngine
import com.example.wiprober.mapper.engine.RoamingAdvisorState
import java.net.Inet4Address
import kotlin.math.abs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive

/**
 * Permission-guarded passive Android Wi-Fi link reader using [RuntimeAccessGuard].
 * Zero bare `@SuppressLint("MissingPermission")` calls.
 */
class GuardedConnectionSnapshotSource(
    context: Context,
    private val accessGuard: RuntimeAccessGuard = RuntimeAccessGuard(context)
) : ConnectionSnapshotSource {
    private val appContext = context.applicationContext

    override fun readCurrent(): RoamingActiveWifiLink? {
        if (accessGuard.check(AccessCapability.WIFI_SCAN) !is AccessCheckResult.Granted) return null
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
        val hasFine = ContextCompat.checkSelfPermission(
            appContext, Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        val srCaps = if (hasFine) {
            runCatching {
                wm.scanResults.firstOrNull { it.BSSID.equals(bssid, ignoreCase = true) }
                    ?.let(RoamingStressMath::decodeScanResultCapabilities)
            }.getOrNull() ?: RoamingCapabilities()
        } else {
            RoamingCapabilities()
        }
        return RoamingActiveWifiLink(bssid, ssid, info.rssi, info.frequency, srCaps)
    }

    companion object {
        fun resolveDefaultGatewayIp(context: Context): String? {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return null
            val lp = cm.getLinkProperties(cm.activeNetwork) ?: return null
            return lp.routes.firstOrNull { it.isDefaultRoute && it.gateway is Inet4Address }?.gateway?.hostAddress
        }
    }
}

/**
 * Consolidated 5 Hz gateway roaming probe, ITU-T G.107 E-Model MOS estimator,
 * handoff outage tracker, and sticky-client detector publishing events to [EngineBus].
 */
open class RoamingMonitorEngine(
    private val probe: GatewayProbe = DefaultGatewayProbe(),
    private val linkSource: ConnectionSnapshotSource,
    private val advisor: RoamingAdvisorEngine = RoamingAdvisorEngine(RoamingAdviceConfig()),
    private val accessGuard: RuntimeAccessGuard? = null,
    private val engineBus: EngineBus? = null,
    private val clock: MillisClock = SystemMillisClock,
    private val dispatchers: DispatcherProvider = DefaultDispatcherProvider,
    windowSize: Int = DEFAULT_WINDOW_SIZE,
    private val maxEvents: Int = 100
) {
    private val _state = MutableStateFlow(RoamingStressState())
    val state: StateFlow<RoamingStressState> = _state.asStateFlow()

    private val _adviceState = MutableStateFlow(advisor.state.value)
    val adviceState: StateFlow<RoamingAdvisorState> = _adviceState.asStateFlow()

    private val _engineState = MutableStateFlow<EngineState>(EngineState.Idle)
    val engineState: StateFlow<EngineState> = _engineState.asStateFlow()

    private val _roamEvents = MutableSharedFlow<RoamDropEvent>(extraBufferCapacity = 32)
    val roamEvents: SharedFlow<RoamDropEvent> = _roamEvents.asSharedFlow()

    private val winRtt = DoubleArray(windowSize.coerceAtLeast(5))
    private val winOk = BooleanArray(windowSize.coerceAtLeast(5))
    private var winPos = 0
    private var winCount = 0
    private var sent = 0L
    private var lost = 0L
    private var prevRttMs = Double.NaN
    private var jitterMs = 0.0
    private var lastBssid: String? = null
    private var lastSsid = ""
    private var lastRssi = -100
    private var lastCaps = RoamingCapabilities()
    private var outageStartMs: Long? = null
    private var outageFromBssid: String? = null
    private var outageFromRssi = -100
    private var outageLostCount = 0
    private var lastOutageMs = 0L
    private val eventLog = ArrayList<RoamDropEvent>()
    private var safeScope: SafeCoroutineScope? = null
    private var job: Job? = null

    fun start(
        scope: CoroutineScope? = null,
        gatewayIp: String,
        positionProvider: () -> GeoPositionSnapshot = { GeoPositionSnapshot() }
    ): AppResult<Unit> {
        if (gatewayIp.isBlank()) {
            val degraded = EngineState.Degraded(DegradeCode.IO_ERROR, "Gateway IP is empty")
            _engineState.value = degraded
            return AppResult.Failure(ErrorCode.INVALID_INPUT, degraded.reason)
        }
        val guard = accessGuard
        if (guard != null) {
            when (val check = guard.check(AccessCapability.WIFI_SCAN)) {
                is AccessCheckResult.Denied -> {
                    _engineState.value = check.degraded
                    return AppResult.Failure(ErrorCode.PERMISSION_DENIED, check.degraded.reason)
                }
                AccessCheckResult.Granted -> Unit
            }
        }
        stop()
        reset()
        _state.value = _state.value.copy(running = true, gatewayIp = gatewayIp)
        _engineState.value = EngineState.Running
        val targetScope = SafeCoroutineScope("RoamingMonitorEngine", dispatchers.io).also { safeScope = it }
        job = targetScope.launchSafe(
            onFailure = { t -> _engineState.value = EngineState.Degraded(DegradeCode.IO_ERROR, t.message ?: "Probe failed") }
        ) {
            while (isActive) {
                val tickStart = clock.now()
                val rtt = probe.probeMs(gatewayIp, PROBE_TIMEOUT_MS)
                recordTick(clock.now(), rtt, linkSource.readCurrent(), positionProvider())
                val waitMs = (PROBE_INTERVAL_MS - (clock.now() - tickStart)).coerceAtLeast(10L)
                delay(waitMs)
            }
        }
        return AppResult.Success(Unit)
    }

    fun stop() {
        job?.cancel()
        job = null
        safeScope?.close()
        safeScope = null
        _state.value = _state.value.copy(running = false)
        if (_engineState.value == EngineState.Running) _engineState.value = EngineState.Stopped
    }

    fun reset() {
        winPos = 0; winCount = 0; sent = 0L; lost = 0L
        prevRttMs = Double.NaN; jitterMs = 0.0
        lastBssid = null; lastSsid = ""; lastRssi = -100; lastCaps = RoamingCapabilities()
        outageStartMs = null; outageFromBssid = null; outageLostCount = 0; lastOutageMs = 0L
        eventLog.clear()
        advisor.reset()
        _adviceState.value = advisor.state.value
        _state.value = RoamingStressState()
    }

    /** Feeds passive RF samples into the sticky-client detector. */
    fun processRfSample(sample: RfSample): RoamingAdvisorState {
        val next = advisor.processSample(sample)
        _adviceState.value = next
        return next
    }

    /** Records a single 5 Hz probe sample + link snapshot (public for deterministic JVM testing). */
    fun recordTick(
        nowMs: Long, rttMs: Double?, link: RoamingActiveWifiLink?, pos: GeoPositionSnapshot
    ): RoamingStressState {
        val ok = rttMs != null && rttMs.isFinite() && rttMs >= 0.0
        sent++
        if (!ok) lost++
        winOk[winPos] = ok
        winRtt[winPos] = if (ok && rttMs != null) rttMs else Double.NaN
        winPos = (winPos + 1) % winOk.size
        if (winCount < winOk.size) winCount++

        var okSum = 0.0
        var okCnt = 0
        var lossCnt = 0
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
                val kind = if (duration <= SEAMLESS_THRESHOLD_MS && outageLostCount <= 1) {
                    RoamEventKind.SEAMLESS_HANDOFF
                } else RoamEventKind.HANDOFF
                emitEvent(
                    RoamDropEvent(
                        nowMs, prevBssid, link.bssid, link.ssid, duration, outageLostCount,
                        mos, lastRssi, link.rssiDbm, link.capabilities, kind,
                        pos.localX, pos.localY, pos.lat, pos.lon
                    )
                )
                lastOutageMs = duration; outageStartMs = null; outageFromBssid = null; outageLostCount = 0
            } else if (ok) {
                val startMs = outageStartMs
                if (startMs != null) {
                    val duration = (nowMs - startMs).coerceAtLeast(0L)
                    if (outageLostCount >= 2) {
                        emitEvent(
                            RoamDropEvent(
                                nowMs, outageFromBssid ?: link.bssid, link.bssid, link.ssid, duration,
                                outageLostCount, mos, outageFromRssi, link.rssiDbm, link.capabilities,
                                RoamEventKind.LINK_DROP, pos.localX, pos.localY, pos.lat, pos.lon
                            )
                        )
                    }
                    lastOutageMs = duration; outageStartMs = null; outageFromBssid = null; outageLostCount = 0
                }
            } else {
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
            currentBssid = lastBssid, currentSsid = lastSsid,
            currentRssiDbm = if (lastBssid != null) lastRssi else null,
            capabilities = lastCaps, probesSent = sent, probesLost = lost, packetLossPct = lossPct,
            lastRttMs = rttMs, avgRttMs = avgRtt, jitterMs = jitterMs, voipMos = mos,
            lastHandoffOutageMs = lastOutageMs, events = eventLog.toList()
        ).also { _state.value = it }
    }

    private fun emitEvent(ev: RoamDropEvent) {
        if (eventLog.size >= maxEvents) eventLog.removeAt(0)
        eventLog.add(ev)
        _roamEvents.tryEmit(ev)
        engineBus?.tryEmitEvent(
            EngineEvent.RoamingEventDetected(ev.fromBssid, ev.toBssid, ev.outageDurationMs, ev.timestampMs)
        )
    }

    companion object {
        const val PROBE_INTERVAL_MS = 200L // 5 Hz
        const val PROBE_TIMEOUT_MS = 180
        const val DEFAULT_WINDOW_SIZE = 25 // 5 s sliding window at 5 Hz
        const val SEAMLESS_THRESHOLD_MS = 150L
    }
}
