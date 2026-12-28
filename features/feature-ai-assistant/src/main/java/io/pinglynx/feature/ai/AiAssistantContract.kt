package io.pinglynx.feature.ai

import com.example.wiprober.MillisClock
import com.example.wiprober.SystemMillisClock
import com.example.wiprober.core.dispatchers.DefaultDispatcherProvider
import com.example.wiprober.core.dispatchers.DispatcherProvider
import com.example.wiprober.core.engine.EngineState
import com.example.wiprober.core.result.AppResult
import com.example.wiprober.engine.ai.AnonymizationMode
import com.example.wiprober.engine.ai.LlmBackend
import kotlinx.coroutines.flow.Flow

/** Bounded capacity limits enforced by `:features:feature-ai-assistant`. */
object AiAssistantLimits {
    const val MAX_HISTORY_MESSAGES = 80
    const val MAX_TELEMETRY_CARDS = 8
    const val MAX_STREAM_CHARS = 16_384
    const val MAX_INPUT_CHARS = 1_000
    const val MAX_MESSAGE_CHARS = 8_000
}

enum class AiUsageCategory(val labelFr: String) {
    STREAMING_4K("Streaming 4K"),
    GAMING_LOW_LATENCY("Jeu en ligne"),
    VISIO_CALL("Visioconférence"),
    DOWNLOAD_BULK("Téléchargement"),
    SMART_HOME_IOT("Domotique / IoT"),
    GENERAL_WEB("Navigation web")
}

enum class AiUsageGrade(val letter: String) {
    A("A"),
    B("B"),
    C("C"),
    D("D"),
    E("E"),
    F("F")
}

enum class AiRootCauseSeverity { INFO, LOW, MEDIUM, HIGH, CRITICAL }

enum class AiRecommendedTool {
    DEEP_SCAN,
    SPEEDTEST,
    NET_DIAG,
    ANALYZER,
    LAN_DISCOVERY,
    PRIVACY_SHIELD,
    SYSADMIN_TOOLS,
    SETTINGS_AI
}

data class AiUsageGradeCard(
    val category: AiUsageCategory,
    val grade: AiUsageGrade,
    val score: Int,
    val bottleneck: String
)

data class AiRootCauseItem(
    val severity: AiRootCauseSeverity,
    val title: String,
    val evidence: String,
    val remediation: String,
    val recommendedTool: AiRecommendedTool? = null
)

data class AiPrioritizedFix(
    val priority: Int,
    val title: String,
    val effort: String,
    val expectedGain: String,
    val action: String,
    val recommendedTool: AiRecommendedTool? = null
)

data class AiDiagnoseStory(
    val headline: String,
    val narrative: String
)

data class AiSmartDiagnoseReport(
    val story: AiDiagnoseStory,
    val usageGrades: List<AiUsageGradeCard>,
    val rootCauses: List<AiRootCauseItem>,
    val prioritizedFixes: List<AiPrioritizedFix>,
    val generatedAtMs: Long,
    val fellBackToLocal: Boolean = false
)

data class AiTelemetryCard(
    val id: String,
    val title: String,
    val metric: String,
    val detail: String,
    val statusLabel: String = "OK"
)

enum class AiChatRole { USER, ASSISTANT }

data class AiChatMessage(
    val id: Long = 0L,
    val role: AiChatRole,
    val text: String,
    val backendUsed: LlmBackend? = null,
    val fellBackToLocal: Boolean = false,
    val anonymizationMode: AnonymizationMode? = null,
    val telemetryCards: List<AiTelemetryCard> = emptyList(),
    val timestampMs: Long = 0L
)

/** Non-secret AI configuration; never holds raw API keys. */
data class AiPrivacyConfig(
    val backend: LlmBackend = LlmBackend.LOCAL_EXPERT_ONLY,
    val baseUrl: String = "http://127.0.0.1:11434",
    val modelName: String = "",
    val anonymizeIdentifiers: Boolean = true,
    val autoRunTools: Boolean = true,
    val hasApiKeyConfigured: Boolean = false
) {
    /** Cloud backends always enforce [AnonymizationMode.STRICT_CLOUD]. */
    fun effectiveAnonymizationMode(): AnonymizationMode = when {
        backend.isCloud -> AnonymizationMode.STRICT_CLOUD
        anonymizeIdentifiers -> AnonymizationMode.MASK_MAC_AND_IP
        else -> AnonymizationMode.NONE
    }
}

