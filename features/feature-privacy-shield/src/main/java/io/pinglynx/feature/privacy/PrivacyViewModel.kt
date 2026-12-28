package io.pinglynx.feature.privacy

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import com.example.wiprober.core.engine.DegradeCode
import com.example.wiprober.core.engine.EngineState
import com.example.wiprober.core.result.AppResult
import com.example.wiprober.core.result.ErrorCode
import com.example.wiprober.core.result.runSafe
import com.example.wiprober.core.system.SafeCoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * UDF ViewModel for `:features:feature-privacy-shield` backed exclusively by pure JVM ports.
 * Manages all 5 Privacy Shield tabs plus passive RF security auditing with isolated per-tab
 * degradation states (`bleDegraded`, `emfDegraded`, `irDegraded`).
 */
class PrivacyViewModel(
    private val deps: PrivacyDependencies,
    initialCidr: String = ""
) : ViewModel() {

    private val scope = SafeCoroutineScope(tag = "PrivacyViewModel", dispatcher = deps.ioDispatcher)
    private val _state = MutableStateFlow(PrivacyUiState(activeCidr = initialCidr.trim()))
    val state: StateFlow<PrivacyUiState> = _state.asStateFlow()

    private var cameraSweepJob: Job? = null
    private var bleCollectJob: Job? = null
    private var emfCollectJob: Job? = null
    private var irCollectJob: Job? = null
    private var rfAuditJob: Job? = null

    init {
        scope.launchSafe { deps.bleTracker.degraded.collect { d -> _state.update { it.copy(bleDegraded = d) } } }
        scope.launchSafe { deps.emfSensor.degraded.collect { d -> _state.update { it.copy(emfDegraded = d) } } }
        scope.launchSafe { deps.irCamera.degraded.collect { d -> _state.update { it.copy(irDegraded = d) } } }
    }

    fun selectTab(tab: PrivacyTab) {
        _state.update { it.copy(activeTab = tab) }
    }

    fun updateActiveCidr(cidr: String) {
        _state.update { it.copy(activeCidr = cidr.trim()) }
    }

    fun startCameraSweep(cidr: String = _state.value.activeCidr) {
        val target = cidr.trim()
        if (target.isEmpty()) {
            _state.update {
                it.copy(isSweepingCameras = false, cameraError = "CIDR local requis (ex: 192.168.1.0/24)")
            }
            return
        }
        cameraSweepJob?.cancel()
        _state.update {
            it.copy(
                activeCidr = target,
                isSweepingCameras = true,
                cameraError = null,
                cameraProgress = PrivacyCameraSweepProgress(0, 0, emptyList(), isComplete = false)
            )
        }
        cameraSweepJob = scope.launchSafe(
            onFailure = { e ->
                _state.update { it.copy(isSweepingCameras = false, cameraError = e.message ?: "Échec du scan caméras") }
            }
        ) {
            deps.cameraSweep.sweep(target)
                .catch { e ->
                    if (e is CancellationException) throw e
                    _state.update { it.copy(isSweepingCameras = false, cameraError = e.message ?: "Erreur scan caméras") }
                }
                .collect { progress ->
                    _state.update {
                        it.copy(cameraProgress = progress, isSweepingCameras = !progress.isComplete, cameraError = progress.error)
                    }
                }
        }
    }

    fun stopCameraSweep() {
        cameraSweepJob?.cancel()
        cameraSweepJob = null
        _state.update { it.copy(isSweepingCameras = false) }
    }

    fun startBleWatch() {
        when (val startResult = runSafe(ErrorCode.HARDWARE_UNAVAILABLE) { deps.bleTracker.start() }.flatMap { it }) {
            is AppResult.Success -> {
                if (bleCollectJob?.isActive != true) {
                    bleCollectJob = scope.launchSafe(
                        onFailure = { e ->
                            _state.update {
                                it.copy(
                                    isBleWatching = false,
                                    bleDegraded = EngineState.Degraded(DegradeCode.INTERNAL_ERROR, e.message ?: "Erreur flux BLE")
                                )
                            }
                        }
                    ) {
                        deps.bleTracker.observeTrackers().collect { trackers ->
                            _state.update { current ->
                                val validKey = current.selectedTrackerKey
                                    ?.takeIf { key -> trackers.any { it.trackerKey == key } }
                                    ?: trackers.firstOrNull()?.trackerKey
                                current.copy(bleTrackers = trackers, selectedTrackerKey = validKey, isBleWatching = true)
                            }
                        }
                    }
                }
                _state.update { it.copy(isBleWatching = true) }
            }
            is AppResult.Failure -> _state.update {
                it.copy(
                    isBleWatching = false,
                    bleDegraded = EngineState.Degraded(startResult.code.toDegradeCode(), startResult.message, startResult.recoverable)
                )
            }
        }
    }

    fun stopBleWatch() {
        bleCollectJob?.cancel()
        bleCollectJob = null
        runSafe { deps.bleTracker.stop() }
        _state.update { it.copy(isBleWatching = false) }
    }

    fun selectTracker(trackerKey: String?) {
        _state.update { it.copy(selectedTrackerKey = trackerKey) }
    }

    fun startEmf() {
        if (emfCollectJob?.isActive == true) return
        _state.update { it.copy(isEmfActive = true) }
        emfCollectJob = scope.launchSafe(
            onFailure = { e ->
                _state.update {
                    it.copy(
                        isEmfActive = false,
                        emfDegraded = EngineState.Degraded(DegradeCode.HARDWARE_UNAVAILABLE, e.message ?: "Capteur EMF indisponible")
                    )
                }
            }
        ) {
            deps.emfSensor.observeReadings()
                .catch { e ->
                    if (e is CancellationException) throw e
                    _state.update {
                        it.copy(
                            isEmfActive = false,
                            emfDegraded = EngineState.Degraded(DegradeCode.HARDWARE_UNAVAILABLE, e.message ?: "Erreur lecture EMF")
                        )
                    }
                }
                .collect { reading ->
                    _state.update { current ->
                        current.copy(
                            emfReading = reading,
                            emfHistoryUt = (current.emfHistoryUt + reading.magnitudeUt).takeLast(MAX_EMF_HISTORY),
                            isEmfActive = true
                        )
                    }
                }
        }
    }

    fun stopEmf() {
        emfCollectJob?.cancel()
        emfCollectJob = null
        runSafe { deps.emfSensor.stop() }
        _state.update { it.copy(isEmfActive = false) }
    }

    fun zeroEmfBaseline() {
        runSafe { deps.emfSensor.zeroBaseline() }
    }

    fun resetEmfPeak() {
        runSafe { deps.emfSensor.resetPeak() }
    }

    fun startIr() {
        irCollectJob?.cancel()
        irCollectJob = scope.launchSafe(
            onFailure = { e ->
                _state.update {
                    it.copy(
                        isIrActive = false,
                        irDegraded = EngineState.Degraded(DegradeCode.CAMERA_HAL_BUSY, e.message ?: "Caméra IR indisponible")
                    )
                }
            }
        ) {
            when (val res = deps.irCamera.start()) {
                is AppResult.Success -> {
                    _state.update { it.copy(isIrActive = true) }
                    deps.irCamera.observeFrames().collect { frame ->
                        _state.update { it.copy(irFrame = frame, isIrActive = true) }
                    }
                }
                is AppResult.Failure -> _state.update {
                    it.copy(
                        isIrActive = false,
                        irDegraded = EngineState.Degraded(res.code.toDegradeCode(), res.message, res.recoverable)
                    )
                }
            }
        }
    }

    fun stopIr() {
        irCollectJob?.cancel()
        irCollectJob = null
        _state.update { it.copy(isIrActive = false) }
        scope.launchSafe { withContext(NonCancellable) { deps.irCamera.stop() } }
    }

    fun toggleChecklistItem(index: Int) {
        if (index < 0) return
        _state.update { current ->
            val next = if (index in current.checkedChecklistIndices) current.checkedChecklistIndices - index
            else current.checkedChecklistIndices + index
            current.copy(checkedChecklistIndices = next)
        }
    }

    fun selectAuditBand(band: PrivacyAuditBand) {
        _state.update { it.copy(rfAuditBand = band) }
    }

    fun runRfAudit(band: PrivacyAuditBand = _state.value.rfAuditBand) {
        rfAuditJob?.cancel()
        _state.update { it.copy(rfAuditBand = band, isAuditingRf = true, rfAuditError = null) }
        rfAuditJob = scope.launchSafe(
            onFailure = { e ->
                _state.update { it.copy(isAuditingRf = false, rfAuditError = e.message ?: "Échec de l'audit RF") }
            }
        ) {
            when (val res = deps.rfAudit.runAudit(band)) {
                is AppResult.Success -> _state.update {
                    it.copy(rfAuditReport = res.value, isAuditingRf = false, rfAuditError = null)
                }
                is AppResult.Failure -> _state.update {
                    it.copy(isAuditingRf = false, rfAuditError = res.message)
                }
            }
        }
    }

    /** Stops all active tab operations and releases port resources without blocking the caller. */
    fun stop() {
        val hadIr = _state.value.isIrActive || irCollectJob != null
        listOf(cameraSweepJob, bleCollectJob, emfCollectJob, irCollectJob, rfAuditJob).forEach { it?.cancel() }
        cameraSweepJob = null; bleCollectJob = null; emfCollectJob = null; irCollectJob = null; rfAuditJob = null

        runSafe { deps.bleTracker.stop() }
        runSafe { deps.emfSensor.stop() }
        if (hadIr) {
            CoroutineScope(deps.ioDispatcher + SupervisorJob()).launch(NonCancellable) {
                runSafe { deps.irCamera.stop() }
            }
        }

        _state.update {
            it.copy(isSweepingCameras = false, isBleWatching = false, isEmfActive = false, isIrActive = false, isAuditingRf = false)
        }
    }

    override fun onCleared() {
        stop()
        scope.close()
        super.onCleared()
    }

    companion object {
        const val MAX_EMF_HISTORY: Int = 96

        fun factory(deps: PrivacyDependencies, initialCidr: String = ""): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    require(modelClass.isAssignableFrom(PrivacyViewModel::class.java)) {
                        "Unsupported ViewModel class: ${modelClass.name}"
                    }
                    return PrivacyViewModel(deps, initialCidr) as T
                }
            }
    }
}

private fun ErrorCode.toDegradeCode(): DegradeCode = when (this) {
    ErrorCode.PERMISSION_DENIED, ErrorCode.SECURITY_EXCEPTION -> DegradeCode.PERMISSION_DENIED
    ErrorCode.OS_TOGGLE_OFF -> DegradeCode.OS_TOGGLE_OFF
    ErrorCode.HARDWARE_UNAVAILABLE -> DegradeCode.HARDWARE_UNAVAILABLE
    ErrorCode.THROTTLED -> DegradeCode.THROTTLED
    ErrorCode.CAMERA_HAL_BUSY -> DegradeCode.CAMERA_HAL_BUSY
    ErrorCode.IO_FAILURE -> DegradeCode.IO_ERROR
    ErrorCode.UNSUPPORTED -> DegradeCode.SDK_UNSUPPORTED
    else -> DegradeCode.INTERNAL_ERROR
}
