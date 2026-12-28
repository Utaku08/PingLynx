package com.example.wiprober.ui.ai

import android.content.Context
import android.content.Intent
import com.example.wiprober.core.dispatchers.DefaultDispatcherProvider
import com.example.wiprober.core.engine.DegradeCode
import com.example.wiprober.core.engine.EngineState
import com.example.wiprober.core.engine.RemediationAction
import com.example.wiprober.core.result.AppResult
import com.example.wiprober.core.result.ErrorCode
import com.example.wiprober.core.result.runSafe
import com.example.wiprober.core.system.SafeIntentLauncher
import com.example.wiprober.data.db.AppDatabase
import com.example.wiprober.di.PingLynxEngineContainer
import com.example.wiprober.engine.ai.AiChatHistoryRepository
import com.example.wiprober.engine.ai.AiChatMessage as EngineChatMessage
import com.example.wiprober.engine.ai.AiChatRole as EngineChatRole
import com.example.wiprober.engine.ai.AiOrchestratorEvent
import com.example.wiprober.engine.ai.AiOrchestratorPhase
import com.example.wiprober.engine.ai.AndroidKeystoreAiApiKeyStore
import com.example.wiprober.engine.ai.AnonymizationMode
import com.example.wiprober.engine.ai.DiagnoseSeverity
import com.example.wiprober.engine.ai.DiagnoseStage
import com.example.wiprober.engine.ai.FixEffort
import com.example.wiprober.engine.ai.LlmBackend
import com.example.wiprober.engine.ai.LlmProviderConfig
import com.example.wiprober.engine.ai.PrioritizedFix
import com.example.wiprober.engine.ai.RootCauseFinding
import com.example.wiprober.engine.ai.SmartDiagnoseReport
import com.example.wiprober.engine.ai.TelemetryCardData
import com.example.wiprober.engine.ai.UsageCategory
import com.example.wiprober.engine.ai.UsageGrade
import com.example.wiprober.engine.ai.UsageGradeAssessment
import com.example.wiprober.ui.PingLynxRoute
import com.example.wiprober.ui.sysadmin.ToolRoute
import io.pinglynx.feature.ai.AiApiKeyStatusPort
import io.pinglynx.feature.ai.AiAssistantDependencies
import io.pinglynx.feature.ai.AiAssistantPhase
import io.pinglynx.feature.ai.AiChatAssistantPort
import io.pinglynx.feature.ai.AiChatHistoryPort
import io.pinglynx.feature.ai.AiChatMessage
import io.pinglynx.feature.ai.AiChatRole
import io.pinglynx.feature.ai.AiChatStreamEvent
import io.pinglynx.feature.ai.AiDiagnoseEvent
import io.pinglynx.feature.ai.AiDiagnoseStory
import io.pinglynx.feature.ai.AiMarkdownSharePort
import io.pinglynx.feature.ai.AiPrioritizedFix
import io.pinglynx.feature.ai.AiPrivacyConfig
import io.pinglynx.feature.ai.AiRecommendedTool
import io.pinglynx.feature.ai.AiRootCauseItem
import io.pinglynx.feature.ai.AiRootCauseSeverity
import io.pinglynx.feature.ai.AiSmartDiagnosePort
import io.pinglynx.feature.ai.AiSmartDiagnoseReport
import io.pinglynx.feature.ai.AiTelemetryCard
import io.pinglynx.feature.ai.AiUsageCategory
import io.pinglynx.feature.ai.AiUsageGrade
import io.pinglynx.feature.ai.AiUsageGradeCard
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * Thin `:app` adapter bridging M7 `DefaultAiEngine`, `AndroidKeystoreAiApiKeyStore`,
 * `AppDatabase` chat history, and [SafeIntentLauncher] to `:features:feature-ai-assistant`.
 */
object AiAppAdapters {