enum class AiAssistantPhase {
    IDLE,
    INITIALIZING,
    RUNNING_TOOLS,
    STREAMING,
    COMPLETED,
    ERROR
}

sealed interface AiDiagnoseEvent {
    data class StepChanged(
        val stepIndex: Int,
        val totalSteps: Int,
        val label: String
    ) : AiDiagnoseEvent

    data class TelemetryEmitted(val card: AiTelemetryCard) : AiDiagnoseEvent
    data class Completed(val report: AiSmartDiagnoseReport) : AiDiagnoseEvent
    data class Degraded(val state: EngineState.Degraded) : AiDiagnoseEvent
    data class Failed(val message: String) : AiDiagnoseEvent
}

sealed interface AiChatStreamEvent {
    data class PhaseChanged(
        val phase: AiAssistantPhase,
        val label: String
    ) : AiChatStreamEvent

    data class TelemetryCardEmitted(val card: AiTelemetryCard) : AiChatStreamEvent
    data class TextDelta(val chunk: String) : AiChatStreamEvent
    data class FinalAnswer(
        val text: String,
        val backendUsed: LlmBackend,
        val fellBackToLocal: Boolean = false,
        val anonymizationMode: AnonymizationMode,
        val telemetryCards: List<AiTelemetryCard> = emptyList(),
        val smartDiagnoseReport: AiSmartDiagnoseReport? = null
    ) : AiChatStreamEvent

    data class Degraded(val state: EngineState.Degraded) : AiChatStreamEvent
    data class Error(val message: String) : AiChatStreamEvent
}

/** Pure-JVM port executing Smart Diagnose (A–F grades, root causes, prioritized fixes). */
interface AiSmartDiagnosePort {
    fun runDiagnose(config: AiPrivacyConfig): Flow<AiDiagnoseEvent>
}

/** Pure-JVM port driving streaming PingLynx AI chat assistant queries. */
interface AiChatAssistantPort {
    fun ask(
        prompt: String,
        config: AiPrivacyConfig,
        anonymizationMode: AnonymizationMode
    ): Flow<AiChatStreamEvent>
}

/** Pure-JVM persistence port for bounded non-secret chat history. */
interface AiChatHistoryPort {
    suspend fun loadRecent(limit: Int = AiAssistantLimits.MAX_HISTORY_MESSAGES): AppResult<List<AiChatMessage>>
    suspend fun append(message: AiChatMessage): AppResult<Long>
    suspend fun clearAll(): AppResult<Unit>
}

/** Pure-JVM port exposing only boolean presence of a Keystore-backed BYOK API key. */
interface AiApiKeyStatusPort {
    suspend fun hasApiKey(backend: LlmBackend): Boolean
}

/** Pure-JVM port exporting or sharing redacted Smart Diagnose Markdown reports. */
interface AiMarkdownSharePort {
    suspend fun shareMarkdown(title: String, markdown: String): AppResult<Unit>
}

data class AiAssistantDependencies(
    val diagnosePort: AiSmartDiagnosePort,
    val chatPort: AiChatAssistantPort,
    val historyPort: AiChatHistoryPort? = null,
    val apiKeyStatusPort: AiApiKeyStatusPort? = null,
    val markdownSharePort: AiMarkdownSharePort? = null,
    val dispatchers: DispatcherProvider = DefaultDispatcherProvider,
    val clock: MillisClock = SystemMillisClock
)

data class AiAssistantNavigationCallbacks(
    val onBack: () -> Unit = {},
    val onOpenTool: (AiRecommendedTool) -> Unit = {}
)

data class AiAssistantUiState(
    val messages: List<AiChatMessage> = emptyList(),
    val inputText: String = "",
    val isRunning: Boolean = false,
    val isStreaming: Boolean = false,
    val streamingBuffer: String = "",
    val streamTruncated: Boolean = false,
    val phase: AiAssistantPhase = AiAssistantPhase.IDLE,
    val phaseLabel: String = "",
    val diagnoseStepIndex: Int = 0,
    val diagnoseTotalSteps: Int = 0,
    val liveTelemetryCards: List<AiTelemetryCard> = emptyList(),
    val privacyConfig: AiPrivacyConfig = AiPrivacyConfig(),
    val lastDiagnoseReport: AiSmartDiagnoseReport? = null,
    val engineState: EngineState = EngineState.Idle,
    val errorMessage: String? = null,
    val statusBanner: String? = null
) {
    val effectiveAnonymizationMode: AnonymizationMode
        get() = privacyConfig.effectiveAnonymizationMode()
}
