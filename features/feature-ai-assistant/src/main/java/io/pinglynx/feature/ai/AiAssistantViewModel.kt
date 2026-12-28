package io.pinglynx.feature.ai

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import com.example.wiprober.core.engine.DegradeCode
import com.example.wiprober.core.engine.EngineState
import com.example.wiprober.core.result.AppResult
import com.example.wiprober.core.result.ErrorCode
import com.example.wiprober.core.result.runSafe
import com.example.wiprober.core.system.SafeCoroutineScope
import com.example.wiprober.mapper.engine.MapperSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * ViewModel driving Smart Diagnose (A–F), streaming AI chat, privacy gating, and bounded history.
 * Uses [SafeCoroutineScope] and never stores or logs raw API keys.
 */
class AiAssistantViewModel(
    private val deps: AiAssistantDependencies,
    initialSettings: MapperSettings = MapperSettings()
) : ViewModel() {

    private val scope = SafeCoroutineScope("AiAssistantViewModel", deps.dispatchers.main)

    private val _state = MutableStateFlow(
        AiAssistantUiState(
            privacyConfig = AiPrivacyConfig(
                backend = initialSettings.aiBackend,
                baseUrl = initialSettings.ollamaBaseUrl,
                modelName = initialSettings.aiModelName,
                anonymizeIdentifiers = initialSettings.aiAnonymizeIdentifiers,
                autoRunTools = initialSettings.aiAutoRunTools
            )
        )
    )
    val state: StateFlow<AiAssistantUiState> = _state.asStateFlow()

    private var activeJob: Job? = null

    init {
        loadInitialHistory()
        refreshApiKeyStatus()
    }

    private fun loadInitialHistory() {
        val port = deps.historyPort ?: return
        scope.launchSafe {
            when (val result = port.loadRecent(AiAssistantLimits.MAX_HISTORY_MESSAGES)) {
                is AppResult.Success -> {
                    val bounded = result.value.takeLast(AiAssistantLimits.MAX_HISTORY_MESSAGES)
                    if (bounded.isNotEmpty()) _state.update { it.copy(messages = bounded) }
                }
                is AppResult.Failure -> _state.update {
                    it.copy(statusBanner = AiMarkdownFormatter.redactSecrets(result.message))
                }
            }
        }
    }

    fun refreshApiKeyStatus() {
        val port = deps.apiKeyStatusPort ?: return
        scope.launchSafe {
            val backend = _state.value.privacyConfig.backend
            val configured = if (backend.requiresApiKey) {
                runSafe(ErrorCode.IO_FAILURE) { port.hasApiKey(backend) }.getOrNull() ?: false
            } else {
                false
            }
            _state.update { it.copy(privacyConfig = it.privacyConfig.copy(hasApiKeyConfigured = configured)) }
        }
    }

    fun syncSettings(settings: MapperSettings) {
        _state.update {
            it.copy(
                privacyConfig = it.privacyConfig.copy(
                    backend = settings.aiBackend,
                    baseUrl = settings.ollamaBaseUrl,
                    modelName = settings.aiModelName,
                    anonymizeIdentifiers = settings.aiAnonymizeIdentifiers,
                    autoRunTools = settings.aiAutoRunTools,
                    hasApiKeyConfigured = false
                )
            )
        }
        refreshApiKeyStatus()
    }

    fun onInputChange(text: String) {
        _state.update { it.copy(inputText = text.take(AiAssistantLimits.MAX_INPUT_CHARS), errorMessage = null) }
    }

    fun toggleAnonymizeIdentifiers() {
        _state.update {
            it.copy(privacyConfig = it.privacyConfig.copy(anonymizeIdentifiers = !it.privacyConfig.anonymizeIdentifiers))
        }
    }

    fun runSmartDiagnose() {
        if (_state.value.isRunning) return
        activeJob?.cancel()
        activeJob = scope.launchSafe(onFailure = ::handleUnexpectedFailure) {
            val config = resolveConfigWithKeyCheck() ?: return@launchSafe
            _state.update {
                it.copy(
                    isRunning = true, isStreaming = false,
                    phase = AiAssistantPhase.RUNNING_TOOLS, phaseLabel = "Diagnostic réseau en cours...",
                    diagnoseStepIndex = 0, diagnoseTotalSteps = 0, liveTelemetryCards = emptyList(),
                    engineState = EngineState.Starting, errorMessage = null, statusBanner = null
                )
            }
            deps.diagnosePort.runDiagnose(config).collect { event ->
                when (event) {
                    is AiDiagnoseEvent.StepChanged -> _state.update {
                        it.copy(
                            diagnoseStepIndex = event.stepIndex,
                            diagnoseTotalSteps = event.totalSteps,
                            phaseLabel = event.label,
                            engineState = EngineState.Running
                        )
                    }
                    is AiDiagnoseEvent.TelemetryEmitted -> appendTelemetryCard(event.card)
                    is AiDiagnoseEvent.Completed -> _state.update {
                        it.copy(
                            isRunning = false, phase = AiAssistantPhase.COMPLETED, phaseLabel = "Diagnostic terminé",
                            lastDiagnoseReport = event.report, liveTelemetryCards = emptyList(),
                            engineState = if (event.report.fellBackToLocal) {
                                EngineState.Degraded(DegradeCode.IO_ERROR, "Diagnostic réalisé en mode expert local (fallback).")
                            } else {
                                EngineState.Running
                            }
                        )
                    }
                    is AiDiagnoseEvent.Degraded -> applyDegraded(event.state)
                    is AiDiagnoseEvent.Failed -> applyError(event.message)
                }
            }
        }
    }

    fun sendQuery(prompt: String = _state.value.inputText) {
        val clean = prompt.trim().take(AiAssistantLimits.MAX_INPUT_CHARS)
        if (clean.isEmpty() || _state.value.isRunning) return
        activeJob?.cancel()
        activeJob = scope.launchSafe(onFailure = ::handleUnexpectedFailure) {
            val config = resolveConfigWithKeyCheck() ?: return@launchSafe
            val anonMode = config.effectiveAnonymizationMode()
            val userMsg = AiChatMessage(
                role = AiChatRole.USER,
                text = AiMarkdownFormatter.redactSecrets(clean),
                anonymizationMode = anonMode,
                timestampMs = deps.clock.now()
            )
            _state.update {
                it.copy(
                    messages = (it.messages + userMsg).takeLast(AiAssistantLimits.MAX_HISTORY_MESSAGES),
                    inputText = "", isRunning = true, isStreaming = false,
                    streamingBuffer = "", streamTruncated = false,
                    phase = AiAssistantPhase.INITIALIZING, phaseLabel = "Initialisation...",
                    liveTelemetryCards = emptyList(), engineState = EngineState.Starting,
                    errorMessage = null, statusBanner = null
                )
            }
            deps.historyPort?.append(userMsg)
            deps.chatPort.ask(clean, config, anonMode).collect(::handleChatEvent)
        }
    }

    fun stop() {
        activeJob?.cancel()
        activeJob = null
        _state.update {
            it.copy(
                isRunning = false, isStreaming = false,
                phase = AiAssistantPhase.IDLE, phaseLabel = "Arrêté",
                liveTelemetryCards = emptyList(),
                engineState = if (it.engineState is EngineState.Degraded) it.engineState else EngineState.Stopped
            )
        }
    }

    fun exportLastDiagnoseMarkdown() {
        val report = _state.value.lastDiagnoseReport ?: return
        val sharePort = deps.markdownSharePort ?: return
        scope.launchSafe {
            val markdown = AiMarkdownFormatter.formatSmartDiagnoseMarkdown(report, redact = true)
            when (val result = sharePort.shareMarkdown("PingLynx Smart Diagnose", markdown)) {
                is AppResult.Success -> _state.update { it.copy(statusBanner = "Rapport Markdown exporté.") }
                is AppResult.Failure -> _state.update { it.copy(errorMessage = AiMarkdownFormatter.redactSecrets(result.message)) }
            }
        }
    }

    fun openRecommendedTool(tool: AiRecommendedTool, callbacks: AiAssistantNavigationCallbacks) {
        callbacks.onOpenTool(tool)
    }

    fun clearHistory() {
        stop()
        scope.launchSafe {
            deps.historyPort?.clearAll()
            _state.update {
                it.copy(
                    messages = emptyList(), streamingBuffer = "", streamTruncated = false,
                    liveTelemetryCards = emptyList(), errorMessage = null, statusBanner = null
                )
            }
        }
    }

    override fun onCleared() {
        stop()
        scope.close()
        super.onCleared()
    }

    private suspend fun resolveConfigWithKeyCheck(): AiPrivacyConfig? {
        val current = _state.value.privacyConfig
        val keyPort = deps.apiKeyStatusPort ?: return current
        if (!current.backend.requiresApiKey) return current
        val hasKey = runSafe(ErrorCode.IO_FAILURE) { keyPort.hasApiKey(current.backend) }.getOrNull() ?: false
        val updated = current.copy(hasApiKeyConfigured = hasKey)
        _state.update { it.copy(privacyConfig = updated) }
        if (!hasKey) {
            applyDegraded(
                EngineState.Degraded(
                    code = DegradeCode.PERMISSION_DENIED,
                    reason = "Clé API BYOK absente pour ${current.backend.name}. Configurez une clé ou utilisez le mode local.",
                    recoverable = true
                )
            )
            return null
        }
        return updated
    }

    private suspend fun handleChatEvent(event: AiChatStreamEvent) {
        when (event) {
            is AiChatStreamEvent.PhaseChanged -> _state.update {
                it.copy(
                    phase = event.phase, phaseLabel = event.label,
                    isRunning = event.phase != AiAssistantPhase.COMPLETED && event.phase != AiAssistantPhase.ERROR,
                    isStreaming = event.phase == AiAssistantPhase.STREAMING,
                    engineState = EngineState.Running
                )
            }
            is AiChatStreamEvent.TelemetryCardEmitted -> appendTelemetryCard(event.card)
            is AiChatStreamEvent.TextDelta -> _state.update { state ->
                val remaining = AiAssistantLimits.MAX_STREAM_CHARS - state.streamingBuffer.length
                if (remaining <= 0) {
                    state.copy(isStreaming = true, phase = AiAssistantPhase.STREAMING, streamTruncated = true)
                } else {
                    val sanitized = AiMarkdownFormatter.redactSecrets(event.chunk)
                    state.copy(
                        isStreaming = true, phase = AiAssistantPhase.STREAMING,
                        streamingBuffer = state.streamingBuffer + sanitized.take(remaining),
                        streamTruncated = sanitized.length > remaining || state.streamTruncated
                    )
                }
            }
            is AiChatStreamEvent.FinalAnswer -> {
                val assistantMsg = AiChatMessage(
                    role = AiChatRole.ASSISTANT,
                    text = AiMarkdownFormatter.redactSecrets(event.text).take(AiAssistantLimits.MAX_MESSAGE_CHARS),
                    backendUsed = event.backendUsed,
                    fellBackToLocal = event.fellBackToLocal,
                    anonymizationMode = event.anonymizationMode,
                    telemetryCards = event.telemetryCards.takeLast(AiAssistantLimits.MAX_TELEMETRY_CARDS),
                    timestampMs = deps.clock.now()
                )
                deps.historyPort?.append(assistantMsg)
                _state.update {
                    it.copy(
                        messages = (it.messages + assistantMsg).takeLast(AiAssistantLimits.MAX_HISTORY_MESSAGES),
                        isRunning = false, isStreaming = false, streamingBuffer = "", streamTruncated = false,
                        phase = AiAssistantPhase.COMPLETED, phaseLabel = "Terminé", liveTelemetryCards = emptyList(),
                        lastDiagnoseReport = event.smartDiagnoseReport ?: it.lastDiagnoseReport,
                        engineState = if (event.fellBackToLocal) {
                            EngineState.Degraded(DegradeCode.IO_ERROR, "Bascule automatique vers l'expert local.")
                        } else {
                            EngineState.Running
                        }
                    )
                }
            }
            is AiChatStreamEvent.Degraded -> applyDegraded(event.state)
            is AiChatStreamEvent.Error -> applyError(event.message)
        }
    }

    private fun appendTelemetryCard(card: AiTelemetryCard) {
        _state.update {
            it.copy(liveTelemetryCards = (it.liveTelemetryCards + card).takeLast(AiAssistantLimits.MAX_TELEMETRY_CARDS))
        }
    }

    private fun applyDegraded(degraded: EngineState.Degraded) {
        _state.update {
            it.copy(
                isRunning = false, isStreaming = false, phase = AiAssistantPhase.ERROR,
                liveTelemetryCards = emptyList(), engineState = degraded,
                errorMessage = AiMarkdownFormatter.redactSecrets(degraded.reason)
            )
        }
    }

    private fun applyError(message: String) {
        val safeMsg = AiMarkdownFormatter.redactSecrets(message)
        applyDegraded(EngineState.Degraded(DegradeCode.INTERNAL_ERROR, safeMsg))
    }

    private fun handleUnexpectedFailure(error: Throwable) {
        if (error is CancellationException) throw error
        applyError(error.message ?: error::class.java.simpleName ?: "Erreur AI")
    }

    companion object {
        fun factory(
            deps: AiAssistantDependencies,
            initialSettings: MapperSettings = MapperSettings()
        ): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                require(modelClass.isAssignableFrom(AiAssistantViewModel::class.java)) {
                    "Unsupported ViewModel class: ${modelClass.name}"
                }
                return AiAssistantViewModel(deps, initialSettings) as T
            }
        }
    }
}