    fun createDependencies(context: Context): AiAssistantDependencies {
        val app = context.applicationContext
        val container = PingLynxEngineContainer.getInstance(app)
        val aiEngine = container.aiEngine
        val keyStore = AndroidKeystoreAiApiKeyStore(app)
        val historyRepo = AiChatHistoryRepository(AppDatabase.getInstance(app), DefaultDispatcherProvider)

        val diagnosePort = object : AiSmartDiagnosePort {
            override fun runDiagnose(config: AiPrivacyConfig): Flow<AiDiagnoseEvent> = flow {
                emit(AiDiagnoseEvent.StepChanged(1, 2, "Analyse réseau et sondes locales..."))
                when (val result = aiEngine.runSmartDiagnose()) {
                    is AppResult.Success -> {
                        emit(AiDiagnoseEvent.StepChanged(2, 2, "Synthèse des recommandations..."))
                        emit(
                            AiDiagnoseEvent.Completed(
                                result.value.toFeatureReport(
                                    fellBackToLocal = config.backend != LlmBackend.LOCAL_EXPERT_ONLY
                                )
                            )
                        )
                    }
                    is AppResult.Failure -> emit(
                        AiDiagnoseEvent.Degraded(
                            EngineState.Degraded(
                                code = result.code.toDegradeCode(),
                                reason = result.message,
                                recoverable = result.recoverable
                            )
                        )
                    )
                }
            }
        }

        val chatPort = object : AiChatAssistantPort {
            override fun ask(
                prompt: String,
                config: AiPrivacyConfig,
                anonymizationMode: AnonymizationMode
            ): Flow<AiChatStreamEvent> = flow {
                aiEngine.ask(prompt, config.toLlmProviderConfig(), anonymizationMode).collect { ev ->
                    when (ev) {
                        is AiOrchestratorEvent.PhaseChanged -> emit(
                            AiChatStreamEvent.PhaseChanged(ev.phase.toFeaturePhase(), ev.label)
                        )
                        is AiOrchestratorEvent.ToolStarted -> emit(
                            AiChatStreamEvent.PhaseChanged(
                                AiAssistantPhase.RUNNING_TOOLS,
                                "Sonde active : ${ev.tool.wireName}"
                            )
                        )
                        is AiOrchestratorEvent.TelemetryCardEmitted -> emit(
                            AiChatStreamEvent.TelemetryCardEmitted(ev.card.toFeatureCard())
                        )
                        is AiOrchestratorEvent.FinalAnswer -> {
                            val r = ev.response
                            emit(
                                AiChatStreamEvent.FinalAnswer(
                                    text = r.text,
                                    backendUsed = r.backendUsed,
                                    fellBackToLocal = r.fellBackToLocal,
                                    anonymizationMode = r.anonymizationMode,
                                    telemetryCards = r.telemetryCards.map { it.toFeatureCard() },
                                    smartDiagnoseReport = r.smartDiagnoseReport?.toFeatureReport(r.fellBackToLocal)
                                )
                            )
                        }
                        is AiOrchestratorEvent.Error -> emit(AiChatStreamEvent.Error(ev.message))
                    }
                }
            }
        }

        val historyPort = object : AiChatHistoryPort {
            override suspend fun loadRecent(limit: Int): AppResult<List<AiChatMessage>> =
                runSafe(ErrorCode.IO_FAILURE) {
                    historyRepo.loadRecent(limit).map { it.toFeatureMessage() }
                }

            override suspend fun append(message: AiChatMessage): AppResult<Long> =
                runSafe(ErrorCode.IO_FAILURE) {
                    historyRepo.insert(message.toEngineMessage())
                }

            override suspend fun clearAll(): AppResult<Unit> =
                runSafe(ErrorCode.IO_FAILURE) { historyRepo.clearAll() }
        }

        val apiKeyStatusPort = object : AiApiKeyStatusPort {
            override suspend fun hasApiKey(backend: LlmBackend): Boolean = keyStore.hasKey(backend)
        }

        val markdownSharePort = object : AiMarkdownSharePort {
            override suspend fun shareMarkdown(title: String, markdown: String): AppResult<Unit> {
                val share = Intent.createChooser(
                    Intent(Intent.ACTION_SEND).apply {
                        type = "text/markdown"
                        putExtra(Intent.EXTRA_SUBJECT, title)
                        putExtra(Intent.EXTRA_TEXT, markdown)
                    },
                    title
                )
                return SafeIntentLauncher.startActivity(app, share, tag = "AiMarkdownShare")
            }
        }

        return AiAssistantDependencies(
            diagnosePort = diagnosePort,
            chatPort = chatPort,
            historyPort = historyPort,
            apiKeyStatusPort = apiKeyStatusPort,
            markdownSharePort = markdownSharePort,
            dispatchers = DefaultDispatcherProvider
        )
    }

