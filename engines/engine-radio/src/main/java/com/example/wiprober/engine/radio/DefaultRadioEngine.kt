package com.example.wiprober.engine.radio

import android.content.Context
import com.example.wiprober.WifiIeDecoded
import com.example.wiprober.WifiIeDecoder
import com.example.wiprober.core.dispatchers.DefaultDispatcherProvider
import com.example.wiprober.core.dispatchers.DispatcherProvider
import com.example.wiprober.core.engine.DegradeCode
import com.example.wiprober.core.engine.EngineState
import com.example.wiprober.core.oui.OuiLookupRepository
import com.example.wiprober.core.result.AppResult
import com.example.wiprober.core.system.RuntimeAccessGuard
import com.example.wiprober.core.system.SafeCoroutineScope
import com.example.wiprober.engine.bus.EngineBus
import com.example.wiprober.engine.bus.EngineEvent
import com.example.wiprober.engine.bus.EngineId
import com.example.wiprober.engine.roaming.GeoPositionSnapshot
import com.example.wiprober.engine.roaming.RoamingStressState
import com.example.wiprober.mapper.engine.MapperSettings
import com.example.wiprober.mapper.engine.RadioFallbackReason
import com.example.wiprober.mapper.engine.RadioPermissionStatus
import com.example.wiprober.mapper.engine.RfBand
import com.example.wiprober.mapper.engine.RfSample
import com.example.wiprober.mapper.engine.RoamingAdvisorState
import com.example.wiprober.mapper.engine.radio.BleScanSnapshot
import com.example.wiprober.mapper.engine.radio.CellularAvailability
import com.example.wiprober.mapper.engine.radio.CellularSnapshot
import com.example.wiprober.mapper.engine.radio.WifiSpectrumSnapshot
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Unified M1 `:engines:engine-radio` implementation of [RadioEngine] (`EngineContract<RadioState>`).
 * Coordinates Wi-Fi, Cellular, strictly on-demand BLE, and RoamingMonitor while publishing live
 * snapshots and events to [EngineBus].
 */
