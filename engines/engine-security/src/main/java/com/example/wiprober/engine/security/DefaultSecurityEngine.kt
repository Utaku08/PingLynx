package com.example.wiprober.engine.security

import android.content.Context
import androidx.lifecycle.LifecycleOwner
import com.example.wiprober.core.dispatchers.DefaultDispatcherProvider
import com.example.wiprober.core.dispatchers.DispatcherProvider
import com.example.wiprober.core.engine.DegradeCode
import com.example.wiprober.core.engine.EngineState
import com.example.wiprober.core.oui.OuiLookupRepository
import com.example.wiprober.core.result.AppResult
import com.example.wiprober.core.result.ErrorCode
import com.example.wiprober.core.system.AccessCapability
import com.example.wiprober.core.system.AccessCheckResult
import com.example.wiprober.core.system.RuntimeAccessGuard
import com.example.wiprober.core.system.SafeCoroutineScope
import com.example.wiprober.data.db.NetworkGuardEvent
import com.example.wiprober.engine.bus.BusBleSnapshot
import com.example.wiprober.engine.bus.BusSecuritySummary
import com.example.wiprober.engine.bus.EngineBus
import com.example.wiprober.engine.bus.EngineEvent
import com.example.wiprober.engine.bus.EngineId
import com.example.wiprober.engine.guard.GuardScanConfig
import com.example.wiprober.engine.guard.NetworkGuardEngine
import com.example.wiprober.engine.privacy.BleTrackerDetectorEngine
import com.example.wiprober.engine.privacy.CameraSweepProgress
import com.example.wiprober.engine.privacy.DetectedBleTracker
import com.example.wiprober.engine.privacy.EmfFieldDetector
import com.example.wiprober.engine.privacy.EmfReading
import com.example.wiprober.engine.privacy.EmfSensorController
import com.example.wiprober.engine.privacy.IrCameraController
import com.example.wiprober.engine.privacy.IrFrameAnalysis
import com.example.wiprober.engine.privacy.IrHotspotKernel
import com.example.wiprober.engine.privacy.LocalCameraSweepEngine
import com.example.wiprober.engine.tools.AndroidKeystoreVaultBackend
import com.example.wiprober.engine.tools.InMemoryVaultBackend
import com.example.wiprober.engine.tools.RouterDefaultEntry
import com.example.wiprober.engine.tools.RouterDefaultGuideRepository
import com.example.wiprober.engine.tools.VaultRedactedSummary
import com.example.wiprober.engine.tools.VaultWifiEntry
import com.example.wiprober.engine.tools.WifiPasswordVault
import com.example.wiprober.mapper.engine.MapperSettings
import com.example.wiprober.mapper.engine.tracking.CameraSessionCoordinator
import java.nio.ByteBuffer
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update

/**
 * Default M5 `:engines:engine-security` orchestrator (`EngineContract<SecurityState>`).
 * Consumes M1 (`wifiSnapshot`, `bleSnapshot`) and M2 (`networkSummary`) via [EngineBus],
 * publishes [BusSecuritySummary] & [EngineEvent.SecurityAlertRaised], and keeps zero sibling engine deps.
 */