    /** Routes degraded-state remediation safely without bare `startActivity`. */
    fun handleRemediation(
        context: Context,
        action: RemediationAction,
        onRequestPermissions: ((Array<String>) -> Unit)? = null
    ) {
        if (action is RemediationAction.RequestPermissions && onRequestPermissions != null) {
            onRequestPermissions(action.permissions.toTypedArray())
        } else {
            SafeIntentLauncher.launchRemediation(context, action)
        }
    }

    private fun AiPrivacyConfig.toLlmProviderConfig(): LlmProviderConfig = LlmProviderConfig(
        backend = backend,
        baseUrl = baseUrl,
        model = modelName
    )

    private fun AiOrchestratorPhase.toFeaturePhase(): AiAssistantPhase = when (this) {
        AiOrchestratorPhase.PLANNING_TOOLS -> AiAssistantPhase.INITIALIZING
        AiOrchestratorPhase.RUNNING_PROBES -> AiAssistantPhase.RUNNING_TOOLS
        AiOrchestratorPhase.SYNTHESIZING -> AiAssistantPhase.STREAMING
        AiOrchestratorPhase.COMPLETED -> AiAssistantPhase.COMPLETED
        AiOrchestratorPhase.ERROR -> AiAssistantPhase.ERROR
    }

    private fun ErrorCode.toDegradeCode(): DegradeCode = when (this) {
        ErrorCode.PERMISSION_DENIED -> DegradeCode.PERMISSION_DENIED
        ErrorCode.OS_TOGGLE_OFF -> DegradeCode.OS_TOGGLE_OFF
        ErrorCode.HARDWARE_UNAVAILABLE -> DegradeCode.HARDWARE_UNAVAILABLE
        ErrorCode.THROTTLED -> DegradeCode.THROTTLED
        ErrorCode.IO_FAILURE, ErrorCode.TIMEOUT -> DegradeCode.IO_ERROR
        else -> DegradeCode.INTERNAL_ERROR
    }

    private fun SmartDiagnoseReport.toFeatureReport(fellBackToLocal: Boolean): AiSmartDiagnoseReport =
        AiSmartDiagnoseReport(
            story = AiDiagnoseStory(headline = story.headline, narrative = story.narrative),
            usageGrades = usageGrades.map { it.toFeatureGrade() },
            rootCauses = rootCauses.map { it.toFeatureCause() },
            prioritizedFixes = prioritizedFixes.map { it.toFeatureFix() },
            generatedAtMs = timestampMs,
            fellBackToLocal = fellBackToLocal
        )

    private fun UsageGradeAssessment.toFeatureGrade(): AiUsageGradeCard = AiUsageGradeCard(
        category = when (category) {
            UsageCategory.WEB -> AiUsageCategory.GENERAL_WEB
            UsageCategory.STREAMING_4K -> AiUsageCategory.STREAMING_4K
            UsageCategory.VOIP_CALLS -> AiUsageCategory.VISIO_CALL
            UsageCategory.GAMING -> AiUsageCategory.GAMING_LOW_LATENCY
        },
        grade = when (grade) {
            UsageGrade.A -> AiUsageGrade.A
            UsageGrade.B -> AiUsageGrade.B
            UsageGrade.C -> AiUsageGrade.C
            UsageGrade.D -> AiUsageGrade.D
            UsageGrade.E -> AiUsageGrade.E
            UsageGrade.F -> AiUsageGrade.F
        },
        score = score,
        bottleneck = bottleneck
    )