class DefaultRadioEngine(
    context: Context,
    val engineBus: EngineBus,
    val ouiRepo: OuiLookupRepository = OuiLookupRepository.getInstance(context),
    val accessGuard: RuntimeAccessGuard = RuntimeAccessGuard(context),
    private val dispatchers: DispatcherProvider = DefaultDispatcherProvider,
    val wifiEngine: WifiRadioEngine = WifiRadioEngine(context, ouiRepo, accessGuard, engineBus, dispatchers),
    val cellularEngine: CellularRadioEngine = CellularRadioEngine(context, null, accessGuard, engineBus, dispatchers),
    val bleEngine: BleRadioEngine = BleRadioEngine(context, ouiRepo, accessGuard, engineBus),
    val roamingMonitor: RoamingMonitorEngine = RoamingMonitorEngine(
        linkSource = GuardedConnectionSnapshotSource(context, accessGuard),
        accessGuard = accessGuard,
        engineBus = engineBus,
        dispatchers = dispatchers
    )
) : RadioEngine {

    override val id: String = EngineId.M1_RADIO.key

    private val _state = MutableStateFlow<EngineState>(EngineState.Idle)
    override val state: StateFlow<EngineState> = _state.asStateFlow()

    private val _data = MutableStateFlow(RadioState())
    override val data: StateFlow<RadioState> = _data.asStateFlow()

    private val _wifi = MutableStateFlow<WifiSpectrumSnapshot?>(null)
    override val wifi: StateFlow<WifiSpectrumSnapshot?> = _wifi.asStateFlow()

    private val _cellular = MutableStateFlow<CellularSnapshot?>(null)
    override val cellular: StateFlow<CellularSnapshot?> = _cellular.asStateFlow()

    private val _ble = MutableStateFlow<BleScanSnapshot?>(null)
    override val ble: StateFlow<BleScanSnapshot?> = _ble.asStateFlow()

    override val roaming: StateFlow<RoamingStressState> = roamingMonitor.state
    override val roamingAdvice: StateFlow<RoamingAdvisorState> = roamingMonitor.adviceState
    override val channelRatings: StateFlow<Map<RfBand, BandChannelReport>> = wifiEngine.channelRatings

    private var scope: SafeCoroutineScope? = null
    private var wifiJob: Job? = null
    private var cellularJob: Job? = null
    private var bleJob: Job? = null

    private fun ensureScope(): SafeCoroutineScope =
        scope ?: SafeCoroutineScope("DefaultRadioEngine", dispatchers.default).also { scope = it }

    override suspend fun start() {
        updateAggregateState(EngineState.Starting)
        startWifi()
        startCellular()
        // BLE is intentionally NEVER auto-started here; call startBle() or observeBleOnDemand().
        recomputeAggregateState()
    }

    override suspend fun stop() {
        stopBle()
        stopCellular()
        stopWifi()
        roamingMonitor.stop()
        scope?.close()
        scope = null
        updateAggregateState(EngineState.Stopped)
    }

    override suspend fun startWifi() {
        if (wifiJob?.isActive == true) return
        wifiJob = ensureScope().launchSafe(
            onFailure = { err ->
                updateAggregateState(EngineState.Degraded(DegradeCode.INTERNAL_ERROR, err.message ?: "Wi-Fi failed"))
            }
        ) {
            wifiEngine.observe(engineBus.activeSettings).collect { snap ->
                _wifi.value = snap
                val advice = roamingMonitor.processRfSample(buildSampleFromCurrent(snap, _cellular.value))
                _data.update { cur ->
                    cur.copy(
                        wifi = snap,
                        roamingAdvice = advice,
                        channelRatings = wifiEngine.channelRatings.value,
                        wifiState = wifiEngine.engineState.value,
                        roamingState = roamingMonitor.engineState.value,
                        timestampMs = snap.timestampMs
                    )
                }
                recomputeAggregateState()
            }
        }
    }

    override suspend fun stopWifi() {
        wifiJob?.cancel()
        wifiJob = null
    }

    override suspend fun startCellular() {
        if (cellularJob?.isActive == true) return
        cellularJob = ensureScope().launchSafe(
            onFailure = { err ->
                updateAggregateState(EngineState.Degraded(DegradeCode.INTERNAL_ERROR, err.message ?: "Cellular failed"))
            }
        ) {
            cellularEngine.observe(engineBus.activeSettings).collect { snap ->
                _cellular.value = snap
                _data.update { cur ->
                    cur.copy(
                        cellular = snap,
                        cellularState = cellularEngine.engineState.value,
                        timestampMs = snap.timestampMs
                    )
                }
                recomputeAggregateState()
            }
        }
    }

    override suspend fun stopCellular() {
        cellularJob?.cancel()
        cellularJob = null
    }

    override suspend fun startBle() {
        if (bleJob?.isActive == true) return
        bleJob = ensureScope().launchSafe {
            bleEngine.observe(engineBus.activeSettings).collect { snap ->
                _ble.value = snap
                _data.update { cur ->
                    cur.copy(ble = snap, bleState = bleEngine.engineState.value, timestampMs = snap.timestampMs)
                }
            }
        }
    }

    override suspend fun stopBle() {
        bleJob?.cancel()
        bleJob = null
    }

    override fun observeBleOnDemand(settingsFlow: StateFlow<MapperSettings>): Flow<BleScanSnapshot> =
        bleEngine.observe(settingsFlow)

    override fun toggleRoamingStress(
        gatewayIp: String,
        poseProvider: () -> GeoPositionSnapshot
    ): AppResult<Unit> {
        return if (roamingMonitor.state.value.running) {
            roamingMonitor.stop()
            _data.update { it.copy(roaming = roamingMonitor.state.value, roamingState = roamingMonitor.engineState.value) }
            AppResult.Success(Unit)
        } else {
            val res = roamingMonitor.start(null, gatewayIp, poseProvider)
            _data.update { it.copy(roaming = roamingMonitor.state.value, roamingState = roamingMonitor.engineState.value) }
            res
        }
    }

    override fun decodeIeBytes(raw: ByteArray): WifiIeDecoded = WifiIeDecoder.decodeBytes(raw)

    override fun lookupVendor(mac: String?, enabled: Boolean): String? = ouiRepo.lookupVendor(mac, enabled)

    override suspend fun captureRfSample(): RfSample {
        val settings = engineBus.activeSettings.value
        val w = wifiEngine.captureOnce(settings)
        val c = cellularEngine.captureOnce(settings)
        _wifi.value = w
        _cellular.value = c
        val sample = buildSampleFromCurrent(w, c)
        recomputeAggregateState()
        return sample
    }

    private fun buildSampleFromCurrent(w: WifiSpectrumSnapshot?, c: CellularSnapshot?): RfSample {
        val nowMs = maxOf(w?.timestampMs ?: 0L, c?.timestampMs ?: 0L).takeIf { it > 0L } ?: System.currentTimeMillis()
        val elapsedMs = c?.elapsedRealtimeMs ?: 0L
        val wifiObs = w?.let(wifiEngine::toWifiObservations).orEmpty()
        val cellObs = c?.toCellObservations().orEmpty()
        val reasons = buildSet<RadioFallbackReason> {
            w?.fallbackReasons?.let(::addAll)
            if (c?.availability == CellularAvailability.PERMISSION_DENIED) add(RadioFallbackReason.MISSING_LOCATION_PERMISSION)
            if (c?.availability == CellularAvailability.TELEPHONY_UNAVAILABLE) add(RadioFallbackReason.TELEPHONY_UNAVAILABLE)
        }
        return RfSample(
            timestampMs = nowMs,
            elapsedRealtimeMs = elapsedMs,
            wifi = wifiObs,
            cells = cellObs,
            permissionStatus = RadioPermissionStatus(
                wifiGranted = w?.hasPermission == true,
                cellularGranted = c?.availability == CellularAvailability.READY,
                wifiEnabled = w?.wifiEnabled == true,
                fallbackReasons = reasons
            )
        )
    }

    private fun recomputeAggregateState() {
        val wState = wifiEngine.engineState.value
        val cState = cellularEngine.engineState.value
        val next = when {
            wState is EngineState.Running || cState is EngineState.Running -> EngineState.Running
            wState is EngineState.Degraded -> wState
            cState is EngineState.Degraded -> cState
            else -> EngineState.Idle
        }
        updateAggregateState(next)
    }

    private fun updateAggregateState(next: EngineState) {
        if (_state.value == next) return
        _state.value = next
        engineBus.tryEmitEvent(EngineEvent.EngineStateChanged(id, next, System.currentTimeMillis()))
    }
}
