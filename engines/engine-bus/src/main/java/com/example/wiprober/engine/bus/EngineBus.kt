package com.example.wiprober.engine.bus

import com.example.wiprober.core.engine.EngineContract
import com.example.wiprober.core.engine.EngineState
import com.example.wiprober.mapper.engine.MapperSettings
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Pure-JVM reactive hub (`M0`) decoupling engine producers (`M1..M5`) from consumers
 * (`M4`, `M6`, `M7`, `F1..F10`). Zero Android SDK imports; zero circular references.
 */
interface EngineBus {
    val wifiSnapshot: StateFlow<BusWifiSnapshot?>
    val cellularSnapshot: StateFlow<BusCellularSnapshot?>
    val bleSnapshot: StateFlow<BusBleSnapshot?>
    val trackingPose: StateFlow<BusPose2D>
    val trackingStatus: StateFlow<BusTrackingStatus>
    val gpsAnchors: StateFlow<List<BusGpsAnchor>>
    val preflightSummary: StateFlow<BusPreflightSummary?>
    val networkSummary: StateFlow<BusNetworkSummary?>
    val spatialSummary: StateFlow<BusSpatialSummary?>
    val securitySummary: StateFlow<BusSecuritySummary?>
    val activeSettings: StateFlow<MapperSettings>
    val events: SharedFlow<EngineEvent>

    fun publishWifi(snapshot: BusWifiSnapshot)
    fun publishCellular(snapshot: BusCellularSnapshot)
    fun publishBle(snapshot: BusBleSnapshot)
    fun publishPose(pose: BusPose2D, status: BusTrackingStatus)
    fun publishGpsAnchor(anchor: BusGpsAnchor)
    fun clearGpsAnchors()
    fun publishPreflight(summary: BusPreflightSummary)
    fun publishNetwork(summary: BusNetworkSummary)
    fun publishSpatial(summary: BusSpatialSummary)
    fun publishSecurity(summary: BusSecuritySummary)
    fun publishSettings(settings: MapperSettings)
    fun tryEmitEvent(event: EngineEvent): Boolean
    fun reset()
}

/**
 * Default lock-free [EngineBus] implementation with bounded event buffer (`64`, `DROP_OLDEST`).
 * `publishPose` performs zero heap allocations on the hot tracking loop.
 */
class DefaultEngineBus(
    initialSettings: MapperSettings = MapperSettings()
) : EngineBus, EngineContract<EngineBusStatus> {

    override val id: String = EngineId.M0_BUS.key

    private val _state = MutableStateFlow<EngineState>(EngineState.Idle)
    override val state: StateFlow<EngineState> = _state.asStateFlow()

    private val _data = MutableStateFlow(EngineBusStatus())
    override val data: StateFlow<EngineBusStatus> = _data.asStateFlow()

    private val _wifi = MutableStateFlow<BusWifiSnapshot?>(null)
    override val wifiSnapshot: StateFlow<BusWifiSnapshot?> = _wifi.asStateFlow()

    private val _cellular = MutableStateFlow<BusCellularSnapshot?>(null)
    override val cellularSnapshot: StateFlow<BusCellularSnapshot?> = _cellular.asStateFlow()

    private val _ble = MutableStateFlow<BusBleSnapshot?>(null)
    override val bleSnapshot: StateFlow<BusBleSnapshot?> = _ble.asStateFlow()

    private val _pose = MutableStateFlow(BusPose2D())
    override val trackingPose: StateFlow<BusPose2D> = _pose.asStateFlow()

    private val _trackingStatus = MutableStateFlow(BusTrackingStatus())
    override val trackingStatus: StateFlow<BusTrackingStatus> = _trackingStatus.asStateFlow()

    private val _gpsAnchors = MutableStateFlow<List<BusGpsAnchor>>(emptyList())
    override val gpsAnchors: StateFlow<List<BusGpsAnchor>> = _gpsAnchors.asStateFlow()

    private val _preflight = MutableStateFlow<BusPreflightSummary?>(null)
    override val preflightSummary: StateFlow<BusPreflightSummary?> = _preflight.asStateFlow()

    private val _network = MutableStateFlow<BusNetworkSummary?>(null)
    override val networkSummary: StateFlow<BusNetworkSummary?> = _network.asStateFlow()

    private val _spatial = MutableStateFlow<BusSpatialSummary?>(null)
    override val spatialSummary: StateFlow<BusSpatialSummary?> = _spatial.asStateFlow()

    private val _security = MutableStateFlow<BusSecuritySummary?>(null)
    override val securitySummary: StateFlow<BusSecuritySummary?> = _security.asStateFlow()

    private val _settings = MutableStateFlow(initialSettings)
    override val activeSettings: StateFlow<MapperSettings> = _settings.asStateFlow()

    private val _events = MutableSharedFlow<EngineEvent>(
        replay = 0,
        extraBufferCapacity = EVENT_BUFFER_CAPACITY,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    override val events: SharedFlow<EngineEvent> = _events.asSharedFlow()

    private val eventCounter = AtomicLong(0L)
    private val poseCounter = AtomicLong(0L)

    override suspend fun start() {
        _state.value = EngineState.Running
        updateStatus()
    }

    override suspend fun stop() {
        _state.value = EngineState.Stopped
        updateStatus()
    }

    override fun publishWifi(snapshot: BusWifiSnapshot) {
        _wifi.value = snapshot
    }

    override fun publishCellular(snapshot: BusCellularSnapshot) {
        _cellular.value = snapshot
    }

    override fun publishBle(snapshot: BusBleSnapshot) {
        _ble.value = snapshot
    }

    override fun publishPose(pose: BusPose2D, status: BusTrackingStatus) {
        _pose.value = pose
        _trackingStatus.value = status
        poseCounter.incrementAndGet()
    }

    override fun publishGpsAnchor(anchor: BusGpsAnchor) {
        _gpsAnchors.value = (_gpsAnchors.value + anchor).takeLast(MAX_GPS_ANCHORS)
    }

    override fun clearGpsAnchors() {
        _gpsAnchors.value = emptyList()
    }

    override fun publishPreflight(summary: BusPreflightSummary) {
        _preflight.value = summary
    }

    override fun publishNetwork(summary: BusNetworkSummary) {
        _network.value = summary
    }

    override fun publishSpatial(summary: BusSpatialSummary) {
        _spatial.value = summary
    }

    override fun publishSecurity(summary: BusSecuritySummary) {
        _security.value = summary
    }

    override fun publishSettings(settings: MapperSettings) {
        _settings.value = settings
    }

    override fun tryEmitEvent(event: EngineEvent): Boolean {
        val emitted = _events.tryEmit(event)
        if (emitted) eventCounter.incrementAndGet()
        return emitted
    }

    override fun reset() {
        _wifi.value = null
        _cellular.value = null
        _ble.value = null
        _pose.value = BusPose2D()
        _trackingStatus.value = BusTrackingStatus()
        _gpsAnchors.value = emptyList()
        _preflight.value = null
        _network.value = null
        _spatial.value = null
        _security.value = null
        eventCounter.set(0L)
        poseCounter.set(0L)
        _data.value = EngineBusStatus()
    }

    private fun updateStatus() {
        _data.value = EngineBusStatus(
            activeSubscribers = _events.subscriptionCount.value,
            totalEventsEmitted = eventCounter.get(),
            poseUpdates = poseCounter.get()
        )
    }

    companion object {
        const val EVENT_BUFFER_CAPACITY = 64
        const val MAX_GPS_ANCHORS = 32
    }
}