    private fun RootCauseFinding.toFeatureCause(): AiRootCauseItem = AiRootCauseItem(
        severity = when (severity) {
            DiagnoseSeverity.INFO -> AiRootCauseSeverity.INFO
            DiagnoseSeverity.LOW -> AiRootCauseSeverity.LOW
            DiagnoseSeverity.MEDIUM -> AiRootCauseSeverity.MEDIUM
            DiagnoseSeverity.HIGH -> AiRootCauseSeverity.HIGH
            DiagnoseSeverity.CRITICAL -> AiRootCauseSeverity.CRITICAL
        },
        title = title,
        evidence = evidence,
        remediation = remediation,
        recommendedTool = stage.toRecommendedTool()
    )

    private fun PrioritizedFix.toFeatureFix(): AiPrioritizedFix = AiPrioritizedFix(
        priority = priority,
        title = title,
        effort = when (effort) {
            FixEffort.QUICK -> "Rapide"
            FixEffort.ROUTER_CONFIG -> "Routeur"
            FixEffort.HARDWARE -> "Matériel"
        },
        expectedGain = expectedGain,
        action = action,
        recommendedTool = null
    )

    private fun DiagnoseStage.toRecommendedTool(): AiRecommendedTool = when (this) {
        DiagnoseStage.WIFI_LINK -> AiRecommendedTool.ANALYZER
        DiagnoseStage.GATEWAY, DiagnoseStage.WAN_DNS -> AiRecommendedTool.NET_DIAG
        DiagnoseStage.SECURITY -> AiRecommendedTool.PRIVACY_SHIELD
    }

    private fun TelemetryCardData.toFeatureCard(): AiTelemetryCard = AiTelemetryCard(
        id = tool.wireName,
        title = title,
        metric = metrics.entries.firstOrNull()?.let { "${it.key}: ${it.value}" }.orEmpty(),
        detail = metrics.entries.drop(1).joinToString(" · ") { "${it.key}: ${it.value}" },
        statusLabel = degraded?.code ?: badge
    )

    private fun EngineChatMessage.toFeatureMessage(): AiChatMessage = AiChatMessage(
        id = id,
        role = if (role == EngineChatRole.USER) AiChatRole.USER else AiChatRole.ASSISTANT,
        text = text,
        backendUsed = backendUsed,
        fellBackToLocal = fellBackToLocal,
        anonymizationMode = anonymizationMode,
        telemetryCards = telemetryCards.map { it.toFeatureCard() },
        timestampMs = timestampMs
    )

    private fun AiChatMessage.toEngineMessage(): EngineChatMessage = EngineChatMessage(
        id = id,
        role = if (role == AiChatRole.USER) EngineChatRole.USER else EngineChatRole.ASSISTANT,
        text = text,
        backendUsed = backendUsed,
        fellBackToLocal = fellBackToLocal,
        anonymizationMode = anonymizationMode,
        timestampMs = timestampMs
    )
}

/** Cross-feature navigation mapping owned by `:app`. */
fun AiRecommendedTool.toPingLynxRoute(): PingLynxRoute = when (this) {
    AiRecommendedTool.DEEP_SCAN -> PingLynxRoute.Reseau
    AiRecommendedTool.SPEEDTEST -> PingLynxRoute.Tool(ToolRoute.Speedtest)
    AiRecommendedTool.NET_DIAG -> PingLynxRoute.Tool(ToolRoute.Ping())
    AiRecommendedTool.ANALYZER -> PingLynxRoute.Reseau
    AiRecommendedTool.LAN_DISCOVERY -> PingLynxRoute.Reseau
    AiRecommendedTool.PRIVACY_SHIELD -> PingLynxRoute.PrivacyShield
    AiRecommendedTool.SYSADMIN_TOOLS -> PingLynxRoute.Outils
    AiRecommendedTool.SETTINGS_AI -> PingLynxRoute.Settings
}
