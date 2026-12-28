package io.pinglynx.feature.sysadmin

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import com.example.wiprober.core.engine.DegradeCode
import com.example.wiprober.core.engine.EngineState
import com.example.wiprober.core.result.AppResult
import com.example.wiprober.core.system.SafeCoroutineScope
import java.util.Locale
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Manages stateless/utility sysadmin tools: 24-item Hub search/filter, VLSM/PoE/RF calculators,
 * offline Wi-Fi QR encoder/parser/matrix + redaction, Router Guide search, and PCAPdroid bridge.
 */
class SysadminUtilitiesViewModel(
    private val deps: SysadminDependencies
) : ViewModel() {

    private val scope = SafeCoroutineScope(
        tag = "SysadminUtilitiesVM",
        dispatcher = deps.dispatchers.mainImmediate,
        onError = { err ->
            _uiState.update {
                it.copy(
                    engineState = EngineState.Degraded(
                        code = DegradeCode.INTERNAL_ERROR,
                        reason = err.message ?: "Unexpected utility error"
                    ),
                    message = err.message
                )
            }
        }
    )

    private val _uiState = MutableStateFlow(
        SysadminUtilitiesUiState(
            routerEntries = deps.routerGuidePort.search(""),
            pcapStatus = deps.pcapBridgePort.availability()
        )
    )
    val uiState: StateFlow<SysadminUtilitiesUiState> = _uiState.asStateFlow()

    fun updateToolQuery(query: String) {
        _uiState.update { state ->
            state.copy(
                toolQuery = query,
                filteredTools = filterTools(state.allTools, query, state.selectedSection)
            )
        }
    }

    fun selectToolSection(section: SysadminToolSection?) {
        _uiState.update { state ->
            state.copy(
                selectedSection = section,
                filteredTools = filterTools(state.allTools, state.toolQuery, section)
            )
        }
    }

    fun selectCalcTab(tab: SysadminCalcTab) {
        _uiState.update { it.copy(calcTab = tab, calcError = null) }
    }

    fun calculateVlsm(cidr: String) {
        when (val res = deps.calculatorPort.computeVlsm(cidr.trim())) {
            is AppResult.Success -> _uiState.update {
                it.copy(calcTab = SysadminCalcTab.VLSM, vlsmResult = res.value, calcError = null)
            }
            is AppResult.Failure -> _uiState.update { it.copy(calcError = res.message) }
        }
    }

    fun calculatePoe(standard: String, budgetWatts: Double, loadsWatts: List<Double>) {
        when (val res = deps.calculatorPort.computePoe(standard, budgetWatts, loadsWatts)) {
            is AppResult.Success -> _uiState.update {
                it.copy(calcTab = SysadminCalcTab.POE, poeResult = res.value, calcError = null)
            }
            is AppResult.Failure -> _uiState.update { it.copy(calcError = res.message) }
        }
    }

    fun calculateRf(distanceMeters: Double, frequencyMhz: Double) {
        when (val res = deps.calculatorPort.computeRf(distanceMeters, frequencyMhz)) {
            is AppResult.Success -> _uiState.update {
                it.copy(calcTab = SysadminCalcTab.RF, rfResult = res.value, calcError = null)
            }
            is AppResult.Failure -> _uiState.update { it.copy(calcError = res.message) }
        }
    }

    fun encodeWifiQr(payload: WifiQrPayload) {
        when (val res = deps.wifiQrPort.encode(payload)) {
            is AppResult.Success -> {
                val encoded = res.value
                val matrix = runCatching { WifiQrMatrixEncoder.encode(encoded).toList() }
                if (matrix.isSuccess) {
                    _uiState.update {
                        it.copy(
                            qrPayload = payload,
                            qrEncodedText = encoded,
                            qrRedactedPreview = deps.wifiQrPort.redact(payload),
                            qrMatrix = matrix.getOrThrow(),
                            qrError = null
                        )
                    }
                } else {
                    _uiState.update {
                        it.copy(
                            qrPayload = payload,
                            qrEncodedText = encoded,
                            qrRedactedPreview = deps.wifiQrPort.redact(payload),
                            qrMatrix = emptyList(),
                            qrError = matrix.exceptionOrNull()?.message ?: "QR matrix encoding failed"
                        )
                    }
                }
            }
            is AppResult.Failure -> _uiState.update { it.copy(qrError = res.message, qrMatrix = emptyList()) }
        }
    }

    fun parseWifiQr(raw: String) {
        when (val res = deps.wifiQrPort.parse(raw)) {
            is AppResult.Success -> {
                val payload = res.value
                _uiState.update {
                    it.copy(
                        qrPayload = payload,
                        qrEncodedText = raw,
                        qrRedactedPreview = deps.wifiQrPort.redact(payload),
                        qrError = null
                    )
                }
            }
            is AppResult.Failure -> _uiState.update { it.copy(qrError = res.message) }
        }
    }

    fun clearWifiQr() {
        _uiState.update {
            it.copy(
                qrPayload = null,
                qrEncodedText = null,
                qrRedactedPreview = null,
                qrMatrix = emptyList(),
                qrError = null
            )
        }
    }

    fun searchRouters(query: String) {
        _uiState.update {
            it.copy(
                routerQuery = query,
                routerEntries = deps.routerGuidePort.search(query)
            )
        }
    }

    fun refreshPcapStatus() {
        _uiState.update { it.copy(pcapStatus = deps.pcapBridgePort.availability(), message = null) }
    }

    fun launchPcapCapture(targetFilter: String = "") {
        val status = deps.pcapBridgePort.availability()
        if (!status.installed) {
            _uiState.update {
                it.copy(
                    pcapStatus = status,
                    pcapLaunched = false,
                    message = "PCAPdroid is not installed"
                )
            }
            return
        }
        scope.launchSafe(deps.dispatchers.io) {
            when (val res = deps.pcapBridgePort.launchCapture(targetFilter)) {
                is AppResult.Success -> _uiState.update {
                    it.copy(pcapStatus = status, pcapLaunched = true, message = null)
                }
                is AppResult.Failure -> _uiState.update {
                    it.copy(pcapStatus = status, pcapLaunched = false, message = res.message)
                }
            }
        }
    }

    override fun onCleared() {
        scope.close()
        super.onCleared()
    }

    private fun filterTools(
        items: List<SysadminToolItem>,
        query: String,
        section: SysadminToolSection?
    ): List<SysadminToolItem> {
        val q = query.trim().lowercase(Locale.ROOT)
        return items.filter { item ->
            (section == null || item.section == section) &&
                (q.isEmpty() ||
                    item.title.lowercase(Locale.ROOT).contains(q) ||
                    item.subtitle.lowercase(Locale.ROOT).contains(q) ||
                    item.section.label.lowercase(Locale.ROOT).contains(q))
        }
    }

    companion object {
        fun factory(deps: SysadminDependencies): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    if (modelClass.isAssignableFrom(SysadminUtilitiesViewModel::class.java)) {
                        return SysadminUtilitiesViewModel(deps) as T
                    }
                    throw IllegalArgumentException("Unknown ViewModel class: ${modelClass.name}")
                }
            }
    }
}