class DefaultSecurityEngine(
    private val engineBus: EngineBus,
    private val auditor: WifiSecurityAuditor = WifiSecurityAuditor(),
    private val vault: WifiPasswordVault = WifiPasswordVault(InMemoryVaultBackend()),
    private val emfDetector: EmfFieldDetector = EmfFieldDetector(),
    private val irKernel: IrHotspotKernel = IrHotspotKernel(),
    private val cameraSweeper: LocalCameraSweepEngine = LocalCameraSweepEngine(),
    private val accessGuard: RuntimeAccessGuard? = null,
    private val bleController: BleTrackerDetectorEngine? = null,
    private val emfController: EmfSensorController? = null,
    private val irController: IrCameraController? = null,
    private val guardEngine: NetworkGuardEngine? = null,
    private val dispatchers: DispatcherProvider = DefaultDispatcherProvider,
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) : SecurityEngine {

    override val id: String = EngineId.M5_SECURITY.key

    private val _state = MutableStateFlow<EngineState>(EngineState.Idle)
    override val state: StateFlow<EngineState> = _state.asStateFlow()

    private val _data = MutableStateFlow(SecurityState())
    override val data: StateFlow<SecurityState> = _data.asStateFlow()

    private val _rfAudit = MutableStateFlow<SecurityAuditReport?>(null)
    override val rfAudit: StateFlow<SecurityAuditReport?> = _rfAudit.asStateFlow()

    private val _bleTrackers = MutableStateFlow<List<DetectedBleTracker>>(emptyList())
    override val bleTrackers: StateFlow<List<DetectedBleTracker>> = _bleTrackers.asStateFlow()

    private val _emfReading = MutableStateFlow<EmfReading?>(null)
    override val emfReading: StateFlow<EmfReading?> = _emfReading.asStateFlow()

    private val _irAnalysis = MutableStateFlow<IrFrameAnalysis?>(null)
    override val irAnalysis: StateFlow<IrFrameAnalysis?> = _irAnalysis.asStateFlow()

    private val _guardEvents = MutableStateFlow<List<NetworkGuardEvent>>(emptyList())
    override val guardEvents: StateFlow<List<NetworkGuardEvent>> = _guardEvents.asStateFlow()

    private var scope: SafeCoroutineScope? = null
    private var bleJob: Job? = null
    private var emfJob: Job? = null

    override suspend fun start() {
        updateState(EngineState.Starting)
        val activeScope = SafeCoroutineScope("DefaultSecurityEngine", dispatchers.default).also { scope = it }

        activeScope.launchSafe {
            engineBus.wifiSnapshot.collect { snap ->
                if (snap == null) return@collect
                val report = auditWifi(AuditApObservation.fromBusWifiSnapshot(snap), engineBus.activeSettings.value)
                if (report.riskScore >= 50 || report.findings.any { it.severity == FindingSeverity.CRITICAL }) {
                    engineBus.tryEmitEvent(
                        EngineEvent.SecurityAlertRaised(
                            severity = report.riskGrade.name,
                            title = "RF Security Risk ${report.riskScore}/100",
                            detail = report.findings.firstOrNull()?.title ?: "Wi-Fi security anomalies detected",
                            timestampMs = clockMs()
                        )
                    )
                }
            }
        }

        activeScope.launchSafe {
            engineBus.bleSnapshot.collect { snap ->
                if (snap == null) return@collect
                val correlated = correlateBusBle(snap)
                if (correlated.isNotEmpty() && bleJob == null) {
                    _bleTrackers.value = correlated
                    _data.update { it.copy(bleTrackers = correlated, timestampMs = clockMs()) }
                    publishSummary()
                }
            }
        }

        activeScope.launchSafe {
            engineBus.networkSummary.collect { summary ->
                if (summary == null) return@collect
                _data.update { it.copy(activeNetworkIp = summary.activeIp, timestampMs = clockMs()) }
            }
        }

        guardEngine?.let { engine ->
            activeScope.launchSafe {
                engine.observeRecentEvents(100).collect { events ->
                    _guardEvents.value = events
                    _data.update { it.copy(guardEvents = events, timestampMs = clockMs()) }
                    publishSummary()
                }
            }
        }

        updateState(EngineState.Running)
    }

    override suspend fun stop() {
        stopBleTrackerWatch()
        stopEmf()
        irController?.stopSession()
        vaultLock()
        scope?.close()
        scope = null
        updateState(EngineState.Stopped)
    }

    override fun auditWifi(aps: List<AuditApObservation>, settings: MapperSettings): SecurityAuditReport {
        val report = auditor.audit(aps, settings)
        _rfAudit.value = report
        _data.update { it.copy(rfAudit = report, timestampMs = clockMs()) }
        publishSummary()
        return report
    }

    override fun sweepCameras(cidr: String): Flow<CameraSweepProgress> =
        cameraSweeper.sweepLocalSubnetFlow(cidr).onEach { prog ->
            _data.update { it.copy(cameraCandidates = prog.candidates, timestampMs = clockMs()) }
        }

    override fun startBleTrackerWatch() {
        val ctrl = bleController
        val degraded = ctrl?.checkAccess()
            ?: accessGuard?.check(AccessCapability.BLE_SCAN)?.toDegradedOrNull()
            ?: if (ctrl == null) EngineState.Degraded(DegradeCode.HARDWARE_UNAVAILABLE, "BLE tracker controller unavailable", false) else null
        if (degraded != null) {
            _data.update { it.copy(bleDegraded = degraded, timestampMs = clockMs()) }
            return
        }
        val activeScope = scope ?: return
        bleJob?.cancel()
        _data.update { it.copy(bleDegraded = null, timestampMs = clockMs()) }
        bleJob = activeScope.launchSafe {
            ctrl?.observeTrackers()?.collect { list ->
                _bleTrackers.value = list
                _data.update { it.copy(bleTrackers = list, timestampMs = clockMs()) }
                publishSummary()
            }
        }
    }

    override fun stopBleTrackerWatch() {
        bleJob?.cancel()
        bleJob = null
    }

    override fun startEmf() {
        val ctrl = emfController
        val degraded = ctrl?.checkAccess()
            ?: EngineState.Degraded(DegradeCode.HARDWARE_UNAVAILABLE, "Magnetometer sensor (TYPE_MAGNETIC_FIELD) unavailable", false)
        if (ctrl == null || degraded != null) {
            _data.update { it.copy(emfDegraded = degraded, timestampMs = clockMs()) }
            return
        }
        val activeScope = scope ?: return
        emfJob?.cancel()
        _data.update { it.copy(emfDegraded = null, timestampMs = clockMs()) }
        emfJob = activeScope.launchSafe {
            ctrl.observe(emfDetector).collect { reading ->
                _emfReading.value = reading
                _data.update { it.copy(emfReading = reading, timestampMs = clockMs()) }
            }
        }
    }

    override fun stopEmf() {
        emfJob?.cancel()
        emfJob = null
    }

    override fun zeroEmfBaseline() {
        emfDetector.zeroBaseline()
    }

    override suspend fun startIrAnalysis(owner: LifecycleOwner): AppResult<Unit> {
        val ctrl = irController ?: run {
            val degraded = accessGuard?.check(AccessCapability.CAMERA)?.toDegradedOrNull()
                ?: EngineState.Degraded(DegradeCode.HARDWARE_UNAVAILABLE, "IR camera controller unavailable", false)
            _data.update { it.copy(irDegraded = degraded, timestampMs = clockMs()) }
            return AppResult.Failure(ErrorCode.HARDWARE_UNAVAILABLE, degraded.reason, recoverable = degraded.recoverable)
        }
        val res = ctrl.startSession(owner) { frame ->
            _irAnalysis.value = frame
            _data.update { it.copy(irAnalysis = frame, irDegraded = null, timestampMs = clockMs()) }
        }
        if (res is AppResult.Failure) {
            val degCode = when (res.code) {
                ErrorCode.PERMISSION_DENIED -> DegradeCode.PERMISSION_DENIED
                ErrorCode.CAMERA_HAL_BUSY -> DegradeCode.CAMERA_HAL_BUSY
                else -> DegradeCode.HARDWARE_UNAVAILABLE
            }
            _data.update { it.copy(irDegraded = EngineState.Degraded(degCode, res.message, res.recoverable), timestampMs = clockMs()) }
        }
        return res
    }

    override suspend fun stopIrAnalysis() {
        irController?.stopSession()
    }

    override fun analyzeIrFrame(
        yBuffer: ByteBuffer, width: Int, height: Int, rowStride: Int, pixelStride: Int
    ): IrFrameAnalysis = irKernel.analyzeYPlane(yBuffer, width, height, rowStride, pixelStride, clockMs()).also {
        _irAnalysis.value = it
        _data.update { cur -> cur.copy(irAnalysis = it, timestampMs = it.timestampMs) }
    }

    override fun scheduleGuard(config: GuardScanConfig): AppResult<Unit> =
        guardEngine?.schedulePeriodic(config)
            ?: AppResult.Failure(ErrorCode.UNSUPPORTED, "Network Guard unavailable", recoverable = false)

    override fun cancelGuard(): AppResult<Unit> =
        guardEngine?.cancel()
            ?: AppResult.Failure(ErrorCode.UNSUPPORTED, "Network Guard unavailable", recoverable = false)

    override fun runGuardNow(config: GuardScanConfig): AppResult<Unit> =
        guardEngine?.runOnceNow(config)
            ?: AppResult.Failure(ErrorCode.UNSUPPORTED, "Network Guard unavailable", recoverable = false)

    override fun vaultIsPinConfigured(): Boolean = vault.isPinConfigured()
    override fun vaultConfigurePin(pin: String): Boolean = vault.configurePin(pin)

    override fun vaultUnlock(pin: String): Boolean = vault.unlock(pin).also { ok ->
        _data.update { it.copy(vaultUnlocked = ok, timestampMs = clockMs()) }
    }

    override fun vaultLock() {
        vault.lock()
        _data.update { it.copy(vaultUnlocked = false, timestampMs = clockMs()) }
    }

    override fun vaultListEntries(): List<VaultWifiEntry>? = vault.listEntries()
    override fun vaultSaveEntry(entry: VaultWifiEntry): Boolean = vault.upsertEntry(entry)
    override fun vaultDeleteEntry(id: String): Boolean = vault.deleteEntry(id)
    override fun vaultRedactedSummaries(): List<VaultRedactedSummary> = vault.exportRedactedSummaries()

    override fun queryRouterGuide(query: String, regionTag: String?): List<RouterDefaultEntry> =
        RouterDefaultGuideRepository.search(query, regionTag)

    private fun correlateBusBle(snapshot: BusBleSnapshot): List<DetectedBleTracker> =
        bleController?.ingestBusBleSnapshot(snapshot).orEmpty()

    private fun publishSummary() {
        val audit = _rfAudit.value
        val trackers = _bleTrackers.value
        val events = _guardEvents.value
        val alertCount = (audit?.findings?.size ?: 0) + events.count { !it.acknowledged }
        val severity = when {
            audit?.riskGrade == RiskGrade.CRITICAL -> "CRITICAL"
            audit?.riskGrade == RiskGrade.HIGH -> "HIGH"
            events.any { !it.acknowledged && it.severity.name == "ALERT" } -> "ALERT"
            audit?.riskGrade == RiskGrade.MODERATE || trackers.any { it.isSeparatedFromOwner } -> "MODERATE"
            else -> "OK"
        }
        engineBus.publishSecurity(
            BusSecuritySummary(
                alertCount = alertCount,
                unknownDeviceCount = events.count { it.eventType.name == "UNKNOWN_DEVICE_JOINED" && !it.acknowledged },
                trackerSuspectCount = trackers.count { it.isSeparatedFromOwner },
                highestSeverity = severity,
                timestampMs = clockMs(),
                riskScore = audit?.riskScore ?: 0,
                riskGrade = audit?.riskGrade?.name ?: "LOW",
                auditedApCount = audit?.auditedApCount ?: 0,
                criticalOrHighCount = audit?.findings?.count { it.severity.rank >= FindingSeverity.HIGH.rank } ?: 0,
                topFindings = audit?.findings?.sortedByDescending { it.severity.rank }?.take(3)
                    ?.map { "${it.severity}: ${it.title}" }.orEmpty()
            )
        )
    }

    private fun updateState(next: EngineState) {
        _state.value = next
        engineBus.tryEmitEvent(EngineEvent.EngineStateChanged(id, next, clockMs()))
    }

    companion object {
        /** Android factory wiring Keystore AES-256-GCM vault, shared [CameraSessionCoordinator], and unified DB guard. */
        fun create(
            context: Context,
            engineBus: EngineBus,
            cameraCoordinator: CameraSessionCoordinator,
            dispatchers: DispatcherProvider = DefaultDispatcherProvider
        ): DefaultSecurityEngine {
            val appCtx = context.applicationContext
            val guard = RuntimeAccessGuard(appCtx)
            val ouiRepo = runCatching { OuiLookupRepository.getInstance(appCtx) }.getOrNull()
            return DefaultSecurityEngine(
                engineBus = engineBus,
                auditor = WifiSecurityAuditor(ouiRepo),
                vault = WifiPasswordVault(AndroidKeystoreVaultBackend(appCtx)),
                emfDetector = EmfFieldDetector(),
                irKernel = IrHotspotKernel(),
                cameraSweeper = LocalCameraSweepEngine(dispatchers),
                accessGuard = guard,
                bleController = BleTrackerDetectorEngine(appCtx, guard),
                emfController = EmfSensorController(appCtx),
                irController = IrCameraController(appCtx, cameraCoordinator, guard, dispatchers),
                guardEngine = NetworkGuardEngine(appCtx, dispatchers),
                dispatchers = dispatchers
            )
        }
    }
}
